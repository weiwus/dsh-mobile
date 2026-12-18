/**
 * 中心 API 同步器（Laravel 版 "回合制"）：
 *   - 每 3 秒把会话列表 / 变更的快照（消息 + 待答提问）/ 余额 / 工作区推上去
 *   - 同一请求带回待执行指令：发消息、答题、取消、新建会话
 *   - 执行结果在下一轮回执
 *
 * 配置：$DSH_HOME/mobile-bridge/hub.json  { "url": "https://hub.example.com", "token": "…" }
 * 文件每轮重新读取；没有这个文件就什么都不做（老的直连桥接不受影响）。
 */
import { readFile } from 'node:fs/promises'
import { join } from 'node:path'
import { randomUUID } from 'node:crypto'

export function startHubSync(options) {
  const { dshHome, sessions, helpers, answerPending, log, version, machineName } = options
  const file = join(dshHome, 'mobile-bridge', 'hub.json')
  const intervalMs = Number(options.intervalMs) > 0 ? Number(options.intervalMs) : 3000
  /** 会话 id → 上次推送时的签名 */
  const signatures = new Map()
  /** 已执行指令 id → 结果（会持续上报，直到服务端把指令标记为 done/failed） */
  const finished = new Map()
  let stopped = false
  let running = false
  let timer = null

  async function readConfig() {
    try {
      const raw = JSON.parse(await readFile(file, 'utf8'))
      const url = typeof raw?.url === 'string' ? raw.url.trim().replace(/\/+$/, '') : ''
      const token = typeof raw?.token === 'string' ? raw.token.trim() : ''
      if (url === '' || token === '') return null
      return { url, token }
    } catch {
      return null
    }
  }

  async function execute(command) {
    const payload = command.payload ?? {}
    switch (command.type) {
      case 'prompt': {
        const content = []
        const text = typeof payload.text === 'string' ? payload.text.trim() : ''
        if (text !== '') content.push({ type: 'text', text })
        for (const image of Array.isArray(payload.images) ? payload.images : []) {
          if (!image || typeof image.data !== 'string' || image.data === '') continue
          const part = {
            type: 'image',
            mediaType: typeof image.mediaType === 'string' ? image.mediaType : 'image/jpeg',
            data: image.data,
          }
          if (typeof image.name === 'string' && image.name !== '') part.name = image.name
          content.push(part)
        }
        if (content.length === 0) return { ok: false, error: 'empty text' }
        await sessions.prompt({
          requestId: randomUUID(),
          sessionId: command.sessionId,
          mode: 'queue',
          content,
          clientTimeZone: Intl.DateTimeFormat().resolvedOptions().timeZone,
        }, AbortSignal.timeout(60000))
        return { ok: true }
      }
      case 'answer': {
        const result = answerPending(String(payload.callId ?? ''), Array.isArray(payload.answers) ? payload.answers : [], command.sessionId)
        return result.ok === false ? result : { ok: true }
      }
      case 'cancel': {
        sessions.cancel({ sessionId: command.sessionId })
        return { ok: true }
      }
      case 'create_session': {
        const request = {}
        if (typeof payload.workspaceId === 'string' && payload.workspaceId !== '') {
          request.workspaceId = payload.workspaceId
        } else {
          const roster = await helpers.readWorkspaceRoster()
          if (roster?.defaultWorkspaceId) request.workspaceId = roster.defaultWorkspaceId
        }
        const created = await sessions.create(request)
        helpers.markCreated?.(created.sessionId)
        return { ok: true, result: { sessionId: created.sessionId } }
      }
      default:
        return { ok: false, error: `unknown command: ${command.type}` }
    }
  }

  async function syncOnce(cfg) {
    const rows = await helpers.listVisible(sessions)
    const seen = new Set()
    const snapshots = []

    for (const row of rows) {
      seen.add(row.id)
      const questions = helpers.questionsOf(row.id)
      const signature = JSON.stringify([
        row.title, row.workspace, row.workspaceTitle, row.status, row.updatedAt, row.pending, questions,
      ])
      if (signatures.get(row.id) === signature) continue
      try {
        const page = await sessions.events({
          address: { kind: 'session', sessionId: row.id },
          maxMessages: 80,
        }, AbortSignal.timeout(20000))
        const messages = (Array.isArray(page?.records) ? page.records : [])
          .map((record) => helpers.toMessage(record.event))
          .filter(Boolean)
        snapshots.push({ id: row.id, messages, questions })
        signatures.set(row.id, signature)
      } catch {
        // 这轮拿不到，下一轮再试
      }
    }
    for (const id of [...signatures.keys()]) {
      if (!seen.has(id)) signatures.delete(id)
    }

    let balance
    try {
      balance = await helpers.readBalance()
    } catch { /* ignore */ }
    let roster
    try {
      roster = await helpers.readWorkspaceRoster()
    } catch { /* ignore */ }

    const payload = {
      machine: { name: machineName(), version },
      sessions: rows,
      snapshots,
      results: [...finished.values()],
    }
    if (balance !== undefined) payload.balance = balance
    if (roster?.workspaces) {
      payload.workspaces = roster.workspaces
      payload.defaultWorkspaceId = roster.defaultWorkspaceId ?? ''
    }

    const response = await fetch(`${cfg.url}/api/v1/desktop/sync`, {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${cfg.token}`,
        Accept: 'application/json',
        'Content-Type': 'application/json',
      },
      body: JSON.stringify(payload),
      signal: AbortSignal.timeout(40000),
    })
    if (!response.ok) {
      const text = await response.text().catch(() => '')
      throw new Error(`HTTP ${response.status} ${text.slice(0, 160)}`)
    }
    const data = await response.json().catch(() => ({}))
    const commands = Array.isArray(data?.commands) ? data.commands : []

    for (const command of commands) {
      if (finished.has(command.id)) continue
      let result
      try {
        const value = await execute(command)
        result = {
          id: command.id,
          ok: value?.ok !== false,
          ...(value?.error ? { error: String(value.error) } : {}),
          ...(value?.result ? { result: value.result } : {}),
        }
      } catch (error) {
        result = { id: command.id, ok: false, error: String(error?.message ?? error) }
      }
      finished.set(command.id, result)
      log?.(`[hub] 指令 #${command.id} ${command.type} → ${result.ok ? '完成' : '失败：' + result.error}`)
    }

    // 只保留最近 200 条回执，避免无限增长
    while (finished.size > 200) {
      const oldest = finished.keys().next().value
      finished.delete(oldest)
    }
  }

  async function tick() {
    if (stopped || running) return
    running = true
    try {
      const cfg = await readConfig()
      if (!cfg) {
        signatures.clear()
        return
      }
      await syncOnce(cfg)
    } catch (error) {
      log?.(`[hub] 同步失败：${error?.message ?? error}`)
    } finally {
      running = false
    }
  }

  timer = setInterval(() => { tick().catch(() => {}) }, intervalMs)
  tick().catch(() => {})

  return () => {
    stopped = true
    clearInterval(timer)
  }
}
