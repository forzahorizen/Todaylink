import { randomUUID } from 'node:crypto';
import { db } from './db';

/**
 * 上传健康巡检（1.1.10）。
 *
 * 起因：线上出现过「设备状态正常、心跳在线、聊天正常，但定位点数量骤降」的情况，
 * 即**进程活着、网络通、只是定位不再入库**，且持续期间没有告警。
 *
 * 缺的不是一个报警器，是「**服务端对自己收到的数据有没有断供**这件事没有视图」：
 *  - `alive.ts` 看的是心跳，心跳在 ≠ 数据在；
 *  - `location_push_daily` 看的是「有推送时推没推出去」，没有新点就不会有记录；
 *  - 后台统计看的是总量和环比，单日掉到 1% 时总量仍被前一天撑住，看不出来。
 *
 * 所以这里补的是最朴素的一层：**按人 × 维度记录「最后一次收到数据是什么时候」**，
 * 并且用「心跳是否还在」把两种完全不同的情况分开：
 *  - 心跳也没了 → `idle`，人没带手机 / 关机 / 断网，不是我们的问题；
 *  - 心跳还在但没有数据 → `degraded` / `silent`，**采集或上传真的坏了**。
 *
 * 这一步分开很关键。只按时间阈值报警，会在对方睡觉、坐飞机、手机没电时天天误报，
 * 报到最后没人看；把心跳一起看，才敢把它当告警用。
 */

export type HealthDim = 'location' | 'device' | 'usage' | 'calls';
export type HealthVerdict = 'ok' | 'degraded' | 'silent' | 'idle' | 'no_data' | 'unsupported';

export interface DimSpec {
  dim: HealthDim;
  label: string;
  /** 取「最后一条数据的时刻」。usage 用 updated_at（上传时刻），比 date 准 */
  sql: string;
  /** 超过这个时长没新数据 → 需要看一眼 */
  staleMin: number;
  /** 超过这个时长 → 基本可以确定断了 */
  silentMin: number;
  /**
   * 这些平台上该维度**永远不会有数据**，按「不支持」处理，不参与异常判定。
   * 鸿蒙（HarmonyOS NEXT）不向三方应用开放分应用使用与通话记录，
   * 不加豁免的话巡检会天天报「屏幕使用断供 / 通话断供」，纯噪声。
   */
  skipPlatforms?: string[];
}

/**
 * 阈值口径：
 *  - location：静止降频到 600s 一次，30 分钟 = 3 个周期，够宽；
 *  - device：客户端 30~60 秒一条，15 分钟已经很保守；
 *  - usage / calls：客户端按天聚合，一天一条，26 小时 = 次日凌晨还没到就算迟；
 *  - 通话再放宽到 72 小时，避免「周末没打电话」被当成故障。
 */
export const DIM_SPECS: DimSpec[] = [
  { dim: 'location', label: '定位', sql: 'SELECT MAX(ts) AS v FROM location_points WHERE user_id=?', staleMin: 30, silentMin: 180 },
  { dim: 'device', label: '设备状态', sql: 'SELECT MAX(ts) AS v FROM device_status WHERE user_id=?', staleMin: 15, silentMin: 120 },
  { dim: 'usage', label: '屏幕使用', sql: 'SELECT MAX(updated_at) AS v FROM usage_device_daily WHERE user_id=?', staleMin: 1560, silentMin: 3000, skipPlatforms: ['harmony'] },
  { dim: 'calls', label: '通话统计', sql: "SELECT MAX(date) AS v FROM call_stats_daily WHERE user_id=?", staleMin: 1560, silentMin: 4320, skipPlatforms: ['harmony'] },
];

/** 心跳在这个窗口内算「设备在线」。客户端 3 分钟一次心跳，15 分钟给 5 个周期 */
const ONLINE_MS = 15 * 60 * 1000;

db.exec(`
CREATE TABLE IF NOT EXISTS upload_health (
  user_id TEXT NOT NULL,
  dim TEXT NOT NULL,
  last_ts INTEGER NOT NULL DEFAULT 0,
  heartbeat_ts INTEGER NOT NULL DEFAULT 0,
  verdict TEXT NOT NULL DEFAULT 'no_data',
  gap_ms INTEGER NOT NULL DEFAULT 0,
  checked_at INTEGER NOT NULL,
  PRIMARY KEY (user_id, dim)
);
CREATE TABLE IF NOT EXISTS upload_health_events (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  dim TEXT NOT NULL,
  from_verdict TEXT NOT NULL,
  to_verdict TEXT NOT NULL,
  gap_ms INTEGER NOT NULL DEFAULT 0,
  ts INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_uh_events_ts ON upload_health_events(ts);
`);

// 1.1.10 追加列：老库已有表时 ALTER，重复执行会抛「duplicate column」，忽略即可
try {
  db.exec("ALTER TABLE upload_health ADD COLUMN max_gap_ms INTEGER NOT NULL DEFAULT 0");
} catch { /* 列已存在 */ }
try {
  db.exec("ALTER TABLE upload_health ADD COLUMN reason TEXT NOT NULL DEFAULT ''");
} catch { /* 列已存在 */ }

/** 通话统计的 date 是 'YYYY-MM-DD'，按本地时区当天 00:00 折算成时间戳 */
function dateTextToTs(text: unknown): number {
  const s = String(text || '').trim();
  if (!s) return 0;
  const m = s.match(/^(\d{4})-(\d{2})-(\d{2})$/);
  if (!m) {
    const n = Number(s);
    return Number.isFinite(n) ? n : 0;
  }
  return new Date(Number(m[1]), Number(m[2]) - 1, Number(m[3])).getTime();
}

/** 阈值允许后台覆盖：app_config 里 health.<dim>.staleMin / silentMin */
function configMin(key: string, fallback: number): number {
  try {
    const row = db.prepare('SELECT value FROM app_config WHERE key=?').get(key) as any;
    const n = Number(row?.value);
    return Number.isFinite(n) && n > 0 ? n : fallback;
  } catch {
    return fallback;
  }
}

/** 该账号当前主设备的平台（android / harmony）；拿不到返回空串 */
export function platformOf(userId: string): string {
  try {
    const row = db.prepare(`
      SELECT platform FROM device_sessions
      WHERE user_id=? AND status='active'
      ORDER BY CASE WHEN role='owner' THEN 0 ELSE 1 END, last_seen_at DESC LIMIT 1
    `).get(userId) as any;
    return String(row?.platform || '').toLowerCase();
  } catch {
    return '';
  }
}

export function heartbeatOf(userId: string): number {
  const row = db.prepare(`
    SELECT MAX(last_seen_at) AS v FROM device_sessions
    WHERE user_id=? AND status='active'
  `).get(userId) as any;
  return Number(row?.v) || 0;
}

function specLastTs(spec: DimSpec, userId: string): number {
  const row = db.prepare(spec.sql).get(userId) as any;
  const v = row?.v;
  if (v === null || v === undefined || v === '') return 0;
  return spec.dim === 'calls' ? dateTextToTs(v) : Number(v) || 0;
}

export interface DimState {
  dim: HealthDim;
  label: string;
  lastTs: number;
  gapMs: number;
  verdict: HealthVerdict;
  staleMin: number;
  silentMin: number;
  /** 近 24 小时「白天相邻两点」的最大空窗（仅定位用） */
  maxGapMs: number;
  /** 判定原因：TIME=最后一点太旧 / GAP=白天有长空窗 / ''=正常或不可用 */
  reason: string;
}

/**
 * 白天（08:00–22:00）相邻两点的最大空窗。
 *
 * 为什么光看「最后一点多久前」不够：ROM 冻结定位是**间歇恢复**的 ——
 * 部分设备白天可能连续数小时没有点，之后才恢复零星上报。
 * 如果巡检恰好落在一个新点之后，长空窗会被误判为正常。
 * 所以必须同时看「中间断过多久」。
 *
 * 跨夜的间隔不算：睡觉 8 小时没有点是正常的。
 */
function daytimeMaxGapMs(userId: string, now: number): number {
  const since = now - 24 * 3600_000;
  const rows = db.prepare(
    'SELECT ts FROM location_points WHERE user_id=? AND ts>=? ORDER BY ts ASC',
  ).all(userId, since) as any[];
  // 点太少（刚装、刚起床、当天没出门）不判，避免把「样本不足」当故障
  if (rows.length < 8) return 0;
  const hourOf = (ts: number) => new Date(ts).getHours();
  let maxGap = 0;
  let prev = 0;
  for (const r of rows) {
    const ts = Number(r.ts) || 0;
    if (prev > 0) {
      const h = hourOf(ts);
      const ph = hourOf(prev);
      if (h >= 8 && h < 22 && ph >= 8 && ph < 22) {
        maxGap = Math.max(maxGap, ts - prev);
      }
    }
    prev = ts;
  }
  return maxGap;
}

/** 白天空窗超过这个值就值得看一眼：静止降频是 10 分钟一个点，90 分钟 = 9 个周期都丢了 */
const DAY_GAP_DEGRADED_MS = 90 * 60_000;

/**
 * 单个用户的四个维度状态。`heartbeatTs` 传 0 时现查。
 */
export function userHealth(userId: string, now = Date.now(), heartbeatTs?: number): DimState[] {
  const hb = heartbeatTs === undefined ? heartbeatOf(userId) : heartbeatTs;
  const online = hb > 0 && now - hb <= ONLINE_MS;
  const platform = platformOf(userId);
  return DIM_SPECS.map((spec) => {
    const staleMin = configMin(`health.${spec.dim}.staleMin`, spec.staleMin);
    const silentMin = configMin(`health.${spec.dim}.silentMin`, spec.silentMin);
    const lastTs = specLastTs(spec, userId);
    const gapMs = lastTs > 0 ? Math.max(0, now - lastTs) : -1;
    let verdict: HealthVerdict;
    let reason = '';
    // 平台层面拿不到的数据：不判异常，也不计入告警
    if (spec.skipPlatforms?.includes(platform)) {
      return {
        dim: spec.dim, label: spec.label, lastTs, gapMs, verdict: 'unsupported' as HealthVerdict,
        staleMin, silentMin, maxGapMs: 0, reason: 'PLATFORM',
      };
    }
    if (lastTs <= 0) {
      verdict = 'no_data';
    } else if (gapMs <= staleMin * 60_000) {
      verdict = 'ok';
    } else if (!online) {
      // 设备自己都不在线：停的是手机，不是采集链路。这类不进告警。
      verdict = 'idle';
    } else if (gapMs <= silentMin * 60_000) {
      verdict = 'degraded';
      reason = 'TIME';
    } else {
      verdict = 'silent';
      reason = 'TIME';
    }

    // 定位额外看「白天最长空窗」：间歇恢复的采集不会让 last_ts 变旧，
    // 但一天里断过几小时，对「实时位置」这个产品语义来说已经是坏的。
    let maxGapMs = 0;
    if (spec.dim === 'location' && lastTs > 0 && online) {
      maxGapMs = daytimeMaxGapMs(userId, now);
      if (maxGapMs >= DAY_GAP_DEGRADED_MS && (verdict === 'ok' || verdict === 'degraded')) {
        verdict = verdict === 'ok' ? 'degraded' : verdict;
        reason = reason || 'GAP';
      }
    }

    return { dim: spec.dim, label: spec.label, lastTs, gapMs, verdict, staleMin, silentMin, maxGapMs, reason };
  });
}

function worstOf(states: DimState[]): HealthVerdict {
  const rank: Record<HealthVerdict, number> = { ok: 0, unsupported: 1, idle: 2, no_data: 3, degraded: 4, silent: 5 };
  let worst: HealthVerdict = 'ok';
  for (const s of states) if (rank[s.verdict] > rank[worst]) worst = s.verdict;
  return worst;
}

export interface HealthScanResult {
  users: number;
  degraded: number;
  silent: number;
  transitions: number;
}

/**
 * 扫一遍所有「仍在配对中」的双方，落库并记录状态翻转。
 *
 * 只扫 active pair 里出现过的用户：解绑的人不该继续出现在巡检里，
 * 也不该因为他不用了而天天报警。
 */
export function scanUploadHealth(now = Date.now()): HealthScanResult {
  const pairs = db.prepare(`
    SELECT guardian_id, ward_id FROM pairs WHERE status='active'
  `).all() as any[];
  const ids = new Set<string>();
  for (const p of pairs) {
    if (p.guardian_id) ids.add(String(p.guardian_id));
    if (p.ward_id) ids.add(String(p.ward_id));
  }

  const prevStmt = db.prepare('SELECT verdict FROM upload_health WHERE user_id=? AND dim=?');
  const upsert = db.prepare(`
    INSERT INTO upload_health (user_id, dim, last_ts, heartbeat_ts, verdict, gap_ms, checked_at, max_gap_ms, reason)
    VALUES (?,?,?,?,?,?,?,?,?)
    ON CONFLICT(user_id, dim) DO UPDATE SET
      last_ts = excluded.last_ts,
      heartbeat_ts = excluded.heartbeat_ts,
      verdict = excluded.verdict,
      gap_ms = excluded.gap_ms,
      checked_at = excluded.checked_at,
      max_gap_ms = excluded.max_gap_ms,
      reason = excluded.reason
  `);
  const insertEvent = db.prepare(`
    INSERT INTO upload_health_events (id, user_id, dim, from_verdict, to_verdict, gap_ms, ts)
    VALUES (?,?,?,?,?,?,?)
  `);

  const result: HealthScanResult = { users: 0, degraded: 0, silent: 0, transitions: 0 };

  const tx = db.transaction(() => {
    for (const userId of ids) {
      const hb = heartbeatOf(userId);
      const states = userHealth(userId, now, hb);
      result.users += 1;
      const worst = worstOf(states);
      if (worst === 'degraded') result.degraded += 1;
      if (worst === 'silent') result.silent += 1;

      for (const s of states) {
        const prev = String((prevStmt.get(userId, s.dim) as any)?.verdict || '');
        upsert.run(userId, s.dim, s.lastTs, hb, s.verdict, s.gapMs, now, s.maxGapMs, s.reason);
        // 只在「状态真的翻转」时记一条，避免每 5 分钟刷一行
        if (prev && prev !== s.verdict) {
          insertEvent.run(randomUUID(), userId, s.dim, prev, s.verdict, s.gapMs, now);
          result.transitions += 1;
        }
      }
    }
  });
  tx();

  return result;
}

export interface HealthRow {
  userId: string;
  name: string;
  account: string;
  heartbeatTs: number;
  online: boolean;
  worst: HealthVerdict;
  dims: DimState[];
}

/**
 * 后台用：一次给出所有 active pair 双方的最新状态（直接算，不读缓存表 —
 * 后台是低频访问，实时算比维护一份可能过期的快照可靠）。
 */
export function healthOverview(now = Date.now()): { rows: HealthRow[]; summary: Record<string, number> } {
  const pairs = db.prepare(`
    SELECT p.guardian_id, p.ward_id FROM pairs p WHERE p.status='active'
  `).all() as any[];
  const ids = new Set<string>();
  for (const p of pairs) {
    if (p.guardian_id) ids.add(String(p.guardian_id));
    if (p.ward_id) ids.add(String(p.ward_id));
  }

  const users = db.prepare('SELECT id, name, account FROM users').all() as any[];
  const byId = new Map(users.map((u) => [String(u.id), u]));

  const rows: HealthRow[] = [];
  const summary: Record<string, number> = { ok: 0, degraded: 0, silent: 0, idle: 0, no_data: 0, unsupported: 0 };
  for (const userId of ids) {
    const hb = heartbeatOf(userId);
    const dims = userHealth(userId, now, hb);
    const worst = worstOf(dims);
    summary[worst] = (summary[worst] || 0) + 1;
    rows.push({
      userId,
      name: String(byId.get(userId)?.name || ''),
      account: String(byId.get(userId)?.account || ''),
      heartbeatTs: hb,
      online: hb > 0 && now - hb <= ONLINE_MS,
      worst,
      dims,
    });
  }
  // 严重的排前面：后台第一屏就该看到坏的那几个
  const rank: Record<HealthVerdict, number> = { silent: 0, degraded: 1, no_data: 2, idle: 3, unsupported: 4, ok: 5 };
  rows.sort((a, b) => rank[a.worst] - rank[b.worst]);
  return { rows, summary };
}

/** 最近的状态翻转，后台「数据健康」里当事件流看 */
export function recentHealthEvents(limit = 50): any[] {
  const n = Math.max(1, Math.min(200, limit));
  return db.prepare(`
    SELECT e.*, u.name AS user_name, u.account AS user_account
    FROM upload_health_events e
    LEFT JOIN users u ON u.id = e.user_id
    ORDER BY e.ts DESC LIMIT ?
  `).all(n) as any[];
}

/**
 * 定时巡检：5 分钟一轮。
 *
 * 为什么不是 1 分钟：维度里最细的是「设备状态 15 分钟」，5 分钟已经比它密 3 倍；
 * 再密只会多写表，不会更早发现问题。
 */
export function startUploadHealthJob(): void {
  const everyMs = Math.max(1, Number(process.env.UPLOAD_HEALTH_MINUTES || 5)) * 60 * 1000;

  const run = () => {
    try {
      const r = scanUploadHealth();
      if (r.degraded || r.silent || r.transitions) {
        console.log(
          `[uploadhealth] ${r.users} 人 | 异常 ${r.degraded} / 断供 ${r.silent} | 状态变化 ${r.transitions}`,
        );
      }
    } catch (err) {
      console.error('[uploadhealth] failed', err);
    }
  };

  // 启动后先等 20 秒，避开启动时的数据库迁移与补算
  setTimeout(run, 20_000).unref?.();
  const timer = setInterval(run, everyMs);
  timer.unref?.();
}
