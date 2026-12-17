/**
 * 登录 / 配对码防爆破守卫。
 *
 * 只按 IP 限流挡不住撞库：攻击者用代理池，每个 IP 只试几次。
 * 所以这里对「账号」和「IP」双维度累计失败次数，并按阶梯锁定：
 *   5 次失败  -> 锁 5 分钟
 *   8 次失败  -> 锁 30 分钟
 *   12 次失败 -> 锁 2 小时
 * 登录成功即清零。
 *
 * 单进程内存实现，进程重启会清空（可接受：重启本身就会中断爆破）。
 */

interface Attempt {
  fails: number;
  firstAt: number;
  lockedUntil: number;
}

const WINDOW_MS = 10 * 60_000;
const store = new Map<string, Attempt>();

/** 定期清理过期记录，避免内存无限增长 */
const sweeper = setInterval(() => {
  const now = Date.now();
  for (const [key, a] of store) {
    if (a.lockedUntil < now && now - a.firstAt > WINDOW_MS * 6) store.delete(key);
  }
}, 5 * 60_000);
sweeper.unref?.();

export type GuardKind = 'account' | 'ip';

/**
 * 账号维度从严（单账号爆破），IP 维度从宽（避免同一 WiFi 下互相连坐）。
 * IP 阈值放高，主要是拦住「同一出口撞一堆账号」的扫描。
 */
function lockDuration(fails: number, kind: GuardKind): number {
  if (kind === 'ip') {
    if (fails >= 60) return 2 * 60 * 60_000;
    if (fails >= 40) return 30 * 60_000;
    if (fails >= 20) return 5 * 60_000;
    return 0;
  }
  if (fails >= 12) return 2 * 60 * 60_000;
  if (fails >= 8) return 30 * 60_000;
  if (fails >= 5) return 5 * 60_000;
  return 0;
}

export interface LockState {
  locked: boolean;
  retryAfterSec: number;
  fails: number;
}

export function checkLock(key: string): LockState {
  const a = store.get(key);
  if (!a) return { locked: false, retryAfterSec: 0, fails: 0 };
  const now = Date.now();
  if (a.lockedUntil > now) {
    return { locked: true, retryAfterSec: Math.ceil((a.lockedUntil - now) / 1000), fails: a.fails };
  }
  return { locked: false, retryAfterSec: 0, fails: a.fails };
}

export function recordFail(key: string, kind: GuardKind = 'account'): LockState {
  const now = Date.now();
  let a = store.get(key);
  if (!a || now - a.firstAt > WINDOW_MS) {
    a = { fails: 0, firstAt: now, lockedUntil: 0 };
    store.set(key, a);
  }
  a.fails += 1;
  const dur = lockDuration(a.fails, kind);
  if (dur > 0) a.lockedUntil = now + dur;
  return { locked: dur > 0, retryAfterSec: Math.ceil(dur / 1000), fails: a.fails };
}

export function recordSuccess(key: string): void {
  store.delete(key);
}

/** 给响应加 Retry-After，方便客户端提示 */
export function sendLocked(res: any, retryAfterSec: number, msg = '尝试次数过多，请稍后再试') {
  res.setHeader('Retry-After', String(retryAfterSec));
  res.status(429).json({ ok: false, message: msg, retryAfter: retryAfterSec });
}
