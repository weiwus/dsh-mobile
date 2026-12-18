# DSH 随行 · DSH Mobile

用手机看电脑上 [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness) 的工作进展，并直接从手机给它发新指令。

> An Android companion for DeepSeek Harness: watch live agent progress and send follow-up
> instructions from your phone, over your own LAN.

```
手机 App  ──HTTP + SSE──▶  电脑端插件  ──▶  ctx.sessionController
(局域网)                    (DSH 进程内)      (GUI 自己用的会话服务)
```

<p>
  <img src="docs/screenshots/sessions.png" width="320" alt="会话列表">
  <img src="docs/screenshots/session.png" width="320" alt="实时进度">
</p>

> 截图为假数据（`tools/mock-server.js`）生成，不含真实账户信息。

## 为什么需要电脑端插件

DSH 的 Web GUI 只监听 `127.0.0.1`，手机本来就连不上；把它改绑局域网又会顺带把整个 GUI 与 `/api`
暴露出去。所以这里单独开一条窄通道：**一个端口 + 一个令牌**，与 GUI 完全隔离，只暴露手机需要的几件事。

插件跑在你正在用的那个 DSH 进程里，因此手机看到的就是同一批**活会话**，包括正在跑的那一轮。

## 功能

| 手机端 | 说明 |
|---|---|
| 会话列表 | 与桌面一致的可见性（按工作区归属、排除已归档与空会话），顶部可按工作区筛选，4 秒刷新 |
| 多地址容错 | 可存多个地址（局域网 + ZeroTier/Tailscale），并行探测、自动用能通的那个；网络切换后自动重挑 |
| 中心 API（回合制） | 可选：电脑插件每 ~3 秒同步会话快照并拉取指令；手机只在等回答时轮询。见下「中心 API」 |
| 公网中继 | 可选：电脑主动连到自建中继（`tools/relay-server.mjs`），手机只填一个 https 地址，公网 IP 即可；也提供 Laravel 包（`relay/`，`php artisan dsh:relay`） |
| 多台电脑 | 可配对多台电脑，工具菜单一键切换；支持添加、编辑、删除，副标题显示当前电脑 |
| 看得懂的报错 | 连不上时逐条列出每个地址的结论：超时（不在同一网络/防火墙）、拒绝连接（桥接没开）、401（配对码错） |
| 实时进度 | 用户指令、助手输出、工具调用，SSE 推送，断线自动重连 |
| 发送指令 | 输入框直接下达新指令，进入该会话的输入队列 |
| 发图片 | 输入框右侧「图」按钮选图（最多 4 张，自动压到长边 1600px 的 JPEG），可配文字一起发 |
| 自动更新 | 启动时查一次 GitHub Releases，有新版就弹窗提示、下载并调起安装器；菜单「检查更新」可手动查 |
| 回答问题 | DSH 通过 `ask_user_question` 提问时，手机输入框上方弹出选项卡片，选好提交即可，不用回电脑 |
| 新建会话 | 工具栏 `+` 选工作区，电脑端建好后直接进入该会话 |
| 版本信息 | 工具菜单「关于」显示手机端版本、包名、电脑端桥接版本与当前地址 |
| 剩余额度 | 右上角显示电脑端账户的充值 + 赠送余额，长按看明细 |
| 文字复制 | 长按选择消息文字，复制 / 分享 / 全选 |

## 快速开始

**1. 电脑端装插件**

```powershell
dsh plugin --profile desktop add <本仓库路径>/plugin
```

或在 DSH 的插件管理里添加本地目录。装好后立即生效，无需重启。

插件会监听 `0.0.0.0:8720`（可改），并把配对信息写到
`%USERPROFILE%\.dsh\mobile-bridge\pairing.json`：

```json
{
  "host": "192.168.1.5", "port": 8720, "token": "……",
  "addresses": [ { "addr": "192.168.1.5", "kind": "lan" },
                 { "addr": "10.147.20.9", "kind": "vpn" } ],
  "url": "dshmobile://pair?host=192.168.1.5&port=8720&token=……"
}
```

**2. 手机端装 APK**

从 [Releases](../../releases) 下载最新 APK，填入 地址 / 端口 / 配对码。

地址可以**填多个，每行一个**（局域网和 ZeroTier 各一个），App 会并行探测、自动用能通的那个——
这样在外面连 VPN、回家连 Wi-Fi 都不用改设置。也支持 `https://域名`（端口省略即 443），
配合 frp + TLS 或 Cloudflare Tunnel 使用。也可以直接把 `url` 在手机上打开自动配对。

**3. 连不上先看防火墙**

```powershell
netsh advfirewall firewall add rule name="DSH Mobile Bridge" dir=in action=allow protocol=TCP localport=8720
```

## 中心 API（回合制轮询）

不想做穿透/中继时，可以把单独的新 Laravel 项目 `dsh-hub` 部署到公网当中心：

1. `php artisan migrate`，然后用 `php artisan dsh:token --kind=desktop` 与 `--kind=mobile` 各生成一个令牌
2. 电脑：`%USERPROFILE%\.dsh\mobile-bridge\hub.json` 写 `{"url":"https://你的域名","token":"desktop令牌"}`（插件 **1.7.0+**，每 3 秒同步一次）
3. 手机：App **1.12.0+**，配对页地址填 hub 地址，配对码填 mobile 令牌

流程是回合制：手机发问后每 2.5 秒拉一次快照，**收到回答就停止**；电脑插件每 3 秒「推快照 + 拉指令」。
不用 SSE/WebSocket/中继，也不需要电脑可被访问。hub 项目的 README 有完整部署说明。

**同一个条目可以混填直连和 hub 地址（App 1.13.0+）**：地址框每行一个，**从上到下就是优先级**——
探测是并行的，但会等更靠前的地址确认不可用后才用后面的；令牌可以只填一行（所有地址共用），
也可以每行一个、与地址一一对应（直连的配对码和 hub 的 mobile 令牌通常不同）：

```
地址（每行一个，从上到下为优先级）：
192.168.1.5
https://hub.example.com

令牌（每行一个，与地址一一对应）：
<直连配对码>
<hub mobile 令牌>
```

App 会自动识别每个地址是 `/v1`（直连桥接 / 中继）还是 `/api/v1`（中心 API）。

## 文档

- [架构与信任边界](docs/architecture.md)
- [HTTP 接口契约](docs/protocol.md)
- [安全须知](docs/security.md)
- [远程访问（frp / 公网服务器转发）](docs/remote-access.md)

## 兼容性

在 **DSH 0.2.2-rc.5** 上实测。插件调用的是 DSH 的内部 Host 服务 `ctx.sessionController`，
不是公开 API——**DSH 升级后接口可能变，插件可能失效**。这是已知限制，不是 bug；升级 DSH 后
请重跑一次 `tools/livetest.mjs` 确认。

## 目录结构

```
android/    Android 客户端（Java + XML + Material 3，minSdk 26）
plugin/     电脑端 DSH host 插件（纯 node: 内置模块，零第三方依赖）
tools/      开发辅助：假 ctx 自测、真实实例联调、模拟桥接
docs/       架构、协议、安全
```

## 开发

```powershell
# Android 构建（需要 JDK 21 与 Android SDK；sdk.dir 写在 android/local.properties）
cd android
./gradlew.bat assembleDebug

# 插件：不接触 DSH 的完整自测（假 ctx 跑通全部路由与 SSE）
node tools/selftest.mjs

# 插件：对已安装的真实实例只读联调
node tools/livetest.mjs
```

改代码后请升版本号：Android 改 `android/app/build.gradle` 的 `versionCode`/`versionName`，
插件改 `plugin/package.json` 与 `plugin/index.js` 的 `BRIDGE_VERSION`。

## 许可证

[MIT](LICENSE)
