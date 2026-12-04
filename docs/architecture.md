# 架构与信任边界

```
┌──────────────┐        HTTP + SSE         ┌───────────────────────────────┐
│ Android App  │ ────────────────────────▶ │  dsh-mobile-bridge（插件）     │
│              │   Bearer <token>           │  0.0.0.0:8720                 │
└──────────────┘                            └──────────────┬────────────────┘
                                                            │ 进程内调用
                                                            ▼
                                              ctx.sessionController
                                              （DSH GUI 自己用的 Host 服务）
```

## 为什么不复用 Web GUI 的端口

1. DSH Web GUI 绑 `127.0.0.1`，手机不可达；
2. 改绑到局域网等于把整站 GUI 与 `/api` 一起暴露（明文 HTTP、cookie 无 `Secure`）；
3. 自建监听器能把信任边界收在**一个端口 + 一个令牌**上，与 GUI 互不影响；
4. 插件跑在 DSH 主进程内，能直接读到同一批活会话的实时状态——这是"看到正在跑的那一轮"的前提。

## 数据流

| 手机请求 | 插件内调用 | 说明 |
|---|---|---|
| `GET /v1/sessions` | `sessionController.list()` + 读 `storages/workspace.json` | 列表过滤到桌面端可见的那部分 |
| `GET /v1/sessions/{id}` | `sessionController.events()` + `state()` | 最近 80 条消息 + 运行状态 |
| `GET /v1/sessions/{id}/stream` | `observeEvent()` + 轮询 `state()` | SSE：`append` / `status` |
| `POST /v1/sessions/{id}/prompt` | `prompt({ mode: 'queue' })` | 进入该会话输入队列 |
| `POST /v1/sessions/{id}/cancel` | `cancel()` | 中断当前轮次 |
| `GET /v1/balance` | `deepseekAccount.getBalance()` | Platform 钱包：充值 + 赠送 |

## 事件 → 手机模型的映射

DSH 的会话日志是一串 wire event。插件只保留手机端有意义的几类，其余（`step/start`、
`tool/result`、`job/*` 等）丢弃，避免把整份日志塞给手机：

| wire event | 手机端角色 |
|---|---|
| `user/message` | 用户气泡 |
| `assistant/message` | 助手气泡（只取 text 块，丢弃 reasoning） |
| `tool/call` | 工具行（名称 + 参数摘要） |
| `approval/asked` | 状态行：等待在电脑上确认 |

## 生命周期

插件用 `ctx.effect()` 注册监听器，卸载时关闭端口并终止所有 SSE 长连接，因此热重载不会留下
悬挂端口。监听失败（端口被占）会依次尝试后续端口，全部失败只记日志，**不会**让 DSH 起不来。
