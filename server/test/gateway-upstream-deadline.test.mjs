// 上游「响应头截止时间」（server/gateway.js）—— 假 req/res/proxyReq，不启服务。
//
// 为什么值得测：pi-web 卡死时现场是「手机端点一下就没反应，一直转圈」。
// 这条 5s 截止线是唯一让客户端能立刻拿到明确错误去重试的地方，而它必须同时满足：
// 卡死时必须真的放弃上游并回 503 + Retry-After；一旦响应已经开始（SSE 已冲出头部、
// 或普通响应已经写出）就绝不能再去写 503，否则会把正常的流打断成半截报文。
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const { UPSTREAM_TTFB_DEADLINE_MS, UPSTREAM_SLOW_MS, LONG_UPSTREAM_TTFB_DEADLINE_MS, UPLOAD_TTFB_DEADLINE_MS, AGENT_COMMAND_TTFB_DEADLINE_MS, MODEL_CATALOG_TTFB_DEADLINE_MS, resolveUpstreamDeadlineMs, parseFileWriteMutation, armUpstreamDeadline } = require('../gateway.js');

function fakeRes({ headersSent = false } = {}) {
  const res = {
    headersSent,
    writableEnded: false,
    statusCode: 200,
    headers: {},
    body: null,
    status(code) {
      res.statusCode = code;
      return res;
    },
    set(name, value) {
      res.headers[name] = value;
      return res;
    },
    json(payload) {
      res.body = payload;
      res.writableEnded = true;
      return res;
    },
  };
  return res;
}

function fakeProxyReq() {
  return {
    destroyed: false,
    destroy() {
      this.destroyed = true;
    },
  };
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

test('gives up on a stalled upstream and answers 503 with Retry-After', async () => {
  const res = fakeRes();
  const req = { method: 'GET', url: '/api/sessions' };
  const upstream = fakeProxyReq();
  armUpstreamDeadline(upstream, req, res, 20);
  assert.equal(res.body, null, 'must not answer before the deadline elapses');
  await sleep(60);
  assert.equal(upstream.destroyed, true, 'the stalled upstream request must be abandoned');
  assert.equal(req.__deadlineAborted, true, 'must mark __deadlineAborted so on.error stays silent');
  assert.equal(res.statusCode, 503);
  assert.equal(res.headers['Retry-After'], '5');
  assert.match(res.body.message, /秒内没有响应/);
});

test('skips writing 503 when response is already ended or destroyed', async () => {
  const ended = fakeRes();
  ended.writableEnded = true;
  const u1 = fakeProxyReq();
  armUpstreamDeadline(u1, { method: 'GET', url: '/api/sessions' }, ended, 20);

  const destroyed = fakeRes();
  destroyed.destroyed = true;
  const u2 = fakeProxyReq();
  armUpstreamDeadline(u2, { method: 'GET', url: '/api/sessions' }, destroyed, 20);

  await sleep(60);
  assert.equal(u1.destroyed, false);
  assert.equal(u2.destroyed, false);
  assert.equal(ended.body, null);
  assert.equal(destroyed.body, null);
});

test('never writes 503 over a response that already started', async () => {
  // 响应头已发出（SSE 心跳正在流、或普通响应写了一半）：此时再写 503 会打断报文。
  const res = fakeRes({ headersSent: true });
  const upstream = fakeProxyReq();
  armUpstreamDeadline(upstream, { method: 'GET', url: '/api/agent/x/events' }, res, 20);
  await sleep(60);
  assert.equal(res.body, null);
  assert.equal(res.statusCode, 200);
  assert.equal(upstream.destroyed, false);
});

test('thresholds stay in the range the measured stalls need', () => {
  // 实测阻塞 3~4s、最长 >60s：截止线必须明显大于正常请求（2~3ms）又小于一次整段卡死。
  assert.equal(UPSTREAM_TTFB_DEADLINE_MS, 5000);
  assert.equal(UPSTREAM_SLOW_MS, 2000);
});

// pi-web 0.17.0 把上传放开到「单次合计 100MB」，单文件不再限 25MB。
// 上传的响应头要等整个 body 送到才有，所以截止线必须按手机上行带宽算，
// 而不是按「服务端多久算完」算 —— 否则大文件永远传不完就被判死。
test('an upload gets the upload window, not the compile/export window', () => {
  const upload = { method: 'POST', url: '/api/files/D%3A%5Cwork%2Frepo?type=upload&conflict=overwrite' };
  assert.equal(resolveUpstreamDeadlineMs(upload), UPLOAD_TTFB_DEADLINE_MS);

  const preview = { method: 'GET', url: '/api/files/x.pdf?type=preview' };
  const exportRoute = { method: 'POST', url: '/api/sessions/x/export' };
  const ordinary = { method: 'GET', url: '/api/sessions' };

  assert.equal(resolveUpstreamDeadlineMs(preview), LONG_UPSTREAM_TTFB_DEADLINE_MS);
  assert.equal(resolveUpstreamDeadlineMs(exportRoute), LONG_UPSTREAM_TTFB_DEADLINE_MS);
  // 普通接口仍然守着 5s：卡死的上游必须立刻暴露，不能跟着上传一起变宽松。
  assert.equal(resolveUpstreamDeadlineMs(ordinary), UPSTREAM_TTFB_DEADLINE_MS);
});

// `POST /api/agent/<id>` 同时挂着 prompt / get_state / compact：命令类型在 body 里，
// 网关流式转发读不到。带 `ttfb=long` 的命令拿 120s；没带的会话命令（旧版 App 的 prompt、
// 冷启动、MCP 预检最长 10s）拿 30s；GET 状态轮询仍守 5s 快速失败。
test('agent command routes get a 30s window, ttfb=long the long window, polls stay at 5s', () => {
  const compact = { method: 'POST', url: '/api/agent/abc?ttfb=long' };
  const prompt = { method: 'POST', url: '/api/agent/abc' };
  const promptWithQuery = { method: 'POST', url: '/api/agent/abc?ttfb=long' };
  const newSession = { method: 'POST', url: '/api/agent/new' };
  const lease = { method: 'POST', url: '/api/agent/abc/lease' };
  const statePoll = { method: 'GET', url: '/api/agent/abc' };
  const abort = { method: 'POST', url: '/api/agent/abc' };

  assert.equal(resolveUpstreamDeadlineMs(compact), LONG_UPSTREAM_TTFB_DEADLINE_MS);
  assert.equal(resolveUpstreamDeadlineMs(prompt), AGENT_COMMAND_TTFB_DEADLINE_MS);
  assert.equal(resolveUpstreamDeadlineMs(abort), AGENT_COMMAND_TTFB_DEADLINE_MS);
  // 带图的提示词上行可能远超 30s：App 带 ttfb=long 时拿 120s。
  assert.equal(resolveUpstreamDeadlineMs(promptWithQuery), LONG_UPSTREAM_TTFB_DEADLINE_MS);
  // 新会话的 runtime spawn 也要长窗口。
  assert.equal(resolveUpstreamDeadlineMs(newSession), LONG_UPSTREAM_TTFB_DEADLINE_MS);
  assert.ok(AGENT_COMMAND_TTFB_DEADLINE_MS > 10_000, 'MCP 预检上限 10s 必须小于命令窗口');
  // 状态轮询与续租不得跟着放宽：卡死的上游要立刻暴露。
  assert.equal(resolveUpstreamDeadlineMs(statePoll), UPSTREAM_TTFB_DEADLINE_MS);
  assert.equal(resolveUpstreamDeadlineMs(lease), UPSTREAM_TTFB_DEADLINE_MS);
});

// pi-web 0.27.0 冷启动后首次 GET /api/models 可能超过 5s；模型刷新还要拉远端目录。
test('model catalog routes get a 30s window while session polls stay at 5s', () => {
  const models = { method: 'GET', url: '/api/models' };
  const modelsWithQuery = { method: 'GET', url: '/api/models?ttfb=long' };
  const refresh = { method: 'POST', url: '/api/models/refresh' };
  const otherPost = { method: 'POST', url: '/api/models/enabled' };
  const sessions = { method: 'GET', url: '/api/sessions' };

  assert.equal(resolveUpstreamDeadlineMs(models), MODEL_CATALOG_TTFB_DEADLINE_MS);
  assert.equal(resolveUpstreamDeadlineMs(modelsWithQuery), LONG_UPSTREAM_TTFB_DEADLINE_MS);
  assert.equal(resolveUpstreamDeadlineMs(refresh), MODEL_CATALOG_TTFB_DEADLINE_MS);
  assert.equal(resolveUpstreamDeadlineMs(otherPost), UPSTREAM_TTFB_DEADLINE_MS);
  assert.equal(resolveUpstreamDeadlineMs(sessions), UPSTREAM_TTFB_DEADLINE_MS);
});

test('the upload window covers a 100MB upload on a slow mobile uplink', () => {
  // 100MB 在 200KB/s（弱网 4G 的常见上行）需要 512s，必须仍然小于截止线。
  const hundredMbAt200KbPerSecond = (100 * 1024 * 1024) / (200 * 1024);
  assert.ok(
    UPLOAD_TTFB_DEADLINE_MS / 1000 > hundredMbAt200KbPerSecond,
    `upload deadline ${UPLOAD_TTFB_DEADLINE_MS}ms must exceed ${Math.round(hundredMbAt200KbPerSecond)}s`
  );
});

// pi-web 0.20.0 新增文件树写操作与 upload-check：
// - type=delete 在 Windows 上递归删大目录可能超过 5s，需要长窗口；
// - type=upload-check / mkdir / move 都是快请求，不得被误放宽到 10 分钟上传窗口。
test('file manage operations get precise deadlines and write-mutation detection', () => {
  const del = { method: 'POST', url: '/api/files/D%3A/work/old-dir?type=delete' };
  const mkdir = { method: 'POST', url: '/api/files/D%3A/work?type=mkdir' };
  const move = { method: 'POST', url: '/api/files/D%3A/work/a.txt?type=move' };
  const check = { method: 'POST', url: '/api/files/D%3A/work?type=upload-check' };

  assert.equal(resolveUpstreamDeadlineMs(del), LONG_UPSTREAM_TTFB_DEADLINE_MS);
  assert.equal(resolveUpstreamDeadlineMs(mkdir), UPSTREAM_TTFB_DEADLINE_MS);
  assert.equal(resolveUpstreamDeadlineMs(move), UPSTREAM_TTFB_DEADLINE_MS);
  assert.equal(resolveUpstreamDeadlineMs(check), UPSTREAM_TTFB_DEADLINE_MS);

  assert.deepEqual(parseFileWriteMutation(mkdir), { type: 'mkdir', targetPath: 'D:/work' });
  assert.deepEqual(parseFileWriteMutation(del), { type: 'delete', targetPath: 'D:/work/old-dir' });
  assert.deepEqual(parseFileWriteMutation(move), { type: 'move', targetPath: null });
  assert.deepEqual(
    parseFileWriteMutation({ method: 'POST', url: '/api/files/%2Fhome%2Fuser%2Frepo?type=mkdir' }),
    { type: 'mkdir', targetPath: '/home/user/repo' }
  );
  assert.equal(parseFileWriteMutation(check), null);
  assert.equal(parseFileWriteMutation({ method: 'GET', url: '/api/files/D%3A/work?type=list' }), null);
});
