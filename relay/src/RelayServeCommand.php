<?php

declare(strict_types=1);

namespace Weiwus\DshRelay;

use Illuminate\Console\Command;

class RelayServeCommand extends Command
{
    protected $signature = 'dsh:relay
        {--port= : 监听端口，默认 8787}
        {--key= : 中继密钥（与电脑端 relay.json 的 key 一致，至少 16 位）}
        {--cert= : TLS 证书（PEM），不填则明文 HTTP}
        {--keyfile= : TLS 私钥（PEM）}';

    protected $description = '启动 DSH 随行中继（长连接，ReactPHP 事件循环）';

    public function handle(): int
    {
        $port = (int) ($this->option('port') ?: config('dsh-relay.port', 8787));
        $key = (string) ($this->option('key') ?: config('dsh-relay.key', ''));
        $cert = (string) ($this->option('cert') ?: config('dsh-relay.cert', ''));
        $keyFile = (string) ($this->option('keyfile') ?: config('dsh-relay.keyfile', ''));

        if (strlen($key) < 16) {
            $this->error('缺少中继密钥：用 --key 或 DSH_RELAY_KEY 提供至少 16 位');
            return self::FAILURE;
        }
        if (($cert === '') !== ($keyFile === '')) {
            $this->error('--cert 与 --keyfile 需要同时提供');
            return self::FAILURE;
        }

        $this->info('DSH 中继启动中：' . ($cert !== '' ? 'https' : 'http') . "://0.0.0.0:{$port}");

        RelayServer::serve(
            '0.0.0.0',
            $port,
            $cert,
            $keyFile,
            new RelayServer(
                $key,
                (int) config('dsh-relay.poll_timeout', 25000),
                (int) config('dsh-relay.request_timeout', 120000),
            ),
        );

        return self::SUCCESS;
    }
}
