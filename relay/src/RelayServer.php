<?php

declare(strict_types=1);

namespace Weiwus\DshRelay;

use Psr\Http\Message\ServerRequestInterface;
use React\EventLoop\Loop;
use React\Http\HttpServer;
use React\Http\Message\Response;
use React\Http\Middleware\LimitConcurrentRequestsMiddleware;
use React\Http\Middleware\RequestBodyBufferMiddleware;
use React\Http\Middleware\StreamingRequestMiddleware;
use React\Promise\Deferred;
use React\Promise\PromiseInterface;
use React\Socket\SecureServer;
use React\Socket\SocketServer;
use React\Stream\ThroughStream;

/**
 * 自建中继的核心：与 tools/relay-server.mjs 使用同一套协议。
 *
 * 手机侧：普通 HTTP 请求与 SSE 流（长连接）
 * 电脑插件侧：/_relay/poll 长轮询取任务，/_relay/response|start|chunk|end|error 回传
 */
final class RelayServer
{
    private const MAX_BODY = 64 * 1024 * 1024;

    /** @var list<array<string, mixed>> */
    private array $queue = [];

    /** @var list<object{deferred: Deferred, timer: mixed, resolved: bool}> */
    private array $pollers = [];

    /** @var array<string, object{deferred: Deferred, started: bool, resolved: bool, stream: ?ThroughStream, timer: mixed}> */
    private array $pending = [];

    public function __construct(
        private readonly string $key,
        private readonly int $pollTimeoutMs = 25000,
        private readonly int $requestTimeoutMs = 120000,
    ) {
    }

    /** 启动 HTTP(S) 服务并进入事件循环（阻塞）。 */
    public static function serve(string $host, int $port, string $cert, string $keyFile, self $relay): void
    {
        $loop = Loop::get();
        $socket = new SocketServer(sprintf('%s:%d', $host, $port), [], $loop);

        if ($cert !== '' && $keyFile !== '') {
            $socket = new SecureServer($socket, $loop, [
                'local_cert' => $cert,
                'local_pk' => $keyFile,
                'verify_peer' => false,
                'allow_self_signed' => true,
            ]);
        }

        $http = new HttpServer(
            new StreamingRequestMiddleware(),
            new LimitConcurrentRequestsMiddleware(128),
            new RequestBodyBufferMiddleware(self::MAX_BODY),
            fn (ServerRequestInterface $request) => $relay->handle($request),
        );
        $http->listen($socket);

        echo 'DSH 中继已启动: ' . ($cert !== '' && $keyFile !== '' ? 'https' : 'http') . '://' . $host . ':' . $port . PHP_EOL;
        if ($cert === '' || $keyFile === '') {
            fwrite(STDERR, "⚠ 当前是明文 HTTP。公网请配 --cert/--keyfile（自签即可），并在 App 里打开「允许自签证书」\n");
        }
        echo '连接器密钥: ' . substr($relay->key, 0, 4) . '…（' . strlen($relay->key) . " 位）\n";

        $loop->run();
    }

    public function handle(ServerRequestInterface $request): Response|PromiseInterface
    {
        $uri = $request->getUri();
        $path = $uri->getPath();
        $method = $request->getMethod();

        if ($path === '/_relay/health') {
            return $this->json(200, [
                'ok' => true,
                'connected' => count($this->pollers),
                'queued' => count($this->queue),
                'pending' => count($this->pending),
                'time' => (int) floor(microtime(true) * 1000),
                'impl' => 'php',
            ]);
        }

        $isControl = str_starts_with($path, '/_relay/');
        if ($isControl && !$this->keyMatches($request->getHeaderLine('x-relay-key'))) {
            return $this->json(401, ['ok' => false, 'error' => '中继密钥不对']);
        }

        if ($method === 'POST' && $path === '/_relay/poll') {
            return $this->handlePoll();
        }

        if (preg_match('#^/_relay/(response|start|chunk|end|error)/([^/]+)$#', $path, $m) === 1) {
            return $this->handleControl($m[1], rawurldecode($m[2]), (string) $request->getBody());
        }

        if ($isControl) {
            return $this->json(404, ['ok' => false, 'error' => '未知的中继路径']);
        }

        $pathWithQuery = $path . ($uri->getQuery() !== '' ? '?' . $uri->getQuery() : '');
        $body = (string) $request->getBody();
        return $this->handlePhone($request, $pathWithQuery, $body);
    }

    /* ── 电脑插件侧 ───────────────────────────────────────────────── */

    private function handlePoll(): Response|PromiseInterface
    {
        if (count($this->queue) > 0) {
            $task = array_shift($this->queue);
            return $this->json(200, $task);
        }

        $poller = new \stdClass();
        $poller->deferred = new Deferred();
        $poller->resolved = false;
        $poller->timer = Loop::addTimer($this->pollTimeoutMs / 1000, function () use ($poller): void {
            $this->removePoller($poller);
            if (!$poller->resolved) {
                $poller->resolved = true;
                $poller->deferred->resolve(new Response(204, ['Cache-Control' => 'no-store']));
            }
        });
        $this->pollers[] = $poller;
        return $poller->deferred->promise();
    }

    private function removePoller(object $poller): void
    {
        foreach ($this->pollers as $index => $candidate) {
            if ($candidate === $poller) {
                unset($this->pollers[$index]);
                break;
            }
        }
        $this->pollers = array_values($this->pollers);
    }

    private function deliver(array $task): void
    {
        while (count($this->pollers) > 0) {
            $poller = array_shift($this->pollers);
            Loop::cancelTimer($poller->timer);
            if ($poller->resolved) {
                continue;
            }
            $poller->resolved = true;
            $poller->deferred->resolve($this->json(200, $task));
            return;
        }
        $this->queue[] = $task;
    }

    /* ── 手机侧 ───────────────────────────────────────────────────── */

    private function handlePhone(ServerRequestInterface $request, string $pathWithQuery, string $body): PromiseInterface
    {
        $id = bin2hex(random_bytes(16));
        $entry = new \stdClass();
        $entry->deferred = new Deferred();
        $entry->started = false;
        $entry->resolved = false;
        $entry->stream = null;
        $entry->timer = Loop::addTimer($this->requestTimeoutMs / 1000, function () use ($id): void {
            if (!isset($this->pending[$id])) {
                return;
            }
            $pending = $this->pending[$id];
            unset($this->pending[$id]);
            if (!$pending->resolved) {
                $pending->resolved = true;
                $pending->deferred->resolve($this->json(504, [
                    'ok' => false,
                    'error' => '电脑端没有通过中继连接（或响应超时）',
                ]));
            } elseif ($pending->stream !== null) {
                $pending->stream->end();
            }
        });
        $this->pending[$id] = $entry;

        $headers = [];
        foreach (['authorization', 'content-type', 'accept', 'cache-control'] as $name) {
            $value = $request->getHeaderLine($name);
            if ($value !== '') {
                $headers[$name] = $value;
            }
        }

        $this->deliver([
            'id' => $id,
            'method' => $request->getMethod(),
            'path' => $pathWithQuery,
            'headers' => $headers,
            'body' => base64_encode($body),
        ]);

        return $entry->deferred->promise();
    }

    /* ── 连接器回传的控制面 ───────────────────────────────────────── */

    private function handleControl(string $action, string $id, string $raw): Response|PromiseInterface
    {
        if (!isset($this->pending[$id])) {
            return $this->json(404, ['ok' => false, 'error' => '这个请求已过期']);
        }
        /** @var object{deferred: Deferred, started: bool, resolved: bool, stream: ?ThroughStream, timer: mixed} $entry */
        $entry = $this->pending[$id];

        if ($action === 'start') {
            $payload = json_decode($raw, true);
            if (!is_array($payload)) {
                $payload = [];
            }
            Loop::cancelTimer($entry->timer);
            $entry->started = true;
            $entry->resolved = true;
            $stream = new ThroughStream();
            $entry->stream = $stream;
            $status = (int) ($payload['status'] ?? 200);
            $headers = $this->connectorHeaders($payload['headers'] ?? []);
            $entry->deferred->resolve(new Response($status, $headers, $stream));
            return $this->json(200, ['ok' => true]);
        }

        if ($action === 'chunk') {
            if ($entry->stream !== null && $entry->stream->isWritable()) {
                $entry->stream->write($raw);
            }
            return $this->json(200, ['ok' => true]);
        }

        if ($action === 'end') {
            unset($this->pending[$id]);
            Loop::cancelTimer($entry->timer);
            if ($entry->stream !== null && $entry->stream->isWritable()) {
                $entry->stream->end();
            }
            return $this->json(200, ['ok' => true]);
        }

        if ($action === 'response') {
            $payload = json_decode($raw, true);
            if (!is_array($payload)) {
                $payload = [];
            }
            unset($this->pending[$id]);
            Loop::cancelTimer($entry->timer);
            if (!$entry->resolved) {
                $entry->resolved = true;
                $entry->started = true;
                $status = (int) ($payload['status'] ?? 200);
                $headers = $this->connectorHeaders($payload['headers'] ?? []);
                $decoded = isset($payload['body']) && is_string($payload['body'])
                    ? base64_decode($payload['body'], true)
                    : '';
                $entry->deferred->resolve(new Response($status, $headers, $decoded === false ? '' : $decoded));
            }
            return $this->json(200, ['ok' => true]);
        }

        if ($action === 'error') {
            $payload = json_decode($raw, true);
            $message = is_array($payload) && is_string($payload['message'] ?? null)
                ? $payload['message']
                : '中继转发失败';
            unset($this->pending[$id]);
            Loop::cancelTimer($entry->timer);
            if (!$entry->resolved) {
                $entry->resolved = true;
                $entry->deferred->resolve($this->json(502, ['ok' => false, 'error' => $message]));
            } elseif ($entry->stream !== null && $entry->stream->isWritable()) {
                $entry->stream->end();
            }
            return $this->json(200, ['ok' => true]);
        }

        return $this->json(404, ['ok' => false, 'error' => '未知动作']);
    }

    /* ── 小工具 ───────────────────────────────────────────────────── */

    private function keyMatches(string $presented): bool
    {
        if ($presented === '') {
            return false;
        }
        return hash_equals(hash('sha256', $this->key), hash('sha256', $presented));
    }

    private function json(int $status, array $payload): Response
    {
        return new Response(
            $status,
            ['Content-Type' => 'application/json; charset=utf-8', 'Cache-Control' => 'no-store'],
            json_encode($payload, JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES),
        );
    }

    /** 连接器回传的响应头：只留有用的，去掉逐跳与长度。 */
    private function connectorHeaders(mixed $raw): array
    {
        $out = [];
        if (!is_array($raw)) {
            return $out;
        }
        foreach ($raw as $name => $value) {
            $lower = strtolower((string) $name);
            if (in_array($lower, ['connection', 'transfer-encoding', 'keep-alive', 'content-length', 'upgrade', 'te', 'date', 'server'], true)) {
                continue;
            }
            if (is_array($value)) {
                $value = implode(', ', array_map('strval', $value));
            }
            $out[$name] = (string) $value;
        }
        return $out;
    }
}
