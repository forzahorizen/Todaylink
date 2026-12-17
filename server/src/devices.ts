import { Router, Request, Response } from 'express';
import { db } from './db';
import { requireAuth, requireOwner, signToken, userIdOf, releaseDeviceAuthorization, AuthedRequest } from './auth';
import { assertScope, activePartnerIds } from './pairs';
import { enqueue } from './sync';
import {
  activeOwnerSessions,
  activeSessions,
  createSession,
  ownersAllStale,
  reactivateSession,
  revokeOtherOwnerSessions,
  sessionByDevice,
  sessionById,
  sessionDto,
  setSessionVersion,
  setShareLocation,
  switchPrimary,
} from './sessions';
import { broadcastToUser, closeSessionSockets } from './ws';

/**
 * 多设备共享账号
 *
 * 设计要点：
 * - 账号只允许一个主设备（owner）。第二台手机输对密码也不直接放行，
 *   而是生成一条「绑定申请」推给主设备，主设备点同意后才签发只读 token。
 * - 主设备不会被踢下线（不挤号），两台手机各自上传自己的位置与手机状态。
 * - companion 设备能看、能发消息，但所有账号级写操作在服务端就被 403 拦住，
 *   不只靠界面藏按钮。
 */
export const devicesRouter = Router();

/**
 * 硬件稳定 ID 的格式：客户端 HardwareIdentity 用 ANDROID_ID 做 SHA-256，
 * 取前 15 字节输出 `u` + 30 位十六进制。1.0.18 之前没有这个，
 * device_id 是安装时随机生成的短 UUID / UUID 片段。
 */
const STABLE_DEVICE_ID = /^u[0-9a-f]{30}$/i;

function identityScope(row: any): string {
  const platform = String(row.platform || '').trim().toLowerCase();
  const name = String(row.device_name || '').trim().toLowerCase();
  return `${platform}|${name}`;
}

/**
 * 机型名可用于归并的前提：非空且不是「未知设备」。
 * 否则所有没上报机型的记录会挤成同一个 scope，把不相干的手机合并掉。
 */
function scopeOf(row: any): string {
  const name = String(row.device_name || '').trim().toLowerCase();
  if (!name || name === '未知设备' || name === 'unknown') return '';
  return identityScope(row);
}

/**
 * 登录记录按「硬件」归一，而不是按「安装实例」。
 *
 * 同一台手机升级到硬件稳定 ID 时，/register 只改当前会话的 device_id，
 * 之前用随机 ID 登录留下的历史会话还在表里 —— 于是列表里出现两条同名设备。
 * 稳定 ID 本身就是主键；老随机 ID 只要和某条稳定 ID 记录同机型同平台，
 * 就归到那条稳定 ID 下。完全没有稳定 ID 的老账号退化成按机型收拢，
 * 至少别让每次重新登录都多刷一条。
 */
function canonicalDeviceKey(row: any, stableByScope: Map<string, string>): string {
  const id = String(row.device_id || '');
  const scope = scopeOf(row);
  /*
   * 同平台同机型优先收敛到「该机型最新的稳定 ID」。
   *
   * debug / release 签名不同，ANDROID_ID 派生的稳定 ID 也不同 —— 同一台手机
   * 在历史列表里就会出现两个 ID 两条记录，单设备模型下这不可能是两台手机。
   * 所以稳定 ID 也要走 scope 归一，不能一看到格式合法就直接当独立设备。
   */
  const stable = scope ? stableByScope.get(scope) : undefined;
  if (stable) return stable;
  if (STABLE_DEVICE_ID.test(id)) return id;
  return scope ? `legacy|${scope}` : `legacy|${id || row.id}`;
}

/**
 * 老令牌升级：1.0.5 及更早签发的 JWT 里没有会话 ID，服务端不知道「这是哪台手机」，
 * 于是设备列表是空的、多设备审批也认不出主设备。
 *
 * 这里让持有老令牌的客户端把自己的 deviceId 报上来，直接补一条 owner 会话并换发带 sid 的令牌，
 * 用户不用退出重登、也不用重新输密码。
 *
 * 唯一例外：账号已经有另一台主设备在正常使用 → 409，让这台走正常的「退出后重新登录 + 审批」，
 * 不能凭一个老令牌就把别人的主设备顶掉。
 */
devicesRouter.post('/register', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const sid = (req as AuthedRequest).sessionId || '';
  const deviceId = String(req.body?.deviceId || '').trim().slice(0, 64);
  const deviceName = String(req.body?.deviceName || '').trim().slice(0, 48) || '未知设备';
  const platform = String(req.body?.platform || 'android').trim().slice(0, 16) || 'android';
  // 客户端版本（可选）：后台「版本与协议」页据此统计，老客户端不传则显示「未上报」
  const clientVersion = String(req.body?.clientVersion || '').trim().slice(0, 24);

  if (!deviceId) {
    res.status(400).json({ ok: false, message: '缺少 deviceId' });
    return;
  }

  /*
   * 已经是会话令牌：不重复建会话。
   *
   * 但要做一件关键的事 —— 设备标识升级。
   * 1.0.17 及更早的 deviceId 是安装时生成的随机 UUID，清数据/重装就换一个，
   * 服务端于是把同一台手机当成「新设备」，主设备重登录也要走审批。
   * 1.0.18 起改用硬件稳定 ID（Android 的 ANDROID_ID 派生），升级后第一次启动
   * 由持有有效令牌的本机把自己的 device_id 改过来，角色/权限原样保留。
   *
   * 只改「自己这条会话」，所以不存在顶掉别人主设备的可能。
   */
  if (sid) {
    const session = sessionById(sid);
    if (session && session.device_id !== deviceId) {
      const clash = sessionByDevice(me, deviceId);
      if (!clash) {
        const oldId = session.device_id;
        /*
         * 连历史数据一起改。
         * 位置点 / 手机状态 / 使用统计都是按 device_id 存的，只改会话不改数据的话，
         * 换 ID 之后「最新位置」会瞬间空掉（主设备过滤按新 ID 查不到任何点），
         * 轨迹详情、状态页也会断一节。新 ID 是全新的，不存在唯一键冲突。
         */
        const rebind = db.transaction(() => {
          db.prepare('UPDATE device_sessions SET device_id=? WHERE id=?').run(deviceId, sid);
          db.prepare('UPDATE location_points SET device_id=? WHERE user_id=? AND device_id=?')
            .run(deviceId, me, oldId);
          db.prepare('UPDATE device_status SET device_id=? WHERE user_id=? AND device_id=?')
            .run(deviceId, me, oldId);
          db.prepare('UPDATE device_display_locations SET device_id=? WHERE user_id=? AND device_id=?')
            .run(deviceId, me, oldId);
          db.prepare('UPDATE usage_device_daily SET device_id=? WHERE user_id=? AND device_id=?')
            .run(deviceId, me, oldId);
          db.prepare('UPDATE unlock_device_daily SET device_id=? WHERE user_id=? AND device_id=?')
            .run(deviceId, me, oldId);
          // 未处理的绑定申请也一起改，避免审批通过后建出第二条会话
          db.prepare("UPDATE device_requests SET device_id=? WHERE user_id=? AND device_id=? AND status='pending'")
            .run(deviceId, me, oldId);
        });
        try {
          rebind();
        } catch (e) {
          // 老库里缺某张表也不能把升级卡死：至少把会话本身改过来
          console.warn('[devices] rebind 数据迁移失败，只改会话:', (e as Error).message);
          db.prepare('UPDATE device_sessions SET device_id=? WHERE id=?').run(deviceId, sid);
        }
      }
    }
    if (clientVersion) {
      setSessionVersion(sid, clientVersion);
    }
    const fresh = sessionById(sid);
    res.json({
      ok: true,
      token: '',
      deviceRole: fresh?.role || 'owner',
      device: fresh ? sessionDto(fresh) : null,
    });
    return;
  }

  const existing = sessionByDevice(me, deviceId);
  if (existing && existing.status === 'active') {
    setSessionVersion(existing.id, clientVersion);
    res.json({
      ok: true,
      token: signToken(me, existing.id, existing.role),
      deviceRole: existing.role,
      device: sessionDto(existing),
    });
    return;
  }

  const owners = activeOwnerSessions(me);
  const otherOwner = owners.find((o) => o.device_id !== deviceId);
  if (otherOwner && !ownersAllStale(me)) {
    res.status(409).json({
      ok: false,
      code: 'DEVICE_APPROVAL_REQUIRED',
      message: '账号已在另一台手机上登录，请退出后重新登录并申请共享',
    });
    return;
  }

  const session = existing
    ? reactivateSession(existing.id, deviceName, platform, 'owner', clientVersion)
    : createSession(me, deviceId, deviceName, platform, 'owner', clientVersion);
  // 主设备只保留这一台（其他 owner 会话已经失联，顺手清掉）
  revokeOtherOwnerSessions(me, session.id);

  res.json({
    ok: true,
    token: signToken(me, session.id, 'owner'),
    deviceRole: 'owner',
    device: sessionDto(session),
  });
});

/** 我这台手机 + 共享进来的设备列表 */
devicesRouter.get('/', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const sid = (req as AuthedRequest).sessionId || '';
  const isOwner = ((req as AuthedRequest).deviceRole || 'owner') === 'owner';
  /*
   * 1.1.0：这里从「当前在线设备」改成「历史登录设备」。
   *
   * 单设备在线之后，active 列表永远只有一条 —— 那就没有「设备列表」可言了。
   * 现在把已退出的会话也带回来（最多 50 条），客户端据此画登录记录：
   * status=active 的那条是当前设备，其余是历史（含被顶下线的）。
   */
  const history = db
    .prepare('SELECT * FROM device_sessions WHERE user_id=? ORDER BY last_seen_at DESC LIMIT 50')
    .all(me) as any[];

  /*
   * 同一台手机每次登录都会新建一条会话，历史列表里于是出现 N 条同名设备。
   * history 已按 last_seen_at 倒序，归一后保留第一条 = 保留最新那条记录；
   * 当前在线那条先占住自己的 key，保证不会被历史记录挤掉
   * （客户端靠 deviceId 判断哪一条标「在线」）。
   *
   * 第二道兜底：ANDROID_ID 按「设备 + 应用签名 + 用户」派生，debug / release
   * 签名不同会让同一台手机历史上拿到过多个稳定 ID。单设备在线下，同平台
   * 同机型的多条记录只可能是这台手机的旧登录，按名字再收一次，留最新的。
   */
  const stableByScope = new Map<string, string>();
  for (const row of history) {
    const id = String(row.device_id || '');
    if (!STABLE_DEVICE_ID.test(id)) continue;
    const scope = scopeOf(row);
    if (!scope) continue;
    if (!stableByScope.has(scope)) stableByScope.set(scope, id);
  }

  const seenDevices = new Set<string>();
  const seenNames = new Set<string>();
  const current = history.find((row) => row.id === sid);
  if (current) {
    seenDevices.add(canonicalDeviceKey(current, stableByScope));
    const cs = scopeOf(current);
    if (cs) seenNames.add(cs);
  }
  const devices = history.filter((row) => {
    if (row.id === sid) return true;
    const key = canonicalDeviceKey(row, stableByScope);
    if (seenDevices.has(key)) return false;
    const scope = scopeOf(row);
    if (scope && seenNames.has(scope)) return false;
    seenDevices.add(key);
    if (scope) seenNames.add(scope);
    return true;
  }).map(sessionDto);

  res.json({
    ok: true,
    currentSessionId: sid,
    devices,
    // 审批流在 1.1.0 下线，保留字段是为了老客户端不会因为缺键报错
    requests: isOwner ? [] : [],
  });
});

/**
 * 审批流在 1.1.0 已整体下线。
 *
 * 这条轮询路由以前无登录态、approved 分支不校验 expires_at、不做一次性消费，
 * 每次请求现签一个 30 天 token —— 任何历史或泄露的 requestId + secret 都是永久后门。
 * 现在和其余三条审批路由一样只回 410，不再读申请、不再签发任何令牌。
 */
const sharingRemoved = (_req: Request, res: Response) => {
  res.status(410).json({
    ok: false,
    code: 'DEVICE_SHARING_REMOVED',
    message: '账号共享已下线，请在设置里升级到新版，用验证码换设备登录',
  });
};
devicesRouter.get('/requests/:id/status', sharingRemoved);

/**
 * 主设备同意：建 companion 会话，申请方下次轮询就能拿到 token
 *
 * 1.1.0 起下线：账号不再支持「多设备共享」。
 * 换手机登录改走 /auth/login 的人机验证 + 抢占（答对即可接手，原设备立刻下线），
 * 那条路上不需要另一台手机在线点同意。这里保留路由只为让老客户端收到明确的 410，
 * 而不是一个含糊的 404。
 */
devicesRouter.post('/requests/:id/approve', requireAuth, requireOwner, sharingRemoved);
/** @deprecated 1.1.0 起不再产生 companion 会话；保留 410 只为让老客户端收到明确答复 */
devicesRouter.post('/requests/:id/approve-legacy', requireAuth, requireOwner, sharingRemoved);
devicesRouter.post('/requests/:id/reject', requireAuth, requireOwner, sharingRemoved);

/** 同账号所有在线设备（含发起方自己）都收到角色/开关变化 */
function pushAccount(userId: string, payload: Record<string, unknown>): void {
  broadcastToUser(userId, enqueue(userId, payload));
}

/**
 * 共享设备上报「自身定位展示」点。
 * 硬闸：必须是 companion 且该设备的展示开关已由用户主动打开。
 * 只写独立表，绝不进 location_points / trips / stays —— 不计入手机定位与轨迹。
 */
devicesRouter.post('/display-location', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const sid = (req as AuthedRequest).sessionId || '';
  const session = sessionById(sid);
  if (!session || session.user_id !== me || session.role !== 'companion' || Number(session.share_location || 0) !== 1) {
    res.status(403).json({ ok: false, code: 'DISPLAY_LOCATION_DISABLED', message: '该设备未开启定位展示' });
    return;
  }
  const lat = Number(req.body?.lat);
  const lon = Number(req.body?.lon);
  // 只判 isFinite 时 lat=999、ts=1e15 会入库并靠 WHERE excluded.ts >= ... 永久钉死展示点
  const now = Date.now();
  if (!Number.isFinite(lat) || !Number.isFinite(lon) || Math.abs(lat) > 90 || Math.abs(lon) > 180) {
    res.status(400).json({ ok: false, message: '坐标不合法' });
    return;
  }
  const rawTs = Number.isFinite(Number(req.body?.ts)) ? Number(req.body.ts) : now;
  const ts = rawTs > now + 5 * 60_000 || rawTs < now - 365 * 24 * 3600_000 ? now : rawTs;
  const accuracy = Number.isFinite(Number(req.body?.accuracy)) ? Number(req.body.accuracy) : 0;
  const provider = String(req.body?.provider || '').slice(0, 24);
  db.prepare(`
    INSERT INTO device_display_locations (user_id, device_id, ts, lat, lon, accuracy, provider)
    VALUES (?,?,?,?,?,?,?)
    ON CONFLICT(user_id, device_id) DO UPDATE SET
      ts=excluded.ts, lat=excluded.lat, lon=excluded.lon,
      accuracy=excluded.accuracy, provider=excluded.provider
    WHERE excluded.ts >= device_display_locations.ts
  `).run(me, session.device_id, ts, lat, lon, accuracy, provider);

  // 只给「看状态页的人」推展示点，不复用 location:update（那个会被当成手机定位）
  const payload = {
    type: 'device:location',
    userId: me,
    deviceId: session.device_id,
    point: { ts, lat, lon, accuracy, provider },
  };
  pushAccount(me, payload);
  for (const partnerId of activePartnerIds(me)) {
    if (assertScope(partnerId, me, 'location')) pushAccount(partnerId, payload);
  }
  res.json({ ok: true });
});

/**
 * 手机状态页「当前定位」栏的数据源。
 * 仅当目标设备是 companion 且展示开关开启时返回点；主设备恒返回 null
 * —— 主设备不增加该栏、也不套用额外展示逻辑。
 */
devicesRouter.get('/:id/location', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const target = String(req.query.userId || me);
  if (target !== me && !assertScope(me, target, 'location')) {
    res.status(403).json({ ok: false, message: '对方未授权该数据' });
    return;
  }
  const session = sessionById(String(req.params.id || ''));
  if (!session || session.user_id !== target || session.role !== 'companion' ||
      session.status !== 'active' || Number(session.share_location || 0) !== 1) {
    res.json({ ok: true, point: null });
    return;
  }
  const row = db.prepare(
    'SELECT * FROM device_display_locations WHERE user_id=? AND device_id=?',
  ).get(target, session.device_id) as any;
  res.json({
    ok: true,
    point: row ? {
      ts: row.ts, lat: row.lat, lon: row.lon,
      accuracy: row.accuracy, provider: row.provider,
    } : null,
  });
});

/** 切换主设备：目标升 owner，原主设备降 companion（不踢下线、不清登录态） */
devicesRouter.post('/:id/primary', requireAuth, requireOwner, (req, res) => {
  const me = userIdOf(req);
  const id = String(req.params.id || '');
  const target = sessionById(id);
  if (!target || target.user_id !== me || target.status !== 'active') {
    res.status(404).json({ ok: false, message: '设备不存在或已撤销' });
    return;
  }
  const primary = switchPrimary(me, id);
  if (!primary) {
    res.status(409).json({ ok: false, message: '切换失败' });
    return;
  }
  const devices = activeSessions(me).map(sessionDto);
  // 推给同账号所有在线设备：新主设备立即开始采集/上报，原主设备立即停止并释放定位占用
  pushAccount(me, {
    type: 'device:primary-changed',
    userId: me,
    primaryDeviceId: primary.device_id,
    primarySessionId: primary.id,
    devices,
  });
  res.json({ ok: true, primary: sessionDto(primary), devices });
});

/** 主设备开关某台共享设备的「自身定位展示」（默认关闭） */
devicesRouter.post('/:id/location-share', requireAuth, requireOwner, (req, res) => {
  const me = userIdOf(req);
  const id = String(req.params.id || '');
  const target = sessionById(id);
  if (!target || target.user_id !== me || target.status !== 'active') {
    res.status(404).json({ ok: false, message: '设备不存在或已撤销' });
    return;
  }
  if (target.role === 'owner') {
    res.status(400).json({ ok: false, message: '主设备不套用共享设备定位展示' });
    return;
  }
  const enabled = req.body?.enabled === true || req.body?.enabled === 1;
  const updated = setShareLocation(id, me, enabled);
  pushAccount(me, {
    type: 'device:location-share',
    userId: me,
    deviceId: target.device_id,
    sessionId: id,
    enabled,
  });
  res.json({ ok: true, device: updated ? sessionDto(updated) : null });
});

/** 主设备撤销某台共享手机的权限：会话作废 + 实时连接立刻断开 */
devicesRouter.delete('/:id', requireAuth, requireOwner, (req, res) => {
  const me = userIdOf(req);
  const sid = (req as AuthedRequest).sessionId || '';
  const target = sessionById(String(req.params.id || ''));
  if (!target || target.user_id !== me) {
    res.status(404).json({ ok: false, message: '设备不存在' });
    return;
  }
  if (target.id === sid) {
    res.status(400).json({ ok: false, message: '不能撤销当前正在使用的手机，请直接退出登录' });
    return;
  }
  /*
   * 1.1.0：移除记录 = 授权全部释放 + 记录行真正删除。
   *
   * 原来只把 status 改成 revoked，但 GET /devices 查的是全表不过滤状态，
   * 于是「移除记录」点完列表照旧显示那台设备 —— 实测就是「删不掉」。
   * 会话行删掉后，登录记录/状态页都不会再出现这台；轨迹点保留（属于用户数据）。
   */
  releaseDeviceAuthorization(me, target);
  try {
    db.prepare('DELETE FROM device_sessions WHERE id=? AND user_id=?').run(target.id, me);
    db.prepare('DELETE FROM device_status WHERE user_id=? AND device_id=?').run(me, String(target.device_id || ''));
  } catch (e) {
    console.warn('[devices] 删除设备记录失败:', (e as Error).message);
    res.status(500).json({ ok: false, message: '移除失败，请稍后重试' });
    return;
  }
  res.json({ ok: true });
});
