/**
 * 短信验证码的生成 / 存储 / 校验 / 频控（1.2.0）。
 *
 * `sms.ts` 只负责「发出去」，这个模块负责剩下三件事：
 *  1. **生成**：6 位数字，不用字母 —— 老年机和输入法都省事；
 *  2. **存储**：落 SQLite（加密字段），不用内存 —— 进程重启后用户手里的码还能用；
 *  3. **频控**：同号 / 同 IP / 全局三层，全部落库统计，重启不清零。
 *
 * 为什么频控必须落库：内存计数器被一个 `systemctl restart` 就清零了，
 * 而短信是花钱的、被刷起来是持续成本。落库的代价只是几条 COUNT。
 *
 * 为什么验证码也要加密：它和密码一样是短期凭据，数据库文件被拷走时
 * 明文验证码 = 直接能注册/登录别人的号。
 */
import { randomInt, randomUUID } from 'node:crypto';
import { db, nowMs } from './db';
import { decField, encField } from './crypto';
import { sendSmsCode } from './sms';

export type SmsPurpose = 'register' | 'login' | 'reset';

/** 只认白名单：purpose 会进库、会影响校验口径，不能让调用方随便传 */
export const SMS_PURPOSES: readonly SmsPurpose[] = ['register', 'login', 'reset'];

/** 验证码有效期：模板里 ${number} 分钟，两边必须一致 */
export const CODE_TTL_SEC = 300;
/** 同一条码最多试几次，超过作废 —— 6 位数字被穷举 5 次以内的概率可以忽略 */
const MAX_ATTEMPTS = 5;

/** 同号最短间隔 */
const PHONE_GAP_MS = 60_000;
/** 同号 24 小时上限 */
const PHONE_DAILY_MAX = 10;
/** 同 IP 1 小时上限 */
const IP_HOURLY_MAX = 20;
/** 全局每分钟上限：防被打爆，正常业务量远达不到 */
const GLOBAL_PER_MIN_MAX = 100;

db.exec(`
CREATE TABLE IF NOT EXISTS sms_codes (
  id TEXT PRIMARY KEY,
  phone TEXT NOT NULL,
  purpose TEXT NOT NULL,
  code_enc TEXT NOT NULL DEFAULT '',
  expires_at INTEGER NOT NULL,
  attempts INTEGER NOT NULL DEFAULT 0,
  consumed INTEGER NOT NULL DEFAULT 0,   -- 0=未用 1=已验证 2=试错次数用尽
  ip TEXT NOT NULL DEFAULT '',
  sent_ok INTEGER NOT NULL DEFAULT 0,    -- 上游是否真的发出去了
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_sms_phone_time ON sms_codes(phone, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_sms_ip_time ON sms_codes(ip, created_at DESC);
`);

export interface IssueResult {
  ok: boolean;
  /** 成功时的冷却秒数，客户端据此起倒计时 */
  cooldownSec?: number;
  /** 成功时的有效期秒数 */
  expiresInSec?: number;
  /** 失败码：TOO_FREQUENT / SMS_UNAVAILABLE / BAD_PURPOSE / SEND_FAILED */
  code?: string;
  message?: string;
  /** 限流时建议的重试等待秒数 */
  retryAfterSec?: number;
}

function countSince(sql: string, ...args: any[]): number {
  try {
    return Number((db.prepare(sql).get(...args) as any)?.c || 0);
  } catch {
    return 0;
  }
}

/** 频控检查：返回 null 表示放行，否则返回拒绝结果 */
function checkRateLimit(phone: string, ip: string, now: number): IssueResult | null {
  const last = db.prepare(
    'SELECT created_at FROM sms_codes WHERE phone=? ORDER BY created_at DESC LIMIT 1',
  ).get(phone) as any;
  if (last && now - Number(last.created_at) < PHONE_GAP_MS) {
    const wait = Math.ceil((PHONE_GAP_MS - (now - Number(last.created_at))) / 1000);
    return { ok: false, code: 'TOO_FREQUENT', message: `操作太频繁，请 ${wait} 秒后再试`, retryAfterSec: wait };
  }

  const dayCount = countSince(
    'SELECT COUNT(*) c FROM sms_codes WHERE phone=? AND created_at>?', phone, now - 24 * 3600_000,
  );
  if (dayCount >= PHONE_DAILY_MAX) {
    return { ok: false, code: 'TOO_FREQUENT', message: '该手机号今日验证码次数已达上限', retryAfterSec: 3600 };
  }

  if (ip) {
    const ipCount = countSince(
      'SELECT COUNT(*) c FROM sms_codes WHERE ip=? AND created_at>?', ip, now - 3600_000,
    );
    if (ipCount >= IP_HOURLY_MAX) {
      return { ok: false, code: 'TOO_FREQUENT', message: '当前网络请求过于频繁，请稍后再试', retryAfterSec: 600 };
    }
  }

  const minCount = countSince('SELECT COUNT(*) c FROM sms_codes WHERE created_at>?', now - 60_000);
  if (minCount >= GLOBAL_PER_MIN_MAX) {
    return { ok: false, code: 'TOO_FREQUENT', message: '短信通道繁忙，请稍后再试', retryAfterSec: 60 };
  }
  return null;
}

/** 顺手清掉 7 天前的记录：验证码只在 5 分钟内有用，留着只是占地方 */
function pruneOld(now: number): void {
  try {
    db.prepare('DELETE FROM sms_codes WHERE created_at<?').run(now - 7 * 24 * 3600_000);
  } catch {
    /* 清理失败不影响主流程 */
  }
}

/**
 * 签发并发送一条验证码。
 *
 * 顺序刻意是「频控 → 生成 → 发送 → 落库」：
 * 落库放在发送之后，是为了让 `sent_ok` 记录真实结果 ——
 * 发送失败也写一行（占用频控额度），否则上游挂掉时会被无限重试打爆。
 */
export async function issueSmsCode(input: {
  phone: string;
  purpose: SmsPurpose;
  ip?: string;
}): Promise<IssueResult> {
  const phone = String(input?.phone || '').trim();
  const purpose = String(input?.purpose || 'register') as SmsPurpose;
  const ip = String(input?.ip || '').slice(0, 64);
  if (!SMS_PURPOSES.includes(purpose)) {
    return { ok: false, code: 'BAD_PURPOSE', message: '不支持的验证码用途' };
  }

  const now = nowMs();
  pruneOld(now);

  const limited = checkRateLimit(phone, ip, now);
  if (limited) return limited;

  const code = String(randomInt(100000, 1000000));
  const sent = await sendSmsCode({ to: phone, code, number: String(CODE_TTL_SEC / 60) });

  db.prepare(`
    INSERT INTO sms_codes (id, phone, purpose, code_enc, expires_at, attempts, consumed, ip, sent_ok, created_at)
    VALUES (?,?,?,?,?,0,0,?,?,?)
  `).run(
    randomUUID(), phone, purpose, encField(code), now + CODE_TTL_SEC * 1000, ip,
    sent.ok ? 1 : 0, now,
  );

  if (!sent.ok) {
    // 不把上游原文回给客户端：里面可能带服务商账号信息
    return {
      ok: false,
      code: sent.failure === 'NOT_CONFIGURED' || sent.failure === 'DISABLED' ? 'SMS_UNAVAILABLE' : 'SEND_FAILED',
      message: sent.failure === 'NOT_CONFIGURED' || sent.failure === 'DISABLED'
        ? '短信通道未开通，请联系管理员'
        : '验证码发送失败，请稍后再试',
    };
  }

  return { ok: true, cooldownSec: PHONE_GAP_MS / 1000, expiresInSec: CODE_TTL_SEC };
}

export type VerifyReason = 'NO_CODE' | 'EXPIRED' | 'MISMATCH' | 'TOO_MANY' | 'USED';

export interface VerifyResult {
  ok: boolean;
  reason?: VerifyReason;
}

/**
 * 校验并消费一条验证码。
 *
 * 取「该手机号该用途最新一条未消费未过期」的记录 —— 只认最新一条，
 * 老码即使还没到过期时间也不再有效（用户重新获取后，旧码就该作废）。
 */
export function verifySmsCode(phone: string, purpose: SmsPurpose, code: string): VerifyResult {
  const p = String(phone || '').trim();
  const c = String(code || '').trim();
  const now = nowMs();

  const row = db.prepare(`
    SELECT * FROM sms_codes
    WHERE phone=? AND purpose=? AND consumed=0
    ORDER BY created_at DESC LIMIT 1
  `).get(p, purpose) as any;

  if (!row) return { ok: false, reason: 'NO_CODE' };
  if (Number(row.expires_at) <= now) return { ok: false, reason: 'EXPIRED' };
  if (Number(row.attempts) >= MAX_ATTEMPTS) {
    db.prepare('UPDATE sms_codes SET consumed=2 WHERE id=?').run(row.id);
    return { ok: false, reason: 'TOO_MANY' };
  }

  const expected = decField(row.code_enc || '');
  if (!expected || expected !== c) {
    const attempts = Number(row.attempts) + 1;
    db.prepare('UPDATE sms_codes SET attempts=?, consumed=? WHERE id=?')
      .run(attempts, attempts >= MAX_ATTEMPTS ? 2 : 0, row.id);
    return { ok: false, reason: attempts >= MAX_ATTEMPTS ? 'TOO_MANY' : 'MISMATCH' };
  }

  // 一次性消费：验证通过立刻作废，防止同一条码被重放
  const changed = db.prepare('UPDATE sms_codes SET consumed=1 WHERE id=? AND consumed=0').run(row.id).changes;
  if (!changed) return { ok: false, reason: 'USED' };
  return { ok: true };
}

/** 后台/排障用：某号码最近的签发记录（不含验证码明文） */
export function recentCodes(phone: string, limit = 10): any[] {
  return db.prepare(`
    SELECT id, phone, purpose, expires_at, attempts, consumed, ip, sent_ok, created_at
    FROM sms_codes WHERE phone=? ORDER BY created_at DESC LIMIT ?
  `).all(String(phone || ''), Math.max(1, Math.min(50, limit))) as any[];
}
