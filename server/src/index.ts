// SPDX-License-Identifier: AGPL-3.0-only
import { APP_TIMEZONE } from './tz';
import 'dotenv/config';
import express from 'express';
import cors from 'cors';
import http from 'node:http';
import https from 'node:https';
import path from 'node:path';
import fs from 'node:fs';
import { authRouter, JWT_SECRET } from './auth';
import { UPLOAD_DIR, encryptLegacyText } from './db';
import { hasDataKey } from './crypto';
import { pairsRouter } from './pairs';
import { devicesRouter } from './devices';
import { albumRouter } from './album';
import { apiRouter } from './routes';
import { adminRouter, initAdmin } from './admin';
import { meRouter } from './me';
import { seedInitialUser } from './seed';
import { initWebSocket } from './ws';
import { wsStats } from './ws';
import { startRetentionJob } from './retention';
import { startTripBackfillJob } from './tripbackfill';
import { startAliveWatchdog } from './alive';
import { startUploadHealthJob } from './uploadhealth';
import { readSmsConfig } from './sms';
import { runtimeHealthRouter } from './runtimehealth';

// ---- 版本号：以 package.json 为唯一来源，/api/health 直接暴露给客户端做兼容判断 ----
function readVersion(): string {
  try {
    const pkgPath = path.join(__dirname, '..', 'package.json');
    const pkg = JSON.parse(fs.readFileSync(pkgPath, 'utf8'));
    return String(pkg.version || '0.0.0');
  } catch {
    return process.env.APP_VERSION || '0.0.0';
  }
}
const VERSION = readVersion();
/**
 * 协议版本：客户端靠它判断「能不能连」，而不是拿版本号字符串硬比。
 * 只要 REST/WS 的报文形状没变，这个数就不动；改了字段语义才 +1。
 */
const PROTO = 1;
/**
 * 1.0.16 能力位：**不升协议号**。
 *
 * REST/WS 的报文形状没有变化，proto 仍是 1，老客户端（1.0.14 及更早）
 * 的 VersionCompat 判定依旧通过，不会因为服务端升级就弹「版本不兼容」。
 * 新功能是否存在，由客户端读这一组布尔值决定；老客户端直接忽略未知字段。
 * 服务端回滚到 1.0.14 时没有 features，客户端读到的全是 false，走老路径。
 */
const FEATURES = {
  primarySwitch: true,    // 切换主设备 / 共享设备定位展示开关
  displayLocation: true,  // 共享设备「当前定位」独立表
  cellular: true,         // device_status 蜂窝详情 9 列
  messageLimit: true,     // GET /api/messages 支持 limit
  ephemeralSync: true,    // POST /api/messages/sync 支持 ephemeral 不落库
  clientStatusTs: true,   // POST /api/device/status 采用客户端采集时刻
  // 1.0.18 能力位：后台控制台独立鉴权（不升 proto，App 报文形状没变）
  adminConsole: true,
  /*
   * 相册库能力位（M1 服务端基础）。
   * M1 只有上传/列表/详情，客户端据此决定要不要显示相册入口 ——
   * 服务端没升级时整块隐藏，而不是让用户点进去再看到 404。
   */
  album: true,
  // 1.6.7：设备主动上报的后台运行稳定性小时桶（App 设置 → 后台运行排查）
  runtimeHealth: true,
};
const STARTED_AT = Date.now();

/**
 * 后台与 App 的端口隔离：
 *  - PUBLIC_HTTPS_PORT（443）：App 的公网入口，绝不挂任何后台路径
 *  - ADMIN_PORT（18443，HTTPS）：后台专用端口，只挂 /admin 与 /api/admin，
 *    服务器上再用防火墙只放行管理员 IP；0 或 off 可关闭该监听
 *  - 本机 8787：完整能力，仅供服务器本机排障
 */
const PUBLIC_HTTPS_PORT = Number(process.env.HTTPS_PORT || 443);
const ADMIN_PORT_RAW = (process.env.ADMIN_PORT || '18443').trim();
const ADMIN_PORT = Number(ADMIN_PORT_RAW);
const ADMIN_ENABLED = ADMIN_PORT_RAW !== 'off' && ADMIN_PORT_RAW !== '0' && Number.isFinite(ADMIN_PORT);
const ADMIN_BIND_HOST = (process.env.ADMIN_BIND_HOST || '0.0.0.0').trim();

const app = express();
app.disable('x-powered-by');

/**
 * CORS 默认收紧：
 * 原生 App 不带 Origin，放行；浏览器跨站请求默认拒绝，确需放行时用 CORS_ORIGIN 白名单（逗号分隔）。
 * 之前默认 `*`，等于任何网页都能拿着用户浏览器里的上下文打接口。
 */
const corsOrigin = (process.env.CORS_ORIGIN || '').trim();
const allowAnyOrigin = corsOrigin === '*';
if (allowAnyOrigin) {
  console.warn('[todaylink] ⚠ CORS_ORIGIN=* 会允许任意网页调用接口，仅调试用；生产建议留空或写白名单');
}
app.use(
  cors({
    origin: allowAnyOrigin
      ? true
      : corsOrigin
        ? corsOrigin.split(',').map((s) => s.trim()).filter(Boolean)
        : (origin, callback) => callback(null, !origin),
    credentials: false,
    maxAge: 600,
  }),
);

/*
 * 1.1.0：上限从 2mb 提到 8mb。
 * 语音条是 base64 传的：60 秒 16kHz WAV 约 1.9MB，编码后 2.5MB，
 * 原来的 2mb 会直接把长一点的语音顶回 413。
 */
app.use(express.json({ limit: '32mb' }));

// 基础安全响应头（不引第三方依赖，够用且零成本）
app.use((req, res, next) => {
  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('X-Frame-Options', 'DENY');
  res.setHeader('Referrer-Policy', 'no-referrer');
  res.setHeader('Permissions-Policy', 'geolocation=(), microphone=(), camera=()');
  res.setHeader('Cross-Origin-Resource-Policy', 'same-site');
  if (req.secure || String(req.headers['x-forwarded-proto'] || '').includes('https')) {
    res.setHeader('Strict-Transport-Security', 'max-age=15552000; includeSubDomains');
  }
  /*
   * 1.4.0：业务接口一律 no-store。
   *
   * 这些响应里有位置、电量、聊天、验证码状态 —— 任何中间代理、运营商透明缓存、
   * 甚至手机浏览器历史缓存，都不该留副本。no-store 比 no-cache 更彻底：
   * 连磁盘都不写。静态资源（/uploads、/admin）不走 /api 前缀，不受影响。
   */
  if (req.path.startsWith('/api/')) {
    res.setHeader('Cache-Control', 'no-store');
  }
  next();
});

/**
 * 按「请求实际到达的端口」做隔离，**默认拒绝**。
 *
 * 旧实现只拦截「恰好是 443 或 18443」的请求：没配 TLS 时只监听 8787，
 * 或走 Nginx 反代（localPort 恒为上游端口）时两个判断都落空，
 * 于是 /admin 与 /api/admin/* 在公网明文端口上全部可达。
 *
 * 新规则：后台路径只在管理端口（或显式允许的本机回环）可达，其余一律 404；
 * 管理端口反过来只放行后台路径与只读 health。
 * 反代部署需显式 TRUST_PROXY=1，此时以 x-forwarded-port 判定真实到达端口。
 */
const isAdminPath = (p: string): boolean =>
  p === '/admin' || p.startsWith('/admin/') ||
  p === '/api/admin' || p.startsWith('/api/admin/');

const TRUST_PROXY = process.env.TRUST_PROXY === '1';
/** 本机 8787 排障要看后台时，必须显式 LOOPBACK_ADMIN=1；默认不给这个后门 */
const LOOPBACK_ADMIN = process.env.LOOPBACK_ADMIN === '1';

function isTrustedProxyPeer(req: express.Request): boolean {
  if (!TRUST_PROXY) return false;
  const ip = String(req.socket.remoteAddress || '');
  // 只信本机/内网反代送来的 X-Forwarded-Port；公网客户端伪造该头不再影响后台端口隔离
  return ip === '127.0.0.1' || ip === '::1' || ip === '::ffff:127.0.0.1'
    || /^10\./.test(ip) || /^192\.168\./.test(ip) || /^172\.(1[6-9]|2\d|3[01])\./.test(ip)
    || /^::ffff:10\./.test(ip) || /^::ffff:192\.168\./.test(ip)
    || /^::ffff:172\.(1[6-9]|2\d|3[01])\./.test(ip);
}

function arrivedPortOf(req: express.Request): number {
  if (isTrustedProxyPeer(req)) {
    const raw = String(req.headers['x-forwarded-port'] || '').split(',')[0].trim();
    if (/^\d{2,5}$/.test(raw)) return Number(raw);
  }
  return req.socket.localPort ?? 0;
}

function isLoopbackRequest(req: express.Request): boolean {
  const ip = String(req.socket.remoteAddress || '');
  // 经过反代时 remoteAddress 也是 127.0.0.1，不能据此当作本机直连
  const proxied = Boolean(
    req.headers['x-forwarded-for'] || req.headers['x-forwarded-proto'] || req.headers['x-forwarded-port'],
  );
  return !proxied && (ip === '127.0.0.1' || ip === '::1' || ip === '::ffff:127.0.0.1');
}

app.use((req, res, next) => {
  const arrivedPort = arrivedPortOf(req);
  const adminPath = isAdminPath(req.path);
  const onAdminPort = ADMIN_ENABLED && arrivedPort === ADMIN_PORT;
  const loopbackAllowed = LOOPBACK_ADMIN && isLoopbackRequest(req) && !TRUST_PROXY;
  if (adminPath && !onAdminPort && !loopbackAllowed) {
    res.status(404).json({ ok: false, message: '接口不存在' });
    return;
  }
  if (onAdminPort && !adminPath && req.path !== '/api/health') {
    res.status(404).json({ ok: false, message: '接口不存在' });
    return;
  }
  next();
});

app.get('/api/health', (_req, res) => {
  res.json({
    ok: true,
    service: 'todaylink-server',
    version: VERSION,
    // 协议版本：老服务端不返回该字段，客户端会退回「主次版本号比较」
    proto: PROTO,
    /*
     * 能力位：只增不删；老客户端忽略，回滚到旧服务端时客户端读不到即全 false。
     *
     * 1.5.0：smsLogin 动态计算 —— 短信通道没配模板/被关掉时是 false，
     * 客户端据此把「验证码登录」整个隐藏，而不是让用户点了才发现发不出去。
     */
    features: { ...FEATURES, smsLogin: !!readSmsConfig() },
    /*
     * 1.5.0：安装包分发地址由服务端下发，客户端包里不再写死 example.com。
     * 未配置时返回空串，客户端就不做更新检查（登录后才有意义）。
     */
    updateBase: String(process.env.APK_UPDATE_BASE || '').trim(),
    // 安装包分发开关：线上恒为 false，供部署验收断言「没有对外分发入口」
    apkDistribution: APK_DISTRIBUTION,
    // 字段级静态加密（不是端到端）；保留 encryption 兼容旧客户端/后台，新增含义明确的字段名
    fieldEncryption: hasDataKey() ? 'aes-256-gcm' : 'none',
    encryption: hasDataKey() ? 'aes-256-gcm' : 'none',
    uptimeSec: Math.round((Date.now() - STARTED_AT) / 1000),
    time: new Date().toISOString(),
    // 部署标准时区（北京时间 UTC+8）：所有官方部署方式（Docker / 服务器）固定此值
    timezone: APP_TIMEZONE,
    // 实时通道在线规模：用来判断「两台手机是不是真的还在连着」
    ws: wsStats(),
  });
});

// 注册开关：.env 里 ALLOW_REGISTRATION=false 时关闭注册（返回 403）
if (String(process.env.ALLOW_REGISTRATION || 'false').toLowerCase() !== 'true') {
  app.post('/api/auth/register', (_req, res) => {
    res.status(403).json({ ok: false, message: '注册已关闭，请联系管理员开通账号' });
  });
}

// 后台控制台：独立账号体系 / Cookie 会话 / CSRF / 审计，与 App 的 JWT 完全隔离。
// 首次启动会生成唯一超管的随机密码与 TOTP 密钥（见 data/admin-init.json）。
initAdmin();

// 可选：按 INITIAL_USER_PHONE / INITIAL_USER_PASSWORD 创建初始手机号 App 账号（已存在不覆盖）
seedInitialUser();

// 字段加密自检 + 存量明文迁移（幂等，几百条以内基本瞬间完成）
if (hasDataKey()) {
  const t0 = Date.now();
  const moved = encryptLegacyText();
  console.log(
    `[crypto] AES-256-GCM 字段级加密已启用 · ` +
      `本次加密 消息 ${moved.messages} 条 / 备忘录 ${moved.memos} 条 · ${Date.now() - t0}ms`,
  );
} else {
  console.warn('[crypto] 未配置 DATA_KEY，消息与备忘录以明文存储');
}

app.use('/api/admin', adminRouter);
app.use('/api/auth', authRouter);
app.use('/api/me', meRouter);
app.use('/api/pairs', pairsRouter);
app.use('/api/runtime-health', runtimeHealthRouter);
// 多设备共享账号：设备列表 / 绑定申请审批 / 撤销
app.use('/api/devices', devicesRouter);
// 相册库（M1）：pair 鉴权的共享照片，只存服务器、不落系统相册
app.use('/api/album', albumRouter);
// 线上不做安装包分发：/pub 静态直链默认关闭，只有显式设置环境变量才挂载。
// 撤回后即使 public/ 里残留历史包也不会对外可下载；要恢复分发需同时开开关并放文件。
const APK_DISTRIBUTION = process.env.ENABLE_APK_DISTRIBUTION === '1';
const PUB_DIR = path.join(__dirname, '..', 'public');
if (APK_DISTRIBUTION) {
  app.use(
    '/pub',
    express.static(PUB_DIR, {
      maxAge: '1h',
      setHeaders: (res, filePath) => {
        if (filePath.endsWith('.apk')) {
          res.setHeader('Content-Type', 'application/vnd.android.package-archive');
          res.setHeader('Content-Disposition', 'attachment');
        }
      },
    }),
  );
}

app.use('/api', apiRouter);

/*
 * 聊天图片 / 自定义表情。
 *
 * 不做鉴权：<img> 标签带不了 Authorization 头，加鉴权等于让所有图片都裂。
 * 文件名是 uuid，不可枚举；两人自用的口径下这个强度够了。
 * 不做目录列表，只读，禁掉 dotfile。
 */
/*
 * 1.4.0：上传目录补三处收紧。
 *
 * 原来只有 dotfiles:deny。问题在于 express.static 会按扩展名猜 Content-Type：
 * 有人把 .html / .svg 传进来（SVG 可以带 script），打开就是同源存储型 XSS。
 * 三处一起补：
 *   1. 扩展名白名单：只放行图片与语音，其余 404；
 *   2. fallthrough:false：找不到就 404，不要落到后面的路由去试别的处理器；
 *   3. nosniff + sandbox CSP：即使 Content-Type 判断出错，浏览器也不执行内容。
 *
 * 仍然不做鉴权：<img> 带不了 Authorization 头，加鉴权等于所有图裂。
 * 文件名是 uuid，不可枚举 —— 这个强度两人自用够，真要防转发得另做签名 URL。
 */
const UPLOAD_EXT = /\.(jpg|jpeg|png|webp|gif|m4a|wav|mp3|aac|amr)$/i;
app.use('/uploads', (req, res, next) => {
  if (!UPLOAD_EXT.test(req.path)) {
    res.status(404).json({ ok: false, message: 'Not Found' });
    return;
  }
  next();
});
app.use(
  '/uploads',
  express.static(UPLOAD_DIR, {
    maxAge: '30d',
    index: false,
    dotfiles: 'deny',
    fallthrough: false,
    setHeaders: (res) => {
      res.setHeader('X-Content-Type-Options', 'nosniff');
      res.setHeader('Content-Security-Policy', "default-src 'none'; sandbox");
    },
  }),
);

/**
 * 管理后台静态页：同源部署，避免跨站带 Cookie 的问题。
 * 只挂 HTML/CSS/JS，不挂任何用户数据；所有数据必须走 /api/admin/* 鉴权。
 * 部署时可用 ADMIN_WEB_DIR 指定目录，默认兼容「服务端包内 admin/」与本地仓库结构。
 */
const adminCandidates = [
  process.env.ADMIN_WEB_DIR || '',
  path.join(__dirname, '..', 'admin'),
  path.join(__dirname, '..', '..', 'admin'),
].filter(Boolean);
const ADMIN_WEB_DIR = adminCandidates.find((p) => fs.existsSync(path.join(p, 'index.html')));
if (ADMIN_WEB_DIR) {
  app.use('/admin', express.static(ADMIN_WEB_DIR, {
    index: 'index.html',
    etag: true,
    maxAge: 'no-cache',
    setHeaders: (res) => {
      res.setHeader('Cache-Control', 'no-cache');
      res.setHeader('X-Content-Type-Options', 'nosniff');
      res.setHeader(
        'Content-Security-Policy',
        "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
        + "img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'",
      );
    },
  }));
  console.log(`[todaylink] admin console: /admin (${ADMIN_WEB_DIR})`);
} else {
  console.warn('[todaylink] admin console disabled: 未找到 admin/index.html');
}

app.use((_req, res) => {
  res.status(404).json({ ok: false, message: '接口不存在' });
});

app.use((err: any, _req: express.Request, res: express.Response, _next: express.NextFunction) => {
  /*
   * 1.4.0：先认「客户端错误」的状态码。
   *
   * express.static 在 fallthrough:false 下找不到文件会 next(createError(404))，
   * 老代码一律按 500 处理 —— 结果「图片不存在」变成了「服务器内部错误」，
   * 排查时完全看不出是文件没了还是进程炸了。
   */
  const status = Number(err?.status || err?.statusCode || 0);
  if (status >= 400 && status < 500) {
    res.status(status).json({ ok: false, message: status === 404 ? '文件或接口不存在' : '请求有误' });
    return;
  }
  console.error('[todaylink] unhandled error', err);
  res.status(500).json({ ok: false, message: '服务器内部错误' });
});

// JWT_SECRET 的严格校验放在 secret.ts 的模块加载阶段：没配、用了仓库默认值、
// 或长度不足 32 位都直接抛错拒绝启动，不再「只 warn 然后带着弱密钥继续跑」。
console.log(`[todaylink] JWT 密钥已加载（长度 ${JWT_SECRET.length}）`);

const servers: Array<http.Server | https.Server> = [];

function tune(server: http.Server | https.Server) {
  // Node 默认 keepAliveTimeout=5s，比大多数客户端/网关的空闲超时短，
  // 容易出现「连接还在用却被服务端先关掉」的偶发 ECONNRESET。
  server.keepAliveTimeout = 65_000;
  server.headersTimeout = 70_000;
  server.requestTimeout = 30_000;
  server.on('error', (e: NodeJS.ErrnoException) => {
    console.error(`[todaylink] server error: ${e.code || e.message}`);
  });
  servers.push(server);
}

const server = http.createServer(app);
tune(server);
const wssList = [initWebSocket(server)];
startRetentionJob();
// 行程补算：客户端没产出行程的日子，服务端按同一套算法补 —— 不依赖安装包铺开
startTripBackfillJob();
// 客户端存活巡检：失联/恢复只在状态翻转时推一次，避免刷屏
startAliveWatchdog();
// 上传健康巡检：按人 × 维度记「最后一次收到数据」，心跳在而数据停才判异常
startUploadHealthJob();

// ---- TLS 配置先解析，因为它决定 HTTP 端口的默认绑定策略 ----
const tlsCert = process.env.TLS_CERT || '';
const tlsKey = process.env.TLS_KEY || '';
const httpsPort = PUBLIC_HTTPS_PORT;
const tlsReady = Boolean(tlsCert && tlsKey && fs.existsSync(tlsCert) && fs.existsSync(tlsKey));

/**
 * 只允许 HTTPS 的策略：
 * 配了证书时，明文 HTTP 默认只绑 127.0.0.1（本机健康检查/排障用），
 * 公网无法再通过 http://IP:8787 访问；HTTPS 仍然监听 0.0.0.0。
 * 想彻底关掉明文监听可以设 HTTP_BIND_HOST=off。
 */
const port = Number(process.env.PORT || 8787);
const httpHostRaw = (process.env.HTTP_BIND_HOST || (tlsReady ? '127.0.0.1' : '0.0.0.0')).trim();
const httpsHost = (process.env.HTTPS_BIND_HOST || process.env.BIND_HOST || '0.0.0.0').trim();

if (httpHostRaw.toLowerCase() === 'off' || httpHostRaw.toLowerCase() === 'none') {
  console.log('[todaylink] HTTP listener disabled (HTTPS only)');
} else {
  server.listen(port, httpHostRaw, () => {
    console.log(`[todaylink] v${VERSION} listening on ${httpHostRaw}:${port}${tlsReady ? ' (loopback only)' : ''}`);
    console.log(`[todaylink] health: http://127.0.0.1:${port}/api/health`);
  });
}

if (tlsCert && tlsKey) {
  if (!tlsReady) {
    console.warn(`[todaylink] TLS files not found (${tlsCert} / ${tlsKey}), HTTPS disabled`);
  } else {
    const tlsServer = https.createServer(
      {
        cert: fs.readFileSync(tlsCert),
        key: fs.readFileSync(tlsKey),
        // 显式钉死 TLS 版本，不依赖 Node 默认值；ECDSA 证书下 1.3 优先
        minVersion: 'TLSv1.2',
        honorCipherOrder: true,
      },
      app,
    );
    tune(tlsServer);
    wssList.push(initWebSocket(tlsServer));
    tlsServer.listen(httpsPort, httpsHost, () => {
      console.log(`[todaylink] HTTPS listening on ${httpsHost}:${httpsPort}`);
    });

    // 后台专用监听：复用同一证书，但只暴露 /admin 与 /api/admin；
    // 端口本身的公网可达性由防火墙按来源 IP 控制，不依赖应用层判断。
    if (ADMIN_ENABLED) {
      const adminServer = https.createServer(
        {
          cert: fs.readFileSync(tlsCert),
          key: fs.readFileSync(tlsKey),
          minVersion: 'TLSv1.2',
          honorCipherOrder: true,
        },
        app,
      );
      tune(adminServer);
      adminServer.listen(ADMIN_PORT, ADMIN_BIND_HOST, () => {
        console.log(`[todaylink] ADMIN console listening on ${ADMIN_BIND_HOST}:${ADMIN_PORT} (firewall-restricted)`);
      });
    } else {
      console.log('[todaylink] ADMIN console port disabled (ADMIN_PORT=off)');
    }
  }
}

// ---- 稳定性兜底：进程不能因为一次未捕获异常就整体退出 ----
process.on('uncaughtException', (err) => {
  console.error('[todaylink] uncaughtException', err);
});
process.on('unhandledRejection', (reason) => {
  console.error('[todaylink] unhandledRejection', reason);
});

let shuttingDown = false;
function shutdown(signal: string) {
  if (shuttingDown) return;
  shuttingDown = true;
  console.log(`[todaylink] ${signal} received, shutting down gracefully`);

  // 先礼貌关闭 WebSocket（客户端会按退避重连），再停 HTTP 接入
  for (const wss of wssList) {
    for (const client of wss.clients) {
      try {
        client.close(1001, 'server restart');
      } catch {
        // ignore
      }
    }
  }

  let pending = servers.length;
  const force = setTimeout(() => {
    console.warn('[todaylink] force exit after timeout');
    process.exit(0);
  }, 5000);
  force.unref();

  const done = () => {
    pending -= 1;
    if (pending <= 0) {
      clearTimeout(force);
      process.exit(0);
    }
  };

  for (const s of servers) {
    try {
      s.close(() => done());
    } catch {
      done();
    }
  }
  if (servers.length === 0) {
    clearTimeout(force);
    process.exit(0);
  }

  // 掐掉空闲 keep-alive 连接，否则 close() 会一直等到 keepAliveTimeout
  setTimeout(() => {
    for (const s of servers) {
      try {
        (s as any).closeAllConnections?.();
      } catch {
        // ignore
      }
    }
  }, 300).unref();
}
process.on('SIGTERM', () => shutdown('SIGTERM'));
process.on('SIGINT', () => shutdown('SIGINT'));
