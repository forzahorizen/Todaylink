/**
 * 复合主键回归：同一个 id 在两个账号下必须各存一行，互不覆盖。
 *
 * 跑法：
 *   cd server
 *   node node_modules/typescript/bin/tsc -p tsconfig.json
 *   node scripts/idor-guard.test.mjs
 *
 * 用 node:sqlite 内存库，验证 upserts.ts 里实际部署的 SQL 与 (user_id, id) 主键配合。
 */
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { DatabaseSync } from 'node:sqlite';

const require = createRequire(import.meta.url);
const here = path.dirname(fileURLToPath(import.meta.url));
const { MEMO_UPSERT_SQL, TRIP_UPSERT_SQL, STAY_UPSERT_SQL } = require(
  path.resolve(here, '..', 'dist', 'upserts.js'),
);

const db = new DatabaseSync(':memory:');
db.exec(`
  CREATE TABLE memos (
    id TEXT NOT NULL, user_id TEXT NOT NULL, title TEXT NOT NULL DEFAULT '',
    content TEXT NOT NULL DEFAULT '', kind TEXT NOT NULL DEFAULT 'note',
    plan_date TEXT NOT NULL DEFAULT '', done INTEGER NOT NULL DEFAULT 0,
    pinned INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (user_id, id)
  );
  CREATE TABLE trips (
    id TEXT NOT NULL, user_id TEXT NOT NULL, start_ts INTEGER NOT NULL,
    end_ts INTEGER NOT NULL, distance_m REAL NOT NULL, duration_ms INTEGER NOT NULL,
    mode TEXT NOT NULL, polyline TEXT NOT NULL DEFAULT '',
    PRIMARY KEY (user_id, id)
  );
  CREATE TABLE stays (
    id TEXT NOT NULL, user_id TEXT NOT NULL, arrival_ts INTEGER NOT NULL,
    departure_ts INTEGER NOT NULL, lat REAL NOT NULL, lon REAL NOT NULL,
    radius_m REAL NOT NULL, address TEXT NOT NULL DEFAULT '',
    PRIMARY KEY (user_id, id)
  );
`);

const A = 'user-a';
const B = 'user-b';
let passed = 0;
const cases = [];
function test(name, fn) { cases.push([name, fn]); }

const memo = db.prepare(MEMO_UPSERT_SQL);
const trip = db.prepare(TRIP_UPSERT_SQL);
const stay = db.prepare(STAY_UPSERT_SQL);
const memoRun = (id, user, title, updatedAt) => memo.run(id, user, title, '', 'note', '', 0, 0, updatedAt, 0);
const tripRun = (id, user, distance) => trip.run(id, user, 1000, 2000, distance, 1000, 'walking', '');
const stayRun = (id, user, radius) => stay.run(id, user, 1000, 2000, 30.0, 110.0, radius, '');
const byUser = (table, id, user) =>
  db.prepare(`SELECT * FROM ${table} WHERE id=? AND user_id=?`).get(id, user);

/* ---------- 1. memos ---------- */

test('memos：同 id 两个账号各存一行，A 不被覆盖', () => {
  memoRun('m1', A, 'A 的标题', 1000);
  const r = memoRun('m1', B, 'B 的标题', 9999);
  assert.equal(Number(r.changes), 1);
  assert.equal(byUser('memos', 'm1', A).title, 'A 的标题');
  assert.equal(byUser('memos', 'm1', B).title, 'B 的标题');
  assert.equal(db.prepare('SELECT COUNT(*) c FROM memos WHERE id=?').get('m1').c, 2);
});

test('memos：同用户较新的更新仍然生效，且不影响对方', () => {
  const r = memoRun('m1', A, 'A 的新标题', 2000);
  assert.equal(Number(r.changes), 1);
  assert.equal(byUser('memos', 'm1', A).title, 'A 的新标题');
  assert.equal(byUser('memos', 'm1', B).title, 'B 的标题');
});

/* ---------- 2. trips ---------- */

test('trips：同 id 两个账号各存一行，A 的行程不变', () => {
  tripRun('t1', A, 100);
  const r = tripRun('t1', B, 999);
  assert.equal(Number(r.changes), 1);
  assert.equal(byUser('trips', 't1', A).distance_m, 100);
  assert.equal(byUser('trips', 't1', B).distance_m, 999);
});

test('trips：同用户重算同一个 id 仍然更新', () => {
  const r = tripRun('t1', A, 250);
  assert.equal(Number(r.changes), 1);
  assert.equal(byUser('trips', 't1', A).distance_m, 250);
  assert.equal(byUser('trips', 't1', B).distance_m, 999);
});

/* ---------- 3. stays ---------- */

test('stays：同 id 两个账号各存一行，A 的停留不变', () => {
  stayRun('s1', A, 15);
  const r = stayRun('s1', B, 999);
  assert.equal(Number(r.changes), 1);
  assert.equal(byUser('stays', 's1', A).radius_m, 15);
  assert.equal(byUser('stays', 's1', B).radius_m, 999);
});

test('stays：同用户重算同一个 id 仍然更新', () => {
  const r = stayRun('s1', A, 25);
  assert.equal(Number(r.changes), 1);
  assert.equal(byUser('stays', 's1', A).radius_m, 25);
  assert.equal(byUser('stays', 's1', B).radius_m, 999);
});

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
