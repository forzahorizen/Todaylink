import { Router } from 'express';
import { randomInt } from 'node:crypto';
import { db, uuid, nowMs, publicUser } from './db';
import { requireAuth, requireOwner, userIdOf, clientIpOf } from './auth';
import { checkLock, recordFail, recordSuccess, sendLocked } from './guard';

export const SCOPES = ['location', 'device', 'usage', 'calls'] as const;
export type Scope = (typeof SCOPES)[number];

export const pairsRouter = Router();

function consentRow(pairId: string, userId: string): any {
  return db.prepare('SELECT * FROM consents WHERE pair_id=? AND user_id=?').get(pairId, userId);
}

function consentDto(row: any) {
  return {
    location: !!(row && Number(row.location) === 1),
    device: !!(row && Number(row.device) === 1),
    usage: !!(row && Number(row.usage) === 1),
    calls: !!(row && Number(row.calls) === 1),
  };
}

/**
 * 判断 viewer 是否有权读取 owner 的某类数据：
 * 1) 读自己的数据永远允许；
 * 2) 必须是 active 配对；
 * 3) owner 必须显式授权该 scope。
 */
export function assertScope(viewerId: string, ownerId: string, scope: Scope): boolean {
  if (viewerId === ownerId) return true;
  const pair = db.prepare(`
    SELECT * FROM pairs
    WHERE status='active'
      AND ((guardian_id=? AND ward_id=?) OR (guardian_id=? AND ward_id=?))
    LIMIT 1
  `).get(viewerId, ownerId, ownerId, viewerId) as any;
  if (!pair) return false;
  const consent = consentRow(pair.id, ownerId);
  return !!(consent && Number(consent[scope]) === 1);
}

export function activePartnerIds(userId: string): string[] {
  const rows = db.prepare(`
    SELECT guardian_id, ward_id FROM pairs
    WHERE status='active' AND (guardian_id=? OR ward_id=?)
  `).all(userId, userId) as any[];
  return rows.map((r) => (r.guardian_id === userId ? r.ward_id : r.guardian_id));
}

/**
 * 取当前用户唯一的 active 配对（含 pair id）。
 *
 * redeem 时已经保证一个人只能有一条 active 配对，所以这里取到的就是全部作用域。
 * 相册按 pair_id 隔离：照片、删除请求、记录都用它做鉴权边界，
 * 而不是用「两人 id 排序拼出来的伪 pairId」—— 解绑再配对后
 * 新 pair 的 id 不同，旧相册自然读不到，不会串到新关系里。
 */
export function activePairOf(userId: string): { id: string; partnerId: string } | null {
  const row = db.prepare(`
    SELECT id, guardian_id, ward_id FROM pairs
    WHERE status='active' AND (guardian_id=? OR ward_id=?)
    ORDER BY created_at DESC
    LIMIT 1
  `).get(userId, userId) as any;
  if (!row) return null;
  return { id: row.id, partnerId: row.guardian_id === userId ? row.ward_id : row.guardian_id };
}

pairsRouter.get('/', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const rows = db.prepare(`
    SELECT * FROM pairs
    WHERE status='active' AND (guardian_id=? OR ward_id=?)
    ORDER BY created_at DESC
  `).all(me, me) as any[];

  const pairs = rows.map((p) => {
    const partnerId = p.guardian_id === me ? p.ward_id : p.guardian_id;
    const partner = db.prepare('SELECT * FROM users WHERE id=?').get(partnerId) as any;
    return {
      id: p.id,
      role: p.guardian_id === me ? 'guardian' : 'ward',
      createdAt: p.created_at,
      partner: publicUser(partner),
      myConsent: consentDto(consentRow(p.id, me)),
      partnerConsent: consentDto(consentRow(p.id, partnerId)),
    };
  });

  res.json({ ok: true, pairs });
});

pairsRouter.post('/code', requireAuth, requireOwner, (req, res) => {
  const me = userIdOf(req);

  // 同一人只保留一个未使用配对码
  db.prepare('DELETE FROM pair_codes WHERE guardian_id=? AND used=0').run(me);

  let code = '';
  for (let i = 0; i < 10; i += 1) {
    const candidate = String(randomInt(100000, 1000000));
    const exists = db.prepare('SELECT 1 FROM pair_codes WHERE code=?').get(candidate);
    if (!exists) {
      code = candidate;
      break;
    }
  }
  if (!code) {
    res.status(500).json({ ok: false, message: '生成配对码失败，请重试' });
    return;
  }

  const expiresAt = nowMs() + 10 * 60 * 1000;
  db.prepare('INSERT INTO pair_codes (code, guardian_id, expires_at, used) VALUES (?,?,?,0)')
    .run(code, me, expiresAt);

  res.json({ ok: true, code, expiresAt });
});

pairsRouter.post('/redeem', requireAuth, requireOwner, (req, res) => {
  const me = userIdOf(req);
  const code = String(req.body?.code || '').trim();
  const ip = clientIpOf(req);
  const userKey = `redeem:user:${me}`;
  const ipKey = `redeem:ip:${ip}`;

  // 6 位配对码只有 100 万种组合，必须限速，否则可以被枚举
  const userLock = checkLock(userKey);
  if (userLock.locked) {
    sendLocked(res, userLock.retryAfterSec, '尝试次数过多，请稍后再试');
    return;
  }
  const ipLock = checkLock(ipKey);
  if (ipLock.locked) {
    sendLocked(res, ipLock.retryAfterSec);
    return;
  }

  const row = db.prepare('SELECT * FROM pair_codes WHERE code=?').get(code) as any;

  const fail = () => {
    recordFail(userKey, 'account');
    const st = recordFail(ipKey, 'ip');
    if (st.locked) {
      sendLocked(res, st.retryAfterSec);
      return true;
    }
    return false;
  };

  if (!row) {
    if (!fail()) res.status(404).json({ ok: false, message: '配对码无效' });
    return;
  }
  if (Number(row.used) === 1) {
    res.status(409).json({ ok: false, message: '该配对码已被使用' });
    return;
  }
  if (Number(row.expires_at) < nowMs()) {
    res.status(410).json({ ok: false, message: '配对码已过期，请让对方重新生成' });
    return;
  }
  if (row.guardian_id === me) {
    res.status(400).json({ ok: false, message: '不能与自己配对' });
    return;
  }

  /*
   * 同时只允许一条 active 配对。
   * 以前只检查「这两人之间是否已配对」，于是 A 可以既有 A-B 又有 A-C；
   * 但发消息/报备/typing 一律取 activePartnerIds(me)[0]，且 SQL 没有 ORDER BY，
   * 结果其中一个配对方静默收不到消息却能读数据。
   */
  const other = db.prepare(`
    SELECT id, guardian_id, ward_id FROM pairs
    WHERE status='active' AND (guardian_id IN (?,?) OR ward_id IN (?,?))
    LIMIT 1
  `).get(me, row.guardian_id, me, row.guardian_id) as any;
  if (other) {
    const betweenUs =
      (other.guardian_id === me && other.ward_id === row.guardian_id) ||
      (other.guardian_id === row.guardian_id && other.ward_id === me);
    res.status(409).json({
      ok: false,
      message: betweenUs ? '你们已经配对，无需重复绑定' : '已有其它配对关系，请先解除后再绑定',
    });
    return;
  }

  const pairId = uuid();
  const tx = db.transaction(() => {
    db.prepare('INSERT INTO pairs (id, guardian_id, ward_id, status, created_at) VALUES (?,?,?,?,?)')
      .run(pairId, row.guardian_id, me, 'active', nowMs());
    db.prepare('UPDATE pair_codes SET used=1 WHERE code=?').run(code);
    // P0：新配对默认零授权，用户需在客户端逐项显式开通（旧配对保留现状，等客户端升级后重新确认）
    const insertConsent = db.prepare(`
      INSERT INTO consents (pair_id, user_id, location, device, usage, calls, updated_at)
      VALUES (?,?,0,0,0,0,?)
    `);
    insertConsent.run(pairId, row.guardian_id, nowMs());
    insertConsent.run(pairId, me, nowMs());
  });
  tx();

  recordSuccess(userKey);
  recordSuccess(ipKey);

  res.json({
    ok: true,
    pair: {
      id: pairId,
      partnerId: row.guardian_id,
      role: 'ward',
    },
  });
});

pairsRouter.post('/:id/consent', requireAuth, requireOwner, (req, res) => {
  const me = userIdOf(req);
  const pairId = String(req.params.id || '');
  const pair = db.prepare("SELECT * FROM pairs WHERE id=? AND status='active'").get(pairId) as any;

  if (!pair || (pair.guardian_id !== me && pair.ward_id !== me)) {
    res.status(403).json({ ok: false, message: '无权操作该配对' });
    return;
  }

  const scopes = req.body?.scopes || {};
  const value = (name: Scope) => (scopes[name] === true ? 1 : 0);

  db.prepare(`
    INSERT INTO consents (pair_id, user_id, location, device, usage, calls, updated_at)
    VALUES (?,?,?,?,?,?,?)
    ON CONFLICT(pair_id, user_id) DO UPDATE SET
      location=excluded.location,
      device=excluded.device,
      usage=excluded.usage,
      calls=excluded.calls,
      updated_at=excluded.updated_at
  `).run(
    pairId,
    me,
    value('location'),
    value('device'),
    value('usage'),
    value('calls'),
    nowMs(),
  );

  res.json({ ok: true });
});

pairsRouter.delete('/:id', requireAuth, requireOwner, (req, res) => {
  const me = userIdOf(req);
  const pairId = String(req.params.id || '');
  const result = db.prepare(`
    UPDATE pairs SET status='revoked', revoked_at=?
    WHERE id=? AND status='active' AND (guardian_id=? OR ward_id=?)
  `).run(nowMs(), pairId, me, me);

  if (result.changes === 0) {
    res.status(404).json({ ok: false, message: '配对不存在或已解除' });
    return;
  }
  res.json({ ok: true });
});
