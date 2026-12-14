'use strict'
// 用假 ctx 跑通手机桥的全部路由与 SSE，验证完再考虑装进真实 DSH。
import { mkdtempSync, readFileSync, existsSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { pathToFileURL } from 'node:url'

const home = mkdtempSync(join(tmpdir(), 'dsh-bridge-selftest-'))
process.env.DSH_HOME = home

const bundle = pathToFileURL('D:/Dev/android/dsh-mobile/plugin/index.js').href
const mod = await import(bundle)

/* ── 假会话数据 ─────────────────────────────────────────────────────── */

const now = Date.now()
const records = [
  { type: 'event', event: { type: 'user/message', seq: 1, time: now - 5000, data: { role: 'user', content: [{ type: 'text', text: '帮我看下构建为什么失败' }] } } },
  { type: 'event', event: { type: 'tool/call', seq: 2, time: now - 4000, data: { turn: 1, step: 1, callId: 'c1', name: 'pwsh', arguments: '{"command":"gradlew assembleDebug","description":"Build the app"}' } } },
  { type: 'event', event: { type: 'assistant/message', seq: 3, time: now - 3000, data: { turn: 1, step: 1, message: { role: 'assistant', content: [{ type: 'text', text: '编译通过了，但 APK 没有签名。' }] } } } },
]

let queueWaiter = null
let closed = false

async function* observeEvent(_request, signal) {
  yield { type: 'ready' }
  while (!signal.aborted && !closed) {
    const item = await new Promise((resolve) => { queueWaiter = resolve })
    if (item === null) return
    yield item
  }
}

const prompts = []

const sessionController = {
  async list() {
    return {
      items: [
        { sessionId: 'session-1', updatedAt: now, running: true, blank: false, cwd: 'D:\\Dev\\android', projections: { kind: 'sequenced', asOfSeq: 3, values: { title: '安卓端会话列表' } } },
        { sessionId: 'session-2', updatedAt: now - 99999, running: false, blank: false, cwd: 'D:\\Dev\\android\\bridge', projections: { kind: 'cached', asOfSeq: 1, values: {} } },
      ],
    }
  },
  async events() {
    return { records, hasMore: false, cursor: 3 }
  },
  async state() {
    return { cursor: 3, active: true, running: true, queue: [], pendingInput: [] }
  },
  async prompt(request) {
    prompts.push(request)
    return { accepted: true }
  },
  cancel() {
    return {}
  },
  observeEvent,
}

/* ── 假 ctx ─────────────────────────────────────────────────────────── */

const disposers = []
const handlers = new Map()
const ctx = {
  logger: {
    info: (msg) => console.log('[info]', msg),
    warn: (msg) => console.warn('[warn]', msg),
    debug: () => {},
  },
  on: (event, handler) => {
    handlers.set(event, handler)
  },
  get: (key) => (key === 'deepseekAccount' ? {
    async getBalance() {
      return {
        status: 'ready',
        value: [{ currency: 'CNY', balance: '10.50' }],
        bonusWallets: [{ currency: 'CNY', balance: '2.2500' }],
      }
    },
  } : undefined),
  effect: (fn) => {
    const result = fn()
    Promise.resolve(result).then((dispose) => {
      if (typeof dispose === 'function') disposers.push(dispose)
    })
  },
  sessionController,
}

/* ── 运行 ───────────────────────────────────────────────────────────── */

mod.apply(ctx, { host: '127.0.0.1', port: 8721 })

const pairingPath = join(home, 'mobile-bridge', 'pairing.json')
let pairing = null
for (let i = 0; i < 60 && pairing === null; i++) {
  await new Promise((r) => setTimeout(r, 100))
  if (existsSync(pairingPath)) {
    try { pairing = JSON.parse(readFileSync(pairingPath, 'utf8')) } catch { pairing = null }
  }
}
if (pairing === null) { console.error('FAIL 配对文件没有生成'); process.exit(1) }
console.log('pairing =', JSON.stringify({ host: pairing.host, port: pairing.port, url: pairing.url }))

const base = `http://127.0.0.1:${pairing.port}/v1/`
const auth = { authorization: `Bearer ${pairing.token}` }
let failures = 0
const check = (label, condition, extra = '') => {
  console.log(`${condition ? 'PASS' : 'FAIL'}  ${label}${extra ? '  ' + extra : ''}`)
  if (!condition) failures++
}

const noAuth = await fetch(`${base}ping`)
check('无令牌返回 401', noAuth.status === 401, `status=${noAuth.status}`)

const badAuth = await fetch(`${base}ping`, { headers: { authorization: 'Bearer nope' } })
check('错误令牌返回 401', badAuth.status === 401, `status=${badAuth.status}`)

const ping = await (await fetch(`${base}ping`, { headers: auth })).json()
check('ping 返回桥接信息', ping.ok === true && ping.name === 'dsh-mobile-bridge', JSON.stringify(ping))

const list = await (await fetch(`${base}sessions`, { headers: auth })).json()
check('会话列表有标题与运行状态',
  list.sessions.length === 2 && list.sessions[0].title === '安卓端会话列表' && list.sessions[0].status === 'running',
  JSON.stringify(list.sessions.map((s) => [s.id, s.title, s.status])))

const balance = await (await fetch(`${base}balance`, { headers: auth })).json()
check('额度 = 充值 + 赠送', balance.ok === true && balance.total === '12.75' && balance.currency === 'CNY',
  JSON.stringify({ total: balance.total, recharge: balance.recharge, bonus: balance.bonus }))

const detail = await (await fetch(`${base}sessions/session-1`, { headers: auth })).json()
check('会话快照把事件映射成三种消息',
  detail.messages.length === 3
  && detail.messages[0].role === 'user'
  && detail.messages[1].role === 'tool' && detail.messages[1].toolStatus === 'Build the app'
  && detail.messages[2].role === 'assistant',
  JSON.stringify(detail.messages.map((m) => m.role + ':' + (m.text || m.tool))))

// SSE
const sse = await fetch(`${base}sessions/session-1/stream?cursor=3`, { headers: auth })
check('SSE 建连成功', sse.status === 200 && (sse.headers.get('content-type') ?? '').includes('text/event-stream'))
const reader = sse.body.getReader()
const decoder = new TextDecoder()
let buffered = ''
const readUntil = async (needle, timeoutMs = 4000) => {
  const started = Date.now()
  while (Date.now() - started < timeoutMs) {
    if (buffered.includes(needle)) return true
    const { value, done } = await reader.read()
    if (done) break
    buffered += decoder.decode(value, { stream: true })
  }
  return buffered.includes(needle)
}
const gotStatus = await readUntil('event: status')
check('SSE 先推送会话状态', gotStatus, buffered.split('\n').slice(0, 6).join(' | '))

queueWaiter?.({ type: 'event', event: { type: 'assistant/message', seq: 4, time: Date.now(), data: { message: { role: 'assistant', content: [{ type: 'text', text: '正在补签名配置…' }] } } } })
const gotAppend = await readUntil('正在补签名配置')
check('SSE 实时推送新进度', gotAppend)

const prompt = await (await fetch(`${base}sessions/session-1/prompt`, {
  method: 'POST',
  headers: { ...auth, 'content-type': 'application/json' },
  body: JSON.stringify({ text: '顺便把 release 签名也配好' }),
})).json()
check('提交指令被接受', prompt.ok === true && prompts.length === 1)
check('指令落到 sessionController.prompt',
  prompts[0]?.sessionId === 'session-1'
  && prompts[0]?.mode === 'queue'
  && prompts[0]?.content?.[0]?.text === '顺便把 release 签名也配好',
  JSON.stringify(prompts[0]?.content))

/* ── 提问：手机端应能看到并回答 ─────────────────────────────────────── */

const questionHandler = handlers.get('user-questions/request')
check('注册了提问应答器', typeof questionHandler === 'function')

const questionPayload = {
  id: 'choice',
  question: '今天先做哪个？',
  options: [{ label: '会话列表' }, { label: '额度显示' }],
}
const aborter = new AbortController()
const never = new Promise(() => {})   // 桌面端一直不回答
const phoneAnswered = questionHandler(
  {
    agent: { session: { id: 'session-1' } },
    wait: { callId: 'q-1' },
    questions: [questionPayload],
    signal: aborter.signal,
  },
  () => never,
)

const gotQuestion = await readUntil('event: question')
check('提问被推送到手机', gotQuestion, buffered.includes('今天先做哪个') ? '含问题文本' : '缺问题文本')

const answerResponse = await fetch(`${base}sessions/session-1/answer`, {
  method: 'POST',
  headers: { ...auth, 'content-type': 'application/json' },
  body: JSON.stringify({ callId: 'q-1', answers: [{ id: 'choice', selected: ['额度显示'] }] }),
})
check('回答接口接受提交', answerResponse.status === 200, 'status=' + answerResponse.status)

const phoneResult = await Promise.race([phoneAnswered, new Promise((r) => setTimeout(() => r('TIMEOUT'), 3000))])
check('应答器把手机答案交回给服务',
  phoneResult !== 'TIMEOUT' && phoneResult?.answers?.[0]?.selected?.[0] === '额度显示',
  JSON.stringify(phoneResult))

const passthrough = await questionHandler(
  {
    agent: { session: { id: 'session-1' } },
    wait: { callId: 'q-2' },
    questions: [questionPayload],
    signal: new AbortController().signal,
  },
  async () => ({ answers: [{ id: 'choice', selected: ['会话列表'] }] }),
)
check('电脑端先答时原样透传',
  passthrough?.answers?.[0]?.selected?.[0] === '会话列表',
  JSON.stringify(passthrough))

const missing = await fetch(`${base}sessions/session-1/answer`, {
  method: 'POST',
  headers: { ...auth, 'content-type': 'application/json' },
  body: JSON.stringify({ callId: 'nope', answers: [] }),
})
check('已结束的提问返回 409', missing.status === 409, 'status=' + missing.status)

// 插件清单必须能被 JSON 解析：PowerShell 的 Set-Content -Encoding UTF8 会写入 BOM，
// 而 DSH 读取 package.json 时不做 BOM 容忍，整个 bundle 会被丢掉。
let manifestOk = false
try {
  const manifestText = readFileSync(new URL('../plugin/package.json', import.meta.url), 'utf8')
  manifestOk = !manifestText.startsWith('\uFEFF') && JSON.parse(manifestText).name === 'dsh-mobile-bridge'
} catch {
  manifestOk = false
}
check('插件 package.json 无 BOM 且可解析', manifestOk)

await reader.cancel()
closed = true
queueWaiter?.(null)

for (const dispose of disposers) await dispose()
console.log(failures === 0 ? '\nALL PASS' : `\n${failures} FAILED`)
process.exit(failures === 0 ? 0 : 1)
