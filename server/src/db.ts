import Database from 'better-sqlite3';
import fs from 'node:fs';
import path from 'node:path';
import { randomUUID } from 'node:crypto';
import { encField, hasDataKey } from './crypto';
import { migrateCompositeKeys } from './schemaMigrate';

const dbPath = process.env.DB_PATH || path.join(process.cwd(), 'data', 'todaylink.db');
fs.mkdirSync(path.dirname(dbPath), { recursive: true });

/** 数据目录：数据库、上传图片都在这里，备份时整目录拷走即可 */
export const DATA_DIR = path.dirname(dbPath);
/** 聊天图片与自定义表情：/uploads/<uuid>.<ext> */
export const UPLOAD_DIR = path.join(DATA_DIR, 'uploads');
fs.mkdirSync(UPLOAD_DIR, { recursive: true });

export const db = new Database(dbPath);
db.pragma('journal_mode = WAL');
db.pragma('foreign_keys = ON');

db.exec(`
CREATE TABLE IF NOT EXISTS users (
  id TEXT PRIMARY KEY,
  account TEXT NOT NULL UNIQUE,
  password_hash TEXT NOT NULL,
  name TEXT NOT NULL,
  created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS pairs (
  id TEXT PRIMARY KEY,
  guardian_id TEXT NOT NULL,
  ward_id TEXT NOT NULL,
  status TEXT NOT NULL DEFAULT 'active',
  created_at INTEGER NOT NULL,
  revoked_at INTEGER
);
CREATE INDEX IF NOT EXISTS idx_pairs_guardian ON pairs(guardian_id, status);
CREATE INDEX IF NOT EXISTS idx_pairs_ward ON pairs(ward_id, status);

CREATE TABLE IF NOT EXISTS pair_codes (
  code TEXT PRIMARY KEY,
  guardian_id TEXT NOT NULL,
  expires_at INTEGER NOT NULL,
  used INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS consents (
  pair_id TEXT NOT NULL,
  user_id TEXT NOT NULL,
  location INTEGER NOT NULL DEFAULT 0,
  device INTEGER NOT NULL DEFAULT 0,
  usage INTEGER NOT NULL DEFAULT 0,
  calls INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL,
  PRIMARY KEY (pair_id, user_id)
);

CREATE TABLE IF NOT EXISTS location_points (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  ts INTEGER NOT NULL,
  lat REAL NOT NULL,
  lon REAL NOT NULL,
  accuracy REAL NOT NULL DEFAULT 0,
  speed REAL NOT NULL DEFAULT 0,
  bearing REAL NOT NULL DEFAULT 0,
  provider TEXT NOT NULL DEFAULT '',
  steps INTEGER NOT NULL DEFAULT 0,
  moving INTEGER NOT NULL DEFAULT 1
);
CREATE INDEX IF NOT EXISTS idx_points_user_ts ON location_points(user_id, ts);

/**
 * 定位推送日聚合（后台「定位推送率」用）。
 * 每成功向某个 partner 推一次 location:update，就 (user_id, partner_id, date) 计数 +1。
 * 只存计数，不存任何坐标 —— 后台仍不接触轨迹内容。
 */
CREATE TABLE IF NOT EXISTS location_push_daily (
  user_id TEXT NOT NULL,
  partner_id TEXT NOT NULL,
  date TEXT NOT NULL,
  pushes INTEGER NOT NULL DEFAULT 0,
  batches INTEGER NOT NULL DEFAULT 0,
  last_ts INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (user_id, partner_id, date)
);
CREATE INDEX IF NOT EXISTS idx_push_daily_date ON location_push_daily(date);

CREATE TABLE IF NOT EXISTS messages (
  id TEXT PRIMARY KEY,
  pair_id TEXT NOT NULL,
  from_user TEXT NOT NULL,
  to_user TEXT NOT NULL,
  body TEXT NOT NULL,
  ts INTEGER NOT NULL,
  read_at INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_msg_pair_ts ON messages(pair_id, ts);

CREATE TABLE IF NOT EXISTS trips (
  id TEXT NOT NULL,
  user_id TEXT NOT NULL,
  start_ts INTEGER NOT NULL,
  end_ts INTEGER NOT NULL,
  distance_m REAL NOT NULL,
  duration_ms INTEGER NOT NULL,
  mode TEXT NOT NULL,
  polyline TEXT NOT NULL DEFAULT '',
  PRIMARY KEY (user_id, id)
);
CREATE INDEX IF NOT EXISTS idx_trips_user_start ON trips(user_id, start_ts);

CREATE TABLE IF NOT EXISTS stays (
  id TEXT NOT NULL,
  user_id TEXT NOT NULL,
  arrival_ts INTEGER NOT NULL,
  departure_ts INTEGER NOT NULL,
  lat REAL NOT NULL,
  lon REAL NOT NULL,
  radius_m REAL NOT NULL,
  address TEXT NOT NULL DEFAULT '',
  PRIMARY KEY (user_id, id)
);
CREATE INDEX IF NOT EXISTS idx_stays_user_arrival ON stays(user_id, arrival_ts);

CREATE TABLE IF NOT EXISTS device_status (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  ts INTEGER NOT NULL,
  battery INTEGER NOT NULL,
  charging INTEGER NOT NULL,
  network TEXT NOT NULL,
  data_today_bytes INTEGER NOT NULL DEFAULT 0,
  data_month_bytes INTEGER NOT NULL DEFAULT 0,
  storage_free_bytes INTEGER NOT NULL DEFAULT 0,
  screen_brightness INTEGER NOT NULL DEFAULT -1,
  volume INTEGER NOT NULL DEFAULT -1,
  bluetooth INTEGER NOT NULL DEFAULT 0,
  power_save INTEGER NOT NULL DEFAULT 0,
  cpu_name TEXT NOT NULL DEFAULT '',
  cpu_cores INTEGER NOT NULL DEFAULT 0,
  storage_total_bytes INTEGER NOT NULL DEFAULT 0,
  ip_address TEXT NOT NULL DEFAULT '',
  cellular_active INTEGER NOT NULL DEFAULT 0,
  cellular_operator TEXT NOT NULL DEFAULT '',
  cellular_plmn TEXT NOT NULL DEFAULT '',
  cellular_network_type TEXT NOT NULL DEFAULT '',
  cellular_signal_dbm INTEGER NOT NULL DEFAULT -1,
  cellular_signal_level INTEGER NOT NULL DEFAULT -1,
  cellular_roaming INTEGER NOT NULL DEFAULT 0,
  cellular_sim_state TEXT NOT NULL DEFAULT '',
  cellular_sim_operator TEXT NOT NULL DEFAULT '',
  -- 1.1.4：卡槽。0=卡1，1=卡2，-1=未知（单卡/无 SIM/读取失败）
  cellular_sim_slot INTEGER NOT NULL DEFAULT -1
);
CREATE INDEX IF NOT EXISTS idx_device_user_ts ON device_status(user_id, ts);

CREATE TABLE IF NOT EXISTS app_usage_daily (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  date TEXT NOT NULL,
  package TEXT NOT NULL,
  app_name TEXT NOT NULL,
  total_ms INTEGER NOT NULL,
  UNIQUE(user_id, date, package)
);
CREATE INDEX IF NOT EXISTS idx_usage_user_date ON app_usage_daily(user_id, date);

CREATE TABLE IF NOT EXISTS unlock_daily (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  date TEXT NOT NULL,
  unlock_count INTEGER NOT NULL,
  screen_on_ms INTEGER NOT NULL,
  UNIQUE(user_id, date)
);

CREATE TABLE IF NOT EXISTS usage_device_daily (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  device_id TEXT NOT NULL,
  device_name TEXT NOT NULL DEFAULT '',
  date TEXT NOT NULL,
  package TEXT NOT NULL,
  app_name TEXT NOT NULL,
  total_ms INTEGER NOT NULL,
  updated_at INTEGER NOT NULL,
  UNIQUE(user_id, device_id, date, package)
);
CREATE INDEX IF NOT EXISTS idx_usage_dev_user_date ON usage_device_daily(user_id, date);

CREATE TABLE IF NOT EXISTS unlock_device_daily (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  device_id TEXT NOT NULL,
  date TEXT NOT NULL,
  unlock_count INTEGER NOT NULL,
  screen_on_ms INTEGER NOT NULL,
  updated_at INTEGER NOT NULL,
  UNIQUE(user_id, device_id, date)
);
CREATE INDEX IF NOT EXISTS idx_unlock_dev_user_date ON unlock_device_daily(user_id, date);

CREATE TABLE IF NOT EXISTS call_stats_daily (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  date TEXT NOT NULL,
  incoming INTEGER NOT NULL DEFAULT 0,
  outgoing INTEGER NOT NULL DEFAULT 0,
  missed INTEGER NOT NULL DEFAULT 0,
  total_duration_ms INTEGER NOT NULL DEFAULT 0,
  UNIQUE(user_id, date)
);

-- 无定位构建的日移动汇总：仅由本机计步等传感器本地计算后上报，
-- 不包含任何坐标 / 轨迹，读取时按用户 × 日期聚合。
CREATE TABLE IF NOT EXISTS movement_daily (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  device_id TEXT NOT NULL,
  date TEXT NOT NULL,
  steps INTEGER NOT NULL DEFAULT 0,
  distance_m REAL NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL,
  UNIQUE(user_id, device_id, date)
);
CREATE INDEX IF NOT EXISTS idx_movement_user_date ON movement_daily(user_id, date);
`);

/*
 * 1.0.12：在线「到达 / 离开」判定
 *
 * 为什么单独一张表而不是复用 stays：
 * stays 是客户端**批量**跑出来的日终结果（区间），stay_events 是**当时那一刻**
 * 判定出来的事件（点 + 依据 + 时长）。自动报备要的是后者：它带着「几点几分到的」，
 * 而且要在判定出来的那一秒就发出去，不能等批量。
 */
db.exec(`
CREATE TABLE IF NOT EXISTS stay_events (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  ts INTEGER NOT NULL,
  kind TEXT NOT NULL,
  stay_key TEXT NOT NULL DEFAULT '',
  lat REAL NOT NULL,
  lon REAL NOT NULL,
  radius_m REAL NOT NULL DEFAULT 0,
  address TEXT NOT NULL DEFAULT '',
  duration_ms INTEGER NOT NULL DEFAULT 0,
  reason TEXT NOT NULL DEFAULT '',
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_stay_events_user_ts ON stay_events(user_id, ts);
`);

/*
 * stay_events 的客户端 id 是可预测的 stay_<date>_<ts>，而表主键是全局 id。
 * 1.5.3 起存储时加 `<user_id>:` 前缀，避免跨账号同 id 被 INSERT OR IGNORE 吞掉。
 * 这里把历史行一次性补齐；已带前缀的行不重复处理。
 */
try {
  db.prepare(`
    UPDATE OR IGNORE stay_events
    SET id = user_id || ':' || id
    WHERE substr(id, 1, length(user_id) + 1) <> user_id || ':'
  `).run();
} catch (e) {
  console.warn('[db] stay_events id scope migration skipped:', (e as Error).message);
}

/*
 * 服务端可调的运行参数（持久化在 app_config 表）。
 * 放库里而不是常量：改阈值只要 UPDATE 一行，客户端 30 分钟拉一次就生效，不用发版。
 */
db.exec(`
CREATE TABLE IF NOT EXISTS app_config (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL,
  updated_at INTEGER NOT NULL
);
`);

for (const [k, v] of [
  ['stay.maxAccuracyM', '120'],
  ['stay.stayRadiusM', '120'],
  ['stay.leaveRadiusM', '200'],
  ['stay.minStayMs', '300000'],
  ['stay.graceMs', '90000'],
  ['stay.maxGapMs', '1800000'],
  ['stay.autoReportStayMs', '1800000'],
  // 到达前必须先「真的移动过」，静止用步数判定
  ['stay.minMoveSteps', '40'],
  ['stay.moveDistanceM', '150'],
  ['stay.idleMs', '180000'],
  ['stay.moveSpeedMs', '1.0'],
  ['stay.moveStepsPerSample', '8'],
]) {
  try {
    db.prepare('INSERT OR IGNORE INTO app_config (key, value, updated_at) VALUES (?,?,?)')
      .run(k, v, Date.now());
  } catch {
    /* ignore */
  }
}

/* 消息增加 kind：'' = 普通聊天，'stay' = 到达/离开的自动报备 */
try {
  db.exec("ALTER TABLE messages ADD COLUMN kind TEXT NOT NULL DEFAULT ''");
} catch {
  /* 列已存在 */
}

/*
 * 1.1.0 聊天增强：引用 / 撤回 / 图片
 *
 * kind 从「只有 stay」扩展成：'' 文字、'stay' 报备、'image' 图片、'sticker' 表情。
 * 图片和表情的 body 存相对地址（/uploads/xxx.jpg），客户端拼服务端前缀渲染 ——
 * 不存绝对地址，换域名/换内网穿透地址后老消息还能打开。
 *
 * 引用把被引用那条的正文冗余存一份：原消息可能被撤回或被清理，
 * 只存 quote_id 的话引用块会变成空白，读起来像丢了半句话。
 */
for (const ddl of [
  "ALTER TABLE messages ADD COLUMN quote_id TEXT NOT NULL DEFAULT ''",
  "ALTER TABLE messages ADD COLUMN quote_body TEXT NOT NULL DEFAULT ''",
  "ALTER TABLE messages ADD COLUMN quote_from TEXT NOT NULL DEFAULT ''",
  "ALTER TABLE messages ADD COLUMN recalled_at INTEGER NOT NULL DEFAULT 0",
  // 1.1.0 语音消息：body 存音频地址，时长单独一列（气泡宽度按时长画）
  "ALTER TABLE messages ADD COLUMN duration_ms INTEGER NOT NULL DEFAULT 0",
]) {
  try {
    db.exec(ddl);
  } catch {
    /* 列已存在 */
  }
}

/*
 * 备忘录（1.1.0）
 *
 * 存服务端只是为了换手机不丢：主副本在手机本地（Room），
 * 这里做全量镜像，按 (user_id, id) 幂等覆盖。
 * 不参与配对、不推送给对方 —— 这是自己的草稿本，不是共享清单。
 */
db.exec(`
CREATE TABLE IF NOT EXISTS memos (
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
);
CREATE INDEX IF NOT EXISTS idx_memos_user_updated ON memos(user_id, updated_at DESC);
`);

/*
 * 1.5.4：memos / trips / stays 从全局 id 主键迁移到 (user_id, id)。
 * 旧库在启动时原地重建表；新库建表时已经是复合主键，直接跳过。
 */
try {
  const migrated = migrateCompositeKeys(db);
  if (migrated.length) console.log('[db] composite primary key migrated:', migrated.join(', '));
} catch (e) {
  /*
   * 必须抛出：迁移失败后如果继续跑，upserts 的 ON CONFLICT(user_id, id)
   * 在旧的主键上会直接报 "does not match any PRIMARY KEY"，所有备忘录/行程写入都会坏。
   * 让服务起不来，交给部署脚本回滚（代码 + 迁移前的 data 备份）。
   */
  console.error('[db] composite primary key migration FAILED:', (e as Error).message);
  throw e;
}


// 把旧版「单设备」使用统计并入多设备表（幂等，每次启动跑一次）
try {
  db.exec(`
    INSERT OR IGNORE INTO usage_device_daily (id, user_id, device_id, device_name, date, package, app_name, total_ms, updated_at)
    SELECT lower(hex(randomblob(16))), user_id, 'legacy', '旧设备', date, package, app_name, total_ms, CAST(strftime('%s','now') AS INTEGER) * 1000
    FROM app_usage_daily;
    INSERT OR IGNORE INTO unlock_device_daily (id, user_id, device_id, date, unlock_count, screen_on_ms, updated_at)
    SELECT lower(hex(randomblob(16))), user_id, 'legacy', date, unlock_count, screen_on_ms, CAST(strftime('%s','now') AS INTEGER) * 1000
    FROM unlock_daily;
  `);
} catch (e) {
  console.warn('[db] usage migration skipped:', (e as Error).message);
}

// 老库补 users 的个人资料 / 状态 / 聊天留存字段（1.0.5）
for (const ddl of [
  "ALTER TABLE users ADD COLUMN gender TEXT NOT NULL DEFAULT ''",
  "ALTER TABLE users ADD COLUMN region TEXT NOT NULL DEFAULT ''",
  "ALTER TABLE users ADD COLUMN bio TEXT NOT NULL DEFAULT ''",
  "ALTER TABLE users ADD COLUMN status_text TEXT NOT NULL DEFAULT ''",
  "ALTER TABLE users ADD COLUMN status_bg TEXT NOT NULL DEFAULT ''",
  'ALTER TABLE users ADD COLUMN status_expires_at INTEGER NOT NULL DEFAULT 0',
  'ALTER TABLE users ADD COLUMN chat_retention INTEGER NOT NULL DEFAULT 1',
]) {
  try {
    db.exec(ddl);
  } catch {
    /* 列已存在，忽略 */
  }
}

// 1.0.5：头像（base64 data URL）与自定义账号 ID
for (const ddl of [
  "ALTER TABLE users ADD COLUMN avatar TEXT NOT NULL DEFAULT ''",
  "ALTER TABLE users ADD COLUMN handle TEXT NOT NULL DEFAULT ''",
]) {
  try {
    db.exec(ddl);
  } catch {
    /* 列已存在，忽略 */
  }
}

// 自定义 ID 全站唯一；空串表示还没设置，不参与唯一约束
try {
  db.exec("CREATE UNIQUE INDEX IF NOT EXISTS idx_users_handle ON users(handle) WHERE handle <> ''");
} catch (e) {
  console.warn('[db] handle unique index skipped:', (e as Error).message);
}

/**
 * 手机操作记录（1.0.5）：开关机 + 应用切换。
 * 只保留类型/时间/应用名，不记录任何内容。同一 (用户, 时间, 类型, 包名) 只存一条，
 * 客户端补传/重复上传都不会产生重复行。
 */
db.exec(`
CREATE TABLE IF NOT EXISTS device_events (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  type TEXT NOT NULL,
  ts INTEGER NOT NULL,
  label TEXT NOT NULL DEFAULT '',
  pkg TEXT NOT NULL DEFAULT '',
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_events_user_ts ON device_events(user_id, ts);
CREATE UNIQUE INDEX IF NOT EXISTS idx_events_unique ON device_events(user_id, ts, type, pkg);
`);

// 老库补 device_status 的手机状态字段（1.0.4）
for (const ddl of [
  'ALTER TABLE device_status ADD COLUMN screen_brightness INTEGER NOT NULL DEFAULT -1',
  'ALTER TABLE device_status ADD COLUMN volume INTEGER NOT NULL DEFAULT -1',
  'ALTER TABLE device_status ADD COLUMN bluetooth INTEGER NOT NULL DEFAULT 0',
  'ALTER TABLE device_status ADD COLUMN power_save INTEGER NOT NULL DEFAULT 0',
  "ALTER TABLE device_status ADD COLUMN cpu_name TEXT NOT NULL DEFAULT ''",
  'ALTER TABLE device_status ADD COLUMN cpu_cores INTEGER NOT NULL DEFAULT 0',
  'ALTER TABLE device_status ADD COLUMN storage_total_bytes INTEGER NOT NULL DEFAULT 0',
  "ALTER TABLE device_status ADD COLUMN ip_address TEXT NOT NULL DEFAULT ''",
]) {
  try {
    db.exec(ddl);
  } catch {
    /* 列已存在，忽略 */
  }
}

/**
 * 1.0.6：多设备共享账号
 *
 * device_sessions —— 每个登录过的手机一条，role=owner 为主设备（唯一），
 *   companion 为「同意共享」的第二台手机（只读 + 可发消息）。
 * device_requests —— 第二台手机输对密码后产生的绑定申请，由主设备同意/拒绝；
 *   secret 只返回给发起申请的那台手机，用来轮询结果（无需登录态）。
 */
db.exec(`
CREATE TABLE IF NOT EXISTS device_sessions (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  device_id TEXT NOT NULL,
  device_name TEXT NOT NULL DEFAULT '',
  platform TEXT NOT NULL DEFAULT 'android',
  role TEXT NOT NULL DEFAULT 'owner',
  status TEXT NOT NULL DEFAULT 'active',
  created_at INTEGER NOT NULL,
  last_seen_at INTEGER NOT NULL DEFAULT 0
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_device_sessions_unique ON device_sessions(user_id, device_id);
CREATE INDEX IF NOT EXISTS idx_device_sessions_user ON device_sessions(user_id, status);

CREATE TABLE IF NOT EXISTS device_requests (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  device_id TEXT NOT NULL,
  device_name TEXT NOT NULL DEFAULT '',
  platform TEXT NOT NULL DEFAULT 'android',
  secret TEXT NOT NULL,
  status TEXT NOT NULL DEFAULT 'pending',
  session_id TEXT NOT NULL DEFAULT '',
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  resolved_at INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_device_requests_user ON device_requests(user_id, status);
`);

/**
 * 共享设备「自身定位展示」专用表（1.0.15）
 *
 * 背景：手机定位与轨迹必须以当前主设备为准。共享设备默认不采定位；只有用户在
 * 「设置-我的设备」里主动打开该共享设备的定位展示后，它才用最低精度档上报。
 * 这些点只用于手机状态页的「当前定位」一栏，绝不写 location_points / trips / stays，
 * 因此不参与手机定位、不参与轨迹、不参与到达判定与在线判定。
 *
 * 存最新一点即可（仅作展示），按 (user_id, device_id) 唯一。
 */
db.exec(`
CREATE TABLE IF NOT EXISTS device_display_locations (
  user_id TEXT NOT NULL,
  device_id TEXT NOT NULL,
  ts INTEGER NOT NULL,
  lat REAL NOT NULL,
  lon REAL NOT NULL,
  accuracy REAL NOT NULL DEFAULT 0,
  provider TEXT NOT NULL DEFAULT '',
  PRIMARY KEY (user_id, device_id)
);
CREATE INDEX IF NOT EXISTS idx_display_loc_user ON device_display_locations(user_id, ts);
`);

// 每台设备是否允许「自身定位展示」：默认关闭，主设备永远关闭（不套用额外展示逻辑）
for (const ddl of [
  'ALTER TABLE device_sessions ADD COLUMN share_location INTEGER NOT NULL DEFAULT 0',
]) {
  try {
    db.exec(ddl);
  } catch {
    /* 列已存在，忽略 */
  }
}

// 手机状态按设备存：两台手机各传各的，不能互相覆盖
for (const ddl of [
  "ALTER TABLE device_status ADD COLUMN device_id TEXT NOT NULL DEFAULT ''",
  "ALTER TABLE device_status ADD COLUMN device_name TEXT NOT NULL DEFAULT ''",
  "ALTER TABLE device_status ADD COLUMN brand TEXT NOT NULL DEFAULT ''",
  "ALTER TABLE device_status ADD COLUMN model TEXT NOT NULL DEFAULT ''",
  "ALTER TABLE device_status ADD COLUMN soc TEXT NOT NULL DEFAULT ''",
  'ALTER TABLE device_status ADD COLUMN uptime_ms INTEGER NOT NULL DEFAULT 0',
  'ALTER TABLE device_status ADD COLUMN screen_w INTEGER NOT NULL DEFAULT 0',
  'ALTER TABLE device_status ADD COLUMN screen_h INTEGER NOT NULL DEFAULT 0',
  'ALTER TABLE device_status ADD COLUMN battery_temp REAL NOT NULL DEFAULT 0',
]) {
  try {
    db.exec(ddl);
  } catch {
    /* 列已存在，忽略 */
  }
}

// 1.0.15：详细蜂窝网络信息（精确运营商 / PLMN / 制式 / 信号 / 漫游 / SIM 状态）。
// 独立列，不碰 network 那一列；wifi 侧的采集、脱敏与展示映射全部保持原样。
for (const ddl of [
  'ALTER TABLE device_status ADD COLUMN cellular_active INTEGER NOT NULL DEFAULT 0',
  "ALTER TABLE device_status ADD COLUMN cellular_operator TEXT NOT NULL DEFAULT ''",
  "ALTER TABLE device_status ADD COLUMN cellular_plmn TEXT NOT NULL DEFAULT ''",
  "ALTER TABLE device_status ADD COLUMN cellular_network_type TEXT NOT NULL DEFAULT ''",
  'ALTER TABLE device_status ADD COLUMN cellular_signal_dbm INTEGER NOT NULL DEFAULT -1',
  'ALTER TABLE device_status ADD COLUMN cellular_signal_level INTEGER NOT NULL DEFAULT -1',
  'ALTER TABLE device_status ADD COLUMN cellular_roaming INTEGER NOT NULL DEFAULT 0',
  "ALTER TABLE device_status ADD COLUMN cellular_sim_state TEXT NOT NULL DEFAULT ''",
  "ALTER TABLE device_status ADD COLUMN cellular_sim_operator TEXT NOT NULL DEFAULT ''",
  "ALTER TABLE device_status ADD COLUMN cellular_sim_slot INTEGER NOT NULL DEFAULT -1",
]) {
  try {
    db.exec(ddl);
  } catch {
    /* 列已存在，忽略 */
  }
}

// 1.0.5 及以前没有 device_id，历史行统一归到 'legacy'，避免查询时出现空分组
try {
  db.exec("UPDATE device_status SET device_id='legacy' WHERE device_id=''");
} catch (e) {
  console.warn('[db] device_status device_id backfill skipped:', (e as Error).message);
}
try {
  db.exec('CREATE INDEX IF NOT EXISTS idx_device_status_user_dev ON device_status(user_id, device_id, ts)');
} catch (e) {
  console.warn('[db] device_status index skipped:', (e as Error).message);
}

// 1.0.15：定位点补设备维度。手机定位以「当前主设备」为准，
// 历史点没有设备信息，统一回填到当时（也就是迁移时）的主设备名下，轨迹不丢。
for (const ddl of [
  "ALTER TABLE location_points ADD COLUMN device_id TEXT NOT NULL DEFAULT ''",
]) {
  try {
    db.exec(ddl);
  } catch {
    /* 列已存在，忽略 */
  }
}
try {
  db.exec(`
    UPDATE location_points SET device_id = (
      SELECT s.device_id FROM device_sessions AS s
      WHERE s.user_id = location_points.user_id AND s.status='active' AND s.role='owner'
      ORDER BY s.created_at ASC LIMIT 1
    )
    WHERE device_id = '' AND EXISTS (
      SELECT 1 FROM device_sessions AS s
      WHERE s.user_id = location_points.user_id AND s.status='active' AND s.role='owner'
    );
  `);
} catch (e) {
  console.warn('[db] location_points device_id backfill skipped:', (e as Error).message);
}
try {
  db.exec('CREATE INDEX IF NOT EXISTS idx_points_user_dev_ts ON location_points(user_id, device_id, ts)');
} catch (e) {
  console.warn('[db] location_points device index skipped:', (e as Error).message);
}

// 老库补 steps / moving 两列（1.0.3 新增：位移 <30m 且步数没变 → 判定未移动）
for (const ddl of [
  'ALTER TABLE location_points ADD COLUMN steps INTEGER NOT NULL DEFAULT 0',
  'ALTER TABLE location_points ADD COLUMN moving INTEGER NOT NULL DEFAULT 1',
]) {
  try {
    db.exec(ddl);
  } catch {
    /* 列已存在，忽略 */
  }
}

// legacy 只是单设备时代的占位数据。一旦同一用户同一天有了真实设备上报，
// 再保留 legacy 会让聚合结果翻倍（读取时按 user SUM）。这里顺手清掉。
try {
  db.exec(`
    DELETE FROM usage_device_daily
    WHERE device_id = 'legacy'
      AND EXISTS (
        SELECT 1 FROM usage_device_daily AS d
        WHERE d.device_id <> 'legacy'
          AND d.user_id = usage_device_daily.user_id
          AND d.date = usage_device_daily.date
      );
    DELETE FROM unlock_device_daily
    WHERE device_id = 'legacy'
      AND EXISTS (
        SELECT 1 FROM unlock_device_daily AS d
        WHERE d.device_id <> 'legacy'
          AND d.user_id = unlock_device_daily.user_id
          AND d.date = unlock_device_daily.date
      );
  `);
} catch (e) {
  console.warn('[db] legacy usage cleanup skipped:', (e as Error).message);
}

/* ============================================================
   管理后台（1.0.18 能力位 adminConsole）
   三张表与 App 业务表完全隔离：后台账号不复用 users，
   会话不用 App 的 JWT，审计只追加、不提供任何改删入口。
   ============================================================ */
db.exec(`
CREATE TABLE IF NOT EXISTS admin_users (
  id TEXT PRIMARY KEY,
  username TEXT NOT NULL UNIQUE,
  password_hash TEXT NOT NULL,
  totp_secret TEXT NOT NULL,
  status TEXT NOT NULL DEFAULT 'active',
  created_at INTEGER NOT NULL,
  last_login_at INTEGER NOT NULL DEFAULT 0,
  password_rotated_at INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS admin_sessions (
  id TEXT PRIMARY KEY,
  admin_id TEXT NOT NULL,
  token_hash TEXT NOT NULL UNIQUE,
  csrf_hash TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  last_seen_at INTEGER NOT NULL,
  ip TEXT NOT NULL DEFAULT '',
  user_agent TEXT NOT NULL DEFAULT '',
  revoked_at INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_admin_sessions_admin ON admin_sessions(admin_id, revoked_at);

CREATE TABLE IF NOT EXISTS admin_audit (
  id TEXT PRIMARY KEY,
  ts INTEGER NOT NULL,
  actor TEXT NOT NULL,
  action TEXT NOT NULL,
  target_type TEXT NOT NULL DEFAULT '',
  target_id TEXT NOT NULL DEFAULT '',
  reason TEXT NOT NULL DEFAULT '',
  ip TEXT NOT NULL DEFAULT '',
  result TEXT NOT NULL DEFAULT 'ok',
  detail TEXT NOT NULL DEFAULT ''
);
CREATE INDEX IF NOT EXISTS idx_admin_audit_ts ON admin_audit(ts DESC);
`);

// 1.6.x 后台加固：TOTP 防重放 + 审计哈希链（老库 ALTER 补列，重复执行忽略）
for (const ddl of [
  'ALTER TABLE admin_users ADD COLUMN last_totp_step INTEGER NOT NULL DEFAULT 0',
  "ALTER TABLE admin_audit ADD COLUMN prev_hash TEXT NOT NULL DEFAULT ''",
  "ALTER TABLE admin_audit ADD COLUMN entry_hash TEXT NOT NULL DEFAULT ''",
]) {
  try {
    db.exec(ddl);
  } catch {
    /* 列已存在 */
  }
}

/**
 * App 账号状态：后台「禁用」要真的让所有设备掉线，
 * 所以状态写在 users 上，由 auth.requireAuth 每次请求校验。
 * 老库没有这两列，用 ALTER 补齐（重复执行会抛错，忽略即可）。
 */
for (const [col, ddl] of [
  ['status', "ALTER TABLE users ADD COLUMN status TEXT NOT NULL DEFAULT 'normal'"],
  ['status_reason', "ALTER TABLE users ADD COLUMN status_reason TEXT NOT NULL DEFAULT ''"],
  ['status_at', 'ALTER TABLE users ADD COLUMN status_at INTEGER NOT NULL DEFAULT 0'],
  // 客户端上报版本后由 /api/devices/register 写入；老客户端没上报则显示「未上报」
  ['client_version', "ALTER TABLE device_sessions ADD COLUMN client_version TEXT NOT NULL DEFAULT ''"],
  // 批次级推送成功率的分母：当日「有新增点入库、且该对端有位置授权」的上传批次数。
  // 老库没有这列，补 0；上线前的历史批次无法回填（当时没记账），只从上线后开始累积。
  ['push_batches', 'ALTER TABLE location_push_daily ADD COLUMN batches INTEGER NOT NULL DEFAULT 0'],
  /*
   * 1.1.11：对方设备的公网出口 IP。
   *
   * 为什么加密存储：IP 能反查到城市与运营商，敏感度高于电量/机型。
   * 数据库文件被拷走时这一列不能是明文 —— 用和消息正文同一套字段级加密（AES-256-GCM），
   * 读的时候在内存里解密，只下发给「已授权 device 维度」的配对账号。
   *
   * 为什么存在会话上而不是 device_status：device_status 是客户端自己上报的，
   * 里面那个 ip_address 是网卡内网地址（10.x/192.168.x），拿不到真实出口；
   * 公网 IP 只有服务端看得到（请求来源），所以只能由服务端记。
   */
  ['last_ip_enc', "ALTER TABLE device_sessions ADD COLUMN last_ip_enc TEXT NOT NULL DEFAULT ''"],
] as const) {
  try {
    db.exec(ddl);
  } catch {
    /* 列已存在 */
  }
  void col;
}

/* ============================================================
   相册库 · M1（服务端基础）
   ============================================================ */

/**
 * 相册照片。
 *
 * 与聊天图片的区别（不要再把两张表混在一起）：
 *   - 聊天图片挂在 messages 上，接收方单方面可见即可；
 *   - 相册照片是**配对双方共享**的资产，删除要双方确认，所以有 status 与独立的删除请求表。
 *
 * file 落在 `uploads/album/<uuid>.<ext>`，数据库只存相对地址，
 * 换域名/走内网穿透后老照片不会变成裂图（与聊天图片同一口径）。
 */
db.exec(`
CREATE TABLE IF NOT EXISTS album_photos (
  id            TEXT PRIMARY KEY,
  pair_id       TEXT NOT NULL,
  uploader_id   TEXT NOT NULL,
  path          TEXT NOT NULL,
  mime          TEXT NOT NULL,
  width         INTEGER NOT NULL DEFAULT 0,
  height        INTEGER NOT NULL DEFAULT 0,
  sha256        TEXT NOT NULL,
  size_bytes    INTEGER NOT NULL DEFAULT 0,
  status        TEXT NOT NULL DEFAULT 'active',
  created_at    INTEGER NOT NULL,
  deleted_at    INTEGER
);
CREATE INDEX IF NOT EXISTS idx_album_pair_created ON album_photos(pair_id, created_at DESC);
`);

/*
 * 去重索引是**部分索引**（WHERE status <> 'deleted'），不是文档最初写的全表唯一。
 *
 * 原因：双方确认删除后照片行保留（status='deleted'）供审计与「已删除」占位，
 * 若索引覆盖全表，同一张图就永远不能再次加入相册了。部分索引既保证
 * active / pending_delete 之间不重复，又允许删掉的图重新添加。
 */
db.exec(`
CREATE UNIQUE INDEX IF NOT EXISTS idx_album_pair_sha
  ON album_photos(pair_id, sha256) WHERE status <> 'deleted';
`);

db.exec(`
CREATE TABLE IF NOT EXISTS album_delete_requests (
  id            TEXT PRIMARY KEY,
  photo_id      TEXT NOT NULL,
  pair_id       TEXT NOT NULL,
  requester_id  TEXT NOT NULL,
  status        TEXT NOT NULL DEFAULT 'pending',
  created_at    INTEGER NOT NULL,
  responded_at  INTEGER,
  responder_id  TEXT
);
CREATE INDEX IF NOT EXISTS idx_album_del_photo ON album_delete_requests(photo_id, status);
CREATE INDEX IF NOT EXISTS idx_album_del_pair ON album_delete_requests(pair_id, status);
`);

/*
 * 同一张照片同时只能有一个待处理删除请求。
 * 「双方同时发起」这种并发场景不靠应用层先查后插（有竞态），
 * 交给这个部分唯一索引兜底：第二条 INSERT 直接触发 UNIQUE 冲突。
 */
db.exec(`
CREATE UNIQUE INDEX IF NOT EXISTS idx_album_del_pending
  ON album_delete_requests(photo_id) WHERE status = 'pending';
`);

/**
 * 照片记录（信封背面的附注）。M5 才实现读写接口，这里先把表建出来，
 * 避免 M5 再改一次 schema。
 *
 * body 写入时会走与消息正文同一套字段级加密（crypto.encField），
 * 记录是两人之间的私密文字，不该以明文躺在 sqlite 文件里。
 */
db.exec(`
CREATE TABLE IF NOT EXISTS album_records (
  id          TEXT PRIMARY KEY,
  photo_id    TEXT NOT NULL,
  pair_id     TEXT NOT NULL,
  author_id   TEXT NOT NULL,
  body        TEXT NOT NULL,
  created_at  INTEGER NOT NULL,
  deleted_at  INTEGER
);
CREATE INDEX IF NOT EXISTS idx_album_rec_photo ON album_records(photo_id, created_at);
`);

/** 浏览记录（M6）。只给配对双方看「最近浏览」，不做聚合报表。 */
db.exec(`
CREATE TABLE IF NOT EXISTS album_views (
  id         TEXT PRIMARY KEY,
  photo_id   TEXT NOT NULL,
  pair_id    TEXT NOT NULL,
  viewer_id  TEXT NOT NULL,
  viewed_at  INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_album_views_photo ON album_views(photo_id, viewed_at DESC);
`);

export function uuid(): string {
  return randomUUID();
}

/**
 * 存量明文加密迁移（幂等、分批、可重复跑）
 *
 * 上线 AES 之前入的消息和备忘录都是明文，第一次带 DATA_KEY 启动时一次性加密。
 * 已加密的行由 `NOT LIKE 'enc:v%'` 排除（同时覆盖 v1 / v2），所以重启多少次都不会二次加密
 * —— 二次加密是不可逆的数据损坏（密文被当成明文再包一层）。
 *
 * 空串必须显式排除：空正文永远不满足 LIKE 条件，不排除就会每轮都选中同一批，
 * 更新成空串后再被选中，变成死循环。这条是迁移里最容易踩的坑。
 *
 * 迁移失败不阻断启动：已加密的照常读，剩下的明文下次启动继续补。
 */
export function encryptLegacyText(): { messages: number; memos: number } {
  const done = { messages: 0, memos: 0 };
  if (!hasDataKey()) return done;

  const enc = "enc:v";
  const BATCH = 200;

  try {
    const pickMsg = db.prepare(`
      SELECT id, body, quote_body FROM messages
      WHERE (body <> '' AND body NOT LIKE '${enc}%')
         OR (quote_body <> '' AND quote_body NOT LIKE '${enc}%')
      LIMIT ${BATCH}
    `);
    const updMsg = db.prepare('UPDATE messages SET body=?, quote_body=? WHERE id=?');
    for (;;) {
      const rows = pickMsg.all() as any[];
      if (!rows.length) break;
      db.transaction(() => {
        for (const r of rows) {
          updMsg.run(encField(r.body), encField(r.quote_body), r.id);
          done.messages += 1;
        }
      })();
    }
  } catch (e) {
    console.warn('[crypto] 消息迁移中断:', (e as Error).message);
  }

  try {
    const pickMemo = db.prepare(`
      SELECT id, user_id, title, content FROM memos
      WHERE (title <> '' AND title NOT LIKE '${enc}%')
         OR (content <> '' AND content NOT LIKE '${enc}%')
      LIMIT ${BATCH}
    `);
    const updMemo = db.prepare('UPDATE memos SET title=?, content=? WHERE user_id=? AND id=?');
    for (;;) {
      const rows = pickMemo.all() as any[];
      if (!rows.length) break;
      db.transaction(() => {
        for (const r of rows) {
          updMemo.run(encField(r.title), encField(r.content), r.user_id, r.id);
          done.memos += 1;
        }
      })();
    }
  } catch (e) {
    console.warn('[crypto] 备忘录迁移中断:', (e as Error).message);
  }

  return done;
}

export function nowMs(): number {
  return Date.now();
}

export function publicUser(row: any) {
  if (!row) return null;
  return { id: row.id, account: row.account, name: row.name };
}
