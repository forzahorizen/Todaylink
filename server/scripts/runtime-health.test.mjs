#!/usr/bin/env node
/**
 * 后台运行稳定性：规则边界 + 小时桶落库/读取 + 管理后台汇总。
 * 先 npm run build，再 node scripts/runtime-health.test.mjs；使用临时 DB，不碰 data/。
 */
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const SERVER = path.resolve(HERE, '..');
const TMP = fs.mkdtempSync(path.join(os.tmpdir(), 'tl-runtime-health-'));
process.env.DB_PATH = path.join(TMP, 'runtime.db');
process.env.DATA_KEY = Buffer.alloc(32, 7).toString('base64');
process.env.JWT_SECRET = 'runtime-health-test-secret-'.repeat(3);

const { judgeRuntimeHour, summarizeRuntime, RUNTIME_RULES } = await import('../dist/runtimeRules.js');
const { db } = await import('../dist/db.js');
const runtime = await import('../dist/runtimehealth.js');

let passed = 0;
function check(name, fn) {
  fn();
  passed += 1;
  console.log(`  ok  ${name}`);
}

function hour(overrides = {}) {
  return {
    disconnectCount: 0,
    uploadAttempts: 0,
    uploadFailed: 0,
    unresponsiveSec: 0,
    observedSec: 3600,
    finalized: true,
    ...overrides,
  };
}

check('规则阈值是 1 次断开 / 30 次失败 / 50% 未响应', () => {
  assert.equal(RUNTIME_RULES.disconnectLimit, 1);
  assert.equal(RUNTIME_RULES.uploadFailLimit, 30);
  assert.equal(RUNTIME_RULES.unresponsiveRatio, 0.5);
});

check('全零绿色；失败 29 琥珀、30 红', () => {
  assert.equal(judgeRuntimeHour(hour()).status, 'green');
  assert.equal(judgeRuntimeHour(hour({ uploadAttempts: 48, uploadFailed: 29 })).status, 'amber');
  assert.equal(judgeRuntimeHour(hour({ uploadAttempts: 48, uploadFailed: 30 })).status, 'red');
  assert.equal(judgeRuntimeHour(hour({ uploadAttempts: 48, uploadFailed: 30 })).triggers.upload, true);
});

check('一次明确断开即红，即便时长与失败数都很小', () => {
  const r = judgeRuntimeHour(hour({ disconnectCount: 1, unresponsiveSec: 60, uploadFailed: 1 }));
  assert.equal(r.status, 'red');
  assert.equal(r.triggers.disconnect, true);
  assert.equal(r.triggers.unresponsive, false);
  assert.equal(r.triggers.upload, false);
});

check('未响应 29:59 琥珀，30:00 红（边界取等号）', () => {
  assert.equal(judgeRuntimeHour(hour({ unresponsiveSec: 29 * 60 + 59 })).status, 'amber');
  assert.equal(judgeRuntimeHour(hour({ unresponsiveSec: 30 * 60 })).status, 'red');
});

check('进行中小时按已观测时长比例：18:29 琥珀，18:30 红', () => {
  const before = judgeRuntimeHour(hour({ observedSec: 37 * 60, unresponsiveSec: 18 * 60 + 29 }));
  const exact = judgeRuntimeHour(hour({ observedSec: 37 * 60, unresponsiveSec: 18 * 60 + 30 }));
  assert.equal(before.status, 'amber');
  assert.equal(exact.status, 'red');
  assert.equal(exact.ratio, 0.5);
});

check('稳定率只算已结束小时，当前/未来/未结束不进分母', () => {
  const s = summarizeRuntime([
    { status: 'green', finalized: true },
    { status: 'amber', finalized: true },
    { status: 'red', finalized: true },
    { status: 'red', finalized: false },
    { status: 'future', finalized: false },
    { status: 'gray', finalized: true },
  ]);
  assert.deepEqual(s, { greenHours: 1, amberHours: 1, redHours: 1, completedHours: 3, rate: 33.3 });
  assert.equal(summarizeRuntime([]).rate, null);
});

/* 插入最小账号 / 设备 / 配对数据，直接验证聚合函数 */
const now = Date.UTC(2026, 11, 19, 6, 37, 0); // 北京时间 14:37
const tz = 480;
db.prepare("INSERT INTO users (id, account, password_hash, name, created_at) VALUES ('u1','acc1','x','我',1)").run();
db.prepare("INSERT INTO users (id, account, password_hash, name, created_at) VALUES ('u2','acc2','x','对方',1)").run();
db.prepare("INSERT INTO users (id, account, password_hash, name, created_at) VALUES ('u3','acc3','x','未配对',1)").run();
db.prepare(`
  INSERT INTO device_sessions (id, user_id, device_id, device_name, platform, role, status, created_at, last_seen_at, share_location, client_version)
  VALUES ('s1','u1','dev1','我的手机','android','owner','active',1,?,0,'v-test')
`).run(now);
db.prepare(`
  INSERT INTO device_sessions (id, user_id, device_id, device_name, platform, role, status, created_at, last_seen_at, share_location, client_version)
  VALUES ('s2','u2','dev2','对方手机','android','owner','active',1,?,0,'v-test')
`).run(now);
db.prepare(`
  INSERT INTO device_sessions (id, user_id, device_id, device_name, platform, role, status, created_at, last_seen_at, share_location, client_version)
  VALUES ('s3','u3','dev3','第三台','android','owner','active',1,?,0,'v-test')
`).run(now);
db.prepare("INSERT INTO pairs (id, guardian_id, ward_id, status, created_at) VALUES ('p1','u1','u2','active',1)").run();

const date = '2026-12-19';
const buckets = [
  { date, hour: 0, ...hour({ uploadAttempts: 4 }), updatedAt: now },
  { date, hour: 1, ...hour({ uploadAttempts: 48, uploadFailed: 29 }), updatedAt: now },
  { date, hour: 2, ...hour({ disconnectCount: 1, unresponsiveSec: 1080, uploadFailed: 7 }), updatedAt: now },
  { date, hour: 3, ...hour({ uploadAttempts: 48, uploadFailed: 30 }), updatedAt: now },
  { date, hour: 4, ...hour({ unresponsiveSec: 29 * 60 }), updatedAt: now },
  { date, hour: 5, ...hour({ unresponsiveSec: 30 * 60 }), updatedAt: now },
  { date, hour: 14, ...hour({ observedSec: 37 * 60, unresponsiveSec: 18 * 60 + 30, updatedAt: now }) },
];

check('上报写入小时桶，当前小时强制不封桶', () => {
  const r = runtime.ingestRuntimeReport('u1', 'dev1', buckets, { tzOffsetMinutes: tz, platform: 'Android', appVersion: 'test-1' }, now);
  assert.equal(r.accepted, buckets.length);
  assert.equal(r.rejected, 0);
  const rows = db.prepare('SELECT * FROM runtime_health_hourly WHERE user_id=? AND device_id=? ORDER BY hour').all('u1', 'dev1');
  assert.equal(rows.length, buckets.length);
  const row14 = rows.find((x) => Number(x.hour) === 14);
  assert.equal(Number(row14.finalized), 0);
  assert.equal(Number(rows.find((x) => Number(x.hour) === 0).finalized), 1);
});

check('迟到的旧快照不会倒推累计值；更大的新值可以更新', () => {
  runtime.ingestRuntimeReport('u1', 'dev1', [
    { date, hour: 1, ...hour({ uploadAttempts: 10, uploadFailed: 2 }), updatedAt: now - 5000 },
    { date, hour: 2, ...hour({ disconnectCount: 2, unresponsiveSec: 1500, uploadFailed: 8 }), updatedAt: now + 10 },
  ], { tzOffsetMinutes: tz }, now + 10);
  const r1 = db.prepare('SELECT * FROM runtime_health_hourly WHERE user_id=? AND hour=1').get('u1');
  const r2 = db.prepare('SELECT * FROM runtime_health_hourly WHERE user_id=? AND hour=2').get('u1');
  assert.equal(Number(r1.upload_attempts), 48);
  assert.equal(Number(r1.upload_failed), 29);
  assert.equal(Number(r2.disconnect_count), 2);
  assert.equal(Number(r2.unresponsive_sec), 1500);
});

check('非法日期 / 小时 / 越界计数被拒绝或截断', () => {
  const r = runtime.ingestRuntimeReport('u1', 'dev1', [
    { date: 'bad', hour: 1 },
    { date, hour: 24 },
    { date, hour: 6, ...hour({ uploadAttempts: 3, uploadFailed: 999, unresponsiveSec: 99999, observedSec: 3600 }), updatedAt: now },
  ], { tzOffsetMinutes: tz }, now);
  assert.equal(r.accepted, 1);
  assert.equal(r.rejected, 2);
  const row = db.prepare('SELECT * FROM runtime_health_hourly WHERE user_id=? AND hour=6').get('u1');
  assert.equal(Number(row.upload_failed), 3);
  assert.equal(Number(row.unresponsive_sec), 3600);
});

check('App 端读取自己与配对对方，稳定率与当前状态正确', () => {
  runtime.ingestRuntimeReport('u2', 'dev2', [
    { date, hour: 0, ...hour({ uploadAttempts: 20 }), updatedAt: now },
    { date, hour: 1, ...hour({ uploadAttempts: 20, uploadFailed: 2 }), updatedAt: now },
    { date, hour: 14, ...hour({ observedSec: 37 * 60, unresponsiveSec: 0 }), updatedAt: now },
  ], { tzOffsetMinutes: tz }, now);
  const mine = runtime.userRuntimeOverview('u1', 'dev1', date, tz, now);
  assert.equal(mine.date, date);
  assert.equal(mine.self.available, true);
  assert.equal(mine.self.hours[14].status, 'red');
  assert.equal(mine.self.hours[14].isCurrent, true);
  assert.equal(mine.self.hours[14].finalized, false);
  assert.equal(mine.self.hours[15].status, 'future');
  assert.equal(mine.self.hours[13].status, 'gray');
  // 已结束 7 段：hour0 绿；hour1/4 琥珀；hour2/3/5/6 红（hour6 的截断用例被钳成整小时未响应）
  assert.equal(mine.self.rate, 14.3);
  assert.equal(mine.peer.available, true);
  assert.equal(mine.peer.hours[1].status, 'amber');
  assert.equal(mine.peer.hours[14].status, 'green');
  assert.equal(mine.peer.hours[14].isCurrent, true);
  assert.equal(mine.peer.rate, 50);
});

check('未配对账号的对方为空；没有上报的账号 available=false', () => {
  const other = runtime.userRuntimeOverview('u3', 'dev3', date, tz, now);
  assert.equal(other.peer, null);
  assert.equal(other.self.available, false);
  assert.ok(other.self.hours.every((h) => h.status === 'gray' || h.status === 'future'));
});

check('管理后台汇总包含全部未注销账号与规则阈值', () => {
  const admin = runtime.adminRuntimeOverview(now, date);
  assert.equal(admin.rules.uploadFailLimit, 30);
  assert.equal(admin.users.length, 3);
  const u1 = admin.users.find((u) => u.uid === 'u1');
  const u2 = admin.users.find((u) => u.uid === 'u2');
  assert.equal(u1.available, true);
  assert.equal(u2.available, true);
  assert.ok(u1.hours.length === 24);
  assert.equal(u2.hours[14].isCurrent, true);
  assert.ok(admin.summary.reported >= 2);
  assert.ok(admin.summary.devices >= 2);
  assert.equal(admin.summary.currentRed, 1); // u1 当前小时刚好 50%
});

check('对方设备失联后，服务端按最后有效信号补推未响应并标红当前小时', () => {
  // u2 最后一次健康上报与心跳都在 14:37（now），到 15:17 再无信号：
  // 14:43 之后算未响应 → 14 点累计 17 分钟（琥珀），15 点 17 分钟全部未响应（红，进行中）
  const later = now + 40 * 60_000;
  const o = runtime.userRuntimeOverview('u1', 'dev1', date, tz, later);
  assert.equal(o.peer.hours[14].status, 'amber');
  assert.equal(o.peer.hours[15].status, 'red');
  assert.equal(o.peer.hours[15].isCurrent, true);
  assert.equal(o.peer.hours[15].unresponsiveSec, 17 * 60);
  assert.equal(o.peer.hours[15].observedSec, 17 * 60);
  assert.equal(o.peer.hours[15].triggers.unresponsive, true);
});

db.close();
try { fs.rmSync(TMP, { recursive: true, force: true }); } catch { /* Windows 上句柄延迟释放也无妨，临时目录由系统清理 */ }
console.log(`\n${passed} checks passed`);
