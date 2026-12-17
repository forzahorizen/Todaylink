import { db } from './db';
import { detect, type RawPoint } from './tripdetect';

/**
 * 服务端补算行程 / 停留。
 *
 * 为什么要有这一层：
 * 客户端的行程识别出过版本缺陷（安卓端把 1.0 m/s 的慢速步行判成静止，
 * 一整天走了 6 公里、行程却是 0 段）。修好的安装包装到手机上之前，
 * 报告页的「行程 / 移动距离」会一直是 0。
 *
 * 服务端手里有全量原始点，按同一套算法补算一遍就能立刻显示正确数字，
 * 不必等安装包铺开，也不依赖某一端的实现。
 *
 * 三条硬规则：
 *  1. **只补「客户端一段都没传」的日子**。客户端传过行程的天，以客户端为准，
 *     服务端不插手 —— 否则两端各自一套边界，同一天能看到两种结果。
 *  2. 服务端补出来的行 id 带 `srv_` 前缀，和客户端的 `trip_<date>_<ts>` 区分开，
 *     这样当天数据继续增长时可以整批替换，不会越积越多。
 *  3. 客户端后来补传了真实行程，`/locations/batch` 会把同时间段的 `srv_` 行删掉，
 *     让位给客户端自己的结果。
 */

/** 服务端补算出来的行统一前缀 */
export const SERVER_TRIP_PREFIX = 'srv_trip_';
export const SERVER_STAY_PREFIX = 'srv_stay_';

/** 本地时区的日期键，和客户端 localDate、routes.ts 的 dateKey 同一口径 */
export function dateKey(ts: number): string {
  const d = new Date(ts);
  const p = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`;
}

function dayStartOf(key: string): number {
  const [y, m, d] = key.split('-').map(Number);
  return new Date(y, m - 1, d).getTime();
}

const DAY_MS = 24 * 60 * 60 * 1000;

export interface BackfillStats {
  daysFilled: number;
  trips: number;
  stays: number;
}

/**
 * 给一个用户补算最近 days 天里缺失的行程 / 停留。
 * 返回补了多少，方便打日志。
 *
 * dryRun=true 时只统计不写库（给 scripts/repair-trips.mjs 做演练用）。
 */
export function backfillUser(
  userId: string,
  days = 3,
  now = Date.now(),
  dryRun = false,
): BackfillStats {
  const stats: BackfillStats = { daysFilled: 0, trips: 0, stays: 0 };

  // 只处理有定位点的日期
  const dayKeys = new Set<string>();
  const since = now - days * DAY_MS;
  const rows = db.prepare(
    'SELECT DISTINCT ts FROM location_points WHERE user_id=? AND ts>=? ORDER BY ts DESC',
  ).all(userId, since) as any[];
  for (const r of rows) dayKeys.add(dateKey(r.ts));

  const countClientTrips = db.prepare(`
    SELECT COUNT(*) AS c FROM trips
    WHERE user_id=? AND start_ts>=? AND start_ts<?
      AND id NOT GLOB 'srv_trip_*'
  `);
  const countClientStays = db.prepare(`
    SELECT COUNT(*) AS c FROM stays
    WHERE user_id=? AND arrival_ts>=? AND arrival_ts<?
      AND id NOT GLOB 'srv_stay_*'
  `);
  const dropServerTrips = db.prepare(`
    DELETE FROM trips WHERE user_id=? AND start_ts>=? AND start_ts<?
      AND id GLOB 'srv_trip_*'
  `);
  const dropServerStays = db.prepare(`
    DELETE FROM stays WHERE user_id=? AND arrival_ts>=? AND arrival_ts<?
      AND id GLOB 'srv_stay_*'
  `);
  const insertTrip = db.prepare(`
    INSERT OR REPLACE INTO trips
      (id, user_id, start_ts, end_ts, distance_m, duration_ms, mode, polyline)
    VALUES (?,?,?,?,?,?,?,?)
  `);
  const insertStay = db.prepare(`
    INSERT OR REPLACE INTO stays
      (id, user_id, arrival_ts, departure_ts, lat, lon, radius_m, address)
    VALUES (?,?,?,?,?,?,?,?)
  `);

  for (const key of dayKeys) {
    const start = dayStartOf(key);
    const end = start + DAY_MS;

    // 客户端传过 → 这一天的口径归客户端，服务端不碰
    const clientTrips = Number((countClientTrips.get(userId, start, end) as any)?.c || 0);
    if (clientTrips > 0) continue;

    const points = db.prepare(
      'SELECT ts, lat, lon, accuracy FROM location_points WHERE user_id=? AND ts>=? AND ts<? ORDER BY ts ASC',
    ).all(userId, start, end) as RawPoint[];
    if (points.length < 2) continue;

    const result = detect(key, points);

    if (dryRun) {
      if (result.trips.length > 0) {
        const total = result.trips.reduce((s, t) => s + t.distanceM, 0);
        console.log(`[演练] ${userId.slice(0, 8)} ${key} → ${result.trips.length} 段 / ${Math.round(total)} m`
          + ` / ${result.stays.length} 处停留（点数 ${points.length}）`);
        stats.daysFilled += 1;
        stats.trips += result.trips.length;
        stats.stays += result.stays.length;
      }
      continue;
    }

    const tx = db.transaction(() => {
      dropServerTrips.run(userId, start, end);
      dropServerStays.run(userId, start, end);

      for (const t of result.trips) {
        insertTrip.run(
          SERVER_TRIP_PREFIX + t.id, userId, t.startTs, t.endTs,
          t.distanceM, t.durationMs, t.mode, t.polyline,
        );
      }
      // 停留同理：客户端没传过才补，避免两套边界并存
      const clientStays = Number((countClientStays.get(userId, start, end) as any)?.c || 0);
      if (clientStays === 0) {
        for (const s of result.stays) {
          insertStay.run(
            SERVER_STAY_PREFIX + s.id, userId, s.arrivalTs, s.departureTs,
            s.lat, s.lon, s.radiusM, s.address,
          );
        }
      }
    });
    tx();

    if (result.trips.length > 0) {
      stats.daysFilled += 1;
      stats.trips += result.trips.length;
      if (result.stays.length > 0) stats.stays += result.stays.length;
      console.log(`[tripbackfill] ${userId.slice(0, 8)} ${key} → ${result.trips.length} 段行程 / ${result.stays.length} 处停留`);
    }
  }

  return stats;
}

/** 全部用户补算一遍 */
export function backfillAll(days = 3, now = Date.now(), dryRun = false): BackfillStats {
  const users = db.prepare('SELECT DISTINCT user_id FROM location_points').all() as any[];
  const total: BackfillStats = { daysFilled: 0, trips: 0, stays: 0 };
  for (const u of users) {
    const s = backfillUser(u.user_id, days, now, dryRun);
    total.daysFilled += s.daysFilled;
    total.trips += s.trips;
    total.stays += s.stays;
  }
  return total;
}

/**
 * 定时补算：20 分钟一轮，覆盖最近 3 天。
 *
 * 覆盖 3 天是因为跨零点之后「昨天」还会继续增长点，需要再算一遍；
 * 20 分钟刚好和客户端 15 分钟的维护循环错开，用户不会等太久才看到数字变。
 */
export function startTripBackfillJob(): void {
  const everyMs = Math.max(5, Number(process.env.TRIP_BACKFILL_MINUTES || 20)) * 60 * 1000;
  const days = Math.max(1, Math.min(14, Number(process.env.TRIP_BACKFILL_DAYS || 3)));

  const run = () => {
    try {
      const s = backfillAll(days);
      if (s.daysFilled > 0) {
        console.log(`[tripbackfill] 本轮补齐 ${s.daysFilled} 天 / ${s.trips} 段行程`);
      }
    } catch (err) {
      console.error('[tripbackfill] failed', err);
    }
  };

  // 启动时先跑一轮，重启后立刻有数
  setTimeout(run, 15_000).unref?.();
  const timer = setInterval(run, everyMs);
  timer.unref?.();
}
