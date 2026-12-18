/**
 * DSH 手机桥（host 插件）
 *
 * 在 DSH 主进程里起一个带令牌的局域网 HTTP 端口，把 ctx.sessionController
 * （GUI 自己用的那个 Host 服务）暴露成手机端 App 能直接消费的简单 REST + SSE。
 *
 * 安全边界全部在这个文件里：Bearer 令牌 + 只读/可写语义；不依赖 Connection 的浏览器栅栏。
 * 只使用 node: 内置模块，不引入任何第三方依赖（因此不导出 Config）。
 */
import { createServer } from 'node:http'
import { randomUUID, createHash, timingSafeEqual, randomBytes } from 'node:crypto'
import { mkdir, readFile, writeFile, rename } from 'node:fs/promises'
import { homedir, hostname, networkInterfaces } from 'node:os'
import { join, dirname } from 'node:path'
import { startRelayLink } from './relay.js'
import { startHubSync } from './hub.js'

export const name = 'mobile-bridge'
export const inject = ['sessionController']

const BRIDGE_NAME = 'dsh-mobile-bridge'
const BRIDGE_VERSION = '1.7.0'
const DEFAULTS = { host: '0.0.0.0', port: 8720, maxPortProbes: 20, heartbeatMs: 15000 }

/* ── 家目录与配对信息 ───────────────────────────────────────────────── */

function dshHome() {
  const env = process.env.DSH_HOME
  return typeof env === 'string' && env.trim() !== '' ? env : join(homedir(), '.dsh')
}

const pairingFile = () => join(dshHome(), 'mobile-bridge', 'pairing.json')

/**
 * 本机所有手机可能用得到的 IPv4：局域网、ZeroTier/Tailscale 这类虚拟网卡。
 * 手机端会把它们当成一组候选地址，逐个尝试。
 */
function localAddresses(fallbackHost) {
  const out = []
  // 虚拟机/容器的宿主网卡手机连不到，报出来只会让手机多等几秒
  const virtual = /vmware|virtualbox|vboxnet|hyper-v|vethernet|docker|wsl|loopback/i
  try {
    for (const [name, entries] of Object.entries(networkInterfaces())) {
      for (const entry of entries ?? []) {
        if (entry.family !== 'IPv4' || entry.internal) continue
        if (virtual.test(name)) continue
        const kind = /zerotier|tailscale|zt/i.test(name) ? 'vpn' : 'lan'
        out.push({ addr: entry.address, kind, iface: name })
      }
    }
  } catch {
    /* 忽略 */
  }
  if (out.length === 0) out.push({ addr: fallbackHost, kind: 'lan' })
  // 局域网排在前面：同网段时延迟最低
  return out.sort((a, b) => (a.kind === b.kind ? 0 : a.kind === 'lan' ? -1 : 1))
}

/** 读或创建长期配对令牌。 */
async function loadOrCreatePairing() {
  const file = pairingFile()
  try {
    const parsed = JSON.parse(await readFile(file, 'utf8'))
    if (typeof parsed.token === 'string' && parsed.token.length >= 32) return parsed
  } catch {
    /* 不存在或损坏：重建 */
  }
  const state = {
    version: 1,
    name: BRIDGE_NAME,
    token: randomBytes(32).toString('base64url'),
    createdAt: new Date().toISOString(),
  }
  await writePairing(state)
  return state
}

async function writePairing(state) {
  const file = pairingFile()
  await mkdir(dirname(file), { recursive: true, mode: 0o700 })
  const tmp = `${file}.${process.pid}.tmp`
  await writeFile(tmp, JSON.stringify(state, null, 2), { mode: 0o600 })
  await rename(tmp, file)
}

const digest = (value) => createHash('sha256').update(value).digest()

function tokenMatches(expected, presented) {
  if (typeof presented !== 'string' || presented.length === 0) return false
  const a = digest(expected)
  const b = digest(presented)
  return a.length === b.length && timingSafeEqual(a, b)
}

function bearerOf(req, url) {
  const raw = req.headers.authorization
  if (typeof raw === 'string' && raw.startsWith('Bearer ')) return raw.slice(7)
  return url.searchParams.get('token') ?? undefined
}

/* ── HTTP 小工具 ───────────────────────────────────────────────────── */

const HEADERS_JSON = {
  'content-type': 'application/json; charset=utf-8',
  'cache-control': 'no-store',
}

function json(res, status, payload) {
  res.writeHead(status, HEADERS_JSON)
  res.end(JSON.stringify(payload))
}

async function readJsonBody(req, limit = 256 * 1024) {
  const chunks = []
  let size = 0
  for await (const chunk of req) {
    size += chunk.byteLength
    if (size > limit) {
      req.resume()
      return undefined
    }
    chunks.push(chunk)
  }
  if (size === 0) return {}
  try {
    return JSON.parse(Buffer.concat(chunks).toString('utf8'))
  } catch {
    return undefined
  }
}

/* ── 会话数据 → 手机端模型 ─────────────────────────────────────────── */

const textOf = (content) => {
  if (typeof content === 'string') return content
  if (!Array.isArray(content)) return ''
  return content
    .filter((part) => part !== null && typeof part === 'object' && part.type === 'text' && typeof part.text === 'string')
    .map((part) => part.text)
    .join('')
}

function summarizeArguments(data) {
  const raw = typeof data.arguments === 'string' ? data.arguments : ''
  if (raw === '') return ''
  try {
    const args = JSON.parse(raw)
    const preferred = args.description ?? args.command ?? args.file_path ?? args.path ?? args.query ?? args.pattern
    if (typeof preferred === 'string' && preferred.trim() !== '') {
      return preferred.split('\n')[0].slice(0, 140)
    }
  } catch {
    /* 不是 JSON：直接截断原文 */
  }
  return raw.split('\n')[0].slice(0, 140)
}

/** 把一条 wire event 映射成手机端的一行进度；不关心的类型返回 null。 */
function toMessage(event) {
  if (event === null || typeof event !== 'object') return null
  const data = event.data ?? {}
  const at = typeof event.time === 'number' ? event.time : Date.now()

  switch (event.type) {
    case 'user/message': {
      const text = textOf(data.content)
      return text.trim() === '' ? null : { role: 'user', text, at }
    }
    case 'assistant/message': {
      const text = textOf(data.message?.content)
      return text.trim() === '' ? null : { role: 'assistant', text, at }
    }
    case 'tool/call': {
      return {
        role: 'tool',
        tool: typeof data.name === 'string' && data.name !== '' ? data.name : '工具',
        toolStatus: summarizeArguments(data),
        at,
      }
    }
    case 'approval/asked': {
      return { role: 'status', text: `等待你在电脑上确认：${data.toolName ?? '操作'}`, at }
    }
    default:
      return null
  }
}

function toSessionSummary(summary) {
  const values = summary?.projections?.values ?? {}
  const title = typeof values.title === 'string' ? values.title : ''
  const meta = values.sessionListMetadata
  return {
    id: summary.sessionId,
    title,
    workspace: typeof summary.cwd === 'string' ? summary.cwd : '',
    status: summary.running === true ? 'running' : 'idle',
    preview: '',
    updatedAt: typeof summary.updatedAt === 'number'
      ? summary.updatedAt
      : (typeof meta?.lastPromptAt === 'number' ? meta.lastPromptAt : 0),
    pending: 0,
  }
}

/** 一次被动的状态读取；读不到就当作 idle。 */
async function readState(sessions, sessionId) {
  try {
    return await sessions.state({ sessionId }, AbortSignal.timeout(8000))
  } catch {
    return undefined
  }
}

function statusOf(state) {
  if (state === undefined) return 'idle'
  if (Array.isArray(state.pendingInput) && state.pendingInput.length > 0) return 'waiting'
  return state.running === true ? 'running' : 'idle'
}

/* ── 可见性：与桌面 GUI 保持一致 ──────────────────────────────────── */

/**
 * 桌面 GUI 的会话列表只展示「属于某个工作区、且未被归档」的会话。
 * sessionController.list() 返回的是整个会话库，因此这里按持久化的工作区导航数据过滤。
 * 读不到就退回不过滤，宁可多显示也不让列表变空。
 */
async function readWorkspaceRoster() {
  try {
    const raw = JSON.parse(await readFile(join(dshHome(), 'storages', 'workspace.json'), 'utf8'))
    const tables = raw?.tables?.workspaces ?? {}
    const visible = new Set()
    const titles = new Map()
    const workspaces = []
    for (const [workspaceId, workspace] of Object.entries(tables)) {
      const title = typeof workspace?.title === 'string' ? workspace.title : ''
      const sessionIds = Array.isArray(workspace?.sessionIds) ? workspace.sessionIds : []
      for (const sessionId of sessionIds) {
        visible.add(sessionId)
        titles.set(sessionId, title)
      }
      workspaces.push({ id: workspaceId, title, count: sessionIds.length })
    }
    const archived = new Set(Array.isArray(raw?.global?.archivedSessionIds) ? raw.global.archivedSessionIds : [])
    const defaultWorkspaceId = typeof raw?.global?.defaultWorkspaceId === 'string'
      ? raw.global.defaultWorkspaceId
      : (workspaces[0]?.id ?? '')
    return { visible, archived, titles, workspaces, defaultWorkspaceId }
  } catch {
    return undefined
  }
}

/** 会话库 → GUI 里能看到的那部分。 */
async function listVisible(sessions) {
  const value = await sessions.list({}, AbortSignal.timeout(15000))
  const items = Array.isArray(value?.items) ? value.items : []
  const roster = await readWorkspaceRoster()
  const kept = items.filter((item) => {
    if (item?.origin === 'subagent') return false
    // 从未使用过的空会话：桌面端也不展示，没有必要塞给手机。
    // 例外：从手机新建的会话（还没发第一条消息），要让手机能立刻打开它
    if (item?.blank === true && !hubCreated.has(item.sessionId)) return false
    if (roster === undefined) return true
    return roster.visible.has(item.sessionId) && !roster.archived.has(item.sessionId)
  })

  // 有提问在等手机回答的会话：列表上直接标成「等待你确认」
  const waiting = new Set()
  for (const entry of pendingQuestions.values()) {
    waiting.add(entry.sessionId)
  }

  // 没有标题的会话，用它的第一条用户指令兜底（结果永久缓存，每次最多补 30 个）
  const budget = { left: 30 }
  const rows = []
  for (const item of kept) {
    const row = toSessionSummary(item)
    if (row.title === '') {
      row.title = await resolveFallbackTitle(sessions, item.sessionId, budget)
    }
    row.workspaceTitle = roster?.titles.get(item.sessionId) ?? ''
    if (waiting.has(item.sessionId)) {
      row.status = 'waiting'
    }
    rows.push(row)
  }
  return rows
}

/** sessionId → 兜底标题（'' 表示查过了但没有可用文案）。 */
const fallbackTitles = new Map()

async function resolveFallbackTitle(sessions, sessionId, budget) {
  const cached = fallbackTitles.get(sessionId)
  if (cached !== undefined) return cached
  if (budget.left <= 0) return ''
  budget.left -= 1

  let title = ''
  try {
    const page = await sessions.events(
      { address: { kind: 'session', sessionId }, maxMessages: 40 },
      AbortSignal.timeout(8000),
    )
    for (const record of page?.records ?? []) {
      const event = record?.event
      if (event?.type !== 'user/message') continue
      const text = textOf(event.data?.content).replace(/\s+/g, ' ').trim()
      if (text !== '') {
        title = text.slice(0, 40)
        break
      }
    }
  } catch {
    /* 冷会话读不到就先留空，下次再试 */
    return ''
  }
  fallbackTitles.set(sessionId, title)
  return title
}

/* ── 额度（Platform 钱包余额） ─────────────────────────────────────── */

const balanceCache = { at: 0, value: undefined }
const BALANCE_TTL_MS = 30_000

/** 把 "12.3400"、"0E-16" 这类十进制字符串相加，展示到分。 */
function addAmounts(values) {
  let total = 0
  for (const value of values) {
    const number = Number(value)
    if (Number.isFinite(number)) total += number
  }
  return total.toFixed(2)
}

async function readBalance(ctx) {
  const now = Date.now()
  if (balanceCache.value !== undefined && now - balanceCache.at < BALANCE_TTL_MS) {
    return balanceCache.value
  }

  let result
  const account = typeof ctx.get === 'function' ? ctx.get('deepseekAccount') : undefined
  if (account === undefined || typeof account?.getBalance !== 'function') {
    result = { ok: false, reason: 'unavailable' }
  } else {
    try {
      const outcome = await account.getBalance({
        version: BRIDGE_VERSION,
        locale: 'zh-CN',
        timezoneOffsetSeconds: -new Date().getTimezoneOffset() * 60,
      })
      if (outcome === null || outcome === undefined) {
        result = { ok: false, reason: 'signed-out' }
      } else if (outcome.status !== 'ready') {
        result = { ok: false, reason: 'failed' }
      } else {
        const wallets = Array.isArray(outcome.value) ? outcome.value : []
        const bonusWallets = Array.isArray(outcome.bonusWallets) ? outcome.bonusWallets : []
        const currency = wallets[0]?.currency ?? bonusWallets[0]?.currency ?? 'CNY'
        result = {
          ok: true,
          currency,
          recharge: addAmounts(wallets.map((wallet) => wallet.balance)),
          bonus: addAmounts(bonusWallets.map((wallet) => wallet.balance)),
          total: addAmounts([...wallets, ...bonusWallets].map((wallet) => wallet.balance)),
          fetchedAt: now,
        }
      }
    } catch (error) {
      result = { ok: false, reason: 'error', message: String(error?.message ?? error) }
    }
  }

  balanceCache.at = now
  balanceCache.value = result
  return result
}

/* ── 用户提问：把等待中的提问转给手机，并接住手机的回答 ─────────── */

/** 少量运行时诊断信息，便于排查"手机没看到提问"这类问题（/v1/debug 可读）。 */
const debugInfo = {
  calls: 0,
  lastKeys: [],
  lastHasAgent: false,
  lastSessionId: '',
  lastError: '',
  pending: 0,
}

/** callId → { sessionId, questions, answer(answers) } */
const pendingQuestions = new Map()
/** 正在监听 SSE 的手机：{ sessionId, write } */
const questionStreams = new Set()
/** 从手机新建、还空着的会话：临时允许出现在列表里 */
const hubCreated = new Set()

/** 用 callId（或该会话第一个待答提问）把答案交回给等待中的提问。 */
function answerPending(callId, answers, sessionId) {
  let entry
  if (callId !== '') entry = pendingQuestions.get(callId)
  if (!entry && sessionId) entry = [...pendingQuestions.values()].find((item) => item.sessionId === sessionId)
  if (!entry) {
    return { ok: false, error: '这个提问已经不在等待状态（可能已在电脑上回答，或已超时）' }
  }
  entry.answer({ answers })
  return { ok: true }
}

function questionsOf(sessionId) {
  const out = []
  for (const entry of pendingQuestions.values()) {
    if (entry.sessionId !== sessionId) continue
    out.push({ callId: entry.callId, questions: entry.questions })
  }
  return out
}

function publishQuestion(sessionId, payload) {
  for (const stream of questionStreams) {
    if (stream.sessionId === sessionId) {
      stream.write('question', payload)
    }
  }
}

/**
 * 注册成应答器：手机和电脑谁先给答案就用谁的。
 * 用 prepend 保证排在 Web 应答器之前，否则下游一旦阻塞就拿不到请求。
 */
function registerAnswerer(ctx) {
  ctx.on('user-questions/request', async (request, next) => {
    let nextCalled = false
    const downstreamOf = () => {
      nextCalled = true
      return next()
    }
    try {
      debugInfo.calls += 1
      debugInfo.lastKeys = Object.keys(request ?? {})
      debugInfo.lastHasAgent = Boolean(request?.agent)
      const sessionId = request?.agent?.session?.id ?? request?.agent?.id
      debugInfo.lastSessionId = sessionId ?? ''
      // 旧版 ask_user_question 工具（blocking 形式）不带 wait.callId，自己生成一个当登记键
      const callId = request?.wait?.callId
        ?? `ask-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`
      if (!sessionId) {
        return downstreamOf()
      }

      let deliver = () => {}
      let answered = null
      const phoneAnswer = new Promise((resolve) => {
        deliver = (value) => {
          answered = value
          resolve('phone')
        }
      })

      const entry = {
        callId,
        sessionId,
        questions: request.questions ?? [],
        answer: deliver,
      }
      pendingQuestions.set(callId, entry)
      publishQuestion(sessionId, { callId, questions: entry.questions })

      const close = () => {
        pendingQuestions.delete(callId)
        publishQuestion(sessionId, { callId, closed: true })
      }
      request.signal?.addEventListener('abort', () => deliver(null), { once: true })

      const downstream = downstreamOf().then(
        (value) => ({ value }),
        (error) => ({ error }),
      )

      await Promise.race([phoneAnswer, downstream])
      if (answered) {
        close()
        return answered
      }

      const settled = await downstream
      close()
      if (settled.error) {
        if (answered) {
          return answered
        }
        if (request?.signal?.aborted) {
          // 提问被取消：原样抛出，绝不再调一次 next()，否则会留下永不结束的监听
          throw settled.error
        }
        // 没有下游应答器（比如桌面端没开）：交给手机，直到提问被取消
        await phoneAnswer
        if (answered) {
          return answered
        }
        throw settled.error
      }
      return settled.value
    } catch (error) {
      // 兜底：绝不因为桥接出错而挡住电脑端的问答
      debugInfo.lastError = String(error?.message ?? error)
      ctx.logger?.warn?.('[mobile-bridge] 提问转发失败：%s', error?.message ?? error)
      if (nextCalled) {
        throw error
      }
      return downstreamOf()
    }
  }, true)
}

/* ── 插件主体 ───────────────────────────────────────────────────────── */

export function apply(ctx, rawConfig) {
  const config = { ...DEFAULTS, ...(rawConfig ?? {}) }
  const sessions = ctx.sessionController
  registerAnswerer(ctx)

  // 令牌与监听都是异步的；任何失败都只记日志，绝不让整个 profile 起不来。
  ctx.effect(async () => {
    try {
      return await startBridge(ctx, config, sessions)
    } catch (error) {
      ctx.logger?.warn?.('[mobile-bridge] 启动失败，桥接未启用：%s', error?.message ?? error)
      console.warn('[mobile-bridge] 启动失败，桥接未启用：', error)
      return () => {}
    }
  }, 'mobile-bridge: http listener')
}

async function startBridge(ctx, config, sessions) {
  {
    const pairing = await loadOrCreatePairing()

    const server = createServer((req, res) => {
      handle(req, res, sessions, pairing.token, ctx).catch((error) => {
        ctx.logger?.warn?.('[mobile-bridge] request failed: %s', error)
        if (res.headersSent) res.destroy()
        else json(res, 500, { ok: false, error: String(error?.message ?? error) })
      })
    })
    server.on('clientError', (_error, socket) => socket.destroy())

    const port = await listenWithRetry(server, config, ctx)
    const addresses = localAddresses(config.host)
    const lan = addresses[0].addr
    const info = {
      ...pairing,
      host: lan,
      port,
      addresses,
      url: `dshmobile://pair?host=${encodeURIComponent(lan)}&port=${port}&token=${encodeURIComponent(pairing.token)}`,
      machine: hostname(),
      updatedAt: new Date().toISOString(),
    }
    await writePairing(info)

    // 配了中继的话，把地址也写进配对信息，方便手机端照抄
    try {
      const relay = JSON.parse(await readFile(join(dshHome(), 'mobile-bridge', 'relay.json'), 'utf8'))
      if (typeof relay?.url === 'string' && relay.url.trim() !== '') {
        await writePairing({ ...info, relayUrl: relay.url.trim() })
      }
    } catch {
      /* 没有中继配置 */
    }

    ctx.logger?.info?.('[mobile-bridge] listening on %s:%s', config.host, port)
    console.log(
      `[mobile-bridge] 手机配对：${info.url}\n`
      + `[mobile-bridge] 也可以手填 地址=${lan} 端口=${port} 配对码=${info.token}`,
    )

    // 如果配了公网中继（~/.dsh/mobile-bridge/relay.json），主动连上去
    const localHost = config.host === '0.0.0.0' || config.host === '::' ? '127.0.0.1' : config.host
    const stopRelay = startRelayLink({
      dshHome: dshHome(),
      localHost,
      localPort: port,
      log: (message) => ctx.logger?.info?.(message),
    })

    // 如果配了中心 API（~/.dsh/mobile-bridge/hub.json），每 3 秒同步一次（回合制轮询）
    const stopHub = startHubSync({
      dshHome: dshHome(),
      sessions,
      version: BRIDGE_VERSION,
      machineName: hostname,
      answerPending,
      helpers: {
        listVisible,
        toMessage,
        questionsOf,
        readBalance: () => readBalance(ctx),
        readWorkspaceRoster,
        markCreated: (id) => {
          if (id) hubCreated.add(id)
        },
      },
      log: (message) => ctx.logger?.info?.(message),
    })

    // 同步释放：不能用 await server.close()——手机端会自动重连 SSE，
    // 新连接会让 close 永远等不到回调，进而把 HMR 事务卡死。
    return () => {
      stopHub()
      stopRelay()
      server.closeAllConnections?.()
      server.close(() => {})
    }
  }
}

async function listenWithRetry(server, config, ctx) {
  let lastError
  const attempts = config.port === 0 ? 1 : Math.max(1, config.maxPortProbes)
  for (let index = 0; index < attempts; index++) {
    const port = config.port === 0 ? 0 : config.port + index
    try {
      await new Promise((resolve, reject) => {
        const onError = (error) => {
          server.off('listening', onListening)
          reject(error)
        }
        const onListening = () => {
          server.off('error', onError)
          resolve()
        }
        server.once('error', onError)
        server.once('listening', onListening)
        server.listen(port, config.host)
      })
      return server.address().port
    } catch (error) {
      lastError = error
      if (error?.code !== 'EADDRINUSE') break
      ctx.logger?.warn?.('[mobile-bridge] port %s busy, trying next', port)
    }
  }
  throw lastError ?? new Error('listen failed')
}

/* ── 路由 ──────────────────────────────────────────────────────────── */

async function handle(req, res, sessions, token, ctx) {
  const url = new URL(req.url ?? '/', 'http://bridge.invalid')

  if (!tokenMatches(token, bearerOf(req, url))) {
    return json(res, 401, { ok: false, error: 'unauthorized' })
  }

  const parts = url.pathname.split('/').filter(Boolean)
  if (parts[0] !== 'v1') return json(res, 404, { ok: false, error: 'not found' })

  if (req.method === 'GET' && parts[1] === 'ping' && parts.length === 2) {
    let count = 0
    try {
      count = (await listVisible(sessions)).length
    } catch {
      /* 列表失败不影响 ping */
    }
    return json(res, 200, {
      ok: true,
      name: BRIDGE_NAME,
      version: BRIDGE_VERSION,
      machine: hostname(),
      sessions: count,
    })
  }

  if (req.method === 'GET' && parts[1] === 'sessions' && parts.length === 2) {
    return json(res, 200, { sessions: await listVisible(sessions) })
  }

  if (req.method === 'GET' && parts[1] === 'balance' && parts.length === 2) {
    return json(res, 200, await readBalance(ctx))
  }

  if (req.method === 'GET' && parts[1] === 'debug' && parts.length === 2) {
    return json(res, 200, { ...debugInfo, pending: pendingQuestions.size })
  }

  if (req.method === 'GET' && parts[1] === 'workspaces' && parts.length === 2) {
    const roster = await readWorkspaceRoster()
    return json(res, 200, {
      workspaces: roster?.workspaces ?? [],
      defaultWorkspaceId: roster?.defaultWorkspaceId ?? '',
    })
  }

  // 新建会话：不指定工作区时落到默认工作区
  if (req.method === 'POST' && parts[1] === 'sessions' && parts.length === 2) {
    const body = (await readJsonBody(req)) ?? {}
    const request = {}
    if (typeof body.workspaceId === 'string' && body.workspaceId !== '') {
      request.workspaceId = body.workspaceId
    } else {
      const roster = await readWorkspaceRoster()
      if (roster?.defaultWorkspaceId) request.workspaceId = roster.defaultWorkspaceId
      else if (typeof body.cwd === 'string' && body.cwd !== '') request.cwd = body.cwd
    }
    const created = await sessions.create(request)
    return json(res, 200, { ok: true, id: created.sessionId, agentPreset: created.agentPreset ?? '' })
  }

  const sessionId = parts[2] ? decodeURIComponent(parts[2]) : undefined
  const tail = parts[3]

  if (!sessionId) return json(res, 404, { ok: false, error: 'not found' })

  if (req.method === 'GET' && tail === undefined) {
    const page = await sessions.events(
      { address: { kind: 'session', sessionId }, maxMessages: 80 },
      AbortSignal.timeout(20000),
    )
    const records = Array.isArray(page?.records) ? page.records : []
    const messages = records.map((record) => toMessage(record.event)).filter(Boolean)
    const state = await readState(sessions, sessionId)
    return json(res, 200, {
      session: {
        id: sessionId,
        title: '',
        workspace: '',
        status: statusOf(state),
        preview: '',
        updatedAt: Date.now(),
        pending: Array.isArray(state?.pendingInput) ? state.pendingInput.length : 0,
      },
      messages,
      cursor: String(page?.cursor ?? ''),
      questions: questionsOf(sessionId),
    })
  }

  if (req.method === 'GET' && tail === 'stream') {
    return streamSession(req, res, sessions, sessionId, ctx)
  }

  if (req.method === 'POST' && tail === 'prompt') {
    // 图片走 base64，body 上限放宽到 32MB
    const body = await readJsonBody(req, 32 * 1024 * 1024)
    const text = typeof body?.text === 'string' ? body.text.trim() : ''
    const images = Array.isArray(body?.images) ? body.images : []

    const content = []
    if (text !== '') content.push({ type: 'text', text })
    for (const image of images) {
      if (!image || typeof image.data !== 'string' || image.data === '') continue
      const mediaType = typeof image.mediaType === 'string' ? image.mediaType : 'image/jpeg'
      const part = { type: 'image', mediaType, data: image.data }
      if (typeof image.name === 'string' && image.name !== '') part.name = image.name
      content.push(part)
    }
    if (content.length === 0) {
      return json(res, 400, { ok: false, error: 'empty text' })
    }

    await sessions.prompt({
      requestId: randomUUID(),
      sessionId,
      mode: body?.mode === 'steer' ? 'steer' : 'queue',
      content,
      clientTimeZone: Intl.DateTimeFormat().resolvedOptions().timeZone,
    }, AbortSignal.timeout(60000))
    return json(res, 200, { ok: true, accepted: true })
  }

  if (req.method === 'POST' && tail === 'answer') {
    const body = (await readJsonBody(req)) ?? {}
    const callId = typeof body.callId === 'string' ? body.callId : ''
    const answers = Array.isArray(body.answers) ? body.answers : []
    let entry
    if (callId !== '') {
      entry = pendingQuestions.get(callId)
    } else {
      entry = [...pendingQuestions.values()].find((item) => item.sessionId === sessionId)
    }
    if (!entry) {
      return json(res, 409, {
        ok: false,
        error: '这个提问已经不在等待状态（可能已在电脑上回答，或已超时）',
      })
    }
    entry.answer({ answers })
    return json(res, 200, { ok: true })
  }

  if (req.method === 'POST' && tail === 'cancel') {
    sessions.cancel({ sessionId })
    return json(res, 200, { ok: true })
  }

  return json(res, 404, { ok: false, error: 'not found' })
}

async function streamSession(req, res, sessions, sessionId, ctx) {
  const abort = new AbortController()

  res.writeHead(200, {
    'content-type': 'text/event-stream; charset=utf-8',
    'cache-control': 'no-cache, no-transform',
    connection: 'keep-alive',
    'x-accel-buffering': 'no',
  })
  res.write(': connected\n\n')

  const write = (event, data) => {
    if (res.writableEnded) return
    res.write(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`)
  }

  // 订阅这路上的提问：先补发当前还在等待的，之后随推送
  const questionStream = { sessionId, write }
  questionStreams.add(questionStream)
  for (const question of questionsOf(sessionId)) {
    write('question', question)
  }

  const heartbeat = setInterval(() => {
    if (!res.writableEnded) res.write(': ping\n\n')
  }, 15000)

  // 状态轮询：只推变化，避免手机端频繁重绘
  let lastStatus
  const pollStatus = async () => {
    const state = await readState(sessions, sessionId)
    const status = statusOf(state)
    const pending = Array.isArray(state?.pendingInput) ? state.pendingInput.length : 0
    if (status !== lastStatus) {
      lastStatus = status
      write('status', {
        session: {
          id: sessionId,
          title: '',
          workspace: '',
          status,
          preview: '',
          updatedAt: Date.now(),
          pending,
        },
      })
    }
  }
  await pollStatus()
  const poller = setInterval(() => { pollStatus().catch(() => {}) }, 2500)

  res.on('close', () => {
    clearInterval(heartbeat)
    clearInterval(poller)
    questionStreams.delete(questionStream)
    abort.abort()
  })

  try {
    for await (const frame of sessions.observeEvent(
      { address: { kind: 'session', sessionId } },
      abort.signal,
    )) {
      if (frame?.type === 'ready') continue
      if (frame?.type !== 'event') continue
      const message = toMessage(frame.event)
      if (message !== null) {
        write('append', { message, cursor: String(frame.event?.seq ?? '') })
      }
    }
  } catch (error) {
    if (!abort.signal.aborted) {
      write('error', { message: String(error?.message ?? error) })
      ctx.logger?.warn?.('[mobile-bridge] stream ended: %s', error)
    }
  } finally {
    clearInterval(heartbeat)
    clearInterval(poller)
    if (!res.writableEnded) res.end()
  }
}
