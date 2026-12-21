import { db } from './db';
import { cleanupOrphanUploads } from './userData';

/** 北京时间日期键（yyyy-MM-dd），与客户端 localDate / 日聚合表的键一致 */
function dateKey(ts: number): string {
  const d = new Date(ts);
  const p = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`;
}

export interface RetentionResult {
  deleted: Record<string, number>;
  filesRemoved: number;
  cutoffDate: string;
}

/**
 * 统一的留存清理。定时任务与后台「执行清理」共用这一份，避免两边口径漂移。
 *
 * 位置/足迹/设备状态/日聚合按 RETENTION_DAYS；
 * 聊天消息按 MESSAGE_TTL_DAYS（默认 30 天，设 0 可关闭消息 TTL）；
 * 操作记录固定 1 天。
 */
export function runRetentionCleanup(now = Date.now()): RetentionResult {
  const days = Math.max(1, Number(process.env.RETENTION_DAYS || 30));
  const cutoffMs = now - days * 24 * 60 * 60 * 1000;
  const cutoffDate = dateKey(cutoffMs);
  const msgTtlDays = Math.max(0, Number(process.env.MESSAGE_TTL_DAYS ?? 30));
  const messageCutoffMs = msgTtlDays > 0 ? now - msgTtlDays * 24 * 60 * 60 * 1000 : 0;
  const deleted: Record<string, number> = {};

  const tx = db.transaction(() => {
    const del = (name: string, sql: string, param: number | string) => {
      try {
        deleted[name] = db.prepare(sql).run(param).changes;
      } catch (e) {
        deleted[name] = 0;
        console.warn(`[retention] skip ${name}:`, (e as Error).message);
      }
    };
    del('location_points', 'DELETE FROM location_points WHERE ts < ?', cutoffMs);
    del('trips', 'DELETE FROM trips WHERE end_ts < ?', cutoffMs);
    del('stays', 'DELETE FROM stays WHERE departure_ts < ?', cutoffMs);
    del('stay_events', 'DELETE FROM stay_events WHERE ts < ?', cutoffMs);
    del('device_status', 'DELETE FROM device_status WHERE ts < ?', cutoffMs);
    del('device_display_locations', 'DELETE FROM device_display_locations WHERE ts < ?', cutoffMs);
    del('device_events', 'DELETE FROM device_events WHERE ts < ?', now - 24 * 60 * 60 * 1000);
    del('app_usage_daily', 'DELETE FROM app_usage_daily WHERE date < ?', cutoffDate);
    del('unlock_daily', 'DELETE FROM unlock_daily WHERE date < ?', cutoffDate);
    del('call_stats_daily', 'DELETE FROM call_stats_daily WHERE date < ?', cutoffDate);
    del('usage_device_daily', 'DELETE FROM usage_device_daily WHERE date < ?', cutoffDate);
    del('unlock_device_daily', 'DELETE FROM unlock_device_daily WHERE date < ?', cutoffDate);
    del('movement_daily', 'DELETE FROM movement_daily WHERE date < ?', cutoffDate);
    del('location_push_daily', 'DELETE FROM location_push_daily WHERE date < ?', cutoffDate);
    if (messageCutoffMs > 0) del('messages', 'DELETE FROM messages WHERE ts < ?', messageCutoffMs);
    del('pair_codes', 'DELETE FROM pair_codes WHERE expires_at < ? OR used = 1', now - 24 * 60 * 60 * 1000);
    del('sms_codes', 'DELETE FROM sms_codes WHERE expires_at < ?', now);
    // 后台稳定性只保留最近 7 个自然日（含今天）；纯聚合计数，不参与位置留存口径
    del('runtime_health_hourly', 'DELETE FROM runtime_health_hourly WHERE local_date < ?', dateKey(now - 6 * 24 * 60 * 60 * 1000));
  });
  tx();

  const filesRemoved = cleanupOrphanUploads(24 * 60 * 60 * 1000);
  return { deleted, filesRemoved, cutoffDate };
}

/** 按留存天数清理位置、足迹、设备状态、聊天消息与孤立上传文件 */
export function startRetentionJob(): void {
  const run = () => {
    try {
      const r = runRetentionCleanup();
      const total = Object.values(r.deleted).reduce((a, b) => a + b, 0);
      if (total || r.filesRemoved) {
        console.log(`[retention] cleanup ${total} rows, ${r.filesRemoved} orphan files (cutoff ${r.cutoffDate})`);
      }
    } catch (err) {
      console.error('[retention] cleanup failed', err);
    }
  };

  run();
  const timer = setInterval(run, 60 * 60 * 1000);
  timer.unref?.();
}
