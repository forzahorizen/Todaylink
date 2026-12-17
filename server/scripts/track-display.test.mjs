/**
 * 轨迹展示折叠单测（合成坐标，不读线上数据）
 *
 * 跑法：
 *   cd server
 *   node node_modules/typescript/bin/tsc -p tsconfig.json
 *   node scripts/track-display.test.mjs
 */
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const here = path.dirname(fileURLToPath(import.meta.url));
const mod = require(path.resolve(here, '..', 'dist', 'trackdisplay.js'));
const { simplifyTrackForDisplay, distanceMeters } = mod;

const LAT = 30.0;
const LON = 110.0;
const T0 = 1794309600000;

/** 以米为单位给经纬度加偏移（只用于合成测试） */
function at(metersNorth = 0, metersEast = 0) {
  return {
    lat: LAT + metersNorth / 110540,
    lon: LON + metersEast / (111320 * Math.cos((LAT * Math.PI) / 180)),
  };
}
function pt(ts, north, east, accuracy = 10) {
  const p = at(north, east);
  return { id: `p${ts}_${north}_${east}`, ts, lat: p.lat, lon: p.lon, accuracy };
}
function pathLen(points) {
  let total = 0;
  for (let i = 1; i < points.length; i += 1) total += distanceMeters(points[i - 1], points[i]);
  return total;
}

let passed = 0;
const cases = [];
function test(name, fn) { cases.push([name, fn]); }

/* ---------- 1. 原地漂移：半小时 60 个点，只留首尾 ---------- */

test('原地漂移 30 分钟 → 只剩首尾两点，路径 < 60m', () => {
  const points = [];
  for (let i = 0; i < 60; i += 1) {
    const angle = (i / 60) * Math.PI * 2;
    points.push(pt(T0 + i * 30_000, Math.sin(angle) * 20, Math.cos(angle) * 20));
  }
  const out = simplifyTrackForDisplay(points);
  assert.equal(out.length, 2, `期望 2 点，实际 ${out.length}`);
  assert.equal(out[0].ts, points[0].ts);
  assert.equal(out[1].ts, points[points.length - 1].ts);
  assert.ok(pathLen(out) < 60, `折叠后路径应 < 60m，实际 ${pathLen(out).toFixed(1)}m`);
});

/* ---------- 2. 真实步行：5 分钟 100m，不能被折叠 ---------- */

test('5 分钟走 100m → 点全保留', () => {
  const points = [];
  for (let i = 0; i < 11; i += 1) points.push(pt(T0 + i * 30_000, i * 10, 0, 8));
  const out = simplifyTrackForDisplay(points);
  assert.equal(out.length, points.length);
});

/* ---------- 3. 停留后又走：停留收缩，移动保留 ---------- */

test('停留 15 分钟后离开 → 停留只剩首尾，移动点保留', () => {
  const points = [];
  for (let i = 0; i < 30; i += 1) points.push(pt(T0 + i * 30_000, i % 2 === 0 ? 15 : -15, 0));
  const leave = T0 + 30 * 30_000;
  for (let i = 1; i <= 10; i += 1) points.push(pt(leave + i * 30_000, 120 + i * 30, 0));
  const out = simplifyTrackForDisplay(points);
  assert.equal(out.length, 2 + 10, `期望 12 点，实际 ${out.length}`);
  assert.equal(out[out.length - 1].ts, points[points.length - 1].ts);
});

/* ---------- 4. 长时间断报：不能把两段并成一段 ---------- */

test('中间断报 40 分钟 → 两段各自折叠，不合并', () => {
  const points = [];
  for (let i = 0; i < 24; i += 1) points.push(pt(T0 + i * 30_000, i % 2 ? 10 : -10, 0));
  const second = T0 + 24 * 30_000 + 40 * 60_000;
  for (let i = 0; i < 24; i += 1) points.push(pt(second + i * 30_000, i % 2 ? 10 : -10, 0));
  const out = simplifyTrackForDisplay(points);
  assert.equal(out.length, 4, `期望 4 点（两段各首尾），实际 ${out.length}`);
});

/* ---------- 5. 精度过差 / 非法坐标：不上图 ---------- */

test('精度 >200m 与非法坐标被丢弃', () => {
  const points = [
    pt(T0, 0, 0),
    pt(T0 + 30_000, 5, 0, 250),
    { id: 'bad', ts: T0 + 60_000, lat: 99, lon: 200, accuracy: 10 },
    pt(T0 + 90_000, 10, 0),
  ];
  const out = simplifyTrackForDisplay(points);
  assert.equal(out.length, 2);
  assert.ok(out.every((p) => p.accuracy !== 250 && p.lat <= 90));
});

/* ---------- 6. 乱序输入按时间还原；单点 / 空输入 ---------- */

test('乱序输入按时间排序，首尾正确', () => {
  const points = [pt(T0 + 60_000, 10, 0), pt(T0, 0, 0), pt(T0 + 30_000, 5, 0)];
  const out = simplifyTrackForDisplay(points);
  assert.equal(out[0].ts, T0);
  assert.equal(out[out.length - 1].ts, T0 + 60_000);
});

test('空输入 / 单点原样返回', () => {
  assert.deepEqual(simplifyTrackForDisplay([]), []);
  const one = [pt(T0, 0, 0)];
  assert.equal(simplifyTrackForDisplay(one).length, 1);
});

/* ---------- 7. 重复点：10 秒内 2 米内合并 ---------- */

test('静止重复点先合并，再折叠', () => {
  const points = [];
  for (let i = 0; i < 10; i += 1) points.push(pt(T0 + i * 5_000, 0, 0));
  const out = simplifyTrackForDisplay(points);
  assert.ok(out.length <= 2);
});

/* ---------- 跑 ---------- */

for (const [name, fn] of cases) {
  try {
    fn();
    passed += 1;
    console.log(`ok ${passed} - ${name}`);
  } catch (e) {
    console.error(`FAIL - ${name}`);
    console.error(e.message);
    process.exitCode = 1;
    break;
  }
}
if (!process.exitCode) console.log(`\n${passed}/${cases.length} passed`);
