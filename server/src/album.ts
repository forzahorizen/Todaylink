import { Router, type Response } from 'express';
import fs from 'node:fs';
import path from 'node:path';
import { createHash } from 'node:crypto';
import { db, uuid, nowMs, UPLOAD_DIR } from './db';
import { requireAuth, userIdOf } from './auth';
import { activePairOf } from './pairs';
import { looksLikeMime } from './mediaSniff';
import { broadcastToUser } from './ws';
import { enqueue } from './sync';
import { encField, decField } from './crypto';

/**
 * 相册库 · 服务端（M1 基础 + M3 删除 + M5 记录 + M6 浏览）
 *
 * M1：建表、上传、列表/详情。
 * M3：双方确认删除（发起 / 同意 / 拒绝 / 撤销），实时事件，同意后删文件。
 * M5：信封背面的记录（作者只能删自己的）。
 * M6：浏览记录（谁第几次看、精确到秒）。
 *
 * 三条不可让步的规则：
 *
 * 1. **pair 作用域**。每个接口都从「当前登录用户唯一的那条 active 配对」反查 pair_id，
 *    绝不接受客户端传 pairId。照片行里的 pair_id 只在服务端写入时决定，
 *    读取时再校验一次它属于我的 pair —— 这样猜 ID 拿不到别人的照片（IDOR）。
 * 2. **照片只存在服务器**。这里落盘的 `uploads/album/` 是唯一副本，
 *    客户端只做缩略图缓存，不写系统相册（M2 客户端负责）。
 * 3. **去重按内容**。同 pair 内 sha256 相同 = 同一张图，第二次上传返回 409 并带上
 *    已有照片，客户端据此提示「已在相册」，而不是默默多存一份文件。
 */

export const albumRouter = Router();

/** 相册文件独立目录：与聊天图片分开，方便单独备份/配额/清理，也方便将来单独做签名 URL。 */
export const ALBUM_DIR = path.join(UPLOAD_DIR, 'album');
fs.mkdirSync(ALBUM_DIR, { recursive: true });

/**
 * 相册只收图片，不收音频。
 * 上限沿用聊天图片的 16 MB —— 相册要求「保留原图、不二次压缩」，
 * 手机原片往往比聊天图大，但 16 MB 已经能覆盖绝大多数 JPEG/HEIC 转档后的结果。
 */
const PHOTO_TYPES: Record<string, { ext: string; max: number }> = {
  'image/jpeg': { ext: 'jpg', max: 16 * 1024 * 1024 },
  'image/jpg': { ext: 'jpg', max: 16 * 1024 * 1024 },
  'image/png': { ext: 'png', max: 16 * 1024 * 1024 },
  'image/webp': { ext: 'webp', max: 16 * 1024 * 1024 },
  'image/gif': { ext: 'gif', max: 16 * 1024 * 1024 },
};

const EXT_MIME: Record<string, string> = {
  jpg: 'image/jpeg',
  jpeg: 'image/jpeg',
  png: 'image/png',
  webp: 'image/webp',
  gif: 'image/gif',
};

const DATA_URL_RE = /^data:([a-zA-Z0-9/+.-]+);base64,(.+)$/;
/**
 * 只认单层的 `/uploads/<name>.<ext>`，且不含 `..`。
 * 这是「聊天图片一键加入相册」的入口：不重新上传一遍字节，
 * 由服务端把已有文件复制进相册目录。限制单层是为了让 album/ 下的文件
 * 不能再被当作来源（也就没有自我复制的递归）。
 */
const UPLOAD_PATH_RE = /^\/uploads\/([A-Za-z0-9_-]{1,80}\.(?:jpg|jpeg|png|webp|gif))$/i;

const MAX_ID_LEN = 64;
const MAX_EDGE = 200_000;

function cleanId(value: unknown): string {
  return String(value || '').replace(/[^A-Za-z0-9_-]/g, '').slice(0, MAX_ID_LEN);
}

function sha256Of(buf: Buffer): string {
  return createHash('sha256').update(buf).digest('hex');
}

function intIn(value: unknown, min: number, max: number): number {
  const n = Math.round(Number(value));
  if (!Number.isFinite(n)) return min;
  return Math.min(max, Math.max(min, n));
}

/** 游标：base64url("<created_at>:<id>")。不暴露排序细节，也不依赖 offset 翻页。 */
function encodeCursor(createdAt: number, id: string): string {
  return Buffer.from(`${createdAt}:${id}`, 'utf8').toString('base64url');
}

function decodeCursor(raw: string): { createdAt: number; id: string } | null {
  if (!raw || raw.length > 200) return null;
  try {
    const text = Buffer.from(raw, 'base64url').toString('utf8');
    const idx = text.indexOf(':');
    if (idx <= 0) return null;
    const createdAt = Number(text.slice(0, idx));
    const id = cleanId(text.slice(idx + 1));
    if (!Number.isFinite(createdAt) || !id) return null;
    return { createdAt, id };
  } catch {
    return null;
  }
}

function recordCountOf(photoId: string): number {
  const row = db.prepare(
    'SELECT COUNT(*) AS c FROM album_records WHERE photo_id=? AND deleted_at IS NULL',
  ).get(photoId) as any;
  return Number(row?.c || 0);
}

/**
 * 待确认的删除请求（M3 起才会产生数据）。
 * M1 就把它带进列表：客户端不用等 M3 再改一次 DTO 形状，
 * 而且「等待对方确认」的标记必须在列表里就看得见。
 */
function pendingDeleteOf(photoId: string): any {
  return db.prepare(`
    SELECT id, requester_id, created_at FROM album_delete_requests
    WHERE photo_id=? AND status='pending'
    LIMIT 1
  `).get(photoId);
}

function photoDto(row: any) {
  const pending = pendingDeleteOf(row.id);
  const deleted = row.status === 'deleted';
  return {
    id: row.id,
    // 已删除的不再回 url：文件已经不在，回一个 404 的地址只会让客户端多一次失败请求
    url: deleted ? '' : row.path,
    mime: row.mime,
    width: Number(row.width) || 0,
    height: Number(row.height) || 0,
    sizeBytes: Number(row.size_bytes) || 0,
    uploaderId: row.uploader_id,
    createdAt: Number(row.created_at) || 0,
    // active | pending_delete | deleted
    state: row.status,
    recordCount: deleted ? 0 : recordCountOf(row.id),
    pendingDelete: pending
      ? {
        requestId: pending.id,
        requesterId: pending.requester_id,
        requestedAt: Number(pending.created_at) || 0,
      }
      : null,
  };
}

/** 只有 pair 成员能读到这张照片；不是则返回 null（调用方统一 404，避免探测存在性）。 */
function photoForUser(userId: string, photoId: string): any {
  const photo = db.prepare('SELECT * FROM album_photos WHERE id=?').get(photoId) as any;
  if (!photo) return null;
  const pair = activePairOf(userId);
  if (!pair || pair.id !== photo.pair_id) return null;
  return photo;
}

/* ==================== 上传 ==================== */

/**
 * 把请求里的图片解析成字节。两种来源，同一套校验：
 *   - `data`: data URL（手机相册选图，M2 主路径）
 *   - `url` : 已上传的聊天图片（长按聊天图 →「加入相册」）
 *
 * 返回 null 表示已经写过响应，调用方直接 return。
 */
function readPhotoBytes(
  body: any,
  res: Response,
): { buffer: Buffer; mime: string; ext: string } | null {
  const rawData = String(body?.data || '');
  const rawUrl = String(body?.url || '');

  let buffer: Buffer;
  let mime: string;

  if (rawData) {
    const match = DATA_URL_RE.exec(rawData);
    if (!match) {
      res.status(400).json({ ok: false, message: '文件格式不对' });
      return null;
    }
    mime = match[1].toLowerCase();
    try {
      buffer = Buffer.from(match[2], 'base64');
    } catch {
      res.status(400).json({ ok: false, message: '文件解码失败' });
      return null;
    }
  } else if (rawUrl) {
    const name = UPLOAD_PATH_RE.exec(rawUrl)?.[1];
    if (!name) {
      res.status(400).json({ ok: false, message: '只能从本站已上传的图片加入相册' });
      return null;
    }
    // 正则已经挡掉了路径分隔符与 `..`，这里再兜一层：拼出来的路径必须落在 uploads 根下
    const abs = path.resolve(UPLOAD_DIR, name);
    if (!abs.startsWith(path.resolve(UPLOAD_DIR) + path.sep)) {
      res.status(400).json({ ok: false, message: '只能从本站已上传的图片加入相册' });
      return null;
    }
    mime = EXT_MIME[path.extname(name).slice(1).toLowerCase()] || '';
    try {
      buffer = fs.readFileSync(abs);
    } catch {
      res.status(404).json({ ok: false, message: '原图片不存在，可能已被清理' });
      return null;
    }
  } else {
    res.status(400).json({ ok: false, message: '缺少图片内容' });
    return null;
  }

  const type = PHOTO_TYPES[mime];
  if (!type) {
    res.status(415).json({ ok: false, message: '相册只支持 jpg / png / webp / gif' });
    return null;
  }
  if (buffer.length === 0) {
    res.status(400).json({ ok: false, message: '文件是空的' });
    return null;
  }
  if (buffer.length > type.max) {
    res.status(413).json({
      ok: false,
      message: `照片太大（${Math.round(buffer.length / 1024)} KB），请压缩后再加入`,
    });
    return null;
  }
  // 头部与声明类型不符：拒收（HTML/PHP 伪装成图片是常见手法，与 /upload 同口径）
  if (!looksLikeMime(mime, buffer)) {
    res.status(415).json({ ok: false, message: '文件内容与声明的类型不符' });
    return null;
  }

  return { buffer, mime, ext: type.ext };
}

albumRouter.post('/photos', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const pair = activePairOf(me);
  if (!pair) {
    res.status(403).json({ ok: false, message: '尚未配对，相册不可用' });
    return;
  }

  const parsed = readPhotoBytes(req.body, res);
  if (!parsed) return;

  const hash = sha256Of(parsed.buffer);

  // 同 pair 内内容相同即重复（pending_delete 也算：它还没真删，不该再存一份）
  const existing = db.prepare(`
    SELECT * FROM album_photos
    WHERE pair_id=? AND sha256=? AND status <> 'deleted'
    LIMIT 1
  `).get(pair.id, hash) as any;
  if (existing) {
    res.status(409).json({
      ok: false,
      code: 'ALBUM_DUPLICATE',
      message: '这张照片已在相册里',
      photo: photoDto(existing),
    });
    return;
  }

  const id = `alb_${uuid()}`;
  const fileName = `${uuid()}.${parsed.ext}`;
  const absPath = path.join(ALBUM_DIR, fileName);

  try {
    fs.writeFileSync(absPath, parsed.buffer);
  } catch (e) {
    console.error('[album] 写入失败:', (e as Error).message);
    res.status(500).json({ ok: false, message: '保存失败' });
    return;
  }

  try {
    db.prepare(`
      INSERT INTO album_photos
        (id, pair_id, uploader_id, path, mime, width, height, sha256, size_bytes, status, created_at, deleted_at)
      VALUES (?,?,?,?,?,?,?,?,?,'active',?,NULL)
    `).run(
      id,
      pair.id,
      me,
      `/uploads/album/${fileName}`,
      parsed.mime,
      intIn(req.body?.width, 0, MAX_EDGE),
      intIn(req.body?.height, 0, MAX_EDGE),
      hash,
      parsed.buffer.length,
      nowMs(),
    );
  } catch (e) {
    // 文件已经写下去了，插入失败就别留垃圾
    try {
      fs.unlinkSync(absPath);
    } catch {
      /* 文件已被别的路径删掉，忽略 */
    }
    /*
     * 并发上传同一张图：两个请求都过了上面的 existing 查询，
     * 第二个会撞 idx_album_pair_sha。这不是服务故障，按重复处理。
     */
    if (/UNIQUE constraint failed/i.test((e as Error).message)) {
      const dup = db.prepare(`
        SELECT * FROM album_photos WHERE pair_id=? AND sha256=? AND status <> 'deleted' LIMIT 1
      `).get(pair.id, hash) as any;
      res.status(409).json({
        ok: false,
        code: 'ALBUM_DUPLICATE',
        message: '这张照片已在相册里',
        photo: dup ? photoDto(dup) : null,
      });
      return;
    }
    console.error('[album] 入库失败:', (e as Error).message);
    res.status(500).json({ ok: false, message: '保存失败' });
    return;
  }

  const row = db.prepare('SELECT * FROM album_photos WHERE id=?').get(id) as any;
  res.json({ ok: true, photo: photoDto(row) });
});

/* ==================== 列表 ==================== */

albumRouter.get('/photos', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const pair = activePairOf(me);
  if (!pair) {
    // 403 而不是空列表：客户端要把「还没配对，相册不可用」和「相册是空的」分开显示
    res.status(403).json({ ok: false, message: '尚未配对，相册不可用' });
    return;
  }

  // 缺省 40 张一屏；给了非法值就当没给，不要退化成 limit=1
  const limitRaw = Number(req.query.limit);
  const limit = Number.isFinite(limitRaw) && limitRaw > 0
    ? Math.min(100, Math.max(1, Math.round(limitRaw)))
    : 40;
  const cursor = decodeCursor(String(req.query.cursor || ''));

  /*
   * 排序键 (created_at DESC, id DESC)。
   * 同一毫秒上传两张照片时 created_at 会相同，只按时间翻页会漏行或重行，
   * 所以带 id 做二级排序，游标也同时记 (created_at, id)。
   * 已删除的行不出现在相册列表里（聊天引用走详情接口拿「已删除」占位）。
   */
  const rows = (cursor
    ? db.prepare(`
        SELECT * FROM album_photos
        WHERE pair_id=? AND status <> 'deleted'
          AND (created_at < ? OR (created_at = ? AND id < ?))
        ORDER BY created_at DESC, id DESC
        LIMIT ?
      `).all(pair.id, cursor.createdAt, cursor.createdAt, cursor.id, limit)
    : db.prepare(`
        SELECT * FROM album_photos
        WHERE pair_id=? AND status <> 'deleted'
        ORDER BY created_at DESC, id DESC
        LIMIT ?
      `).all(pair.id, limit)) as any[];

  const last = rows[rows.length - 1];
  res.json({
    ok: true,
    photos: rows.map(photoDto),
    nextCursor: rows.length === limit && last ? encodeCursor(Number(last.created_at), last.id) : null,
  });
});

/* ==================== 实时推送 ==================== */

/**
 * 与 routes.ts 的 pushTo 同一套：先入补发缓冲再推。
 * 相册事件也必须带上 seq —— 对方离线时不能丢，重连要靠 resume 补齐。
 */
function pushTo(userId: string, payload: any): void {
  if (!userId) return;
  broadcastToUser(userId, enqueue(userId, payload));
}

/* ==================== 详情 ==================== */

albumRouter.get('/photos/:id', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const photoId = cleanId(req.params.id);
  if (!photoId) {
    res.status(400).json({ ok: false, message: '照片 id 不合法' });
    return;
  }

  const row = photoForUser(me, photoId);
  // 不存在与无权访问同一个回应：不让非 pair 用户通过状态码差异探测照片是否存在
  if (!row) {
    res.status(404).json({ ok: false, message: '照片不存在' });
    return;
  }

  /*
   * 已删除的照片**不返回 404**。
   * 聊天里的 album_ref 存的是 photoIds，对端打开时如果拿到 404，
   * 就没法和「这条消息本身坏了」区分开；返回 state='deleted' 才能渲染「已删除」占位。
   * 非成员仍然只能拿到 404 —— 上面已经拦掉了。
   */
  const records = row.status === 'deleted'
    ? []
    : (db.prepare(`
        SELECT id, author_id, body, created_at FROM album_records
        WHERE photo_id=? AND deleted_at IS NULL
        ORDER BY created_at ASC
        LIMIT 500
      `).all(photoId) as any[]);

  res.json({
    ok: true,
    photo: photoDto(row),
    records: records.map(recordDto),
    views: row.status === 'deleted' ? emptyViewSummary() : viewSummaryOf(photoId, me),
  });
});

/* ==================== 记录（信封背面） ==================== */

function recordDto(r: any) {
  return {
    id: r.id,
    authorId: r.author_id,
    // 记录正文与消息正文同一套字段级加密：老数据是明文，decField 会原样返回
    body: r.body ? decField(r.body) : '',
    createdAt: Number(r.created_at) || 0,
    deleted: !!r.deleted_at,
  };
}

albumRouter.post('/photos/:id/records', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const photoId = cleanId(req.params.id);
  const row = photoForUser(me, photoId);
  if (!row) {
    res.status(404).json({ ok: false, message: '照片不存在' });
    return;
  }
  if (row.status === 'deleted') {
    res.status(410).json({ ok: false, message: '照片已删除，不能再写记录' });
    return;
  }

  const body = String(req.body?.body || '').trim().slice(0, 500);
  if (!body) {
    res.status(400).json({ ok: false, message: '记录不能为空' });
    return;
  }

  const id = `rec_${uuid()}`;
  const at = nowMs();
  db.prepare(`
    INSERT INTO album_records (id, photo_id, pair_id, author_id, body, created_at, deleted_at)
    VALUES (?,?,?,?,?,?,NULL)
  `).run(id, photoId, row.pair_id, me, encField(body), at);

  const dto = { id, authorId: me, body, createdAt: at, deleted: false };
  const payload = { type: 'album_record_added', photoId, record: dto, at };
  // 推给对方，也推给自己另一台设备：两台手机同时打开这张照片时要立刻看到
  pushTo(partnerOf(row.pair_id, me), payload);
  pushTo(me, payload);

  res.json({ ok: true, record: dto });
});

albumRouter.delete('/photos/:id/records/:recordId', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const photoId = cleanId(req.params.id);
  const recordId = cleanId(req.params.recordId);
  const row = photoForUser(me, photoId);
  if (!row || !recordId) {
    res.status(404).json({ ok: false, message: '照片不存在' });
    return;
  }

  const record = db.prepare('SELECT * FROM album_records WHERE id=? AND photo_id=?').get(recordId, photoId) as any;
  if (!record) {
    res.status(404).json({ ok: false, message: '记录不存在' });
    return;
  }
  // 只能删自己的记录：别人写下的东西不该被单方面抹掉
  if (record.author_id !== me) {
    res.status(403).json({ ok: false, message: '只能删除自己写的记录' });
    return;
  }
  if (record.deleted_at) {
    res.json({ ok: true });
    return;
  }

  const at = nowMs();
  db.prepare('UPDATE album_records SET deleted_at=? WHERE id=?').run(at, recordId);
  const payload = { type: 'album_record_removed', photoId, recordId, at };
  pushTo(partnerOf(row.pair_id, me), payload);
  pushTo(me, payload);
  res.json({ ok: true });
});

/* ==================== 浏览记录（M6） ==================== */

/**
 * 「TA 看的第 N 次」靠窗口函数现算，不落 ordinal 列 ——
 * 这样历史数据不用迁移，也不会因为删了某次浏览就把后面的序号搞乱。
 */
function viewSummaryOf(photoId: string, me: string) {
  const rows = db.prepare(`
    SELECT viewer_id, viewed_at,
           ROW_NUMBER() OVER (PARTITION BY viewer_id ORDER BY viewed_at) AS ord
    FROM album_views
    WHERE photo_id=?
    ORDER BY viewed_at DESC
    LIMIT 40
  `).all(photoId) as any[];

  const totals: Record<string, number> = {};
  for (const r of rows) totals[r.viewer_id] = Number(r.ord);
  // 上面是「最近 40 条里的最大序号」；总量单独算，避免被 LIMIT 截断
  const counts = db.prepare(`
    SELECT viewer_id, COUNT(*) AS c FROM album_views WHERE photo_id=? GROUP BY viewer_id
  `).all(photoId) as any[];

  return {
    mine: counts.find((c) => c.viewer_id === me)?.c ? Number(counts.find((c) => c.viewer_id === me)!.c) : 0,
    partner: counts.filter((c) => c.viewer_id !== me).reduce((n, c) => n + Number(c.c), 0),
    recent: rows.map((r) => ({
      viewerId: r.viewer_id,
      at: Number(r.viewed_at) || 0,
      ordinal: Number(r.ord) || 0,
      mine: r.viewer_id === me,
    })),
  };
}

function emptyViewSummary() {
  return { mine: 0, partner: 0, recent: [] as any[] };
}

albumRouter.post('/photos/:id/view', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const photoId = cleanId(req.params.id);
  const row = photoForUser(me, photoId);
  if (!row || row.status === 'deleted') {
    res.status(404).json({ ok: false, message: '照片不存在' });
    return;
  }

  /*
   * 60 秒内同一人重复上报只记一次：大图左右滑会反复触发，
   * 不节流的话「TA 看了 30 次」其实是他手滑滑了 30 下，没有意义。
   */
  const last = db.prepare(`
    SELECT viewed_at FROM album_views WHERE photo_id=? AND viewer_id=?
    ORDER BY viewed_at DESC LIMIT 1
  `).get(photoId, me) as any;
  const now = nowMs();
  const throttleMs = 60_000;
  if (!last || now - Number(last.viewed_at) > throttleMs) {
    db.prepare('INSERT INTO album_views (id, photo_id, pair_id, viewer_id, viewed_at) VALUES (?,?,?,?,?)')
      .run(`vw_${uuid()}`, photoId, row.pair_id, me, now);
    // 对方正开着这张照片时，背面的「TA 看了第 N 次」应该实时 +1
    pushTo(partnerOf(row.pair_id, me), { type: 'album_view', photoId, viewerId: me, at: now });
  }

  res.json({ ok: true, views: viewSummaryOf(photoId, me) });
});

/* ==================== 删除：双方确认（M3） ==================== */

/** 配对里的另一个人 */
function partnerOf(pairId: string, me: string): string {
  const pair = db.prepare('SELECT guardian_id, ward_id FROM pairs WHERE id=?').get(pairId) as any;
  if (!pair) return '';
  return pair.guardian_id === me ? pair.ward_id : pair.guardian_id;
}

function deleteRequestDto(r: any) {
  return {
    id: r.id,
    photoId: r.photo_id,
    requesterId: r.requester_id,
    responderId: r.responder_id || '',
    status: r.status,
    createdAt: Number(r.created_at) || 0,
    respondedAt: Number(r.responded_at) || 0,
  };
}

function pendingRequestOf(photoId: string): any {
  return db.prepare("SELECT * FROM album_delete_requests WHERE photo_id=? AND status='pending' LIMIT 1")
    .get(photoId);
}

/**
 * 发起删除。
 *
 * 不直接删：置 pending_delete + 建一条 pending 请求，等对方同意。
 * 「同一张照片只能有一个 pending 请求」由 UNIQUE(photo_id) WHERE status='pending' 兜底，
 * 所以双方同时发起时第二个请求会撞约束 —— 这里把它翻译成「已经有一份待确认的请求」。
 */
albumRouter.post('/photos/:id/delete-request', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const photoId = cleanId(req.params.id);
  const row = photoForUser(me, photoId);
  if (!row) {
    res.status(404).json({ ok: false, message: '照片不存在' });
    return;
  }
  if (row.status === 'deleted') {
    res.json({ ok: true, alreadyDeleted: true });
    return;
  }

  const alive = pendingRequestOf(photoId);
  if (alive) {
    res.status(409).json({
      ok: false, code: 'ALBUM_DELETE_PENDING',
      message: '这张照片已经在等对方确认',
      request: deleteRequestDto(alive),
    });
    return;
  }

  const id = `del_${uuid()}`;
  const at = nowMs();
  try {
    db.transaction(() => {
      db.prepare(`
        INSERT INTO album_delete_requests
          (id, photo_id, pair_id, requester_id, status, created_at, responded_at, responder_id)
        VALUES (?,?,?,?,'pending',?,NULL,NULL)
      `).run(id, photoId, row.pair_id, me, at);
      db.prepare("UPDATE album_photos SET status='pending_delete' WHERE id=?").run(photoId);
    })();
  } catch (e) {
    if (/UNIQUE constraint failed/i.test((e as Error).message)) {
      const again = pendingRequestOf(photoId);
      res.status(409).json({
        ok: false, code: 'ALBUM_DELETE_PENDING',
        message: '这张照片已经在等对方确认',
        request: again ? deleteRequestDto(again) : null,
      });
      return;
    }
    console.error('[album] 删除请求失败:', (e as Error).message);
    res.status(500).json({ ok: false, message: '发起删除失败' });
    return;
  }

  pushTo(partnerOf(row.pair_id, me), {
    type: 'album_delete_request',
    requestId: id,
    photoId,
    requesterId: me,
    at,
  });

  const created = db.prepare('SELECT * FROM album_delete_requests WHERE id=?').get(id) as any;
  res.json({ ok: true, request: deleteRequestDto(created), photo: photoDto({ ...row, status: 'pending_delete' }) });
});

/** 同意 / 拒绝：只允许「另一方」操作，发起人不能自批 */
albumRouter.post('/delete-requests/:id/respond', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const requestId = cleanId(req.params.id);
  const approve = req.body?.approve === true;

  const request = db.prepare('SELECT * FROM album_delete_requests WHERE id=?').get(requestId) as any;
  if (!request) {
    res.status(404).json({ ok: false, message: '删除请求不存在' });
    return;
  }
  const pair = activePairOf(me);
  if (!pair || pair.id !== request.pair_id) {
    res.status(404).json({ ok: false, message: '删除请求不存在' });
    return;
  }
  if (request.requester_id === me) {
    res.status(403).json({ ok: false, message: '删除需要对方确认，不能自己批自己' });
    return;
  }
  if (request.status !== 'pending') {
    // 重复确认：并发下第二次请求直接告诉客户端真实结果，不当作错误
    res.status(409).json({
      ok: false, code: 'ALREADY_RESPONDED',
      message: '这条删除请求已经处理过了',
      request: deleteRequestDto(db.prepare('SELECT * FROM album_delete_requests WHERE id=?').get(requestId)),
    });
    return;
  }

  const photo = db.prepare('SELECT * FROM album_photos WHERE id=?').get(request.photo_id) as any;
  const at = nowMs();
  const status = approve ? 'approved' : 'rejected';

  const changed = db.transaction(() => {
    // 条件更新：并发下只有第一个请求会把 pending 改掉，第二个 changes=0
    const upd = db.prepare(`
      UPDATE album_delete_requests SET status=?, responded_at=?, responder_id=?
      WHERE id=? AND status='pending'
    `).run(status, at, me, requestId);
    if (upd.changes === 0) return false;
    if (approve) {
      db.prepare("UPDATE album_photos SET status='deleted', deleted_at=? WHERE id=?")
        .run(at, request.photo_id);
    } else {
      db.prepare("UPDATE album_photos SET status='active' WHERE id=?").run(request.photo_id);
    }
    return true;
  })();

  if (!changed) {
    res.status(409).json({
      ok: false, code: 'ALREADY_RESPONDED',
      message: '这条删除请求已经处理过了',
      request: deleteRequestDto(db.prepare('SELECT * FROM album_delete_requests WHERE id=?').get(requestId)),
    });
    return;
  }

  // 文件删除放在事务外：删文件失败不该把状态回滚成「照片还在」，那会让双方认知错位
  if (approve && photo?.path) {
    const rel = String(photo.path).replace(/^\/uploads\//, '');
    const abs = path.resolve(UPLOAD_DIR, rel);
    if (abs.startsWith(path.resolve(UPLOAD_DIR) + path.sep)) {
      try {
        fs.unlinkSync(abs);
      } catch (e) {
        console.warn('[album] 文件删除失败（记录已置 deleted）:', (e as Error).message);
      }
    }
  }

  const payload = {
    type: 'album_delete_result',
    requestId,
    photoId: request.photo_id,
    result: status,           // approved / rejected
    by: me,
    at,
  };
  pushTo(partnerOf(request.pair_id, me), payload);
  pushTo(me, payload);

  const fresh = db.prepare('SELECT * FROM album_photos WHERE id=?').get(request.photo_id) as any;
  res.json({
    ok: true,
    request: deleteRequestDto(db.prepare('SELECT * FROM album_delete_requests WHERE id=?').get(requestId)),
    photo: fresh ? photoDto(fresh) : null,
  });
});

/** 撤销：只有发起人、且仍是 pending */
albumRouter.post('/delete-requests/:id/cancel', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const requestId = cleanId(req.params.id);
  const request = db.prepare('SELECT * FROM album_delete_requests WHERE id=?').get(requestId) as any;
  if (!request) {
    res.status(404).json({ ok: false, message: '删除请求不存在' });
    return;
  }
  const pair = activePairOf(me);
  if (!pair || pair.id !== request.pair_id) {
    res.status(404).json({ ok: false, message: '删除请求不存在' });
    return;
  }
  if (request.requester_id !== me) {
    res.status(403).json({ ok: false, message: '只有发起人可以撤销' });
    return;
  }

  const at = nowMs();
  const changed = db.transaction(() => {
    const upd = db.prepare(`
      UPDATE album_delete_requests SET status='cancelled', responded_at=?, responder_id=?
      WHERE id=? AND status='pending'
    `).run(at, me, requestId);
    if (upd.changes === 0) return false;
    db.prepare("UPDATE album_photos SET status='active' WHERE id=?").run(request.photo_id);
    return true;
  })();
  if (!changed) {
    res.status(409).json({ ok: false, code: 'ALREADY_RESPONDED', message: '这条删除请求已经处理过了' });
    return;
  }

  const payload = {
    type: 'album_delete_result',
    requestId,
    photoId: request.photo_id,
    result: 'cancelled',
    by: me,
    at,
  };
  pushTo(partnerOf(request.pair_id, me), payload);
  pushTo(me, payload);

  const fresh = db.prepare('SELECT * FROM album_photos WHERE id=?').get(request.photo_id) as any;
  res.json({
    ok: true,
    request: deleteRequestDto(db.prepare('SELECT * FROM album_delete_requests WHERE id=?').get(requestId)),
    photo: fresh ? photoDto(fresh) : null,
  });
});

/** 待我确认的删除请求（客户端启动/重连后拉一次，弥补离线期间错过的推送） */
albumRouter.get('/delete-requests/pending', requireAuth, (req, res) => {
  const me = userIdOf(req);
  const pair = activePairOf(me);
  if (!pair) {
    res.json({ ok: true, requests: [] });
    return;
  }
  const rows = db.prepare(`
    SELECT r.* FROM album_delete_requests r
    WHERE r.pair_id=? AND r.status='pending'
    ORDER BY r.created_at ASC
    LIMIT 50
  `).all(pair.id) as any[];
  res.json({
    ok: true,
    requests: rows.map((r) => ({
      ...deleteRequestDto(r),
      mine: r.requester_id === me,
    })),
  });
});
