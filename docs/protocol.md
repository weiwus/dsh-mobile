# HTTP 接口契约

插件默认监听 `0.0.0.0:8720`，所有路径以 `/v1` 开头。这份契约是手机端与插件之间的唯一接口，
两边版本必须同时升级。

## 鉴权

除 `/v1/ping` 外（同样需要令牌）所有请求都要带：

```
Authorization: Bearer <pairing.token>
```

令牌可由插件启动时生成的 `pairing.json` 读取。也接受 `?token=` 查询参数（为 SSE / EventSource
这类无法自定义头的客户端保留）。令牌错误返回 `401`，且比较采用 `timingSafeEqual`。

## `GET /v1/ping`

```json
{ "ok": true, "name": "dsh-mobile-bridge", "version": "1.2.0", "machine": "my-pc", "sessions": 19 }
```

手机端用它做**地址探测**：依次对每个候选地址发一次，第一个返回 `200` 的就是连通的。

## `GET /v1/sessions`

```json
{ "sessions": [ {
    "id": "session-…",
    "title": "整理 Android 端会话列表",
    "workspace": "D:\\Dev\\android",
    "workspaceTitle": "android",
    "status": "running",
    "preview": "",
    "updatedAt": 1796205027131,
    "pending": 0
} ] }
```

- `status` ∈ `running` | `idle` | `waiting` | `error`
- 只返回桌面端可见的会话：属于某个工作区、未归档、非空、非子代理

## `GET /v1/workspaces`

```json
{ "workspaces": [ { "id": "d76da13d-…", "title": "default-workspace", "count": 33 } ],
  "defaultWorkspaceId": "d76da13d-…" }
```

## `POST /v1/sessions`

新建会话。不传 `workspaceId` 时落到默认工作区。

```json
{ "workspaceId": "afa9cb11-…" }
```

返回 `{"ok": true, "id": "session-…", "agentPreset": "standard"}`。
新建的空会话不会出现在 `GET /v1/sessions` 里（与桌面一致的过滤规则），发第一条指令后才可见。

## `GET /v1/sessions/{id}`

```json
{ "session": { "id": "…", "status": "running", "…": "…" },
  "messages": [ { "role": "user", "text": "…", "at": 1796205027131 } ],
  "cursor": "804" }
```

`messages[].role` ∈ `user` | `assistant` | `tool` | `status`。
`tool` 行带 `tool`（工具名）与 `toolStatus`（参数摘要）。

## `GET /v1/sessions/{id}/stream`

`text/event-stream`，事件类型：

| event | data |
|---|---|
| `status` | `{ session: { id, status, pending, … } }`，状态变化时才推 |
| `append` | `{ message: { role, text, tool, toolStatus, at }, cursor }` |
| `error` | `{ message }` |

另有 15 秒一次的 `: ping` 注释行作为心跳。客户端断线应重连，并用 `cursor` 或重新拉快照补洞。

## 提问（`ask_user_question`）

会话快照的 `questions` 字段，以及 SSE 的 `question` 事件，都会带上等待回答的提问：

```json
{ "callId": "call_abc", "questions": [ {
    "id": "choice", "header": "界面形态", "question": "你更想要哪种？", "detail": "",
    "multiSelect": false,
    "options": [ { "label": "原生界面", "description": "…" } ]
} ] }
```

提问被回答或超时后，推 `{"callId": "…", "closed": true}`。

回答用 `POST /v1/sessions/{id}/answer`：

```json
{ "callId": "call_abc",
  "answers": [ { "id": "choice", "selected": ["原生界面"] } ] }
```

`selected` 为空数组表示跳过该问题。已结束的提问返回 `409`。

> 插件把手机注册成**并行应答器**：手机和电脑谁先回答就用谁的，谁都没答时行为与之前一致。
> 权限确认（允许/拒绝）走的是另一条通道，目前仍需在电脑上处理。

## `POST /v1/sessions/{id}/prompt`

```json
{ "text": "继续，把签名配置也补上", "mode": "queue",
  "images": [ { "name": "photo.jpg", "mediaType": "image/jpeg", "data": "<base64>" } ] }
```

`images` 可省略；有图时 `text` 可为空。`data` 必须是**规范 base64**（不带换行、不带 `data:` 前缀），
DSH 会校验并拒绝非规范形式。支持 `image/png`、`image/jpeg`、`image/webp`、`image/gif`，
张数与总字节受 DSH 的 `imageLimits` 限制（模型不支持图片输入时会被拒绝）。

`mode` 可选 `queue`（默认，排队）或 `steer`（插队）。返回：

```json
{ "ok": true, "accepted": true }
```

## `POST /v1/sessions/{id}/cancel`

中断该会话当前轮次，需要会话有活的 Agent。

## `GET /v1/balance`

```json
{ "ok": true, "currency": "CNY", "recharge": "10.26", "bonus": "0.00",
  "total": "10.26", "fetchedAt": 1796205027131 }
```

未登录返回 `{"ok": false, "reason": "signed-out"}`。查询失败时 `ok` 为 false，**不会**返回 0 元。
结果在插件侧缓存 30 秒。

## 错误

非 2xx 一律返回 `{ "ok": false, "error": "…" }`，`401` 表示令牌不对，`404` 表示路径或会话不存在，
`500` 表示 Host 服务报错（`error` 里是原始信息）。
