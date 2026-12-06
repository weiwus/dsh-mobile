# 远程访问（frp / 公网服务器转发）

桥接是一个普通的 TCP 服务（默认 `8720`），所以任何能转发 TCP 的工具都能用：
frp、nginx stream、SSH 反向隧道、Cloudflare Tunnel……

**但先读这一句**：这条链路是 `HTTP` + `Bearer` 令牌，令牌等价于 owner 权限。
直接把它暴露到公网、且不套 TLS，等于把管理权限明文挂在网上。见 [安全须知](security.md)。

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
手机配对地址填 `https://dsh.example.com:443`。

> 需要客户端支持 `https://` 前缀。**v1.6.0 及更早版本会把地址里的协议头丢掉、
> 一律按 `http://` 连接**，所以方案二需要客户端升级后才能用。

## 方案三：Cloudflare Tunnel（最省事）

电脑上：

```powershell
cloudflared tunnel --url http://127.0.0.1:8720
```

它会打印一个 `https://xxxx.trycloudflare.com` 地址，自带 TLS、不用开公网端口、
不用证书。手机填这个地址即可（同样需要客户端支持 `https://`）。
临时域名每次重启都会变；固定域名需要一个 Cloudflare 账号和自有域名。

## 无论哪种方案都建议

1. **加 TLS**：令牌与会话内容不要明文过公网。
2. **收窄令牌寿命**：怀疑泄露就删掉 `%USERPROFILE%\.dsh\mobile-bridge\pairing.json`
   并重载插件，会生成新令牌，旧手机随即失效。
3. **别用共享 VPS 的公共端口**：frps 上的 `remotePort` 尽量随机且非默认。
4. **优先用 VPN 而不是公网映射**：Tailscale / WireGuard 让两端进同一虚拟网，
   不暴露任何端口，也不需要 TLS 证书。
