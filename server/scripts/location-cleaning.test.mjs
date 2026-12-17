/**
 * 定位清洗/空窗标注引擎单测（合成授权测试数据，不访问线上、不读真实账号数据）
 *
 * 跑法：
 *   cd server
 *   ./node_modules/.bin/tsc -p tsconfig.json
 *   node scripts/location-cleaning.test.mjs
 *
 * 断言目标：不静默清洗、可回溯、原因不臆造、规则可配置、专项窗口可复现。
 */
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const here = path.dirname(fileURLToPath(import.meta.url));
const modPath = path.resolve(here, '..', 'dist', 'cleaning.js');
let cleaning;
try {
  cleaning = require(modPath);
} catch (e) {
  console.error('缺少编译产物 dist/cleaning.js，请先执行 tsc -p tsconfig.json');
  throw e;
}
const { cleanWindow, DEFAULT_RULES, loadRules, mergeRules, rulesHash } = cleaning;

let passed = 0;
const cases = [];
function test(name, fn) { cases.push([name, fn]); }

// 合成坐标（非真实账号位置）
const LAT = 30.0;
const LON = 110.0;
const T0 = 1794309600000; // 仅作时间基点
const pt = (ts, opts = {}) => ({
  id: `p_${ts}_${opts.tag || ''}`,
  ts, lat: LAT + (opts.lat || 0), lon: LON + (opts.lon || 0),
  accuracy: opts.accuracy ?? 10,
  provider: opts.provider ?? 'gps',
  steps: opts.steps ?? 5,
  moving: opts.moving ?? false,
  ...(opts.id ? { id: opts.id } : {}),
});
const win = (start, end) => ({ start, end });

test('排序：乱序输入按 ts 升序，原始输入不被改写', () => {
  const input = [pt(T0 + 20000), pt(T0), pt(T0 + 10000)];
  const r = cleanWindow({ points: input, window: win(T0, T0 + 60000) });
  assert.deepEqual(r.raw.map((p) => p.ts), [T0, T0 + 10000, T0 + 20000]);
  assert.equal(r.audit.some((a) => a.ruleId === 'sort'), true);
  assert.equal(input[0].ts, T0 + 20000, '不得原地排序输入');
});

test('去重：同 id 与近距离重复都留痕，保留精度更好的点', () => {
  const a = pt(T0, { accuracy: 50, id: 'dup' });
  const b = pt(T0 + 1000, { accuracy: 8, lat: 0.00001, id: 'dup2' });
  const c = pt(T0 + 2000, { accuracy: 80, id: 'dup' });
  const r = cleanWindow({ points: [a, b, c], window: win(T0, T0 + 60000) });
  assert.equal(r.raw.length, 3, '原始点一个都不能少');
  assert.equal(r.summary.dropped >= 2, true);
  assert.equal(r.summary.byReason.DUPLICATE_NEAR_POINT >= 1, true);
  assert.equal(r.summary.byReason.DUPLICATE_ID, 1);
  const kept = r.decisions.find((d) => d.decision === 'keep');
  assert.equal(kept && kept.id, 'dup2', '精度 8m 的点应胜出');
});

test('精度阈值：>drop 丢弃但 raw 保留；>warn 保留并标记；0/undefined 标缺失', () => {
  const r = cleanWindow({
    points: [
      pt(T0, { accuracy: 8 }),
      pt(T0 + 20000, { accuracy: 80 }),
      pt(T0 + 40000, { accuracy: 260 }),
      pt(T0 + 60000, { accuracy: 0 }),
    ],
    window: win(T0, T0 + 90000),
  });
  assert.equal(r.raw.length, 4, '不静默清洗：原始点全在');
  assert.equal(r.summary.byReason.ACCURACY_DROP, 1);
  assert.equal(r.summary.byReason.ACCURACY_WARN, 1);
  assert.equal(r.summary.byReason.MISSING_ACCURACY, 1);
  const dropped = r.decisions.find((d) => d.reasons.includes('ACCURACY_DROP'));
  assert.equal(dropped.decision, 'drop');
  assert.ok(r.audit.some((a) => a.ruleId === 'accuracy' && a.pointId === dropped.id));
});

test('异常跳变：速度/位移超阈丢弃；两端精度差时只标记不丢弃', () => {
  const jump = cleanWindow({
    points: [pt(T0), pt(T0 + 1000, { lon: 0.02 })], // ~1.9km / 1s
    window: win(T0, T0 + 30000),
  });
  assert.equal(jump.summary.byReason.IMPLAUSIBLE_JUMP, 1);
  assert.equal(jump.decisions[1].decision, 'drop');

  const uncertain = cleanWindow({
    points: [pt(T0, { accuracy: 150 }), pt(T0 + 1000, { lon: 0.02, accuracy: 150 })],
    window: win(T0, T0 + 30000),
  });
  assert.equal(uncertain.summary.byReason.UNCERTAIN_JUMP, 1);
  assert.equal(uncertain.decisions[1].decision, 'keep', '精度差时不误删真行程');
});

test('驻留合并：连续同坐标点合并为代表点，原始点与决策都保留', () => {
  const points = [];
  for (let i = 0; i < 6; i++) points.push(pt(T0 + i * 20000, { accuracy: 30 - i }));
  const r = cleanWindow({ points, window: win(T0, T0 + 120000) });
  assert.equal(r.raw.length, 6);
  assert.equal(r.cleanPoints.length, 1, '6 个驻留点合并成 1 个代表点');
  assert.equal(r.cleanPoints[0].quality.dwellCount, 6);
  assert.equal(r.cleanPoints[0].accuracy, 25, '代表点取精度最好的');
  assert.equal(r.summary.merged, 5);
  assert.ok(r.audit.some((a) => a.ruleId === 'dwell'));
});

test('驻留合并不得跨空窗：空窗两侧各保留一个代表点', () => {
  const points = [
    pt(T0), pt(T0 + 20000),
    pt(T0 + 400000), pt(T0 + 420000),
  ];
  const r = cleanWindow({
    points, window: win(T0, T0 + 500000),
    rules: { ...DEFAULT_RULES, dwellMinMs: 20000 },
  });
  assert.equal(r.cleanPoints.length, 2, '不能把隔了 6 分钟空窗的点合并成一次驻留');
  assert.ok(r.gaps.length >= 1, '空窗仍须标注');
});

test('缺失标记：provider/steps/moving 缺失显式标注，不被默认值伪装', () => {
  const p = pt(T0, { provider: '', steps: -1 });
  delete p.moving;
  const r = cleanWindow({ points: [p], window: win(T0, T0 + 30000) });
  const f = r.cleanPoints[0].quality.flags;
  assert.ok(f.includes('MISSING_PROVIDER'));
  assert.ok(f.includes('MISSING_STEPS'));
  assert.ok(f.includes('MISSING_MOVING'));
  assert.equal(r.cleanPoints[0].quality.sourceKind, 'unknown');
});

test('空窗原因：有状态上报 → LOCATION_GAP（不是 DEVICE_LOST）', () => {
  const r = cleanWindow({
    points: [pt(T0), pt(T0 + 400000)],
    window: win(T0, T0 + 500000),
    activity: [{ ts: T0 + 120000, kind: 'status' }, { ts: T0 + 240000, kind: 'status' }],
  });
  assert.equal(r.gaps.length, 1);
  assert.equal(r.gaps[0].reason, 'LOCATION_GAP');
  assert.equal(r.gaps[0].level, 'LOST');
  assert.equal(r.gaps[0].evidence.statusInside, 2);
});

test('空窗原因：有存活序列但窗口内全断 → DEVICE_LOST', () => {
  const r = cleanWindow({
    points: [pt(T0), pt(T0 + 400000)],
    window: win(T0, T0 + 500000),
    activity: [{ ts: T0 - 60000, kind: 'status' }],
  });
  assert.equal(r.gaps[0].reason, 'DEVICE_LOST');
});

test('空窗原因：只有 app_open 事件不算存活证据，标 UNKNOWN_NO_EVIDENCE + 推测', () => {
  const r = cleanWindow({
    points: [pt(T0), pt(T0 + 400000)],
    window: win(T0, T0 + 500000),
    activity: [
      { ts: T0 + 120000, kind: 'event', label: 'app_open' },
      { ts: T0 + 240000, kind: 'event', label: 'app_close' },
    ],
  });
  assert.equal(r.gaps[0].reason, 'UNKNOWN_NO_EVIDENCE');
  assert.ok(r.gaps[0].suspected && r.gaps[0].suspected.length > 0, '不能只留空白');
  assert.equal(r.gaps[0].evidence.eventInside, 2);
  assert.equal(r.gaps[0].evidence.statusInside, 0);
});

test('空窗原因：有点但全部被精度丢弃 → LOCATION_MISSING', () => {
  const r = cleanWindow({
    points: [pt(T0), pt(T0 + 200000, { accuracy: 260 }), pt(T0 + 400000)],
    window: win(T0, T0 + 500000),
  });
  const gap = r.gaps.find((g) => g.evidence.droppedPointsInside > 0);
  assert.ok(gap, '应生成含被丢弃点的空窗');
  assert.equal(gap.reason, 'LOCATION_MISSING');
});

test('空窗原因：窗口内零上报 → NO_REPORT；边沿空窗也不留白', () => {
  const empty = cleanWindow({ points: [], window: win(T0, T0 + 600000) });
  assert.equal(empty.gaps.length, 1);
  assert.equal(empty.gaps[0].reason, 'NO_REPORT');

  const edge = cleanWindow({
    points: [pt(T0 + 300000)],
    window: win(T0, T0 + 400000),
  });
  assert.ok(edge.gaps.some((g) => g.fromTs === T0), '窗口起点到首点的空窗必须标注');
});

test('可回溯：每条决策有 ruleIds，审计带规则参数，rulesHash 随规则变化', () => {
  const r = cleanWindow({
    points: [pt(T0, { accuracy: 80 }), pt(T0 + 20000, { accuracy: 260 })],
    window: win(T0, T0 + 60000),
  });
  assert.ok(r.decisions.every((d) => Array.isArray(d.ruleIds)));
  assert.ok(r.audit.every((a) => a.params && typeof a.params === 'object'));
  assert.equal(r.rulesHash, rulesHash(DEFAULT_RULES));
  assert.notEqual(r.rulesHash, rulesHash(mergeRules({ accuracyWarnM: 10 })));
  assert.equal(loadRules({ accuracyWarnM: 25, version: 'x' }).accuracyWarnM, 25);
  assert.equal(loadRules({ accuracyWarnM: -1 }).accuracyWarnM, DEFAULT_RULES.accuracyWarnM,
    '非法配置回落默认值');
});

test('专项复现：19:20—20:15 形态（4 段空窗 / 精度跳变 / 重复坐标 / 传感器全未知）', () => {
  const W = win(T0, T0 + 55 * 60000);
  const points = [pt(T0 + 6000, { accuracy: 3, steps: 0, moving: true })];
  // 4 段空窗：段内不填点；段与段之间填「同坐标、20 秒一跳」的驻留点（对应实测形态）
  const gaps = [
    [26000, 386000], [452000, 903000], [1056000, 1499000], [1766000, 2383000],
  ];
  const windowEnd = 54 * 60000 + 51000;
  let prevEnd = 6000;
  let seq = 0;
  const dwell = (t, acc) => pt(T0 + t, { accuracy: acc, steps: 0, tag: `d${seq++}` });
  for (const [a, b] of gaps) {
    for (let t = prevEnd + 20000; t < a; t += 20000) points.push(dwell(t, 37.2));
    points.push(pt(T0 + a, { accuracy: 34.6, steps: 0, tag: `a${seq}` }));
    points.push(pt(T0 + b, { accuracy: 48.4, steps: 0, tag: `b${seq}` }));
    prevEnd = b;
  }
  for (let t = prevEnd + 20000; t < windowEnd; t += 20000) points.push(dwell(t, 37.2));
  points.push(pt(T0 + windowEnd, { accuracy: 62.1, steps: 0, tag: 'last' }));

  const r = cleanWindow({ points, window: W, rules: { ...DEFAULT_RULES, gapWarnMs: 120000 } });
  assert.ok(r.gaps.length >= 4, `应识别到至少 4 段空窗，实际 ${r.gaps.length}`);
  assert.equal(r.summary.byReason.SENSOR_UNKNOWN_WINDOW, 1, '全窗无有效步数须显式标记');
  assert.ok(r.summary.coverageRatio < 0.6, '覆盖率应显著低于 100%');
  assert.ok(r.gaps.every((g) => g.reasonLabel && g.reason), '每段空窗都要有原因，不留空白');
  assert.ok(r.gaps.every((g) => g.evidence && typeof g.evidence.statusInside === 'number'));
  assert.equal(r.raw.length, points.length, '原始点全量可回溯');
  assert.ok(r.cleanPoints.length < r.raw.length, '驻留合并生效');
});

let failed = 0;
for (const [name, fn] of cases) {
  try {
    fn();
    passed++;
    console.log(`  PASS  ${name}`);
  } catch (e) {
    failed++;
    console.error(`  FAIL  ${name}\n        ${e.message}`);
  }
}
console.log(`\nLOCATION-CLEANING ${failed === 0 ? 'PASS' : 'FAIL'}  ${passed}/${cases.length}`);
process.exit(failed === 0 ? 0 : 1);
