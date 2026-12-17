import { db } from './db';

/** 北京时间日期键（yyyy-MM-dd），与客户端 localDate / 日聚合表的键一致 */
function dateKey(ts: number): string {
  const d = new Date(ts);
  const p = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`;
}

/** 按留存天数清理位置、足迹、设备状态与日报告 */
export function startRetentionJob(): void {
  const days = Math.max(1, Number(process.env.RETENTION_DAYS || 30));

  const run = () => {
    const cutoffMs = Date.now() - days * 24 * 60 * 60 * 1000;
    const cutoffDate = dateKey(cutoffMs);
    try {
      db.prepare('DELETE FROM location_points WHERE ts < ?').run(cutoffMs);
      db.prepare('DELETE FROM trips WHERE end_ts < ?').run(cutoffMs);
      db.prepare('DELETE FROM stays WHERE departure_ts < ?').run(cutoffMs);
      db.prepare('DELETE FROM device_status WHERE ts < ?').run(cutoffMs);
      db.prepare('DELETE FROM app_usage_daily WHERE date < ?').run(cutoffDate);
      db.prepare('DELETE FROM unlock_daily WHERE date < ?').run(cutoffDate);
      db.prepare('DELETE FROM call_stats_daily WHERE date < ?').run(cutoffDate);
      db.prepare('DELETE FROM movement_daily WHERE date < ?').run(cutoffDate);
      db.prepare('DELETE FROM location_push_daily WHERE date < ?').run(cutoffDate);
      db.prepare('DELETE FROM pair_codes WHERE expires_at < ? OR used = 1').run(Date.now() - 24 * 60 * 60 * 1000);
      // 操作记录（开关机 / 应用切换）只允许存在 1 天，不跟位置数据的 30 天走
      db.prepare('DELETE FROM device_events WHERE ts < ?').run(Date.now() - 24 * 60 * 60 * 1000);
    } catch (err) {
      console.error('[retention] cleanup failed', err);
    }
  };

  run();
  const timer = setInterval(run, 60 * 60 * 1000);
  timer.unref?.();
}
