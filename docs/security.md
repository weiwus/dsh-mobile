# 安全须知

**请只在可信网络使用，或者套一层 VPN。**

## 令牌等价于 owner 权限

`pairing.token` 不是"只读访问码"。拿到它的人可以：

- 读取你**全部**会话的完整内容（包括代码、路径、终端输出）
- 往**任意**会话发指令，让 agent 在你的电脑上执行操作
- 中断正在跑的任务

插件直连 `ctx.sessionController`，绕过了 DSH GUI 的浏览器会话鉴权，所以"有没有令牌"完全由
这个插件决定。令牌一旦泄露，请删除 `%USERPROFILE%\.dsh\mobile-bridge\pairing.json` 并重载插件，
令牌会重新生成。

## 传输是明文 HTTP

链路没有 TLS，令牌与会话内容在局域网内以明文传输。这意味着：

- 同一个 Wi-Fi 下的其他人若能抓包，可以拿到令牌与内容
- 不要在公共 Wi-Fi、公司访客网络、酒店网络里直接暴露这个端口

需要更强的保护时，选一种：

| 方案 | 做法 |
|---|---|
| 只在可信网段 | 把插件的 `host` 从 `0.0.0.0` 改成某个具体网卡地址 |
| 走 VPN | Tailscale / WireGuard，两端入同一虚拟网段，用它的地址访问 |
| 只走 USB | `adb reverse tcp:8720 tcp:8720`，App 里填 `127.0.0.1`，完全不经过网络 |
| 走公网 | 必须套 TLS（frp `https2http`、Caddy、Cloudflare Tunnel），见[远程访问](remote-access.md) |

**不要**把 8720 直接端口映射到公网。

## 插件的写入范围

- 不修改你的 profile 配置，不改 `cordis.patch.yml`
- 不改动已有会话的历史内容（追加消息除外，那是你主动发指令）
- 唯一持久化的东西是 `~/.dsh/mobile-bridge/pairing.json`（权限 0600）
- 卸载插件即关闭端口：`dsh plugin --profile desktop remove dsh-mobile-bridge`

## 已知限制

- 手机端**不能**点"允许"来通过需要人工许可的工具授权，只能显示"等待你确认"
- 局域网内可被端口扫描发现该端口在监听（不会泄露内容，但会暴露"这里跑着 DSH"）
