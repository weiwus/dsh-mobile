'use strict';
// 仅用于验证手机端界面与接口契约的模拟桥接：不接触 DSH。
// 用法：node mock-server.js [--port 8720] [--token devtoken]
const http = require('node:http');

const argOf = (name, fallback) => {
  const i = process.argv.indexOf('--' + name);
  return i > 0 && process.argv[i + 1] ? process.argv[i + 1] : fallback;
};

const PORT = Number(argOf('port', process.env.BRIDGE_PORT || 8720));
const HOST = argOf('host', process.env.BRIDGE_HOST || '0.0.0.0');
const TOKEN = argOf('token', process.env.BRIDGE_TOKEN || 'devtoken');
const t0 = Date.now();

const sessions = [
  {
    id: 'session-mock-1',
    title: '整理 Android 端会话列表',
    workspace: 'D:\\Dev\\android',
    workspaceTitle: 'android',
    status: 'running',
    preview: '正在读取 dsh-api-session-controller 的接口定义…',
    updatedAt: t0,
    pending: 0,
    messages: [
      { role: 'user', text: '做一个安卓 App，能在手机上看电脑版 DSH 的进度，还能发新指令。', at: t0 - 60000 },
      { role: 'assistant', text: '我先确认桌面实例对外暴露的接口，再决定手机端的形态。', at: t0 - 55000 },
      { role: 'tool', tool: 'read · packages/client/connection/README.zh.md', toolStatus: '完成 · 12.4 KB', at: t0 - 50000 },
      { role: 'tool', tool: 'grep · processLaunchToken', toolStatus: '命中 6 处', at: t0 - 46000 },
      { role: 'assistant', text: '接口确认了：会话列表、实时事件和提交指令都能直接走 Host 服务。', at: t0 - 42000 },
      { role: 'tool', tool: 'edit · SessionsActivity.java', toolStatus: '已写入 · +38 行', at: t0 - 38000 },
      { role: 'tool', tool: 'pwsh · gradlew assembleDebug', toolStatus: 'BUILD SUCCESSFUL in 44s', at: t0 - 30000 },
      { role: 'assistant', text: '列表按工作区分组，右上角显示余额；两页共用同一个额度组件，改样式只需改一处。', at: t0 - 24000 },
      { role: 'status', text: '等待下一步指令', at: t0 - 20000 },
      { role: 'status', text: '正在连接 127.0.0.1:8720', at: t0 - 40000 },
    ],
  },
  {
    id: 'session-mock-2',
    title: '给桥接加令牌鉴权',
    workspace: 'D:\\Dev\\android\\bridge',
    workspaceTitle: 'default-workspace',
    status: 'idle',
    preview: '令牌校验通过后才允许读取会话。',
    updatedAt: t0 - 3600000,
    pending: 0,
    messages: [
      { role: 'user', text: '桥接要带一个配对码，不然同一局域网谁都能看。', at: t0 - 4000000 },
      { role: 'assistant', text: '已加 Bearer 校验；配对码在启动时打印，保存在 ~/.dsh/mobile-bridge.json。', at: t0 - 3900000 },
    ],
  },
  {
    id: 'session-mock-3',
    title: '排查模拟器截图偏色',
    workspace: 'D:\\Dev\\android\\DshMobile',
    workspaceTitle: 'android',
    status: 'waiting',
    preview: '需要你确认：是否允许重建 AVD。',
    updatedAt: t0 - 7200000,
    pending: 1,
    messages: [
      { role: 'user', text: '截图颜色不对，看一下。', at: t0 - 7300000 },
      { role: 'assistant', text: '怀疑是 GPU 后端问题。需要重建 AVD 才能验证，是否继续？', at: t0 - 7250000 },
    ],
  },
];

const streams = new Set();
let cursor = 1000;

const json = (res, code, payload) => {
  const body = Buffer.from(JSON.stringify(payload), 'utf8');
  res.writeHead(code, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': body.length,
    'Cache-Control': 'no-store',
  });
  res.end(body);
};

const publicSession = (s) => ({
  id: s.id,
  title: s.title,
  workspace: s.workspace,
  workspaceTitle: s.workspaceTitle ?? '',
  status: s.status,
  preview: s.preview,
  updatedAt: s.updatedAt,
  pending: s.pending,
});

const authed = (req, url) => {
  const header = req.headers.authorization || '';
  const bearer = header.startsWith('Bearer ') ? header.slice(7) : '';
  return bearer === TOKEN || url.searchParams.get('token') === TOKEN;
};

const send = (res, event, data) => {
  res.write(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`);
};

const pushToStreams = (sessionId, event, data) => {
  for (const s of streams) {
    if (s.sessionId === sessionId) {
      send(s.res, event, data);
    }
  }
};

const server = http.createServer((req, res) => {
  const url = new URL(req.url, `http://${req.headers.host || 'localhost'}`);
  const path = url.pathname;

  if (!authed(req, url)) {
    return json(res, 401, { ok: false, error: 'unauthorized' });
  }

  if (path === '/v1/ping') {
    return json(res, 200, {
      ok: true,
      name: 'dsh-mobile-bridge-mock',
      version: '0.0.1',
      machine: 'MOCK-PC',
      sessions: sessions.length,
    });
  }

  if (path === '/v1/sessions' && req.method === 'GET') {
    return json(res, 200, { sessions: sessions.map(publicSession) });
  }

  if (path === '/v1/balance' && req.method === 'GET') {
    return json(res, 200, {
      ok: true,
      currency: 'CNY',
      recharge: '12.34',
      bonus: '0.00',
      total: '12.34',
      fetchedAt: Date.now(),
    });
  }

  const m = path.match(/^\/v1\/sessions\/([^/]+)(\/stream|\/prompt)?$/);
  if (m) {
    const id = decodeURIComponent(m[1]);
    const session = sessions.find((s) => s.id === id);
    if (!session) {
      return json(res, 404, { ok: false, error: 'no such session' });
    }
    const tail = m[2];

    if (!tail && req.method === 'GET') {
      return json(res, 200, {
        session: publicSession(session),
        messages: session.messages,
        cursor: String(cursor),
      });
    }

    if (tail === '/stream') {
      res.writeHead(200, {
        'Content-Type': 'text/event-stream; charset=utf-8',
        'Cache-Control': 'no-cache, no-transform',
        Connection: 'keep-alive',
        'X-Accel-Buffering': 'no',
      });
      const entry = { res, sessionId: id };
      streams.add(entry);
      send(res, 'snapshot', {
        session: publicSession(session),
        messages: session.messages,
        cursor: String(cursor),
      });
      const ping = setInterval(() => {
        res.write(': ping\n\n');
      }, 15000);
      req.on('close', () => {
        clearInterval(ping);
        streams.delete(entry);
      });
      return;
    }

    if (tail === '/prompt' && req.method === 'POST') {
      let raw = '';
      req.on('data', (c) => {
        raw += c;
      });
      req.on('end', () => {
        let text = '';
        try {
          text = String(JSON.parse(raw || '{}').text || '').trim();
        } catch {
          text = '';
        }
        if (!text) {
          return json(res, 400, { ok: false, error: 'empty text' });
        }
        const at = Date.now();
        const userMessage = { role: 'user', text, at };
        session.messages.push(userMessage);
        session.status = 'running';
        session.preview = '收到新指令，开始处理…';
        session.updatedAt = at;
        cursor += 1;
        pushToStreams(id, 'append', { message: userMessage, cursor: String(cursor) });
        json(res, 200, { ok: true, accepted: true });

        // 模拟一段工作进度
        const steps = [
          { role: 'status', text: '正在读取工作区文件…', at },
          { role: 'tool', tool: 'read · DshMobile/app/build.gradle', toolStatus: '完成 · 2.1 KB', at },
          { role: 'assistant', text: '好的，我收到指令了。这条消息由模拟桥接生成，用来验证手机端的实时进度与发送链路。', at },
        ];
        steps.forEach((step, index) => {
          setTimeout(() => {
            cursor += 1;
            session.messages.push(step);
            session.updatedAt = Date.now();
            session.status = index === steps.length - 1 ? 'idle' : 'running';
            session.preview = step.text || step.tool || '';
            pushToStreams(id, 'append', { message: step, cursor: String(cursor) });
            pushToStreams(id, 'status', { session: publicSession(session) });
          }, 900 * (index + 1));
        });
      });
      return;
    }
  }

  json(res, 404, { ok: false, error: 'not found' });
});

server.listen(PORT, HOST, () => {
  console.log(`mock bridge listening on http://${HOST}:${PORT}  token=${TOKEN}`);
});
