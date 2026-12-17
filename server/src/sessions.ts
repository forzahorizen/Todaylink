import crypto from 'node:crypto';
import { db, uuid, nowMs } from './db';
import { encField } from './crypto';

/**
 * 多设备共享账号：会话与绑定申请的纯数据层。
 * 这里只依赖 db，不引 auth / ws，避免和鉴权中间件形成循环依赖。
 */

export type DeviceRole = 'owner' | 'companion';

export interface DeviceSessionRow {
  id: string;
  user_id: string;
  device_id: string;
  device_name: string;
  platform: string;
  role: DeviceRole;
  status: 'active' | 'revoked';
  created_at: number;
  last_seen_at: number;
  /** 是否开启「自身定位展示」：仅 companion 可开，主设备恒为 0 */
  share_location: number;
  /** 客户端上报的版本号（登录/注册时上传），老客户端为空 */
  client_version?: string;
}

export interface DeviceRequestRow {
  id: string;
  user_id: string;
  device_id: string;
  device_name: string;
  platform: string;
  secret: string;
  status: 'pending' | 'approved' | 'rejected' | 'expired';
  session_id: string;
  created_at: number;
  expires_at: number;
  resolved_at: number;
}

/** 绑定申请有效期：10 分钟没人在原手机上处理就作废 */
export const REQUEST_TTL_MS = 10 * 60 * 1000;

/**
 * 主设备「失联」多久后，新设备输对密码可以直接成为主设备。
 * 覆盖「原手机丢了 / 卸载了 / 换机了」这种拿不到审批的死局。
 * 正常使用的主设备每几分钟就有心跳，7 天不动基本可以确认不在了。
 */
export const OWNER_STALE_MS = 7 * 24 * 3600 * 1000;

export function sessionById(id: string): DeviceSessionRow | undefined {
  if (!id) return undefined;
  return db.prepare('SELECT * FROM device_sessions WHERE id=?').get(id) as DeviceSessionRow | undefined;
}

export function sessionByDevice(userId: string, deviceId: string): DeviceSessionRow | undefined {
  if (!deviceId) return undefined;
  return db
    .prepare('SELECT * FROM device_sessions WHERE user_id=? AND device_id=?')
    .get(userId, deviceId) as DeviceSessionRow | undefined;
}

export function activeSessions(userId: string): DeviceSessionRow[] {
  return db
    .prepare("SELECT * FROM device_sessions WHERE user_id=? AND status='active' ORDER BY created_at ASC")
    .all(userId) as DeviceSessionRow[];
}

export function activeOwnerSessions(userId: string): DeviceSessionRow[] {
  return db
    .prepare(
      "SELECT * FROM device_sessions WHERE user_id=? AND status='active' AND role='owner' ORDER BY created_at ASC",
    )
    .all(userId) as DeviceSessionRow[];
}

export function createSession(
  userId: string,
  deviceId: string,
  deviceName: string,
  platform: string,
  role: DeviceRole,
  clientVersion = '',
): DeviceSessionRow {
  const row: DeviceSessionRow = {
    id: uuid(),
    user_id: userId,
    device_id: deviceId,
    device_name: deviceName,
    platform,
    role,
    status: 'active',
    created_at: nowMs(),
    last_seen_at: nowMs(),
    share_location: 0,
    client_version: clientVersion,
  };
  db.prepare(`
    INSERT INTO device_sessions (id, user_id, device_id, device_name, platform, role, status, created_at, last_seen_at, client_version)
    VALUES (?,?,?,?,?,?,'active',?,?,?)
  `).run(row.id, userId, deviceId, deviceName, platform, role, row.created_at, row.last_seen_at, clientVersion);
  return row;
}

/** 被撤销过的设备重新登录时复用原行（device_id 有唯一约束），改成指定角色并激活 */
export function reactivateSession(
  id: string,
  deviceName: string,
  platform: string,
  role: DeviceRole,
  clientVersion = '',
): DeviceSessionRow {
  // 客户端没上报版本时保留库里原值，别把之前记录过的版本冲成空串
  db.prepare(`
    UPDATE device_sessions
    SET status='active', role=?, device_name=?, platform=?, last_seen_at=?, created_at=?,
        client_version = CASE WHEN ?<>'' THEN ? ELSE client_version END
    WHERE id=?
  `).run(role, deviceName, platform, nowMs(), nowMs(), clientVersion, clientVersion, id);
  return sessionById(id) as DeviceSessionRow;
}

/**
 * 更新会话上的客户端版本号。
 *
 * 只在「客户端真的上报了、且和库里不同」时写库 —— 每次鉴权请求都会调用，
 * 无变化的 UPDATE 是纯浪费（SQLite 会写 WAL）。返回是否真的更新。
 */
export function setSessionVersion(id: string, clientVersion: string): boolean {
  if (!id || !clientVersion) return false;
  const cur = db.prepare('SELECT client_version FROM device_sessions WHERE id=?').get(id) as any;
  if (!cur) return false;
  if (String(cur.client_version || '') === clientVersion) return false;
  db.prepare('UPDATE device_sessions SET client_version=? WHERE id=?').run(clientVersion, id);
  return true;
}

/** 会话最近活跃时间：写得太频繁没意义，60 秒一次足够 */
export function touchSession(id: string): void {
  try {
    db.prepare('UPDATE device_sessions SET last_seen_at=? WHERE id=? AND last_seen_at<?').run(
      nowMs(),
      id,
      nowMs() - 60_000,
    );
  } catch {
    /* 会话可能已被删，忽略 */
  }
}

export function revokeSession(id: string): boolean {
  return db.prepare("UPDATE device_sessions SET status='revoked' WHERE id=?").run(id).changes > 0;
}

/**
 * 记录某次会话最近一次请求的公网出口 IP（密文落库）。
 *
 * 为什么节流 60 秒：每个 API 请求都会带鉴权，写库次数会被放大几十倍；
 * IP 本身变化不频繁（换 WiFi / 切蜂窝才会变），60 秒够用。
 * 内存里比对上一次的值，IP 真的变了就立刻写，不等节流窗口。
 */
const lastIpCache = new Map<string, { ip: string; at: number }>();

export function touchSessionIp(id: string, ip: string): void {
  if (!id || !ip) return;
  const now = Date.now();
  const prev = lastIpCache.get(id);
  if (prev && prev.ip === ip && now - prev.at < 60_000) return;
  lastIpCache.set(id, { ip, at: now });
  // 上限保护：会话不多（每台设备一条），但撤销后也要能回收
  if (lastIpCache.size > 5000) {
    for (const [k, v] of lastIpCache) {
      if (now - v.at > 24 * 3600_000) lastIpCache.delete(k);
    }
  }
  try {
    db.prepare('UPDATE device_sessions SET last_ip_enc=? WHERE id=?').run(encField(ip), id);
  } catch {
    /* 会话可能已被删，忽略 */
  }
}

/** 读会话里存的公网 IP（密文），没记过返回空串 */
export function sessionIpEnc(id: string): string {
  try {
    const row = db.prepare('SELECT last_ip_enc FROM device_sessions WHERE id=?').get(id) as any;
    return String(row?.last_ip_enc || '');
  } catch {
    return '';
  }
}

export function revokeOtherOwnerSessions(userId: string, keepId: string): void {
  db.prepare("UPDATE device_sessions SET status='revoked' WHERE user_id=? AND role='owner' AND id<>?")
    .run(userId, keepId);
}

/** 所有主设备都已失联（超 7 天无任何请求）→ 允许新设备直接接管 */
export function ownersAllStale(userId: string): boolean {
  const owners = activeOwnerSessions(userId);
  if (!owners.length) return true;
  const now = nowMs();
  return owners.every((s) => now - Number(s.last_seen_at || 0) > OWNER_STALE_MS);
}

export function sessionDto(row: DeviceSessionRow) {
  return {
    id: row.id,
    deviceId: row.device_id,
    deviceName: row.device_name || '未知设备',
    platform: row.platform,
    role: row.role,
    createdAt: row.created_at,
    lastSeenAt: row.last_seen_at,
    /**
     * 1.1.0：设备列表从「在线设备」变成「历史登录设备」，
     * status 和 revokedAt 是列表里区分「当前在线 / 已退出」的唯一依据。
     */
    status: row.status,
    revokedAt: Number((row as any).revoked_at || 0),
    /** 仅 companion 可能为 true；1.1.0 起不会再产生 companion */
    shareLocation: Number(row.share_location || 0) === 1 && row.role === 'companion',
  };
}

/**
 * 当前主设备的 device_id。手机定位 / 轨迹 / 在线判定的唯一权威来源。
 * 没有 active owner（老账号、单设备时代）时返回空串，调用方按「不额外过滤」兼容历史数据。
 */
export function primaryDeviceId(userId: string): string {
  const owners = activeOwnerSessions(userId);
  return owners.length ? String(owners[0].device_id || '') : '';
}

/**
 * 请求是否来自当前主设备。
 * requireAuth 现在保证每个请求都有 sid；没有 sid 说明是旧令牌或非法调用，
 * 不能默认当主设备放行（否则上传定位、报备事件这些主设备专属操作会被绕过）。
 * 查不到会话时按主设备兼容历史数据：老账号可能压根没有 device_sessions 行。
 */
export function isPrimarySession(sessionId: string | undefined): boolean {
  if (!sessionId) return false;
  const session = sessionById(sessionId);
  return !session || session.role === 'owner';
}

/** 设置某台共享设备的「自身定位展示」开关；主设备不允许开启 */
export function setShareLocation(id: string, userId: string, enabled: boolean): DeviceSessionRow | undefined {
  const row = sessionById(id);
  if (!row || row.user_id !== userId || row.status !== 'active') return undefined;
  const value = enabled && row.role === 'companion' ? 1 : 0;
  db.prepare('UPDATE device_sessions SET share_location=? WHERE id=?').run(value, id);
  if (!value) {
    // 关掉展示后旧点不该继续露面
    db.prepare('DELETE FROM device_display_locations WHERE user_id=? AND device_id=?').run(userId, row.device_id);
  }
  return sessionById(id);
}

/**
 * 切换主设备：目标会话升为 owner，其余 active 会话降为 companion（不踢下线、不吊销）。
 * 事务内完成，保证同一账号任何时刻只有一个 owner。
 * 不能用 revokeOtherOwnerSessions —— 那个会把旧主设备置 revoked 直接踢下线。
 */
export function switchPrimary(userId: string, targetId: string): DeviceSessionRow | undefined {
  const target = sessionById(targetId);
  if (!target || target.user_id !== userId || target.status !== 'active') return undefined;
  const tx = db.transaction(() => {
    db.prepare(
      "UPDATE device_sessions SET role='companion', share_location=0 WHERE user_id=? AND status='active' AND id<>? AND role='owner'",
    ).run(userId, targetId);
    // 新主设备不套用「共享设备额外展示」逻辑
    db.prepare("UPDATE device_sessions SET role='owner', share_location=0 WHERE id=?").run(targetId);
    db.prepare('DELETE FROM device_display_locations WHERE user_id=? AND device_id=?').run(userId, target.device_id);
  });
  tx();
  return sessionById(targetId);
}

// ---------------- 绑定申请 ----------------

export function requestById(id: string): DeviceRequestRow | undefined {
  if (!id) return undefined;
  return db.prepare('SELECT * FROM device_requests WHERE id=?').get(id) as DeviceRequestRow | undefined;
}

/**
 * 同一台设备重复点登录时复用未过期的申请（只续期，不换 secret），
 * 否则原手机上会堆一屏一模一样的申请。
 */
export function createOrReuseRequest(
  userId: string,
  deviceId: string,
  deviceName: string,
  platform: string,
): DeviceRequestRow {
  const now = nowMs();
  const existing = db
    .prepare(
      "SELECT * FROM device_requests WHERE user_id=? AND device_id=? AND status='pending' ORDER BY created_at DESC LIMIT 1",
    )
    .get(userId, deviceId) as DeviceRequestRow | undefined;

  if (existing && Number(existing.expires_at) > now) {
    db.prepare('UPDATE device_requests SET device_name=?, platform=?, expires_at=? WHERE id=?').run(
      deviceName,
      platform,
      now + REQUEST_TTL_MS,
      existing.id,
    );
    return requestById(existing.id) as DeviceRequestRow;
  }

  // 过期的先标掉，别让它们一直躺在 pending 里
  db.prepare(
    "UPDATE device_requests SET status='expired', resolved_at=? WHERE user_id=? AND status='pending' AND expires_at<=?",
  ).run(now, userId, now);

  const row: DeviceRequestRow = {
    id: uuid(),
    user_id: userId,
    device_id: deviceId,
    device_name: deviceName,
    platform,
    secret: crypto.randomBytes(24).toString('hex'),
    status: 'pending',
    session_id: '',
    created_at: now,
    expires_at: now + REQUEST_TTL_MS,
    resolved_at: 0,
  };
  db.prepare(`
    INSERT INTO device_requests
      (id, user_id, device_id, device_name, platform, secret, status, session_id, created_at, expires_at, resolved_at)
    VALUES (?,?,?,?,?,?,'pending','',?,?,0)
  `).run(row.id, userId, deviceId, deviceName, platform, row.secret, row.created_at, row.expires_at);
  return row;
}

/** 主设备待处理的申请（顺手把过期的标掉） */
export function pendingRequests(userId: string): DeviceRequestRow[] {
  const now = nowMs();
  db.prepare(
    "UPDATE device_requests SET status='expired', resolved_at=? WHERE user_id=? AND status='pending' AND expires_at<=?",
  ).run(now, userId, now);
  return db
    .prepare("SELECT * FROM device_requests WHERE user_id=? AND status='pending' ORDER BY created_at DESC")
    .all(userId) as DeviceRequestRow[];
}

export function resolveRequest(
  id: string,
  status: 'approved' | 'rejected' | 'expired',
  sessionId = '',
): void {
  db.prepare('UPDATE device_requests SET status=?, session_id=?, resolved_at=? WHERE id=?').run(
    status,
    sessionId,
    nowMs(),
    id,
  );
}

export function requestDto(row: DeviceRequestRow) {
  return {
    id: row.id,
    deviceId: row.device_id,
    deviceName: row.device_name || '未知设备',
    platform: row.platform,
    createdAt: row.created_at,
    expiresAt: row.expires_at,
  };
}
