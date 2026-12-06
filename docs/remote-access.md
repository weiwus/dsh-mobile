# 远程访问（frp / 公网服务器转发）

桥接是一个普通的 TCP 服务（默认 `8720`），所以任何能转发 TCP 的工具都能用：
frp、nginx stream、SSH 反向隧道、Cloudflare Tunnel……

**但先读这一句**：这条链路是 `HTTP` + `Bearer` 令牌，令牌等价于 owner 权限。
直接把它暴露到公网、且不套 TLS，等于把管理权限明文挂在网上。见 [安全须知](security.md)。

## 方案零（推荐）：Tailscale / ZeroTier 虚拟局域网

不开端口、不配证书、不需要域名，两台设备进同一张虚拟网即可。

1. 电脑与手机各安装 Tailscale，登录同一账号。
2. 电脑上执行 `tailscale ip -4`，得到形如 `100.x.y.z` 的地址。
3. 手机配对地址填 `100.x.y.z:8720`。桥接本来就监听 `0.0.0.0`，不用改配置。
4. 可以同时填局域网地址和多台电脑的地址，App 会并行探测自动选路。

优点：

- 端口**不暴露**到公网，公网扫描不到
- 链路本身由 WireGuard 加密，不必再折腾 TLS
- 管理台可随时移除设备；ZeroTier 同理

局限：

- 两端都要装客户端并保持登录
- 首次握手可能比局域网慢一两秒（客户端已放宽探测超时）

## 地址写法（v1.7.0+）

配对页的地址框支持：

| 写法 | 实际连接 |
|---|---|
| `192.168.1.5` | `http://192.168.1.5:8720`（端口取表单里的值） |
| `192.168.1.5:8720` | `http://192.168.1.5:8720` |
| `100.64.1.2:8720` | `http://100.64.1.2:8720`（Tailscale） |
| `https://dsh.example.com` | `https://dsh.example.com:443`（端口取 443） |
| `https://dsh.example.com:8443` | 原样 |

没写协议按 `http://`；写了 `https://` 又没写端口用 443。多行即多个候选地址。

## 方案一：frp TCP 隧道（最快，但仍是明文）

服务端 `frps.toml`：

```toml
bindPort = 7000
auth.method = "token"
auth.token = "换成你自己的长随机串"
```

电脑上 `frpc.toml`：

```toml
serverAddr = "你的服务器IP"
serverPort = 7000
auth.method = "token"
auth.token = "同上"

[[proxies]]
name = "dsh-bridge"
type = "tcp"
localIP = "127.0.0.1"
localPort = 8720
remotePort = 18720
```

手机配对地址填 `服务器IP:18720`。

> 加密只到 frps 为止：服务器到电脑这一段仍由 frp 自己的 token 保护，
> 但手机到服务器这一段是明文 HTTP。**不推荐长期这样用。**

## 方案二：frp + HTTPS（推荐）

用 frp 的 `https2http` 插件在服务器上终止 TLS，本地仍是明文（只走本机回环）：

```toml
[[proxies]]
name = "dsh-bridge-https"
type = "https"
customDomains = ["dsh.example.com"]

[proxies.plugin]
type = "https2http"
localAddr = "127.0.0.1:8720"
crtPath = "/etc/frp/fullchain.pem"
keyPath = "/etc/frp/privkey.pem"
```

证书用 Let's Encrypt（`certbot certonly --standalone -d dsh.example.com`）。
手机配对地址填 `https://dsh.example.com`（端口可省略，默认 443）。

> 需要客户端 **v1.7.0 及以上**（更早版本会把协议头丢掉、一律按 `http://` 连接）。

## 方案三：Cloudflare Tunnel（最省事）

电脑上：

```powershell
cloudflared tunnel --url http://127.0.0.1:8720
```

它会打印一个 `https://xxxx.trycloudflare.com` 地址，自带 TLS、不用开公网端口、
不用证书。手机填 `https://xxxx.trycloudflare.com` 即可（v1.7.0+ 支持）。
临时域名每次重启都会变；固定域名需要一个 Cloudflare 账号和自有域名。

## 无论哪种方案都建议

1. **加 TLS**：令牌与会话内容不要明文过公网。
2. **收窄令牌寿命**：怀疑泄露就删掉 `%USERPROFILE%\.dsh\mobile-bridge\pairing.json`
   并重载插件，会生成新令牌，旧手机随即失效。
3. **别用共享 VPS 的公共端口**：frps 上的 `remotePort` 尽量随机且非默认。
4. **优先用 VPN 而不是公网映射**：Tailscale / WireGuard 让两端进同一虚拟网，
   不暴露任何端口，也不需要 TLS 证书。
