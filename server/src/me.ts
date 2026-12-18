import { Router } from 'express';
import bcrypt from 'bcryptjs';
import { db } from './db';
import { requireAuth, requireOwner, userIdOf } from './auth';
import { clearUserMessages, purgeUserData } from './userData';
import { closeUserSockets } from './ws';
import { clearPresence } from './presence';

/**
 * App 自助数据权利接口（P0）：
 *  - DELETE /api/me/locations  清空自己的位置历史
 *  - DELETE /api/me/messages   清空自己的聊天记录与仅被这些消息引用的附件
 *  - POST   /api/me/delete-account  密码二次确认后注销账号（清除全部服务端数据）
 *
 * 只允许主设备（owner）操作：共享查看设备（companion）不能替账号所有人删数据。
 */
export const meRouter = Router();

meRouter.delete('/locations', requireAuth, requireOwner, (req, res) => {
  const me = userIdOf(req);
  const counts: Record<string, number> = {};
  const tx = db.transaction(() => {
    for (const [name, sql, params] of [
      ['location_points', 'DELETE FROM location_points WHERE user_id=?', [me]],
      ['trips', 'DELETE FROM trips WHERE user_id=?', [me]],
      ['stays', 'DELETE FROM stays WHERE user_id=?', [me]],
      ['stay_events', 'DELETE FROM stay_events WHERE user_id=?', [me]],
      ['device_display_locations', 'DELETE FROM device_display_locations WHERE user_id=?', [me]],
      ['location_push_daily', 'DELETE FROM location_push_daily WHERE user_id=? OR partner_id=?', [me, me]],
    ] as Array<[string, string, string[]]>) {
      try {
        counts[name] = db.prepare(sql).run(...params).changes;
      } catch {
        counts[name] = 0;
      }
    }
  });
  tx();
  const deleted = Object.values(counts).reduce((a, b) => a + b, 0);
  res.json({ ok: true, deleted, tables: counts });
});

meRouter.delete('/messages', requireAuth, requireOwner, (req, res) => {
  const me = userIdOf(req);
  const cleared = clearUserMessages(me);
  res.json({ ok: true, deleted: cleared.removed, filesRemoved: cleared.filesRemoved });
});

meRouter.post('/delete-account', requireAuth, requireOwner, (req, res) => {
  const me = userIdOf(req);
  const password = String(req.body?.password || '');
  const row = db.prepare('SELECT id, password_hash FROM users WHERE id=?').get(me) as any;
  if (!row) {
    res.status(404).json({ ok: false, message: '账号不存在' });
    return;
  }
  if (!password || !bcrypt.compareSync(password, String(row.password_hash || ''))) {
    res.status(401).json({ ok: false, message: '密码不正确，注销未执行' });
    return;
  }
  const purged = purgeUserData(me, '用户自助注销');
  closeUserSockets(me);
  clearPresence(me);
  res.json({
    ok: true,
    message: '账号已注销，关联设备与服务端数据已清除',
    devicesRemoved: purged.devicesRemoved,
    pairsRemoved: purged.pairsRemoved,
    filesRemoved: purged.filesRemoved,
  });
});
