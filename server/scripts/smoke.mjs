/**
 * 端到端冒烟测试：
 * 1) 注册两个用户
 * 2) A 生成配对码，B 兑换
 * 3) 双方授权 location/device/usage/calls
 * 4) A 上传位置/足迹/设备/使用/通话
 * 5) B 读取并校验
 * 6) 未配对的 C 读取 A 的数据应被 403 拒绝
 */

const BASE = process.env.BASE_URL || 'http://127.0.0.1:8787';

async function call(path, { method = 'GET', token, body } = {}) {
  const res = await fetch(BASE + path, {
    method,
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const json = await res.json().catch(() => ({}));
  return { status: res.status, json };
}

async function ok(path, opts) {
  const r = await call(path, opts);
  if (r.status >= 400) {
    throw new Error(`${opts?.method || 'GET'} ${path} -> ${r.status} ${JSON.stringify(r.json)}`);
  }
  return r.json;
}

function assert(cond, msg) {
  if (!cond) throw new Error(`断言失败: ${msg}`);
}

const stamp = Date.now();
const today = new Date().toISOString().slice(0, 10);
const now = Date.now();

console.log('1. 注册用户');
const a = await ok('/api/auth/register', {
  method: 'POST',
  body: { account: `guardian_${stamp}@test.local`, password: 'secret123', name: '守护方' },
});
const b = await ok('/api/auth/register', {
  method: 'POST',
  body: { account: `ward_${stamp}@test.local`, password: 'secret123', name: '被守护方' },
});
const c = await ok('/api/auth/register', {
  method: 'POST',
  body: { account: `stranger_${stamp}@test.local`, password: 'secret123', name: '路人' },
});
assert(a.user.id && b.user.id && c.user.id, '注册返回 userId');

console.log('2. 配对');
const codeRes = await ok('/api/pairs/code', { method: 'POST', token: a.token });
assert(/^\d{6}$/.test(codeRes.code), '配对码为 6 位数字');
const redeem = await ok('/api/pairs/redeem', { method: 'POST', token: b.token, body: { code: codeRes.code } });
const pairId = redeem.pair.id;
assert(pairId, '配对成功返回 pairId');

console.log('3. 双方授权');
const scopes = { location: true, device: true, usage: true, calls: true };
await ok(`/api/pairs/${pairId}/consent`, { method: 'POST', token: a.token, body: { scopes } });
await ok(`/api/pairs/${pairId}/consent`, { method: 'POST', token: b.token, body: { scopes } });
const pairs = await ok('/api/pairs', { token: b.token });
assert(pairs.pairs.length === 1, 'B 能看到 1 个配对');
assert(pairs.pairs[0].partner.id === a.user.id, 'B 的 partner 是 A');
assert(pairs.pairs[0].partnerConsent.location === true, 'A 的位置授权已生效');

console.log('4. A 上传数据');
await ok('/api/locations/batch', {
  method: 'POST',
  token: a.token,
  body: {
    points: [
      { id: `p1_${stamp}`, ts: now - 60_000, lat: 31.2304, lon: 121.4737, accuracy: 12, speed: 1.4, bearing: 90, provider: 'gps' },
      { id: `p2_${stamp}`, ts: now - 30_000, lat: 31.2309, lon: 121.4742, accuracy: 10, speed: 1.6, bearing: 92, provider: 'gps' },
      { id: `p3_${stamp}`, ts: now, lat: 31.2314, lon: 121.4748, accuracy: 8, speed: 1.5, bearing: 95, provider: 'gps' },
    ],
    trips: [
      {
        id: `trip_${stamp}`,
        startTs: now - 60_000,
        endTs: now,
        distanceM: 120.5,
        durationMs: 60_000,
        mode: 'walking',
        polyline: '31.2304,121.4737;31.2309,121.4742;31.2314,121.4748',
      },
    ],
    stays: [
      {
        id: `stay_${stamp}`,
        arrivalTs: now - 3_600_000,
        departureTs: now - 1_800_000,
        lat: 31.2304,
        lon: 121.4737,
        radiusM: 35,
        address: '测试地点',
      },
    ],
  },
});

await ok('/api/device/status', {
  method: 'POST',
  token: a.token,
  body: {
    battery: 76,
    charging: true,
    network: 'WiFi',
    dataTodayBytes: 12345678,
    dataMonthBytes: 987654321,
    storageFreeBytes: 42 * 1024 * 1024 * 1024,
  },
});

await ok('/api/usage/daily', {
  method: 'POST',
  token: a.token,
  body: {
    date: today,
    unlockCount: 42,
    screenOnMs: 3 * 3600_000,
    apps: [
      { package: 'com.ss.android.ugc.aweme', appName: '抖音', totalMs: 42 * 60_000 },
      { package: 'tv.danmaku.bili', appName: '哔哩哔哩', totalMs: 18 * 60_000 },
    ],
  },
});

await ok('/api/calls/daily', {
  method: 'POST',
  token: a.token,
  body: { date: today, incoming: 3, outgoing: 2, missed: 1, totalDurationMs: 15 * 60_000 },
});

console.log('5. B 读取 A 的数据');
const latest = await ok(`/api/locations/latest?userId=${a.user.id}`, { token: b.token });
assert(latest.point && latest.point.lat === 31.2314, '最新位置正确');
const history = await ok(`/api/locations/history?userId=${a.user.id}&start=${now - 3600_000}&end=${now + 1000}`, { token: b.token });
assert(history.points.length === 3, '历史轨迹 3 个点');
const trips = await ok(`/api/trips?userId=${a.user.id}&start=${now - 3600_000}&end=${now + 1000}`, { token: b.token });
assert(trips.trips.length === 1 && trips.trips[0].mode === 'walking', '足迹交通方式正确');
assert(trips.stays.length === 1 && trips.stays[0].address === '测试地点', '停留点正确');
const device = await ok(`/api/device/status?userId=${a.user.id}`, { token: b.token });
assert(device.status.battery === 76 && device.status.charging === true, '设备状态正确');
const usage = await ok(`/api/usage/daily?userId=${a.user.id}&start=${today}&end=${today}`, { token: b.token });
assert(usage.days.length === 1 && usage.days[0].unlockCount === 42, '解锁次数正确');
assert(usage.days[0].apps[0].appName === '抖音' && usage.days[0].apps[0].totalMs === 42 * 60_000, '分应用时长正确');
const calls = await ok(`/api/calls/daily?userId=${a.user.id}&start=${today}&end=${today}`, { token: b.token });
assert(calls.days[0].incoming === 3 && calls.days[0].totalDurationMs === 15 * 60_000, '通话统计正确');
const overview = await ok(`/api/reports/overview?userId=${a.user.id}&date=${today}`, { token: b.token });
assert(overview.permissions.usage === true, 'overview 权限位正确');
assert(overview.usage.apps.length === 2, 'overview 应用数正确');

console.log('6. 越权拦截');
const strangerLatest = await call(`/api/locations/latest?userId=${a.user.id}`, { token: c.token });
assert(strangerLatest.status === 403, `未配对用户应 403，实际 ${strangerLatest.status}`);
const strangerUsage = await call(`/api/usage/daily?userId=${a.user.id}&start=${today}&end=${today}`, { token: c.token });
assert(strangerUsage.status === 403, `未授权使用报告应 403，实际 ${strangerUsage.status}`);

console.log('7. 解绑后拦截');
await ok(`/api/pairs/${pairId}`, { method: 'DELETE', token: b.token });
const afterRevoke = await call(`/api/locations/latest?userId=${a.user.id}`, { token: b.token });
assert(afterRevoke.status === 403, `解绑后应 403，实际 ${afterRevoke.status}`);

console.log('\n✅ SMOKE PASS');
console.log(`   guardian=${a.user.id}`);
console.log(`   ward=${b.user.id}`);
console.log(`   pair=${pairId}`);
