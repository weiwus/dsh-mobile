/**
 * 中心 API 端到端自测：假 ctx 起插件（含 hub 同步器）→ 真 Laravel 服务。
 *
 * 需要环境变量：
 *   HUB_URL=http://127.0.0.1:8931
 *   HUB_DESKTOP_TOKEN=…   HUB_MOBILE_TOKEN=…
 * 跑法：node tools/hub-selftest.mjs
 */
import { mkdtempSync, mkdirSync, readFileSync, writeFileSync, existsSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const here = fileURLToPath(new URL('.', import.meta.url))
const HUB_URL = (process.env.HUB_URL || 'http://127.0.0.1:8931').replace(/\/+$/, '')
const DT = process.env.HUB_DESKTOP_TOKEN || ''
const MT = process.env.HUB_MOBILE_TOKEN || ''
if (!DT || !MT) { console.error('缺少 HUB_DESKTOP_TOKEN / HUB_MOBILE_TOKEN'); process.exit(1) }

const home = mkdtempSync(join(tmpdir(), 'dsh-hub-test-'))
process.env.DSH_HOME = home
mkdirSync(join(home, 'mobile-bridge'), { recursive: true })
writeFileSync(join(home, 'mobile-bridge', 'hub.json'), JSON.stringify({ url: HUB_URL, token: DT }))

const failures = []
const check = (label, ok, extra = '') => {
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${label}${extra ? '  ' + extra : ''}`)
  if (!ok) failures.push(label)
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const mh = { authorization: `Bearer ${MT}`, 'content-type': 'application/json' }
const getJson = async (path) => (await fetch(HUB_URL + path, { headers: mh })).json()
const postJson = async (path, body) => (await fetch(HUB_URL + path, { method: 'POST', headers: mh, body: JSON.stringify(body ?? {}) })).json()

/* 假 ctx */
const now = Date.now()
const promptCalls = []
let questionHandler = null
const sessionController = {
  async list() {
    return { items: [{
      sessionId: 's-hub-1', updatedAt: now, running: false, blank: false, cwd: 'D:\\x', origin: 'user',
      projections: { values: { title: 'Hub 自测会话' } },
    }] }
  },
  async events() {
    return { records: [
      { type: 'event', event: { type: 'user/message', seq: 1, time: now, data: { role: 'user', content: [{ type: 'text', text: '你好' }] } } },
      { type: 'event', event: { type: 'assistant/message', seq: 2, time: now, data: { message: { role: 'assistant', content: [{ type: 'text', text: '你好，我在。' }] } } } },
    ], hasMore: false, cursor: 2 }
  },
  async state() { return { cursor: 2, active: true, running: false, queue: [], pendingInput: [] } },
  async prompt(request) { promptCalls.push(request); return { accepted: true } },
  cancel() { return {} },
  async create() { return { sessionId: 's-new' } },
  async *observeEvent(_r, signal) { yield { type: 'ready' }; while (!signal.aborted) await sleep(1000) },
}
const disposers = []
const ctx = {
  logger: { info: () => {}, warn: (...a) => console.warn('[warn]', ...a), debug: () => {} },
  on: (name, handler) => { if (name === 'user-questions/request') questionHandler = handler },
  get: () => undefined,
  effect: (fn) => {
    const result = fn()
    Promise.resolve(result).then((dispose) => { if (typeof dispose === 'function') disposers.push(dispose) })
  },
  sessionController,
}

const mod = await import(pathToFileURL(join(here, '..', 'plugin', 'index.js')).href)
mod.apply(ctx, { host: '127.0.0.1', port: 8722 })

/* 1. 等 hub 同步上来 */
let listed = null
for (let i = 0; i < 100; i++) {
  await sleep(300)
  const data = await getJson('/api/v1/sessions')
  if ((data.sessions ?? []).some((s) => s.id === 's-hub-1')) { listed = data.sessions; break }
}
check('电脑同步 → 手机能看到会话', Boolean(listed), JSON.stringify((listed ?? []).map((s) => [s.id, s.title, s.status])))
const snap = await getJson('/api/v1/sessions/s-hub-1')
check('手机能读到快照消息', (snap.messages ?? []).length === 2 && snap.messages[1].text === '你好，我在。', JSON.stringify(snap.messages?.map((m) => m.text)))

/* 2. 手机发指令 → 电脑执行 */
const send = await postJson('/api/v1/sessions/s-hub-1/prompt', { text: '来自 Hub 的指令' })
check('手机提交指令', send.ok === true)
for (let i = 0; i < 60 && promptCalls.length === 0; i++) await sleep(300)
check('插件执行了 prompt', promptCalls.length === 1 && promptCalls[0].content?.[0]?.text === '来自 Hub 的指令', JSON.stringify(promptCalls[0]?.content?.[0]))

/* 3. 电脑发起提问 → 手机看到并回答 */
const unknown = new Promise(() => {})
const pending = questionHandler({
  questions: [{ id: 'q1', question: '选哪个？', options: [{ label: 'A' }, { label: 'B' }] }],
  agent: { session: { id: 's-hub-1' } },
  signal: new AbortController().signal,
}, () => unknown)
let q = null
for (let i = 0; i < 60; i++) {
  await sleep(300)
  const s = await getJson('/api/v1/sessions/s-hub-1')
  if ((s.questions ?? []).length > 0) { q = s.questions[0]; break }
}
check('提问同步到手机', Boolean(q) && q.questions?.[0]?.question === '选哪个？', JSON.stringify(q?.questions?.[0]?.question))
if (q) {
  const ans = await postJson('/api/v1/sessions/s-hub-1/answer', { answers: [{ id: 'q1', selected: ['A'] }] })
  check('手机提交答案', ans.ok === true)
  const resolved = await Promise.race([pending, sleep(15000).then(() => null)])
  check('答案回到插件（提问被解答）', resolved?.answers?.[0]?.selected?.[0] === 'A', JSON.stringify(resolved))
} else {
  check('答案回到插件（提问被解答）', false, 'no question')
}

/* 4. 新建会话 */
const created = await postJson('/api/v1/sessions', { workspaceId: 'w1' })
let status = null
for (let i = 0; i < 80; i++) {
  await sleep(300)
  status = await getJson(`/api/v1/commands/${created.commandId}`)
  if (status.state === 'done' || status.state === 'failed') break
}
check('新建会话指令完成并带回 sessionId', status?.state === 'done' && status?.result?.sessionId === 's-new', JSON.stringify(status))

for (const dispose of disposers) { try { await dispose() } catch { /* ignore */ } }
console.log(failures.length === 0 ? '\nALL PASS' : `\n${failures.length} FAILED: ${failures.join(', ')}`)
process.exit(failures.length === 0 ? 0 : 1)
