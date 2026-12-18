import { Router, Response } from 'express';
import fs from 'node:fs';
import path from 'node:path';
import { db, uuid, nowMs, UPLOAD_DIR } from './db';
import {
  cleanWindow, loadRules, DEFAULT_RULES,
  type CleaningRules, type ActivityEvent, type RawPoint,
} from './cleaning';
import { requireAuth, requireOwner, userIdOf, AuthedRequest } from './auth';
import { isPrimarySession, primaryDeviceId, sessionById } from './sessions';
import { assertScope, activePartnerIds } from './pairs';
import { broadcastToUser, wsStats } from './ws';
import { EPOCH, currentSeq, enqueue, hasGap, metricsSnapshot, replaySince } from './sync';
import { touchPresence } from './presence';
import { aliveState } from './alive';
import { encField, decField } from './crypto';
import { userHealth } from './uploadhealth';
import { distanceMeters } from './tripdetect';
import { simplifyTrackForDisplay } from './trackdisplay';
import { MEMO_UPSERT_SQL, TRIP_UPSERT_SQL, STAY_UPSERT_SQL } from './upserts';
import { looksLikeMime } from './mediaSniff';
import { clearUserMessages } from './userData';

/**
 * 带 seq 的推送：消息先入短期补发缓冲再发送。
 * 客户端离线时以前是直接丢，现在重连带 since 就能补齐。
 */
function pushTo(userId: string, payload: any): void {
  broadcastToUser(userId, enqueue(userId, payload));
}

export const apiRouter = Router();

const DATE_RE = /^\d{4}-\d{2}-\d{2}$/;

/**
 * 行程的 implied 速度上限（m/s）≈ 540km/h。
 * 超过这个数只能是坐标跳飞，不是人走的：写库前挡掉，避免算出一段几千公里的假行程。
 */
const MAX_TRIP_SPEED_MS = 150;

/** 本地时区的 YYYY-MM-DD（后台按天统计统一口径，与 dayStart 一致） */
function dateKey(ts: number): string {
  const d = new Date(ts);
  const p = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`;
}

function num(value: unknown, fallback = 0): number {
  // Number(null)=0 / Number('')=0：以前缺采会被伪装成「0 电量」「0 信号」这种真实读数
  if (value === null || value === undefined || value === '') return fallback;
  const n = Number(value);
  return Number.isFinite(n) ? n : fallback;
}

function deny(res: Response) {
  res.status(403).json({ ok: false, message: '对方未授权该数据，或尚未配对' });
}

function pointDto(r: any) {
  return {
    id: r.id,
    ts: r.ts,
    lat: r.lat,
    lon: r.lon,
    accuracy: r.accuracy,
    speed: r.speed,
    bearing: r.bearing,
    provider: r.provider,
    steps: r.steps ?? 0,
    moving: r.moving === undefined ? true : Boolean(r.moving),
  };
}

function tripDto(r: any) {
  return {
    id: r.id,
    startTs: r.start_ts,
    endTs: r.end_ts,
    distanceM: r.distance_m,
    durationMs: r.duration_ms,
    mode: r.mode,
    polyline: r.polyline,
  };
}

function stayDto(r: any) {
  return {
    id: r.id,
    arrivalTs: r.arrival_ts,
    departureTs: r.departure_ts,
    lat: r.lat,
    lon: r.lon,
    radiusM: r.radius_m,
    address: r.address,
  };
}

/**
 * 手机定位 = 当前主设备的最新一点。
 * 切换主设备后旧主设备的点不再被当成手机定位（但历史轨迹仍保留，历史查询不加此条件）。
 * 老账号没有 owner 会话时不加过滤，兼容单设备时代的存量数据。
 */
function latestPrimaryPoint(userId: string): any {
  const primary = primaryDeviceId(userId);
  if (!primary) {
    return db.prepare('SELECT * FROM location_points WHERE user_id=? ORDER BY ts DESC LIMIT 1').get(userId) as any;
  }
  const own = db.prepare(
    'SELECT * FROM location_points WHERE user_id=? AND device_id=? ORDER BY ts DESC LIMIT 1',
  ).get(userId, primary) as any;
  if (own) return own;
  // 迁移期兜底：老库的历史点还没有设备归属（device_id=''），或 owner 会话
  // 是后来才建的、回填还没跑到，此时主设备一条点都没有。只回落到「未归属」
  // 的历史点，绝不回落到别的设备名下 —— 共享设备的点永远不能当手机定位。
  // 新主设备采到第一点后立刻回归严格按主设备过滤。
  return db.prepare(
    "SELECT * FROM location_points WHERE user_id=? AND device_id='' ORDER BY ts DESC LIMIT 1",
  ).get(userId) as any;
}

/**
 * 手机状态 DTO 附带的「设备角色 + 共享设备自身定位展示」信息。
 *
 * 需求边界（1.0.15）：
 * - 主设备恒为 role=owner / shareLocation=false / displayLocation=null，
 *   既不增加「当前定位」一栏，也不套用共享设备的额外展示逻辑；
 * - 只有 companion 且用户主动开启开关时，才把独立表里的展示点带出来。
 *   这个点只用于手机状态页那一栏，不进 location_points / trips / stays，
 *   不参与手机定位、轨迹定位、到达判定与在线判定。
 */
function deviceDisplayInfo(userId: string, deviceId: string, includeLocation = false) {
  const session = db.prepare(
    "SELECT role, share_location FROM device_sessions WHERE user_id=? AND device_id=? AND status='active' ORDER BY created_at DESC LIMIT 1",
  ).get(userId, deviceId) as any;
  const role = session?.role === 'companion' ? 'companion' : 'owner';
  const shareLocation = role === 'companion' && Number(session?.share_location || 0) === 1;
  /*
   * displayLocation 是真实经纬度，属于 location scope，不属于 device scope。
   * 以前所有调用点只校验了 device 授权就无条件带出，对方关掉位置共享、
   * 只留设备信息时仍能拿到实时坐标。现在必须由调用方显式证明有 location 授权。
   */
  const point = includeLocation && shareLocation
    ? (db.prepare('SELECT * FROM device_display_locations WHERE user_id=? AND device_id=?')
        .get(userId, deviceId) as any)
    : null;
  return {
    role,
    shareLocation,
    displayLocation: point ? {
      ts: point.ts,
      lat: point.lat,
      lon: point.lon,
      accuracy: point.accuracy,
      provider: point.provider,
    } : null,
  };
}

/**
 * 公网出口 IP：从该账号最近活跃会话里取（服务端在鉴权时记的），解密后返回。
 *
 * 不取 device_status.ip_address —— 那是客户端自己读的网卡地址（10.x/192.168.x），
 * 只能说明「连着蜂窝还是 WiFi」，反查不到城市。
 */
function publicIpOf(userId: string, deviceId: string): string {
  try {
    const row = (deviceId
      ? db.prepare(`
          SELECT last_ip_enc FROM device_sessions
          WHERE user_id=? AND device_id=? AND status='active'
          ORDER BY last_seen_at DESC LIMIT 1
        `).get(userId, deviceId)
      : db.prepare(`
          SELECT last_ip_enc FROM device_sessions
          WHERE user_id=? AND status='active'
          ORDER BY last_seen_at DESC LIMIT 1
        `).get(userId)) as any;
    return decField(row?.last_ip_enc || '');
  } catch {
    return '';
  }
}

function deviceDto(r: any, includeDisplayLocation = false, viewerId = '') {
  if (!r) return null;
  return {
    ts: r.ts,
    deviceId: r.device_id || '',
    deviceName: r.device_name || '',
    battery: r.battery,
    charging: !!r.charging,
    network: r.network,
    dataTodayBytes: r.data_today_bytes,
    dataMonthBytes: r.data_month_bytes,
    storageFreeBytes: r.storage_free_bytes,
    screenBrightness: r.screen_brightness ?? -1,
    volume: r.volume ?? -1,
    bluetooth: !!r.bluetooth,
    powerSave: !!r.power_save,
    cpuName: r.cpu_name ?? '',
    cpuCores: r.cpu_cores ?? 0,
    storageTotalBytes: r.storage_total_bytes ?? 0,
    ipAddress: r.ip_address ?? '',
    // 1.0.6：机型 / 芯片 / 开机时长 / 分辨率 / 电池温度
    brand: r.brand ?? '',
    model: r.model ?? '',
    soc: r.soc ?? '',
    uptimeMs: r.uptime_ms ?? 0,
    screenW: r.screen_w ?? 0,
    screenH: r.screen_h ?? 0,
    batteryTemp: r.battery_temp ?? 0,
    // 1.0.15：详细蜂窝网络信息（精确运营商名等）。独立字段，不改 network 的既有语义
    cellularActive: !!r.cellular_active,
    cellularOperator: r.cellular_operator ?? '',
    cellularPlmn: r.cellular_plmn ?? '',
    cellularNetworkType: r.cellular_network_type ?? '',
    cellularSignalDbm: r.cellular_signal_dbm ?? -1,
    cellularSignalLevel: r.cellular_signal_level ?? -1,
    cellularRoaming: !!r.cellular_roaming,
    cellularSimState: r.cellular_sim_state ?? '',
    cellularSimOperator: r.cellular_sim_operator ?? '',
    /** 卡槽：0=卡1，1=卡2，-1=未知（单卡/无 SIM/读取失败） */
    cellularSimSlot: r.cellular_sim_slot ?? -1,
    /*
     * 公网出口 IP（1.1.11）：只有「查看者对这台设备的主人拥有 device 授权」时才返回。
     * 这是对方手机对外的地址，能反查到城市与运营商 —— 比电量敏感，
     * 所以和 device 维度绑定，而不是跟 location 混在一起放行。
     */
    ...(viewerId && assertScope(viewerId, String(r.user_id || ''), 'device')
      ? { publicIp: publicIpOf(String(r.user_id || ''), String(r.device_id || '')) }
      : {}),
    // 共享设备的「当前定位」栏：主设备恒为空，客户端据此决定是否渲染
    ...deviceDisplayInfo(r.user_id, r.device_id || '', includeDisplayLocation),
  };
}

/**
 * 同一用户可能有多台手机（主设备 + 共享设备）在上报，
 * 每台各取最新一条，按时间倒序返回；第一台就是「最近有动静」的那台。
 */
/** 设备所属平台（android / harmony）。device_status 没这列，回查 device_sessions */
function platformOf(userId: string, deviceId: string): string {
  if (!deviceId) return '';
  const row = db
    .prepare('SELECT platform FROM device_sessions WHERE user_id=? AND device_id=? ORDER BY last_seen_at DESC LIMIT 1')
    .get(userId, deviceId) as any;
  return String(row?.platform || '');
}

function deviceListOf(userId: string, includeDisplayLocation = false, viewerId = '') {
  const latestOf = db.prepare(
    'SELECT * FROM device_status WHERE user_id=? AND device_id=? ORDER BY ts DESC LIMIT 1',
  );
  /*
   * 单设备模型：账号同一时间只有一台手机在上报。
   *
   * 1.1.1：以前按 device_status 里的 device_id 分组返回全部，重装/换签名留下的
   * 历史 ID 会让「手机状态」页出现好几台设备，看起来像是多台手机还在共享数据。
   * 现在优先取当前 active 会话对应的那一台；对不上（老 ID 没迁移）再退回最新一条。
   */
  const active = db
    .prepare(
      "SELECT device_id FROM device_sessions WHERE user_id=? AND status='active' " +
      "ORDER BY CASE WHEN role='owner' THEN 0 ELSE 1 END, last_seen_at DESC LIMIT 1",
    )
    .get(userId) as any;
  if (active && active.device_id) {
    const d = deviceDto(latestOf.get(userId, String(active.device_id)), includeDisplayLocation, viewerId) as any;
    if (d) {
      // 平台来自 device_sessions（device_status 没有这一列）：报告页据此判断对方是不是鸿蒙
      d.platform = platformOf(userId, String(active.device_id));
      return [d];
    }
  }
  const row = db
    .prepare("SELECT * FROM device_status WHERE user_id=? AND device_id<>'legacy' ORDER BY ts DESC LIMIT 1")
    .get(userId) || db
    .prepare('SELECT * FROM device_status WHERE user_id=? ORDER BY ts DESC LIMIT 1')
    .get(userId);
  const dto = deviceDto(row, includeDisplayLocation, viewerId) as any;
  if (dto) dto.platform = platformOf(userId, String((row as any)?.device_id || ''));
  return dto ? [dto] : [];
}

// ==================== 在线状态 ====================

/**
 * 后台心跳：采集服务静止时没有位置点，也要让服务端知道「人还在」，
 * 否则对方首页会误报「已断开连接」。
 */
apiRouter.post('/presence', requireAuth, (req, res) => {
  // 按设备记：心跳来自哪台手机就记哪台，共享设备不能代表主设备在线
  touchPresence(userIdOf(req), (req as AuthedRequest).deviceId || '');
  res.json({ ok: true, ts: Date.now() });
});

/** 查对方最后一次有动静的时间：心跳 / 位置点取最大，客户端用它判断「已断开连接」 */
apiRouter.get('/presence', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const target = String(req.query.userId || '');
  if (!target || !activePartnerIds(me).includes(target)) {
    res.status(403).json({ ok: false, message: '对方未授权该数据，或尚未配对' });
    return;
  }
  // 对方「在不在」= 对方主设备在不在：心跳与位置点都只取主设备那条
  const st = aliveState(target);
  res.json({
    ok: true,
    lastSeen: st.lastSeen,
    online: st.online,
    silentMinutes: st.silentMs < 0 ? -1 : Math.round(st.silentMs / 60_000),
  });
});

/**
 * 断线补齐（REST 版）：
 * - 短断线（<5 分钟）由 WS 的 resume 自动补，不必调这个；
 * - 长断线或调试时用 since 拉一次，gap=true 表示缓冲已经覆盖不到，需要全量刷新。
 */
apiRouter.get('/sync', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const since = Number(req.query.since) || 0;
  res.json({
    ok: true,
    epoch: EPOCH,
    seq: currentSeq(me),
    gap: hasGap(me, since),
    events: replaySince(me, since),
  });
});

/**
 * 延迟指标：只允许本机访问（部署后用 curl 127.0.0.1:8787/api/metrics 查看），
 * 不暴露公网，也不带任何用户身份。
 */
apiRouter.get('/metrics', (req, res) => {
  const ip = String(req.socket.remoteAddress || '');
  const local = ip === '127.0.0.1' || ip === '::1' || ip === '::ffff:127.0.0.1';
  // 反代下 remoteAddress 恒为 127.0.0.1，只看它等于把指标对公网敞开。
  // 本机直连 = 回环且没有任何代理头；反代/公网访问必须带 METRICS_TOKEN。
  const proxied = Boolean(
    req.headers['x-forwarded-for'] || req.headers['x-forwarded-proto'] || req.headers['x-forwarded-host'],
  );
  const token = String(process.env.METRICS_TOKEN || '').trim();
  const tokenOk = Boolean(token) && String(req.headers['x-metrics-token'] || '') === token;
  if (!(tokenOk || (local && !proxied))) {
    res.status(404).json({ ok: false, message: 'Not Found' });
    return;
  }
  res.json({ ok: true, ...metricsSnapshot(), ws: wsStats() });
});


// ==================== 聊天 ====================

/** 发消息：按配对关系找到对方，落库 + 实时推送 */
apiRouter.post('/messages', requireAuth, (req, res) => {
  const me = userIdOf(req);
  /*
   * 消息种类白名单。
   * 只接受 image / sticker / voice / album_ref：`stay` 是服务端自己生成的自动报备，
   * 让客户端能传等于允许伪造一条「系统通知」塞进对方的时间线。
   *
   * album_ref（相册库引用）的 body 是一小段 JSON（photoIds + 封面 + 数量），
   * 比普通文字长，所以正文长度按 kind 分开算；kind 必须先于正文解析。
   */
  const rawKind = String(req.body?.kind || '').slice(0, 16);
  const kind = rawKind === 'image' || rawKind === 'sticker' || rawKind === 'voice' || rawKind === 'album_ref'
    ? rawKind
    : '';
  const bodyLimit = kind === 'album_ref' ? 8000 : 2000;
  const body = String(req.body?.body || '').trim().slice(0, bodyLimit);
  if (!body) {
    res.status(400).json({ ok: false, message: '消息不能为空' });
    return;
  }
  if (kind === 'album_ref') {
    // 存进去的东西客户端要能解析：宁可当场拒绝，也不要让一条解析不了的引用躺在聊天记录里
    let parsed: any = null;
    try {
      parsed = JSON.parse(body);
    } catch {
      parsed = null;
    }
    if (!parsed || !Array.isArray(parsed.photoIds) || parsed.photoIds.length === 0) {
      res.status(400).json({ ok: false, message: '相册引用缺少 photoIds' });
      return;
    }
  }
  const partners = activePartnerIds(me);
  if (!partners.length) {
    res.status(403).json({ ok: false, message: '尚未配对' });
    return;
  }
  const to = partners[0];
  const pairId = String(req.body?.pairId || '');
  // 客户端可以自带 id（离线补发/同步重推要用同一个 id，否则会变成两条）
  const clientId = String(req.body?.id || '').replace(/[^A-Za-z0-9_:\-]/g, '').slice(0, 64);
  const id = clientId || uuid();
  const ts = Date.now();

  // 语音时长：只用于画气泡宽度，允许为 0（老客户端 / 解析失败）
  const durationMs = kind === 'voice' ? Math.max(0, Math.min(600_000, num(req.body?.durationMs, 0))) : 0;

  // 引用：被引用的原文冗余一份，原消息撤回后引用块仍然读得通
  const quoteId = String(req.body?.quoteId || '').replace(/[^A-Za-z0-9_:\-]/g, '').slice(0, 64);
  const quoteBody = String(req.body?.quoteBody || '').slice(0, 300);
  const quoteFrom = String(req.body?.quoteFrom || '').slice(0, 64);

  // 关闭「聊天记录留存服务器」时，只走实时推送、不落库
  const ephemeral = req.body?.ephemeral === true;
  if (!ephemeral) {
    // OR IGNORE：客户端重推同一条 id 时静默跳过，不当错误
    // 正文与引用原文落库前加密（AES-256-GCM，见 crypto.ts）；推送和响应仍用明文
    db.prepare(`
      INSERT OR IGNORE INTO messages
        (id, pair_id, from_user, to_user, body, ts, kind, quote_id, quote_body, quote_from, duration_ms)
      VALUES (?,?,?,?,?,?,?,?,?,?,?)
    `).run(
      id, pairId || `pair:${[me, to].sort().join(':')}`, me, to, encField(body), ts, kind,
      quoteId, encField(quoteBody), quoteFrom, durationMs,
    );
  }

  const payload = {
    type: 'chat:message', id, from: me, to, body, ts, ephemeral, kind, durationMs,
    quoteId: quoteId || undefined,
    quoteBody: quoteBody || undefined,
    quoteFrom: quoteFrom || undefined,
  };
  pushTo(to, payload);
  res.json({
    ok: true, id, ts, ephemeral, kind,
    mine: { id, from: me, to, body, ts, kind, durationMs, quoteId, quoteBody, quoteFrom, recalledAt: 0 },
  });
});

/**
 * 撤回消息：只允许发出去 2 分钟内、且是本人发的。
 *
 * 不删除行，只打 recalled_at 标记：删除会让对方下次增量同步时「这条不见了」，
 * 而界面上需要一条「已撤回」的占位才发现得了变化。
 * 图片类消息撤回后不删文件 —— 单条图片体积不大，删文件的收益不值当
 * 一次写失败就得回滚的风险。
 */
apiRouter.post('/messages/:id/recall', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const id = String(req.params.id || '').replace(/[^A-Za-z0-9_:\-]/g, '').slice(0, 64);
  if (!id) {
    res.status(400).json({ ok: false, message: '缺少消息 id' });
    return;
  }

  const row = db.prepare('SELECT * FROM messages WHERE id=?').get(id) as any;
  if (!row) {
    res.status(404).json({ ok: false, message: '消息不存在' });
    return;
  }
  if (row.from_user !== me) {
    res.status(403).json({ ok: false, message: '只能撤回自己发的消息' });
    return;
  }
  if (Number(row.recalled_at || 0) > 0) {
    res.json({ ok: true, recalledAt: Number(row.recalled_at) });
    return;
  }

  const RECALL_WINDOW_MS = 120_000;
  const age = Date.now() - Number(row.ts || 0);
  if (age > RECALL_WINDOW_MS) {
    res.status(409).json({ ok: false, message: '超过 2 分钟，撤不回了' });
    return;
  }

  const recalledAt = Date.now();
  db.prepare('UPDATE messages SET recalled_at=? WHERE id=?').run(recalledAt, id);

  const partners = activePartnerIds(me);
  const to = partners[0] || row.to_user;
  const payload = { type: 'chat:recall', id, from: me, ts: recalledAt };
  if (to) pushTo(to, payload);
  // 自己也推一份：同一账号的另一台设备（换机后短暂共存）需要收敛
  pushTo(me, payload);

  res.json({ ok: true, recalledAt });
});

/* ────────────────────── 图片上传 ──────────────────────
 *
 * 走 base64 JSON 而不是 multipart：服务端只依赖 express.json，
 * 不引 multer，少一个原生依赖。客户端上传前先压到 1600px / 85%，
 * 正常一张 200~400 KB，1.5 MB 上限留了余量。
 *
 * 存相对地址（/uploads/xxx.jpg），客户端拼自己的 serverUrl，
 * 换域名或走内网穿透后老消息不会变成裂图。
 */
/**
 * 上传白名单。
 *
 * 1.1.0 加了音频：语音消息直接发原始 WAV（16 kHz 单声道），
 * 客户端用 AudioRecord 自己写头，服务端就不用装 ffmpeg 转码 ——
 * 服务端运行环境不保证安装 ffmpeg，少一个系统依赖少一类线上问题。
 *
 * 16 kHz / 16 bit / 单声道 = 32 KB/s，60 秒约 1.9 MB，所以音频上限给到 3 MB。
 */
const UPLOAD_TYPES: Record<string, { ext: string; max: number }> = {
  'image/jpeg': { ext: 'jpg', max: 16 * 1024 * 1024 },
  'image/jpg': { ext: 'jpg', max: 16 * 1024 * 1024 },
  'image/png': { ext: 'png', max: 16 * 1024 * 1024 },
  'image/webp': { ext: 'webp', max: 16 * 1024 * 1024 },
  'image/gif': { ext: 'gif', max: 16 * 1024 * 1024 },
  'audio/wav': { ext: 'wav', max: 3 * 1024 * 1024 },
  'audio/x-wav': { ext: 'wav', max: 3 * 1024 * 1024 },
  'audio/wave': { ext: 'wav', max: 3 * 1024 * 1024 },
  'audio/mp4': { ext: 'm4a', max: 3 * 1024 * 1024 },
  'audio/m4a': { ext: 'm4a', max: 3 * 1024 * 1024 },
  'audio/aac': { ext: 'm4a', max: 3 * 1024 * 1024 },
};

apiRouter.post('/upload', requireAuth, (req, res) => {
  const raw = String(req.body?.data || '');
  const match = /^data:([a-zA-Z0-9/+.-]+);base64,(.+)$/.exec(raw);
  if (!match) {
    res.status(400).json({ ok: false, message: '文件格式不对' });
    return;
  }
  const mime = match[1].toLowerCase();
  const type = UPLOAD_TYPES[mime];
  if (!type) {
    res.status(415).json({ ok: false, message: '只支持 jpg / png / webp / gif / wav / m4a' });
    return;
  }

  let buffer: Buffer;
  try {
    buffer = Buffer.from(match[2], 'base64');
  } catch {
    res.status(400).json({ ok: false, message: '文件解码失败' });
    return;
  }
  if (buffer.length === 0) {
    res.status(400).json({ ok: false, message: '文件是空的' });
    return;
  }
  if (buffer.length > type.max) {
    res.status(413).json({
      ok: false,
      message: `文件太大（${Math.round(buffer.length / 1024)} KB），压缩后再发`,
    });
    return;
  }
  // 头部与声明类型不符：拒收（HTML/PHP 伪装成图片是常见手法）
  if (!looksLikeMime(mime, buffer)) {
    res.status(415).json({ ok: false, message: '文件内容与声明的类型不符' });
    return;
  }

  const fileName = `${uuid()}.${type.ext}`;
  try {
    fs.writeFileSync(path.join(UPLOAD_DIR, fileName), buffer);
  } catch (e) {
    console.error('[upload] 写入失败:', (e as Error).message);
    res.status(500).json({ ok: false, message: '保存失败' });
    return;
  }

  res.json({ ok: true, url: `/uploads/${fileName}`, bytes: buffer.length });
});

/**
 * 语音转文字（1.1.0）。
 *
 * 不上传第二份文件：客户端先把音频 POST /upload 拿到 url，这里只传 url，
 * 服务端从本地目录读文件丢给 whisper。省一次上行、也避免两处大小限制打架。
 *
 * 识别后端是 whisper.cpp 的 server 模式（OpenAI 兼容接口），
 * 单独一个进程跑，Node 只用 HTTP 调它 —— 这样 ASR 崩了不会把聊天一起带崩，
 * 也能在不动 Node 的情况下换模型。
 *
 * 环境变量：
 *   ASR_BASE_URL   默认 http://127.0.0.1:8081
 *   ASR_MODEL      仅用于日志/健康检查展示，真正加载哪个模型由 whisper-server 启动参数决定
 *
 * 服务器压力：两人使用、一天几十条语音，CPU 推理完全够；并发上限 2，
 * 排队的请求直接返回「正在识别，稍后再试」，不堆在后面把内存吃满。
 */
const ASR_BASE_URL = (process.env.ASR_BASE_URL || 'http://127.0.0.1:8081').replace(/\/+$/, '');
const ASR_TIMEOUT_MS = Number(process.env.ASR_TIMEOUT_MS || 60_000);
let asrInFlight = 0;
const ASR_MAX_CONCURRENCY = 2;

apiRouter.post('/asr', requireAuth, async (req, res) => {
  const url = String(req.body?.url || '').trim();
  // 只接受本站上传目录里的文件：否则这就成了「让服务器帮你请求任意地址」的洞
  const name = /^\/uploads\/([A-Za-z0-9_-]+\.(?:wav|m4a))$/.exec(url)?.[1];
  if (!name) {
    res.status(400).json({ ok: false, message: '音频地址不合法' });
    return;
  }

  const filePath = path.join(UPLOAD_DIR, name);
  if (!fs.existsSync(filePath)) {
    res.status(404).json({ ok: false, message: '音频文件不存在' });
    return;
  }

  if (asrInFlight >= ASR_MAX_CONCURRENCY) {
    res.status(429).json({ ok: false, message: '正在识别上一条，稍等一下' });
    return;
  }

  asrInFlight += 1;
  const started = Date.now();
  try {
    const bytes = fs.readFileSync(filePath);
    const form = new FormData();
    const mime = name.endsWith('.wav') ? 'audio/wav' : 'audio/mp4';
    form.append('file', new Blob([bytes], { type: mime }), name);
    // whisper.cpp 默认中文识别需要显式指定，否则会按英文解码
    form.append('language', 'zh');
    form.append('response_format', 'json');

    /*
     * whisper.cpp 有两个时代的接口：
     * - 新版 whisper-server：/v1/audio/transcriptions（OpenAI 兼容）
     * - 老版：/inference
     * 先打新的，404 再退回老的，省得部署时被版本差异卡住。
     */
    let upstream = await fetch(`${ASR_BASE_URL}/v1/audio/transcriptions`, {
      method: 'POST',
      body: form,
      signal: AbortSignal.timeout(ASR_TIMEOUT_MS),
    }).catch(() => null);

    if (!upstream || upstream.status === 404) {
      const retryForm = new FormData();
      retryForm.append('file', new Blob([bytes], { type: mime }), name);
      retryForm.append('language', 'zh');
      retryForm.append('response_format', 'json');
      upstream = await fetch(`${ASR_BASE_URL}/inference`, {
        method: 'POST',
        body: retryForm,
        signal: AbortSignal.timeout(ASR_TIMEOUT_MS),
      });
    }

    if (!upstream.ok) {
      const detail = await upstream.text().catch(() => '');
      console.warn('[asr] 上游返回', upstream.status, detail.slice(0, 200));
      res.status(502).json({ ok: false, message: '识别服务没响应，检查 whisper 进程' });
      return;
    }

    const payload = (await upstream.json().catch(() => ({}))) as any;
    // 两种返回：{ text } 或 { segments: [...] }
    const text = String(
      payload?.text ??
        (Array.isArray(payload?.segments) ? payload.segments.map((s: any) => s?.text || '').join('') : ''),
    ).trim();

    console.log(`[asr] ${name} ${bytes.length}B -> ${text.length}字 ${Date.now() - started}ms`);
    res.json({ ok: true, text, elapsedMs: Date.now() - started });
  } catch (e) {
    const err = e as Error;
    /*
     * 区分「whisper 没起」和「识别过程中出错」：
     * 前者是部署没配好，后者是这段音频有问题。两者给用户的动作完全不同 ——
     * 前者要去看 systemctl，后者只要重说一遍。
     */
    const unreachable = /fetch failed|ECONNREFUSED|ENOTFOUND/i.test(err.message || '');
    const message = err.name === 'TimeoutError'
      ? '识别超时，这段太长了'
      : unreachable
        ? '识别服务没启动，检查服务器上的 whisper 进程'
        : `识别失败：${err.message}`;
    console.warn('[asr]', message);
    res.status(unreachable ? 503 : 500).json({ ok: false, message });
  } finally {
    asrInFlight = Math.max(0, asrInFlight - 1);
  }
});

/**
 * 「正在输入」：纯提示信号，不落库、不进 seq 补发。
 *
 * 客户端节流到 3 秒一次，这边再兜一层：同一对用户 2 秒内只放行一条，
 * 防止老版本客户端或者被改造过的请求把上行打满。
 */
const typingLastAt = new Map<string, number>();
apiRouter.post('/messages/typing', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const partners = activePartnerIds(me);
  if (!partners.length) {
    res.json({ ok: true });
    return;
  }
  const to = partners[0];
  const now = Date.now();
  const key = `${me}->${to}`;
  if (now - (typingLastAt.get(key) || 0) < 2000) {
    res.json({ ok: true, throttled: true });
    return;
  }
  typingLastAt.set(key, now);
  pushTo(to, { type: 'chat:typing', from: me, ts: now });
  res.json({ ok: true });
});

/** 个人资料：头像/性别/地区/签名 + 状态胶囊 + 聊天留存开关 */
function profileDto(r: any) {
  const expired = Number(r.status_expires_at || 0) > 0 && Number(r.status_expires_at) <= Date.now();
  return {
    id: r.id,
    name: r.name,
    account: r.account,
    handle: r.handle || '',
    avatar: r.avatar || '',
    gender: r.gender || '',
    region: r.region || '',
    bio: r.bio || '',
    statusText: expired ? '' : (r.status_text || ''),
    statusBg: expired ? '' : (r.status_bg || ''),
    statusExpiresAt: expired ? 0 : Number(r.status_expires_at || 0),
    chatRetention: Number(r.chat_retention ?? 1) !== 0,
  };
}

/** 自定义账号 ID：2-20 位，字母/数字/下划线/中文，不给符号留口子 */
const HANDLE_RE = /^[\w\u4e00-\u9fa5]{2,20}$/;

apiRouter.get('/profile', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const row: any = db.prepare('SELECT * FROM users WHERE id=?').get(me);
  if (!row) {
    res.status(404).json({ ok: false, message: '用户不存在' });
    return;
  }
  res.json({ ok: true, user: profileDto(row) });
});

apiRouter.put('/profile', requireAuth, requireOwner, (req, res) => {
  const me = userIdOf(req);
  const name = String(req.body?.name ?? '').trim().slice(0, 24);
  const gender = String(req.body?.gender ?? '').trim().slice(0, 8);
  const region = String(req.body?.region ?? '').trim().slice(0, 32);
  const bio = String(req.body?.bio ?? '').trim().slice(0, 120);
  const handleRaw = req.body?.handle;
  const handle = handleRaw === undefined ? null : String(handleRaw ?? '').trim();

  if (handle !== null && handle !== '') {
    if (!HANDLE_RE.test(handle)) {
      res.status(400).json({ ok: false, message: '账号 ID 只能是 2-20 位中文、字母、数字或下划线' });
      return;
    }
    const taken = db.prepare('SELECT id FROM users WHERE handle=? AND id<>?').get(handle, me) as any;
    if (taken) {
      res.status(409).json({ ok: false, message: '这个账号 ID 已经有人用了，换一个' });
      return;
    }
  }

  if (name) db.prepare('UPDATE users SET name=? WHERE id=?').run(name, me);
  db.prepare('UPDATE users SET gender=?, region=?, bio=? WHERE id=?').run(gender, region, bio, me);
  if (handle !== null) db.prepare('UPDATE users SET handle=? WHERE id=?').run(handle, me);
  const row: any = db.prepare('SELECT * FROM users WHERE id=?').get(me);
  for (const p of activePartnerIds(me)) pushTo(p, { type: 'profile:update' });
  res.json({ ok: true, user: profileDto(row) });
});

/**
 * 头像：客户端把图片压到 256px / JPEG 后转成 data URL 上传。
 * 限制 400KB 字符（约 300KB 原图），避免有人拿头像当图床。
 */
apiRouter.put('/profile/avatar', requireAuth, requireOwner, (req, res) => {
  const me = userIdOf(req);
  const avatar = String(req.body?.avatar ?? '');
  if (avatar !== '') {
    if (!/^data:image\/(png|jpe?g|webp);base64,[A-Za-z0-9+/=]+$/.test(avatar)) {
      res.status(400).json({ ok: false, message: '头像格式不支持，请重新选择图片' });
      return;
    }
    if (avatar.length > 400_000) {
      res.status(413).json({ ok: false, message: '头像太大了，换一张小一点的图片' });
      return;
    }
  }
  db.prepare('UPDATE users SET avatar=? WHERE id=?').run(avatar, me);
  for (const p of activePartnerIds(me)) pushTo(p, { type: 'profile:update' });
  res.json({ ok: true, avatar });
});

apiRouter.put('/profile/status', requireAuth, requireOwner, (req, res) => {
  const me = userIdOf(req);
  const text = String(req.body?.text ?? '').trim().slice(0, 40);
  const bg = String(req.body?.bg ?? '').trim().slice(0, 16);
  const expiresAt = num(req.body?.expiresAt, 0);
  db.prepare('UPDATE users SET status_text=?, status_bg=?, status_expires_at=? WHERE id=?')
    .run(text, bg, expiresAt, me);
  for (const p of activePartnerIds(me)) pushTo(p, { type: 'profile:update' });
  res.json({ ok: true });
});

apiRouter.put('/profile/chat-retention', requireAuth, requireOwner, (req, res) => {
  const me = userIdOf(req);
  const enabled = req.body?.enabled !== false;
  db.prepare('UPDATE users SET chat_retention=? WHERE id=?').run(enabled ? 1 : 0, me);
  // 关闭留存时不能只影响「之后的新消息」：已有服务端聊天记录与附件一并清掉，
  // 否则用户以为关了留存，历史仍安静地躺在服务器上。
  const cleared = enabled ? null : clearUserMessages(me);
  res.json({ ok: true, chatRetention: enabled, ...(cleared ? { cleared } : {}) });
});

/** 对方公开资料：聊天页顶部显示状态胶囊 */
apiRouter.get('/partner/profile', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const partners = activePartnerIds(me);
  if (!partners.length) {
    res.status(403).json({ ok: false, message: '尚未配对' });
    return;
  }
  const row: any = db.prepare('SELECT * FROM users WHERE id=?').get(partners[0]);
  if (!row) {
    res.status(404).json({ ok: false, message: '对方不存在' });
    return;
  }
  const dto = profileDto(row);
  res.json({
    ok: true,
    user: {
      id: dto.id,
      name: dto.name,
      handle: dto.handle,
      avatar: dto.avatar,
      gender: dto.gender,
      region: dto.region,
      bio: dto.bio,
      statusText: dto.statusText,
      statusBg: dto.statusBg,
      statusExpiresAt: dto.statusExpiresAt,
    },
  });
});

/**
 * 拉消息：无 since 时返回最近 N 条；带 since 时按时间正序增量分页。
 *
 * 旧实现是 `ts > since` + `DESC LIMIT`：
 * - 同一毫秒有多条消息时，游标推到那个 ts 后其余几条永久跳过；
 * - 离线积压超过 limit 时只返回「最新的一段」，客户端把 since 推到最大 ts，
 *   中间那段再也拉不回来。
 * 现在改成 ASC 取「游标之后最早的一段」，并允许客户端带 sinceId 处理同毫秒并列。
 */
apiRouter.get('/messages', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const since = Math.max(0, num(req.query.since, 0));
  const sinceId = String(req.query.sinceId || '').replace(/[^A-Za-z0-9_:\-]/g, '').slice(0, 64);
  // 老客户端不带 limit → 维持 100；新客户端要 500，避免离线积压被 100 条截断
  const limit = Math.min(5000, Math.max(1, num(req.query.limit, 100)));
  const list = (since > 0
    ? db.prepare(`
        SELECT * FROM messages
        WHERE (from_user=? OR to_user=?)
          AND (ts > ? OR (ts = ? AND id > ?))
        ORDER BY ts ASC, id ASC
        LIMIT ?
      `).all(me, me, since, since, sinceId, limit)
    : (db.prepare(`
        SELECT * FROM messages
        WHERE (from_user=? OR to_user=?)
        ORDER BY ts DESC, id DESC
        LIMIT ?
      `).all(me, me, limit) as any[]).reverse()) as any[];
  const last = list[list.length - 1];
  res.json({
    ok: true,
    messages: list.map((r) => ({
      id: r.id,
      from: r.from_user,
      to: r.to_user,
      body: decField(r.body),
      ts: r.ts,
      mine: r.from_user === me,
      kind: r.kind || '',
      quoteId: r.quote_id || '',
      quoteBody: decField(r.quote_body),
      quoteFrom: r.quote_from || '',
      recalledAt: Number(r.recalled_at || 0),
      durationMs: Number(r.duration_ms || 0),
    })),
    // 老客户端忽略这三个字段（仍按最大 ts 推进，本地按 id 去重，不会丢消息）
    nextSince: last ? Number(last.ts) : since,
    nextSinceId: last ? String(last.id || '') : sinceId,
    hasMore: list.length >= limit,
  });
});

/* ────────────────────── 聊天双向同步 ──────────────────────
 *
 * 「本地同步至服务器」走 POST：客户端把本地存档里还没推上去的消息带 id 推上来。
 * 「服务器同步至本地」走 GET：默认拉最新 5000 条（聊天量级小）；
 * 带 since 时只取该游标之后的消息，用于换机后分段补齐。
 *
 * 为什么让客户端带 id：本地存档的主键就是它。服务端另生成一个 uuid 的话，
 * 客户端补发一次、拉回一次就会得到两条内容相同 id 不同的记录。
 */

apiRouter.post('/messages/sync', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const partners = activePartnerIds(me);
  const to = partners[0] || '';
  if (!to) {
    res.json({ ok: true, accepted: 0 });
    return;
  }
  const pairId = `pair:${[me, to].sort().join(':')}`;
  const items = Array.isArray(req.body?.messages) ? req.body.messages.slice(0, 1000) : [];
  const stmt = db.prepare(`
    INSERT OR IGNORE INTO messages
      (id, pair_id, from_user, to_user, body, ts, kind, quote_id, quote_body, quote_from, duration_ms)
    VALUES (?,?,?,?,?,?,?,?,?,?,?)
  `);

  let accepted = 0;
  // 1.0.16：关掉「允许留存服务器」时，补发也必须只推不落库。
  // 之前 POST /messages/sync 无条件 INSERT，用户明明关了留存，
  // 一条离线消息点「本地同步至服务器」就被永久存进服务端了。
  const seen = new Set<string>();
  for (const m of items) {
    const id = String(m?.id || '').replace(/[^A-Za-z0-9_:\-]/g, '').slice(0, 64);
    const body = String(m?.body || '').trim().slice(0, 2000);
    if (!id || !body || seen.has(id)) continue;
    seen.add(id);
    const ts = num(m?.ts, Date.now());
    const rawKind = String(m?.kind || '').slice(0, 16);
    const kind = rawKind === 'image' || rawKind === 'sticker' || rawKind === 'voice' ? rawKind : '';
    const durationMs = kind === 'voice' ? Math.max(0, Math.min(600_000, num(m?.durationMs, 0))) : 0;
    const quoteId = String(m?.quoteId || '').replace(/[^A-Za-z0-9_:\-]/g, '').slice(0, 64);
    const quoteBody = String(m?.quoteBody || '').slice(0, 300);
    const quoteFrom = String(m?.quoteFrom || '').slice(0, 64);
    const ephemeral = m?.ephemeral === true;
    const info = ephemeral
      ? { changes: 1 }
      : stmt.run(id, pairId, me, to, encField(body), ts, kind, quoteId, encField(quoteBody), quoteFrom, durationMs);
    if (Number(info.changes) > 0) {
      accepted += 1;
      // 补发成功的消息也要让对方实时收到（对方那边按 id 去重，不会重复上屏）
      pushTo(to, {
        type: 'chat:message', id, from: me, to, body, ts, kind, ephemeral, durationMs,
        quoteId: quoteId || undefined,
        quoteBody: quoteBody || undefined,
        quoteFrom: quoteFrom || undefined,
      });
    }
  }
  res.json({ ok: true, accepted });
});

apiRouter.get('/messages/sync', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const since = Math.max(0, num(req.query.since, 0));
  /*
   * 以前是 `ORDER BY ts ASC LIMIT 5000`：总量超过 5000 后永远只返回最早那批，
   * 换机/重装恢复不到新消息。改成按时间倒序取最新 5000 条再翻正，
   * 并支持 since 继续往后增量拉（与 /messages 同口径）。
   */
  const rows = (since > 0
    ? db.prepare(`
        SELECT * FROM messages
        WHERE (from_user=? OR to_user=?) AND ts > ?
        ORDER BY ts DESC, id DESC
        LIMIT 5000
      `).all(me, me, since)
    : db.prepare(`
        SELECT * FROM messages
        WHERE (from_user=? OR to_user=?)
        ORDER BY ts DESC, id DESC
        LIMIT 5000
      `).all(me, me)) as any[];
  const ordered = rows.reverse();
  res.json({
    ok: true,
    messages: ordered.map((r) => ({
      id: r.id,
      from: r.from_user,
      to: r.to_user,
      body: decField(r.body),
      ts: r.ts,
      mine: r.from_user === me,
      kind: r.kind || '',
      quoteId: r.quote_id || '',
      quoteBody: decField(r.quote_body),
      quoteFrom: r.quote_from || '',
      recalledAt: Number(r.recalled_at || 0),
      durationMs: Number(r.duration_ms || 0),
    })),
  });
});

// ==================== 备忘录 ====================

/**
 * 备忘录是「自己的草稿本」：只有本人可见，不进配对、不推给对方。
 *
 * 手机本地（Room）是主副本，这里的接口只做两件事：
 * - GET：换机 / 重装后把旧记录拉回来；
 * - POST /sync：把本地全量（含删除墓碑）镜像上来。
 *
 * 用「墓碑」而不是直接 DELETE：客户端删掉一条后如果再拉一次全量，
 * 服务端没有这条记录也就算了，但如果另一端还留着，就会被重新灌回本地。
 * deleted=1 让「删」这个动作本身也同步得过去。
 */
function memoDto(r: any) {
  return {
    id: r.id,
    title: decField(r.title),
    content: decField(r.content),
    kind: r.kind || 'note',
    planDate: r.plan_date || '',
    done: Number(r.done) === 1,
    pinned: Number(r.pinned) === 1,
    updatedAt: Number(r.updated_at || 0),
    deleted: Number(r.deleted) === 1,
  };
}

apiRouter.get('/memos', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const rows = db.prepare(
    'SELECT * FROM memos WHERE user_id=? AND deleted=0 ORDER BY updated_at DESC LIMIT 500',
  ).all(me) as any[];
  res.json({ ok: true, memos: rows.map(memoDto) });
});

apiRouter.post('/memos/sync', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const items = Array.isArray(req.body?.memos) ? req.body.memos.slice(0, 1000) : [];
  const stmt = db.prepare(MEMO_UPSERT_SQL);

  let accepted = 0;
  const tx = db.transaction(() => {
    for (const m of items) {
      const id = String(m?.id || '').replace(/[^A-Za-z0-9_:\-]/g, '').slice(0, 64);
      if (!id) continue;
      const updatedAt = num(m?.updatedAt, Date.now());
      const kind = m?.kind === 'plan' ? 'plan' : 'note';
      const planDate = String(m?.planDate || '').slice(0, 10);
      try {
        const info = stmt.run(
          id, me,
          // 先按明文截断再加密：密文截断会把整条数据废掉
          encField(String(m?.title || '').slice(0, 120)),
          encField(String(m?.content || '').slice(0, 4000)),
          kind,
          planDate,
          m?.done === true ? 1 : 0,
          m?.pinned === true ? 1 : 0,
          updatedAt,
          m?.deleted === true ? 1 : 0,
        );
        // 跨用户 id 碰撞时 WHERE 不成立，changes=0；不能算作 accepted
        if (Number(info.changes) > 0) accepted += 1;
      } catch {
        /* 单条失败不影响整批 */
      }
    }
  });
  try {
    tx();
  } catch (e) {
    console.error('[memos] 同步失败:', (e as Error).message);
    res.status(500).json({ ok: false, message: '同步失败' });
    return;
  }
  res.json({ ok: true, accepted });
});

// ==================== 手机操作记录（开关机 / 应用切换） ====================

const EVENT_TYPES = new Set(['boot', 'shutdown', 'app_open', 'app_close']);

function eventDto(r: any) {
  return {
    type: r.type,
    ts: r.ts,
    label: r.label || '',
    pkg: r.pkg || '',
  };
}

/** 客户端攒够一批再传；重复上传靠唯一索引忽略 */
apiRouter.post('/events/batch', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const list = Array.isArray(req.body?.events) ? req.body.events.slice(0, 300) : [];
  if (!list.length) {
    res.json({ ok: true, accepted: 0 });
    return;
  }
  const now = Date.now();
  const insert = db.prepare(`
    INSERT OR IGNORE INTO device_events (id, user_id, type, ts, label, pkg, created_at)
    VALUES (?,?,?,?,?,?,?)
  `);
  let accepted = 0;
  const tx = db.transaction(() => {
    for (const e of list) {
      const type = String(e?.type || '');
      const ts = num(e?.ts, NaN);
      if (!EVENT_TYPES.has(type) || !Number.isFinite(ts)) continue;
      // 只收最近 7 天、且不超过当前时间 5 分钟的记录（客户端时钟偏差容忍）
      if (ts < now - 7 * 24 * 3600_000 || ts > now + 5 * 60_000) continue;
      const label = String(e?.label || '').slice(0, 60);
      const pkg = String(e?.pkg || '').slice(0, 120);
      accepted += insert.run(uuid(), me, type, Math.round(ts), label, pkg, now).changes;
    }
  });
  tx();

  // 有新增就推给配对方：对方首页不用等下一次轮询才看到新记录
  if (accepted > 0) {
    for (const partnerId of activePartnerIds(me)) {
      if (assertScope(partnerId, me, 'device')) {
        pushTo(partnerId, { type: 'events:update', userId: me });
      }
    }
  }
  res.json({ ok: true, accepted });
});

/** 读某个人的操作记录（默认今天）；看对方需要 device 授权 */
apiRouter.get('/events', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const target = String(req.query.userId || me);
  const date = String(req.query.date || '');
  if (!DATE_RE.test(date)) {
    res.status(400).json({ ok: false, message: '参数不合法' });
    return;
  }
  if (target !== me && !assertScope(me, target, 'device')) {
    deny(res);
    return;
  }
  const start = new Date(`${date}T00:00:00+08:00`).getTime();
  const end = start + 24 * 3600_000;
  const rows = db.prepare(`
    SELECT * FROM device_events
    WHERE user_id=? AND ts>=? AND ts<?
    ORDER BY ts DESC LIMIT 1000
  `).all(target, start, end) as any[];
  res.json({ ok: true, events: rows.map(eventDto) });
});

// ==================== 位置 / 足迹 ====================

/**
 * 「数据最后更新时间」自检。
 *
 * 定位、设备状态、使用、通话是四条独立的链：
 *  - 设备状态每 30 秒一条，它活着只说明进程和网络在；
 *  - 定位靠系统回调，会被省电策略单独掐掉（曾出现设备状态照常、定位点骤降的情况）。
 *
 * 所以给客户端一个「自己看自己 + 看对方」的口子：每个维度返回最后一次入库时刻与判定。
 * 客户端拿到后可以直接在设置页显示「定位 12 分钟前 / 设备状态 30 秒前」，
 * 断了自己能看见，不必等后台巡检。
 *
 * 只返回时间戳与判定，不返回坐标；对方的维度按分项授权过滤。
 */
apiRouter.get('/upload/health', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const now = nowMs();
  const self = userHealth(me, now);

  const partners = activePartnerIds(me);
  const target = partners[0];
  const scopeOf = (dim: string) =>
    dim === 'location' ? 'location' : dim === 'device' ? 'device' : dim === 'usage' ? 'usage' : 'calls';

  const partner = target
    ? userHealth(target, now).filter((d) => assertScope(me, target, scopeOf(d.dim)))
    : null;

  res.json({ ok: true, checkedAt: now, self, partner });
});

apiRouter.post('/locations/batch', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const points = Array.isArray(req.body?.points) ? req.body.points.slice(0, 500) : [];
  const trips = Array.isArray(req.body?.trips) ? req.body.trips.slice(0, 100) : [];
  const stays = Array.isArray(req.body?.stays) ? req.body.stays.slice(0, 100) : [];

  /**
   * 手机定位 / 轨迹只认当前主设备。
   * 共享设备（companion）的点位、行程、停留一律不入库：它们的定位要么不采集，
   * 要么只走 /api/devices/display-location 的展示通道（最低精度、仅状态页一栏）。
   * requireAuth 每次从 device_sessions 读 role，切换主设备后改库即生效。
   */
  if (!isPrimarySession((req as AuthedRequest).sessionId)) {
    // 老客户端（1.0.14 及更早）不认识「共享设备」概念，仍会照常上传自己的定位点。
    // 这里必须返回非 2xx：老客户端的 Uploader 只有失败才保留 uploaded=false，
    // 返回 200 会让它把本地点标成已上传，数据就永久丢了（升级后也找不回来）。
    // 新客户端有角色硬闸，根本不会走到这里。
    res.status(409).json({
      ok: false,
      code: 'NOT_PRIMARY',
      message: '当前设备不是主设备，定位数据已保留在本机',
      accepted: 0,
      ignored: 'NOT_PRIMARY',
    });
    return;
  }

  if (!points.length && !trips.length && !stays.length) {
    res.json({ ok: true, accepted: 0 });
    return;
  }

  const sid = (req as AuthedRequest).sessionId || '';
  // 1.0.5 及更早的老令牌没有 sessionId：把点归到当前主设备名下，
  // 否则带设备维度的「最新手机定位」会把这些点过滤掉，看起来像定位停了。
  const uploaderDeviceId = sessionById(sid)?.device_id || primaryDeviceId(me);
  const insertPoint = db.prepare(`
    INSERT OR IGNORE INTO location_points
      (id, user_id, ts, lat, lon, accuracy, speed, bearing, provider, steps, moving, device_id)
    VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
  `);
  const insertTrip = db.prepare(TRIP_UPSERT_SQL);
  /**
   * 客户端每天重算行程：边界一变，id 就变（trip_<date>_<startTs>），
   * 旧的那段会永远留在库里，跟新的一段时间重叠 ——
   * 报告页把同一段路算两遍，行程条数虚高。
   *
   * 写入前先把同用户、时间重叠的旧行删掉。同一份上报里的行程互不重叠，
   * 所以不会出现「删掉自己刚要写的」的情况。
   */
  const dropOverlapTrip = db.prepare(`
    DELETE FROM trips
    WHERE user_id=? AND id<>? AND start_ts < ? AND end_ts > ?
      AND id NOT GLOB 'srv_trip_*'
  `);
  /**
   * 服务端补算出来的行（srv_ 前缀）：客户端一传真行程就让位。
   * 补算只覆盖「客户端一段都没传」的日子，所以这里是交接而不是覆盖。
   */
  const dropServerTrip = db.prepare(`
    DELETE FROM trips
    WHERE user_id=? AND start_ts < ? AND end_ts > ?
      AND id GLOB 'srv_trip_*'
  `);
  const insertStay = db.prepare(STAY_UPSERT_SQL);
  const dropOverlapStay = db.prepare(`
    DELETE FROM stays
    WHERE user_id=? AND id<>? AND arrival_ts < ? AND departure_ts > ?
      AND id NOT GLOB 'srv_stay_*'
  `);
  const dropServerStay = db.prepare(`
    DELETE FROM stays
    WHERE user_id=? AND arrival_ts < ? AND departure_ts > ?
      AND id GLOB 'srv_stay_*'
  `);

  /*
   * 入参范围校验：以前只判 isFinite，lat=999 / lon=1e9 / ts=1e15 会直接入库，
   * 未来时间戳还会永久占据 ORDER BY ts DESC LIMIT 1，让「最新位置」永远停在那条脏点。
   * 下界放宽到一年，允许离线补传；上界 5 分钟，容忍手机与服务器轻微时钟偏差。
   */
  const nowTs = Date.now();
  const validPoints = points.filter((p: any) => {
    const ts = num(p?.ts, NaN);
    const lat = num(p?.lat, NaN);
    const lon = num(p?.lon, NaN);
    return Number.isFinite(ts) && ts >= nowTs - 365 * 24 * 3600_000 && ts <= nowTs + 5 * 60_000
      && Math.abs(lat) <= 90 && Math.abs(lon) <= 180;
  });

  /*
   * 1.3.0：跳飞点改由服务端判定。
   *
   * 客户端以前用「精度回退 / 位移」在本地直接丢点，问题是它只有本机上下文：
   * 一个真的走了 500 米、但精度从 8m 掉到 40m 的点会被当成噪声丢掉，
   * 事后既看不到原始点，也没法复核当时为什么丢。
   *
   * 现在客户端只挡「坐标非法 / 时间离谱」这类硬错误，跳飞交给这里：
   * 用库里该用户最后一个点做锚，位移速度超过 70 m/s（252 km/h）的判为跳飞，
   * 不入库但计入 dropped 返回给客户端，并打一行日志留痕。
   *
   * 为什么是 70 而不是 150：150 是「不可能」，70 是「不可能是这个人」——
   * 高铁 300km/h 也只有 83m/s，而这个 App 的两个人不会同时在高铁上。
   * 留一点余量给隧道出来的补点，再高就挡不住了。
   */
  const MAX_PLAUSIBLE_SPEED_MS = 70;
  const ordered = [...validPoints].sort((a, b) => num(a.ts) - num(b.ts));
  const base = db.prepare(
    'SELECT ts, lat, lon FROM location_points WHERE user_id=? ORDER BY ts DESC LIMIT 1',
  ).get(me) as any;
  let anchor: { ts: number; lat: number; lon: number } | null = base
    ? { ts: Number(base.ts), lat: Number(base.lat), lon: Number(base.lon) }
    : null;
  const cleanPoints: any[] = [];
  let droppedOutliers = 0;
  for (const p of ordered) {
    const ts = num(p.ts);
    const lat = num(p.lat);
    const lon = num(p.lon);
    if (anchor && ts > anchor.ts) {
      const dtSec = (ts - anchor.ts) / 1000;
      const dist = distanceMeters(anchor.lat, anchor.lon, lat, lon);
      if (dtSec > 0 && dist / dtSec > MAX_PLAUSIBLE_SPEED_MS) {
        droppedOutliers += 1;
        console.log(
          `[batch] outlier dropped user=${me.slice(0, 8)} dt=${Math.round(dtSec)}s `
          + `dist=${Math.round(dist)}m speed=${Math.round(dist / dtSec)}m/s`,
        );
        continue;
      }
    }
    cleanPoints.push(p);
    anchor = { ts, lat, lon };
  }

  let accepted = 0;
  const tx = db.transaction(() => {
    for (const p of cleanPoints) {
      const ts = num(p?.ts, NaN);
      const lat = num(p?.lat, NaN);
      const lon = num(p?.lon, NaN);
      if (!Number.isFinite(ts) || !Number.isFinite(lat) || !Number.isFinite(lon)) continue;
      const result = insertPoint.run(
        String(p.id || uuid()),
        me,
        ts,
        lat,
        lon,
        num(p.accuracy),
        num(p.speed),
        num(p.bearing),
        String(p.provider || ''),
        Math.max(0, Math.round(num(p.steps))),
        p.moving === false ? 0 : 1,
        uploaderDeviceId,
      );
      accepted += result.changes;
    }
    for (const t of trips) {
      const start = num(t?.startTs, NaN);
      const end = num(t?.endTs, NaN);
      if (!Number.isFinite(start) || !Number.isFinite(end)) continue;
      const distanceM = num(t.distanceM);
      const durationMs = num(t.durationMs);
      // implied 速度超 150 m/s（540km/h）只能是坐标跳飞，不是人走的。
      // 实测出现过一条远离当前城市的跳变点插在正常定位中间，
      // 两头各一千多公里 —— 不拦就是一段 2000km 的假行程。
      if (durationMs > 0 && distanceM / (durationMs / 1000) > MAX_TRIP_SPEED_MS) {
        console.log('[batch] trip rejected, implausible speed:', t.id, distanceM, durationMs);
        continue;
      }
      const tripId = String(t.id || `trip_${start}`);
      dropOverlapTrip.run(me, tripId, end, start);
      dropServerTrip.run(me, end, start);
      insertTrip.run(
        tripId,
        me,
        start,
        end,
        distanceM,
        durationMs,
        String(t.mode || 'unknown'),
        String(t.polyline || ''),
      );
    }
    for (const s of stays) {
      const arrival = num(s?.arrivalTs, NaN);
      const departure = num(s?.departureTs, NaN);
      if (!Number.isFinite(arrival) || !Number.isFinite(departure)) continue;
      const stayId = String(s.id || `stay_${arrival}`);
      dropOverlapStay.run(me, stayId, departure, arrival);
      dropServerStay.run(me, departure, arrival);
      insertStay.run(
        stayId,
        me,
        arrival,
        departure,
        num(s.lat),
        num(s.lon),
        num(s.radiusM),
        String(s.address || ''),
      );
    }
  });
  try {
    tx();
  } catch (e) {
    // 必须返回非 2xx：客户端 Uploader 只有失败才保留 uploaded=false，
    // 返回 200 会把这批点永久标成已上传，数据再也补不回来。
    console.error('[batch] 写入事务失败:', (e as Error).message);
    res.status(500).json({ ok: false, message: '写入失败，请重试', accepted: 0 });
    return;
  }

  // 只推真正校验过且本次确有新点入库的批次；原始请求体里的脏点不进推送
  if (cleanPoints.length > 0 && accepted > 0) {
    const latest = [...cleanPoints].sort((a, b) => num(b.ts) - num(a.ts))[0];
    const payload = {
      type: 'location:update',
      userId: me,
      point: {
        id: String(latest.id || ''),
        ts: num(latest.ts),
        lat: num(latest.lat),
        lon: num(latest.lon),
        accuracy: num(latest.accuracy),
        speed: num(latest.speed),
        bearing: num(latest.bearing),
        provider: String(latest.provider || ''),
      },
    };
    // 推送埋点：只在本次确有新点入库时计一次（accepted=0 说明全是重复点，不重复计）。
    // pushes = 实际推给该对端的次数；batches = 本次上传算一个「应推送批次」。
    // 两者在同一 partner 维度累加，所以 pushes/batches 才是真正的批次推送成功率
    // （≈100% 说明每次有新点都送出；明显 <100% 才是链路真出问题）。
    const bumpPush = accepted > 0
      ? db.prepare(`
          INSERT INTO location_push_daily (user_id, partner_id, date, pushes, batches, last_ts)
          VALUES (?, ?, ?, 1, 1, ?)
          ON CONFLICT(user_id, partner_id, date) DO UPDATE SET
            pushes = pushes + 1,
            batches = batches + 1,
            last_ts = excluded.last_ts
        `)
      : null;
    const day = dateKey(Date.now());
    for (const partnerId of activePartnerIds(me)) {
      if (assertScope(partnerId, me, 'location')) {
        pushTo(partnerId, payload);
        if (bumpPush) bumpPush.run(me, partnerId, day, Date.now());
      }
    }
  }

  res.json({ ok: true, accepted, dropped: droppedOutliers });
});

apiRouter.get('/locations/latest', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const target = String(req.query.userId || '');
  if (!target) {
    res.status(400).json({ ok: false, message: '缺少 userId' });
    return;
  }
  if (!assertScope(me, target, 'location')) {
    deny(res);
    return;
  }
  const row = latestPrimaryPoint(target);
  res.json({ ok: true, point: row ? pointDto(row) : null });
});

apiRouter.get('/locations/history', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const target = String(req.query.userId || '');
  const start = num(req.query.start, nowMs() - 24 * 60 * 60 * 1000);
  const end = num(req.query.end, nowMs());
  if (!target) {
    res.status(400).json({ ok: false, message: '缺少 userId' });
    return;
  }
  if (end < start) {
    res.status(400).json({ ok: false, message: '时间范围不合法' });
    return;
  }
  if (!assertScope(me, target, 'location')) {
    deny(res);
    return;
  }

  const rows = db.prepare(`
    SELECT * FROM location_points
    WHERE user_id=? AND ts BETWEEN ? AND ?
    ORDER BY ts ASC LIMIT 5000
  `).all(target, start, end) as any[];

  /*
   * 1.5.2：展示前折叠静止漂移。
   *
   * 人停在原地时 GNSS 仍会在几十米内漂，点上图就是一团原地打转的乱线。
   * 这里只改**返回给地图的点**：原始点、行程/停留、清洗视图都不动。
   * 参数（50m / 10min）与 cleaning.ts 的静止漂移规则同源，取值更宽一点，
   * 因为地图是给人看的，宁可少画几段抖动，也不要把「一直站着」画成运动。
   */
  const simplified = simplifyTrackForDisplay(rows, {
    radiusM: 50,
    minStayMs: 10 * 60_000,
    maxGapMs: 30 * 60_000,
    maxSpanMs: 4 * 3600_000,
    maxAccuracyM: 200,
  });

  const step = Math.max(1, Math.ceil(simplified.length / 2000));
  const points = simplified
    .filter((_, index) => index % step === 0 || index === simplified.length - 1)
    .map(pointDto);

  res.json({ ok: true, points, rawCount: rows.length });
});

/**
 * 定位质量视图（只读旁路，1.0.17）。
 *
 * 与 /locations/history 的关系：**完全不动它**。本接口把原始点 + 活动证据交给
 * cleaning.ts 算「清洗视图 + 空窗原因 + 逐条决策」，原始点不删、表结构不改、
 * 上传接口语义不改，老客户端零感知。删掉这个路由即可完整回滚。
 */
function readCleaningRules(): CleaningRules {
  const candidates = [
    process.env.TL_CLEANING_CONFIG || '',
    path.resolve(process.cwd(), 'config', 'location-cleaning.json'),
    path.resolve(__dirname, '..', 'config', 'location-cleaning.json'),
  ].filter(Boolean);
  for (const file of candidates) {
    try {
      return loadRules(JSON.parse(fs.readFileSync(file, 'utf8')));
    } catch {
      // 换下一个候选路径；最后回落到内置默认规则
    }
  }
  return { ...DEFAULT_RULES };
}

apiRouter.get('/locations/quality', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const target = String(req.query.userId || '');
  const start = num(req.query.start, nowMs() - 24 * 60 * 60 * 1000);
  const end = num(req.query.end, nowMs());
  if (!target) {
    res.status(400).json({ ok: false, message: '缺少 userId' });
    return;
  }
  if (end < start) {
    res.status(400).json({ ok: false, message: '时间范围不合法' });
    return;
  }
  if (!assertScope(me, target, 'location')) {
    deny(res);
    return;
  }

  // 刻意不经 pointDto：它会把缺失的 steps 填 0、moving 填 true、accuracy 填 0，
  // 正好把「缺失」伪装成有效值。这里保留原始行，交给清洗引擎标注 MISSING_*。
  let rows: any[] = [];
  try {
    rows = db.prepare(`
      SELECT * FROM location_points
      WHERE user_id=? AND ts BETWEEN ? AND ?
      ORDER BY ts ASC LIMIT 5000
    `).all(target, start, end) as any[];
  } catch {
    rows = [];
  }
  const points: RawPoint[] = rows.map((r) => ({
    id: String(r.id),
    ts: Number(r.ts),
    lat: Number(r.lat),
    lon: Number(r.lon),
    accuracy: r.accuracy == null ? undefined : Number(r.accuracy),
    speed: r.speed == null ? undefined : Number(r.speed),
    bearing: r.bearing == null ? undefined : Number(r.bearing),
    provider: String(r.provider ?? ''),
    steps: r.steps == null ? undefined : Number(r.steps),
    moving: r.moving == null ? undefined : Boolean(r.moving),
    deviceId: String(r.device_id ?? ''),
  }));

  // 活动证据：定时状态上报算「设备存活」，用户操作事件只作旁证不算存活。
  // 服务端重启事件只能由运维补录（config/server-events.json / TL_SERVER_EVENTS），
  // 引擎不自行推断，避免把采集问题甩锅给服务端。
  const activity: ActivityEvent[] = [];
  let statusCount = 0;
  let eventCount = 0;
  let restartCount = 0;
  try {
    const statusRows = db.prepare(
      'SELECT ts FROM device_status WHERE user_id=? AND ts>=? AND ts<?',
    ).all(target, start, end) as any[];
    for (const r of statusRows) activity.push({ ts: Number(r.ts), kind: 'status' });
    statusCount = statusRows.length;
  } catch { /* 老库可能没有该表 */ }
  try {
    const eventRows = db.prepare(
      'SELECT ts, type FROM device_events WHERE user_id=? AND ts>=? AND ts<?',
    ).all(target, start, end) as any[];
    for (const r of eventRows) {
      activity.push({ ts: Number(r.ts), kind: 'event', label: String(r.type || '') });
    }
    eventCount = eventRows.length;
  } catch { /* 老库可能没有该表 */ }
  try {
    const file = process.env.TL_SERVER_EVENTS
      || path.resolve(process.cwd(), 'config', 'server-events.json');
    const arr = JSON.parse(fs.readFileSync(file, 'utf8'));
    if (Array.isArray(arr)) {
      for (const e of arr) {
        const ts = Number(e?.ts);
        if (Number.isFinite(ts) && ts >= start && ts < end) {
          activity.push({ ts, kind: 'restart', label: String(e?.label || '') });
          restartCount++;
        }
      }
    }
  } catch { /* 没有补录文件就不编造 */ }

  const result = cleanWindow({
    points, window: { start, end }, rules: readCleaningRules(), activity, now: nowMs(),
  });
  const brief = String(req.query.brief || '') === '1';
  res.json({
    ok: true,
    window: result.window,
    ruleVersion: result.ruleVersion,
    rulesHash: result.rulesHash,
    rules: result.rules,
    generatedAt: result.generatedAt,
    summary: result.summary,
    gaps: result.gaps,
    cleanPoints: result.cleanPoints,
    decisions: result.decisions,
    audit: result.audit,
    activityEvidence: {
      statusCount, eventCount, restartCount,
      hasLivenessSeries: statusCount > 0,
      note: '心跳/状态历史尚未持久化；缺失时引擎标 UNKNOWN_NO_EVIDENCE 而不臆判失联',
    },
    ...(brief ? {} : { raw: result.raw }),
  });
});

apiRouter.get('/trips', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const target = String(req.query.userId || '');
  const start = num(req.query.start, nowMs() - 24 * 60 * 60 * 1000);
  const end = num(req.query.end, nowMs());
  if (!target) {
    res.status(400).json({ ok: false, message: '缺少 userId' });
    return;
  }
  if (!assertScope(me, target, 'location')) {
    deny(res);
    return;
  }

  const trips = db.prepare(`
    SELECT * FROM trips
    WHERE user_id=? AND end_ts>=? AND start_ts<=?
    ORDER BY start_ts ASC LIMIT 500
  `).all(target, start, end) as any[];

  const stays = db.prepare(`
    SELECT * FROM stays
    WHERE user_id=? AND departure_ts>=? AND arrival_ts<=?
    ORDER BY arrival_ts ASC LIMIT 500
  `).all(target, start, end) as any[];

  res.json({
    ok: true,
    trips: trips.map(tripDto),
    stays: stays.map(stayDto),
  });
});

// ==================== 设备状态 ====================

apiRouter.post('/device/status', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const body = req.body || {};
  // 多设备：每台手机各传各的，按 device_id 分开存，不再互相覆盖
  const deviceId = String(body.deviceId || '').trim().slice(0, 64) || 'legacy';
  const deviceName = String(body.deviceName || '').trim().slice(0, 48);

  /*
   * 1.0.16：优先用客户端的**采集时刻**，不是接收时刻。
   * 离线攒下的多条旧状态补传时，一律打 now 会让最旧的一条也变成「刚刚」，
   * fat push 就把旧电量/旧网络当最新状态推给对方，对端「旧数据不覆盖新数据」
   * 的保护也随之失效。只接受合理范围，挡住错时钟和伪造。
   */
  const serverNow = nowMs();
  const clientTs = num(body.ts, 0);
  const ts = clientTs > serverNow - 7 * 86_400_000 && clientTs <= serverNow + 5 * 60_000
    ? clientTs
    : serverNow;

  db.prepare(`
    INSERT INTO device_status
      (id, user_id, ts, battery, charging, network, data_today_bytes, data_month_bytes, storage_free_bytes,
       screen_brightness, volume, bluetooth, power_save, cpu_name, cpu_cores, storage_total_bytes, ip_address,
       device_id, device_name, brand, model, soc, uptime_ms, screen_w, screen_h, battery_temp,
       cellular_active, cellular_operator, cellular_plmn, cellular_network_type,
       cellular_signal_dbm, cellular_signal_level, cellular_roaming, cellular_sim_state, cellular_sim_operator,
       cellular_sim_slot)
    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
  `).run(
    uuid(),
    me,
    ts,
    num(body.battery, -1),
    body.charging ? 1 : 0,
    String(body.network || ''),
    num(body.dataTodayBytes),
    num(body.dataMonthBytes),
    num(body.storageFreeBytes),
    num(body.screenBrightness, -1),
    num(body.volume, -1),
    body.bluetooth ? 1 : 0,
    body.powerSave ? 1 : 0,
    String(body.cpuName || '').slice(0, 48),
    num(body.cpuCores),
    num(body.storageTotalBytes),
    String(body.ipAddress || '').slice(0, 45),
    deviceId,
    deviceName,
    String(body.brand || '').slice(0, 32),
    String(body.model || '').slice(0, 48),
    String(body.soc || '').slice(0, 48),
    num(body.uptimeMs),
    num(body.screenW),
    num(body.screenH),
    num(body.batteryTemp),
    // 蜂窝详情：与 network 字段分列存储，wifi 侧逻辑不受影响
    body.cellularActive === true ? 1 : 0,
    String(body.cellularOperator || '').slice(0, 32),
    String(body.cellularPlmn || '').slice(0, 12),
    String(body.cellularNetworkType || '').slice(0, 24),
    num(body.cellularSignalDbm, -1),
    num(body.cellularSignalLevel, -1),
    body.cellularRoaming === true ? 1 : 0,
    String(body.cellularSimState || '').slice(0, 24),
    String(body.cellularSimOperator || '').slice(0, 32),
    num(body.cellularSimSlot, -1),
  );

  // fat push：把刚写入的状态快照一起推给对端。
  // 之前只推 {type, userId}，对端还得再发一次 GET 才知道新状态，弱网下等于两次往返。
  const latestStatus = db
    .prepare('SELECT * FROM device_status WHERE user_id=? AND device_id=? ORDER BY ts DESC LIMIT 1')
    .get(me, deviceId);
  for (const partnerId of activePartnerIds(me)) {
    if (assertScope(partnerId, me, 'device')) {
      pushTo(partnerId, {
        type: 'device:update',
        userId: me,
        device: deviceDto(latestStatus, assertScope(partnerId, me, 'location'), partnerId),
      });
    }
  }
  res.json({ ok: true });
});

apiRouter.get('/device/status', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const target = String(req.query.userId || '');
  if (!target) {
    res.status(400).json({ ok: false, message: '缺少 userId' });
    return;
  }
  if (!assertScope(me, target, 'device')) {
    deny(res);
    return;
  }
  const devices = deviceListOf(target, assertScope(me, target, 'location'), me);
  res.json({
    ok: true,
    // status 保留给 1.0.5 及以前的客户端：始终是最近上报的那台
    status: devices[0] || null,
    devices,
  });
});

// ==================== 屏幕使用 ====================

apiRouter.post('/usage/daily', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const body = req.body || {};
  const date = String(body.date || '');
  if (!DATE_RE.test(date)) {
    res.status(400).json({ ok: false, message: '日期格式应为 YYYY-MM-DD' });
    return;
  }
  const apps = Array.isArray(body.apps) ? body.apps.slice(0, 100) : [];
  // 同一批里相同 package 会撞 usage_device_daily 的唯一索引，以前必然整批回滚并 500，
  // 客户端重传还是同样失败 → 死循环。先按 package 去重，INSERT 再加 OR IGNORE 兜底。
  const seenPkg = new Set<string>();
  const uniqueApps = apps.filter((app: any) => {
    const pkg = String(app?.package || '').trim();
    if (!pkg || seenPkg.has(pkg)) return false;
    seenPkg.add(pkg);
    return true;
  });
  // 多设备统一记录：每台设备各存一份，读取时按用户聚合
  const deviceId = String(body.deviceId || 'unknown').slice(0, 64) || 'unknown';
  const deviceName = String(body.deviceName || '').slice(0, 64);
  const ts = nowMs();

  const tx = db.transaction(() => {
    db.prepare(`
      INSERT INTO unlock_device_daily (id, user_id, device_id, date, unlock_count, screen_on_ms, updated_at)
      VALUES (?,?,?,?,?,?,?)
      ON CONFLICT(user_id, device_id, date) DO UPDATE SET
        unlock_count=excluded.unlock_count,
        screen_on_ms=excluded.screen_on_ms,
        updated_at=excluded.updated_at
    `).run(uuid(), me, deviceId, date, num(body.unlockCount), num(body.screenOnMs), ts);

    db.prepare('DELETE FROM usage_device_daily WHERE user_id=? AND date=? AND device_id=?')
      .run(me, date, deviceId);
    const insertApp = db.prepare(`
      INSERT OR IGNORE INTO usage_device_daily (id, user_id, device_id, device_name, date, package, app_name, total_ms, updated_at)
      VALUES (?,?,?,?,?,?,?,?,?)
    `);
    for (const app of uniqueApps) {
      const pkg = String(app?.package || '').trim();
      insertApp.run(uuid(), me, deviceId, deviceName, date, pkg, String(app.appName || pkg), num(app.totalMs), ts);
    }
  });
  try {
    tx();
  } catch (e) {
    console.error('[usage/daily] 写入事务失败:', (e as Error).message);
    res.status(500).json({ ok: false, message: '写入失败，请重试' });
    return;
  }

  for (const partnerId of activePartnerIds(me)) {
    if (assertScope(partnerId, me, 'usage')) {
      pushTo(partnerId, { type: 'usage:update', userId: me, date });
    }
  }
  res.json({ ok: true });
});

apiRouter.get('/usage/daily', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const target = String(req.query.userId || '');
  const start = String(req.query.start || req.query.date || '');
  const end = String(req.query.end || start);
  if (!target || !DATE_RE.test(start) || !DATE_RE.test(end) || end < start) {
    res.status(400).json({ ok: false, message: '参数不合法' });
    return;
  }
  if (!assertScope(me, target, 'usage')) {
    deny(res);
    return;
  }

  // 多设备聚合：同一用户所有设备的解锁/亮屏/应用时长相加
  const days = db.prepare(`
    SELECT date, SUM(unlock_count) AS unlock_count, SUM(screen_on_ms) AS screen_on_ms
    FROM unlock_device_daily
    WHERE user_id=? AND date BETWEEN ? AND ? GROUP BY date ORDER BY date ASC
  `).all(target, start, end) as any[];

  const apps = db.prepare(`
    SELECT date, package, MAX(app_name) AS app_name, SUM(total_ms) AS total_ms
    FROM usage_device_daily
    WHERE user_id=? AND date BETWEEN ? AND ?
    GROUP BY date, package ORDER BY date ASC, total_ms DESC
  `).all(target, start, end) as any[];

  const map = new Map<string, any>();
  for (const d of days) {
    map.set(d.date, {
      date: d.date,
      unlockCount: d.unlock_count,
      screenOnMs: d.screen_on_ms,
      apps: [],
    });
  }
  for (const a of apps) {
    if (!map.has(a.date)) {
      map.set(a.date, { date: a.date, unlockCount: 0, screenOnMs: 0, apps: [] });
    }
    map.get(a.date).apps.push({
      package: a.package,
      appName: a.app_name,
      totalMs: a.total_ms,
    });
  }

  res.json({ ok: true, days: Array.from(map.values()) });
});

// ==================== 通话统计 ====================

apiRouter.post('/calls/daily', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const body = req.body || {};
  const date = String(body.date || '');
  if (!DATE_RE.test(date)) {
    res.status(400).json({ ok: false, message: '日期格式应为 YYYY-MM-DD' });
    return;
  }

  db.prepare(`
    INSERT INTO call_stats_daily
      (id, user_id, date, incoming, outgoing, missed, total_duration_ms)
    VALUES (?,?,?,?,?,?,?)
    ON CONFLICT(user_id, date) DO UPDATE SET
      incoming=excluded.incoming,
      outgoing=excluded.outgoing,
      missed=excluded.missed,
      total_duration_ms=excluded.total_duration_ms
  `).run(
    uuid(),
    me,
    date,
    num(body.incoming),
    num(body.outgoing),
    num(body.missed),
    num(body.totalDurationMs),
  );

  for (const partnerId of activePartnerIds(me)) {
    if (assertScope(partnerId, me, 'calls')) {
      pushTo(partnerId, { type: 'calls:update', userId: me, date });
    }
  }
  res.json({ ok: true });
});

apiRouter.get('/calls/daily', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const target = String(req.query.userId || '');
  const start = String(req.query.start || req.query.date || '');
  const end = String(req.query.end || start);
  if (!target || !DATE_RE.test(start) || !DATE_RE.test(end) || end < start) {
    res.status(400).json({ ok: false, message: '参数不合法' });
    return;
  }
  if (!assertScope(me, target, 'calls')) {
    deny(res);
    return;
  }

  const rows = db.prepare(`
    SELECT * FROM call_stats_daily
    WHERE user_id=? AND date BETWEEN ? AND ? ORDER BY date ASC
  `).all(target, start, end) as any[];

  res.json({
    ok: true,
    days: rows.map((r) => ({
      date: r.date,
      incoming: r.incoming,
      outgoing: r.outgoing,
      missed: r.missed,
      totalDurationMs: r.total_duration_ms,
    })),
  });
});

// ==================== 日移动汇总（无定位构建：本地计步计算后上报） ====================

const STEP_LENGTH_M = 0.75;

apiRouter.post('/movement/daily', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const body = req.body || {};
  const date = String(body.date || '');
  if (!DATE_RE.test(date)) {
    res.status(400).json({ ok: false, message: '日期格式应为 YYYY-MM-DD' });
    return;
  }
  const steps = Math.max(0, Math.min(1_000_000, Math.round(num(body.steps))));
  // 距离由服务端按固定步幅换算，客户端只需上报步数；也接受客户端估算值但同样收敛
  const clientDist = num(body.distanceM, -1);
  const distanceM = clientDist >= 0
    ? Math.max(0, Math.min(1_000_000, Math.round(clientDist * 10) / 10))
    : Math.round(steps * STEP_LENGTH_M * 10) / 10;
  const deviceId = String(body.deviceId || 'unknown').slice(0, 64) || 'unknown';
  const ts = nowMs();

  db.prepare(`
    INSERT INTO movement_daily (id, user_id, device_id, date, steps, distance_m, updated_at)
    VALUES (?,?,?,?,?,?,?)
    ON CONFLICT(user_id, device_id, date) DO UPDATE SET
      steps=excluded.steps,
      distance_m=excluded.distance_m,
      updated_at=excluded.updated_at
  `).run(uuid(), me, deviceId, date, steps, distanceM, ts);

  for (const partnerId of activePartnerIds(me)) {
    if (assertScope(partnerId, me, 'usage')) {
      pushTo(partnerId, { type: 'movement:update', userId: me, date });
    }
  }
  res.json({ ok: true, date, steps, distanceM });
});

// ==================== 报告聚合 ====================

apiRouter.get('/reports/overview', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const target = String(req.query.userId || '');
  const date = String(req.query.date || '');
  if (!target || !DATE_RE.test(date)) {
    res.status(400).json({ ok: false, message: '参数不合法' });
    return;
  }

  const permissions = {
    location: assertScope(me, target, 'location'),
    device: assertScope(me, target, 'device'),
    usage: assertScope(me, target, 'usage'),
    calls: assertScope(me, target, 'calls'),
  };

  const latestPoint = permissions.location ? latestPrimaryPoint(target) : null;
  const device = permissions.device
    ? (db.prepare('SELECT * FROM device_status WHERE user_id=? ORDER BY ts DESC LIMIT 1').get(target) as any)
    : null;

  let usage: any = null;
  if (permissions.usage) {
    const row = db.prepare(`
      SELECT SUM(unlock_count) AS unlock_count, SUM(screen_on_ms) AS screen_on_ms
      FROM unlock_device_daily WHERE user_id=? AND date=?
    `).get(target, date) as any;
    const apps = db.prepare(`
      SELECT package, MAX(app_name) AS app_name, SUM(total_ms) AS total_ms
      FROM usage_device_daily WHERE user_id=? AND date=?
      GROUP BY package ORDER BY total_ms DESC
    `).all(target, date) as any[];
    usage = {
      date,
      unlockCount: row && row.unlock_count ? Number(row.unlock_count) : 0,
      screenOnMs: row && row.screen_on_ms ? Number(row.screen_on_ms) : 0,
      apps: apps.map((a) => ({ package: a.package, appName: a.app_name, totalMs: a.total_ms })),
    };
  }

  let calls: any = null;
  if (permissions.calls) {
    const row = db.prepare('SELECT * FROM call_stats_daily WHERE user_id=? AND date=?').get(target, date) as any;
    calls = {
      date,
      incoming: row ? row.incoming : 0,
      outgoing: row ? row.outgoing : 0,
      missed: row ? row.missed : 0,
      totalDurationMs: row ? row.total_duration_ms : 0,
    };
  }

  const devicePayload = deviceDto(device, permissions.location, me) as any;
  if (devicePayload) {
    devicePayload.platform = platformOf(target, String(device?.device_id || ''));
  }

  // 日移动汇总：来自没有定位能力的构建（本机用计步传感器本地计算后上报），
  // 不含坐标；随「屏幕使用」授权一起可见。
  let movement: any = null;
  if (permissions.usage) {
    const row = db.prepare(`
      SELECT COALESCE(SUM(steps), 0) AS steps, COALESCE(SUM(distance_m), 0) AS distance_m
      FROM movement_daily WHERE user_id=? AND date=?
    `).get(target, date) as any;
    if (row && Number(row.steps) > 0) {
      movement = {
        date,
        steps: Number(row.steps),
        distanceM: Math.round(Number(row.distance_m) * 10) / 10,
      };
    }
  }

  // 至少有一项分项授权，才说明 me 与 target 确实存在 active 配对。
  // 以前 partnerLastSeen 无条件返回，任意已登录用户传 userId=B 就能读 B 的最后活动时间。
  const paired = permissions.location || permissions.device || permissions.usage || permissions.calls;

  res.json({
    ok: true,
    permissions,
    location: latestPoint ? pointDto(latestPoint) : null,
    device: devicePayload,
    // 对方可能有两台手机（主设备 + 共享设备），首页/详情页按这个列表切换
    devices: permissions.device ? deviceListOf(target, permissions.location, me) : [],
    usage,
    calls,
    movement,
    // 对方最后一次「有动静」的时间：只算主设备的心跳与定位点。
    // 共享设备挂着不能把「人还在线」算出来，否则对方关机也显示在线。
    partnerLastSeen: paired ? aliveState(target).lastSeen : null,
  });
});

// ==================== 到达 / 离开事件 + 自动报备 ====================

/** 从 app_config 读一组阈值，缺的回落默认值（和客户端 StayConfig 的默认值保持一致） */
const CONFIG_DEFAULTS: Record<string, string> = {
  'stay.maxAccuracyM': '120',
  'stay.stayRadiusM': '120',
  'stay.leaveRadiusM': '200',
  'stay.minStayMs': '300000',
  'stay.graceMs': '90000',
  'stay.maxGapMs': '1800000',
  'stay.autoReportStayMs': '1800000',
  'stay.minMoveSteps': '40',
  'stay.moveDistanceM': '150',
  'stay.idleMs': '180000',
  'stay.moveSpeedMs': '1.0',
  'stay.moveStepsPerSample': '8',
};

function readConfig(): Record<string, number> {
  const out: Record<string, number> = {};
  const rows = db.prepare('SELECT key, value FROM app_config').all() as any[];
  for (const r of rows) out[r.key] = Number(r.value);
  for (const [k, v] of Object.entries(CONFIG_DEFAULTS)) {
    if (!Number.isFinite(out[k])) out[k] = Number(v);
  }
  return out;
}

/** 客户端 30 分钟拉一次；改阈值不改这个接口的契约 */
apiRouter.get('/config', requireAuth, (_req, res) => {
  const c = readConfig();
  res.json({
    ok: true,
    config: {
      maxAccuracyM: c['stay.maxAccuracyM'],
      stayRadiusM: c['stay.stayRadiusM'],
      leaveRadiusM: c['stay.leaveRadiusM'],
      minStayMs: c['stay.minStayMs'],
      graceMs: c['stay.graceMs'],
      maxGapMs: c['stay.maxGapMs'],
      autoReportStayMs: c['stay.autoReportStayMs'],
      minMoveSteps: c['stay.minMoveSteps'],
      moveDistanceM: c['stay.moveDistanceM'],
      idleMs: c['stay.idleMs'],
      moveSpeedMs: c['stay.moveSpeedMs'],
      moveStepsPerSample: c['stay.moveStepsPerSample'],
    },
  });
});

function fmtDuration(ms: number): string {
  const min = Math.max(0, Math.round(ms / 60000));
  if (min < 60) return `${Math.max(1, min)} 分钟`;
  const h = Math.floor(min / 60);
  const m = min % 60;
  return m === 0 ? `${h} 小时` : `${h} 小时 ${m} 分`;
}

/**
 * 自动报备的文案。
 *
 * 放服务端拼而不是客户端：一是改文案不用发版；二是这段文字会被对方看到，
 * 由服务端统一生成，客户端就没法伪造一条「已到达某地」。
 */
function stayBody(kind: string, address: string, lat: number, lon: number, durationMs: number): string {
  const place = address.trim() || `${lat.toFixed(4)}, ${lon.toFixed(4)}`;
  if (kind === 'arrived') return `到达 ${place}`;
  return durationMs > 0 ? `离开 ${place} · 停留 ${fmtDuration(durationMs)}` : `离开 ${place}`;
}

/**
 * 上报判定事件。
 *
 * 幂等：主键是客户端生成的 `${stayKey}_${kind}`，重传直接忽略。
 * 只有**新插入**的事件才会触发报备消息，所以补传/重传不会给对方刷屏。
 */
apiRouter.post('/stay-events', requireAuth, (req, res) => {
  const me = userIdOf(req);
  // 到达/离开由轨迹判定，共享设备的定位不计入轨迹 → 它的报备也不收。
  // 同 /locations/batch：必须让老客户端保留未上传事件，不能用 200 静默吞掉。
  if (!isPrimarySession((req as AuthedRequest).sessionId)) {
    res.status(409).json({
      ok: false,
      code: 'NOT_PRIMARY',
      message: '当前设备不是主设备，报备事件已保留在本机',
      accepted: 0,
      notified: 0,
      ignored: 'NOT_PRIMARY',
    });
    return;
  }
  const events = Array.isArray(req.body?.events) ? req.body.events.slice(0, 500) : [];
  if (!events.length) {
    res.json({ ok: true, accepted: 0 });
    return;
  }

  const partners = activePartnerIds(me);
  const to = partners[0] || '';
  const pairId = `pair:${[me, to].sort().join(':')}`;
  const cfg = readConfig();
  // 对方关掉「聊天记录留存」时，报备也只走实时推送、不落库
  const retentionRow = db.prepare('SELECT chat_retention FROM users WHERE id=?').get(me) as any;
  const keep = !retentionRow || Number(retentionRow.chat_retention) !== 0;

  const insertEvent = db.prepare(`
    INSERT OR IGNORE INTO stay_events
      (id, user_id, ts, kind, stay_key, lat, lon, radius_m, address, duration_ms, reason, created_at)
    VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
  `);
  const insertMsg = db.prepare(`
    INSERT INTO messages (id, pair_id, from_user, to_user, body, ts, kind)
    VALUES (?,?,?,?,?,?,?)
  `);

  let accepted = 0;
  let notified = 0;
  for (const e of events) {
    const clientId = String(e?.id || '').slice(0, 64);
    if (!clientId) continue;
    /*
     * stay_events 的 id 是客户端生成的（stay_<date>_<ts>，可预测）。
     * 表主键是全局 id，若直接用它 + INSERT OR IGNORE，两个账号同 id 时
     * 后到的那条会被静默吞掉（连报备消息都不发）。
     * 存储时加 user 前缀，同用户去重不变，跨用户永不碰撞。
     */
    const id = `${me}:${clientId}`.slice(0, 128);
    const kind = e?.kind === 'departed' ? 'departed' : 'arrived';
    const ts = num(e?.ts, Date.now());
    const durationMs = num(e?.durationMs, 0);

    const info = insertEvent.run(
      id,
      me,
      ts,
      kind,
      String(e?.stayKey || ''),
      num(e?.lat, 0),
      num(e?.lon, 0),
      num(e?.radiusM, 0),
      String(e?.address || '').slice(0, 200),
      durationMs,
      String(e?.reason || '').slice(0, 64),
      nowMs(),
    );
    if (Number(info.changes) === 0) continue; // 重复事件，跳过报备
    accepted += 1;

    if (!to) continue;
    // 离开事件只在停留够久时才报 —— 楼下取个快递不值得推一条
    if (kind === 'departed' && durationMs < cfg['stay.autoReportStayMs']) continue;

    const body = stayBody(kind, String(e?.address || ''), num(e?.lat, 0), num(e?.lon, 0), durationMs);
    const msgId = uuid();
    const msgTs = Date.now();
    if (keep) {
      try {
        insertMsg.run(msgId, pairId, me, to, encField(body), msgTs, 'stay');
      } catch (err) {
        console.warn('[stay] message insert failed:', (err as Error).message);
      }
    }
    pushTo(to, {
      type: 'chat:message',
      id: msgId,
      from: me,
      to,
      body,
      ts: msgTs,
      ephemeral: !keep,
      kind: 'stay',
    });
    notified += 1;
  }

  res.json({ ok: true, accepted, notified });
});

/** 按日期查（对方在报告页看） */
apiRouter.get('/stay-events', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const target = String(req.query.userId || me);
  // 到达/离开属于「位置」范畴，沿用 location 的授权位，不新开一个 consent 字段
  if (!assertScope(me, target, 'location')) {
    deny(res);
    return;
  }
  const start = num(req.query.start, 0);
  const end = num(req.query.end, 0);
  // 固定三个占位符，不要按条件拼 SQL：better-sqlite3 的 all() 是可变参数，
  // 用展开的数组传参 TS 推不出个数，编译期就报错（这里踩过一次）。
  const rows = db.prepare(`
    SELECT * FROM stay_events
    WHERE user_id=? AND ts >= ? AND ts <= ?
    ORDER BY ts ASC LIMIT 300
  `);
  const list = rows.all(target, start > 0 ? start : 0, end > 0 ? end : 9e15) as any[];
  res.json({
    ok: true,
    events: list.map((r) => ({
      id: r.id,
      ts: r.ts,
      kind: r.kind,
      stayKey: r.stay_key,
      lat: r.lat,
      lon: r.lon,
      radiusM: r.radius_m,
      address: r.address,
      durationMs: r.duration_ms,
      reason: r.reason,
    })),
  });
});
