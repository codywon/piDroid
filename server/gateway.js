const express = require('express');
const { createProxyMiddleware } = require('http-proxy-middleware');
const qrcode = require('qrcode-terminal');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
const os = require('os');
const http = require('http');
const { spawn } = require('child_process');
const frpClient = require('./frp-client');
const { summarize } = require('./latency-stats');
const { UpstreamCache } = require('./upstream-cache');
const { redactUrl } = require('./crash-forensics');
const { killProcessTree, rotateFileIfOversized } = require('./startup-probe');

const PORT = parseInt(process.env.GATEWAY_PORT || '4100', 10);
// pi-web 官方默认端口为 30141 (取自 π ≈ 3.141)
const DEFAULT_TARGET = process.env.PI_WEB_URL || 'http://127.0.0.1:30141';
let TARGET = DEFAULT_TARGET;
const TOKEN_FILE = path.join(__dirname, '.token');

// 固定域名隧道（Cloudflare Named Tunnel）：
// 设置 PI_TUNNEL_NAME + PI_TUNNEL_HOSTNAME，或让 detectStableTunnelFromConfig()
// 从 `~/.cloudflared/config.yml` 自动识别。两者都拿到时，网关不再启动临时
// trycloudflare 隧道，而是直接拉起已绑定自有域名的命名隧道，公网地址每次重启都相同。
//
// 为什么值得自动识别：Quick Tunnel 每次重启都换随机域名，手机里存的旧地址会永久
// 失效，表现就是「一直自动重连中」，而 App 无从得知新域名、无法自愈。
//
// 安全约束：隧道名最终会进入 `spawn(..., { shell: true })` 的命令行，所以必须按
// 白名单校验。config.yml 是本地文件，但它的内容仍不该被当成 shell 片段执行。
const TUNNEL_NAME_PATTERN = /^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$/;const HOSTNAME_PATTERN = /^(?=.{1,253}$)(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\.)+[A-Za-z]{2,}$/;

function isSafeTunnelName(value) {
  return typeof value === 'string' && TUNNEL_NAME_PATTERN.test(value);
}

/**
 * 命名隧道进程的守望状态。
 *
 * `child` 每次重连都会换成新进程，所以不能只把最初的 PID 交给 launcher；
 * 退出时统一走 stopTunnel()（它会停止重连并杀掉当前子进程），
 * 否则 Ctrl+C 后可能在后台留一个孤儿隧道。
 */
const tunnelState = { child: null, timer: null, attempt: 0, stopping: false };

/** 主动停止命名隧道（重连不再发生），供 launcher 退出时调用。 */
function stopTunnel() {
  tunnelState.stopping = true;
  tunnelState.attempt = 0;
  if (tunnelState.timer) {
    clearTimeout(tunnelState.timer);
    tunnelState.timer = null;
  }
  const child = tunnelState.child;
  tunnelState.child = null;
  if (child && child.pid) {
    killProcessTree(child.pid);
  }
}

function isSafeHostname(value) {
  return typeof value === 'string' && HOSTNAME_PATTERN.test(value);
}

/** 去掉 YAML 行尾注释（`service: … # x`），否则带注释的 ingress 会被误判为不匹配。 */
function stripYamlComment(line) {
  const idx = line.search(/\s#/);
  return idx === -1 ? line : line.slice(0, idx);
}
/**
 * 从 cloudflared ingress 的 service 值中提取本地端口号。
 * 仅匹配 `https?://host:port`（兼容引号与末尾 `/`），不把 `http_status:404` 误当端口 404。
 */
function extractServicePort(serviceValue) {
  const cleaned = String(serviceValue || '').trim().replace(/^["']|["']$/g, '').replace(/\/+$/, '');
  const m = cleaned.match(/^https?:\/\/(?:\[[^\]]+\]|[^/:\s]+):(\d{1,5})$/i);
  return m ? Number(m[1]) : null;
}

/**
 * 从 cloudflared 配置文本里取出（隧道名, 指向目标端口的 hostname）。
 * 纯函数：不读磁盘，便于单测。
 *
 * ingress 是列表项（以 `- ` 开头），条目内 `hostname` 与 `service` 顺序不限；
 * 只接受 `service` 端口等于 `expectedPort` 的条目 —— 指向别的服务的域名即使配上也会连不上。
 */
function parseStableTunnelConfig(text, expectedPort) {
  if (typeof text !== 'string' || !text) return null;
  const rawLines = text.split(/\r?\n/);

  let tunnelName = null;
  const entries = [];
  let current = null;

  for (const raw of rawLines) {
    const noComment = stripYamlComment(raw);
    const trimmed = noComment.trim();
    if (!trimmed) continue;

    if (!tunnelName) {
      const match = trimmed.match(/^tunnel:\s*["']?([^"'\s]+)/);
      if (match) {
        tunnelName = match[1];
        continue;
      }
    }

    // 顶层非列表 key 出现时，退出当前 ingress 条目
    if (/^[^\s-]/.test(noComment) && /^[A-Za-z0-9_-]+:/.test(trimmed)) {
      current = null;
      continue;
    }

    let itemLine = trimmed;
    if (/^-\s+/.test(trimmed) || trimmed === '-') {
      current = { hostname: null, port: null };
      entries.push(current);
      itemLine = trimmed.replace(/^-\s*/, '');
      if (!itemLine) continue;
    }
    if (!current) continue;

    const hostMatch = itemLine.match(/^hostname:\s*["']?([^"'\s]+)/);
    if (hostMatch) {
      current.hostname = hostMatch[1];
      continue;
    }
    const svcMatch = itemLine.match(/^service:\s*(.+)$/);
    if (svcMatch) {
      current.port = extractServicePort(svcMatch[1]);
    }
  }

  if (!tunnelName) return null;
  for (const entry of entries) {
    if (entry.hostname && entry.port === expectedPort) {
      return { tunnelName, hostname: entry.hostname, targetPort: expectedPort };
    }
  }
  return null;
}

/**
 * 扫描 `~/.cloudflared/config.yml`（或 .yaml）。
 * 返回 `{ tunnel, notes }`：notes 记录「有配置但没匹配上」的原因，由调用方提示用户，
 * 避免静默回退到 Quick Tunnel 后又是一轮无从排查的「自动重连中」。
 */
function detectStableTunnelFromConfig(expectedPort) {
  const home = process.env.USERPROFILE || process.env.HOME || '';
  if (!home) return { tunnel: null, notes: [] };

  for (const fileName of ['config.yml', 'config.yaml']) {
    const filePath = path.join(home, '.cloudflared', fileName);
    let text;
    try {
      text = fs.readFileSync(filePath, 'utf8');
    } catch {
      continue;
    }
    const parsed = parseStableTunnelConfig(text, expectedPort);
    if (parsed) return { tunnel: { ...parsed, filePath }, notes: [] };

    const usedPort = (text.match(/^\s*(?:-\s*)?service:\s*["']?https?:\/\/(?:\[[^\]]+\]|[^\s/:]+):(\d{1,5})\/*["']?(?:\s+#.*)?$/im) || [])[1];
    return {
      tunnel: null,
      notes: [
        usedPort
          ? `${filePath} 的 ingress 指向端口 ${usedPort}，不是网关端口 ${expectedPort}`
          : `${filePath} 里没有可用的 tunnel / hostname（或缺少指向 ${expectedPort} 的 ingress）`,
      ],
    };
  }
  return { tunnel: null, notes: [] };
}

/**
 * 本次要用的固定域名隧道：环境变量优先，其次配置文件；拿到后统一白名单校验。
 * 端口由调用方传入实际的监听端口，避免与 `--port` / `start({port})` 出现第二份真值。
 */
function resolveStableTunnel(expectedPort) {
  let name = (process.env.PI_TUNNEL_NAME || '').trim();
  let hostname = (process.env.PI_TUNNEL_HOSTNAME || '')
    .trim()
    .replace(/^https?:\/\//i, '')
    .replace(/\/+$/, '');
  let source = name && hostname ? 'env' : null;
  const notes = [];

  if (!source) {
    const detected = detectStableTunnelFromConfig(expectedPort);
    notes.push(...detected.notes);
    if (detected.tunnel) {
      name = detected.tunnel.tunnelName;
      hostname = detected.tunnel.hostname;
      source = 'config';
    }
  }
  if (!source) return { tunnel: null, notes };

  if (!isSafeTunnelName(name)) {
    notes.push(`隧道名 "${name}" 含不允许的字符（只接受字母/数字/下划线/连字符），已忽略固定域名隧道`);
    return { tunnel: null, notes };
  }
  if (!isSafeHostname(hostname)) {
    notes.push(`hostname "${hostname}" 不是合法域名，已忽略固定域名隧道`);
    return { tunnel: null, notes };
  }
  return { tunnel: { name, hostname, source }, notes };
}

/**
 * 公网通道模式：frp（默认）/ cloudflare（--tunnel）/ none（--local）。
 *
 * 默认改为 frp 的原因：Cloudflare 的入口 IP 由 Anycast 决定，国内直连常绕到
 * 美国西海岸并被 QoS 丢包，手机端表现为「获取会话列表失败」「一直自动重连中」；
 * 自建服务器 + frp 走 TCP 直连（100~200ms）明显更稳。
 *
 * 优先级：options.tunnelMode（launcher 传入） > 命令行 flag > 旧字段 autoTunnel > 默认 frp。
 */
function resolveTunnelMode({ explicit, autoTunnel, argv = [] } = {}) {
  const value = typeof explicit === 'string' ? explicit.trim().toLowerCase() : '';
  if (value === 'frp' || value === 'cloudflare' || value === 'none') return value;

  const list = Array.isArray(argv) ? argv : [];
  if (list.includes('--local') || list.includes('--no-tunnel')) return 'none';
  if (list.includes('--tunnel') || list.includes('--cloudflare')) return 'cloudflare';
  if (list.includes('--frp')) return 'frp';

  // 兼容旧调用方：start({ autoTunnel: false }) 的语义是「本次不要公网通道」
  if (autoTunnel === false) return 'none';
  if (autoTunnel === true) return 'cloudflare';
  return 'frp';
}

// 命令行参数解析
const args = process.argv.slice(2);
let customUrlArg = null;
const urlIndex = args.indexOf('--url');
if (urlIndex !== -1 && args[urlIndex + 1]) {
  customUrlArg = args[urlIndex + 1];
}

// 1. 获取或生成安全 Auth Token
// 文件权限收紧为 0600：token 等同于网关的全部权限，不该让同机其他用户读到。
// 内容为空或过短（历史上被截断过）时直接重建，避免出现空 token 被当成合法凭证。
const TOKEN_MIN_LENGTH = 20;

function writeTokenFile(token) {
  fs.writeFileSync(TOKEN_FILE, token, { encoding: 'utf8', mode: 0o600 });
  try {
    fs.chmodSync(TOKEN_FILE, 0o600);
  } catch (e) {
    // Windows 等不支持 POSIX 权限的文件系统上忽略
  }
}

function getOrCreateToken() {
  if (fs.existsSync(TOKEN_FILE)) {
    const existing = fs.readFileSync(TOKEN_FILE, 'utf8').trim();
    if (existing.length >= TOKEN_MIN_LENGTH) return existing;
    console.warn('[Gateway] 已有 token 文件为空或过短，将重新生成');
  }
  const newToken = 'pi_' + crypto.randomBytes(16).toString('hex');
  writeTokenFile(newToken);
  return newToken;
}

const AUTH_TOKEN = getOrCreateToken();

// 模型运行时预热：
// 以前 SDK 是「第一次点魔棒才加载」，而 ModelRuntime.create() 从盘上读模型目录
// 本身要几十毫秒到 1 秒，叠加在用户第一次点击的等待上。现在网关启动后异步预热，
// 用户点的时候直接命中缓存。预热失败不阻塞启动（用户可能还没配模型）。
let promptEnhancementWarmUp = null;

/** 恒定时间比较，避免通过响应耗时逐字节猜出 token。 */
function safeTokenEquals(provided, expected) {
  if (typeof provided !== 'string' || typeof expected !== 'string') return false;
  if (expected.length === 0) return false;
  const a = Buffer.from(provided, 'utf8');
  const b = Buffer.from(expected, 'utf8');
  // 长度不同直接否决（长度本身不是秘密），timingSafeEqual 要求等长
  if (a.length !== b.length) return false;
  try {
    return crypto.timingSafeEqual(a, b);
  } catch (e) {
    return false;
  }
}

// 2. 获取本机局域网 IP
function getLocalIp() {
  const interfaces = os.networkInterfaces();
  for (const name of Object.keys(interfaces)) {
    for (const iface of interfaces[name]) {
      if (iface.family === 'IPv4' && !iface.internal) {
        return iface.address;
      }
    }
  }
  return '127.0.0.1';
}

// 探测本地服务是否存活（走零 I/O 的 /api/home，避免触发重路由）
function checkServerAlive(targetUrl, timeout = 1000) {
  return new Promise((resolve) => {
    try {
      const url = new URL(targetUrl);
      const req = http.request({
        hostname: url.hostname,
        port: url.port,
        path: '/api/home',
        method: 'GET',
        timeout: timeout
      }, (res) => {
        res.resume();
        resolve(res.statusCode < 500);
      });
      req.on('error', () => resolve(false));
      req.on('timeout', () => { req.destroy(); resolve(false); });
      req.end();
    } catch (e) {
      resolve(false);
    }
  });
}

const app = express();
app.disable('x-powered-by');

// 3. 安全鉴权中间件
// 允许把 token 放在查询串里的路径：只有 GET SSE 事件流。浏览器 EventSource 无法
// 设置请求头，是唯一确实需要它的场景。其余请求一律要求 Authorization 头，
// 以免 token 落进反向代理 / CDN / Cloudflare Tunnel 的访问日志。
const QUERY_TOKEN_PATH_PATTERN = /\/events$/;

// 401 诊断日志：只记录长度和 UA，不打印 token 本身。
// 对 missing 按 3s 全局节流，对伪造/错误 token 按指纹（5s）与全局分钟上限节流，避免刷爆磁盘。
let lastAuthFailureLogAt = 0;
const MISSING_TOKEN_LOG_INTERVAL_MS = 3000;
const PRESENT_TOKEN_FP_INTERVAL_MS = 5000;
const AUTH_FAIL_GLOBAL_MAX_PER_MIN = 30;
const AUTH_FAIL_FP_CACHE_MAX = 256;
const presentAuthFailByFp = new Map();
let authFailWindowStart = 0;
let authFailWindowCount = 0;
let authLogQueue = Promise.resolve();
const LOG_DIR = path.join(__dirname, 'logs');
const AUTH_FAIL_LOG = path.join(LOG_DIR, 'auth-fail.log');

function tokenFingerprint(value) {
  return crypto.createHash('sha256').update(String(value)).digest('hex').slice(0, 8);
}

/** 从 URL 查询串里剥掉 token 参数，避免鉴权通过后继续泄露到上游 pi-web 或日志中。 */
function stripTokenQuery(rawUrl) {
  if (typeof rawUrl !== 'string' || !rawUrl.includes('token=')) return rawUrl;
  const qIndex = rawUrl.indexOf('?');
  if (qIndex < 0) return rawUrl;
  const pathname = rawUrl.slice(0, qIndex);
  const params = new URLSearchParams(rawUrl.slice(qIndex + 1));
  if (!params.has('token')) return rawUrl;
  params.delete('token');
  const qs = params.toString();
  return qs ? `${pathname}?${qs}` : pathname;
}

const AUTH_TOKEN_FP = tokenFingerprint(AUTH_TOKEN);
function logAuthFailure(req, token) {
  const hasToken = typeof token === 'string' && token.length > 0;
  const provided = hasToken ? `present(len=${token.length})` : 'missing';
  const now = Date.now();
  const fp = hasToken ? tokenFingerprint(token) : 'none';

  if (!hasToken) {
    if (now - lastAuthFailureLogAt < MISSING_TOKEN_LOG_INTERVAL_MS) return;
    lastAuthFailureLogAt = now;
  } else {
    const lastFpAt = presentAuthFailByFp.get(fp) || 0;
    if (now - lastFpAt < PRESENT_TOKEN_FP_INTERVAL_MS) return;
    if (presentAuthFailByFp.size >= AUTH_FAIL_FP_CACHE_MAX) {
      const oldestKey = presentAuthFailByFp.keys().next().value;
      if (oldestKey !== undefined) presentAuthFailByFp.delete(oldestKey);
    }
    presentAuthFailByFp.set(fp, now);

    if (now - authFailWindowStart >= 60_000) {
      authFailWindowStart = now;
      authFailWindowCount = 0;
    }
    if (authFailWindowCount >= AUTH_FAIL_GLOBAL_MAX_PER_MIN) return;
    authFailWindowCount += 1;
  }

  const ua = (req.headers['user-agent'] || 'n/a').toString().replace(/[\r\n]+/g, ' ').slice(0, 48);
  const pathOnly = (req.path || '/').split('?')[0].replace(/[\r\n]+/g, ' ');
  console.warn(`[auth] 401 ${req.method} ${pathOnly} token=${provided} ua=${ua}`);

  const line = [
    new Date().toISOString(),
    String(req.method || 'GET').replace(/[\r\n]+/g, ' '),
    pathOnly,
    provided,
    `fp=${fp}`,
    `expected=${AUTH_TOKEN_FP}`,
    `ip=${req.ip || (req.socket && req.socket.remoteAddress) || '?'}`,
    `ua=${ua}`
  ].join(' | ');

  // 异步排队落盘，防止 401 泛洪阻塞主事件循环
  authLogQueue = authLogQueue.then(async () => {
    try {
      await fs.promises.mkdir(LOG_DIR, { recursive: true });
      try {
        const st = await fs.promises.stat(AUTH_FAIL_LOG);
        if (st.size > 512 * 1024) {
          await fs.promises.rename(AUTH_FAIL_LOG, AUTH_FAIL_LOG + '.1');
        }
      } catch {}
      await fs.promises.appendFile(AUTH_FAIL_LOG, line + '\n');
    } catch {
      /* 日志写失败不影响鉴权结果 */
    }
  });
}

function authMiddleware(req, res, next) {
  let token = null;
  let usedQueryToken = false;

  const authHeader = req.headers['authorization'];
  const bearerMatch = typeof authHeader === 'string' ? authHeader.match(/^Bearer\s+(.+)$/i) : null;
  if (bearerMatch) {
    token = bearerMatch[1].trim();
  }

  if (!token && String(req.method || '').toUpperCase() === 'GET' && req.query && typeof req.query.token === 'string') {
    const reqPath = req.path || req.url || '';
    if (QUERY_TOKEN_PATH_PATTERN.test(reqPath)) {
      token = req.query.token;
      usedQueryToken = true;
    }
  }

  if (!safeTokenEquals(token, AUTH_TOKEN)) {
    // 排查用：只记录「有没有带 token、长度多少」，绝不打印 token 内容。
    // 长度 35 且不匹配通常意味着客户端手里还是上一轮轮换掉的旧 token。
    logAuthFailure(req, token);
    // `WWW-Authenticate: ... invalid_token` 是给客户端做**机器判定**用的：
    // App 只有看到这个标记才认定「本地 Token 失效」（停止轮询 + 提示重新扫码）。
    // 不能见到 401 就判 —— pi-web 自己会在模型 API Key 填错时返回 401 `Invalid API key`，
    // 那是另一回事，误判会把用户往「重新扫码」的死路上推。
    // 响应体里的 `code` 是同一件事的文本版，方便 curl / 日志肉眼比对。
    return res
      .status(401)
      .set('WWW-Authenticate', 'Bearer realm="pi-gateway", error="invalid_token"')
      .json({
        code: 'TOKEN_INVALID',
        error: 'Unauthorized',
        message: 'Invalid or missing authentication token.'
      });
  }

  if (usedQueryToken) {
    req.url = stripTokenQuery(req.url);
    if (typeof req.originalUrl === 'string') {
      req.originalUrl = stripTokenQuery(req.originalUrl);
    }
  }

  next();
}

/**
 * 网关自报的版本号直接取自 Android 工程的 versionName，
 * 避免出现「安装包是 1.6.4、网关自称 1.3.2」这种对不上的情况。
 */
function readAppVersion() {
  try {
    const gradleText = fs.readFileSync(
      path.join(__dirname, '..', 'app', 'build.gradle.kts'), 'utf8');
    const matched = gradleText.match(/versionName\s*=\s*"([^"]+)"/);
    if (matched) return matched[1];
  } catch (e) {
    // 非仓库布局（例如只拷贝了 server/）时退回 package.json
  }
  try {
    return JSON.parse(fs.readFileSync(path.join(__dirname, 'package.json'), 'utf8')).version;
  } catch (e) {
    return 'unknown';
  }
}

const APP_VERSION = readAppVersion();

// ── 提示词增强（伴侣网关自有能力，不代理给 pi-web）─────────────────────────
// 懒加载 ESM 模块：只有客户端真的点击增强时才加载 SDK，避免拖慢每次 /api/ping。
const { readEnhancementConfig } = require('./prompt-enhancement/config.js');
const PROMPT_ENHANCE_CONFIG = readEnhancementConfig();
let promptEnhancementModule = null;

function loadPromptEnhancement() {
  if (!promptEnhancementModule) {
    promptEnhancementModule = (async () => {
      const [{ createEnhancementService }, { createSdkModelClient }, { createPromptEnhancementHandler }] =
        await Promise.all([
          import('./prompt-enhancement/service.mjs'),
          import('./prompt-enhancement/model-client.mjs'),
          import('./prompt-enhancement/routes.mjs')
        ]);
      const service = createEnhancementService({
        modelClient: createSdkModelClient(),
        config: PROMPT_ENHANCE_CONFIG
      });
      return { service, handler: createPromptEnhancementHandler({ service }) };
    })().catch((error) => {
      // 加载失败不能把整个网关拖死：清空缓存，下次请求重试
      promptEnhancementModule = null;
      throw error;
    });
  }
  return promptEnhancementModule;
}

app.get('/api/ping', authMiddleware, (req, res) => {
  res.json({
    status: 'ok',
    device: os.hostname(),
    platform: process.platform,
    version: APP_VERSION,
    target: TARGET,
    timestamp: Date.now(),
    // 能力探测：旧客户端忽略；新客户端据此决定是否显示增强入口。
    // 这里只报「模块与配置是否就绪」，不加载 SDK、不调用模型。
    capabilities: {
      promptEnhancement: {
        version: 1,
        available: PROMPT_ENHANCE_CONFIG.enabled,
        maxDraftChars: PROMPT_ENHANCE_CONFIG.maxDraftChars,
        maxContextChars: PROMPT_ENHANCE_CONFIG.maxContextChars
      }
    }
  });
});

// 必须在 app.listen 之后再延后预热：模块顶层触发会在 require('./gateway') 阶段就抢占
// launcher 主线程加载整个 pi SDK，磁盘忙时阻塞 90~175s，导致连 pi-web 都没拉起就被
// supervisor 判死强杀陷入重启死循环，也会拖慢所有只引纯函数的单测。
let promptEnhancementWarmUpTimer = null;
function schedulePromptEnhancementWarmUp(delayMs = 2000) {
  if (!PROMPT_ENHANCE_CONFIG.enabled || promptEnhancementWarmUp || promptEnhancementWarmUpTimer) {
    return;
  }
  promptEnhancementWarmUpTimer = setTimeout(() => {
    promptEnhancementWarmUpTimer = null;
    if (promptEnhancementWarmUp) return;
    promptEnhancementWarmUp = (async () => {
      const startedAt = Date.now();
      try {
        const { service } = await loadPromptEnhancement();
        await service.prewarm?.();
        console.log(`[prompt-enhance] 已预热，耗时 ${Date.now() - startedAt}ms`);
      } catch (error) {
        console.warn(`[prompt-enhance] 预热失败（不影响网关其他功能）: ${error && error.message}`);
      }
    })();
  }, delayMs);
  if (typeof promptEnhancementWarmUpTimer.unref === 'function') {
    promptEnhancementWarmUpTimer.unref();
  }
}

// POST /api/mobile/prompt-enhance：必须是网关自有路由，且必须挂在反向代理之前
// （pi-web 没有这个路径，落到代理会得到 404）。鉴权沿用网关 Bearer Token。
app.post(
  '/api/mobile/prompt-enhance',
  authMiddleware,
  express.json({ limit: '256kb' }),
  async (req, res) => {
    if (!PROMPT_ENHANCE_CONFIG.enabled) {
      res.status(503).json({ requestId: null, code: 'ENHANCEMENT_UNAVAILABLE', message: '当前网关未启用提示词增强' });
      return;
    }
    const startedAt = Date.now();
    const provider = typeof req.body?.provider === 'string' ? req.body.provider : '?';
    const modelId = typeof req.body?.modelId === 'string' ? req.body.modelId : '?';
    // 为响应头提供延时信息（客户端不依赖，但排障时一眼能看出是「模型慢」还是「网络慢」）
    res.setHeader('X-Prompt-Enhance-Started-At', String(startedAt));
    // 记录失败原因码（仅 code + 稳定文案，绝不打印草稿或增强结果）。
    // 手机上只能看到一句 Toast，真正的排查线索在这行日志里。
    let failureCode = null;
    const originalJson = res.json.bind(res);
    res.json = (payload) => {
      if (payload && typeof payload === 'object' && typeof payload.code === 'string') {
        failureCode = payload.code;
      }
      return originalJson(payload);
    };
    res.on('finish', () => {
      const elapsed = Date.now() - startedAt;
      const suffix = failureCode ? ` code=${failureCode}` : '';
      console.log(`[prompt-enhance] ${provider}/${modelId} -> ${res.statusCode} ${elapsed}ms${suffix}`);
    });
    try {
      const { handler } = await loadPromptEnhancement();
      await handler(req, res);
    } catch (error) {
      if (!res.headersSent) {
        res.status(503).json({
          requestId: null,
          code: 'ENHANCEMENT_UNAVAILABLE',
          message: '提示词增强模块未就绪，请确认 server 目录已执行 npm install'
        });
      }
    }
  }
);

// 3.5 伴侣网关直接增强能力：支持读取/保存 SKILL.md 源码及在 PC 上创建远程项目工作区目录
function resolveHomePath(p) {
  if (!p || typeof p !== 'string') return '';
  if (p.startsWith('~/') || p.startsWith('~\\')) {
    return path.join(os.homedir(), p.slice(2));
  }
  return p;
}

// ── 3.5.0 路径边界 ─────────────────────────────────────────────────────────
// 技能文档读写、媒体原文件这三个接口都能直接碰 PC 磁盘。Token 只能挡住
// 「没拿到密钥的人」，挡不住「密钥泄漏之后把接口当任意文件读写器用」，
// 所以每条路径都必须先落进白名单根目录，再做文件操作。
// 判断一律基于 realpath（解析符号链接与 ..），避免 `skills/../../` 或软链接逃逸。

/** target 是否在 root 之内（含 root 本身）；win32 下 path.relative 大小写不敏感。 */
function isPathInside(root, target) {
  if (!root || !target) return false;
  const rel = path.relative(root, target);
  return rel === '' || (!rel.startsWith('..' + path.sep) && rel !== '..' && !path.isAbsolute(rel));
}

/**
 * 取 realpath；目标还不存在（新建技能文件）时，解析最近的已存在祖先再拼回剩余段。
 * 解析失败退回 path.resolve —— 调用方随后一定会被 isPathInside 判掉。
 */
function realPathLoose(target) {
  const absolute = path.resolve(target);
  const missing = [];
  let current = absolute;
  for (let i = 0; i < 64; i += 1) {
    try {
      return path.join(fs.realpathSync.native(current), ...missing.slice().reverse());
    } catch (e) {
      const parent = path.dirname(current);
      if (parent === current) return absolute;
      missing.push(path.basename(current));
      current = parent;
    }
  }
  return absolute;
}

/** 路径中是否有名为 segment 的目录段（大小写不敏感）。 */
function hasPathSegment(target, segment) {
  const wanted = String(segment).toLowerCase();
  return path
    .resolve(target)
    .split(/[\\/]+/)
    .some((part) => part.toLowerCase() === wanted);
}

/** 目录名 / 技能名必须是单独一段：不接受分隔符、`..` 与空串。 */
function isSafeNameSegment(name) {
  if (typeof name !== 'string') return false;
  const trimmed = name.trim();
  if (!trimmed || trimmed === '.' || trimmed === '..') return false;
  return !/[\\/\u0000]/.test(trimmed);
}

/**
 * 技能库根目录：与 pi 自己的发现规则一致（`~/.pi/agent/skills`、`<cwd>/.pi/skills`），
 * 另外保留历史实现支持的 `.claude/skills`。
 */
function skillRoots(rawCwd) {
  const roots = [
    path.join(os.homedir(), '.pi', 'agent', 'skills'),
    path.join(os.homedir(), '.claude', 'skills'),
  ];
  const cwd = typeof rawCwd === 'string' ? rawCwd.trim() : '';
  if (cwd) {
    const resolvedCwd = resolveHomePath(cwd);
    roots.push(path.join(resolvedCwd, '.pi', 'skills'));
    roots.push(path.join(resolvedCwd, '.claude', 'skills'));
  }
  return roots;
}

/**
 * 把「技能文档路径」收敛成磁盘真实路径；不合法返回 null。
 *
 * 允许两种形态（都必须以 `.md` 结尾，避免变成任意文本文件读写器）：
 *  1. 落在技能库根目录内（含项目级 `<cwd>/.pi/skills`）；
 *  2. 路径中带 `skills` 目录段 —— 技能包/临时技能的布局是
 *     `…/packages/<pkg>/skills/<name>/SKILL.md`，只按根目录白名单会把正常编辑挡掉。
 */
function resolveSkillDocument(rawPath, rawCwd) {
  if (typeof rawPath !== 'string') return null;
  const trimmed = rawPath.trim();
  if (!trimmed || !trimmed.toLowerCase().endsWith('.md')) return null;
  const resolved = realPathLoose(resolveHomePath(trimmed));
  for (const root of skillRoots(rawCwd)) {
    if (isPathInside(realPathLoose(root), resolved)) return resolved;
  }
  if (hasPathSegment(resolved, 'skills')) return resolved;
  return null;
}

/** 媒体预览允许的扩展名：既是 MIME 表，也是「只读这些类型」的白名单。 */
const MEDIA_MIME_BY_EXT = {
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.webp': 'image/webp',
  '.gif': 'image/gif',
  '.bmp': 'image/bmp',
  '.svg': 'image/svg+xml',
  '.pdf': 'application/pdf'
};

/**
 * 媒体原文件路径收敛：必须是已存在、扩展名在白名单内的文件，且落在会话工作目录
 * （`cwd`）内；没有 cwd 时退回主目录。
 *
 * 越界请求被拒绝不会让正常图片加载断掉：客户端还有 pi-web 的 `/api/files?path=`
 * 作为兜底，那条路由自带 isFilePathReferencedBySession 校验。
 *
 * @returns {{ path: string, contentType: string } | null}
 */
const DISALLOWED_MEDIA_ROOTS = new Set([
  'c:\\users', 'c:\\windows', 'c:\\program files', 'c:\\program files (x86)', 'c:\\programdata',
  '/etc', '/usr', '/var', '/home', '/users', '/root', '/tmp', '/system', '/library', '/proc', '/sys', '/dev'
]);

function isDisallowedMediaRoot(rootPath, platform = process.platform) {
  if (!rootPath || path.dirname(rootPath) === rootPath) return true;
  const norm = platform === 'win32'
    ? rootPath.replace(/\//g, '\\').replace(/\\+$/, '').toLowerCase()
    : (platform === 'darwin'
      ? rootPath.replace(/\/+$/, '').toLowerCase()
      : rootPath.replace(/\/+$/, ''));
  return DISALLOWED_MEDIA_ROOTS.has(norm);
}

function resolveMediaReadPath(rawPath, rawCwd) {
  if (typeof rawPath !== 'string') return null;
  const trimmed = rawPath.trim();
  if (!trimmed) return null;

  let candidate = resolveHomePath(trimmed);
  const cwd = typeof rawCwd === 'string' ? rawCwd.trim() : '';
  if (!path.isAbsolute(candidate)) {
    if (!cwd) return null;
    candidate = path.resolve(resolveHomePath(cwd), candidate);
  }

  const ext = path.extname(candidate).toLowerCase();
  const contentType = MEDIA_MIME_BY_EXT[ext];
  if (!contentType) return null;

  const resolved = realPathLoose(candidate);
  try {
    if (!fs.statSync(resolved).isFile()) return null;
  } catch (e) {
    return null;
  }

  let root;
  if (cwd) {
    root = realPathLoose(resolveHomePath(cwd));
    // 禁止把盘符根或系统/用户总目录当成工作区根目录，防止全盘读取
    if (isDisallowedMediaRoot(root)) return null;
    try {
      if (!fs.statSync(root).isDirectory()) return null;
    } catch {
      return null;
    }
  } else {
    root = realPathLoose(os.homedir());
  }
  return isPathInside(root, resolved) ? { path: resolved, contentType } : null;
}

// 自动检测并无损自愈本地 ~/.pi/agent/models.json（防止因缺失 baseUrl 的单模型数组或顶层 config 字段导致 pi 无法工作）
function autoHealLocalModelsJson(modelsJsonPath = path.join(os.homedir(), '.pi', 'agent', 'models.json')) {
  try {
    if (!fs.existsSync(modelsJsonPath)) return;
    const raw = fs.readFileSync(modelsJsonPath, 'utf8').trim();
    if (!raw) return;
    const parsed = JSON.parse(raw);
    if (!parsed || typeof parsed !== 'object') return;

    let modified = false;
    if (!parsed.providers || typeof parsed.providers !== 'object') {
      parsed.providers = {};
    }
    if (parsed.config && typeof parsed.config === 'object') {
      if (parsed.config.providers && typeof parsed.config.providers === 'object') {
        for (const [k, v] of Object.entries(parsed.config.providers)) {
          if (!parsed.providers[k] && v && typeof v === 'object') {
            parsed.providers[k] = v;
          }
        }
      }
      delete parsed.config;
      modified = true;
    }

    for (const [provKey, provObj] of Object.entries(parsed.providers)) {
      if (!provObj || typeof provObj !== 'object') continue;
      const baseUrl = typeof provObj.baseUrl === 'string' ? provObj.baseUrl.trim() : '';
      if (Array.isArray(provObj.models) && !baseUrl) {
        if (!provObj.modelOverrides || typeof provObj.modelOverrides !== 'object') {
          provObj.modelOverrides = {};
        }
        for (const m of provObj.models) {
          if (m && typeof m === 'object' && typeof m.id === 'string' && m.id.trim()) {
            const mId = m.id.trim();
            const ov = provObj.modelOverrides[mId] || {};
            if (typeof m.name === 'string' && m.name.trim()) ov.name = m.name.trim();
            if (typeof m.contextWindow === 'number') ov.contextWindow = m.contextWindow;
            if (typeof m.maxTokens === 'number') ov.maxTokens = m.maxTokens;
            if (typeof m.reasoning === 'boolean') ov.reasoning = m.reasoning;
            if (Array.isArray(m.input)) ov.input = m.input;
            provObj.modelOverrides[mId] = ov;
          }
        }
        delete provObj.models;
        if (!provObj.baseUrl) {
          delete provObj.api;
        }
        modified = true;
      }
    }

    if (modified) {
      fs.writeFileSync(modelsJsonPath + '.bak', raw, 'utf8');
      const tmpPath = `${modelsJsonPath}.tmp`;
      try {
        fs.writeFileSync(tmpPath, JSON.stringify(parsed, null, 2), 'utf8');
        fs.renameSync(tmpPath, modelsJsonPath);
      } catch (writeErr) {
        try { fs.unlinkSync(tmpPath); } catch {}
        throw writeErr;
      }
      console.log('[Gateway] 已自动修复 ~/.pi/agent/models.json 中的模型覆盖配置结构');
    }
  } catch (e) {
    // 文件不存在是正常情况；其余错误需要留痕，否则 models.json 没被修好时无从排查
    if (e && e.code !== 'ENOENT') {
      console.warn('[Gateway] 自动修复 models.json 失败:', e.message);
    }
  }
}

const SKILL_MAX_BYTES = 5 * 1024 * 1024;
app.get('/api/skills/content', authMiddleware, (req, res, next) => {
  const rawPath = (req.query.filePath || req.query.path || '').toString().trim();
  const rawBaseDir = (req.query.baseDir || '').toString().trim();
  const skillName = (req.query.name || req.query.skill || req.query.skillName || '').toString().trim();
  const rawCwd = (req.query.cwd || '').toString().trim();
  const hadExplicitTarget = Boolean(rawPath || rawBaseDir || skillName);

  try {
    const candidates = [];
    // 每个候选都先过路径守卫：技能名里带 `../`、或 filePath 指向技能库之外的文件都会被丢弃。
    const pushCandidate = (candidate) => {
      const safe = resolveSkillDocument(candidate, rawCwd);
      if (safe) candidates.push(safe);
    };
    if (rawPath) pushCandidate(rawPath);
    if (rawBaseDir) pushCandidate(path.join(resolveHomePath(rawBaseDir), 'SKILL.md'));
    if (skillName && isSafeNameSegment(skillName)) {
      pushCandidate(path.join(os.homedir(), '.pi', 'agent', 'skills', skillName, 'SKILL.md'));
      pushCandidate(path.join(os.homedir(), '.claude', 'skills', skillName, 'SKILL.md'));
      if (rawCwd) {
        const resolvedCwd = resolveHomePath(rawCwd);
        pushCandidate(path.join(resolvedCwd, '.pi', 'skills', skillName, 'SKILL.md'));
        pushCandidate(path.join(resolvedCwd, '.claude', 'skills', skillName, 'SKILL.md'));
      }
    }

    if (hadExplicitTarget && candidates.length === 0) {
      return res.status(403).json({ error: 'path outside allowed skill roots' });
    }

    for (const candidate of candidates) {
      if (candidate && fs.existsSync(candidate)) {
        const st = fs.statSync(candidate);
        if (!st.isFile()) continue;
        if (st.size > SKILL_MAX_BYTES) {
          return res.status(413).json({ error: 'skill document exceeds size limit' });
        }
        const content = fs.readFileSync(candidate, 'utf8');
        return res.json({ content, filePath: candidate });
      }
    }
  } catch (e) {
    // 交由下游 pi-web 继续处理
  }
  next();
});

app.put('/api/skills/content', authMiddleware, express.json({ limit: '5mb' }), (req, res) => {
  try {
    const body = req.body || {};
    const rawPath = (body.filePath || body.path || '').toString().trim();
    const skillName = (body.name || body.skill || '').toString().trim();
    const content = (body.content || '').toString();
    const rawCwd = (body.cwd || '').toString().trim();
    if (!rawPath && !skillName) {
      return res.status(400).json({ error: 'Missing filePath' });
    }
    if (skillName && !isSafeNameSegment(skillName)) {
      return res.status(400).json({ error: 'Invalid name: must be a single path segment' });
    }
    const requested = rawPath || path.join(os.homedir(), '.pi', 'agent', 'skills', skillName.trim(), 'SKILL.md');
    // 安全防护：只允许写技能库内（或带 skills 目录段）的 Markdown 文档。
    // 以前的 `.md 后缀` 检查挡不住 `~/xxx.md` 这类任意文件覆盖，也挡不住目录穿越。
    const resolved = resolveSkillDocument(requested, rawCwd);
    if (!resolved) {
      return res.status(400).json({
        error: 'Invalid filePath: only markdown files inside a skills directory can be modified'
      });
    }
    const dir = path.dirname(resolved);
    if (!fs.existsSync(dir)) {
      fs.mkdirSync(dir, { recursive: true });
    }
    fs.writeFileSync(resolved, content, 'utf8');
    res.json({ ok: true, filePath: resolved });
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

app.post('/api/cwd/browse', authMiddleware, express.json(), (req, res, next) => {
  try {
    const body = req.body && typeof req.body === 'object' ? req.body : {};
    if (body.name !== undefined && typeof body.name !== 'string') {
      return res.status(400).json({ error: 'Invalid name: must be a string' });
    }
    const targetFull = resolveHomePath(body.fullPath || body.cwd || '');
    const parentDir = resolveHomePath(body.path || body.dir || '');
    const childName = typeof body.name === 'string' ? body.name.trim() : '';
    // 该接口的用途是「在 PC 上新建工作区目录」，用户本来就能选任意盘符，所以不能拿
    // 主目录当白名单；但必须堵住两件事：相对路径被解析到网关自己的目录、以及
    // 子目录名里夹 `..\` 把目录建到别处。因此只接受绝对路径 / `~` 开头，子目录名必须是单段。
    const isAbsoluteOrHome = (p) =>
      !!p && (path.isAbsolute(p) || p.startsWith('~/') || p.startsWith('~\\'));
    for (const raw of [targetFull, parentDir].filter(Boolean)) {
      if (!isAbsoluteOrHome(raw)) {
        return res.status(400).json({ error: 'Only absolute paths can be created' });
      }
    }
    if (childName && !isSafeNameSegment(childName)) {
      return res.status(400).json({ error: 'Invalid name: must be a single path segment' });
    }
    const finalDir = targetFull || (parentDir && childName ? path.join(parentDir, childName) : parentDir);
    if (finalDir) {
      const normalizedDir = path.resolve(finalDir);
      fs.mkdirSync(normalizedDir, { recursive: true });
      return res.json({ ok: true, path: normalizedDir, cwd: normalizedDir });
    }
  } catch (e) {
    return res.status(400).json({ error: 'Invalid directory request' });
  }
  next();
});

// 3.55 App 崩溃上报：写到 logs/crash-*.log，供开发侧排查「闪退」。
// 只收纯文本堆栈（限制长度），文件名由服务端生成，不让客户端参与路径构造。
const CRASH_MAX_BYTES = 200 * 1024;
const CRASH_MAX_FILES = 20;
const CRASH_RATE_WINDOW_MS = 60_000;
const CRASH_RATE_MAX = 10;
let crashWindowStart = 0;
let crashWindowCount = 0;

function pruneOldCrashLogs() {
  try {
    const crashFiles = fs.readdirSync(LOG_DIR)
      .filter((name) => /^crash-.*\.log$/i.test(name))
      .map((name) => {
        const full = path.join(LOG_DIR, name);
        return { full, mtimeMs: fs.statSync(full).mtimeMs };
      })
      .sort((a, b) => b.mtimeMs - a.mtimeMs);
    for (const old of crashFiles.slice(CRASH_MAX_FILES)) {
      try { fs.unlinkSync(old.full); } catch {}
    }
  } catch {}
}

app.post(
  '/api/mobile/crash',
  authMiddleware,
  express.text({ type: '*/*', limit: CRASH_MAX_BYTES }),
  (req, res) => {
    const now = Date.now();
    if (now - crashWindowStart >= CRASH_RATE_WINDOW_MS) {
      crashWindowStart = now;
      crashWindowCount = 0;
    }
    if (crashWindowCount >= CRASH_RATE_MAX) {
      return res.status(429).json({ error: 'too many crash reports' });
    }
    crashWindowCount += 1;
    try {
      const body = typeof req.body === 'string' ? req.body : '';
      if (!body.trim()) return res.status(400).json({ error: 'empty crash report' });
      fs.mkdirSync(LOG_DIR, { recursive: true });
      const stamp = new Date().toISOString().replace(/[:.]/g, '-');
      const suffix = crypto.randomBytes(2).toString('hex');
      const file = path.join(LOG_DIR, `crash-${stamp}-${suffix}.log`);
      fs.writeFileSync(file, body.slice(0, CRASH_MAX_BYTES), 'utf8');
      pruneOldCrashLogs();
      console.warn(`[crash] App 崩溃日志已保存: ${file}`);
      return res.json({ ok: true, file: path.basename(file) });
    } catch (e) {
      console.warn('[crash] 保存失败:', e && e.message);
      return res.status(500).json({ error: 'failed to save crash report' });
    }
  }
);

// 3.6 支持直接读取工作区中的图片、SVG、PDF 原始文件供 App 渲染缩略图与全屏预览
app.get('/api/files/raw', authMiddleware, (req, res, next) => {
  try {
    const rawPath = (req.query.path || req.query.filePath || '').toString().trim();
    const rawCwd = (req.query.cwd || '').toString().trim();
    if (!rawPath) return next();

    // 必须是工作目录内的图片/PDF；越界一律 403（客户端会回落 pi-web 的兜底路由）。
    const media = resolveMediaReadPath(rawPath, rawCwd);
    if (!media) {
      return res.status(403).json({ error: 'path outside the allowed workspace' });
    }
    res.setHeader('Content-Type', media.contentType);
    res.setHeader('X-Content-Type-Options', 'nosniff');
    if (media.contentType === 'image/svg+xml') {
      res.setHeader('Content-Security-Policy', "default-src 'none'; sandbox");
    }
    res.setHeader('Cache-Control', 'private, max-age=300');
    return res.sendFile(media.path);
  } catch (e) {
    // 交由下游 pi-web 继续处理
  }
  next();
});

// 4. 反向代理到 pi-web（启用 HTTP Keep-Alive 连接池，避免高频轮询时反复创建销毁本地 socket）
const proxyAgent = new http.Agent({
  keepAlive: true,
  maxSockets: 100,
  keepAliveMsecs: 30000,
  timeout: 30000
});

// SSE（`/api/agent/<id>/events`）的空闲看门狗。
//
// 手机熄屏 / 切 4G / 进 Doze 之后，这条长连接会退化成「半开连接」：对端已经不读了，
// 但服务端收不到 FIN。http-proxy 的 pipe 会被客户端的写缓冲反压住，于是 pi-web
// 那边的事件队列一路涨（实测涨到 2277 KB、丢掉 26725 条可重建增量之后，
// Next.js 直接以 code 1 退出，整条链路 502 到下一次重启）。
//
// 判定口径对齐 pi-web 的心跳：`/api/agent/*/events` 每 30s 发一条 heartbeat，
// 所以「连续 3 个心跳周期没有收到任何字节」就足以说明这条流没有消费者，
// 主动断开，让 pi-web 立刻释放那条队列。写成心跳的倍数而不是孤立秒数，
// 改心跳周期时只改一处（与 App 侧 `PiSseClient.EVENT_HEARTBEAT_MS` 同口径）。
const SSE_HEARTBEAT_MS = 30_000;
const SSE_IDLE_TIMEOUT_MS = SSE_HEARTBEAT_MS * 3;

// 慢消费者（客户端跟不上）的看门狗。
//
// 只有 idle 看门狗是不够的：一个 24 KB/s 的活跃会话，90s 就能在 pi-web 那边
// 堆出跟实测一致的 2.2 MB 队列（`is behind (2277 KB queued)`）。
// 网关是唯一能看见「客户端写缓冲」的地方：`res.writableLength` 就是还没送出去的字节数，
// 它连续超阀值，说明手机已经跟不上了（弱网、熄屏、或 TCP 半死）。
// 这时不应继续反压上游让 pi-web 排队，而是直接断开：手机重连时会拿快照重建。
const SSE_BACKPRESSURE_BYTES = 256 * 1024;
const SSE_BACKPRESSURE_MS = 5_000;
const SSE_BACKPRESSURE_POLL_MS = 1_000;

function isEventStreamResponse(headers) {
  return String((headers && headers['content-type']) || '').includes('text/event-stream');
}

/**
 * 给一条 SSE 响应挂两个看门狗（导出是为了能单测，不启服务）：
 *
 * 1. **空闲**：连续 `idleMs` 没收到上游任何字节（连心跳也没有）；
 * 2. **慢消费者**：下游写缓冲连续 `backpressureMs` 超过 `backpressureBytes`。
 *
 * 任何字节（心跳、正文、工具事件）都会重置空闲计时；
 * 断开时同时销毁上下游：只关客户端会让 pi-web 继续排队，只关上游会让手机端挂死。
 */
function guardEventStreamIdle(proxyRes, req, res, idleMs = SSE_IDLE_TIMEOUT_MS, options = {}) {
  const backpressureBytes = options.backpressureBytes ?? SSE_BACKPRESSURE_BYTES;
  const backpressureMs = options.backpressureMs ?? SSE_BACKPRESSURE_MS;
  const pollMs = options.pollMs ?? SSE_BACKPRESSURE_POLL_MS;
  const label = redactUrl(`${(req && req.method) || 'GET'} ${(req && (req.originalUrl || req.url)) || ''}`);
  let timer = null;
  let poller = null;
  let slowSince = 0;

  const onDrain = () => {
    slowSince = 0;
  };

  const disarm = () => {
    if (timer) {
      clearTimeout(timer);
      timer = null;
    }
    if (poller) {
      clearInterval(poller);
      poller = null;
    }
    if (res && typeof res.off === 'function') {
      res.off('drain', onDrain);
    }
  };

  const kill = (reason) => {
    disarm();
    console.error(`[SSE] ${reason}，主动断开以避免 pi-web 继续往队列里堆事件: ${label}`);
    try { proxyRes.destroy(); } catch (e) {}
    try { res.destroy(); } catch (e) {}
  };

  const arm = () => {
    if (timer) clearTimeout(timer);
    timer = setTimeout(
      () => kill(`${Math.round(idleMs / 1000)}s 内没有收到任何事件（连心跳也没到），判定为僵尸长连接`),
      idleMs
    );
    // 不拖住进程退出：看门狗只是清理，不该成为 launcher 的存活原因
    if (typeof timer.unref === 'function') timer.unref();
  };

  proxyRes.on('data', arm);
  proxyRes.on('end', disarm);
  proxyRes.on('close', disarm);
  proxyRes.on('error', disarm);
  if (res && typeof res.on === 'function') {
    res.on('close', disarm);
    res.on('drain', onDrain);
  }
  arm();

  // 慢消费者：轮询下游还没送出去的字节数（兼顾 .pipe() 的 16 KB writableHighWaterMark 反压暂停）
  poller = setInterval(() => {
    const queued = res && typeof res.writableLength === 'number' ? res.writableLength : 0;
    const hwm =
      res && typeof res.writableHighWaterMark === 'number' && res.writableHighWaterMark > 0
        ? res.writableHighWaterMark
        : 16384;
    const isBackpressured =
      queued >= backpressureBytes ||
      Boolean(res && res.writableNeedDrain && queued >= Math.min(backpressureBytes, hwm));
    if (!isBackpressured) {
      slowSince = 0;
      return;
    }
    if (!slowSince) {
      slowSince = Date.now();
      return;
    }
    if (Date.now() - slowSince >= backpressureMs) {
      kill(
        `客户端写缓冲已积压 ${Math.round(queued / 1024)} KB 超过 ${Math.round(backpressureMs / 1000)}s（慢消费者）`
      );
    }
  }, pollMs);
  if (typeof poller.unref === 'function') poller.unref();
}

// 上游延迟观测：手机端「点了没反应」到底是 3ms 还是 3s，只有分位数能回答。
// 只采集不改变行为；每分钟落一行到 logs/upstream-latency.log，便于和 supervisor
// 的 probe-latency.csv 按时间对齐。平均值在这里没有意义：一次 3.8s 的阻塞会被
// 上百次 3ms 的请求抹平（这正是我们绕了半天的地方）。
const UPSTREAM_LATENCY_LOG = path.join(LOG_DIR, 'upstream-latency.log');
const UPSTREAM_SLOW_MS = 2000;
// 上游迟迟不给响应头就主动放弃。pi-web 卡死实测持续 3~60s，而手机端只会一直转圈；
// 5s 内给一个明确的 503 + Retry-After，客户端能立刻重试，而不是挂着等超时。
const UPSTREAM_TTFB_DEADLINE_MS = 5000;
const UPSTREAM_SAMPLE_LIMIT = 5000;
let upstreamSamples = [];

function recordUpstreamLatency(ms) {
  if (upstreamSamples.length >= UPSTREAM_SAMPLE_LIMIT) return;
  upstreamSamples.push(ms);
}

/**
 * 单次慢请求连 URL 一起落盘。分位数能告诉你「多慢」，但只有 URL 能告诉你「谁慢」：
 * 慢的全是同一个接口 → 客户端轮询触发；URL 每次都不同却总在整分钟附近 → 后台定时任务。
 * 两种因修法完全不同，所以这一行比另外十个统计量都值钱。
 */
function recordSlowUpstream(ms, req) {
  const url = redactUrl(String((req && req.url) || '').slice(0, 120));
  const line = `[${new Date().toISOString()}] slow ${ms}ms ${req && req.method} ${url}`;
  try {
    fs.mkdirSync(LOG_DIR, { recursive: true });
    rotateFileIfOversized(UPSTREAM_LATENCY_LOG);
    fs.appendFileSync(UPSTREAM_LATENCY_LOG, line + '\n');
  } catch {
    /* 日志写不进去不该拖垮网关 */
  }
}

function flushUpstreamLatency() {
  if (upstreamSamples.length === 0) return;
  const summary = summarize(upstreamSamples, UPSTREAM_SLOW_MS);
  upstreamSamples = [];
  const line = `[${new Date().toISOString()}] count=${summary.count} p50=${summary.p50} p95=${summary.p95} p99=${summary.p99} max=${summary.max} slow=${summary.slow}`;
  try {
    fs.mkdirSync(LOG_DIR, { recursive: true });
    rotateFileIfOversized(UPSTREAM_LATENCY_LOG);
    fs.appendFileSync(UPSTREAM_LATENCY_LOG, line + '\n');
  } catch {
    /* 日志写不进去不该拖垮网关 */
  }
}

const upstreamLatencyTimer = setInterval(flushUpstreamLatency, 60_000);
if (typeof upstreamLatencyTimer.unref === 'function') upstreamLatencyTimer.unref();

function clearUpstreamDeadline(req) {
  if (req && req.__upstreamDeadlineTimer) {
    clearTimeout(req.__upstreamDeadlineTimer);
    req.__upstreamDeadlineTimer = null;
  }
}

/**
 * 给一个上游请求挂上「响应头截止时间」定时器。
 * 抽成独立函数是为了能拿假 req/res/proxyReq 单测（同 guardEventStreamIdle 的做法）。
 */
function armUpstreamDeadline(proxyReq, req, res, deadlineMs = UPSTREAM_TTFB_DEADLINE_MS) {
  return setTimeout(() => {
    if (res.headersSent || res.writableEnded || res.destroyed) return;
    console.warn(`[Gateway] 上游 ${deadlineMs / 1000}s 未返回响应头，主动放弃 ${req.method} ${redactUrl(req.url)}`);
    if (req) req.__deadlineAborted = true;
    try {
      proxyReq.destroy();
    } catch {
      /* 已经断了 */
    }
    res.status(503).set('Retry-After', '5').json({
      error: 'Service Unavailable',
      message: `pi-web 在 ${deadlineMs / 1000} 秒内没有响应，请稍后重试`
    });
  }, deadlineMs);
}

// 耗时操作路由（上下文压缩、HTML 导出、预览转码）需要更宽裕的 TTFB 窗口，
// 避免 5s 默认截止线误杀客户端的长超时请求。
const LONG_UPSTREAM_TTFB_DEADLINE_MS = 120000;
// 上传不属于「服务端算得慢」：它的响应头要等手机把整个 body 送完才可能来（网关是边收边转发，
// 不是先攒完再发）。pi-web 0.17.0 起单次上传是合计 100MB，0.2MB/s 的上行就要 500s，
// 120s 的窗口会把正常上传杀成 503 —— 用户看到「上传失败」，文件其实还在路上。
const UPLOAD_TTFB_DEADLINE_MS = 600000;
// `POST /api/agent/<id>` 上挂着 prompt / get_state 等命令，命令类型在 body 里，网关流式转发
// 读不到。以前一律 5s，但 prompt 合法地会慢：
// - pi-web 发 prompt 前会等 MCP 服务器连上（`mcpPromptPreparation()` → `prepareForPrompt()`，
//   上限 `PROMPT_WAIT_MS = 10s`），服务器挂着时每次提示都要吃满这段时间；
// - 冷会话/刚重启的 pi-web 起一次 wrapper 也要几秒；
// - 请求体（尤其带图的提示词）还在手机上行 ⇒ frp 上传输时，pi-web 还没看到完整 body。
// 5s 截止线会把它们杀成 503，App 归类为「未确认」→ 2.5s 后判成「未能送达，已退回输入框」，
// 而服务端可能已经开始跑了。所以命令路由给 30s；状态轮询（GET）仍守 5s 快速失败。
const AGENT_COMMAND_TTFB_DEADLINE_MS = 30000;
// 模型目录（GET /api/models）首次访问要加载模型运行时并聚合各 provider 的模型，
// 冷启动实测可超过 5s（日志里多次出现 5s 截止线误杀）；手动刷新
// （POST /api/models/refresh）还会去拉远端目录。两者都不应套用 5s 快速失败窗口。
const MODEL_CATALOG_TTFB_DEADLINE_MS = 30000;
function resolveUpstreamDeadlineMs(req) {
  const url = String((req && req.url) || '').toLowerCase();
  const method = String((req && req.method) || '').toUpperCase();
  const pathname = url.split('?')[0];
  // POST /api/files/<dir>?type=upload&conflict=…（精确匹配 type=upload，避免把 type=upload-check 误放宽到 10 分钟）
  if (url.includes('/upload') || /[?&]type=upload(?:&|$)/.test(url)) {
    return UPLOAD_TTFB_DEADLINE_MS;
  }
  // 同一条路由上的命令不是一个量级：compact 要等一次完整的摘要生成（十几秒起），
  // prompt/steer/follow-up 有 MCP 预检（最长 10s）与冷启动；命令类型在 body 里，
  // 网关是流式转发、读不到 body，所以长命令由调用方在 URL 上标注 `ttfb=long`（App 现在
  // 给 compact / compact-abort / prompt 都带）。
  if (url.includes('ttfb=long')) {
    return LONG_UPSTREAM_TTFB_DEADLINE_MS;
  }
  // 新会话的 spawn（POST /api/agent/new）：冷启动一次 runtime（加载 SDK/扩展/MCP），
  // 不能套 5s。
  if (method === 'POST' && pathname === '/api/agent/new') {
    return LONG_UPSTREAM_TTFB_DEADLINE_MS;
  }
  // 会话命令（POST /api/agent/<id>，无子路径）：旧版 App 没带 ttfb=long 时也至少给 30s，
  // 否则 MCP 服务器挂着时每次发消息都变成「未能送达」。
  if (method === 'POST' && /^\/api\/agent\/[^/]+$/.test(pathname)) {
    return AGENT_COMMAND_TTFB_DEADLINE_MS;
  }
  if (method === 'GET' && pathname === '/api/models') {
    return MODEL_CATALOG_TTFB_DEADLINE_MS;
  }
  if (method === 'POST' && pathname === '/api/models/refresh') {
    return MODEL_CATALOG_TTFB_DEADLINE_MS;
  }
  if (
    url.includes('/compact') ||
    url.includes('/export') ||
    /[?&]type=preview(?:&|$)/.test(url) ||
    /[?&]type=delete(?:&|$)/.test(url) ||
    url.includes('/files/raw')
  ) {
    return LONG_UPSTREAM_TTFB_DEADLINE_MS;
  }
  return UPSTREAM_TTFB_DEADLINE_MS;
}

/** 识别 pi-web `/api/files/<path>` 的文件写操作，成功后需要失效对应的 file-index / git-status 缓存。 */
function parseFileWriteMutation(req) {
  if (!req || String(req.method || '').toUpperCase() !== 'POST') return null;
  const rawUrl = String(req.url || '');
  const qIndex = rawUrl.indexOf('?');
  const pathname = qIndex >= 0 ? rawUrl.slice(0, qIndex) : rawUrl;
  if (!pathname.startsWith('/api/files/')) return null;
  const params = new URLSearchParams(qIndex >= 0 ? rawUrl.slice(qIndex + 1) : '');
  const type = (params.get('type') || 'upload').toLowerCase();
  if (type !== 'upload' && type !== 'mkdir' && type !== 'move' && type !== 'delete') return null;
  if (type === 'move') {
    // move 的 destination 在 JSON body 中，流式代理不读取 body，保守清空全部缓存
    return { type, targetPath: null };
  }
  const rest = pathname.slice('/api/files/'.length);
  try {
    const joined = rest
      .split('/')
      .filter(Boolean)
      .map((seg) => decodeURIComponent(seg))
      .join('/');
    if (!joined) return { type, targetPath: null };
    const isPosixAbs = (rest.startsWith('/') || /^%2f/i.test(rest)) && !/^[A-Za-z]:/.test(joined);
    const decoded = isPosixAbs && !joined.startsWith('/') ? `/${joined}` : joined;
    return { type, targetPath: decoded };
  } catch {
    return { type, targetPath: null };
  }
}

const upstreamCaches = [];

function invalidateCachesForFileWrite(req) {
  const mutation = parseFileWriteMutation(req);
  if (!mutation) return 0;
  let removed = 0;
  for (const cache of upstreamCaches) {
    removed += cache.invalidatePath(mutation.targetPath);
  }
  return removed;
}

const proxy = createProxyMiddleware({
  target: TARGET,
  changeOrigin: true,
  // 禁止在首次 HTTP 请求时自动挂无鉴权的 server.on('upgrade')；
  // WebSocket 升级唯一由 server.on('upgrade') 鉴权后手动调用 proxy.upgrade(...)。
  ws: false,
  agent: proxyAgent,
  router: () => TARGET, // 动态支持更新后的目标端口
  on: {
    proxyReq: (proxyReq, req, res) => {
      // WebSocket 升级由 server.on('upgrade') 转交 proxy.upgrade 处理，这里不挂 HTTP 超时。
      if (String(req.headers.upgrade || '').toLowerCase() === 'websocket') return;
      req.__upstreamStartedAt = Date.now();
      req.__upstreamDeadlineTimer = armUpstreamDeadline(proxyReq, req, res, resolveUpstreamDeadlineMs(req));
      if (res && typeof res.on === 'function') {
        res.on('close', () => {
          clearUpstreamDeadline(req);
          if (!res.writableFinished && !proxyReq.destroyed) {
            req.__clientAborted = true;
            try {
              proxyReq.destroy();
            } catch {}
          }
        });
      }
    },
    error: (err, req, res) => {
      clearUpstreamDeadline(req);
      if (req && (req.__clientAborted || req.__deadlineAborted)) {
        return;
      }
      console.error(`[Gateway Error] 无法连接到本地 pi-web (${TARGET}):`, err.message);
      if (res && typeof res.status === 'function' && typeof res.json === 'function') {
        if (!res.headersSent && !res.writableEnded && !res.destroyed) {
          res.status(502).json({
            error: 'Bad Gateway',
            message: `无法连接到本地 pi-web (${TARGET})。请确认 pi-web 是否已在后台启动 (运行 pi-web 或 npx @agegr/pi-web)`
          });
        }
      } else if (res && typeof res.destroy === 'function') {
        try {
          res.destroy();
        } catch {}
      }
    },
    proxyRes: (proxyRes, req, res) => {
      clearUpstreamDeadline(req);
      proxyRes.on('error', (err) => {
        console.warn('[Gateway] upstream response error:', err && err.message ? err.message : String(err));
        try {
          if (res && typeof res.destroy === 'function' && !res.destroyed) {
            res.destroy();
          }
        } catch {}
      });
      if (req.__upstreamStartedAt) {
        const elapsed = Date.now() - req.__upstreamStartedAt;
        recordUpstreamLatency(elapsed);
        if (elapsed > UPSTREAM_SLOW_MS) recordSlowUpstream(elapsed, req);
      }
      if (proxyRes.statusCode >= 200 && proxyRes.statusCode < 300) {
        invalidateCachesForFileWrite(req);
      }
      if (isEventStreamResponse(proxyRes.headers)) {
        guardEventStreamIdle(proxyRes, req, res);
      }
    }
  }
});

// 实测（2026-11-12/13）：这两条路由在 pi-web 里是同步遍历文件系统，
//   /api/git/status  cwd=D:\myscript        → 4.8s
//   /api/file-index  cwd=D:\myscript        → **29s**（返回 272KB），直接把探针打到判死
// 期间 pi-web 整个不应答（CPU 却只有 0~6%，时间花在 lstat/open/read 的元数据等待上）。
// 网关按 cwd 缓存 + 过期先返旧值、后台单飞刷新，把阻塞从「每次轮询」降到「每 TTL 最多一次」。
const UPSTREAM_CACHE_MAX_BYTES = 16 * 1024 * 1024;
function fetchUpstreamJson(routePath, cwd) {
  return new Promise((resolve, reject) => {
    const target = new URL(`${routePath}?cwd=${encodeURIComponent(cwd)}`, TARGET);
    // file-index 单次要 29s，给 60s 才够；git/status 最长 4.8s，同用一个上限不碍事。
    const req = http.get(target, { timeout: 60000, agent: proxyAgent }, (res) => {
      const chunks = [];
      let totalBytes = 0;
      let settled = false;
      const fail = (err) => {
        if (settled) return;
        settled = true;
        reject(err);
      };
      res.on('data', (chunk) => {
        totalBytes += chunk.length;
        if (totalBytes > UPSTREAM_CACHE_MAX_BYTES) {
          req.destroy(new Error('upstream cached response too large'));
          fail(new Error('upstream cached response too large'));
          return;
        }
        chunks.push(chunk);
      });
      res.on('error', fail);
      res.on('aborted', () => fail(new Error('upstream response aborted')));
      res.on('close', () => {
        if (!settled && !res.complete) {
          fail(new Error('upstream closed prematurely'));
        }
      });
      res.on('end', () => {
        if (settled) return;
        settled = true;
        resolve({
          status: res.statusCode,
          contentType: res.headers['content-type'],
          body: Buffer.concat(chunks)
        });
      });
    });
    req.on('timeout', () => {
      req.destroy(new Error('upstream timeout'));
    });
    req.on('error', reject);
  });
}

// 缓存策略按「重建一次多贵」定 TTL：git 状态 2 分钟，文件索引 5 分钟（它变的只是文件列表）。
const CACHED_ROUTES = [
  { path: '/api/git/status', ttlMs: 120_000 },
  { path: '/api/file-index', ttlMs: 300_000 }
];

for (const route of CACHED_ROUTES) {
  const cache = new UpstreamCache({
    ttlMs: route.ttlMs,
    fetchStatus: (cwd) => fetchUpstreamJson(route.path, cwd)
  });
  upstreamCaches.push(cache);
  app.get(route.path, authMiddleware, async (req, res, next) => {
    const cwd = typeof req.query.cwd === 'string' ? req.query.cwd : '';
    if (!cwd) return next();
    const hasExtraQuery = Object.keys(req.query || {}).some(
      (k) => k !== 'cwd' && String(req.query[k] ?? '') !== ''
    );
    if (hasExtraQuery) return next();
    try {
      const { source, response } = await cache.get(cwd);
      if (!response) return next();
      res.status(response.status);
      if (response.contentType) res.set('content-type', response.contentType);
      res.set('x-gateway-cache', source);
      res.send(response.body);
    } catch (error) {
      // 缓存层自己出问题不能把请求吞了：交给代理原样走一遍，拿到真实错误。
      next();
    }
  });
}

app.use('/', authMiddleware, proxy);

app.use((err, req, res, next) => {
  if (!err) return next();
  if (res.headersSent || res.writableEnded || res.destroyed) return;
  const rawStatus = typeof err.status === 'number' ? err.status : err.statusCode;
  const status = typeof rawStatus === 'number' && rawStatus >= 400 && rawStatus < 600 ? rawStatus : 500;
  const message = status >= 500
    ? 'Internal Server Error'
    : (status === 413 ? 'Payload Too Large' : 'Bad Request');
  res.status(status).json({ error: message });
});

function printBannerAndQr(connectHost, isPiWebRunning, listenPort = PORT) {
  const localIp = getLocalIp();
  const hostName = os.hostname();
  const isInteractiveTty = Boolean(process.stdout && process.stdout.isTTY);

  console.log('\n======================================================');
  console.log('       🛡️  piDroid 安全网关   ');
  console.log('======================================================');
  // 用实际监听端口，不能用模块级 PORT：launcher 可以传 --port，
  // 写死 4100 会把用户引到一个没人在听的端口上。
  console.log(`[本地监听]  http://127.0.0.1:${listenPort}`);
  console.log(`[局域网直连] http://${localIp}:${listenPort}`);
  if (connectHost.startsWith('https://')) {
    console.log(`[公网外网直连] ${connectHost}  🌐 (全球任何网络可用)`);
  }
  if (isPiWebRunning) {
    console.log(`[目标 pi-web] ${TARGET}  ✓ (连接正常)`);
  } else {
    console.log(`[目标 pi-web] ${TARGET}  ⚠️ (未检测到运行，请确认已运行 pi-web)`);
  }
  if (!isInteractiveTty) {
    console.log(`[访问密钥 Token] fp=${AUTH_TOKEN_FP} (非交互终端已省略明文，请运行 show-pairing.cmd 查看)`);
    console.log('======================================================\n');
    return;
  }

  const connectUri = `pidroid://connect?url=${encodeURIComponent(connectHost)}&token=${AUTH_TOKEN}&name=${encodeURIComponent(hostName)}`;
  console.log(`[访问密钥 Token] ${AUTH_TOKEN}`);
  console.log('------------------------------------------------------');
  console.log('📱 请用手机 App 打开【扫码配对】，对准下方二维码扫码：\n');

  qrcode.generate(connectUri, { small: true });

  console.log('\n或在 App 中手动填入：');
  console.log(`  - 服务器地址: ${connectHost}`);
  console.log(`  - 访问 Token: ${AUTH_TOKEN}`);
  console.log('======================================================\n');
}

// 自动探测并启动网关
async function start(options = {}) {
  if (options.autoHeal !== false) {
    autoHealLocalModelsJson();
  }
  const listenPort = options.port ?? PORT;
  const targetOverride = options.target || customUrlArg || null;
  const tunnelMode = resolveTunnelMode({
    explicit: options.tunnelMode,
    autoTunnel: options.autoTunnel,
    argv: args
  });
  const isTunnelEnabled = tunnelMode === 'cloudflare';
  // 固定隧道按「实际监听端口」解析，避免与 `--port` / start({port}) 形成第二份真值。
  const stable = resolveStableTunnel(listenPort);

  // 先检查指定目标或 30141，再检查 3000（调用方已探明时直接复用结果，避免启动期重复探测）
  let isAlive = false;
  if (targetOverride && typeof options.targetAlive === 'boolean') {
    TARGET = targetOverride;
    isAlive = options.targetAlive;
  } else if (targetOverride) {
    TARGET = targetOverride;
    isAlive = await checkServerAlive(TARGET);
  } else {
    isAlive = await checkServerAlive('http://127.0.0.1:30141');
    if (isAlive) {
      TARGET = 'http://127.0.0.1:30141';
    } else {
      const is3000Alive = await checkServerAlive('http://127.0.0.1:3000');
      if (is3000Alive) {
        TARGET = 'http://127.0.0.1:3000';
        isAlive = true;
      }
    }
  }

  return new Promise((resolve, reject) => {
    const server = app.listen(listenPort, '0.0.0.0', () => {
      if (
        options.warmUp !== false &&
        (options.prewarmPromptEnhancement === true || process.env.PROMPT_ENHANCE_PREWARM === '1')
      ) {
        schedulePromptEnhancementWarmUp();
      }
      const actualPort = (server.address() && typeof server.address() === 'object' && server.address().port) || listenPort;
      const localIp = getLocalIp();
      const defaultHost = customUrlArg || process.env.TUNNEL_URL || `http://${localIp}:${actualPort}`;

      // 有固定隧道配置但没采用（端口不符 / 名字非法）：必须说出来，
      // 否则用户会静默掉回 Quick Tunnel，又一次陷入「自动重连中」且无从排查。
      if (isTunnelEnabled && stable.notes.length) {
        for (const note of stable.notes) {
          console.warn(`[tunnel] ⚠️ ${note}`);
        }
        console.warn('[tunnel] 已回退到 Quick Tunnel：本次公网地址是随机域名，重启后旧地址即失效。');
      }

      if (isTunnelEnabled && stable.tunnel) {
        stopTunnel();
        // 取出到局部常量：下面的事件回调里不必再写「stable.tunnel.」这层可空路径。
        const stableTunnel = stable.tunnel;
        // 固定域名隧道：地址由 Cloudflare 配置决定，无需再监听输出解析临时域名
        const publicUrl = `https://${stableTunnel.hostname}`;
        console.log(`\n🌐 正在启动固定域名隧道 "${stableTunnel.name}" -> ${publicUrl} ...`);

        // cloudflared 把运行日志写在 stderr，这里按行转发便于排查 404/1033。
        // 两处处理：
        // 1) 客户主动断开 SSE 时 cloudflared 会以 ERR 级别打印 "canceled by remote
        //    with error code 0"，这是正常现象（手机切页面/息屏/重连），不展示；
        // 2) 日志里会带上 EventSource 的 ?token=...，必须脱敏，不能落到控制台/日志。
        const pipeTunnelLogs = (readable, out) => {
          if (!readable) return;
          let buffer = '';
          readable.on('data', (chunk) => {
            buffer += chunk.toString();
            const lines = buffer.split(/\r?\n/);
            buffer = lines.pop() || '';
            for (const raw of lines) {
              const line = raw.replace(/\s+$/, '');
              if (!line.trim()) continue;
              if (/canceled by remote with error code 0/.test(line)) continue;
              const safe = redactUrl(line);
              out.write(`    [tunnel] ${safe}\n`);
            }
          });
        };

        /**
         * 拉起一次 cloudflared，并在它“自己死掉”时自动重连。
         *
         * 为什么需要守护：cloudflared 在所有 edge 连接同时断开时会直接
         * `no more connections active and exiting` 退出进程（实测 4 条 QUIC 连接
         * 会在同一秒集体掉线）。没有守护的话隧道就静默消失，手机端表现为
         * “一直自动重连中”，而网关本身完全健康 —— 用户根本无从判断该重启哪个。
         *
         * 为什么不强制 `--protocol http2`：本机实测 http2 连 Cloudflare 边缘直接
         * TLS handshake EOF（被网络环境拦），而默认的 auto/quic 能正常注册连接。
         * 协议就交给 cloudflared 自己选（默认 auto），我们只负责它死了就拉起来。
         */
        tunnelState.stopping = false;
        tunnelState.attempt = 0;

        const spawnTunnel = () => {
          const startedAt = Date.now();
          const child = spawn(
            'cloudflared',
            // 只能给一个位置参数（隧道名）；额外 flag 写在名字后面会被拒：
            // “accepts only one argument, the ID or name of the tunnel to run”。
            ['tunnel', 'run', stableTunnel.name],
            // cloudflared 在 Windows 走 shell 启动（cmd.exe）以便查找 .cmd，POSIX 直接执行二进制避免留孤儿进程。
            { shell: process.platform === 'win32', windowsHide: true }
          );
          pipeTunnelLogs(child.stdout, process.stdout);
          pipeTunnelLogs(child.stderr, process.stderr);

          child.on('error', (err) => {
            console.error(`\n[tunnel] 启动 ${stableTunnel.name} 失败: ${err.message}`);
            console.error('[tunnel] 请确认 cloudflared 已安装且已完成 cloudflared tunnel login / create / route dns');
          });

          child.on('exit', (code, signal) => {
            if (tunnelState.child === child) tunnelState.child = null;
            if (tunnelState.stopping) return;
            // 稳定运行超过 60s 后再掉，算一次新故障，退避重置
            if (Date.now() - startedAt > 60_000) tunnelState.attempt = 0;
            tunnelState.attempt += 1;
            const delayMs = Math.min(60_000, 2_000 * 2 ** (tunnelState.attempt - 1));
            console.warn(
              `\n[tunnel] ⚠️ 隧道连接断开（code=${code ?? '-'} signal=${signal ?? '-'}），` +
              `${Math.round(delayMs / 1000)}s 后自动重连（第 ${tunnelState.attempt} 次）`
            );
            if (tunnelState.timer) clearTimeout(tunnelState.timer);
            tunnelState.timer = setTimeout(() => {
              tunnelState.timer = null;
              if (tunnelState.stopping) return;
              tunnelState.child = spawnTunnel();
            }, delayMs);
            if (typeof tunnelState.timer.unref === 'function') tunnelState.timer.unref();
          });

          return child;
        };

        tunnelState.child = spawnTunnel();

        printBannerAndQr(publicUrl, isAlive, actualPort);
        resolve({
          server,
          tunnelProcess: tunnelState.child,
          publicUrl,
          token: AUTH_TOKEN,
          target: TARGET
        });
      } else if (isTunnelEnabled) {
        stopTunnel();
        console.log('\n⏳ 正在自动启动 Cloudflare Quick Tunnel 获取公网外网域名，请稍候...');
        tunnelState.stopping = false;
        tunnelState.attempt = 0;

        let resolvedOnce = false;
        const regex = /https:\/\/[a-zA-Z0-9-]+\.trycloudflare\.com/i;
        let fallbackTimer = null;

        function finishQuickTunnel(publicUrl, proc) {
          if (resolvedOnce) return;
          resolvedOnce = true;
          if (fallbackTimer) {
            clearTimeout(fallbackTimer);
            fallbackTimer = null;
          }
          printBannerAndQr(publicUrl, isAlive, actualPort);
          resolve({ server, tunnelProcess: proc, publicUrl, token: AUTH_TOKEN, target: TARGET });
        }

        const spawnQuickTunnel = () => {
          const startedAt = Date.now();
          let reconnectUrlLogged = false;
          const proc = spawn('cloudflared', ['tunnel', '--url', `http://127.0.0.1:${actualPort}`], {
            shell: process.platform === 'win32',
            windowsHide: true
          });

          const handleOutput = (data) => {
            const text = data.toString();
            const match = text.match(regex);
            if (!match) return;
            if (!resolvedOnce) {
              finishQuickTunnel(match[0], proc);
            } else if (!reconnectUrlLogged) {
              reconnectUrlLogged = true;
              console.log(`\n🌐 [tunnel] Quick Tunnel 重连成功 -> ${match[0]}`);
            }
          };

          proc.stdout.on('data', handleOutput);
          proc.stderr.on('data', handleOutput);

          proc.on('error', (err) => {
            console.error(`\n[tunnel] Quick Tunnel 启动失败: ${err.message}`);
            finishQuickTunnel(defaultHost, null);
          });

          proc.on('exit', (code, signal) => {
            if (tunnelState.child === proc) tunnelState.child = null;
            if (tunnelState.stopping) return;
            if (!resolvedOnce) {
              finishQuickTunnel(defaultHost, null);
            }
            if (Date.now() - startedAt > 60_000) tunnelState.attempt = 0;
            tunnelState.attempt += 1;
            const delayMs = Math.min(60_000, 2_000 * 2 ** (tunnelState.attempt - 1));
            console.warn(
              `\n[tunnel] ⚠️ Quick Tunnel 断开（code=${code ?? '-'} signal=${signal ?? '-'}），` +
              `${Math.round(delayMs / 1000)}s 后自动重连（第 ${tunnelState.attempt} 次）`
            );
            if (tunnelState.timer) clearTimeout(tunnelState.timer);
            tunnelState.timer = setTimeout(() => {
              tunnelState.timer = null;
              if (tunnelState.stopping) return;
              tunnelState.child = spawnQuickTunnel();
            }, delayMs);
            if (typeof tunnelState.timer.unref === 'function') tunnelState.timer.unref();
          });

          return proc;
        };

        const tunnelProcess = spawnQuickTunnel();
        tunnelState.child = tunnelProcess;

        fallbackTimer = setTimeout(() => {
          finishQuickTunnel(defaultHost, tunnelState.child);
        }, 10000);
        if (typeof fallbackTimer.unref === 'function') fallbackTimer.unref();

      } else if (tunnelMode === 'frp') {
        // frp：自建服务器 + TCP 直连（默认通道）。
        // 公网地址由 frpc toml 的 customDomains 推导（域名不写死在代码里），
        // 服务器侧由 nginx 把 /pi/ 反代到 frps 的 vhost 端口。
        const info = frpClient.startFrp({ localPort: actualPort });
        for (const note of info.notes) {
          console.warn(`[frp] ⚠️ ${note}`);
        }
        if (!info.ok) {
          console.warn('[frp] 未能启动 frp 隧道，本次只暴露局域网地址。');
          printBannerAndQr(defaultHost, isAlive, actualPort);
          resolve({ server, tunnelProcess: null, publicUrl: defaultHost, token: AUTH_TOKEN, target: TARGET });
          return;
        }
        console.log(`\n🌐 frp 隧道启动中 -> ${info.publicUrl || '(未知公网地址)'}`);
        console.log(`   配置文件: ${info.configPath}`);
        printBannerAndQr(info.publicUrl || defaultHost, isAlive, actualPort);
        resolve({
          server,
          tunnelProcess: info.child || null,
          publicUrl: info.publicUrl || defaultHost,
          token: AUTH_TOKEN,
          target: TARGET
        });
      } else {
        printBannerAndQr(defaultHost, isAlive, actualPort);
        resolve({ server, tunnelProcess: null, publicUrl: defaultHost, token: AUTH_TOKEN, target: TARGET });
      }
    });

    // WebSocket 升级请求不经过 Express 中间件，ws:false 下由这里独占鉴权。
    // 这里在 server 层单独校验一次 token，未授权直接断开；授权通过后转交 proxy.upgrade。
    server.on('upgrade', (req, socket, head) => {
      socket.on('error', () => {});
      const authHeader = req.headers['authorization'] || '';
      const bearerMatch = typeof authHeader === 'string' ? authHeader.match(/^Bearer\s+(.+)$/i) : null;
      let token = bearerMatch ? bearerMatch[1].trim() : null;
      let usedQueryToken = false;
      if (!token && typeof req.url === 'string') {
        const queryIndex = req.url.indexOf('?');
        if (queryIndex !== -1) {
          token = new URLSearchParams(req.url.slice(queryIndex + 1)).get('token');
          if (token) usedQueryToken = true;
        }
      }
      if (!safeTokenEquals(token, AUTH_TOKEN)) {
        socket.end(
          'HTTP/1.1 401 Unauthorized\r\n' +
          'WWW-Authenticate: Bearer realm="pi-gateway", error="invalid_token"\r\n' +
          'Connection: close\r\n\r\n'
        );
        return;
      }
      if (usedQueryToken && typeof req.url === 'string') {
        req.url = stripTokenQuery(req.url);
      }
      if (typeof proxy.upgrade === 'function') {
        proxy.upgrade(req, socket, head);
      }
    });

    server.on('close', () => {
      if (promptEnhancementWarmUpTimer) {
        clearTimeout(promptEnhancementWarmUpTimer);
        promptEnhancementWarmUpTimer = null;
      }
    });

    server.on('error', (err) => {
      reject(err);
    });
  });
}

if (require.main === module) {
  start().catch((err) => {
    console.error('[Gateway Fatal Error]', err.message);
    process.exit(1);
  });
}

function setTarget(nextTarget) {
  TARGET = nextTarget;
}

module.exports = {
  start,
  app,
  proxy,
  proxyAgent,
  getOrCreateToken,
  getLocalIp,
  checkServerAlive,
  printBannerAndQr,
  AUTH_TOKEN,
  // 导出给单测 / launcher：纯函数（不读磁盘、不启动进程）
  extractServicePort,
  parseStableTunnelConfig,
  detectStableTunnelFromConfig,
  isSafeTunnelName,
  isSafeHostname,
  resolveStableTunnel,
  stopTunnel,
  autoHealLocalModelsJson,
  fetchUpstreamJson,
  setTarget,
  // 路径边界（单测直接覆盖，不起服务）
  isPathInside,
  isSafeNameSegment,
  skillRoots,
  resolveSkillDocument,
  resolveMediaReadPath,
  isDisallowedMediaRoot,
  // 公网通道选择与 frp 守护
  resolveTunnelMode,
  stopFrp: frpClient.stopFrp,
  // SSE 空闲 / 慢消费者看门狗（单测直接喂假事件流，不启服务）
  SSE_HEARTBEAT_MS,
  SSE_IDLE_TIMEOUT_MS,
  SSE_BACKPRESSURE_BYTES,
  SSE_BACKPRESSURE_MS,
  isEventStreamResponse,
  guardEventStreamIdle,
  // 上游超时截止 + 延迟采样阈值（单测直接喂假 req/res，不启服务）
  UPSTREAM_TTFB_DEADLINE_MS,
  UPSTREAM_SLOW_MS,
  LONG_UPSTREAM_TTFB_DEADLINE_MS,
  UPLOAD_TTFB_DEADLINE_MS,
  AGENT_COMMAND_TTFB_DEADLINE_MS,
  MODEL_CATALOG_TTFB_DEADLINE_MS,
  resolveUpstreamDeadlineMs,
  parseFileWriteMutation,
  armUpstreamDeadline,
  stripTokenQuery,
  authMiddleware,
  logAuthFailure
};
