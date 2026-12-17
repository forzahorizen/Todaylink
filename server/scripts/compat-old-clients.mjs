/**
 * 老软件兼容冒烟（1.0.16 发版前必跑，全本地、独立端口与数据库，不碰线上）。
 *
 * 模拟的是「线上跑着 1.0.14、用户手机装着 1.0.11~1.0.14」的真实升级路径：
 *  1) 用 1.0.16 起一个临时服务，按老客户端的请求格式灌一批数据；
 *  2) 把数据库改造成 1.0.14 的老结构（删掉本轮新增的列/表），再插一个 companion 会话；
 *  3) 重启服务，验证幂等迁移、老数据可见、老请求格式全部可用、
 *     共享设备被拒时返回非 2xx（老客户端因此保留本地未上传数据，不会静默丢轨迹）。
 *
 * 用法：cd server && node scripts/compat-old-clients.mjs
 */
import fs from 'node:fs';
import path from 'node:path';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import Database from 'better-sqlite3';
import jwt from 'jsonwebtoken';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const TMP = fs.mkdtempSync(path.join(ROOT, '.compat-tmp-'));
const DB_PATH = path.join(TMP, 'todaylink.db');
const PORT = 18792;
const SECRET = 'compat-local-only-secret-0123456789abcdef';
const BASE = `http://127.0.0.1:${PORT}`;
const STAMP = Date.now();

let child = null;
let checks = 0;
const failures = [];

function assert(cond, msg) {
  checks += 1;
  if (!cond) failures.push(msg);
  console.log(`${cond ? '✓' : '✗'} ${msg}`);
}

async function call(p, { method = 'GET', token, body } = {}) {
  const res = await fetch(BASE + p, {
    method,
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  return { status: res.status, json: await res.json().catch(() => ({})) };
}

async function waitHealth() {
  for (let i = 0; i < 40; i += 1) {
    try {
      const r = await fetch(`${BASE}/api/health`);
      if (r.ok) return;
    } catch { /* 还没起来 */ }
    await new Promise((r) => setTimeout(r, 250));
  }
  throw new Error('服务启动超时');
}

function start() {
  child = spawn(process.execPath, ['dist/index.js'], {
    cwd: ROOT,
    env: {
      ...process.env,
      PORT: String(PORT),
      HTTP_BIND_HOST: '127.0.0.1',
      DB_PATH,
      JWT_SECRET: SECRET,
      RETENTION_DAYS: '30',
      TLS_CERT: '',
      TLS_KEY: '',
    },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  let log = '';
  child.stdout.on('data', (d) => { log += d.toString(); });
  child.stderr.on('data', (d) => { log += d.toString(); });
  child.on('exit', (code) => { if (code && code !== 0) console.log('[server exit]', code, log.slice(-800)); });
  return waitHealth();
}

async function stop() {
  if (!child) return;
  const p = child;
  child = null;
  p.kill('SIGTERM');
  await new Promise((r) => { p.on('exit', r); setTimeout(r, 3000); });
}

const main = async () => {
  // ---------- 阶段 1：新服务 + 老客户端请求格式，灌老数据 ----------
  await start();
  const a = (await call('/api/auth/register', {
    method: 'POST',
    body: { account: `old_a_${STAMP}@test.local`, password: 'secret123', name: '老客户端A' },
  })).json;
  const b = (await call('/api/auth/register', {
    method: 'POST',
    body: { account: `old_b_${STAMP}@test.local`, password: 'secret123', name: '老客户端B' },
  })).json;
  assert(!!a.user?.id && !!b.user?.id, '注册可用');

  const code = (await call('/api/pairs/code', { method: 'POST', token: a.token })).json.code;
  const redeem = (await call('/api/pairs/redeem', {
    method: 'POST', token: b.token, body: { code },
  })).json;
  const pairId = redeem.pair?.id;
  const scopes = { location: true, device: true, usage: true, calls: true };
  await call(`/api/pairs/${pairId}/consent`, { method: 'POST', token: a.token, body: { scopes } });
  await call(`/api/pairs/${pairId}/consent`, { method: 'POST', token: b.token, body: { scopes } });

  // 老令牌：1.0.5 及更早签发的 JWT 没有 sid / role 字段
  const oldToken = jwt.sign({ sub: a.user.id }, SECRET, { expiresIn: '1h' });
  const now = Date.now();
  const up = await call('/api/locations/batch', {
    method: 'POST', token: oldToken,
    body: { points: [
      { id: `legacy_p1_${STAMP}`, ts: now - 120_000, lat: 31.2304, lon: 121.4737, accuracy: 12 },
      { id: `legacy_p2_${STAMP}`, ts: now - 60_000, lat: 31.2309, lon: 121.4742, accuracy: 10 },
    ] },
  });
  assert(up.status === 200 && up.json.accepted === 2, '老令牌上传定位点（无 deviceId）成功');

  await call('/api/device/status', {
    method: 'POST', token: oldToken,
    body: { battery: 66, charging: 0, network: 'wifi' }, // 老格式：无 ts、无蜂窝字段
  });
  await call('/api/messages', {
    method: 'POST', token: oldToken, body: { body: `老消息_${STAMP}` },
  });
  await stop();

  // ---------- 阶段 2：把库改造成 1.0.14 老结构 ----------
  const db = new Database(DB_PATH);
  db.pragma('journal_mode = WAL');
  const dropCol = (table, col) => {
    try { db.exec(`ALTER TABLE ${table} DROP COLUMN ${col}`); } catch (e) { /* 列不存在 */ }
  };
  db.exec('DROP INDEX IF EXISTS idx_points_user_dev_ts');
  dropCol('location_points', 'device_id');
  for (const c of [
    'cellular_active', 'cellular_operator', 'cellular_plmn', 'cellular_network_type',
    'cellular_signal_dbm', 'cellular_signal_level', 'cellular_roaming',
    'cellular_sim_state', 'cellular_sim_operator',
  ]) dropCol('device_status', c);
  dropCol('device_sessions', 'share_location');
  db.exec('DROP TABLE IF EXISTS device_display_locations');
  // 一台「老客户端」共享设备：它不认识主设备概念，会继续上传自己的定位
  db.prepare(`INSERT INTO device_sessions
    (id, user_id, device_id, device_name, platform, role, status, created_at, last_seen_at)
    VALUES (?,?,?,?,?,?,?,?,?)`).run(
    'compat_companion', a.user.id, 'legacy-shared-phone', '旧共享机', 'android',
    'companion', 'active', now - 1000, now,
  );
  db.close();

  // ---------- 阶段 3：升级到 1.0.16，验证迁移与兼容 ----------
  await start();
  const health = (await call('/api/health')).json;
  assert(health.version === '1.0.16', `health 版本 1.0.16（实际 ${health.version}）`);
  assert(health.proto === 1, 'PROTO 仍为 1：老客户端不会误报「版本不兼容」');
  assert(health.features?.primarySwitch === true && health.features?.ephemeralSync === true,
    'health 下发能力位（老客户端忽略未知字段）');

  const db2 = new Database(DB_PATH, { readonly: true });
  const cols = (t) => db2.prepare(`PRAGMA table_info(${t})`).all().map((r) => r.name);
  assert(cols('location_points').includes('device_id'), '老库迁移：location_points.device_id 已补');
  assert(cols('device_status').includes('cellular_operator'), '老库迁移：蜂窝 9 列已补');
  assert(cols('device_sessions').includes('share_location'), '老库迁移：share_location 已补');
  assert(!!db2.prepare("SELECT name FROM sqlite_master WHERE type='table' AND name='device_display_locations'").get(),
    '老库迁移：device_display_locations 已建');
  const legacyRows = db2.prepare('SELECT COUNT(*) c FROM location_points WHERE user_id=?').get(a.user.id).c;
  assert(legacyRows >= 2, '老定位点一条没丢');
  db2.close();

  // 老账号没有 owner 会话 → 不过滤；历史点仍要可见
  const latest1 = await call(`/api/locations/latest?userId=${a.user.id}`, { token: b.token });
  assert(latest1.status === 200 && latest1.json.point?.lat === 31.2309,
    '无 owner 会话时老定位点仍可见（兼容单设备时代）');

  // 共享设备上传：必须非 2xx，老客户端才会保留 uploaded=false 不丢数据
  const companionToken = jwt.sign({ sub: a.user.id, sid: 'compat_companion' }, SECRET, { expiresIn: '1h' });
  const rejected = await call('/api/locations/batch', {
    method: 'POST', token: companionToken,
    body: { points: [{ id: `comp_${STAMP}`, ts: now, lat: 1, lon: 1 }] },
  });
  assert(rejected.status === 409 && rejected.json.code === 'NOT_PRIMARY',
    '共享设备定位点返回 409（老客户端不会误标本机已上传）');
  const rejectedStay = await call('/api/stay-events', {
    method: 'POST', token: companionToken,
    body: { events: [{ id: `e_${STAMP}`, ts: now, kind: 'arrive', stayKey: 'k', lat: 1, lon: 1 }] },
  });
  assert(rejectedStay.status === 409 && rejectedStay.json.code === 'NOT_PRIMARY',
    '共享设备报备事件返回 409');

  // 老令牌补建 owner 会话（1.0.6+ 的老客户端会做这件事）
  const reg = await call('/api/devices/register', {
    method: 'POST', token: oldToken,
    body: { deviceId: 'legacy-main-phone', deviceName: '旧主机', platform: 'android' },
  });
  assert(reg.status === 200 && reg.json.ok === true, '老令牌可补建主设备会话');

  // owner 从无到有后，未归属的历史点不能被过滤掉
  const latest2 = await call(`/api/locations/latest?userId=${a.user.id}`, { token: b.token });
  assert(latest2.status === 200 && !!latest2.json.point,
    'owner 会话建立后历史点回落可见（不会定位空白）');

  // 共享设备「当前定位」：主设备恒不套这套逻辑，只有 companion 能开
  const dl = await call('/api/devices/compat_companion/location', { token: oldToken });
  assert(dl.status !== 404, '共享设备「当前定位」新路由已生效');
  const share = await call('/api/devices/compat_companion/location-share', {
    method: 'POST', token: oldToken, body: { enabled: true },
  });
  assert(share.status === 200 && share.json.ok === true, '共享定位展示开关接口可用');

  // 切换主设备：新主设备还没采到点，也不该让手机定位变 null
  const sw = await call('/api/devices/compat_companion/primary', { method: 'POST', token: oldToken, body: {} });
  assert(sw.status === 200 && sw.json.ok === true, '切换主设备接口可用');
  const latest3 = await call(`/api/locations/latest?userId=${a.user.id}`, { token: b.token });
  assert(latest3.status === 200 && !!latest3.json.point,
    '切换主设备后手机定位不空窗');
  const afterSwitch = await call('/api/devices', { token: oldToken });
  const promoted = afterSwitch.json.devices?.find((d) => d.id === 'compat_companion');
  assert(promoted?.role === 'owner' && promoted?.shareLocation === false,
    '升为主设备后自动关闭共享定位展示（主设备不加该栏）');

  // 老客户端的请求体：不带 ts / 蜂窝 / limit / ephemeral / deviceId
  const st = await call('/api/device/status', {
    method: 'POST', token: oldToken,
    body: { battery: 55, charging: 1, network: 'wifi' },
  });
  assert(st.status === 200 && st.json.ok === true, '老格式状态上报（无 ts / 无蜂窝）200');
  const msgs = await call('/api/messages?since=0', { token: oldToken });
  assert(msgs.status === 200 && msgs.json.ok === true, '老格式拉消息（不带 limit）200');
  const sync = await call('/api/messages/sync', {
    method: 'POST', token: oldToken,
    body: { messages: [{ id: `old_sync_${STAMP}`, body: '补发', ts: now, kind: '' }] },
  });
  assert(sync.status === 200 && sync.json.ok === true, '老格式批量补发（无 ephemeral）200');
  const stay = await call('/api/stay-events', {
    method: 'POST', token: oldToken,
    body: { events: [{ id: `old_stay_${STAMP}`, ts: now, kind: 'arrive', stayKey: 'k', lat: 1, lon: 1 }] },
  });
  assert(stay.status === 200 && stay.json.ok === true, '老格式到达报备 200');
  const dev = await call('/api/devices', { token: oldToken });
  assert(dev.status === 200 && Array.isArray(dev.json.devices), '设备列表含新字段不影响老客户端');

  await stop();
  fs.rmSync(TMP, { recursive: true, force: true });
  console.log(`\n结果：${checks - failures.length}/${checks} 通过`);
  if (failures.length) {
    console.log('失败项：\n - ' + failures.join('\n - '));
    process.exitCode = 1;
  }
};

try {
  await main();
} catch (e) {
  console.error('冒烟异常：', e);
  process.exitCode = 1;
} finally {
  await stop();
  try { fs.rmSync(TMP, { recursive: true, force: true }); } catch { /* ignore */ }
}
