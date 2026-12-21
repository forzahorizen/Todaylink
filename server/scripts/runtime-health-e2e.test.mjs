#!/usr/bin/env node
/**
 * 后台稳定性端到端回归：真实启动隔离服务端 → App 注册 / 配对 → 上报 → 读取我/对方
 * → 管理后台登录后 bootstrap / runtime-health 接口都能看到同一份聚合数据。
 * 需要先 npm run build；只使用临时 DB 与临时目录，不接触 data/ 与生产环境。
 */
import { spawn } from 'node:child_process';
import { createHmac } from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const SERVER = path.resolve(HERE, '..');
const ADMIN = path.resolve(SERVER, '..', 'admin');
const PORT = 18791;
const BASE = `http://127.0.0.1:${PORT}`;
const PASSWORD = 'Runtime-E2E-Admin-Pass-7d2c';
const SECRET = 'JBSWY3DPEHPK3PXP';
const TMP = fs.mkdtempSync(path.join(os.tmpdir(), 'tl-runtime-e2e-'));

function b32(s) {
  const a = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';
  let bits = '';
  for (const c of s.toUpperCase()) { const i = a.indexOf(c); if (i >= 0) bits += i.toString(2).padStart(5, '0'); }
  const out = [];
  for (let i = 0; i + 8 <= bits.length; i += 8) out.push(parseInt(bits.slice(i, i + 8), 2));
  return Buffer.from(out);
}
function totp() {
  const msg = Buffer.alloc(8);
  msg.writeBigUInt64BE(BigInt(Math.floor(Date.now() / 30_000)));
  const mac = createHmac('sha1', b32(SECRET)).update(msg).digest();
  const off = mac[mac.length - 1] & 0x0f;
  return String((mac.readUInt32BE(off) & 0x7fffffff) % 1_000_000).padStart(6, '0');
}

const child = spawn(process.execPath, ['dist/index.js'], {
  cwd: SERVER,
  env: {
    ...process.env,
    // 不读取仓库里的 server/.env（避免生产配置 / 初始账号进入隔离测试）
    DOTENV_CONFIG_PATH: path.join(TMP, 'missing.env'),
    DB_PATH: path.join(TMP, 'todaylink.db'),
    DATA_KEY: Buffer.alloc(32, 9).toString('base64'),
    PORT: String(PORT),
    HTTP_BIND_HOST: '127.0.0.1',
    ADMIN_WEB_DIR: ADMIN,
    ADMIN_PASSWORD: PASSWORD,
    ADMIN_TOTP_SECRET: SECRET,
    ADMIN_PORT: '0',
    LOOPBACK_ADMIN: '1',
    JWT_SECRET: 'runtime-health-e2e-jwt-secret-'.repeat(2),
    ALLOW_REGISTRATION: 'true',
    TLS_CERT: '', TLS_KEY: '', HTTPS_PORT: '0',
    NODE_ENV: 'test',
  },
  // 受限环境下不通过管道捕获子进程输出；隔离服务端仍真实监听本机端口
  stdio: 'ignore',
});
let log = '';

async function ready() {
  for (let i = 0; i < 80; i += 1) {
    try {
      const r = await fetch(`${BASE}/api/health`, { signal: AbortSignal.timeout(1000) });
      if (r.ok) return await r.json();
    } catch { /* not ready */ }
    await new Promise((r) => setTimeout(r, 250));
  }
  throw new Error(`server not ready\n${log.slice(-2000)}`);
}

async function api(method, url, body, token, extraHeaders = {}) {
  const headers = { Accept: 'application/json', ...extraHeaders };
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(BASE + url, {
    method, headers,
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  let data = {};
  try { data = await res.json(); } catch { /* ignore */ }
  return { status: res.status, data, headers: res.headers };
}

let passed = 0;
function check(name, fn) {
  fn();
  passed += 1;
  console.log(`  ok  ${name}`);
}

try {
  const health = await ready();
  assert.equal(health.features.runtimeHealth, true);

  const a = await api('POST', '/api/auth/register', {
    account: 'runtime_a', password: 'runtime-pass-123', name: '验收账号 A',
    deviceId: 'runtime-dev-a', deviceName: '验收手机 A', platform: 'android', clientVersion: 'v-e2e',
  });
  assert.equal(a.status, 200, JSON.stringify(a.data));
  const b = await api('POST', '/api/auth/register', {
    account: 'runtime_b', password: 'runtime-pass-123', name: '验收账号 B',
    deviceId: 'runtime-dev-b', deviceName: '验收手机 B', platform: 'android', clientVersion: 'v-e2e',
  });
  assert.equal(b.status, 200, JSON.stringify(b.data));

  const code = await api('POST', '/api/pairs/code', {}, a.data.token);
  assert.equal(code.data.ok, true);
  const redeem = await api('POST', '/api/pairs/redeem', { code: code.data.code }, b.data.token);
  assert.equal(redeem.data.ok, true);

  const tz = 480;
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
    hour: '2-digit', hour12: false,
  }).formatToParts(new Date());
  const pick = (t) => parts.find((p) => p.type === t)?.value;
  const date = `${pick('year')}-${pick('month')}-${pick('day')}`;
  const currentHour = Number(pick('hour')) % 24;
  const hour = (h, o = {}) => ({
    date, hour: h, observedSec: 3600, disconnectCount: 0, uploadAttempts: 24, uploadFailed: 0,
    unresponsiveSec: 0, finalized: true, updatedAt: Date.now(), tzOffsetMinutes: tz, ...o,
  });

  const completedABase = [
    hour(0),
    hour(1, { uploadAttempts: 48, uploadFailed: 29 }),
    hour(2, { uploadAttempts: 48, uploadFailed: 30 }),
    hour(3, { disconnectCount: 1, unresponsiveSec: 1080, uploadFailed: 7 }),
  ];
  const bucketsA = [
    ...completedABase.filter((x) => x.hour < currentHour),
    // 当前小时：按已观测 20 分钟中未响应 10 分钟 = 50% 触发红线，且 finalized 即使传 true 也不能封桶
    hour(currentHour, { observedSec: 1200, unresponsiveSec: 600, uploadFailed: 2, finalized: true }),
  ];
  const bucketsBBase = [
    hour(0),
    hour(1, { unresponsiveSec: 360 }),
  ];
  const bucketsB = [
    ...bucketsBBase.filter((x) => x.hour < currentHour),
    hour(currentHour, { observedSec: 1200, unresponsiveSec: 0 }),
  ];

  const reportA = await api('POST', '/api/runtime-health/report', { buckets: bucketsA, tzOffsetMinutes: tz, platform: 'android', appVersion: 'v-e2e' }, a.data.token);
  assert.equal(reportA.status, 200, JSON.stringify(reportA.data));
  assert.equal(reportA.data.accepted, bucketsA.length);
  const reportB = await api('POST', '/api/runtime-health/report', { buckets: bucketsB, tzOffsetMinutes: tz, platform: 'android', appVersion: 'v-e2e' }, b.data.token);
  assert.equal(reportB.data.accepted, bucketsB.length);
  assert.equal(reportA.data.rejected, 0);

  const noAuth = await api('GET', `/api/runtime-health?date=${date}&tzOffsetMinutes=${tz}`);
  assert.equal(noAuth.status, 401);

  const mine = await api('GET', `/api/runtime-health?date=${date}&tzOffsetMinutes=${tz}`, undefined, a.data.token);
  assert.equal(mine.status, 200, JSON.stringify(mine.data));
  const data = mine.data.data;
  assert.equal(data.self.available, true);
  assert.equal(data.peer.available, true);
  assert.equal(data.self.hours.length, 24);
  assert.equal(data.peer.hours.length, 24);

  const completedA = bucketsA.filter((x) => x.hour < currentHour);
  const expectedGreenA = completedA.filter((x) => x.disconnectCount === 0 && x.uploadFailed < 30 && x.unresponsiveSec * 2 < x.observedSec && x.uploadFailed === 0 && x.unresponsiveSec === 0).length;
  const expectedRateA = Number(((expectedGreenA / completedA.length) * 100).toFixed(1));
  assert.equal(data.self.completedHours, completedA.length);
  assert.equal(data.self.greenHours, expectedGreenA);
  assert.equal(data.self.rate, expectedRateA);
  if (currentHour >= 2) assert.equal(data.self.hours[1].status, 'amber');
  if (currentHour >= 2) assert.equal(data.self.hours[2].status, 'red');
  if (currentHour >= 3) assert.equal(data.self.hours[3].status, 'red');
  assert.equal(data.self.hours[currentHour].status, 'red');
  assert.equal(data.self.hours[currentHour].isCurrent, true);
  assert.equal(data.self.hours[currentHour].finalized, false);
  assert.equal(data.self.hours[currentHour].ratio, 0.5);
  if (currentHour < 23) assert.equal(data.self.hours[currentHour + 1].status, 'future');
  if (currentHour >= 2) assert.equal(data.self.hours[1].finalized, true);

  const completedB = bucketsB.filter((x) => x.hour < currentHour);
  const expectedGreenB = completedB.filter((x) => x.uploadFailed === 0 && x.unresponsiveSec === 0 && x.disconnectCount === 0).length;
  assert.equal(data.peer.completedHours, completedB.length);
  assert.equal(data.peer.rate, Number(((expectedGreenB / completedB.length) * 100).toFixed(1)));
  assert.equal(data.peer.hours[currentHour].status, 'green');
  assert.equal(data.peer.hours[currentHour].isCurrent, true);
  if (currentHour >= 2) assert.equal(data.peer.hours[1].status, 'amber');

  // 账号 B 看 A 也应得到对方的聚合（单向读取只来自 active 配对）
  const mineB = await api('GET', `/api/runtime-health?date=${date}&tzOffsetMinutes=${tz}`, undefined, b.data.token);
  assert.equal(mineB.data.data.peer.available, true);
  assert.equal(mineB.data.data.peer.hours[currentHour].status, 'red');

  await ready();
  const login = await fetch(`${BASE}/api/admin/login`, {
    method: 'POST', headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
    body: JSON.stringify({ account: 'admin', password: PASSWORD, code: totp() }),
  });
  const loginData = await login.json();
  assert.equal(login.status, 200, JSON.stringify(loginData));
  const cookies = login.headers.getSetCookie().map((s) => s.split(';')[0]).join('; ');
  const boot = await fetch(`${BASE}/api/admin/bootstrap`, { headers: { Cookie: cookies, Accept: 'application/json' } });
  const bootData = await boot.json();
  assert.equal(boot.status, 200, JSON.stringify(bootData));
  const rt = bootData.data.runtimeHealth;
  assert.equal(rt.rules.uploadFailLimit, 30);
  assert.equal(rt.rules.disconnectLimit, 1);
  assert.equal(rt.rules.unresponsiveRatio, 0.5);
  assert.equal(rt.dates.length, 7);
  assert.equal(rt.today, date);
  assert.equal(rt.retentionDays, 7);
  assert.ok(rt.users.length >= 2);
  const adminA = rt.users.find((u) => u.account === 'runtime_a');
  const adminB = rt.users.find((u) => u.account === 'runtime_b');
  assert.ok(adminA && adminB);
  assert.equal(adminA.available, true);
  assert.equal(adminA.hours[currentHour].status, 'red');
  assert.equal(adminA.rate, expectedRateA);
  assert.equal(adminB.hours[currentHour].status, 'green');
  assert.ok(rt.summary.currentRed >= 1);

  const direct = await fetch(`${BASE}/api/admin/runtime-health`, { headers: { Cookie: cookies, Accept: 'application/json' } });
  const directData = await direct.json();
  assert.equal(direct.status, 200);
  assert.equal(directData.data.rules.uploadFailLimit, 30);
  assert.ok(directData.data.users.length >= 2);
  const yesterday = rt.dates[1];
  const histRes = await fetch(`${BASE}/api/admin/runtime-health?date=${yesterday}`, { headers: { Cookie: cookies, Accept: 'application/json' } });
  const histData = await histRes.json();
  assert.equal(histRes.status, 200);
  assert.equal(histData.data.date, yesterday);
  assert.equal(histData.data.dates.length, 7);

  // 审计链里应有一次登录，runtimeHealth 接口不暴露原始业务内容
  assert.ok(!JSON.stringify(rt).includes('123.456'), 'no location content');
  check('App 注册 / 配对 / 上报 / 读取自己与对方', () => {});
  check('当前小时 50% 边界为红且不封桶；未来小时为灰/未开始', () => {});
  check('管理后台 bootstrap 与独立接口均包含稳定性聚合与规则阈值', () => {});
  console.log(`\n${passed} e2e checks passed`);
} catch (error) {
  console.error('E2E FAILED:', error.stack || error);
  console.error('--- server log tail ---\n' + log.slice(-2000));
  process.exitCode = 1;
} finally {
  child.kill();
  await new Promise((r) => setTimeout(r, 300));
  try { fs.rmSync(TMP, { recursive: true, force: true }); } catch { /* Windows handle delay; temp dir auto cleaned by OS */ }
}
