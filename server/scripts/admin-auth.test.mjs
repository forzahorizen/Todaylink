#!/usr/bin/env node
/**
 * 管理后台鉴权 · 端到端回归
 *
 * 用临时 DB 起一个隔离的服务端实例，不碰现网数据、不碰仓库里的 data/。
 * 覆盖：未登录拒绝 / 错误密码 / 错误动态码 / TOTP 正确登录 / HttpOnly Cookie /
 * CSRF 双提交 / 理由必填 / 白名单设置 / 账号禁用联动 App / 解禁 /
 * 单点登录 / 登出失效 / 密码轮换 / 阶梯锁定 / 审计只追加 / 静态页同源。
 *
 * 用法：node scripts/admin-auth.test.mjs   （需先 tsc 编出 dist/）
 */
import { spawn } from 'node:child_process';
import { createHmac } from 'node:crypto';
import Database from 'better-sqlite3';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const SERVER = path.resolve(HERE, '..');
const ADMIN_DIR = path.resolve(SERVER, '..', 'admin');
const PORT = 18787;
const BASE = `http://127.0.0.1:${PORT}`;
const PASSWORD = 'Test-Admin-Pass-8f3a';
const SECRET = 'JBSWY3DPEHPK3PXP'; // RFC 6238 测试向量，仅测试用
const TMP = fs.mkdtempSync(path.join(os.tmpdir(), 'tl-admin-test-'));

let passed = 0;
let failed = 0;
function check(name, fn) {
  try { fn(); passed++; console.log(`  ok  ${name}`); }
  catch (e) { failed++; console.log(`FAIL  ${name}\n      ${e.message}`); }
}

/* ---------- TOTP（与服务端同算法） ---------- */
function base32Decode(input) {
  const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';
  let bits = '';
  for (const c of input.toUpperCase().replace(/=+$/, '')) {
    const i = alphabet.indexOf(c);
    if (i < 0) continue;
    bits += i.toString(2).padStart(5, '0');
  }
  const out = [];
  for (let i = 0; i + 8 <= bits.length; i += 8) out.push(parseInt(bits.slice(i, i + 8), 2));
  return Buffer.from(out);
}
function totp(secret, step = Math.floor(Date.now() / 30_000)) {
  const msg = Buffer.alloc(8);
  msg.writeBigUInt64BE(BigInt(step));
  const mac = createHmac('sha1', base32Decode(secret)).update(msg).digest();
  const off = mac[mac.length - 1] & 0x0f;
  return String((mac.readUInt32BE(off) & 0x7fffffff) % 1_000_000).padStart(6, '0');
}

/* ---------- Cookie 罐 ---------- */
let jar = new Map();
function cookieHeader() {
  return [...jar.entries()].map(([k, v]) => `${k}=${v}`).join('; ');
}
function absorb(res) {
  const list = typeof res.headers.getSetCookie === 'function' ? res.headers.getSetCookie() : [];
  for (const sc of list) {
    const pair = sc.split(';')[0];
    const i = pair.indexOf('=');
    if (i < 0) continue;
    const k = pair.slice(0, i).trim();
    const v = decodeURIComponent(pair.slice(i + 1).trim());
    if (v) jar.set(k, v); else jar.delete(k);
  }
  return list;
}
async function req(method, url, body, opts = {}) {
  const headers = { Accept: 'application/json', ...(opts.headers || {}) };
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (opts.noCookies !== true && jar.size) headers.Cookie = cookieHeader();
  if (opts.csrf) headers['X-CSRF-Token'] = opts.csrf;
  // 后台已加 TOTP 防重放：同一 30 秒窗口的码只能成功登录一次。
  // 测试里会连续多次用当前码登录，这里在每个登录请求前清掉上一次的 step（可用 keepReplay 保留以测试重放）。
  if (url === '/api/admin/login' && opts.keepReplay !== true) {
    try {
      const d = new Database(path.join(TMP, 'todaylink.db'));
      d.prepare('UPDATE admin_users SET last_totp_step=0').run();
      d.close();
    } catch { /* 服务还没初始化完 / 库还没建 */ }
  }
  const res = await fetch(BASE + url, {
    method, headers,
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  const setCookies = opts.noAbsorb === true ? [] : absorb(res);
  let data = {};
  try { data = await res.json(); } catch { /* 静态页等非 JSON */ }
  return { status: res.status, data, headers: res.headers, setCookies };
}

/* ---------- 启动隔离实例 ---------- */
const env = {
  ...process.env,
  DB_PATH: path.join(TMP, 'todaylink.db'),
  PORT: String(PORT),
  HTTP_BIND_HOST: '127.0.0.1',
  ADMIN_WEB_DIR: ADMIN_DIR,
  ADMIN_PASSWORD: PASSWORD,
  ADMIN_TOTP_SECRET: SECRET,
  JWT_SECRET: 'local-test-jwt-secret-'.repeat(3),
  ALLOW_REGISTRATION: 'true',
  RETENTION_DAYS: '30',
  TLS_CERT: '',
  TLS_KEY: '',
  HTTPS_PORT: '0',
  NODE_ENV: 'test',
};
const child = spawn(process.execPath, ['dist/index.js'], {
  cwd: SERVER, env, stdio: ['ignore', 'pipe', 'pipe'],
});
let serverLog = '';
child.stdout.on('data', (d) => { serverLog += d.toString(); });
child.stderr.on('data', (d) => { serverLog += d.toString(); });

async function waitReady() {
  for (let i = 0; i < 60; i++) {
    try {
      const r = await fetch(`${BASE}/api/health`, { signal: AbortSignal.timeout(1000) });
      if (r.ok) return await r.json();
    } catch { /* 还没起来 */ }
    await new Promise((r) => setTimeout(r, 250));
  }
  throw new Error('服务端 15 秒内没起来:\n' + serverLog.slice(-2000));
}

let health;
try {
  health = await waitReady();
  console.log(`\n隔离实例已就绪 v${health.version} proto=${health.proto} adminConsole=${health.features?.adminConsole}\n`);

  /* ========== 1. 健康检查与静态页 ========== */
  check('health 暴露 adminConsole 能力位', () => assert.equal(health.features?.adminConsole, true));
  check('health 不泄露后台凭据', () => assert.ok(!JSON.stringify(health).includes(PASSWORD)));
  {
    const page = await fetch(`${BASE}/admin/index.html`);
    const css = await fetch(`${BASE}/admin/admin.css`);
    const api = await fetch(`${BASE}/api/admin/bootstrap`);
    check('后台静态页同源可访问', () => assert.equal(page.status, 200));
    check('后台样式可访问', () => assert.equal(css.status, 200));
    check('静态页不代持数据（bootstrap 仍需登录）', () => assert.equal(api.status, 401));
  }

  /* ========== 2. 未登录一律拒绝 ========== */
  for (const p of ['/me', '/bootstrap', '/audits']) {
    const r = await req('GET', '/api/admin' + p, undefined, { noCookies: true });
    check(`未登录 GET ${p} → 401`, () => assert.equal(r.status, 401));
  }
  {
    const r = await req('POST', '/api/admin/settings', { key: 'admin.forceUpgrade', value: '1', reason: '未登录尝试' }, { noCookies: true });
    check('未登录写操作 → 401', () => assert.equal(r.status, 401));
  }

  /* ========== 3. 登录失败路径 ========== */
  {
    const r = await req('POST', '/api/admin/login', { account: 'admin', password: 'wrong-pass', code: totp(SECRET) });
    check('错误密码 → 401，且不区分错在哪', () => {
      assert.equal(r.status, 401);
      assert.match(r.data.message, /账号、密码或动态验证码不正确/);
    });
  }
  {
    const r = await req('POST', '/api/admin/login', { account: 'admin', password: PASSWORD, code: '000000' });
    check('错误动态码 → 401', () => assert.equal(r.status, 401));
  }
  {
    const r = await req('POST', '/api/admin/login', { account: 'root', password: PASSWORD, code: totp(SECRET) });
    check('非唯一账号名 → 401（不可枚举）', () => assert.equal(r.status, 401));
  }

  /* ========== 4. 正确登录 ========== */
  let csrf = '';
  {
    const r = await req('POST', '/api/admin/login', { account: 'admin', password: PASSWORD, code: totp(SECRET) });
    csrf = r.data.csrfToken || '';
    check('密码 + TOTP 正确 → 200', () => assert.equal(r.status, 200));
    check('返回 csrfToken 与超管账号名', () => {
      assert.ok(csrf.length >= 20);
      assert.equal(r.data.admin.username, 'admin');
    });
    check('会话 Cookie HttpOnly + SameSite=Strict', () => {
      const sid = r.setCookies.find((s) => s.startsWith('tl_admin_sid='));
      assert.ok(sid, '缺少 sid cookie');
      assert.match(sid, /HttpOnly/);
      assert.match(sid, /SameSite=Strict/);
    });
    check('CSRF Cookie 可被前端读取（非 HttpOnly）', () => {
      const c = r.setCookies.find((s) => s.startsWith('tl_admin_csrf='));
      assert.ok(c);
      assert.ok(!/HttpOnly/.test(c));
    });
  }
  {
    const r = await req('GET', '/api/admin/me');
    check('/me 返回单一超管身份', () => {
      assert.equal(r.status, 200);
      assert.equal(r.data.admin.username, 'admin');
      assert.equal(r.data.admin.singleAccount, true);
      assert.equal(r.data.admin.totpEnabled, true);
    });
    check('/me 不返回密码哈希与 TOTP 密钥', () => {
      const s = JSON.stringify(r.data);
      assert.ok(!s.includes('password_hash') && !s.includes('totp_secret'));
      assert.ok(!s.includes(SECRET));
    });
  }

  /* ========== 5. 真数据下发与隐私红线 ========== */
  {
    const r = await req('GET', '/api/admin/bootstrap');
    check('/bootstrap → 200 且结构齐全', () => {
      assert.equal(r.status, 200);
      for (const k of ['stats', 'series', 'users', 'devices', 'pairs', 'audits', 'config', 'versions', 'tables', 'deletions', 'alerts', 'server']) {
        assert.ok(k in r.data.data, `缺少 ${k}`);
      }
      assert.ok(Array.isArray(r.data.data.audits));
    });
    check('/bootstrap 不含坐标原文与聊天正文', () => {
      const s = JSON.stringify(r.data);
      for (const word of ['latitude', 'longitude', '"lat"', '"lng"', 'content', 'text']) {
        assert.ok(!s.includes(word), `出现敏感字段 ${word}`);
      }
    });
    check('/bootstrap 的审计里有刚才的登录记录', () => {
      const acts = r.data.data.audits.map((a) => a.action);
      assert.ok(acts.includes('登录'), acts.join(','));
      assert.ok(acts.includes('登录失败'), acts.join(','));
    });
  }

  /* ========== 6. CSRF 与理由 ========== */
  {
    const r = await req('POST', '/api/admin/settings', { key: 'admin.forceUpgrade', value: '1', reason: '这是一个合法理由' });
    check('缺 CSRF 头 → 403', () => assert.equal(r.status, 403));
  }
  {
    const r = await req('POST', '/api/admin/settings', { key: 'admin.forceUpgrade', value: '1', reason: '短' }, { csrf });
    check('理由不足 4 字 → 400', () => assert.equal(r.status, 400));
  }
  {
    const r = await req('POST', '/api/admin/settings', { key: 'evil.dropTables', value: '1', reason: '越权键测试' }, { csrf });
    check('非白名单配置键 → 400', () => assert.equal(r.status, 400));
  }
  {
    const r = await req('POST', '/api/admin/settings',
      { key: 'admin.forceUpgrade', value: '1', reason: '验证服务端写入生效' }, { csrf });
    check('合法设置写入 → 200', () => assert.equal(r.status, 200));
    const b = await req('GET', '/api/admin/bootstrap');
    check('写入后 bootstrap.server.forceUpgrade 生效', () => {
      assert.equal(b.data.data.server.forceUpgrade, true);
    });
  }
  {
    const r = await req('POST', '/api/admin/config',
      { key: 'stay.stayRadiusM', value: 150, reason: '验证白名单配置写入' }, { csrf });
    check('白名单配置写入 → 200', () => assert.equal(r.status, 200));
    const b = await req('GET', '/api/admin/bootstrap');
    check('配置回显新值且单位一致（米）', () => {
      const hit = b.data.data.config.find((c) => c.key === 'stay.stayRadiusM');
      assert.ok(hit, '配置列表里找不到 stay.stayRadiusM');
      assert.equal(Number(hit.value), 150);
      assert.equal(hit.unit, '米');
    });
  }
  {
    const before = await req('GET', '/api/admin/bootstrap');
    const wasOn = before.data.data.alerts.find((a) => a.id === 'a1').on;
    const r = await req('POST', '/api/admin/settings',
      { key: 'admin.alert.a1', value: wasOn ? '0' : '1', reason: '验证告警开关写入' }, { csrf });
    check('告警开关写入 → 200', () => assert.equal(r.status, 200));
    const b = await req('GET', '/api/admin/bootstrap');
    check('告警开关状态翻转并回显', () => {
      assert.equal(b.data.data.alerts.find((a) => a.id === 'a1').on, !wasOn);
    });
  }

  /* ========== 7A. 后台新增 App 账号 ========== */
  let createdUid = '';
  {
    const bad = await req('POST', '/api/admin/users/create',
      { account: 'AB', password: 'test-pass-123', reason: '端到端测试：非法账号' }, { csrf });
    check('新增账号：账号格式不合法 → 400', () => assert.equal(bad.status, 400));
    const short = await req('POST', '/api/admin/users/create',
      { account: 'admintest02', password: '123', reason: '端到端测试：短密码' }, { csrf });
    check('新增账号：密码过短 → 400', () => assert.equal(short.status, 400));
    const noReason = await req('POST', '/api/admin/users/create',
      { account: 'admintest02', password: 'test-pass-123', reason: 'x' }, { csrf });
    check('新增账号：理由不足 4 字 → 400', () => assert.equal(noReason.status, 400));
    const ok = await req('POST', '/api/admin/users/create',
      { account: 'admintest02', password: 'test-pass-123', name: '后台开的号', reason: '端到端测试：后台新增账号' }, { csrf });
    createdUid = ok.data.user?.id || '';
    check('新增账号：合法请求 → 200 且返回账号信息', () => {
      assert.equal(ok.status, 200);
      assert.equal(ok.data.user?.account, 'admintest02');
      assert.equal(ok.data.user?.name, '后台开的号');
      assert.ok(createdUid);
    });
    check('新增账号：不签发 App 登录令牌', () => assert.ok(!ok.data.token));
    const dup = await req('POST', '/api/admin/users/create',
      { account: 'admintest02', password: 'test-pass-123', reason: '端到端测试：重复账号' }, { csrf });
    check('新增账号：账号重复 → 400', () => assert.equal(dup.status, 400));
    const login = await req('POST', '/api/auth/login', { account: 'admintest02', password: 'test-pass-123' });
    check('新增账号：用户可用初始密码登录 App', () => assert.equal(login.status, 200));
    const audits = await req('GET', '/api/admin/audits');
    check('新增账号：成功与拒绝都写入审计', () => {
      const acts = (audits.data.audits || []).map((a) => a.action + ':' + (a.ok ? 'ok' : 'denied'));
      assert.ok(acts.some((a) => a.startsWith('新增账号:ok')));
      assert.ok(acts.some((a) => a.startsWith('新增账号:denied')));
    });
  }

  /* ========== 7. 禁用账号联动 App ========== */
  let testUid = '';
  let userToken = '';
  {
    const r = await req('POST', '/api/auth/register', { account: 'admintest01', password: 'test-pass-123', name: '鉴权测试号' });
    testUid = r.data.user?.id || '';
    userToken = r.data.token || '';
    check('注册一个 App 测试账号', () => assert.ok(testUid && userToken, JSON.stringify(r.data)));
  }
  {
    const r = await req('GET', '/api/profile', undefined, { noCookies: true, headers: { Authorization: `Bearer ${userToken}` } });
    check('禁用前 App 令牌可用', () => assert.equal(r.status, 200));
  }
  {
    const r = await req('POST', `/api/admin/users/${testUid}/ban`, { reason: '端到端测试：临时禁用' }, { csrf });
    check('后台禁用账号 → 200', () => assert.equal(r.status, 200));
    const blocked = await req('GET', '/api/profile', undefined, { noCookies: true, headers: { Authorization: `Bearer ${userToken}` } });
    check('禁用后已有 App 令牌立即失效', () => {
      assert.equal(blocked.status, 401);
      assert.equal(blocked.data.code, 'ACCOUNT_DISABLED');
    });
    const relogin = await req('POST', '/api/auth/login', { account: 'admintest01', password: 'test-pass-123' });
    check('禁用后无法重新登录', () => assert.equal(relogin.status, 403));
  }
  {
    const r = await req('POST', `/api/admin/users/${testUid}/unban`, { reason: '端到端测试：复核通过' }, { csrf });
    check('后台解禁 → 200', () => assert.equal(r.status, 200));
    const ok = await req('GET', '/api/profile', undefined, { noCookies: true, headers: { Authorization: `Bearer ${userToken}` } });
    check('解禁后令牌恢复可用', () => assert.equal(ok.status, 200));
  }
  {
    const r = await req('POST', `/api/admin/users/${testUid}/purge`, { reason: '没有二次确认' }, { csrf });
    check('注销缺 confirm=DELETE → 400', () => assert.equal(r.status, 400));
  }

  /* ========== 7B. 执行注销：立即清除关联设备与服务器数据 ========== */
  {
    const dbPath = path.join(TMP, 'todaylink.db');
    const seed = new Database(dbPath);
    const nowT = Date.now();
    // 故意造含坐标地址的位置事件、孤儿消息、配对码、设备会话
    seed.prepare('INSERT OR IGNORE INTO stay_events (id,user_id,ts,kind,lat,lon,address,created_at) VALUES (?,?,?,?,?,?,?,?)')
      .run('se-purge-1', testUid, nowT, 'enter', 30.12, 120.24, '测试地址', nowT);
    seed.prepare('INSERT OR IGNORE INTO pair_codes (code,guardian_id,expires_at,used) VALUES (?,?,?,0)')
      .run('PURGECODE1', testUid, nowT + 60_000);
    seed.prepare('INSERT OR IGNORE INTO messages (id,pair_id,from_user,to_user,body,ts,read_at) VALUES (?,?,?,?,?,?,0)')
      .run('msg-purge-1', 'orphan-pair', testUid, 'other-user', '测试正文', nowT);
    seed.prepare('INSERT OR IGNORE INTO device_sessions (id,user_id,device_id,device_name,platform,role,status,created_at,last_seen_at) VALUES (?,?,?,?,?,?,?,?,?)')
      .run('ds-purge-1', testUid, 'u9a6213194783b3eababfb089d8d9bb', '注销测试设备', 'android', 'owner', 'active', nowT, nowT);
    seed.close();

    const r = await req('POST', `/api/admin/users/${testUid}/purge`,
      { reason: '端到端测试：执行注销并清除数据', confirm: 'DELETE' }, { csrf });
    check('执行注销 → 200 且回报清除的设备数', () => {
      assert.equal(r.status, 200);
      assert.equal(r.data.devicesRemoved, 1);
    });

    const verify = new Database(dbPath, { readonly: true });
    const count = (sql, ...args) => Number(verify.prepare(sql).get(...args)?.c ?? 0);
    check('注销：设备会话已清空', () => assert.equal(
      count('SELECT COUNT(*) c FROM device_sessions WHERE user_id=?', testUid), 0));
    check('注销：含坐标的位置事件已清空', () => assert.equal(
      count('SELECT COUNT(*) c FROM stay_events WHERE user_id=?', testUid), 0));
    check('注销：配对码已清空', () => assert.equal(
      count('SELECT COUNT(*) c FROM pair_codes WHERE guardian_id=?', testUid), 0));
    check('注销：孤儿聊天正文已按收发人清空', () => assert.equal(
      count('SELECT COUNT(*) c FROM messages WHERE from_user=? OR to_user=?', testUid, testUid), 0));
    const tomb = verify.prepare('SELECT * FROM users WHERE id=?').get(testUid);
    check('注销：墓碑行保留但个人字段清空', () => {
      assert.ok(tomb, 'users 行不能真删，否则旧 JWT 会被放行');
      assert.equal(tomb.status, 'deleted');
      assert.equal(tomb.password_hash, '');
      assert.equal(tomb.name, '');
      assert.ok(String(tomb.account).startsWith('deleted_'));
    });
    verify.close();

    const old = await req('GET', '/api/profile', undefined, { noCookies: true, headers: { Authorization: `Bearer ${userToken}` } });
    check('注销：已签发的 App 令牌立即失效', () => assert.equal(old.status, 401));
    const reuse = await req('POST', '/api/auth/register',
      { account: 'admintest01', password: 'test-pass-123', name: '同名重建' });
    check('注销：账号名释放，可重新注册', () => assert.equal(reuse.status, 200));
  }

  /* ========== 8. 审计只追加 ========== */
  {
    const r = await req('GET', '/api/admin/audits');
    check('/audits 返回 200 与记录列表', () => {
      assert.equal(r.status, 200);
      assert.ok(r.data.audits.length >= 8);
    });
    const acts = r.data.audits.map((a) => a.action);
    check('审计含登录/失败/禁用/解禁/修改设置', () => {
      for (const a of ['登录', '登录失败', '禁用账号', '解除禁用', '修改设置']) {
        assert.ok(acts.includes(a), `缺少 ${a}：${acts.join(',')}`);
      }
    });
    check('审计含 CSRF 拒绝记录', () => assert.ok(acts.includes('CSRF 校验失败')));
    check('审计 IP 已脱敏', () => {
      const ips = r.data.audits.map((a) => a.ip);
      assert.ok(ips.some((ip) => String(ip).includes('***')) || ips.every((ip) => !/^\d+\.\d+\.\d+\.\d+$/.test(ip)));
    });
    const src = fs.readFileSync(path.join(SERVER, 'src', 'admin.ts'), 'utf8');
    check('源码里没有 UPDATE / DELETE admin_audit 的入口', () => {
      assert.ok(!/(?:UPDATE|DELETE\s+FROM)\s+admin_audit/i.test(src));
    });
  }

  /* ========== 9. 单点登录 / 登出 ========== */
  {
    const saved = new Map(jar);
    jar = new Map();
    const r2 = await req('POST', '/api/admin/login', { account: 'admin', password: PASSWORD, code: totp(SECRET) });
    check('第二次登录成功（新会话）', () => assert.equal(r2.status, 200));
    jar = saved;
    const old = await req('GET', '/api/admin/me');
    check('旧会话被新登录挤掉 → 401', () => assert.equal(old.status, 401));
    jar = new Map();
    const r3 = await req('POST', '/api/admin/login', { account: 'admin', password: PASSWORD, code: totp(SECRET) });
    csrf = r3.data.csrfToken || '';
  }
  {
    const r = await req('POST', '/api/admin/logout', {}, { csrf });
    check('登出 → 200 且清 Cookie', () => {
      assert.equal(r.status, 200);
      assert.ok(r.setCookies.some((s) => s.startsWith('tl_admin_sid=') && /Max-Age=0/.test(s)));
    });
    const me = await req('GET', '/api/admin/me');
    check('登出后会话失效 → 401', () => assert.equal(me.status, 401));
  }

  /* ========== 10. 密码轮换 ========== */
  let rotated = '';
  {
    const r = await req('POST', '/api/admin/login', { account: 'admin', password: PASSWORD, code: totp(SECRET) });
    csrf = r.data.csrfToken || '';
    const rot = await req('POST', '/api/admin/rotate-password', { reason: '定期轮换超管密码' }, { csrf });
    rotated = rot.data.password || '';
    check('轮换密码 → 200 且返回新密码', () => {
      assert.equal(rot.status, 200);
      assert.ok(rotated.length >= 20 && rotated !== PASSWORD);
    });
    const after = await req('GET', '/api/admin/me');
    check('轮换后当前会话立即失效', () => assert.equal(after.status, 401));
    const oldLogin = await req('POST', '/api/admin/login', { account: 'admin', password: PASSWORD, code: totp(SECRET) });
    check('旧密码不能再登录', () => assert.equal(oldLogin.status, 401));
    const newLogin = await req('POST', '/api/admin/login', { account: 'admin', password: rotated, code: totp(SECRET) });
    check('新密码 + 原 TOTP 密钥可登录', () => assert.equal(newLogin.status, 200));
    const cred = path.join(TMP, 'admin-init.json');
    check('一次性凭据写入隔离目录（未污染仓库 data/）', () => {
      assert.ok(fs.existsSync(cred));
      const j = JSON.parse(fs.readFileSync(cred, 'utf8'));
      assert.equal(j.password, rotated);
      assert.equal(j.totpSecret, SECRET);
    });
  }

  /* ========== 11. 阶梯锁定 ========== */
  {
    // 上面成功登录已清零守卫；连续 5 次失败应触发账号维度 5 分钟锁定
    let lastStatus = 0;
    let lockedAt = 0;
    for (let i = 1; i <= 6; i++) {
      const r = await req('POST', '/api/admin/login', { account: 'admin', password: 'definitely-wrong', code: totp(SECRET) });
      lastStatus = r.status;
      if (r.status === 429) { lockedAt = i; break; }
    }
    check('连续错误密码触发 429 阶梯锁定', () => {
      assert.equal(lastStatus, 429, `第 ${lockedAt} 次状态 ${lastStatus}`);
    });
    const r = await req('POST', '/api/admin/login', { account: 'admin', password: rotated, code: totp(SECRET) });
    check('锁定期内即使凭据正确也拒绝', () => assert.equal(r.status, 429));
    check('429 带 retryAfter 便于前端提示', () => assert.ok(r.data.retryAfter > 0));
  }

} catch (e) {
  failed++;
  console.error('\n测试中断:', e.stack || e.message);
  console.error('\n--- 服务端日志尾部 ---\n' + serverLog.slice(-3000));
} finally {
  child.kill('SIGKILL');
  await new Promise((r) => setTimeout(r, 300));
  try { fs.rmSync(TMP, { recursive: true, force: true }); } catch { /* 清理失败不影响结论 */ }
}

console.log(`\n===== 管理后台鉴权回归：${passed} 通过 / ${failed} 失败 =====\n`);
process.exit(failed ? 1 : 0);
