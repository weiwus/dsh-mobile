<?php

return [
    // 监听端口（手机端填 https://你的IP:端口）
    'port' => env('DSH_RELAY_PORT', 8787),

    // 中继密钥：和电脑端 ~/.dsh/mobile-bridge/relay.json 里的 key 一致，至少 16 位
    'key' => env('DSH_RELAY_KEY', ''),

    // TLS 证书与私钥（自签即可）。留空则是明文 HTTP，公网不建议
    'cert' => env('DSH_RELAY_CERT', ''),
    'keyfile' => env('DSH_RELAY_KEYFILE', ''),

    // 电脑端连接器的长轮询挂起多久（毫秒）
    'poll_timeout' => 25000,

    // 手机请求等电脑端响应的最长时间（毫秒）
    'request_timeout' => 120000,
];
