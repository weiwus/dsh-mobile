/**
 * 中继端到端自测：起一个真中继进程，让插件连接器连上去，再从"手机"这一侧
 * 经由中继访问桥接，验证普通请求、SSE 流和提交指令都通。
 *
 * 跑法：node tools/relay-selftest.mjs
 */
import { spawn } from 'node:child_process'
import { mkdtempSync, mkdirSync, readFileSync, writeFileSync, existsSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const here = fileURLToPath(new URL('.', import.meta.url))
const relayPort = 8790
const relayKey = 'relay-selftest-key-0123456789'
const home = mkdtempSync(join(tmpdir(), 'dsh-relay-test-'))
process.env.DSH_HOME = home

const failures = []
const check = (label, ok, extra = '') => {
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${label}${extra ? '  ' + extra : ''}`)
  if (!ok) failures.push(label)
}

const usePhp = process.env.RELAY_IMPL === 'php'
const useTls = process.env.RELAY_TLS === '1'
if (useTls) process.env.NODE_TLS_REJECT_UNAUTHORIZED = '0'
const tlsArgs = useTls ? ['--cert', join(here, '..', 'relay', '_test_cert.pem'), '--keyfile', join(here, '..', 'relay', '_test_key.pem')] : []
const child = usePhp
  ? spawn(process.env.PHP_BIN || 'php', [
    join(here, '..', 'relay', 'bin', 'relay'), '--port', String(relayPort), '--key', relayKey, ...tlsArgs,
  ], { stdio: ['ignore', 'pipe', 'pipe'] })
  : spawn(process.execPath, [
    join(here, 'relay-server.mjs'), '--port', String(relayPort), '--key', relayKey, ...tlsArgs,
  ], { stdio: ['ignore', 'pipe', 'pipe'] })
child.stdout.on('data', (b) => process.stdout.write('[relay] ' + b))
child.stderr.on('data', (b) => process.stderr.write('[relay!] ' + b))

const base = `${useTls ? 'https' : 'http'}://127.0.0.1:${relayPort}`
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

/* 等中继起来 */
for (let i = 0; i < 50; i++) {
  try {
    const r = await fetch(base + '/_relay/health')
    if (r.ok) break
  } catch { /* not up yet */ }
  await sleep(100)
}

/* 写 relay.json，让插件连接器连中继 */
mkdirSync(join(home, 'mobile-bridge'), { recursive: true })
writeFileSync(join(home, 'mobile-bridge', 'relay.json'), JSON.stringify({
  url: base, key: relayKey,
}, null, 2))

/* 起插件（假 ctx，最小 sessionController） */
const now = Date.now()
let queueWaiter = null
const prompts = []
const records = [
  { type: 'event', event: { type: 'user/message', seq: 1, time: now, data: { role: 'user', content: [{ type: 'text', text: '你好' }] } } },
]
const sessionController = {
  async list() { return { items: [{ sessionId: 'session-1', updatedAt: now, running: false, blank: false, cwd: 'C:\\\\x', projections: { kind: 'sequenced', asOfSeq: 1, values: { title: '中继测试' } } }] } },
  async events() { return { records, hasMore: false, cursor: 1 } },
  async state() { return { cursor: 1, active: true, running: false, queue: [], pendingInput: [] } },
  async prompt(request) { prompts.push(request); return { accepted: true } },
  cancel() { return {} },
  async *observeEvent(_r, signal) {
    yield { type: 'ready' }
    while (!signal.aborted) {
      const item = await new Promise((resolve) => { queueWaiter = resolve })
      if (item === null) return
      yield item
    }
  },
}
const disposers = []
const ctx = {
  logger: { info: (...a) => console.log(...a), warn: (...a) => console.warn('[warn]', ...a), debug: () => {} },
  on: () => {},
  get: () => undefined,
  effect: (fn) => {
    const result = fn()
    Promise.resolve(result).then((dispose) => { if (typeof dispose === 'function') disposers.push(dispose) })
  },
  sessionController,
}
const mod = await import(pathToFileURL(join(here, '..', 'plugin', 'index.js')).href)
mod.apply(ctx, { host: '127.0.0.1', port: 8721 })

/* 等桥接和连接器就绪 */
let pairing = null
for (let i = 0; i < 80 && !pairing; i++) {
  await sleep(100)
  const f = join(home, 'mobile-bridge', 'pairing.json')
  if (existsSync(f)) {
    try { pairing = JSON.parse(readFileSync(f, 'utf8')) } catch { /* retry */ }
  }
}
check('桥接已启动', Boolean(pairing))
const H = { authorization: `Bearer ${pairing.token}` }

let connected = false
for (let i = 0; i < 80; i++) {
  const h = await (await fetch(base + '/_relay/health')).json()
  if (h.connected > 0) { connected = true; break }
  await sleep(200)
}
check('插件连接器已连上中继', connected)

const ping = await (await fetch(base + '/v1/ping', { headers: H })).json()
check('经中继 ping', ping.ok === true && ping.name === 'dsh-mobile-bridge', JSON.stringify(ping))

const list = await (await fetch(base + '/v1/sessions', { headers: H })).json()
check('经中继拿会话列表', Array.isArray(list.sessions) && list.sessions.length === 1)

const prompt = await (await fetch(base + '/v1/sessions/session-1/prompt', {
  method: 'POST',
  headers: { ...H, 'content-type': 'application/json' },
  body: JSON.stringify({ text: '来自中继的指令' }),
})).json()
check('经中继提交指令', prompt.ok === true && prompts.length === 1 && prompts[0].content[0].text === '来自中继的指令')

const sse = await fetch(base + '/v1/sessions/session-1/stream', { headers: H })
check('经中继建立 SSE', sse.status === 200 && (sse.headers.get('content-type') ?? '').includes('text/event-stream'))
const reader = sse.body.getReader()
const decoder = new TextDecoder()
let buffered = ''
const deadline = Date.now() + 8000
while (Date.now() < deadline && !buffered.includes('event: status')) {
  const { value, done } = await reader.read()
  if (done) break
  buffered += decoder.decode(value, { stream: true })
}
check('SSE 状态帧经中继送达', buffered.includes('event: status'))
queueWaiter?.({ type: 'event', event: { type: 'assistant/message', seq: 2, time: Date.now(), data: { message: { role: 'assistant', content: [{ type: 'text', text: '中继流推送' }] } } } })
const deadline2 = Date.now() + 5000
while (Date.now() < deadline2 && !buffered.includes('中继流推送')) {
  const { value, done } = await reader.read()
  if (done) break
  buffered += decoder.decode(value, { stream: true })
}
check('SSE 增量经中继送达', buffered.includes('中继流推送'))
try { await reader.cancel() } catch { /* ignore */ }

const missing = await fetch(base + '/_relay/poll', { method: 'POST' })
check('中继密钥校验', missing.status === 401, 'status=' + missing.status)

for (const dispose of disposers) { try { await dispose() } catch { /* ignore */ } }
child.kill()
console.log(failures.length === 0 ? '\nALL PASS' : `\n${failures.length} FAILED: ${failures.join(', ')}`)
process.exit(failures.length === 0 ? 0 : 1)
