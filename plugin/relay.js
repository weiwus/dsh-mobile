/**
 * 中继连接器：让电脑端插件主动连到公网中继，手机通过中继访问本机桥接。
 *
 * 配置来自 $DSH_HOME/mobile-bridge/relay.json：
 *   { "url": "https://1.2.3.4:8787", "key": "中继密钥", "verify": false }
 *
 * verify 默认 false（自签证书场景）；设 true 则要求中继证书可信。
 */
import http from 'node:http'
import https from 'node:https'
import { readFile } from 'node:fs/promises'
import { join } from 'node:path'

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))

function pickModule(url) {
  return url.startsWith('https://') ? https : http
}

function requestOnce(cfg, method, path, body, timeoutMs) {
  return new Promise((resolve, reject) => {
    let target
    try {
      target = new URL(path, cfg.url)
    } catch (error) {
      reject(error)
      return
    }
    const mod = pickModule(cfg.url)
    const headers = { 'x-relay-key': cfg.key }
    let payload = null
    if (body !== undefined && body !== null) {
      payload = Buffer.isBuffer(body) ? body : Buffer.from(body)
      headers['content-length'] = String(payload.length)
      headers['content-type'] = 'application/json'
    }
    const req = mod.request(target, {
      method,
      headers,
      timeout: timeoutMs,
      rejectUnauthorized: cfg.verify === true,
    }, (res) => {
      const chunks = []
      res.on('data', (chunk) => chunks.push(chunk))
      res.on('end', () => resolve({
        status: res.statusCode,
        headers: res.headers,
        body: Buffer.concat(chunks),
      }))
      res.on('error', reject)
    })
    req.on('timeout', () => req.destroy(new Error('中继请求超时')))
    req.on('error', reject)
    if (payload !== null) req.write(payload)
    req.end()
  })
}

function postJson(cfg, path, payload, timeoutMs = 20000) {
  return requestOnce(cfg, 'POST', path, JSON.stringify(payload ?? {}), timeoutMs)
}

/**
 * 启动中继连接器。返回同步的停止函数；配置变化在后台生效。
 */
export function startRelayLink({ dshHome, localHost, localPort, log }) {
  const file = join(dshHome, 'mobile-bridge', 'relay.json')
  let stopped = false
  let generation = 0
  let current = null
  let refreshTimer = null

  const stopCurrent = () => {
    generation += 1
    current = null
  }

  async function pollLoop(cfg, gen) {
    while (!stopped && gen === generation) {
      let result
      try {
        result = await requestOnce(cfg, 'POST', '/_relay/poll', undefined, 40000)
      } catch {
        if (gen !== generation || stopped) return
        await sleep(2000)
        continue
      }
      if (gen !== generation || stopped) return
      if (result.status === 204) continue
      if (result.status !== 200) {
        await sleep(2000)
        continue
      }
      let task
      try {
        task = JSON.parse(result.body.toString('utf8'))
      } catch {
        continue
      }
      handleTask(cfg, task).catch((error) => {
        log(`[relay] 转发失败：${error?.message ?? error}`)
      })
    }
  }

  async function handleTask(cfg, task) {
    if (!task || typeof task.id !== 'string' || typeof task.path !== 'string') return
    const target = {
      host: localHost || '127.0.0.1',
      port: localPort,
      path: task.path,
      method: task.method || 'GET',
    }
    const headers = { ...(task.headers || {}) }
    delete headers.host

    const body = typeof task.body === 'string' && task.body !== ''
      ? Buffer.from(task.body, 'base64')
      : Buffer.alloc(0)
    if (body.length > 0) {
      headers['content-length'] = String(body.length)
    }

    await new Promise((resolve) => {
      const req = http.request({
        host: localHost || '127.0.0.1',
        port: localPort,
        path: task.path,
        method: task.method || 'GET',
        headers,
      }, (res) => {
        const contentType = String(res.headers['content-type'] ?? '')
        if (contentType.includes('text/event-stream')) {
          let chain = postJson(cfg, `/_relay/start/${task.id}`, {
            status: res.statusCode,
            headers: res.headers,
          }).catch(() => {})
          res.on('data', (chunk) => {
            chain = chain.then(() => requestOnce(cfg, 'POST', `/_relay/chunk/${task.id}`, chunk))
              .catch(() => {})
          })
          res.on('end', () => {
            chain.then(() => postJson(cfg, `/_relay/end/${task.id}`, {})).catch(() => {})
          })
          res.on('error', () => {
            postJson(cfg, `/_relay/error/${task.id}`, { message: '本机流中断' }).catch(() => {})
          })
          return
        }

        const chunks = []
        res.on('data', (chunk) => chunks.push(chunk))
        res.on('end', () => {
          postJson(cfg, `/_relay/response/${task.id}`, {
            status: res.statusCode,
            headers: res.headers,
            body: Buffer.concat(chunks).toString('base64'),
          }).catch(() => {}).finally(resolve)
        })
        res.on('error', (error) => {
          postJson(cfg, `/_relay/error/${task.id}`, { message: String(error?.message ?? error) })
            .catch(() => {}).finally(resolve)
        })
      })
      req.on('error', (error) => {
        postJson(cfg, `/_relay/error/${task.id}`, { message: String(error?.message ?? error) })
          .catch(() => {}).finally(resolve)
      })
      req.end(body)
    })
  }

  async function refresh() {
    if (stopped) return
    let next = null
    try {
      const raw = JSON.parse(await readFile(file, 'utf8'))
      if (typeof raw?.url === 'string' && typeof raw?.key === 'string'
          && raw.url.trim() !== '' && raw.key.trim() !== '') {
        next = {
          url: raw.url.trim().replace(/\/+$/, ''),
          key: raw.key.trim(),
          verify: raw.verify === true,
        }
      }
    } catch {
      next = null
    }

    const signature = next ? `${next.url}|${next.key}|${next.verify}` : ''
    if (signature === (current?.signature ?? '')) return

    stopCurrent()
    current = next ? { ...next, signature } : null
    if (!next) return

    log(`[relay] 开始连接中继 ${next.url}`)
    const gen = generation
    const count = 2
    for (let i = 0; i < count; i += 1) {
      pollLoop(next, gen).catch(() => {})
    }
  }

  refresh().catch(() => {})
  refreshTimer = setInterval(() => { refresh().catch(() => {}) }, 4000)

  return () => {
    stopped = true
    clearInterval(refreshTimer)
    stopCurrent()
  }
}
