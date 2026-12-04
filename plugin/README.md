# dsh-mobile-bridge

把 DSH 的会话列表、实时进度与「提交指令」能力，通过一个**带令牌的局域网端口**暴露给
「DSH 随行」Android App。

它作为 DSH host 插件运行在 DSH 主进程内，直接调用 GUI 自己用的 `ctx.sessionController`，
因此手机看到的就是电脑上同一批活会话。

## 为什么不复用 Web GUI 的端口

DSH 的 Web GUI 监听 `127.0.0.1`（本机 12649），手机本来就连不上；把它改绑局域网还会把
整个 GUI 与 `/api` 一起暴露出去（明文 HTTP、cookie 无 `Secure`）。所以这里自建监听器，
把信任边界收在**一个端口 + 一个令牌**上，与 GUI 完全隔离。

## 安装

```powershell
# 方式一：DSH 里的插件管理器（本地目录）
#   选择「添加插件」→ 选本目录
# 方式二：CLI
dsh plugin --profile desktop add D:\Dev\android\bridge\dsh-mobile-bridge
```

装好后插件立即生效（HMR），无需重启 DSH。

## 配置

`cordis.patch.yml` 里可改：

| 键 | 默认 | 说明 |
|---|---|---|
| `host` | `0.0.0.0` | 监听地址；只想暴露一个网段就填该网卡的地址字面量 |
| `port` | `8720` | 端口；被占用会自动往后试（最多 20 个） |
| `maxPortProbes` | `20` | 端口试探次数 |

## 配对信息

启动后在 `%USERPROFILE%\.dsh\mobile-bridge\pairing.json` 写入：

```json
{
  "version": 1, "name": "dsh-mobile-bridge",
  "token": "……",
  "host": "192.168.1.5", "port": 8720, "machine": "my-pc",
  "url": "dshmobile://pair?host=192.168.1.5&port=8720&token=……",
  "createdAt": "…", "updatedAt": "…"
}
```

`token` 只生成一次、长期有效；删掉该文件再重载插件会重新生成。

## 防火墙

首次绑定非回环地址时 Windows 可能弹窗，允许即可。若手机连不上，用管理员终端加一条入站规则：

```powershell
netsh advfirewall firewall add rule name="DSH Mobile Bridge" dir=in action=allow protocol=TCP localport=8720
```

## 显示哪些会话

`sessionController.list()` 返回的是**整个会话库**（含已归档、已从工作区移除、从未使用过的空会话），
直接透给手机会比桌面端多出一大截。这里按桌面端同样的规则过滤：

- 只保留属于某个工作区（`$DSH_HOME/storages/workspace.json` 的 `tables.workspaces`）的会话；
- 去掉 `global.archivedSessionIds` 里的已归档会话；
- 去掉 `blank: true`（从未使用过）的空会话；
- 去掉子代理会话（`origin: "subagent"`）。

每个会话还带上 `workspaceTitle`，手机端据此做工作区筛选。没有标题的会话用它的第一条用户
指令兜底，并缓存结果（每次请求最多补 30 个）。

## 额度

`GET /v1/balance` 走 Host 的 `ctx.deepseekAccount.getBalance()`（Platform 钱包：

`GET /api/v0/users/get_user_summary`），把充值钱包与赠送钱包相加后返回：

```json
{ "ok": true, "currency": "CNY", "recharge": "10.26", "bonus": "0.00",
  "total": "10.26", "fetchedAt": 1796205027131 }
```

未登录返回 `{"ok":false,"reason":"signed-out"}`；查询失败是 `failed`，**不会**伪装成 0 元。
结果缓存 30 秒，避免手机轮询把请求打到 Platform。

## 安全边界

- 所有请求都要 `Authorization: Bearer <token>`（比较用 `timingSafeEqual`）。
- 令牌等价于 **owner 权限**：能读全部会话、能往任意会话发指令。只在可信网络使用。
- 明文 HTTP（未加 TLS）。需要更强保护时：把 `host` 收窄到单个网卡地址，或改用 SSH 隧道/VPN。
- 不修改你的 profile 配置、不动现有会话内容；卸载插件即彻底关闭端口。

## 卸载

```powershell
dsh plugin --profile desktop remove dsh-mobile-bridge
```

## 自测

同工作区里的 `../selftest.mjs` 用假 ctx 跑通全部路由与 SSE（不接触 DSH）；
`../livetest.mjs` 对已安装的真实实例做只读联调：

```powershell
node D:\Dev\android\bridge\selftest.mjs
node D:\Dev\android\bridge\livetest.mjs
```
