import { Router, Request, Response, NextFunction } from 'express';
import bcrypt from 'bcryptjs';
import jwt from 'jsonwebtoken';
import { randomInt } from 'node:crypto';
import { db, uuid, nowMs, publicUser } from './db';
import { checkLock, recordFail, recordSuccess, sendLocked } from './guard';
import { touchPresence, getDeviceLastSeen } from './presence';
import {
  DeviceRole,
  activeSessions,
  createSession,
  reactivateSession,
  revokeOtherOwnerSessions,
  revokeSession,
  sessionByDevice,
  sessionById,
  sessionDto,
  setSessionVersion,
  touchSession,
  touchSessionIp,
} from './sessions';
import { closeSessionSockets } from './ws';
import { JWT_SECRET } from './secret';
import { issueSmsCode, verifySmsCode } from './smscodes';

export { JWT_SECRET };
const TOKEN_TTL = '30d';

/** 内网 / 回环地址：出现它说明请求是反代转过来的，真实来源在 X-Forwarded-For 里 */
function isPrivateIp(ip: string): boolean {
  if (!ip) return true;
  if (ip === '127.0.0.1' || ip === '::1' || ip === 'localhost') return true;
  if (ip.startsWith('10.') || ip.startsWith('192.168.')) return true;
  if (/^172\.(1[6-9]|2\d|3[01])\./.test(ip)) return true;
  if (ip.startsWith('fc') || ip.startsWith('fd') || ip.startsWith('fe80')) return true; // IPv6 私有
  return false;
}

/**
 * 请求的真实出口 IP。
 *
 * 只有在「直连地址本身是内网/回环」时才信 X-Forwarded-For —— 否则任何客户端
 * 都能自己塞一个 XFF 把记录污染成任意值，这条记录是给对方看的，不能可伪造。
 * 没有反代时 req.socket.remoteAddress 就是真实公网地址。
 */
export function clientIpOf(req: Request): string {
  const sock = String(req.socket?.remoteAddress || '').replace(/^::ffff:/, '');
  let ip = sock;
  if (isPrivateIp(sock)) {
    const xff = String(req.headers['x-forwarded-for'] || '')
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean);
    /*
     * Nginx 的 $proxy_add_x_forwarded_for 会把真实 peer **追加在最后**；
     * 客户端自己塞的 XFF 排在前面。所以取「最后一个非内网地址」，
     * 取第一个等于把伪造值当真实 IP（限流可被绕过、审计日志可被污染）。
     */
    const pub = [...xff].reverse().find((s) => !isPrivateIp(s));
    if (pub) ip = pub;
    else if (xff.length) ip = xff[xff.length - 1];
  }
  return ip.replace(/^\[|\]$/g, '').slice(0, 64);
}

export interface AuthedRequest extends Request {
  userId?: string;
  /** 当前请求来自哪台设备（会话 ID）；老 token 没有这个字段 */
  sessionId?: string;
  /** 当前请求来自哪台设备（device_id）；老 token 没有这个字段 */
  deviceId?: string;
  /** owner = 主设备（全部权限）；companion = 共享查看设备（只读 + 发消息） */
  deviceRole?: DeviceRole;
}

/**
 * 令牌里必须带会话 ID（sid）：
 * - 会话被撤销后旧 token 立刻失效（requireAuth 每次查库校验会话状态）；
 * - 角色以库里的 session.role 为准，不信任 JWT 里的旧值。
 * 1.0.5 及更早签发的无 sid 老 token 一律要求重新登录，不再按主设备放行。
 */
/**
 * 彻底释放一台设备的授权（1.1.0 补强）。
 *
 * 只把会话标成 revoked 是不够的 —— 那只是让鉴权层拦下它，
 * 数据层的残留还会自己「活」回来：
 *
 * - `share_location` 还留着 1，哪天这条会话被重新激活（老版本的切换主设备路径，
 *   或者人工修库），它就带着「可以展示定位」的权限回来了；
 * - `device_display_locations` 里那台设备的展示点仍然会出现在手机状态页，
 *   可它的主人已经不是这个账号的登录设备了；
 * - 未处理的绑定申请留着，会让人以为还有一台设备在门口等审批。
 *
 * 所以换设备登录时，原设备是「授权全部释放」，不是「暂时下线」。
 */
export function releaseDeviceAuthorization(
  userId: string,
  session: { id: string; device_id?: string },
): void {
  try {
    db.prepare("UPDATE device_sessions SET status='revoked', share_location=0 WHERE id=?").run(session.id);
    db.prepare('DELETE FROM device_display_locations WHERE user_id=? AND device_id=?')
      .run(userId, String(session.device_id || ''));
    db.prepare("UPDATE device_requests SET status='revoked' WHERE user_id=? AND device_id=? AND status='pending'")
      .run(userId, String(session.device_id || ''));
  } catch (e) {
    // 老库里缺表也不能让登录流程卡死：至少会话已经 revoked
    console.warn('[auth] 释放设备授权时出错:', (e as Error).message);
  }
  try {
    closeSessionSockets(userId, session.id);
  } catch {
    /* ignore */
  }
}

export function signToken(userId: string, sessionId?: string, role: DeviceRole = 'owner'): string {
  const payload: Record<string, unknown> = { sub: userId };
  if (sessionId) {
    payload.sid = sessionId;
    payload.role = role;
  }
  return jwt.sign(payload, JWT_SECRET, { expiresIn: TOKEN_TTL });
}

export function userIdOf(req: Request): string {
  const id = (req as AuthedRequest).userId;
  if (!id) throw new Error('unauthenticated');
  return id;
}

export function deviceRoleOf(req: Request): DeviceRole {
  return (req as AuthedRequest).deviceRole || 'owner';
}

/**
 * 客户端版本号：登录时随请求上传，落到 device_sessions.client_version，
 * 后台「设备与会话」与「客户端版本分布」据此统计。
 *
 * 两个入口都认，客户端挑一个即可：
 * - 请求体 `clientVersion`（登录 / 注册时带）
 * - 请求头 `X-Client-Version`（建议全局带上，升级后所有请求都能刷新版本）
 * 老客户端两个都不发 → 返回空串，后台显示「未上报」，不影响任何逻辑。
 */
export function clientVersionOf(req: Request): string {
  const fromBody = String((req.body && req.body.clientVersion) || '').trim();
  const fromHeader = String(req.headers['x-client-version'] || '').trim();
  return (fromBody || fromHeader).slice(0, 24);
}

export function requireAuth(req: Request, res: Response, next: NextFunction) {
  const header = req.headers.authorization || '';
  const token = header.startsWith('Bearer ') ? header.slice(7) : '';
  if (!token) {
    res.status(401).json({ ok: false, message: '未登录' });
    return;
  }
  try {
    const payload = jwt.verify(token, JWT_SECRET) as jwt.JwtPayload;
    const userId = String(payload.sub || '');
    if (!userId) throw new Error('bad token');
    const sid = String(payload.sid || '');
    /*
     * 无 sid 的令牌（1.0.5 及更早签发）一律拒绝：这类令牌不绑定任何会话，
     * 登出/解绑/强制下线对它全部无效，是永久有效的后门。
     * 客户端收到 401 + TOKEN_OBSOLETE 后走重新登录，登录路径现在都会建会话。
     */
    if (!sid) {
      res.status(401).json({ ok: false, code: 'TOKEN_OBSOLETE', message: '登录凭证已升级，请重新登录' });
      return;
    }
    const session = sessionById(sid);
    // 会话被删 / 被撤销：这台手机的登录立即作废
    if (!session || session.user_id !== userId || session.status !== 'active') {
      res.status(401).json({ ok: false, message: '该设备的共享权限已被移除，请重新登录', code: 'SESSION_REVOKED' });
      return;
    }
    (req as AuthedRequest).sessionId = sid;
    (req as AuthedRequest).deviceRole = session.role;
    (req as AuthedRequest).deviceId = String(session.device_id || '');
    touchSession(sid);
    // 记录本机最近一次请求的公网出口 IP（密文落库，60 秒节流），供已授权对方查看
    touchSessionIp(sid, clientIpOf(req));
    /*
     * 版本号随请求刷新：客户端在全局 header 带一次 X-Client-Version，
     * 升级后第一次请求后台就能看到新版本，不用等重新登录。
     * 会话刚查过，直接内存比对，只有真的变了才写库。
     */
    const cv = clientVersionOf(req);
    if (cv && String(session.client_version || '') !== cv) {
      db.prepare('UPDATE device_sessions SET client_version=? WHERE id=?').run(cv, sid);
    }
    // 后台禁用的账号：已签发的 JWT 立即作废，所有设备掉线
    const account = db.prepare('SELECT status FROM users WHERE id=?').get(userId) as any;
    if (account && account.status && account.status !== 'normal') {
      res.status(401).json({ ok: false, code: 'ACCOUNT_DISABLED', message: '该账号已被管理员禁用，请联系客服' });
      return;
    }
    (req as AuthedRequest).userId = userId;
    // 按设备记心跳：共享设备在线不能把「人」算成在线，在线判定只看主设备
    touchPresence(userId, (req as AuthedRequest).deviceId || '');
    next();
  } catch {
    res.status(401).json({ ok: false, message: '登录已过期，请重新登录' });
  }
}

/**
 * 账号级写操作只允许主设备：
 * 共享设备（companion）能看、能发消息、能上传自己的位置与手机状态，
 * 但不能改资料 / 状态 / 留存开关 / 配对关系 / 设备授权。
 */
export function requireOwner(req: Request, res: Response, next: NextFunction) {
  if (deviceRoleOf(req) === 'companion') {
    res.status(403).json({
      ok: false,
      code: 'READONLY_DEVICE',
      message: '这台手机是共享查看设备，只能查看和发消息，不能修改账号设置',
    });
    return;
  }
  next();
}

// 简单内存限流：登录/注册每个 IP 每分钟最多 30 次
const buckets = new Map<string, { count: number; reset: number }>();
export function authRateLimit(req: Request, res: Response, next: NextFunction) {
  const key = clientIpOf(req);
  const now = Date.now();
  /*
   * 1.4.0：桶按 IP 无界增长 —— 被代理池扫一轮就是几万条常驻内存。
   * 超阈值时清掉已过窗口的桶，保留仍在计数的。
   */
  if (buckets.size > 5000) {
    for (const [k, b] of buckets) {
      if (b.reset < now) buckets.delete(k);
    }
  }
  const bucket = buckets.get(key);
  if (!bucket || bucket.reset < now) {
    buckets.set(key, { count: 1, reset: now + 60_000 });
    next();
    return;
  }
  bucket.count += 1;
  if (bucket.count > 30) {
    res.status(429).json({ ok: false, message: '请求过于频繁，请稍后再试' });
    return;
  }
  next();
}

// 用于「账号不存在」时也执行一次 bcrypt，抹平时间差
const DUMMY_HASH = bcrypt.hashSync('todaylink-dummy-password', 10);

export const authRouter = Router();

/**
 * 发送注册验证码（1.2.0）。
 *
 * 这是全项目**唯一**能把钱花出去的公网端点，四层约束缺一不可：
 *  1. authRateLimit：同 IP 每分钟 30 次（和登录共用一套内存桶）；
 *  2. 已注册的号码直接 409，不发短信 —— 省一条是一条；
 *  3. `issueSmsCode` 内部还有同号 60 秒 / 同号 24 小时 10 条 / 同 IP 1 小时 20 条 /
 *     全局每分钟 100 条，落库统计，`systemctl restart` 不会清零；
 *  4. 上游没开通（没配模板）直接 503，绝不静默成功。
 *
 * 只开放 `register`：login / reset 还没有业务流程，先不给出入口，
 * 免得留一个「能发任意验证码」的口子。
 */
authRouter.post('/sms-code', authRateLimit, async (req, res) => {
  const phone = String(req.body?.phone || '').trim();
  const purpose = String(req.body?.purpose || 'register').trim();

  if (!/^1[3-9]\d{9}$/.test(phone)) {
    res.status(400).json({ ok: false, message: '请输入 11 位手机号' });
    return;
  }
  if (purpose !== 'register' && purpose !== 'login') {
    res.status(400).json({ ok: false, message: '不支持的验证码用途' });
    return;
  }

  const exists = db.prepare('SELECT id, status FROM users WHERE account=?').get(phone) as any;

  if (purpose === 'register') {
    /*
     * 1.3.0：注册默认关闭 —— 账号只能由后台开通。
     * 这里再挡一次，不依赖 index.ts 里那条 app.post 拦截（它靠注册顺序生效，太脆）。
     */
    if (String(process.env.ALLOW_REGISTRATION || 'false').toLowerCase() !== 'true') {
      res.status(403).json({ ok: false, code: 'REGISTER_CLOSED', message: '注册已关闭，请联系管理员开通账号' });
      return;
    }
    if (exists) {
      res.status(409).json({ ok: false, code: 'ACCOUNT_EXISTS', message: '该手机号已注册，请直接登录' });
      return;
    }
  } else {
    // 登录发码：号码没账号就不发。直接告知，不让用户等一条永远不会来的短信。
    if (!exists) {
      res.status(404).json({ ok: false, code: 'ACCOUNT_NOT_FOUND', message: '该手机号还没有账号，请联系管理员开通' });
      return;
    }
    if (exists.status && exists.status !== 'normal') {
      res.status(403).json({ ok: false, code: 'ACCOUNT_DISABLED', message: '该账号已被停用，请联系管理员' });
      return;
    }
  }

  const r = await issueSmsCode({ phone, purpose, ip: clientIpOf(req) });
  if (!r.ok) {
    const status = r.code === 'TOO_FREQUENT' ? 429 : 503;
    res.status(status).json({
      ok: false, code: r.code, message: r.message, retryAfterSec: r.retryAfterSec,
    });
    return;
  }
  res.json({ ok: true, cooldownSec: r.cooldownSec, expiresInSec: r.expiresInSec });
});

authRouter.post('/register', authRateLimit, (req, res) => {
  /*
   * 1.3.0：注册默认关闭，账号只能由后台（/api/admin/users/create）开通。
   *
   * 为什么在路由里再挡一次：index.ts 里那条 403 拦截依赖「app.post 早于 app.use(router)」
   * 的注册顺序，任何一次路由重排都会让它失效，而且是静默失效 —— 注册悄悄又开了。
   * 开关判断写在真正处理注册的地方，才不会有这种暗坑。
   */
  if (String(process.env.ALLOW_REGISTRATION || 'false').toLowerCase() !== 'true') {
    res.status(403).json({ ok: false, code: 'REGISTER_CLOSED', message: '注册已关闭，请联系管理员开通账号' });
    return;
  }

  const account = String(req.body?.account || '').trim().toLowerCase();
  const password = String(req.body?.password || '');
  const name = String(req.body?.name || '').trim() || account;

  if (account.length < 3 || account.length > 64) {
    res.status(400).json({ ok: false, message: '账号长度需在 3-64 个字符之间' });
    return;
  }
  if (!/^[a-z0-9._@+-]+$/.test(account)) {
    res.status(400).json({ ok: false, message: '账号只能包含字母、数字、. _ @ + -' });
    return;
  }
  // 纯数字账号按手机号账号处理：必须是 1[3-9] 开头的标准 11 位手机号
  if (/^\d+$/.test(account) && !/^1[3-9]\d{9}$/.test(account)) {
    res.status(400).json({ ok: false, message: '手机号账号需为标准 11 位手机号（1[3-9] 开头）' });
    return;
  }
  if (password.length < 6 || password.length > 72) {
    res.status(400).json({ ok: false, message: '密码长度需在 6-72 个字符之间' });
    return;
  }
  if (name.length > 40) {
    res.status(400).json({ ok: false, message: '昵称过长' });
    return;
  }

  const exists = db.prepare('SELECT id FROM users WHERE account = ?').get(account);
  if (exists) {
    res.status(409).json({ ok: false, message: '该账号已被注册' });
    return;
  }

  /*
   * 1.2.0：手机号注册必须带短信验证码。
   *
   * 只管手机号：项目早期允许字母数字账号（邮箱式），那些账号没有手机可发码，
   * 强行要求等于把老路径堵死。邮箱注册保留原样，`REGISTER_REQUIRE_SMS=0` 可整体关掉。
   *
   * 校验放在「已注册检查」之后：重复注册先被 409 挡住，不浪费一次验证码消费 ——
   * 用户重试注册时手里的码还能用。
   */
  const smsRequired = String(process.env.REGISTER_REQUIRE_SMS ?? '1').trim() !== '0';
  if (smsRequired && /^1[3-9]\d{9}$/.test(account)) {
    const smsCode = String(req.body?.smsCode || '').trim();
    if (!smsCode) {
      res.status(400).json({ ok: false, code: 'SMS_REQUIRED', message: '请填写短信验证码' });
      return;
    }
    const v = verifySmsCode(account, 'register', smsCode);
    if (!v.ok) {
      const messages: Record<string, string> = {
        NO_CODE: '验证码已失效，请重新获取',
        EXPIRED: '验证码已过期，请重新获取',
        MISMATCH: '验证码不正确',
        TOO_MANY: '验证码错误次数过多，请重新获取',
        USED: '验证码已被使用，请重新获取',
      };
      res.status(400).json({
        ok: false,
        code: 'BAD_SMS_CODE',
        reason: v.reason,
        message: messages[String(v.reason)] || '验证码校验失败',
      });
      return;
    }
  }

  const id = uuid();
  const hash = bcrypt.hashSync(password, 10);
  db.prepare('INSERT INTO users (id, account, password_hash, name, created_at) VALUES (?,?,?,?,?)')
    .run(id, account, hash, name, nowMs());

  // 注册也必须建会话：无 sid 的令牌无法被吊销，登出/解绑/强制下线对它全部无效。
  const deviceId = String(req.body?.deviceId || '').trim().slice(0, 64) || `legacy:${id}`;
  const deviceName = String(req.body?.deviceName || '').trim().slice(0, 48) || '未知设备';
  const platform = String(req.body?.platform || 'android').trim().slice(0, 16) || 'android';
  const session = createSession(id, deviceId, deviceName, platform, 'owner', clientVersionOf(req));
  res.json({
    ok: true,
    token: signToken(id, session.id, session.role),
    user: publicUser({ id, account, name }),
    deviceRole: 'owner',
    device: sessionDto(session),
  });
});

/**
 * 换设备登录用的人机验证码。
 *
 * 只放内存：这是「此刻这台手机要不要接手」的一次性凭据，不是业务数据，
 * 进程重启就该作废；落库反而要额外清理过期行。
 * 内容和设备绑定 —— 拿到 id 也没法在另一台手机上用。
 */
interface LoginChallenge {
  id: string;
  userId: string;
  deviceId: string;
  question: string;
  answer: number;
  expiresAt: number;
  fails: number;
}

const loginChallenges = new Map<string, LoginChallenge>();
const CHALLENGE_TTL_MS = 5 * 60_000;
const CHALLENGE_MAX_FAILS = 3;

/**
 * 生成一道算术题。
 *
 * 用减法时保证被减数更大，避免出现负数答案让用户算得别扭；
 * 乘法把两个因子压到 2~9，心算一两秒能出结果。
 */
function issueLoginChallenge(userId: string, deviceId: string): LoginChallenge {
  const now = Date.now();
  // 顺手清掉过期的，Map 不会自己收缩
  for (const [key, item] of loginChallenges) {
    if (item.expiresAt <= now) loginChallenges.delete(key);
  }

  const a = randomInt(30, 80);
  const b = randomInt(10, 30);
  const op = ['+', '-', '×'][randomInt(0, 3)];

  let question: string;
  let answer: number;
  if (op === '+') {
    question = `${a} + ${b} = ?`;
    answer = a + b;
  } else if (op === '-') {
    question = `${a} - ${b} = ?`;
    answer = a - b;
  } else {
    const x = (a % 8) + 2;
    const y = (b % 8) + 2;
    question = `${x} × ${y} = ?`;
    answer = x * y;
  }

  const challenge: LoginChallenge = {
    id: uuid(),
    userId,
    deviceId,
    question,
    answer,
    expiresAt: now + CHALLENGE_TTL_MS,
    fails: 0,
  };
  loginChallenges.set(challenge.id, challenge);
  return challenge;
}

authRouter.post('/login', authRateLimit, (req, res) => {
  const account = String(req.body?.account || '').trim().toLowerCase();
  const password = String(req.body?.password || '');
  const ip = clientIpOf(req);
  const accKey = `login:acc:${account}`;
  const ipKey = `login:ip:${ip}`;

  // 阶梯锁定：账号维度优先（防代理池撞库），再叠加 IP 维度
  const accLock = checkLock(accKey);
  if (accLock.locked) {
    sendLocked(res, accLock.retryAfterSec, '该账号尝试次数过多，请稍后再试');
    return;
  }
  const ipLock = checkLock(ipKey);
  if (ipLock.locked) {
    sendLocked(res, ipLock.retryAfterSec);
    return;
  }

  const row = db.prepare('SELECT * FROM users WHERE account = ?').get(account) as any;

  // 账号不存在时也跑一次 bcrypt，避免用响应时间探测账号是否存在
  const hash = row ? row.password_hash : DUMMY_HASH;
  const passwordOk = bcrypt.compareSync(password, hash);

  if (!row || !passwordOk) {
    recordFail(accKey, 'account');
    const st = recordFail(ipKey, 'ip');
    if (st.locked) {
      sendLocked(res, st.retryAfterSec);
      return;
    }
    res.status(401).json({ ok: false, message: '账号或密码错误' });
    return;
  }

  // 后台禁用 / 已注销的账号不能重新登录（requireAuth 只挡已有 token，这里挡新签发）
  if (row.status && row.status !== 'normal') {
    res.status(403).json({
      ok: false,
      code: 'ACCOUNT_DISABLED',
      message: row.status === 'deleted' ? '该账号已注销' : '该账号已被管理员禁用，请联系客服',
    });
    return;
  }

  recordSuccess(accKey);
  recordSuccess(ipKey);

  const deviceId = String(req.body?.deviceId || '').trim().slice(0, 64);
  const deviceName = String(req.body?.deviceName || '').trim().slice(0, 48) || '未知设备';
  const platform = String(req.body?.platform || 'android').trim().slice(0, 16) || 'android';
  // 登录时上传的客户端版本（body.clientVersion 或 header X-Client-Version）
  const clientVersion = clientVersionOf(req);

  /*
   * 老客户端（1.0.5 及以前）不带 deviceId：以前直接签一个无 sid 的「主设备 token」，
   * requireAuth 对这类 token 不查会话直接放行，于是登出、解绑、强制下线全部无效，
   * 旧令牌甚至能通过 reactivateSession 把 revoked 会话改回 active 自我复活。
   * 现在统一建一条真实会话（同一账号复用同一条 legacy 会话），token 一律带 sid。
   */
  if (!deviceId) {
    const legacyId = `legacy:${row.id}`;
    const legacy = sessionByDevice(row.id, legacyId);
    const session = legacy
      ? reactivateSession(legacy.id, deviceName, platform, 'owner', clientVersion)
      : createSession(row.id, legacyId, deviceName, platform, 'owner', clientVersion);
    revokeOtherOwnerSessions(row.id, session.id);
    res.json({
      ok: true,
      token: signToken(row.id, session.id, session.role),
      user: publicUser(row),
      deviceRole: 'owner',
      device: sessionDto(session),
    });
    return;
  }

  // 1) 这台手机之前登录过且会话还有效 → 直接进
  const existing = sessionByDevice(row.id, deviceId);
  if (existing && existing.status === 'active') {
    touchSession(existing.id);
    // 升级后重新登录：把新版本号刷到这台设备的会话上
    setSessionVersion(existing.id, clientVersion);
    res.json({
      ok: true,
      token: signToken(row.id, existing.id, existing.role),
      user: publicUser(row),
      deviceRole: existing.role,
      device: sessionDto(existing),
    });
    return;
  }

  /*
   * 1.1.0：单设备在线。
   *
   * 从「多设备共享账号」改成「同一时间只有一台在线」：
   * 换手机登录不允许静默顶号，也不再走「向主设备发申请、等对方点同意」——
   * 对方可能已经睡了，用户就卡在门口。
   *
   * 现在的规则：
   * - 本机会话还有效 → 直接进（刚重装、令牌过期重登都不打扰）；
   * - 除本机外没有别的设备在线 → 直接成为唯一在线设备；
   * - 已有另一台在用 → 返回一道服务端生成的算术验证码。
   *   答对了才建会话，建完立刻把原来那台踢下线（revoke + 断 WS）。
   *   验证码只存在内存里，5 分钟过期，错 3 次作废。
   */
  const others = activeSessions(row.id).filter((s) => s.device_id !== deviceId);

  if (others.length === 0) {
    const session = existing
      ? reactivateSession(existing.id, deviceName, platform, 'owner', clientVersion)
      : createSession(row.id, deviceId, deviceName, platform, 'owner', clientVersion);
    revokeOtherOwnerSessions(row.id, session.id);
    res.json({
      ok: true,
      token: signToken(row.id, session.id, 'owner'),
      user: publicUser(row),
      deviceRole: 'owner',
      device: sessionDto(session),
    });
    return;
  }

  const challenge = issueLoginChallenge(row.id, deviceId);
  const online = others[0];
  res.json({
    ok: true,
    needVerify: true,
    challenge: {
      id: challenge.id,
      question: challenge.question,
      expiresAt: challenge.expiresAt,
    },
    onlineDevice: {
      name: online.device_name || '另一台手机',
      platform: online.platform || 'android',
      lastSeenAt: getDeviceLastSeen(row.id, String(online.device_id || '')),
    },
    message: '这个账号正在另一台设备上使用，验证后可以接手登录',
  });
});


/**
 * 验证码登录（1.3.0）。
 *
 * 和密码登录的差别只有一个：**不返回算术题**。
 * 能收到这条短信已经证明「这个号码在他手上」，再让人答一道题只是添堵；
 * 代价是「知道手机号且能收短信」就能把原设备踢下线 —— 这个强度和密码登录一致，
 * 密码泄露的结果也一样，所以不额外加一道。
 *
 * 仍然只签一条真实会话（带 sid）：登出、解绑、后台强制下线对它都有效。
 */
authRouter.post('/login-sms', authRateLimit, (req, res) => {
  const phone = String(req.body?.phone || req.body?.account || '').trim();
  const code = String(req.body?.code || req.body?.smsCode || '').trim();

  if (!/^1[3-9]\d{9}$/.test(phone)) {
    res.status(400).json({ ok: false, message: '请输入 11 位手机号' });
    return;
  }
  if (!code) {
    res.status(400).json({ ok: false, message: '请填写短信验证码' });
    return;
  }

  const v = verifySmsCode(phone, 'login', code);
  if (!v.ok) {
    const messages: Record<string, string> = {
      NO_CODE: '验证码已失效，请重新获取',
      EXPIRED: '验证码已过期，请重新获取',
      MISMATCH: '验证码不正确',
      TOO_MANY: '验证码错误次数过多，请重新获取',
      USED: '验证码已被使用，请重新获取',
    };
    res.status(400).json({
      ok: false, code: 'BAD_SMS_CODE', reason: v.reason,
      message: messages[String(v.reason)] || '验证码校验失败',
    });
    return;
  }

  const row = db.prepare('SELECT * FROM users WHERE account=?').get(phone) as any;
  if (!row) {
    res.status(401).json({ ok: false, message: '账号不存在' });
    return;
  }
  if (row.status && row.status !== 'normal') {
    res.status(403).json({
      ok: false,
      code: 'ACCOUNT_DISABLED',
      message: row.status === 'deleted' ? '该账号已注销' : '该账号已被管理员禁用，请联系客服',
    });
    return;
  }

  const deviceId = String(req.body?.deviceId || '').trim().slice(0, 64) || `legacy:${row.id}`;
  const deviceName = String(req.body?.deviceName || '').trim().slice(0, 48) || '未知设备';
  const platform = String(req.body?.platform || 'android').trim().slice(0, 16) || 'android';
  const existing = sessionByDevice(row.id, deviceId);
  const session = existing && existing.status === 'active'
    ? reactivateSession(existing.id, deviceName, platform, 'owner', clientVersionOf(req))
    : createSession(row.id, deviceId, deviceName, platform, 'owner', clientVersionOf(req));
  revokeOtherOwnerSessions(row.id, session.id);

  res.json({
    ok: true,
    token: signToken(row.id, session.id, session.role),
    user: publicUser(row),
    deviceRole: 'owner',
    device: sessionDto(session),
  });
});

/**
 * 换设备登录第二段：答对验证码后接手。
 *
 * 为什么这里还要再带一次账号密码：
 * 验证码 id 是明文返回给客户端的，只凭 id + 答案就能换 token 的话，
 * 任何截获了一次响应的人都能接管账号。密码走同一个 bcrypt 校验，
 * 顺带复用同一套阶梯锁定。
 */
authRouter.post('/login/verify', authRateLimit, (req, res) => {
  const account = String(req.body?.account || '').trim().toLowerCase();
  const password = String(req.body?.password || '');
  const ip = clientIpOf(req);
  const accKey = `login:acc:${account}`;
  const ipKey = `login:ip:${ip}`;

  const accLock = checkLock(accKey);
  if (accLock.locked) {
    sendLocked(res, accLock.retryAfterSec, '该账号尝试次数过多，请稍后再试');
    return;
  }
  const ipLock = checkLock(ipKey);
  if (ipLock.locked) {
    sendLocked(res, ipLock.retryAfterSec);
    return;
  }

  const row = db.prepare('SELECT * FROM users WHERE account = ?').get(account) as any;
  const hash = row ? row.password_hash : DUMMY_HASH;
  const passwordOk = bcrypt.compareSync(password, hash);
  if (!row || !passwordOk) {
    recordFail(accKey, 'account');
    const st = recordFail(ipKey, 'ip');
    if (st.locked) {
      sendLocked(res, st.retryAfterSec);
      return;
    }
    res.status(401).json({ ok: false, message: '账号或密码错误' });
    return;
  }
  if (row.status && row.status !== 'normal') {
    res.status(403).json({
      ok: false,
      code: 'ACCOUNT_DISABLED',
      message: row.status === 'deleted' ? '该账号已注销' : '该账号已被管理员禁用',
    });
    return;
  }

  const deviceId = String(req.body?.deviceId || '').trim().slice(0, 64);
  const deviceName = String(req.body?.deviceName || '').trim().slice(0, 48) || '未知设备';
  const platform = String(req.body?.platform || 'android').trim().slice(0, 16) || 'android';
  // 登录时上传的客户端版本（body.clientVersion 或 header X-Client-Version）
  const clientVersion = clientVersionOf(req);
  const challengeId = String(req.body?.challengeId || '');
  const answer = Number(req.body?.answer);

  if (!deviceId || !challengeId) {
    res.status(400).json({ ok: false, message: '缺少设备或验证信息' });
    return;
  }

  const challenge = loginChallenges.get(challengeId);
  if (!challenge || challenge.userId !== row.id || challenge.deviceId !== deviceId) {
    res.status(400).json({ ok: false, code: 'CHALLENGE_INVALID', message: '验证已失效，请重新获取' });
    return;
  }
  if (challenge.expiresAt <= Date.now()) {
    loginChallenges.delete(challengeId);
    res.status(410).json({ ok: false, code: 'CHALLENGE_EXPIRED', message: '验证已过期，请重新获取' });
    return;
  }
  if (challenge.fails >= CHALLENGE_MAX_FAILS) {
    loginChallenges.delete(challengeId);
    res.status(429).json({ ok: false, code: 'CHALLENGE_LOCKED', message: '错太多次了，重新获取一道题' });
    return;
  }
  if (!Number.isFinite(answer) || answer !== challenge.answer) {
    challenge.fails += 1;
    res.status(400).json({
      ok: false,
      code: 'CHALLENGE_WRONG',
      message: '答案不对，再算一次',
      remaining: Math.max(0, CHALLENGE_MAX_FAILS - challenge.fails),
    });
    return;
  }
  loginChallenges.delete(challengeId);

  /*
   * 接手就是踢人：先把所有别的设备 revoke 并断开它们的 WS。
   *
   * 顺序很重要 —— 必须先 revoke 再建新会话。反过来的话，新会话刚 active
   * 就被当作「别的设备」一起扫掉，用户刚进来又被踢一次。
   */
  const kicked: string[] = [];
  for (const session of activeSessions(row.id)) {
    if (session.device_id === deviceId) continue;
    // 不是「踢下线」，是「授权全部释放」：会话、定位展示、待办申请一起清
    releaseDeviceAuthorization(row.id, session);
    kicked.push(session.device_name || '另一台设备');
  }

  const existing = sessionByDevice(row.id, deviceId);
  const session = existing
    ? reactivateSession(existing.id, deviceName, platform, 'owner', clientVersion)
    : createSession(row.id, deviceId, deviceName, platform, 'owner', clientVersion);

  recordSuccess(accKey);
  recordSuccess(ipKey);

  console.warn(
    `[auth] 设备接手: ${row.account} ${deviceId}(${deviceName}) 接手，踢下 ${kicked.length} 台`,
  );

  res.json({
    ok: true,
    token: signToken(row.id, session.id, 'owner'),
    user: publicUser(row),
    deviceRole: 'owner',
    device: sessionDto(session),
    kicked,
  });
});

authRouter.get('/me', requireAuth, (req, res) => {
  const row = db.prepare('SELECT * FROM users WHERE id = ?').get(userIdOf(req)) as any;
  if (!row) {
    res.status(404).json({ ok: false, message: '用户不存在' });
    return;
  }
  const sid = (req as AuthedRequest).sessionId || '';
  const session = sid ? sessionById(sid) : undefined;
  res.json({
    ok: true,
    user: publicUser(row),
    deviceRole: deviceRoleOf(req),
    device: session ? sessionDto(session) : null,
  });
});

/**
 * 退出登录：顺手把本机这条会话置为 revoked。
 * 不这么做的话，原手机退出后会话还挂着，新手机再登录会被要求「向一台已经退出的手机申请绑定」，
 * 直接死锁。
 */
authRouter.post('/logout', requireAuth, (req, res) => {
  const sid = (req as AuthedRequest).sessionId || '';
  if (sid) {
    db.prepare("UPDATE device_sessions SET status='revoked' WHERE id=?").run(sid);
    // 只改库不够：已建立的 WS 连接不会自己断，还会继续收聊天/位置/设备推送
    try {
      closeSessionSockets(userIdOf(req), sid);
    } catch {
      /* 断连失败不影响退出登录本身 */
    }
  }
  res.json({ ok: true });
});
