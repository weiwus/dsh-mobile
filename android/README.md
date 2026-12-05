# DSH 随行（Android）

在手机上看电脑上 DeepSeek Harness 的工作进展，并从手机给正在跑的会话发新指令。

- 包名：`io.github.weiwus.dshmobile`
- 语言/技术：Java + XML 视图 + Material 3（与同目录其它 App 一致，不用 Kotlin/Compose）
- 最低版本：Android 8.0（API 26），targetSdk 36

## 它怎么工作

```
手机 App  ──HTTP/SSE──▶  电脑上的「手机桥」插件  ──▶  ctx.sessionController
(局域网)                   (DSH 主进程内, 带令牌)      (GUI 自己用的会话服务)
```

手机桥是一个 DSH host 插件，跑在**你正在用的那个 DSH 进程里**，因此看到的是同一批
会话与实时进度；它自己监听一个局域网端口，与 Web GUI（只绑 `127.0.0.1`）互不影响。

插件源码在同工作区 `../bridge/dsh-mobile-bridge/`。

## 构建

> **改了就升版本号**：每次改动 `app/` 下的代码或资源后，先把 `app/build.gradle` 里的
> `versionCode` +1、`versionName` 升位（功能变更升 minor，修复升 patch），再打包。
> 只改电脑端桥接时，同步升 `bridge/dsh-mobile-bridge/package.json` 与 `index.js` 的
> `BRIDGE_VERSION`。`versionCode` 不升，手机上覆盖安装不会被视为升级。

```powershell
$env:JAVA_HOME='C:\Program Files\Android\Android Studio\jbr'
cd D:\Dev\android\DshMobile
.\gradlew.bat assembleDebug
# 产物：app\build\outputs\apk\debug\app-debug.apk
# 带中文名的分发版：.\gradlew.bat distApk  → dist\DSH随行-v1.0.0.apk
```

## 首次配对

1. 电脑上装好并启用手机桥（见 `../bridge/dsh-mobile-bridge/README.md`）。
2. 桥接启动后会写 `%USERPROFILE%\.dsh\mobile-bridge\pairing.json`，里面有：

   ```json
   { "host": "192.168.1.5", "port": 8720, "token": "……",
     "url": "dshmobile://pair?host=192.168.1.5&port=8720&token=……" }
   ```

3. 在 App 的配对页填 **电脑地址 / 端口 / 配对码**，点「连接」。
   （也可以直接把 `url` 在手机上打开，App 会读取深链自动连。）

手机与电脑要在同一个 Wi-Fi；电脑防火墙需放行该端口（见桥接 README）。

## 界面

| 页面 | 内容 |
|---|---|
| 配对 | 电脑地址（可填多个，每行一个）、端口、配对码；**只有探测成功才写入配置**，中途返回不影响已有连接；失败时逐条列出每个地址的原因（超时 / 拒绝 / 401） |
| 工作进展 | 会话列表，每 4 秒刷新；顶部按**工作区**筛选（全部 / android / ctpflow …）；工具栏 `+` 新建会话；**右上角显示电脑端账户的剩余额度**（每 60 秒刷新，长按看充值/赠送明细）；状态标为「运行中 / 空闲 / 等待你确认 / 出错」 |
| 会话详情 | 实时进度流（用户指令、助手输出、工具调用），**文字可长按选择、复制/分享**（含工具名与路径）；底部输入框可发新指令；**右上角同样显示剩余额度**；SSE 断线自动重连 |

会话列表与桌面端对齐：只显示**属于某个工作区、且未归档、且用过（非空）**的会话，
子代理会话不单独列出；没有标题的会话用它的第一条指令兜底。

## 接口契约（App ↔ 桥接）

所有请求带 `Authorization: Bearer <token>`。

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/v1/ping` | 连通性 + 电脑名 + 会话数 |
| GET | `/v1/balance` | 账户剩余额度（充值 + 赠送，取 `ctx.deepseekAccount.getBalance`） |
| GET | `/v1/sessions` | 会话列表（已过滤子代理会话） |
| GET | `/v1/sessions/{id}` | 最近 80 条消息 + 状态 |
| GET | `/v1/sessions/{id}/stream` | SSE：`snapshot` / `append` / `status` |
| POST | `/v1/sessions/{id}/prompt` | `{"text": "…"}`，进入该会话的输入队列 |
| POST | `/v1/sessions/{id}/cancel` | 中断当前轮次 |

## 已知限制

- 局域网明文 HTTP：令牌会以明文传输，请在可信网络使用；桥接支持限制来源网段。
- 需人工许可的工具授权目前**不能**在手机上点「允许」，App 只会显示「等待你确认」。
- 手机端只渲染文本与工具调用名，不展示图片、diff、终端全文。
- 发送采用队列模式（`mode: "queue"`）：电脑正忙时指令排队，下一轮生效。
