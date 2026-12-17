/**
 * 把 memos / trips / stays 从「全局 id 主键」迁移到「(user_id, id) 复合主键」。
 *
 * 为什么必须迁移：
 *   - 全局 id 主键下，两个用户只要撞出同一个 id，就必然有一方写不进去；
 *   - 加 `WHERE user_id = excluded.user_id` 只能挡住恶意覆盖，挡不住自然碰撞丢数据；
 *   - 复合主键后，同一个 id 在两个账号下是两行，互不影响。
 *
 * 迁移是原地重建表：ALTER RENAME → CREATE 新表 → INSERT SELECT → DROP 旧表 → 重建索引，
 * 整个过程在一个事务里；任何一步失败都 ROLLBACK，旧表保持原样。
 * 旧库的全局 id 本身唯一，所以复制到复合主键不会产生重复。
 *
 * 幂等：表已经带 `PRIMARY KEY (user_id, id)` 时直接跳过。
 */
interface TableSpec {
  name: string;
  columns: string;
  create: string;
  index: string;
  indexName: string;
}

const TABLES: TableSpec[] = [
  {
    name: 'memos',
    columns: 'id, user_id, title, content, kind, plan_date, done, pinned, updated_at, deleted',
    create: `
      CREATE TABLE memos (
        id TEXT NOT NULL,
        user_id TEXT NOT NULL,
        title TEXT NOT NULL DEFAULT '',
        content TEXT NOT NULL DEFAULT '',
        kind TEXT NOT NULL DEFAULT 'note',
        plan_date TEXT NOT NULL DEFAULT '',
        done INTEGER NOT NULL DEFAULT 0,
        pinned INTEGER NOT NULL DEFAULT 0,
        updated_at INTEGER NOT NULL,
        deleted INTEGER NOT NULL DEFAULT 0,
        PRIMARY KEY (user_id, id)
      )
    `,
    index: 'CREATE INDEX IF NOT EXISTS idx_memos_user_updated ON memos(user_id, updated_at DESC)',
    indexName: 'idx_memos_user_updated',
  },
  {
    name: 'trips',
    columns: 'id, user_id, start_ts, end_ts, distance_m, duration_ms, mode, polyline',
    create: `
      CREATE TABLE trips (
        id TEXT NOT NULL,
        user_id TEXT NOT NULL,
        start_ts INTEGER NOT NULL,
        end_ts INTEGER NOT NULL,
        distance_m REAL NOT NULL,
        duration_ms INTEGER NOT NULL,
        mode TEXT NOT NULL,
        polyline TEXT NOT NULL DEFAULT '',
        PRIMARY KEY (user_id, id)
      )
    `,
    index: 'CREATE INDEX IF NOT EXISTS idx_trips_user_start ON trips(user_id, start_ts)',
    indexName: 'idx_trips_user_start',
  },
  {
    name: 'stays',
    columns: 'id, user_id, arrival_ts, departure_ts, lat, lon, radius_m, address',
    create: `
      CREATE TABLE stays (
        id TEXT NOT NULL,
        user_id TEXT NOT NULL,
        arrival_ts INTEGER NOT NULL,
        departure_ts INTEGER NOT NULL,
        lat REAL NOT NULL,
        lon REAL NOT NULL,
        radius_m REAL NOT NULL,
        address TEXT NOT NULL DEFAULT '',
        PRIMARY KEY (user_id, id)
      )
    `,
    index: 'CREATE INDEX IF NOT EXISTS idx_stays_user_arrival ON stays(user_id, arrival_ts)',
    indexName: 'idx_stays_user_arrival',
  },
];

const HAS_COMPOSITE = /PRIMARY\s+KEY\s*\(\s*user_id\s*,\s*id\s*\)/i;

export function migrateCompositeKeys(db: any): string[] {
  const migrated: string[] = [];
  for (const spec of TABLES) {
    const row = db
      .prepare("SELECT sql FROM sqlite_master WHERE type='table' AND name=?")
      .get(spec.name) as { sql?: string } | undefined;
    if (!row?.sql || HAS_COMPOSITE.test(row.sql)) continue;

    db.exec('BEGIN');
    try {
      db.exec(`ALTER TABLE ${spec.name} RENAME TO ${spec.name}_pk_old`);
      // 旧索引跟着旧表；同名索引不先删，新表就建不出来
      db.exec(`DROP INDEX IF EXISTS ${spec.indexName}`);
      db.exec(spec.create);
      db.exec(`INSERT INTO ${spec.name} (${spec.columns}) SELECT ${spec.columns} FROM ${spec.name}_pk_old`);
      db.exec(`DROP TABLE ${spec.name}_pk_old`);
      db.exec(spec.index);
      db.exec('COMMIT');
      migrated.push(spec.name);
    } catch (e) {
      db.exec('ROLLBACK');
      throw e;
    }
  }
  return migrated;
}
