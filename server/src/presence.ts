/**
 * 在线状态（心跳）：
 * - 任何带鉴权的 REST 请求都会刷新「本机会话对应的设备」的时间戳（auth.ts 里的 requireAuth）
 * - 采集服务在后台每 3 分钟补一次心跳，保证「静止不动」时也不会被误判为离线
 * - WebSocket 建立时也刷新一次
 *
 * 1.0.18 起按「设备」记录，不再按账号：
 * 同一个账号可能同时登着主设备和共享设备，共享设备在线不代表人（主设备）在线。
 * 对方是否在，只看对方当前主设备的最后活动时间。
 *
 * 老客户端（1.0.5 及更早，令牌里没有 sid）识别不出设备，仍写账号级时间戳，
 * 只作为「没有主设备会话」时的兜底，不参与主设备判定。
 */
const lastSeen = new Map<string, number>();
const deviceLastSeen = new Map<string, number>();

const MAX_ENTRIES = 5000;
const TTL_MS = 24 * 3600_000;

function prune(now: number) {
  for (const [key, ts] of lastSeen) {
    if (now - ts > TTL_MS) lastSeen.delete(key);
  }
  for (const [key, ts] of deviceLastSeen) {
    if (now - ts > TTL_MS) deviceLastSeen.delete(key);
  }
}

/** deviceId 为空 = 老客户端，只能按账号记 */
export function touchPresence(userId: string, deviceId = ''): void {
  if (!userId) return;
  const now = Date.now();
  if (deviceId) {
    deviceLastSeen.set(`${userId}|${deviceId}`, now);
  } else {
    lastSeen.set(userId, now);
  }
  if (deviceLastSeen.size + lastSeen.size > MAX_ENTRIES * 2) prune(now);
}

/** 账号级心跳：只由「认不出设备」的老客户端写入 */
export function getLastSeen(userId: string): number {
  return lastSeen.get(userId) ?? 0;
}

/** 某台设备的最后活动时间；没记录返回 0 */
export function getDeviceLastSeen(userId: string, deviceId: string): number {
  if (!userId || !deviceId) return 0;
  return deviceLastSeen.get(`${userId}|${deviceId}`) ?? 0;
}

/**
 * 账号注销 / 删除时立即抹掉内存里的在线痕迹，不等 24 小时 TTL。
 * 不清的话，配对对方在注销后仍可能看到「刚刚在线」。
 */
export function clearPresence(userId: string): void {
  if (!userId) return;
  lastSeen.delete(userId);
  const prefix = `${userId}|`;
  for (const key of deviceLastSeen.keys()) {
    if (key.startsWith(prefix)) deviceLastSeen.delete(key);
  }
}
