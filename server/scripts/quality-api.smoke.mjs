/**
 * /api/locations/quality 端到端冒烟（本地临时库 + 合成授权测试数据，不碰线上）
 *
 * 跑法：
 *   cd server
 *   TMP=$(mktemp -d)
 *   PORT=18791 HTTP_BIND_HOST=127.0.0.1 DB_PATH="$TMP/todaylink.db" node dist/index.js &
 *   BASE_URL=http://127.0.0.1:18791 node scripts/quality-api.smoke.mjs
 *
 * 验证：新接口可用、空窗有原因、坏点留痕、老接口结构未变、越权仍被拦。
 */
const BASE = process.env.BASE_URL || 'http://127.0.0.1:18791';

async function call(path, { method = 'GET', token, body } = {}) {
  const res = await fetch(BASE + path, {
    method,
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  return { status: res.status, json: await res.json().catch(() => ({})) };
}
const assert = (cond, msg) => { if (!cond) throw new Error(`断言失败: ${msg}`); };
const stamp = Date.now();
const t0 = stamp - 20 * 60_000;

const a = (await call('/api/auth/register', {
  method: 'POST',
  body: { account: `quality_a_${stamp}@test.local`, password: 'secret123', name: '质量测试A' },
})).json;
const c = (await call('/api/auth/register', {
  method: 'POST',
  body: { account: `quality_c_${stamp}@test.local`, password: 'secret123', name: '路人C' },
})).json;
assert(a.token && a.user?.id && c.token, '注册返回 token / userId');

// 合成点：1 个好点 → 1 个精度 260m 的坏点 → 6 分钟空窗 → 2 个驻留点
const P = (ts, lat, lon, accuracy, id) => ({ id, ts, lat, lon, accuracy, speed: 0, bearing: 0, provider: 'gps', steps: 0, moving: false });
const points = [
  P(t0, 30.0, 110.0, 8, 'q1'),
  P(t0 + 20_000, 30.0, 110.00001, 260, 'q2'),
  P(t0 + 400_000, 30.00001, 110.00001, 12, 'q3'),
  P(t0 + 420_000, 30.00001, 110.00001, 12, 'q4'),
];
const up = await call('/api/locations/batch', { method: 'POST', token: a.token, body: { points } });
assert(up.status === 200 && up.json.ok, `批量上传失败 ${up.status} ${JSON.stringify(up.json)}`);

const qs = `userId=${a.user.id}&start=${t0 - 60_000}&end=${t0 + 700_000}`;
const q = await call(`/api/locations/quality?${qs}`, { token: a.token });
assert(q.status === 200 && q.json.ok, `质量接口失败 ${q.status} ${JSON.stringify(q.json)}`);
const r = q.json;
assert(r.rulesHash && r.ruleVersion, '返回规则版本与 rulesHash（可回溯）');
assert(Array.isArray(r.raw) && r.raw.length === points.length, '原始点全量返回，不静默删除');
assert(Array.isArray(r.gaps) && r.gaps.length >= 1, '至少识别出一段空窗');
assert(r.gaps.every((g) => g.reason && g.reasonLabel), '每段空窗都有原因与中文标签，不留空白');
assert(r.decisions.some((d) => d.reasons.includes('ACCURACY_DROP')), '精度超阈的点有显式处置原因');
assert(r.audit.some((x) => x.ruleId === 'accuracy'), '审计里有精度规则命中记录');
assert(typeof r.summary.coverageRatio === 'number', '返回覆盖率统计');
assert(r.activityEvidence && 'hasLivenessSeries' in r.activityEvidence, '返回活动证据可用性说明');

// 老接口结构不能变：history 仍只有 points 数组
const hist = await call(`/api/locations/history?${qs}`, { token: a.token });
assert(hist.status === 200 && Array.isArray(hist.json.points), '老 history 接口仍可用');
assert(!('gaps' in hist.json) && !('decisions' in hist.json), '老 history 响应结构未被污染');

const brief = await call(`/api/locations/quality?${qs}&brief=1`, { token: a.token });
assert(brief.status === 200 && !('raw' in brief.json), 'brief=1 裁掉原始点');

const denied = await call(`/api/locations/quality?${qs}`, { token: c.token });
assert(denied.status === 403, '未配对用户读取质量视图仍被 403 拦截');

const noParam = await call('/api/locations/quality', { token: a.token });
assert(noParam.status === 400, '缺 userId 返回 400');

console.log('QUALITY-API SMOKE PASS');
console.log(`  raw=${r.raw.length} clean=${r.cleanPoints.length} gaps=${r.gaps.length} ` +
  `dropped=${r.summary.dropped} coverage=${(r.summary.coverageRatio * 100).toFixed(1)}% ` +
  `rulesHash=${r.rulesHash}`);
console.log(`  gapReasons=${r.gaps.map((g) => g.reason).join(',')}`);
