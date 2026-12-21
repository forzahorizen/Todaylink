// SPDX-License-Identifier: AGPL-3.0-only
/**
 * 后台运行稳定性（小时桶）。
 *
 * 只存聚合计数：断开次数、上传尝试/失败次数、已观测与未响应秒数。
 * 不存位置、聊天内容、原始日志或截图；设备只写自己会话对应的 device_id。
 */
import { Router } from 'express';
import { db, nowMs } from './db';
import { requireAuth, userIdOf, AuthedRequest } from './auth';
import { activePartnerIds } from './pairs';
import { getDeviceLastSeen } from './presence';
import {
  RUNTIME_RULES,
  judgeRuntimeHour,
  summarizeRuntime,
  type RuntimeStatus,
  type RuntimeSummary,
} from './runtimeRules';

export { RUNTIME_RULES } from './runtimeRules';

const DATE_RE = /^\d{4}-\d{2}-\d{2}$/;
const DAY_MS = 24 * 60 * 60 * 1000;
/** 保留今天 + 过去 6 天，共 7 个自然日；与 retention 清理口径一致 */
export const RUNTIME_RETENTION_DAYS = 7;

db.exec(`
CREATE TABLE IF NOT EXISTS runtime_health_hourly (
  user_id TEXT NOT NULL,
  device_id TEXT NOT NULL,
  local_date TEXT NOT NULL,
  hour INTEGER NOT NULL,
  tz_offset_minutes INTEGER NOT NULL DEFAULT 480,
  platform TEXT NOT NULL DEFAULT '',
  app_version TEXT NOT NULL DEFAULT '',
  observed_sec INTEGER NOT NULL DEFAULT 0,
  disconnect_count INTEGER NOT NULL DEFAULT 0,
  upload_attempts INTEGER NOT NULL DEFAULT 0,
  upload_failed INTEGER NOT NULL DEFAULT 0,
  unresponsive_sec INTEGER NOT NULL DEFAULT 0,
  finalized INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL DEFAULT 0,
  synced_at INTEGER NOT NULL,
  PRIMARY KEY (user_id, device_id, local_date, hour)
);
CREATE INDEX IF NOT EXISTS idx_runtime_health_date ON runtime_health_hourly(local_date, user_id);
CREATE TABLE IF NOT EXISTS runtime_health_devices (
  user_id TEXT NOT NULL,
  device_id TEXT NOT NULL,
  monitoring_active INTEGER NOT NULL DEFAULT 1,
  last_report_at INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (user_id, device_id)
);
`);

function pad2(n: number): string {
  return String(n).padStart(2, '0');
}

function clampInt(value: unknown, min: number, max: number, fallback = 0): number {
  const n = Number(value);
  if (!Number.isFinite(n)) return fallback;
  return Math.min(max, Math.max(min, Math.floor(n)));
}

function cleanText(value: unknown, maxLen: number): string {
  return String(value == null ? '' : value).replace(/[\u0000-\u001f\u007f]/g, '').trim().slice(0, maxLen);
}

function shiftMs(ts: number, tzOffsetMinutes: number): number {
  return ts + tzOffsetMinutes * 60_000;
}

/** 某时区偏移下的本地日期 YYYY-MM-DD */
export function runtimeDateKey(ts = nowMs(), tzOffsetMinutes = 480): string {
  const d = new Date(shiftMs(ts, tzOffsetMinutes));
  return `${d.getUTCFullYear()}-${pad2(d.getUTCMonth() + 1)}-${pad2(d.getUTCDate())}`;
}

/** 某时区偏移下的本地小时 0..23 */
export function runtimeHourOf(ts = nowMs(), tzOffsetMinutes = 480): number {
  return new Date(shiftMs(ts, tzOffsetMinutes)).getUTCHours();
}

function hourLabel(hour: number): string {
  return `${pad2(hour)}:00–${pad2(hour + 1)}:00`;
}

interface RuntimeRow {
  user_id: string;
  device_id: string;
  local_date: string;
  hour: number;
  tz_offset_minutes: number;
  platform: string;
  app_version: string;
  observed_sec: number;
  disconnect_count: number;
  upload_attempts: number;
  upload_failed: number;
  unresponsive_sec: number;
  finalized: number;
  updated_at: number;
  synced_at: number;
}

export interface RuntimeHourDto {
  hour: number;
  label: string;
  status: RuntimeStatus;
  observedSec: number;
  disconnectCount: number;
  uploadAttempts: number;
  uploadFailed: number;
  unresponsiveSec: number;
  ratio: number;
  triggers: { disconnect: boolean; upload: boolean; unresponsive: boolean };
  finalized: boolean;
  isCurrent: boolean;
  updatedAt: number;
}

export interface RuntimeSideDto {
  available: boolean;
  userId?: string;
  deviceId?: string;
  deviceName: string;
  platform: string;
  appVersion: string;
  greenHours: number;
  amberHours: number;
  redHours: number;
  completedHours: number;
  rate: number | null;
  reviewedAt: number;
  updatedAt: number;
  hours: RuntimeHourDto[];
}

interface DeviceInfo {
  deviceId: string;
  deviceName: string;
  platform: string;
  appVersion: string;
}

function primaryDeviceOf(userId: string): DeviceInfo | null {
  const row = db.prepare(`
    SELECT device_id, device_name, platform, client_version
    FROM device_sessions
    WHERE user_id=? AND status='active'
    ORDER BY CASE WHEN role='owner' THEN 0 ELSE 1 END, last_seen_at DESC
    LIMIT 1
  `).get(userId) as any;
  if (!row || !row.device_id) return null;
  return {
    deviceId: String(row.device_id),
    deviceName: String(row.device_name || '手机'),
    platform: String(row.platform || ''),
    appVersion: String(row.client_version || ''),
  };
}

function deviceInfoOf(userId: string, deviceId: string): DeviceInfo {
  if (!deviceId) return { deviceId: '', deviceName: '未知设备', platform: '', appVersion: '' };
  const row = db.prepare(`
    SELECT device_name, platform, client_version
    FROM device_sessions
    WHERE user_id=? AND device_id=?
    ORDER BY last_seen_at DESC LIMIT 1
  `).get(userId, deviceId) as any;
  return {
    deviceId,
    deviceName: String(row?.device_name || '手机'),
    platform: String(row?.platform || ''),
    appVersion: String(row?.client_version || ''),
  };
}

function rowsOf(userId: string, deviceId: string, date: string): RuntimeRow[] {
  if (!deviceId) return [];
  return db.prepare(`
    SELECT * FROM runtime_health_hourly
    WHERE user_id=? AND device_id=? AND local_date=?
    ORDER BY hour ASC
  `).all(userId, deviceId, date) as RuntimeRow[];
}

function dateStartMs(date: string, tzOffsetMinutes: number): number {
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(date);
  if (!m) return 0;
  return Date.UTC(Number(m[1]), Number(m[2]) - 1, Number(m[3])) - tzOffsetMinutes * 60_000;
}

/** 服务端最后见到这台设备的时间：数据库会话心跳与进程内在线的较大值 */
function serverLastSeenOf(userId: string, deviceId: string): number {
  if (!deviceId) return 0;
  let ts = 0;
  try {
    const row = db.prepare(
      'SELECT last_seen_at FROM device_sessions WHERE user_id=? AND device_id=? ORDER BY last_seen_at DESC LIMIT 1',
    ).get(userId, deviceId) as any;
    ts = Number(row?.last_seen_at) || 0;
  } catch { /* 测试库无会话表时忽略，只依赖已上报桶 */ }
  return Math.max(ts, getDeviceLastSeen(userId, deviceId));
}

/** 该设备最近一次健康摘要同步（不限日期，跨零点仍能判断设备是否已失联） */
function lastHealthSyncOf(userId: string, deviceId: string): number {
  if (!deviceId) return 0;
  try {
    const row = db.prepare(
      'SELECT MAX(synced_at) AS v FROM runtime_health_hourly WHERE user_id=? AND device_id=?',
    ).get(userId, deviceId) as any;
    return Number(row?.v) || 0;
  } catch {
    return 0;
  }
}

interface RuntimeDeviceState {
  monitoring_active: number;
  last_report_at: number;
  updated_at: number;
}

export function deviceStateOf(userId: string, deviceId: string): RuntimeDeviceState | undefined {
  if (!deviceId) return undefined;
  try {
    return db.prepare(
      'SELECT monitoring_active, last_report_at, updated_at FROM runtime_health_devices WHERE user_id=? AND device_id=?',
    ).get(userId, deviceId) as RuntimeDeviceState | undefined;
  } catch {
    return undefined;
  }
}

function saveDeviceState(
  userId: string,
  deviceId: string,
  monitoringActive: boolean,
  lastReportAt: number,
  now: number,
): void {
  if (!deviceId) return;
  db.prepare(`
    INSERT INTO runtime_health_devices (user_id, device_id, monitoring_active, last_report_at, updated_at)
    VALUES (?,?,?,?,?)
    ON CONFLICT(user_id, device_id) DO UPDATE SET
      monitoring_active=excluded.monitoring_active,
      last_report_at=excluded.last_report_at,
      updated_at=excluded.updated_at
  `).run(userId, deviceId, monitoringActive ? 1 : 0, lastReportAt, now);
}

/**
 * 兼容 1.5.8 之前没有设备状态表的旧数据：用最后一个小时桶的已观测时长估算最后有效信号。
 * 小时桶的 observed_sec 是该小时已观测秒数，结束点约为 小时起点 + observed_sec。
 */
export function legacyLastBucketEndOf(userId: string, deviceId: string): number {
  if (!deviceId) return 0;
  try {
    const rows = db.prepare(`
      SELECT local_date, hour, tz_offset_minutes, observed_sec
      FROM runtime_health_hourly
      WHERE user_id=? AND device_id=?
      ORDER BY local_date DESC, hour DESC LIMIT 48
    `).all(userId, deviceId) as any[];
    let last = 0;
    for (const row of rows) {
      const observed = clampInt(row.observed_sec, 0, 3600);
      if (observed <= 0) continue;
      const tz = clampInt(row.tz_offset_minutes, -720, 840, 480);
      const start = dateStartMs(String(row.local_date), tz) + Number(row.hour) * 3_600_000;
      last = Math.max(last, start + observed * 1000);
    }
    return last;
  } catch {
    return 0;
  }
}

/** 最近 7 个自然日（含今天），倒序 */
export function recentRuntimeDates(now = nowMs(), tzOffsetMinutes = 480): string[] {
  return Array.from({ length: RUNTIME_RETENTION_DAYS }, (_, i) =>
    runtimeDateKey(now - i * DAY_MS, tzOffsetMinutes),
  );
}

/**
 * 组装一个账号 × 一台设备某天的 24 小时 DTO。
 * 未来小时 = future；过去但没上报 = gray（不伪装成正常）；当前小时按已上报累计值实时判定。
 */
export function buildRuntimeSide(
  userId: string,
  device: DeviceInfo,
  date: string,
  now = nowMs(),
  tzOffsetMinutes = 480,
  includeIds = false,
): RuntimeSideDto {
  const rows = rowsOf(userId, device.deviceId, date);
  const rowByHour = new Map<number, RuntimeRow>();
  for (const row of rows) rowByHour.set(Number(row.hour), row);
  const today = runtimeDateKey(now, tzOffsetMinutes);
  const currentHour = runtimeHourOf(now, tzOffsetMinutes);
  const isToday = date === today;
  const isPastDate = date < today;

  let releasedPlatform = device.platform;
  let releasedVersion = device.appVersion;
  let updatedAt = 0;
  const deviceState = deviceStateOf(userId, device.deviceId);
  let lastSyncedAt = Math.max(lastHealthSyncOf(userId, device.deviceId), Number(deviceState?.last_report_at) || 0);
  const monitoringActive = deviceState ? Number(deviceState.monitoring_active) === 1 : lastSyncedAt > 0;
  const hours: RuntimeHourDto[] = [];

  for (let hour = 0; hour < 24; hour += 1) {
    const row = rowByHour.get(hour);
    const isFuture = !row && (isPastDate ? false : !isToday || hour > currentHour);
    const isCurrent = isToday && hour === currentHour;
    if (!row || Number(row.observed_sec) <= 0) {
      hours.push({
        hour,
        label: hourLabel(hour),
        status: isFuture ? 'future' : 'gray',
        observedSec: 0,
        disconnectCount: 0,
        uploadAttempts: 0,
        uploadFailed: 0,
        unresponsiveSec: 0,
        ratio: 0,
        triggers: { disconnect: false, upload: false, unresponsive: false },
        finalized: false,
        isCurrent,
        updatedAt: Number(row?.updated_at || 0),
      });
      continue;
    }
    if (Number(row.finalized) === 1 && row.tz_offset_minutes != null) {
      // finalized 的桶以其上报时区为准；仅用于展示，当前小时由请求时区判定
    }
    releasedPlatform = String(row.platform || releasedPlatform);
    releasedVersion = String(row.app_version || releasedVersion);
    updatedAt = Math.max(updatedAt, Number(row.updated_at) || 0);
    lastSyncedAt = Math.max(lastSyncedAt, Number(row.synced_at) || 0);
    const observedSec = clampInt(row.observed_sec, 0, 3600);
    const unresponsiveSec = clampInt(row.unresponsive_sec, 0, observedSec);
    const counters = {
      observedSec,
      disconnectCount: clampInt(row.disconnect_count, 0, 1_000_000),
      uploadAttempts: clampInt(row.upload_attempts, 0, 10_000_000),
      uploadFailed: clampInt(row.upload_failed, 0, 10_000_000),
      unresponsiveSec,
    };
    const judged = judgeRuntimeHour(counters);
    const pastHour = isPastDate || (isToday && hour < currentHour);
    hours.push({
      hour,
      label: hourLabel(hour),
      status: judged.status,
      ...counters,
      ratio: Number(judged.ratio.toFixed(4)),
      triggers: judged.triggers,
      finalized: !isCurrent && (Number(row.finalized) === 1 || pastHour),
      isCurrent,
      updatedAt: Number(row.updated_at) || 0,
    });
  }

  /*
   * 对方设备被系统冻结 / 断网 / 关机后，它自己无法再上报后面的桶。
   * 服务端用「最后见到它」的时刻补推未响应：最后有效信号之后超过宽限期仍未恢复，
   * 超过宽限期的这部分时长记为未响应，并随当前时间实时增长。
   * 设备恢复并补传真实聚合后，MAX 合并会自然与这里对齐。
   * 只在设备会话仍 active 时才有意义；用户主动暂停/退出登录后客户端仍会定时同步快照，
   * lastSyncedAt 会持续刷新，因此不会被误算成未响应。
   */
  const lastKnown = Math.min(now, Math.max(lastSyncedAt, serverLastSeenOf(userId, device.deviceId)));
  if (monitoringActive && lastSyncedAt > 0 && lastKnown > 0 && now > lastKnown) {
    const grace = RUNTIME_RULES.heartbeatGraceMs;
    const unresponsiveStart = lastKnown + grace;
    const dayStart = dateStartMs(date, tzOffsetMinutes);
    const dayEnd = dayStart + DAY_MS;
    const synthStart = Math.max(lastKnown, dayStart);
    const synthEnd = Math.min(now, dayEnd);
    if (synthEnd > synthStart) {
      for (const h of hours) {
        const hourStart = dayStart + h.hour * 3_600_000;
        const hourEnd = hourStart + 3_600_000;
        const from = Math.max(hourStart, synthStart);
        const to = Math.min(hourEnd, synthEnd);
        if (to <= from) continue;
        const addObservedMs = to - from;
        const addUnresponsiveMs = Math.max(0, to - Math.max(from, unresponsiveStart));
        if (addObservedMs <= 0) continue;
        const observedSec = Math.min(3600, h.observedSec + Math.round(addObservedMs / 1000));
        if (observedSec <= 0) continue;
        const unresponsiveSec = Math.min(observedSec, h.unresponsiveSec + Math.round(addUnresponsiveMs / 1000));
        const judged = judgeRuntimeHour({
          observedSec,
          disconnectCount: h.disconnectCount,
          uploadAttempts: h.uploadAttempts,
          uploadFailed: h.uploadFailed,
          unresponsiveSec,
        });
        h.status = judged.status;
        h.observedSec = observedSec;
        h.unresponsiveSec = unresponsiveSec;
        h.ratio = Number(judged.ratio.toFixed(4));
        h.triggers = judged.triggers;
        h.finalized = !h.isCurrent && (isPastDate || h.hour < currentHour);
        if (!h.updatedAt) h.updatedAt = lastKnown;
        updatedAt = Math.max(updatedAt, lastKnown);
      }
    }
  }

  const summary: RuntimeSummary = summarizeRuntime(hours);
  const side: RuntimeSideDto = {
    available: rows.some((row) => Number(row.observed_sec) > 0),
    deviceName: device.deviceName,
    platform: releasedPlatform,
    appVersion: releasedVersion,
    greenHours: summary.greenHours,
    amberHours: summary.amberHours,
    redHours: summary.redHours,
    completedHours: summary.completedHours,
    rate: summary.rate,
    reviewedAt: now,
    updatedAt,
    hours,
  };
  if (includeIds) {
    side.userId = userId;
    side.deviceId = device.deviceId;
  }
  return side;
}

export interface RuntimeReportResult {
  accepted: number;
  rejected: number;
  date: string;
}

/**
 * 设备从上一轮有效信号到本次上报之间消失了：把这段离线补写成小时桶并落库。
 *
 * 为什么不只靠读时推算：设备恢复上报后 last_report_at 会刷新；如果不落库，
 * 之前空白的小时会永远空白。这里按宽限期把尾部计为未响应，和已有桶用 MAX 合并；
 * 客户端自己补传的累计值随后按 MAX 合并，两边不会相互覆盖成更小值。
 */
function synthesizeRuntimeGap(
  userId: string,
  deviceId: string,
  from: number,
  to: number,
  tzOffsetMinutes: number,
  platform: string,
  appVersion: string,
  now: number,
): void {
  if (!userId || !deviceId || from <= 0 || to <= from) return;
  const grace = RUNTIME_RULES.heartbeatGraceMs;
  const unresponsiveStart = from + grace;
  const localToday = runtimeDateKey(now, tzOffsetMinutes);
  const currentHour = runtimeHourOf(now, tzOffsetMinutes);
  const getExisting = db.prepare(`
    SELECT observed_sec, unresponsive_sec FROM runtime_health_hourly
    WHERE user_id=? AND device_id=? AND local_date=? AND hour=?
  `);
  const upsertGap = db.prepare(`
    INSERT INTO runtime_health_hourly
      (user_id, device_id, local_date, hour, tz_offset_minutes, platform, app_version,
       observed_sec, disconnect_count, upload_attempts, upload_failed, unresponsive_sec,
       finalized, updated_at, synced_at)
    VALUES (?,?,?,?,?,?,?,?,0,0,0,?,?,?,?)
    ON CONFLICT(user_id, device_id, local_date, hour) DO UPDATE SET
      tz_offset_minutes=excluded.tz_offset_minutes,
      platform=CASE WHEN excluded.platform<>'' THEN excluded.platform ELSE runtime_health_hourly.platform END,
      app_version=CASE WHEN excluded.app_version<>'' THEN excluded.app_version ELSE runtime_health_hourly.app_version END,
      observed_sec=MAX(runtime_health_hourly.observed_sec, excluded.observed_sec),
      unresponsive_sec=MAX(runtime_health_hourly.unresponsive_sec, excluded.unresponsive_sec),
      finalized=MAX(runtime_health_hourly.finalized, excluded.finalized),
      updated_at=MAX(runtime_health_hourly.updated_at, excluded.updated_at),
      synced_at=excluded.synced_at
  `);

  let cursor = from;
  let guard = 0;
  while (cursor < to && guard < 24 * 9) {
    guard += 1;
    const date = runtimeDateKey(cursor, tzOffsetMinutes);
    const hour = runtimeHourOf(cursor, tzOffsetMinutes);
    const hourStart = dateStartMs(date, tzOffsetMinutes) + hour * 3_600_000;
    const hourEnd = hourStart + 3_600_000;
    const segEnd = Math.min(to, hourEnd);
    const gapObserved = Math.max(0, Math.round((segEnd - cursor) / 1000));
    const gapUnresponsive = Math.max(
      0,
      Math.round((Math.min(segEnd, to) - Math.max(cursor, unresponsiveStart)) / 1000),
    );
    if (gapObserved > 0) {
      const existing = getExisting.get(userId, deviceId, date, hour) as any;
      const observedSec = Math.min(3600, (Number(existing?.observed_sec) || 0) + gapObserved);
      const unresponsiveSec = Math.min(
        observedSec,
        (Number(existing?.unresponsive_sec) || 0) + gapUnresponsive,
      );
      const finalized = date < localToday || (date === localToday && hour < currentHour);
      upsertGap.run(
        userId,
        deviceId,
        date,
        hour,
        tzOffsetMinutes,
        platform,
        appVersion,
        observedSec,
        unresponsiveSec,
        finalized ? 1 : 0,
        from,
        now,
      );
    }
    cursor = segEnd;
  }
}

/**
 * 设备上报：只写当前会话设备自己的桶，累计值按 MAX 合并，迟到的旧快照不会倒推。
 */
export function ingestRuntimeReport(
  userId: string,
  deviceId: string,
  buckets: unknown,
  opts: { platform?: string; appVersion?: string; tzOffsetMinutes?: number; monitoringActive?: boolean } = {},
  now = nowMs(),
): RuntimeReportResult {
  const list = Array.isArray(buckets) ? buckets.slice(0, 72) : [];
  const result: RuntimeReportResult = { accepted: 0, rejected: 0, date: runtimeDateKey(now) };
  if (!deviceId) return result;

  const fallbackTz = clampInt(opts.tzOffsetMinutes, -720, 840, 480);
  const platform = cleanText(opts.platform, 24).toLowerCase();
  const appVersion = cleanText(opts.appVersion, 32);
  const currentActive = opts.monitoringActive !== false;

  const upsert = db.prepare(`
    INSERT INTO runtime_health_hourly
      (user_id, device_id, local_date, hour, tz_offset_minutes, platform, app_version,
       observed_sec, disconnect_count, upload_attempts, upload_failed, unresponsive_sec,
       finalized, updated_at, synced_at)
    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
    ON CONFLICT(user_id, device_id, local_date, hour) DO UPDATE SET
      tz_offset_minutes=excluded.tz_offset_minutes,
      platform=CASE WHEN excluded.platform<>'' THEN excluded.platform ELSE runtime_health_hourly.platform END,
      app_version=CASE WHEN excluded.app_version<>'' THEN excluded.app_version ELSE runtime_health_hourly.app_version END,
      observed_sec=MAX(runtime_health_hourly.observed_sec, excluded.observed_sec),
      disconnect_count=MAX(runtime_health_hourly.disconnect_count, excluded.disconnect_count),
      upload_attempts=MAX(runtime_health_hourly.upload_attempts, excluded.upload_attempts),
      upload_failed=MAX(runtime_health_hourly.upload_failed, excluded.upload_failed),
      unresponsive_sec=MAX(runtime_health_hourly.unresponsive_sec, excluded.unresponsive_sec),
      finalized=MAX(runtime_health_hourly.finalized, excluded.finalized),
      updated_at=MAX(runtime_health_hourly.updated_at, excluded.updated_at),
      synced_at=excluded.synced_at
  `);

  const tx = db.transaction(() => {
    const previous = deviceStateOf(userId, deviceId);
    const previousActive = previous ? Number(previous.monitoring_active) === 1 : true;
    const previousAt = previous && Number(previous.last_report_at) > 0
      ? Number(previous.last_report_at)
      : legacyLastBucketEndOf(userId, deviceId);
    if (currentActive && previousActive && previousAt > 0 && now - previousAt > RUNTIME_RULES.heartbeatGraceMs) {
      synthesizeRuntimeGap(userId, deviceId, previousAt, now, fallbackTz, platform, appVersion, now);
    }
    const minDate = runtimeDateKey(now - 3 * DAY_MS, fallbackTz);
    const maxDate = runtimeDateKey(now + DAY_MS, fallbackTz);
    for (const raw of list) {
      if (!raw || typeof raw !== 'object') {
        result.rejected += 1;
        continue;
      }
      const item = raw as Record<string, unknown>;
      const date = cleanText(item.date, 10);
      const hour = Number(item.hour);
      if (!DATE_RE.test(date) || !Number.isInteger(hour) || hour < 0 || hour > 23 || date < minDate || date > maxDate) {
        result.rejected += 1;
        continue;
      }
      const tz = clampInt(item.tzOffsetMinutes ?? fallbackTz, -720, 840, fallbackTz);
      const observedSec = clampInt(item.observedSec, 0, 3600);
      const attempts = clampInt(item.uploadAttempts, 0, 1_000_000);
      const failed = clampInt(item.uploadFailed, 0, attempts);
      const disconnectCount = clampInt(item.disconnectCount, 0, 1_000_000);
      const unresponsiveSec = clampInt(item.unresponsiveSec, 0, observedSec);
      const updatedAtRaw = Number(item.updatedAt);
      const updatedAt = Number.isFinite(updatedAtRaw) && updatedAtRaw > 0
        ? Math.min(now + 5 * 60_000, Math.max(0, Math.floor(updatedAtRaw)))
        : now;
      const localToday = runtimeDateKey(now, tz);
      const localHour = runtimeHourOf(now, tz);
      const reportedFinalized = item.finalized === true || Number(item.finalized) === 1;
      // 当前小时 / 未来小时一律不封桶，避免设备时钟或客户端 bug 把进行中的小时算进稳定率
      const finalized = reportedFinalized && !(date === localToday && hour >= localHour);
      upsert.run(
        userId,
        deviceId,
        date,
        hour,
        tz,
        platform,
        appVersion,
        observedSec,
        disconnectCount,
        attempts,
        failed,
        unresponsiveSec,
        finalized ? 1 : 0,
        updatedAt,
        now,
      );
      result.accepted += 1;
    }
    // 即使本轮没有可接受的桶（比如第一次启动还没观测满 1 秒），也要记录设备在线状态；
    // 之后若设备失联，服务端才能按 last_report_at 补推未响应。
    saveDeviceState(userId, deviceId, currentActive, now, now);
  });
  tx();
  return result;
}

export interface RuntimeUserOverview {
  date: string;
  serverNow: number;
  currentHour: number;
  tzOffsetMinutes: number;
  self: RuntimeSideDto;
  peer: (RuntimeSideDto & { userId?: string; deviceName?: string }) | null;
}

/** App 端读取：自己当前会话设备 + 唯一 active 配对对方的主设备 */
export function userRuntimeOverview(
  userId: string,
  currentDeviceId: string,
  date: string,
  tzOffsetMinutes = 480,
  now = nowMs(),
): RuntimeUserOverview {
  const tz = clampInt(tzOffsetMinutes, -720, 840, 480);
  const selfDevice = deviceInfoOf(userId, currentDeviceId || primaryDeviceOf(userId)?.deviceId || '');
  if (!selfDevice.deviceId) {
    const primary = primaryDeviceOf(userId);
    if (primary) Object.assign(selfDevice, primary);
  }
  const self = buildRuntimeSide(userId, selfDevice, date, now, tz, false);

  const partnerIds = activePartnerIds(userId);
  const partnerId = partnerIds[0] || '';
  let peer: RuntimeUserOverview['peer'] = null;
  if (partnerId) {
    const peerDevice = primaryDeviceOf(partnerId) || { deviceId: '', deviceName: '对方设备', platform: '', appVersion: '' };
    peer = buildRuntimeSide(partnerId, peerDevice, date, now, tz, false);
  }
  return {
    date,
    serverNow: now,
    currentHour: runtimeHourOf(now, tz),
    tzOffsetMinutes: tz,
    self,
    peer,
  };
}

export interface RuntimeAdminRow {
  uid: string;
  name: string;
  account: string;
  deviceId: string;
  deviceName: string;
  platform: string;
  appVersion: string;
  available: boolean;
  rate: number | null;
  greenHours: number;
  amberHours: number;
  redHours: number;
  completedHours: number;
  updatedAt: number;
  hours: RuntimeHourDto[];
}

export interface RuntimeAdminOverview {
  date: string;
  today: string;
  dates: string[];
  retentionDays: number;
  generatedAt: number;
  rules: typeof RUNTIME_RULES;
  summary: {
    accounts: number;
    devices: number;
    reported: number;
    greenHours: number;
    amberHours: number;
    redHours: number;
    currentRed: number;
    currentAmber: number;
  };
  users: RuntimeAdminRow[];
}

/** 管理后台读取：全部未注销账号的主设备 × 当天 24 小时（北京时区口径） */
export function adminRuntimeOverview(now = nowMs(), date = runtimeDateKey(now, 480)): RuntimeAdminOverview {
  const tz = 480;
  const today = runtimeDateKey(now, tz);
  const dates = recentRuntimeDates(now, tz);
  // 只允许查看保留窗口内的日期；非法/过期/未来日期统一回落到今天，避免空白页
  const selectedDate = dates.includes(date) ? date : today;
  const users = db.prepare(`
    SELECT id, name, account FROM users
    WHERE status IS NULL OR status NOT IN ('deleted')
    ORDER BY created_at ASC
  `).all() as any[];
  const rows: RuntimeAdminRow[] = [];
  let greenHours = 0;
  let amberHours = 0;
  let redHours = 0;
  let currentRed = 0;
  let currentAmber = 0;
  let reported = 0;

  for (const u of users) {
    const device = primaryDeviceOf(String(u.id));
    const info: DeviceInfo = device || { deviceId: '', deviceName: '未绑定设备', platform: '', appVersion: '' };
    const side = buildRuntimeSide(String(u.id), info, selectedDate, now, tz, false);
    const row: RuntimeAdminRow = {
      uid: String(u.id),
      name: String(u.name || ''),
      account: String(u.account || ''),
      deviceId: info.deviceId,
      deviceName: info.deviceName,
      platform: side.platform,
      appVersion: side.appVersion,
      available: side.available,
      rate: side.rate,
      greenHours: side.greenHours,
      amberHours: side.amberHours,
      redHours: side.redHours,
      completedHours: side.completedHours,
      updatedAt: side.updatedAt,
      hours: side.hours,
    };
    rows.push(row);
    if (side.available) reported += 1;
    greenHours += side.greenHours;
    amberHours += side.amberHours;
    redHours += side.redHours;
    currentRed += side.hours.filter((h) => h.isCurrent && h.status === 'red').length;
    currentAmber += side.hours.filter((h) => h.isCurrent && h.status === 'amber').length;
  }

  // 有异常/提醒的账号排前面，方便管理员先看需要处理的
  rows.sort((a, b) => {
    const score = (r: RuntimeAdminRow) => (r.available ? 0 : 2) + (r.available && (r.redHours > 0 || r.hours.some((h) => h.isCurrent && h.status === 'red')) ? 0 : r.available && (r.amberHours > 0 || r.hours.some((h) => h.isCurrent && h.status === 'amber')) ? 1 : 2);
    return score(a) - score(b) || a.name.localeCompare(b.name, 'zh-CN');
  });

  return {
    date: selectedDate,
    today,
    dates,
    retentionDays: RUNTIME_RETENTION_DAYS,
    generatedAt: now,
    rules: RUNTIME_RULES,
    summary: {
      accounts: users.length,
      devices: rows.filter((r) => r.deviceId).length,
      reported,
      greenHours,
      amberHours,
      redHours,
      currentRed,
      currentAmber,
    },
    users: rows,
  };
}

/**
 * 启动时的一次性兼容修复：1.5.8 已有小时桶但还没有设备状态表。
 * 旧数据里如果最后一条记录停在很久之前，说明设备曾离线；用最后桶结束点补写
 * 离线时段并建立设备状态，避免升级后页面仍把缺失小时显示成空白。
 * 已有 runtime_health_devices 记录的设备不会重复处理。
 */
export function repairLegacyRuntimeGaps(now = nowMs()): { devices: number; repaired: number } {
  const rows = db.prepare(`
    SELECT h.user_id, h.device_id, MAX(h.tz_offset_minutes) AS tz,
           MAX(h.platform) AS platform, MAX(h.app_version) AS app_version
    FROM runtime_health_hourly h
    LEFT JOIN runtime_health_devices d
      ON d.user_id=h.user_id AND d.device_id=h.device_id
    WHERE d.user_id IS NULL
    GROUP BY h.user_id, h.device_id
  `).all() as any[];
  const insertMissing = db.prepare(`
    INSERT INTO runtime_health_hourly
      (user_id, device_id, local_date, hour, tz_offset_minutes, platform, app_version,
       observed_sec, disconnect_count, upload_attempts, upload_failed, unresponsive_sec,
       finalized, updated_at, synced_at)
    VALUES (?,?,?,?,?,?,?,3600,0,0,0,3600,1,?,?)
    ON CONFLICT(user_id, device_id, local_date, hour) DO UPDATE SET
      observed_sec=MAX(runtime_health_hourly.observed_sec, excluded.observed_sec),
      unresponsive_sec=MAX(runtime_health_hourly.unresponsive_sec, excluded.unresponsive_sec),
      finalized=MAX(runtime_health_hourly.finalized, excluded.finalized),
      synced_at=excluded.synced_at
  `);
  let repaired = 0;
  for (const row of rows) {
    const userId = String(row.user_id || '');
    const deviceId = String(row.device_id || '');
    if (!userId || !deviceId) continue;
    const tz = clampInt(row.tz, -720, 840, 480);
    const platform = cleanText(row.platform, 24).toLowerCase();
    const appVersion = cleanText(row.app_version, 32);
    // 补齐两条已上报小时之间整小时缺失的时段（例如 23 点上报后直接跳到次日 13 点）
    const observedRows = db.prepare(`
      SELECT local_date, hour, updated_at FROM runtime_health_hourly
      WHERE user_id=? AND device_id=? AND observed_sec>0
      ORDER BY local_date ASC, hour ASC
    `).all(userId, deviceId) as any[];
    const hourIndex = (date: string, hour: number): number =>
      Math.floor((dateStartMs(date, tz) + hour * 3_600_000) / 3_600_000);
    for (let i = 1; i < observedRows.length; i += 1) {
      const prev = observedRows[i - 1];
      const next = observedRows[i];
      const prevIdx = hourIndex(String(prev.local_date), Number(prev.hour));
      const nextIdx = hourIndex(String(next.local_date), Number(next.hour));
      if (nextIdx <= prevIdx + 1) continue;
      for (let idx = prevIdx + 1; idx < nextIdx; idx += 1) {
        const hourStart = idx * 3_600_000;
        insertMissing.run(
          userId,
          deviceId,
          runtimeDateKey(hourStart, tz),
          runtimeHourOf(hourStart, tz),
          tz,
          platform,
          appVersion,
          Number(prev.updated_at) || now,
          now,
        );
      }
      repaired += 1;
    }
    const previousAt = legacyLastBucketEndOf(userId, deviceId);
    if (previousAt > 0 && now - previousAt > RUNTIME_RULES.heartbeatGraceMs) {
      const tx = db.transaction(() => {
        synthesizeRuntimeGap(
          userId,
          deviceId,
          previousAt,
          now,
          tz,
          platform,
          appVersion,
          now,
        );
      });
      tx();
      repaired += 1;
    }
    saveDeviceState(userId, deviceId, true, now, now);
  }
  return { devices: rows.length, repaired };
}

// 升级到带设备状态表的版本时立即修复一次历史离线空白（幂等：有状态记录的设备会跳过）
try {
  const legacyRepair = repairLegacyRuntimeGaps();
  if (legacyRepair.repaired > 0) {
    console.log(`[runtime-health] repaired legacy offline gaps for ${legacyRepair.repaired} device(s)`);
  }
} catch (e) {
  console.warn('[runtime-health] legacy gap repair skipped:', (e as Error).message);
}

export const runtimeHealthRouter = Router();

/** 设备上报小时聚合摘要；只接受当前会话设备，不信任请求体里的 user/device。 */
runtimeHealthRouter.post('/report', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const deviceId = String((req as AuthedRequest).deviceId || '');
  if (!deviceId) {
    res.status(400).json({ ok: false, message: '设备会话无效，无法上报' });
    return;
  }
  try {
    const result = ingestRuntimeReport(me, deviceId, req.body?.buckets, {
      platform: req.body?.platform,
      appVersion: req.body?.appVersion || req.headers['x-client-version'],
      tzOffsetMinutes: req.body?.tzOffsetMinutes,
      monitoringActive: req.body?.monitoringActive,
    });
    res.json({ ok: true, ...result });
  } catch (e) {
    console.error('[runtime-health] report failed:', (e as Error).message);
    res.status(500).json({ ok: false, message: '上报失败' });
  }
});

/** App 端读取自己 + 对方当天 24 小时（精简页面只消费这些聚合字段）。 */
runtimeHealthRouter.get('/', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const deviceId = String((req as AuthedRequest).deviceId || '');
  const tz = clampInt(req.query.tzOffsetMinutes, -720, 840, 480);
  const today = runtimeDateKey(nowMs(), tz);
  const date = typeof req.query.date === 'string' && DATE_RE.test(req.query.date) ? req.query.date : today;
  res.json({
    ok: true,
    data: userRuntimeOverview(me, deviceId, date, tz, nowMs()),
  });
});
