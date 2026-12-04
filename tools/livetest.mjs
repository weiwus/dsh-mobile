'use strict'
// 对真实安装的桥接做联调：只读路径 + 写路径的入参校验，不向任何真实会话发指令。
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

const home = process.env.DSH_HOME ?? join(process.env.USERPROFILE, '.dsh')
const pairing = JSON.parse(readFileSync(join(home, 'mobile-bridge', 'pairing.json'), 'utf8'))
const base = `http://127.0.0.1:${pairing.port}/v1/`
const auth = { authorization: `Bearer ${pairing.token}` }

let failures = 0
const check = (label, ok, extra = '') => {
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${label}${extra ? '  ' + extra : ''}`)
  if (!ok) failures++
}

const started = Date.now()
const ping = await (await fetch(`${base}ping`, { headers: auth })).json()
check('ping', ping.ok === true, JSON.stringify(ping))

const list = await (await fetch(`${base}sessions`, { headers: auth })).json()
const sessions = list.sessions ?? []
check('会话列表', Array.isArray(sessions) && sessions.length > 0,
  `count=${sessions.length} 用时=${Date.now() - started}ms`)
console.log('  前 5 条：')
for (const s of sessions.slice(0, 5)) {
  console.log(`   - ${s.id.slice(0, 18)}… [${s.status}] title="${s.title}" cwd="${s.workspace}"`)
}

const target = sessions.find((s) => s.status === 'running') ?? sessions[0]
const detail = await (await fetch(`${base}sessions/${encodeURIComponent(target.id)}`, { headers: auth })).json()
check('会话快照', Array.isArray(detail.messages),
  `messages=${detail.messages?.length} cursor=${detail.cursor} status=${detail.session?.status}`)
const roles = {}
for (const m of detail.messages ?? []) roles[m.role] = (roles[m.role] ?? 0) + 1
console.log('  角色分布：', JSON.stringify(roles))
const last = (detail.messages ?? []).slice(-3)
for (const m of last) console.log(`   - ${m.role}: ${(m.text || m.tool || '').slice(0, 70).replace(/\n/g, ' ')}`)

// SSE：连 4 秒，统计收到了哪些帧
const controller = new AbortController()
const timer = setTimeout(() => controller.abort(), 4000)
let raw = ''
try {
  const res = await fetch(`${base}sessions/${encodeURIComponent(target.id)}/stream`, { headers: auth, signal: controller.signal })
  check('SSE 建连', res.status === 200, `content-type=${res.headers.get('content-type')}`)
  const reader = res.body.getReader()
  const decoder = new TextDecoder()
  while (true) {
    const { value, done } = await reader.read()
    if (done) break
    raw += decoder.decode(value, { stream: true })
  }
} catch (error) {
  if (error.name !== 'AbortError') throw error
} finally {
  clearTimeout(timer)
}
const events = [...raw.matchAll(/^event: (\w+)$/gm)].map((m) => m[1])
const counts = {}
for (const e of events) counts[e] = (counts[e] ?? 0) + 1
check('SSE 有状态帧', (counts.status ?? 0) >= 1, JSON.stringify(counts))
const statusFrame = raw.split('\n').find((line) => line.includes('"status"'))
console.log('  状态帧：', statusFrame?.slice(0, 160))

// 写路径：只验证入参能走到服务层（用不存在的会话，零副作用）
const bogus = await fetch(`${base}sessions/session-does-not-exist/prompt`, {
  method: 'POST',
  headers: { ...auth, 'content-type': 'application/json' },
  body: JSON.stringify({ text: 'ping' }),
})
const bogusBody = await bogus.text()
check('写路径能到达 sessionController（不存在的会话被服务层拒绝，而不是接口报错）',
  bogus.status >= 400 && /session|not-found|不存在|writer/i.test(bogusBody),
  `status=${bogus.status} ${bogusBody.slice(0, 140)}`)

console.log(failures === 0 ? '\nALL PASS' : `\n${failures} FAILED`)
process.exit(failures === 0 ? 0 : 1)
