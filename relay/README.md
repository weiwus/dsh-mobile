# DSH 随行 · 中继（Laravel 包）

把自建中继跑在 Laravel 项目里：`php artisan dsh:relay`。

> 中继需要**长连接**（电脑端长轮询 + 手机端 SSE）。所以它不是普通 `php-fpm` 路由，
> 而是一个常驻的 PHP CLI 进程（ReactPHP 事件循环），用 supervisor/systemd 托管。
> 不需要 Swoole / Octane，也不需要改 nginx。

## 在已有 Laravel 项目里使用

1. 把本目录 `relay/` 整个复制到 Laravel 项目的 `packages/dsh-mobile-relay/`（去掉 `vendor/`）。
2. 在 Laravel 根 `composer.json` 的 `repositories` 里加：

   ```json
   { "type": "path", "url": "packages/dsh-mobile-relay" }
   ```

3. 安装：

   ```bash
   composer require weiwus/dsh-mobile-relay:@dev
   ```

   （服务提供者通过 `extra.laravel.providers` 自动发现；也可以手动在 `bootstrap/providers.php` 注册 `Weiwus\DshRelay\DshRelayServiceProvider::class`。）

4. 在 Laravel `.env` 里配：

   ```ini
   DSH_RELAY_PORT=8787
   DSH_RELAY_KEY=至少16位的中继密钥
   DSH_RELAY_CERT=/path/to/cert.pem
   DSH_RELAY_KEYFILE=/path/to/key.pem
   ```

5. 启动（常驻）：

   ```bash
   php artisan dsh:relay
   ```

   用 supervisor 托管示例：

   ```ini
   [program:dsh-relay]
   command=php /var/www/your-app/artisan dsh:relay
   autostart=true
   autorestart=true
   stopsignal=TERM
   ```

## 不用 Laravel 也可以

```bash
composer install
php bin/relay --port=8787 --key=... --cert=cert.pem --keyfile=key.pem
```

（证书用 openssl 自签，`subjectAltName=IP:你的公网IP`，详见仓库 `docs/remote-access.md`。）

## 协议

与 `tools/relay-server.mjs`（Node 版）完全一致，所以**手机 App 和电脑端插件都不需要改**：

- 手机：`/v1/*` 普通 HTTP（含 SSE）
- 电脑插件：`POST /_relay/poll` 长轮询取任务；`/_relay/response|start|chunk|end|error/:id` 回传
- 连接器鉴权：`X-Relay-Key` 头
- 健康检查：`GET /_relay/health`（无需密钥）

## 自测

```bash
# 仓库根目录
RELAY_IMPL=php node tools/relay-selftest.mjs          # 明文
RELAY_IMPL=php RELAY_TLS=1 node tools/relay-selftest.mjs  # 自签 TLS
```

## 配置文件

`config/dsh-relay.php` 里的键都可用环境变量覆盖：

| 键 | 环境变量 | 默认 |
|---|---|---|
| port | DSH_RELAY_PORT | 8787 |
| key | DSH_RELAY_KEY | 空（必填） |
| cert / keyfile | DSH_RELAY_CERT / DSH_RELAY_KEYFILE | 空（明文 HTTP） |
| poll_timeout | — | 25000 |
| request_timeout | — | 120000 |
