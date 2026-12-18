#!/usr/bin/env node
/**
 * DSH 随行 · 自建中继（零依赖，Node 18+）
 *
 * 架构：
 *   手机 ──HTTPS──▶ 中继（本文件，跑在有公网 IP 的服务器上）
 *                       ▲
 *                       │ 电脑端插件主动长轮询 /_relay/poll（出站，不需要开放电脑端口）
 *                       │
 *                   电脑上的 DSH 插件（内置连接器）
 *
 * 用法：
 *   node relay-server.mjs --port 8787 --key <中继密钥> [--cert cert.pem --keyfile key.pem]
 *
 * 环境变量：RELAY_PORT / RELAY_KEY / RELAY_CERT / RELAY_KEYFILE
 */
import { createServer as createHttpServer } from 'node:http'
import { createServer as createHttpsServer } from 'node:https'
import { readFileSync } from 'node:fs'
import { randomUUID, createHash, timingSafeEqual } from 'node:crypto'

function arg(name, fallback) {
  const i = process.argv.indexOf('--' + name)
  return i > 0 && process.argv[i + 1] ? process.argv[i + 1] : fallback
}

const PORT = Number(arg('port', process.env.RELAY_PORT || 8787))
const KEY = arg('key', process.env.RELAY_KEY || '')
const CERT = arg('cert', process.env.RELAY_CERT || '')
const KEYFILE = arg('keyfile', process.env.RELAY_KEYFILE || '')
const POLL_TIMEOUT_MS = Number(arg('poll-timeout', 25000))
const REQUEST_TIMEOUT_MS = Number(arg('timeout', 120000))
const MAX_BODY = 64 * 1024 * 1024

if (!KEY || KEY.length < 16) {
  console.error('缺少 --key（或环境变量 RELAY_KEY），至少 16 位')
  process.exit(1)
}

/* ── 工具 ─────────────────────────────────────────────────────────────── */

const digest = (s) => createHash('sha256').update(s).digest()
const DEBUG = process.env.RELAY_DEBUG === '1'
const dbg = (...args) => { if (DEBUG) console.error('[debug]', ...args) }
function keyOk(presented) {
  if (typeof presented !== 'string' || presented === '') return false
  const a = digest(KEY)
  const b = digest(presented)
  return a.length === b.length && timingSafeEqual(a, b)
}

const JSON_HEADERS = { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' }
const sendJson = (res, status, payload) => {
  res.writeHead(status, JSON_HEADERS)
  res.end(JSON.stringify(payload))
}

async function readBody(req, limit = MAX_BODY) {
  const chunks = []
  let size = 0
  for await (const chunk of req) {
    size += chunk.length
    if (size > limit) {
      throw new Error('请求体过大')
    }
    chunks.push(chunk)
  }
  return Buffer.concat(chunks)
}

/** 只转发手机端真正需要的头，跳点对点头。 */
function phoneHeaders(raw) {
  const out = {}
  for (const name of ['authorization', 'content-type', 'accept', 'cache-control']) {
    if (typeof raw[name] === 'string') out[name] = raw[name]
  }
  return out
}

/** 连接器回传的响应头只留有用的。 */
function connectorHeaders(raw) {
  const out = {}
  if (raw && typeof raw === 'object') {
    for (const [k, v] of Object.entries(raw)) {
      const name = k.toLowerCase()
      if (name === 'connection' || name === 'transfer-encoding' || name === 'keep-alive' || name === 'content-length') continue
      if (typeof v === 'string') out[name] = v
    }
  }
  return out
}

/* ── 状态 ─────────────────────────────────────────────────────────────── */

/** id → { phoneRes, started, timer } */
const pending = new Map()
/** 等待连接器来取的请求 */
const queue = []
/** 长轮询中的连接器 */
const pollers = new Set()

function deliver(task) {
  while (pollers.size > 0) {
    const [poller] = pollers
    pollers.delete(poller)
    clearTimeout(poller.timer)
    if (poller.res.writableEnded || poller.res.destroyed) continue
    dbg('deliver', task.method, task.path, 'to poller, remaining pollers', pollers.size)
    poller.res.writeHead(200, JSON_HEADERS)
    poller.res.end(JSON.stringify(task))
    return true
  }
  dbg('queued', task.method, task.path, 'queue length', queue.length)
  queue.push(task)
  return false
}

/* ── 主服务 ───────────────────────────────────────────────────────────── */

function handleRequest(req, res) {
  const url = new URL(req.url ?? '/', 'http://relay.invalid')
  const path = url.pathname

  if (path === '/_relay/health') {
    return sendJson(res, 200, {
      ok: true,
      connected: pollers.size,
      queued: queue.length,
      pending: pending.size,
      time: Date.now(),
    })
  }

  const isControl = path.startsWith('/_relay/')

  if (isControl && !keyOk(req.headers['x-relay-key'])) {
    return sendJson(res, 401, { ok: false, error: '中继密钥不对' })
  }

  if (req.method === 'POST' && path === '/_relay/poll') {
    if (queue.length > 0) {
      const task = queue.shift()
      return sendJson(res, 200, task)
    }
    const poller = { res, timer: null }
    poller.timer = setTimeout(() => {
      pollers.delete(poller)
      if (!res.writableEnded) {
        res.writeHead(204, { 'cache-control': 'no-store' })
        res.end()
      }
    }, POLL_TIMEOUT_MS)
    pollers.add(poller)
    res.on('close', () => {
      clearTimeout(poller.timer)
      pollers.delete(poller)
    })
    return
  }

  const control = path.match(/^\/_relay\/(response|start|chunk|end|error)\/([^/]+)$/)
  if (control) {
    const [, action, id] = control
    const entry = pending.get(id)
    if (!entry) {
      return sendJson(res, 404, { ok: false, error: '这个请求已过期' })
    }
    const finish = () => {
      clearTimeout(entry.timer)
      pending.delete(id)
    }
    const res0 = entry.phoneRes

    if (action === 'start') {
      readBody(req)
        .then((buf) => {
          let payload = {}
          try {
            payload = JSON.parse(buf.toString('utf8'))
          } catch {
            payload = {}
          }
          entry.started = true
          clearTimeout(entry.timer)
          entry.timer = null
          res0.writeHead(Number(payload.status) || 200, connectorHeaders(payload.headers))
          res0.flushHeaders?.()
          sendJson(res, 200, { ok: true })
        })
        .catch(() => sendJson(res, 500, { ok: false }))
      return
    }

    if (action === 'chunk') {
      readBody(req)
        .then((buf) => {
          if (!res0.writableEnded) res0.write(buf)
          sendJson(res, 200, { ok: true })
        })
        .catch(() => sendJson(res, 500, { ok: false }))
      return
    }

    if (action === 'end') {
      if (!res0.writableEnded) res0.end()
      finish()
      return sendJson(res, 200, { ok: true })
    }

    if (action === 'response') {
      readBody(req)
        .then((buf) => {
          let payload = {}
          try {
            payload = JSON.parse(buf.toString('utf8'))
          } catch {
            payload = {}
          }
          if (!res0.writableEnded) {
            res0.writeHead(Number(payload.status) || 200, connectorHeaders(payload.headers))
            if (payload.body) res0.end(Buffer.from(payload.body, 'base64'))
            else res0.end()
          }
          finish()
          sendJson(res, 200, { ok: true })
        })
        .catch(() => sendJson(res, 500, { ok: false }))
      return
    }

    if (action === 'error') {
      readBody(req)
        .then((buf) => {
          let message = '中继转发失败'
          try {
            message = JSON.parse(buf.toString('utf8')).message || message
          } catch {
            /* ignore */
          }
          const body = Buffer.from(JSON.stringify({ ok: false, error: message }), 'utf8')
          if (!res0.writableEnded) {
            if (!entry.started) {
              res0.writeHead(502, { 'content-type': 'application/json; charset=utf-8', 'content-length': body.length })
              res0.end(body)
            } else {
              res0.end()
            }
          }
          finish()
          sendJson(res, 200, { ok: true })
        })
        .catch(() => sendJson(res, 500, { ok: false }))
      return
    }
  }

  if (isControl) {
    return sendJson(res, 404, { ok: false, error: '未知的中继路径' })
  }

  // ---- 手机请求：排队交给连接器 ----

  readBody(req)
    .then((body) => {
      const id = randomUUID()
      dbg('phone request', req.method, req.url, 'body', body.length, 'pollers', pollers.size, 'queue', queue.length)
      const task = {
        id,
        method: req.method,
        path: req.url,
        headers: phoneHeaders(req.headers),
        body: body.toString('base64'),
      }
      const entry = { phoneRes: res, started: false, timer: null }
      entry.timer = setTimeout(() => {
        if (!entry.started && !res.writableEnded) {
          const payload = Buffer.from(JSON.stringify({
            ok: false,
            error: '电脑端没有通过中继连接（或响应超时）',
          }), 'utf8')
          res.writeHead(504, { 'content-type': 'application/json; charset=utf-8', 'content-length': payload.length })
          res.end(payload)
        }
        pending.delete(id)
      }, REQUEST_TIMEOUT_MS)
      pending.set(id, entry)
      res.on('close', () => {
        if (!res.writableEnded) {
          clearTimeout(entry.timer)
          pending.delete(id)
        }
      })
      deliver(task)
    })
    .catch((error) => {
      if (!res.headersSent) sendJson(res, 413, { ok: false, error: String(error?.message ?? error) })
      else res.destroy()
    })
}

const server = CERT && KEYFILE
  ? createHttpsServer({ cert: readFileSync(CERT), key: readFileSync(KEYFILE) }, handleRequest)
  : createHttpServer(handleRequest)

server.on('clientError', (_error, socket) => socket.destroy())

server.listen(PORT, '0.0.0.0', () => {
  console.log(`DSH 中继已启动: ${CERT && KEYFILE ? 'https' : 'http'}://0.0.0.0:${PORT}`)
  if (!(CERT && KEYFILE)) {
    console.warn('⚠ 当前是明文 HTTP。公网请配 --cert/--keyfile（自签即可），并在 App 里打开「允许自签证书」')
  }
  console.log(`连接器密钥: ${KEY.slice(0, 4)}…（${KEY.length} 位）`)
})
