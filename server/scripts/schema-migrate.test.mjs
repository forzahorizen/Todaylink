/**
 * 复合主键迁移回归：旧「全局 id 主键」表 → 新「(user_id, id)」表，数据不丢、可重复执行。
 *
 * 跑法：
 *   cd server
 *   node node_modules/typescript/bin/tsc -p tsconfig.json
 *   node scripts/schema-migrate.test.mjs
 */
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { DatabaseSync } from 'node:sqlite';

const require = createRequire(import.meta.url);
const here = path.dirname(fileURLToPath(import.meta.url));
const { migrateCompositeKeys } = require(path.resolve(here, '..', 'dist', 'schemaMigrate.js'));

const db = new DatabaseSync(':memory:');
db.exec(`
  CREATE TABLE memos (
    id TEXT PRIMARY KEY, user_id TEXT NOT NULL, title TEXT NOT NULL DEFAULT '',
    content TEXT NOT NULL DEFAULT '', kind TEXT NOT NULL DEFAULT 'note',
    plan_date TEXT NOT NULL DEFAULT '', done INTEGER NOT NULL DEFAULT 0,
    pinned INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0
  );
  CREATE INDEX idx_memos_user_updated ON memos(user_id, updated_at DESC);
  CREATE TABLE trips (
    id TEXT PRIMARY KEY, user_id TEXT NOT NULL, start_ts INTEGER NOT NULL,
    end_ts INTEGER NOT NULL, distance_m REAL NOT NULL, duration_ms INTEGER NOT NULL,
    mode TEXT NOT NULL, polyline TEXT NOT NULL DEFAULT ''
  );
  CREATE INDEX idx_trips_user_start ON trips(user_id, start_ts);
  CREATE TABLE stays (
    id TEXT PRIMARY KEY, user_id TEXT NOT NULL, arrival_ts INTEGER NOT NULL,
    departure_ts INTEGER NOT NULL, lat REAL NOT NULL, lon REAL NOT NULL,
    radius_m REAL NOT NULL, address TEXT NOT NULL DEFAULT ''
  );
  CREATE INDEX idx_stays_user_arrival ON stays(user_id, arrival_ts);
`);

const A = 'user-a';
db.prepare('INSERT INTO memos (id,user_id,title,updated_at) VALUES (?,?,?,?)').run('m1', A, '标题', 1000);
db.prepare('INSERT INTO trips (id,user_id,start_ts,end_ts,distance_m,duration_ms,mode) VALUES (?,?,?,?,?,?,?)')
  .run('t1', A, 1000, 2000, 123.4, 1000, 'walking');
db.prepare('INSERT INTO stays (id,user_id,arrival_ts,departure_ts,lat,lon,radius_m) VALUES (?,?,?,?,?,?,?)')
  .run('s1', A, 1000, 2000, 30.0, 110.0, 20);

const migrated = migrateCompositeKeys(db);
assert.deepEqual(migrated, ['memos', 'trips', 'stays']);

for (const t of ['memos', 'trips', 'stays']) {
  const sql = db.prepare("SELECT sql FROM sqlite_master WHERE type='table' AND name=?").get(t).sql;
  assert.match(sql, /PRIMARY\s+KEY\s*\(\s*user_id\s*,\s*id\s*\)/i, `${t} 未迁移成复合主键`);
  const idx = db.prepare("SELECT name FROM sqlite_master WHERE type='index' AND tbl_name=?").all(t);
  assert.ok(idx.length >= 1, `${t} 索引丢失`);
}

assert.equal(db.prepare('SELECT title FROM memos WHERE id=? AND user_id=?').get('m1', A).title, '标题');
assert.equal(db.prepare('SELECT distance_m FROM trips WHERE id=? AND user_id=?').get('t1', A).distance_m, 123.4);
assert.equal(db.prepare('SELECT radius_m FROM stays WHERE id=? AND user_id=?').get('s1', A).radius_m, 20);

// 复合主键后，另一个账号可以用同一个 id 各存一行
db.prepare('INSERT INTO memos (id,user_id,title,updated_at) VALUES (?,?,?,?)').run('m1', 'user-b', 'B', 2000);
db.prepare('INSERT INTO trips (id,user_id,start_ts,end_ts,distance_m,duration_ms,mode) VALUES (?,?,?,?,?,?,?)')
  .run('t1', 'user-b', 1000, 2000, 999, 1000, 'walking');
assert.equal(db.prepare('SELECT COUNT(*) c FROM memos WHERE id=?').get('m1').c, 2);
assert.equal(db.prepare('SELECT COUNT(*) c FROM trips WHERE id=?').get('t1').c, 2);

// 幂等：再跑一次什么都不做
assert.deepEqual(migrateCompositeKeys(db), []);

console.log('6/6 passed (migration + data + composite + idempotent)');
