/**
 * TodayLink 管理后台 · 独立鉴权 / 审计 / 数据接口
 *
 * 设计约束（对应后台需求文档）：
 *  - 后台账号体系与 App 账号完全隔离：不复用 users、不复用 App 的 JWT；
 *  - 只有一个超级管理员，系统不提供任何创建/注册管理员的接口；
 *  - 独立 HttpOnly Cookie 会话 + CSRF 双提交 + 登录阶梯锁定 + TOTP；
 *  - 审计只追加（INSERT），代码里没有任何 UPDATE / DELETE admin_audit 的入口；
 *  - 后台不返回坐标原文、不返回聊天正文，只返回 COUNT 与聚合值。
 *
 * 首次启动会生成随机密码与 TOTP 密钥，写入 data/admin-init.json（0600）
 * 并在启动日志打印一次。生产环境可用 ADMIN_PASSWORD / ADMIN_TOTP_SECRET 覆盖。
 */
import { Router, Request, Response, NextFunction } from 'express';
import bcrypt from 'bcryptjs';
import { createHash, createHmac, randomBytes, timingSafeEqual, X509Certificate } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { db, uuid, nowMs } from './db';
import { checkLock, recordFail, recordSuccess, sendLocked } from './guard';
import { closeSessionSockets, closeUserSockets, wsStats } from './ws';
import { clearPresence } from './presence';
import { clientIpOf } from './auth';
import { notifyAdminLogin } from './mailer';
import { healthOverview, recentHealthEvents } from './uploadhealth';
import { adminRuntimeOverview, runtimeDateKey } from './runtimehealth';
import { readSmsSettings } from './sms';
import { runRetentionCleanup } from './retention';
import { purgeUserData } from './userData';
import { decField, encField, hmacDataKey, isEncrypted } from './crypto';

const SESSION_TTL = 8 * 60 * 60 * 1000;
const SID_COOKIE = 'tl_admin_sid';
const CSRF_COOKIE = 'tl_admin_csrf';
const ADMIN_USERNAME = 'admin';
const DUMMY_HASH = bcrypt.hashSync('todaylink-admin-dummy-password', 10);

export const adminRouter = Router();

export interface AdminRequest extends Request {
  admin?: { id: string; username: string; sessionDbId: string };
}

/* ============================================================
   基础工具
   ============================================================ */

function sha(value: string): string {
  return createHash('sha256').update(value).digest('hex');
}

function clientIp(req: Request): string {
  // 反代下 req.ip 恒为 127.0.0.1；统一走 clientIpOf（只信内网直连的 XFF 最后一跳）
  return clientIpOf(req);
}

function maskIp(ip: string): string {
  const parts = ip.split('.');
  if (parts.length === 4) return `${parts[0]}.${parts[1]}.***.${parts[3]}`;
  return ip.length > 8 ? `${ip.slice(0, 6)}…` : ip;
}

function maskAccount(account: string): string {
  const at = account.indexOf('@');
  if (at > 0) return `${account.slice(0, 3)}***${account.slice(at)}`;
  return `${account.slice(0, 3)}***`;
}

function parseCookies(req: Request): Record<string, string> {
  const out: Record<string, string> = {};
  for (const part of String(req.headers.cookie || '').split(';')) {
    const i = part.indexOf('=');
    if (i <= 0) continue;
    try {
      out[part.slice(0, i).trim()] = decodeURIComponent(part.slice(i + 1).trim());
    } catch {
      /* 忽略畸形 cookie */
    }
  }
  return out;
}

function appendCookie(res: Response, req: Request, name: string, value: string, httpOnly: boolean, maxAgeSec: number): void {
  const secure = req.secure || String(req.headers['x-forwarded-proto'] || '').includes('https');
  const parts = [
    `${name}=${encodeURIComponent(value)}`,
    'Path=/',
    `Max-Age=${maxAgeSec}`,
    'SameSite=Strict',
  ];
  if (httpOnly) parts.push('HttpOnly');
  if (secure) parts.push('Secure');
  res.append('Set-Cookie', parts.join('; '));
}

function clearCookies(res: Response, req: Request): void {
  appendCookie(res, req, SID_COOKIE, '', true, 0);
  appendCookie(res, req, CSRF_COOKIE, '', false, 0);
}

/** RFC 4648 Base32（TOTP 密钥） */
function base32Encode(buf: Buffer): string {
  const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';
  let bits = '';
  for (const b of buf) bits += b.toString(2).padStart(8, '0');
  let out = '';
  for (let i = 0; i < bits.length; i += 5) out += alphabet[parseInt(bits.slice(i, i + 5).padEnd(5, '0'), 2)];
  return out;
}

function base32Decode(input: string): Buffer {
  const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';
  let bits = '';
  for (const c of input.toUpperCase().replace(/[=\s-]/g, '')) {
    const i = alphabet.indexOf(c);
    if (i < 0) continue;
    bits += i.toString(2).padStart(5, '0');
  }
  const out: number[] = [];
  for (let i = 0; i + 8 <= bits.length; i += 8) out.push(parseInt(bits.slice(i, i + 8), 2));
  return Buffer.from(out);
}

function totpCode(secret: string, counter: number): string {
  const msg = Buffer.alloc(8);
  msg.writeBigUInt64BE(BigInt(counter));
  const mac = createHmac('sha1', base32Decode(secret)).update(msg).digest();
  const off = mac[mac.length - 1] & 0x0f;
  const n = (mac.readUInt32BE(off) & 0x7fffffff) % 1_000_000;
  return String(n).padStart(6, '0');
}

/** 允许前后各一个 30 秒窗口，容忍手机与服务器轻微时钟偏差；返回命中的 step（用于防重放） */
function verifyTotpStep(secret: string, code: string): number | null {
  if (!/^\d{6}$/.test(code)) return null;
  const step = Math.floor(Date.now() / 30_000);
  for (const delta of [-1, 0, 1]) {
    const expected = Buffer.from(totpCode(secret, step + delta));
    if (timingSafeEqual(expected, Buffer.from(code))) return step + delta;
  }
  return null;
}

function totpSecretOf(row: any): string {
  return decField(row?.totp_secret || '');
}

/** 老库 TOTP 密钥是明文：启动时用 DATA_KEY 原地加密（幂等） */
function migrateTotpSecrets(): void {
  try {
    const rows = db.prepare('SELECT id, totp_secret FROM admin_users').all() as any[];
    const upd = db.prepare('UPDATE admin_users SET totp_secret=? WHERE id=?');
    for (const r of rows) {
      if (r.totp_secret && !isEncrypted(r.totp_secret)) upd.run(encField(r.totp_secret), r.id);
    }
  } catch (e) {
    console.warn('[admin] TOTP 密钥加密迁移失败:', (e as Error).message);
  }
}

function dataDir(): string {
  return path.dirname(process.env.DB_PATH || path.join(process.cwd(), 'data', 'todaylink.db'));
}

/**
 * 唯一超管初始化。绝不内置默认密码：
 * 优先级 ADMIN_PASSWORD/ADMIN_TOTP_SECRET → 已有凭据文件 → 随机生成。
 */
export function initAdmin(): void {
  const count = Number((db.prepare('SELECT COUNT(*) c FROM admin_users').get() as any)?.c || 0);
  if (count > 0) {
    migrateTotpSecrets();
    return;
  }

  const file = path.join(dataDir(), 'admin-init.json');
  let fromFile: any = {};
  try {
    fromFile = JSON.parse(fs.readFileSync(file, 'utf8'));
  } catch {
    /* 首次安装没有这个文件 */
  }

  const password = String(process.env.ADMIN_PASSWORD || '').trim()
    || String(fromFile.password || '')
    || randomBytes(18).toString('base64url');
  const secret = String(process.env.ADMIN_TOTP_SECRET || '').replace(/\s/g, '').toUpperCase()
    || String(fromFile.totpSecret || '')
    || base32Encode(randomBytes(20));

  db.prepare(`INSERT INTO admin_users
    (id, username, password_hash, totp_secret, status, created_at, last_login_at, password_rotated_at)
    VALUES (?,?,?,?,?,?,?,?)`)
    .run(uuid(), ADMIN_USERNAME, bcrypt.hashSync(password, 12), encField(secret), 'active', nowMs(), 0, nowMs());

  const payload = {
    account: ADMIN_USERNAME,
    password,
    totpSecret: secret,
    otpauth: `otpauth://totp/TodayLink%20Admin:${ADMIN_USERNAME}?secret=${secret}&issuer=TodayLink%20Admin`,
    createdAt: new Date().toISOString(),
    note: '一次性凭据。请保存到密码管理器后删除本文件；删除不影响已创建的账号。',
  };
  try {
    fs.mkdirSync(dataDir(), { recursive: true });
    fs.writeFileSync(file, JSON.stringify(payload, null, 2), { mode: 0o600 });
    try { fs.chmodSync(file, 0o600); } catch { /* Windows 无 POSIX 权限 */ }
  } catch (e) {
    console.warn('[admin] 凭据文件写入失败，请用 ADMIN_PASSWORD / ADMIN_TOTP_SECRET 重新初始化，或删除 admin_users 行后重启:', (e as Error).message);
  }

  console.log('\n================ 后台超管首次初始化 ================');
  console.log(`  账号       : ${ADMIN_USERNAME}`);
  console.log('  密码 / TOTP 只写入凭据文件，不再打印到日志');
  console.log(`  凭据文件   : ${file} （0600，保存后请删除）`);
  console.log('====================================================\n');
}

/* ============================================================
   审计：只追加
   ============================================================ */

function writeAudit(
  req: Request,
  action: string,
  targetType = '',
  targetId = '',
  reason = '',
  result = 'ok',
  detail = '',
): void {
  try {
    const actor = (req as AdminRequest).admin?.username
      || (req.body?.account ? String(req.body.account).slice(0, 40) : '匿名');
    const last = db.prepare('SELECT entry_hash FROM admin_audit ORDER BY rowid DESC LIMIT 1').get() as any;
    const prevHash = String(last?.entry_hash || '');
    const row = {
      id: uuid(),
      ts: nowMs(),
      actor,
      action,
      target_type: targetType,
      target_id: String(targetId).slice(0, 120),
      reason: String(reason || '').slice(0, 300),
      ip: clientIp(req),
      result,
      detail: String(detail || '').slice(0, 500),
    };
    const entryHash = auditDigest(prevHash, row);
    db.prepare(`INSERT INTO admin_audit
      (id, ts, actor, action, target_type, target_id, reason, ip, result, detail, prev_hash, entry_hash)
      VALUES (?,?,?,?,?,?,?,?,?,?,?,?)`)
      .run(row.id, row.ts, row.actor, row.action, row.target_type, row.target_id,
        row.reason, row.ip, row.result, row.detail, prevHash, entryHash);
  } catch (e) {
    console.error('[admin] audit write failed', e);
  }
}

function auditDigest(prevHash: string, r: any): string {
  return hmacDataKey([
    prevHash, r.id, r.ts, r.actor, r.action, r.target_type, r.target_id,
    r.reason, r.ip, r.result, r.detail,
  ].map((x) => String(x ?? '')).join('\n'));
}

function verifyAuditChain(): { ok: boolean; checked: number; brokenId: string } {
  const rows = db.prepare('SELECT * FROM admin_audit ORDER BY rowid ASC').all() as any[];
  let prev = '';
  let started = false;
  let checked = 0;
  for (const r of rows) {
    if (!r.entry_hash) {
      if (started) return { ok: false, checked, brokenId: String(r.id) };
      continue; // 升级前的历史行没有链哈希，跳过；新链从第一条带哈希的行开始
    }
    if (String(r.prev_hash || '') !== prev || auditDigest(prev, r) !== String(r.entry_hash)) {
      return { ok: false, checked, brokenId: String(r.id) };
    }
    prev = String(r.entry_hash);
    started = true;
    checked += 1;
  }
  return { ok: true, checked, brokenId: '' };
}

/* ============================================================
   限流 / 会话校验
   ============================================================ */

const rateBuckets = new Map<string, { count: number; reset: number }>();
function generalRateLimit(req: Request, res: Response, next: NextFunction): void {
  const key = clientIp(req);
  const now = Date.now();
  const b = rateBuckets.get(key);
  if (!b || b.reset < now) {
    rateBuckets.set(key, { count: 1, reset: now + 60_000 });
    next();
    return;
  }
  b.count += 1;
  if (b.count > 120) {
    res.status(429).json({ ok: false, message: '请求过于频繁，请稍后再试' });
    return;
  }
  next();
}
adminRouter.use(generalRateLimit);

export function requireAdmin(req: Request, res: Response, next: NextFunction): void {
  const cookies = parseCookies(req);
  const token = cookies[SID_COOKIE] || '';
  if (!token) {
    res.status(401).json({ ok: false, code: 'NOT_LOGGED_IN', message: '未登录或会话已过期' });
    return;
  }
  const session = db.prepare(`SELECT s.*, u.username, u.status AS admin_status
    FROM admin_sessions s JOIN admin_users u ON u.id = s.admin_id
    WHERE s.token_hash = ?`).get(sha(token)) as any;
  if (!session || session.revoked_at || session.expires_at < Date.now() || session.admin_status !== 'active') {
    res.status(401).json({ ok: false, code: 'SESSION_EXPIRED', message: '会话已失效，请重新登录' });
    return;
  }

  (req as AdminRequest).admin = {
    id: session.admin_id,
    username: session.username,
    sessionDbId: session.id,
  };

  // 写操作：CSRF 双提交 + 与会话内保存的哈希比对（cookie 被篡改也过不了）
  if (req.method !== 'GET' && req.method !== 'HEAD' && req.method !== 'OPTIONS') {
    const csrf = String(req.headers['x-csrf-token'] || '');
    if (!csrf || csrf !== cookies[CSRF_COOKIE] || sha(csrf) !== session.csrf_hash) {
      writeAudit(req, 'CSRF 校验失败', 'session', session.id, '', 'denied');
      res.status(403).json({ ok: false, code: 'CSRF_FAILED', message: '安全校验失败，请刷新页面重试' });
      return;
    }
  }

  db.prepare('UPDATE admin_sessions SET last_seen_at=? WHERE id=?').run(nowMs(), session.id);
  next();
}

function issueSession(req: Request, res: Response, adminId: string): string {
  const token = randomBytes(32).toString('base64url');
  const csrf = randomBytes(24).toString('base64url');
  const now = nowMs();
  // 单点登录：新会话签发时把该管理员之前的会话全部撤销
  db.prepare('UPDATE admin_sessions SET revoked_at=? WHERE admin_id=? AND revoked_at=0').run(now, adminId);
  db.prepare(`INSERT INTO admin_sessions
    (id, admin_id, token_hash, csrf_hash, created_at, expires_at, last_seen_at, ip, user_agent)
    VALUES (?,?,?,?,?,?,?,?,?)`)
    .run(uuid(), adminId, sha(token), sha(csrf), now, now + SESSION_TTL, now,
      clientIp(req), String(req.headers['user-agent'] || '').slice(0, 200));
  appendCookie(res, req, SID_COOKIE, token, true, Math.floor(SESSION_TTL / 1000));
  appendCookie(res, req, CSRF_COOKIE, csrf, false, Math.floor(SESSION_TTL / 1000));
  return csrf;
}

function requireReason(req: Request, res: Response): string | null {
  const reason = String(req.body?.reason || '').trim();
  if (reason.length < 4) {
    res.status(400).json({ ok: false, message: '请填写操作理由（至少 4 个字），会写入审计' });
    return null;
  }
  return reason.slice(0, 300);
}

/** 所有写接口的统一收尾：成功才记审计，失败也记一条 denied */
function done(res: Response, req: Request, action: string, targetType: string, targetId: string, reason: string, extra: any = {}): void {
  writeAudit(req, action, targetType, targetId, reason, 'ok');
  res.json({ ok: true, ...extra });
}

function denied(res: Response, req: Request, action: string, targetId: string, message: string): void {
  writeAudit(req, action, '', targetId, '', 'denied', message);
  res.status(400).json({ ok: false, message });
}

/* ============================================================
   登录 / 登出 / 当前身份
   ============================================================ */

adminRouter.post('/login', (req, res) => {
  const account = String(req.body?.account || '').trim().toLowerCase();
  const password = String(req.body?.password || '');
  const code = String(req.body?.code || '').trim();
  const accKey = `admin:acc:${account}`;
  const ipKey = `admin:ip:${clientIp(req)}`;

  const accLock = checkLock(accKey);
  if (accLock.locked) {
    sendLocked(res, accLock.retryAfterSec, '尝试次数过多，请稍后再试');
    return;
  }
  const ipLock = checkLock(ipKey);
  if (ipLock.locked) {
    sendLocked(res, ipLock.retryAfterSec);
    return;
  }

  // 系统里只有一个超管，账号写死；查库只为拿哈希，不提供枚举
  const row = db.prepare('SELECT * FROM admin_users WHERE username=? AND status=?')
    .get(ADMIN_USERNAME, 'active') as any;
  const passwordOk = bcrypt.compareSync(password, row?.password_hash || DUMMY_HASH);
  const accountOk = account === ADMIN_USERNAME && Boolean(row);
  const totpStep = row ? verifyTotpStep(totpSecretOf(row), code) : null;
  const totpOk = totpStep !== null && totpStep > Number(row.last_totp_step || 0);

  if (!accountOk || !passwordOk || !totpOk) {
    recordFail(accKey, 'account');
    const st = recordFail(ipKey, 'ip');
    writeAudit(req, '登录失败', 'admin', account, '', 'denied',
      `password=${passwordOk ? 'ok' : 'bad'} totp=${totpOk ? 'ok' : 'bad'}`);
    if (st.locked) {
      sendLocked(res, st.retryAfterSec);
      return;
    }
    // 不区分「账号错 / 密码错 / 验证码错」，避免探测
    res.status(401).json({ ok: false, message: '账号、密码或动态验证码不正确' });
    return;
  }

  recordSuccess(accKey);
  recordSuccess(ipKey);
  const csrf = issueSession(req, res, row.id);
  db.prepare('UPDATE admin_users SET last_login_at=?, last_totp_step=? WHERE id=?')
    .run(nowMs(), totpStep, row.id);
  writeAudit(req, '登录', 'admin', row.username, '', 'ok');
  // 登录成功邮件通知：异步尽力而为，失败不影响登录
  notifyAdminLogin(clientIp(req), String(req.headers['user-agent'] || ''));
  res.json({
    ok: true,
    csrfToken: csrf,
    admin: { username: row.username, lastLoginAt: row.last_login_at, totpEnabled: true },
  });
});

adminRouter.get('/me', requireAdmin, (req, res) => {
  const admin = (req as AdminRequest).admin!;
  const row = db.prepare('SELECT username, created_at, last_login_at, password_rotated_at FROM admin_users WHERE id=?')
    .get(admin.id) as any;
  const csrf = parseCookies(req)[CSRF_COOKIE] || '';
  res.json({ ok: true, csrfToken: csrf, admin: { ...row, totpEnabled: true, singleAccount: true } });
});

adminRouter.post('/logout', requireAdmin, (req, res) => {
  const admin = (req as AdminRequest).admin!;
  db.prepare('UPDATE admin_sessions SET revoked_at=? WHERE id=?').run(nowMs(), admin.sessionDbId);
  writeAudit(req, '退出登录', 'admin', admin.username, '', 'ok');
  clearCookies(res, req);
  res.json({ ok: true });
});

/** 轮换超管密码：生成新随机密码，写入一次性凭据文件，并撤销当前会话 */
adminRouter.post('/rotate-password', requireAdmin, (req, res) => {
  const reason = requireReason(req, res);
  if (!reason) return;
  const admin = (req as AdminRequest).admin!;
  const password = randomBytes(18).toString('base64url');
  db.prepare('UPDATE admin_users SET password_hash=?, password_rotated_at=? WHERE id=?')
    .run(bcrypt.hashSync(password, 12), nowMs(), admin.id);
  db.prepare('UPDATE admin_sessions SET revoked_at=? WHERE admin_id=? AND revoked_at=0').run(nowMs(), admin.id);
  const file = path.join(dataDir(), 'admin-init.json');
  const row = db.prepare('SELECT totp_secret FROM admin_users WHERE id=?').get(admin.id) as any;
  try {
    fs.writeFileSync(file, JSON.stringify({
      account: ADMIN_USERNAME, password, totpSecret: decField(row?.totp_secret || ''),
      rotatedAt: new Date().toISOString(), note: '轮换后的一次性密码，保存后删除本文件',
    }, null, 2), { mode: 0o600 });
    try { fs.chmodSync(file, 0o600); } catch { /* Windows */ }
  } catch { /* 写不进文件时密码只在本次响应里出现一次 */ }
  writeAudit(req, '轮换密码', 'admin', admin.username, reason, 'ok');
  clearCookies(res, req);
  res.json({ ok: true, password, message: '密码已轮换，所有会话已失效，请用新密码重新登录' });
});

/* ============================================================
   真数据：与前端 DATA 同构，一次性下发
   坐标 / 聊天正文绝不出现在这里，只有 COUNT 与聚合
   ============================================================ */

function pad(n: number): string { return String(n).padStart(2, '0'); }
function fmt(ts: number): string {
  if (!ts) return '—';
  const d = new Date(ts);
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}
function ago(ts: number): string {
  if (!ts) return '从未';
  const m = Math.max(0, Math.floor((Date.now() - ts) / 60_000));
  if (m < 1) return '刚刚';
  if (m < 60) return `${m} 分钟前`;
  if (m < 1440) return `${Math.floor(m / 60)} 小时前`;
  return `${Math.floor(m / 1440)} 天前`;
}
function dayStart(ts: number): number {
  const d = new Date(ts);
  d.setHours(0, 0, 0, 0);
  return d.getTime();
}
function dateKey(ts: number): string {
  const d = new Date(ts);
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}

const CONFIG_META: Array<{ group: string; key: string; label: string; unit: string; desc: string; fallback: number; writable?: boolean }> = [
  { group: '在线判定', key: 'presence.offlineAfterMs', label: '判定离线阈值', unit: '分钟', desc: '主设备超过这个时间没有心跳 / 定位点 → 判为已断开（客户端常量，后台只读）', fallback: 12 },
  { group: '在线判定', key: 'presence.staleAfterMs', label: '软提示阈值', unit: '分钟', desc: '超过这个时间先显示「网络不稳」（客户端常量，后台只读）', fallback: 5 },
  { group: '在线判定', key: 'session.ownerStaleDays', label: '主设备失联接管', unit: '天', desc: '主设备超过这个时间无活动，新设备可直接成为主设备（服务端常量，后台只读）', fallback: 7 },
  { group: '设备绑定', key: 'device.requestTtlMs', label: '绑定申请有效期', unit: '分钟', desc: '超过后申请自动作废（服务端常量，后台只读）', fallback: 10 },
  { group: '停留与报备', key: 'stay.maxAccuracyM', label: '最大定位精度', unit: '米', desc: '精度差于这个值的点不参与停留判定', fallback: 120, writable: true },
  { group: '停留与报备', key: 'stay.stayRadiusM', label: '停留半径', unit: '米', desc: '停留判定的聚类半径', fallback: 120, writable: true },
  { group: '停留与报备', key: 'stay.leaveRadiusM', label: '离开半径', unit: '米', desc: '超过这个距离判为离开（带滞回）', fallback: 200, writable: true },
  { group: '停留与报备', key: 'stay.minStayMs', label: '最短停留', unit: '分钟', desc: '短于这个时长的停留不生成报备（服务端以毫秒存储）', fallback: 5, writable: true },
  { group: '停留与报备', key: 'stay.autoReportStayMs', label: '自动报备时长', unit: '分钟', desc: '停留超过这个时长才自动发一条到达报备', fallback: 30, writable: true },
  { group: '数据留存', key: 'retention.days', label: '定位留存天数', unit: '天', desc: '由部署环境变量 RETENTION_DAYS 控制，后台只读', fallback: Number(process.env.RETENTION_DAYS || 30) },
  { group: '数据留存', key: 'retention.userCapMB', label: '单账号存储上限', unit: 'MB', desc: '规划值，当前未启用写入限额', fallback: 500 },
  { group: '数据留存', key: 'chat.retentionDefault', label: '聊天默认留存', unit: '开关', desc: '1 = 默认留存；用户可在 App 内单独关闭', fallback: 1 },
];

const ALERT_RULES = [
  { id: 'a1', name: '服务 5xx 比例', cond: '5 分钟 > 1%', channel: '邮件' },
  { id: 'a2', name: '数据库体积', cond: '> 200 MB', channel: 'Webhook' },
  { id: 'a3', name: '证书到期', cond: '< 14 天', channel: '邮件' },
  { id: 'a4', name: '备份失败', cond: '任一失败', channel: '邮件' },
  { id: 'a5', name: '主设备在线率', cond: '< 50% 持续 30 分钟', channel: 'Webhook' },
];

/** 后台设置项：只放行白名单键，值一律字符串化存 app_config */
const SETTINGS_KEYS = new Set([
  ...ALERT_RULES.map((r) => `admin.alert.${r.id}`),
  'admin.forceUpgrade',
  'admin.minClient',
]);

function configNumber(key: string): number | null {
  const row = db.prepare('SELECT value FROM app_config WHERE key=?').get(key) as any;
  const n = Number(row?.value);
  return Number.isFinite(n) ? n : null;
}

function serverVersion(): string {
  try {
    const pkg = JSON.parse(fs.readFileSync(path.join(__dirname, '..', 'package.json'), 'utf8'));
    return String(pkg.version || '0.0.0');
  } catch {
    return String(process.env.APP_VERSION || '0.0.0');
  }
}

function certDaysLeft(): number | null {
  const p = process.env.TLS_CERT || '';
  if (!p || !fs.existsSync(p)) return null;
  try {
    const cert = new X509Certificate(fs.readFileSync(p));
    return Math.floor((new Date(cert.validTo).getTime() - Date.now()) / 86_400_000);
  } catch {
    return null;
  }
}

function buildBootstrap(): any {
  const now = Date.now();
  const today = dayStart(now);
  const users = db.prepare('SELECT * FROM users ORDER BY created_at').all() as any[];
  const pairs = db.prepare('SELECT * FROM pairs ORDER BY created_at').all() as any[];
  /*
   * 设备列表排序：正在活跃的排最上面。
   * 分三层 —— 在线（5 分钟内有心跳）、仍在用但当前离线、已撤销；
   * 同层内按最后活跃时间倒序，长期不用的沉底。
   */
  const FIVE_MIN = 5 * 60_000;
  const sessions = db.prepare(`
    SELECT * FROM device_sessions
    ORDER BY
      CASE
        WHEN status='active' AND last_seen_at >= ? THEN 0
        WHEN status='active' THEN 1
        ELSE 2
      END,
      last_seen_at DESC,
      created_at DESC
  `).all(now - FIVE_MIN) as any[];
  const consents = db.prepare('SELECT * FROM consents').all() as any[];
  const pendingRequests = db.prepare("SELECT * FROM device_requests WHERE status='pending' AND expires_at>?").all(now) as any[];

  const pointsByUser = new Map<string, number>();
  for (const r of db.prepare('SELECT user_id, COUNT(*) c FROM location_points GROUP BY user_id').all() as any[]) {
    pointsByUser.set(r.user_id, Number(r.c));
  }

  /* ── 定位指标：三层口径，避免把「批量压缩」误读成「推送失败」 ──
   * 1) 批次推送成功率 = pushes / batches
   *    一次上传有新点入库 = 一个应推批次；真正推给该对端了才算 pushes。
   *    这是衡量推送链路的主指标，正常应接近 100%；明显偏低才是真故障。
   * 2) 点位送达率 = pushes / points
   *    一次批量上传只推最新一点，补传离线点时必然很低。
   *    它反映的是压缩比（多少个点换来一次对方可见的更新），不是故障率。
   * 3) 账号覆盖 = 今日推送过的账号 / 今日上传过的账号
   *    回答「有上传的人里，多少人真的送达了对方」。
   * 分母只在「该对端有位置授权」时累加，保证分子分母同维度（否则会算出 >100%）。
   */
  const todayKey = dateKey(now);
  const yestStart = today - 86_400_000;
  const yestKey = dateKey(yestStart);

  // 上传点数按账号分（今日 / 昨日），只取 COUNT，绝不取坐标
  const uploadTodayByUser = new Map<string, number>();
  for (const r of db.prepare('SELECT user_id, COUNT(*) c FROM location_points WHERE ts>=? GROUP BY user_id').all(today) as any[]) {
    uploadTodayByUser.set(r.user_id, Number(r.c));
  }
  const uploadYestByUser = new Map<string, number>();
  for (const r of db.prepare('SELECT user_id, COUNT(*) c FROM location_points WHERE ts>=? AND ts<? GROUP BY user_id').all(yestStart, today) as any[]) {
    uploadYestByUser.set(r.user_id, Number(r.c));
  }

  // 推送次数 / 应推批次 按 partner 维度累加（今日 / 昨日）
  const pushedByUser = new Map<string, number>();
  const pushedByPairDir = new Map<string, number>();   // `${from}|${to}` -> 次数
  const batchesByUser = new Map<string, number>();
  const batchesByPairDir = new Map<string, number>();  // `${from}|${to}` -> 应推批次
  const pushedYestByUser = new Map<string, number>();
  const pushedYestByPairDir = new Map<string, number>();
  let pushedToday = 0;
  let batchesToday = 0;
  let pushedYesterday = 0;
  for (const r of db.prepare('SELECT user_id, partner_id, pushes, batches FROM location_push_daily WHERE date=?').all(todayKey) as any[]) {
    const n = Number(r.pushes) || 0;
    let b = Number(r.batches) || 0;
    // 历史兼容：加 batches 列之前的推送只有 pushes，没有批次记录。
    // 这类行会出现 batches(仅新代码累加) < pushes(含历史)，按「1 推 = 1 批」补齐；
    // 反过来 batches > pushes 才是「有批次没推出去」，属于真实故障信号，不补。
    if (b < n) b = n;
    const k = `${r.user_id}|${r.partner_id}`;
    if (b > 0) {
      batchesByUser.set(r.user_id, (batchesByUser.get(r.user_id) || 0) + b);
      batchesByPairDir.set(k, b);
      batchesToday += b;
    }
    if (n > 0) {
      pushedByUser.set(r.user_id, (pushedByUser.get(r.user_id) || 0) + n);
      pushedByPairDir.set(k, n);
      pushedToday += n;
    }
  }
  for (const r of db.prepare('SELECT user_id, partner_id, pushes FROM location_push_daily WHERE date=?').all(yestKey) as any[]) {
    const n = Number(r.pushes) || 0;
    if (n <= 0) continue;
    pushedYestByUser.set(r.user_id, (pushedYestByUser.get(r.user_id) || 0) + n);
    pushedYestByPairDir.set(`${r.user_id}|${r.partner_id}`, n);
    pushedYesterday += n;
  }

  /** 环比百分比，一位小数；昨日为 0 时今日有量记 +100% */
  const pct = (cur: number, prev: number) =>
    prev > 0 ? Math.round((cur - prev) * 1000 / prev) / 10 : (cur > 0 ? 100 : 0);
  /** 点级送达率：推送次数 / 上传点数（补传会拉低，仅作参考） */
  const rateOf = (pushed: number, uploaded: number) =>
    uploaded > 0 ? Math.min(100, Number((pushed * 100 / uploaded).toFixed(1))) : 0;
  /** 批次成功率：推送次数 / 应推批次（老库 batches 为 0 时返回 0，页面显示「—」） */
  const successOf = (pushed: number, batches: number) =>
    batches > 0 ? Math.min(100, Number((pushed * 100 / batches).toFixed(1))) : 0;

  // 消息按「双方 user 组合」统计，不用 pair_id 直接比 pairs.id：
  // 客户端写入的 messages.pair_id 是 `pair:<ward>:<guardian>` 这种拼串，
  // 与 pairs 表的 uuid 主键从来就不相等，按 id 查会永远是 0（历史遗留）。
  // 用 from_user/to_user 双向组合最稳，也不受历史格式变化影响。
  const msgCountBetween = (a: string, b: string, from: number, to: number) => {
    if (!a || !b) return 0;
    const r = db.prepare(`SELECT COUNT(*) c FROM messages
      WHERE ts>=? AND ts<? AND ((from_user=? AND to_user=?) OR (from_user=? AND to_user=?))`)
      .get(from, to, a, b, b, a) as any;
    return Number(r?.c || 0);
  };

  const msgsByUser = new Map<string, number>();
  for (const r of db.prepare('SELECT from_user, COUNT(*) c FROM messages GROUP BY from_user').all() as any[]) {
    msgsByUser.set(r.from_user, Number(r.c));
  }
  const lastSeenByUser = new Map<string, number>();
  for (const s of sessions) {
    lastSeenByUser.set(s.user_id, Math.max(lastSeenByUser.get(s.user_id) || 0, Number(s.last_seen_at) || 0));
  }

  const pairOfUser = new Map<string, string>();
  for (const p of pairs) {
    if (p.status !== 'active') continue;
    pairOfUser.set(p.guardian_id, p.id);
    pairOfUser.set(p.ward_id, p.id);
  }
  const consentOf = (uid: string, pairId: string) => {
    const c = consents.find((x) => x.user_id === uid && x.pair_id === pairId);
    return {
      location: c?.location ? fmt(Number(c.updated_at)) : '',
      device: c?.device ? fmt(Number(c.updated_at)) : '',
      usage: c?.usage ? fmt(Number(c.updated_at)) : '',
      calls: c?.calls ? fmt(Number(c.updated_at)) : '',
    };
  };

  // 「有位置授权」的账号集合：active 配对 + 该配对至少有一条 location 同意。
  // 只有这些账号的位置才可能被推送，作为账号覆盖率的分母。
  const locScopeUsers = new Set<string>();
  for (const p of pairs) {
    if (p.status !== 'active' || !p.ward_id) continue;
    if (consents.some((c: any) => c.pair_id === p.id && c.location)) {
      locScopeUsers.add(p.guardian_id);
      locScopeUsers.add(p.ward_id);
    }
  }

  const userDtos = users.map((u) => {
    const pairId = pairOfUser.get(u.id) || '';
    const points = pointsByUser.get(u.id) || 0;
    const messages = msgsByUser.get(u.id) || 0;
    return {
      id: u.id,
      account: maskAccount(String(u.account || '')),
      name: u.name,
      created: fmt(Number(u.created_at) || 0),
      status: u.status || 'normal',
      lastActive: ago(lastSeenByUser.get(u.id) || 0),
      pair: pairId,
      devices: sessions.filter((s) => s.user_id === u.id).map((s) => s.id),
      consents: consentOf(u.id, pairId),
      points,
      messages,
      uploadedToday: uploadTodayByUser.get(u.id) || 0,
      uploadedYesterday: uploadYestByUser.get(u.id) || 0,
      uploadDeltaPct: pct(uploadTodayByUser.get(u.id) || 0, uploadYestByUser.get(u.id) || 0),
      pushedToday: pushedByUser.get(u.id) || 0,
      pushedYesterday: pushedYestByUser.get(u.id) || 0,
      batchesToday: batchesByUser.get(u.id) || 0,
      // 主指标：今天有新增点的上传批次里，实际推给对方的比例
      pushSuccessRate: successOf(pushedByUser.get(u.id) || 0, batchesByUser.get(u.id) || 0),
      // 参考指标：点位送达率（批量补传会很低，不代表故障）
      pushRate: rateOf(pushedByUser.get(u.id) || 0, uploadTodayByUser.get(u.id) || 0),
      // 该账号是否有位置授权（无授权时 0 推送是正常的，页面标注「未授权」）
      hasLocScope: locScopeUsers.has(u.id),
      storageMB: Number(((points * 24 + messages * 180) / 1_048_576).toFixed(2)),
      note: String(u.status_reason || ''),
    };
  });

  const deviceDtos = sessions.map((s) => ({
    id: s.id,
    did: s.device_id,
    // 1.0.18 起客户端用硬件稳定 ID（u + 30 位 hex）；其余是升级前的旧随机 ID
    idKind: /^u[0-9a-f]{30}$/.test(String(s.device_id || '')) ? 'stable' : 'legacy',
    name: s.device_name || '未知设备',
    uid: s.user_id,
    role: s.role === 'companion' ? 'companion' : 'owner',
    status: s.status === 'active' ? (now - Number(s.last_seen_at || 0) < FIVE_MIN ? 'online' : 'offline') : 'revoked',
    // 最后活跃：带日期，避免跨天误读（只给 HH:mm 时，昨天的 23:50 和今天的没法区分）
    lastSeen: fmt(Number(s.last_seen_at) || 0),
    // 相对时间做辅助（刚刚 / 12 分钟前 / 3 天前）
    lastSeenAgo: ago(Number(s.last_seen_at) || 0),
    ver: String(s.client_version || '未上报'),
    proto: 1,
    migratedFrom: '',
    created: fmt(Number(s.created_at) || 0).slice(0, 10),
    share: s.role === 'companion',
  }));

  let msgPairsToday = 0;
  const pairDtos = pairs.map((p) => {
    const cs = consents.find((c) => c.pair_id === p.id) as any;
    const labels: string[] = [];
    if (cs?.location) labels.push('位置');
    if (cs?.device) labels.push('设备');
    if (cs?.usage) labels.push('使用');
    if (cs?.calls) labels.push('通话');
    const wardId = p.ward_id || '';
    const lastMsg = db.prepare(`SELECT MAX(ts) t FROM messages
      WHERE (from_user=? AND to_user=?) OR (from_user=? AND to_user=?)`)
      .get(p.guardian_id, wardId, wardId, p.guardian_id) as any;
    // 消息按配对统计：今日 / 昨日 / 环比（双向对话按 pair 看才有意义）
    const msgT = msgCountBetween(p.guardian_id, wardId, today, now + 1);
    const msgY = msgCountBetween(p.guardian_id, wardId, yestStart, today);
    if (msgT > 0) msgPairsToday += 1;
    return {
      id: p.id,
      a: p.guardian_id,
      b: p.ward_id || '',
      status: p.status === 'active' ? (p.ward_id ? 'active' : 'waiting') : 'paused',
      created: fmt(Number(p.created_at) || 0),
      code: `TL-${String(p.id || '').replace(/[^a-zA-Z0-9]/g, '').slice(0, 4).toUpperCase()}`,
      consents: labels,
      lastMsg: lastMsg?.t ? ago(Number(lastMsg.t)) : '—',
      // 双方定位推送：A→B / B→A 今日 推送次数 / 应推批次 / 成功率 / 点级送达率
      push: (() => {
        const abKey = `${p.guardian_id}|${p.ward_id || ''}`;
        const baKey = `${p.ward_id || ''}|${p.guardian_id}`;
        const aToB = pushedByPairDir.get(abKey) || 0;
        const bToA = pushedByPairDir.get(baKey) || 0;
        const aBatches = batchesByPairDir.get(abKey) || 0;
        const bBatches = batchesByPairDir.get(baKey) || 0;
        const aUp = uploadTodayByUser.get(p.guardian_id) || 0;
        const bUp = uploadTodayByUser.get(p.ward_id || '') || 0;
        return {
          aToB, bToA,
          aBatches, bBatches,
          aUpload: aUp, bUpload: bUp,
          aSuccess: successOf(aToB, aBatches),
          bSuccess: successOf(bToA, bBatches),
          aYest: pushedYestByPairDir.get(abKey) || 0,
          bYest: pushedYestByPairDir.get(baKey) || 0,
          aRate: rateOf(aToB, aUp),
          bRate: rateOf(bToA, bUp),
        };
      })(),
      // 消息按配对看：今日 / 昨日 / 环比（不按单账号拆，双向对话按 pair 才有意义）
      msg: { today: msgT, yesterday: msgY, deltaPct: pct(msgT, msgY) },
    };
  });

  // 24 小时趋势：2 小时一桶。只取 COUNT，不取任何坐标 / 正文
  const labels: string[] = [];
  const pointBuckets = new Array(12).fill(0);
  const msgBuckets = new Array(12).fill(0);
  for (let i = 0; i < 12; i++) labels.push(pad(i * 2));
  const since = now - 24 * 60 * 60_000;
  for (const r of db.prepare('SELECT ts FROM location_points WHERE ts>=?').all(since) as any[]) {
    const idx = Math.floor((((Number(r.ts) - today + 86_400_000) % 86_400_000) / 86_400_000) * 12);
    if (idx >= 0 && idx < 12) pointBuckets[idx] += 1;
  }
  for (const r of db.prepare('SELECT ts FROM messages WHERE ts>=?').all(since) as any[]) {
    const idx = Math.floor((((Number(r.ts) - today + 86_400_000) % 86_400_000) / 86_400_000) * 12);
    if (idx >= 0 && idx < 12) msgBuckets[idx] += 1;
  }

  const onlineOwners = sessions.filter(
    (s) => s.status === 'active' && s.role !== 'companion' && now - Number(s.last_seen_at || 0) < FIVE_MIN,
  ).length;
  const activeSessions = sessions.filter((s) => s.status === 'active').length;
  const pointsToday = Number((db.prepare('SELECT COUNT(*) c FROM location_points WHERE ts>=?').get(today) as any)?.c || 0);
  const pointsYesterday = Number((db.prepare('SELECT COUNT(*) c FROM location_points WHERE ts>=? AND ts<?').get(yestStart, today) as any)?.c || 0);
  const messagesToday = Number((db.prepare('SELECT COUNT(*) c FROM messages WHERE ts>=?').get(today) as any)?.c || 0);
  const messagesYesterday = Number((db.prepare('SELECT COUNT(*) c FROM messages WHERE ts>=? AND ts<?').get(yestStart, today) as any)?.c || 0);

  // 账号覆盖：今天有上传的账号里，有多少真的把位置送到了对方。
  // 分母只算 locScopeUsers（有 active 配对 + 位置授权）——没配对/没授权的账号
  // 本来就不可能推送，算进分母会把覆盖率压低，误导成推送故障。
  const uploadUsers = Array.from(uploadTodayByUser.entries()).filter(([, v]) => v > 0).map(([k]) => k);
  const uploadedAccounts = uploadUsers.length;
  const pushedAccounts = Array.from(pushedByUser.values()).filter((v) => v > 0).length;
  const pushScopeAccounts = uploadUsers.filter((uid) => locScopeUsers.has(uid)).length;
  const accountsNoScope = uploadedAccounts - pushScopeAccounts;
  const accountCoverage = pushScopeAccounts > 0
    ? Math.round(pushedAccounts * 1000 / pushScopeAccounts) / 10
    : 0;

  // 推送埋点是后加的：早于第一条记录的上传没有推送账，
  // 当天的成功率/覆盖率会偏低，次日起才完整。页面据此给提示。
  const pushSince = Number((db.prepare('SELECT MIN(last_ts) t FROM location_push_daily').get() as any)?.t || 0);
  const pushTrackingPartial = pushSince > 0 && pushSince >= today;

  let dbMB = 0;
  try {
    const dbPath = process.env.DB_PATH || path.join(process.cwd(), 'data', 'todaylink.db');
    dbMB = Number((fs.statSync(dbPath).size / 1_048_576).toFixed(1));
  } catch { /* ignore */ }

  const config = CONFIG_META.map((c) => {
    let value = c.fallback;
    if (c.writable) {
      const raw = configNumber(c.key);
      if (raw !== null) value = c.key.endsWith('Ms') ? Math.round(raw / 60_000) : raw;
    }
    return {
      group: c.group, key: c.key, label: c.label, value, unit: c.unit,
      desc: c.desc, readonly: !c.writable,
    };
  });

  const auditRows = db.prepare('SELECT * FROM admin_audit ORDER BY ts DESC LIMIT 200').all() as any[];
  const auditDtos = auditRows.map((a) => ({
    ts: fmt(Number(a.ts)),
    actor: a.actor,
    action: a.action,
    target: [a.target_type, a.target_id].filter(Boolean).join(' · ') || '—',
    reason: a.reason || '—',
    ip: maskIp(String(a.ip || '')),
    ok: a.result === 'ok',
  }));

  const tableNames = [
    ['location_points', '位置点 · 主设备写入'],
    ['messages', '聊天正文（后台不可读）'],
    ['device_status', '手机状态快照'],
    ['usage_device_daily', '应用使用日聚合'],
    ['admin_audit', '本后台审计（只追加）'],
  ];
  const tableRows = tableNames.map(([name, note]) => {
    let rows = 0;
    try { rows = Number((db.prepare(`SELECT COUNT(*) c FROM ${name}`).get() as any)?.c || 0); } catch { /* ignore */ }
    return { name, rows, mb: 0, note };
  });
  const totalRows = tableRows.reduce((s, t) => s + t.rows, 0) || 1;
  for (const t of tableRows) t.mb = Number((dbMB * t.rows / totalRows).toFixed(1));

  const versionGroups = new Map<string, number>();
  for (const s of sessions) {
    if (s.status !== 'active') continue;
    const v = String(s.client_version || '未上报');
    versionGroups.set(v, (versionGroups.get(v) || 0) + 1);
  }
  const versions = Array.from(versionGroups.entries()).map(([ver, devices]) => ({
    ver, code: 0, devices,
    pct: activeSessions ? Math.round(devices * 100 / activeSessions) : 0,
    latest: ver === serverVersion(),
  }));

  const deletions = users.filter((u) => u.status === 'deleting' || u.status === 'deleted').map((u) => ({
    id: `dq-${u.id.slice(0, 8)}`,
    uid: u.id,
    requested: fmt(Number(u.status_at) || Number(u.created_at) || 0),
    scope: '位置 / 消息 / 手机状态 / 账号',
    status: u.status === 'deleted' ? 'done' : 'pending',
    reason: String(u.status_reason || '用户主动申请'),
  }));

  const alerts = ALERT_RULES.map((r) => ({
    ...r,
    on: configNumber(`admin.alert.${r.id}`) !== 0,
    fired: false,
    last: '从未',
  }));

  /*
   * 上传健康：每个配对双方 × 定位/设备状态/使用/通话 的最后一次入库时间。
   * 这里是「服务端视角」的断供检查 —— 心跳还在但某一维度不再有新数据，
   * 说明采集或上传坏了，而不是人没带手机。曾出现定位掉到极低比例却迟迟未被发现的情况，
   * 就是因为后台只有总量环比，没有这一层。
   */
  const uploadHealth = healthOverview(now);
  const smsSettings = readSmsSettings();
  const sms = {
    enabled: smsSettings.enabled,
    templateCode: smsSettings.templateCode,
    apiBase: smsSettings.apiBase,
    timeoutMs: smsSettings.timeoutMs,
    validMinutes: smsSettings.validMinutes,
    loginAvailable: smsSettings.enabled && !!smsSettings.templateCode,
  };

  return {
    meta: {
      real: true,
      serverTime: new Date().toISOString(),
      note: '账号 / 设备 / 配对 / 审计 / 配置来自真实库；坐标与聊天正文不返回，只返回聚合计数。',
    },
    server: {
      version: serverVersion(), proto: 1,
      uptime: (() => {
        const s = Math.floor(process.uptime());
        return `${Math.floor(s / 3600)} 小时 ${Math.floor((s % 3600) / 60)} 分`;
      })(),
      minClient: String(configNumber('admin.minClient') ?? '1.0.6'),
      distribution: process.env.ENABLE_APK_DISTRIBUTION === '1',
      forceUpgrade: configNumber('admin.forceUpgrade') === 1,
      health: null, fivexx: null,
      certDays: certDaysLeft(),
      dbMB,
      ws: wsStats(),
      metricsNote: '可用率 / 5xx 未接监控埋点，显示「—」',
    },
    stats: {
      onlineDevices: onlineOwners,
      totalDevices: activeSessions,
      activePairs: pairs.filter((p) => p.status === 'active' && p.ward_id).length,
      totalPairs: pairs.length,
      pointsToday,
      pointsYesterday,
      pointsDelta: pct(pointsToday, pointsYesterday),      // 兼容旧字段名，语义已是真实环比
      pointsDeltaPct: pct(pointsToday, pointsYesterday),
      pushedToday,
      pushedYesterday,
      pushedDeltaPct: pct(pushedToday, pushedYesterday),
      batchesToday,
      // 主指标：批次推送成功率（≈100% 说明有新点就送出去了）
      pushSuccessRate: successOf(pushedToday, batchesToday),
      // 参考指标：点位送达率（受批量补传压缩，天然偏低）
      pushRate: rateOf(pushedToday, pointsToday),
      uploadedAccounts,
      pushScopeAccounts,
      accountsNoScope,
      pushedAccounts,
      accountCoverage,
      // 埋点当天才上线时为 true：提示当天比率不完整，次日起才准
      pushTrackingPartial,
      pushTrackingSinceText: pushSince ? fmt(pushSince) : '',
      messagesToday,
      messagesYesterday,
      msgPairsToday,
      messagesDelta: pct(messagesToday, messagesYesterday),
      messagesDeltaPct: pct(messagesToday, messagesYesterday),
      deletionQueue: deletions.filter((d) => d.status === 'pending').length,
      pendingDeviceRequests: pendingRequests.length,
    },
    series: { labels, points: pointBuckets, messages: msgBuckets },
    users: userDtos,
    devices: deviceDtos,
    pairs: pairDtos,
    audits: auditDtos,
    config,
    versions,
    tables: tableRows,
    deletions,
    alerts,
    uploadHealth,
    runtimeHealth: adminRuntimeOverview(now),
    sms,
  };
}

adminRouter.get('/bootstrap', requireAdmin, (req, res) => {
  writeAudit(req, '查看控制台', 'dashboard', '', '', 'ok');
  res.json({ ok: true, data: buildBootstrap() });
});

/**
 * 上传健康（独立接口，给后台轮询或单独页面用）。
 * 只返回时间戳与判定，不返回坐标 —— 后台依然看不到轨迹内容。
 */
adminRouter.get('/upload-health', requireAdmin, (req, res) => {
  const now = nowMs();
  const overview = healthOverview(now);
  const limit = Number(req.query.limit || 50);
  res.json({
    ok: true,
    data: {
      checkedAt: now,
      summary: overview.summary,
      users: overview.rows,
      events: recentHealthEvents(Number.isFinite(limit) ? limit : 50),
    },
  });
});

/** 后台运行稳定性：全账号 × 主设备 × 当天 24 小时聚合计数（不返回任何业务内容）。 */
adminRouter.get('/runtime-health', requireAdmin, (req, res) => {
  const raw = typeof req.query.date === 'string' ? req.query.date : '';
  const date = /^\d{4}-\d{2}-\d{2}$/.test(raw) ? raw : runtimeDateKey(nowMs(), 480);
  res.json({ ok: true, data: adminRuntimeOverview(nowMs(), date) });
});

adminRouter.get('/audits', requireAdmin, (_req, res) => {
  const rows = db.prepare('SELECT * FROM admin_audit ORDER BY ts DESC LIMIT 500').all() as any[];
  const chain = verifyAuditChain();
  res.json({
    ok: true,
    audits: rows.map((a) => ({
      ts: fmt(Number(a.ts)), actor: a.actor, action: a.action,
      target: [a.target_type, a.target_id].filter(Boolean).join(' · ') || '—',
      reason: a.reason || '—', ip: maskIp(String(a.ip || '')), ok: a.result === 'ok',
    })),
    auditChain: chain,
  });
});

/* ============================================================
   写操作：全部要求理由 + CSRF，并落审计
   ============================================================ */

function findUser(id: string): any {
  return db.prepare('SELECT * FROM users WHERE id=?').get(id);
}

/**
 * 后台新增 App 账号：校验规则与 /api/auth/register 一致，但不签发登录令牌，
 * 也不自动创建设备会话。理由必填，操作写入 admin_audit。
 */
adminRouter.post('/users/create', requireAdmin, (req, res) => {
  const reason = requireReason(req, res);
  if (!reason) return;
  const account = String(req.body?.account || '').trim().toLowerCase();
  const password = String(req.body?.password || '');
  const name = String(req.body?.name || '').trim() || account;

  if (!/^[a-z0-9._@+-]{3,64}$/.test(account)) {
    denied(res, req, '新增账号', account, '账号格式不合法：需 3-64 位小写字母、数字或 . _ @ + -');
    return;
  }
  // 纯数字账号一律按手机号账号处理：必须是 1[3-9] 开头的标准 11 位手机号
  if (/^\d+$/.test(account) && !/^1[3-9]\d{9}$/.test(account)) {
    denied(res, req, '新增账号', account, '手机号账号需为标准 11 位手机号（1[3-9] 开头）');
    return;
  }
  if (password.length < 6 || password.length > 72) {
    denied(res, req, '新增账号', account, '密码长度需在 6-72 个字符之间');
    return;
  }
  if (name.length > 40) {
    denied(res, req, '新增账号', account, '昵称过长（最多 40 字）');
    return;
  }
  if (db.prepare('SELECT id FROM users WHERE account=?').get(account)) {
    denied(res, req, '新增账号', account, '该账号已存在');
    return;
  }

  const id = uuid();
  db.prepare('INSERT INTO users (id, account, password_hash, name, created_at) VALUES (?,?,?,?,?)')
    .run(id, account, bcrypt.hashSync(password, 10), name, nowMs());
  done(res, req, '新增账号', 'user', `${id} · ${maskAccount(account)}`, reason,
    { user: { id, account, name } });
});

adminRouter.post('/users/:id/ban', requireAdmin, (req, res) => {
  const reason = requireReason(req, res);
  if (!reason) return;
  const u = findUser(req.params.id);
  if (!u) { denied(res, req, '禁用账号', req.params.id, '账号不存在'); return; }
  db.prepare("UPDATE users SET status='banned', status_reason=?, status_at=? WHERE id=?")
    .run(reason, nowMs(), u.id);
  // 掐掉实时连接；已有 JWT 由 requireAuth 的 status 检查拦截
  for (const s of db.prepare('SELECT id FROM device_sessions WHERE user_id=? AND status=?').all(u.id, 'active') as any[]) {
    closeSessionSockets(u.id, s.id);
  }
  done(res, req, '禁用账号', 'user', `${u.id} · ${maskAccount(u.account)}`, reason);
});

adminRouter.post('/users/:id/unban', requireAdmin, (req, res) => {
  const reason = requireReason(req, res);
  if (!reason) return;
  const u = findUser(req.params.id);
  if (!u) { denied(res, req, '解除禁用', req.params.id, '账号不存在'); return; }
  db.prepare("UPDATE users SET status='normal', status_reason='', status_at=? WHERE id=?").run(nowMs(), u.id);
  done(res, req, '解除禁用', 'user', `${u.id} · ${maskAccount(u.account)}`, reason);
});

adminRouter.post('/users/:id/offline', requireAdmin, (req, res) => {
  const reason = requireReason(req, res);
  if (!reason) return;
  const u = findUser(req.params.id);
  if (!u) { denied(res, req, '强制下线', req.params.id, '账号不存在'); return; }
  const list = db.prepare('SELECT id FROM device_sessions WHERE user_id=? AND status=?').all(u.id, 'active') as any[];
  db.prepare("UPDATE device_sessions SET status='revoked' WHERE user_id=? AND status='active'").run(u.id);
  for (const s of list) closeSessionSockets(u.id, s.id);
  done(res, req, '强制下线', 'user', `${u.id} · ${list.length} 台设备`, reason, { revoked: list.length });
});

adminRouter.post('/devices/:id/revoke', requireAdmin, (req, res) => {
  const reason = requireReason(req, res);
  if (!reason) return;
  const s = db.prepare('SELECT * FROM device_sessions WHERE id=?').get(req.params.id) as any;
  if (!s) { denied(res, req, '撤销会话', req.params.id, '会话不存在'); return; }
  db.prepare("UPDATE device_sessions SET status='revoked' WHERE id=?").run(s.id);
  closeSessionSockets(s.user_id, s.id);
  done(res, req, '撤销会话', 'device', `${s.id} · ${s.device_name}`, reason);
});

adminRouter.post('/pairs/:id/unbind', requireAdmin, (req, res) => {
  const reason = requireReason(req, res);
  if (!reason) return;
  const p = db.prepare('SELECT * FROM pairs WHERE id=?').get(req.params.id) as any;
  if (!p) { denied(res, req, '强制解绑', req.params.id, '配对不存在'); return; }
  db.prepare("UPDATE pairs SET status='revoked', revoked_at=? WHERE id=?").run(nowMs(), p.id);
  done(res, req, '强制解绑', 'pair', p.id, reason);
});

/** 配置中心：只放行真实生效的 stay.* 白名单键 */
adminRouter.post('/config', requireAdmin, (req, res) => {
  const reason = requireReason(req, res);
  if (!reason) return;
  const meta = CONFIG_META.find((c) => c.key === String(req.body?.key || '') && c.writable);
  if (!meta) {
    denied(res, req, '修改配置', String(req.body?.key || ''), '该配置键不在白名单内，或属于只读项');
    return;
  }
  const raw = Number(req.body?.value);
  if (!Number.isFinite(raw) || raw < 0 || raw > 1_000_000) {
    denied(res, req, '修改配置', meta.key, '取值必须是 0 - 1000000 之间的数字');
    return;
  }
  const stored = meta.key.endsWith('Ms') ? Math.round(raw * 60_000) : raw;
  const old = configNumber(meta.key);
  db.prepare(`INSERT INTO app_config (key, value, updated_at) VALUES (?,?,?)
    ON CONFLICT(key) DO UPDATE SET value=excluded.value, updated_at=excluded.updated_at`)
    .run(meta.key, String(stored), nowMs());
  writeAudit(req, '修改配置', 'config', `${meta.key}: ${old ?? '默认'} → ${stored}`, reason, 'ok');
  res.json({ ok: true, key: meta.key, value: stored });
});

/** 后台开关类设置：告警规则 / 强制升级 / 最低版本 */
adminRouter.post('/settings', requireAdmin, (req, res) => {
  const reason = requireReason(req, res);
  if (!reason) return;
  const key = String(req.body?.key || '');
  if (!SETTINGS_KEYS.has(key)) {
    denied(res, req, '修改设置', key, '该设置项不在白名单内');
    return;
  }
  const value = String(req.body?.value ?? '').slice(0, 64);
  if (key.startsWith('admin.alert.') && !['0', '1'].includes(value)) {
    denied(res, req, '修改设置', key, '告警开关只能是 0 或 1');
    return;
  }
  db.prepare(`INSERT INTO app_config (key, value, updated_at) VALUES (?,?,?)
    ON CONFLICT(key) DO UPDATE SET value=excluded.value, updated_at=excluded.updated_at`)
    .run(key, value, nowMs());
  done(res, req, '修改设置', 'setting', `${key} → ${value}`, reason);
});

/**
 * 短信验证码登录配置（后台配置中心）。
 * 写入 app_config 的 sms.* 键；readSmsSettings() 实时读取，保存后立即生效，
 * 无需重启服务端，App 登录页下次拉 /api/health 即可看到「验证码登录」入口。
 */
adminRouter.post('/sms-config', requireAdmin, (req, res) => {
  const reason = requireReason(req, res);
  if (!reason) return;

  const b = req.body || {};
  const enabled = b.enabled === true || b.enabled === 'true' || b.enabled === 1 || b.enabled === '1';
  const templateCode = String(b.templateCode ?? '').trim();
  const apiBase = String(b.apiBase ?? '').trim().replace(/\/+$/, '') || 'https://push.spug.cc';
  const validMinutes = Number(b.validMinutes ?? 10);
  const timeoutMs = Number(b.timeoutMs ?? 8000);

  if (templateCode && !/^[A-Za-z0-9_-]{1,128}$/.test(templateCode)) {
    denied(res, req, '修改短信配置', 'sms.templateCode', '短信模板编码只能包含字母、数字、- 和 _，最长 128 位');
    return;
  }
  if (enabled && !templateCode) {
    denied(res, req, '修改短信配置', 'sms.templateCode', '启用验证码登录前请填写短信模板编码');
    return;
  }
  if (!/^https?:\/\/[^\s/]+(?::\d{1,5})?(?:\/[^\s]*)?$/i.test(apiBase)) {
    denied(res, req, '修改短信配置', 'sms.apiBase', '短信接口地址需以 http:// 或 https:// 开头');
    return;
  }
  if (!Number.isInteger(validMinutes) || validMinutes < 1 || validMinutes > 60) {
    denied(res, req, '修改短信配置', 'sms.validMinutes', '验证码有效期需为 1–60 的整数（分钟）');
    return;
  }
  if (!Number.isInteger(timeoutMs) || timeoutMs < 1000 || timeoutMs > 30000) {
    denied(res, req, '修改短信配置', 'sms.timeoutMs', '短信接口超时需为 1000–30000 的整数（毫秒）');
    return;
  }

  const write = db.prepare(`INSERT INTO app_config (key, value, updated_at) VALUES (?,?,?)
    ON CONFLICT(key) DO UPDATE SET value=excluded.value, updated_at=excluded.updated_at`);
  const now = nowMs();
  write.run('sms.enabled', enabled ? '1' : '0', now);
  write.run('sms.templateCode', templateCode, now);
  write.run('sms.apiBase', apiBase, now);
  write.run('sms.validMinutes', String(validMinutes), now);
  write.run('sms.timeoutMs', String(timeoutMs), now);

  const next = {
    enabled,
    templateCode,
    apiBase,
    timeoutMs,
    validMinutes: String(validMinutes),
    loginAvailable: enabled && !!templateCode,
  };
  done(res, req, '修改短信配置', 'sms', 'sms', reason, { sms: next });
});

/** 手动触发一次留存清理（与 retention.ts 的清理口径一致） */
adminRouter.post('/cleanup', requireAdmin, (req, res) => {
  const reason = requireReason(req, res);
  if (!reason) return;
  const result = runRetentionCleanup();
  const rows = Object.values(result.deleted).reduce((a, b) => a + b, 0);
  const deleted = rows + result.filesRemoved;
  writeAudit(req, '执行清理', 'data', `cutoff ${result.cutoffDate}`, reason, 'ok',
    `rows=${rows} files=${result.filesRemoved}`);
  res.json({ ok: true, deleted, rows, filesRemoved: result.filesRemoved, tables: result.deleted });
});

/**
 * 执行注销：立即清除关联设备与服务器存储数据。要求 confirm 严格等于 'DELETE'。
 * 审计只保留「谁在什么时候删了哪个账号」，不保留任何内容。
 */
adminRouter.post('/users/:id/purge', requireAdmin, (req, res) => {
  const reason = requireReason(req, res);
  if (!reason) return;
  if (String(req.body?.confirm || '') !== 'DELETE') {
    denied(res, req, '执行注销', req.params.id, '缺少二次确认（confirm=DELETE）');
    return;
  }
  const u = findUser(req.params.id);
  if (!u) { denied(res, req, '执行注销', req.params.id, '账号不存在'); return; }
  const uid = u.id;
  const maskedAccount = maskAccount(String(u.account || ''));
  const purged = purgeUserData(uid, reason);

  // 事务提交后立刻掐实时连接、抹在线痕迹，不等心跳 TTL 过期
  closeUserSockets(uid);
  clearPresence(uid);

  done(res, req, '执行注销', 'user', `${uid} · ${maskedAccount}`, reason, {
    message: '关联设备、业务数据与账号个人字段已清除',
    devicesRemoved: purged.devicesRemoved,
    pairsRemoved: purged.pairsRemoved,
    filesRemoved: purged.filesRemoved,
  });
});
