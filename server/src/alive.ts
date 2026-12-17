/**
 * 客户端存活检测 + 失联推送
 *
 * 背景：部分厂商系统在 force-stop 后会同时取消闹钟与后台服务，
 * 导致采集停止且没有提醒。
 *
 * 设计思路：
 * 1. 「最后活动时间」= max(内存心跳时间, 最新位置点时间)，服务端重启后仍能从库里恢复；
 * 2. 每分钟扫一次活跃配对，超过 OFFLINE_AFTER_MS 没有活动即判定失联；
 * 3. 只在状态翻转时推送（online → offline、offline → online），不刷屏；
 * 4. 推送走 sync.enqueue，离线期间进补发缓冲，对方重连能补上。
 *
 * 注意：这是服务端判定。客户端拿不到 WS 时靠自己的闹钟轮询 /api/presence，
 * 两条路互为兜底——没有 GMS，服务端无法主动唤醒已退出的 App。
 */
import { db } from './db';
import { primaryDeviceId } from './sessions';
import { getDeviceLastSeen, getLastSeen } from './presence';
import { enqueue } from './sync';
import { broadcastToUser } from './ws';

/** 超过这么久没有任何活动就判定失联：心跳 3 分钟一次，容忍连丢 4 次 */
export const OFFLINE_AFTER_MS = 12 * 60_000;

const TICK_MS = 60_000;

export interface AliveState {
  /** 最后一次有动静的时间戳（0 表示从没有过记录） */
  lastSeen: number;
  /** 静默时长（毫秒）；从没有过记录时给 -1 */
  silentMs: number;
  online: boolean;
}

function lastActivity(userId: string): number {
  const primary = primaryDeviceId(userId);
  let lastPointTs = 0;
  try {
    // 只认当前主设备的定位点：共享设备上报的展示点不该让对方误判「人还在线」
    let row: any;
    if (primary) {
      row = db.prepare('SELECT ts FROM location_points WHERE user_id=? AND device_id=? ORDER BY ts DESC LIMIT 1')
        .get(userId, primary) as any;
      // 迁移期：只回落到「未归属」的历史点，不认共享设备的点。
      // 与 routes.latestPrimaryPoint 保持一致，避免首页显示在线、状态页却没定位。
      if (!row) {
        row = db.prepare("SELECT ts FROM location_points WHERE user_id=? AND device_id='' ORDER BY ts DESC LIMIT 1")
          .get(userId) as any;
      }
    } else {
      row = db.prepare('SELECT ts FROM location_points WHERE user_id=? ORDER BY ts DESC LIMIT 1')
        .get(userId) as any;
    }
    lastPointTs = row && row.ts ? Number(row.ts) : 0;
  } catch {
    lastPointTs = 0;
  }

  /*
   * 心跳也按主设备算。
   * 之前是账号级（任何一台手机的任意请求都刷新），共享设备挂着就能让
   * 对方看到「在线」，即使人真正带着的主设备已经关机 —— 这是错的。
   * 有主设备会话时只认主设备那条心跳；没有主设备（老账号 / 老客户端）才回落到账号级。
   */
  const heartbeat = primary ? getDeviceLastSeen(userId, primary) : getLastSeen(userId);
  return Math.max(heartbeat, lastPointTs);
}

export function aliveState(userId: string): AliveState {
  const lastSeen = lastActivity(userId);
  if (lastSeen <= 0) {
    // 从没上报过：不判失联，否则新配对的两台手机一上来就互相报警
    return { lastSeen: 0, silentMs: -1, online: true };
  }
  const silentMs = Math.max(0, Date.now() - lastSeen);
  return { lastSeen, silentMs, online: silentMs <= OFFLINE_AFTER_MS };
}

/** userId -> 上次判定是否失联，只在翻转时推送 */
const offlineFlags = new Map<string, boolean>();

/** 返回是否真的送出去：失败时调用方不能把状态翻掉，否则下分钟不再补发 */
function push(userId: string, payload: any): boolean {
  try {
    broadcastToUser(userId, enqueue(userId, payload));
    return true;
  } catch (e) {
    console.warn('[alive] 失联/恢复推送失败，保留状态等待下一轮补发:', (e as Error).message);
    return false;
  }
}

function tick(): void {
  let rows: any[] = [];
  try {
    rows = db
      .prepare(`SELECT guardian_id, ward_id FROM pairs WHERE status='active'`)
      .all() as any[];
  } catch {
    return;
  }

  for (const p of rows) {
    const sides: [string, string][] = [
      [String(p.guardian_id), String(p.ward_id)],
      [String(p.ward_id), String(p.guardian_id)],
    ];
    for (const [self, other] of sides) {
      if (!self || !other) continue;
      const st = aliveState(self);
      const wasOffline = offlineFlags.get(self) ?? false;

      if (!st.online && !wasOffline) {
        // 以前先 set(true) 再 push：推送抛错后状态已翻转，这条失联通知永久丢失
        const sent = push(other, {
          type: 'device:offline',
          userId: self,
          lastSeen: st.lastSeen,
          silentMinutes: Math.round(st.silentMs / 60_000),
          ts: Date.now(),
        });
        if (sent) offlineFlags.set(self, true);
      } else if (st.online && wasOffline) {
        const sent = push(other, {
          type: 'device:online',
          userId: self,
          lastSeen: st.lastSeen,
          silentMinutes: 0,
          ts: Date.now(),
        });
        if (sent) offlineFlags.set(self, false);
      }
    }
  }

  // 配对已解除的，把标记清掉，避免内存无限增长
  if (offlineFlags.size > 500) {
    const alive = new Set<string>();
    for (const p of rows) {
      alive.add(String(p.guardian_id));
      alive.add(String(p.ward_id));
    }
    for (const id of offlineFlags.keys()) {
      if (!alive.has(id)) offlineFlags.delete(id);
    }
  }
}

export function startAliveWatchdog(): NodeJS.Timeout {
  const timer = setInterval(tick, TICK_MS);
  timer.unref?.();
  return timer;
}
