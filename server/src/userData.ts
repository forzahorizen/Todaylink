import fs from 'node:fs';
import path from 'node:path';
import { db, UPLOAD_DIR, nowMs } from './db';
import { decField } from './crypto';

const UPLOAD_REF_RE = /\/uploads\/([A-Za-z0-9_\-/]+\.(?:jpg|jpeg|png|webp|gif|m4a|wav|mp3|aac|amr))/gi;

/** 从明文文本里找出所有 /uploads/ 文件引用，返回相对 UPLOAD_DIR 的路径（如 album/x.jpg） */
export function collectUploadRefs(texts: Iterable<string>): Set<string> {
  const out = new Set<string>();
  for (const text of texts) {
    if (!text) continue;
    UPLOAD_REF_RE.lastIndex = 0;
    let m: RegExpExecArray | null;
    while ((m = UPLOAD_REF_RE.exec(text)) !== null) out.add(m[1]);
  }
  return out;
}

/** 解析并删除一个相对 UPLOAD_DIR 的文件，绝不越出上传目录 */
export function deleteUploadRel(rel: string): boolean {
  const abs = path.resolve(UPLOAD_DIR, rel);
  const root = path.resolve(UPLOAD_DIR) + path.sep;
  if (!abs.startsWith(root)) return false;
  try {
    fs.unlinkSync(abs);
    return true;
  } catch {
    return false;
  }
}

/** 当前数据库里仍被消息 / 相册引用的上传文件（相对 UPLOAD_DIR） */
export function referencedUploadFiles(): Set<string> {
  const refs = new Set<string>();
  const messages = db.prepare('SELECT body, quote_body FROM messages').all() as any[];
  for (const r of messages) {
    for (const ref of collectUploadRefs([decField(r.body), decField(r.quote_body)])) refs.add(ref);
  }
  const album = db.prepare('SELECT path FROM album_photos').all() as any[];
  for (const r of album) {
    const p = String(r.path || '');
    const m = /^\/uploads\/(.+)$/.exec(p);
    if (m) refs.add(m[1]);
  }
  return refs;
}

/** 删除一批文件，但保留仍被其它消息 / 相册记录引用的文件 */
export function deleteUnreferencedFiles(candidates: Iterable<string>): number {
  const refs = referencedUploadFiles();
  let removed = 0;
  for (const rel of new Set(candidates)) {
    if (refs.has(rel)) continue;
    if (deleteUploadRel(rel)) removed += 1;
  }
  return removed;
}

/** 清空某个用户相关的聊天消息与仅被这些消息引用的文件 */
export function clearUserMessages(uid: string): { removed: number; filesRemoved: number } {
  const rows = db.prepare('SELECT body, quote_body FROM messages WHERE from_user=? OR to_user=?')
    .all(uid, uid) as any[];
  const refs = collectUploadRefs(rows.flatMap((r) => [decField(r.body), decField(r.quote_body)]));
  const info = db.prepare('DELETE FROM messages WHERE from_user=? OR to_user=?').run(uid, uid);
  return { removed: Number(info.changes) || 0, filesRemoved: deleteUnreferencedFiles(refs) };
}

/** 清掉没有消息 / 相册记录引用的上传文件；至少保留 minAgeMs 内的新文件（避免删掉刚上传未发送的图） */
export function cleanupOrphanUploads(minAgeMs = 24 * 60 * 60 * 1000): number {
  const refs = referencedUploadFiles();
  const cutoff = Date.now() - minAgeMs;
  let removed = 0;
  const scan = (dir: string, prefix = '') => {
    let entries: fs.Dirent[];
    try {
      entries = fs.readdirSync(dir, { withFileTypes: true });
    } catch {
      return;
    }
    for (const ent of entries) {
      const abs = path.join(dir, ent.name);
      const rel = prefix ? `${prefix}/${ent.name}` : ent.name;
      if (ent.isDirectory()) {
        scan(abs, rel);
        continue;
      }
      if (!ent.isFile() || refs.has(rel)) continue;
      try {
        if (fs.statSync(abs).mtimeMs > cutoff) continue;
        fs.unlinkSync(abs);
        removed += 1;
      } catch {
        /* 并发删除 / 权限问题：下次清理再试 */
      }
    }
  };
  scan(UPLOAD_DIR);
  return removed;
}

/** 注销后的 users 行留作墓碑，但不能留任何个人数据 */
export function anonymizeDeletedUser(uid: string, reason: string): void {
  const keep = new Set(['id', 'created_at', 'status', 'status_reason', 'status_at',
    'chat_retention', 'status_expires_at']);
  const cols = (db.prepare('PRAGMA table_info(users)').all() as any[])
    .map((c) => String(c.name))
    .filter((c) => !keep.has(c));
  const sets: string[] = [];
  const vals: any[] = [];
  for (const c of cols) {
    if (c === 'account') {
      sets.push('account=?');
      vals.push(`deleted_${uid}`);
    } else {
      sets.push(`${c}=''`);
    }
  }
  sets.push("status='deleted'", 'status_reason=?', 'status_at=?');
  vals.push(reason, nowMs(), uid);
  db.prepare(`UPDATE users SET ${sets.join(', ')} WHERE id=?`).run(...vals);
}

export interface PurgeResult {
  devicesRemoved: number;
  pairsRemoved: number;
  filesRemoved: number;
}

/**
 * 彻底清除一个 App 账号的关联数据与磁盘文件。
 * 调用方负责关闭 WebSocket / 清理在线状态；这里只处理数据库与文件。
 */
export function purgeUserData(uid: string, reason: string): PurgeResult {
  const user = db.prepare('SELECT id, account FROM users WHERE id=?').get(uid) as any;
  if (!user) return { devicesRemoved: 0, pairsRemoved: 0, filesRemoved: 0 };
  const account = String(user.account || '');
  const deviceCount = Number((db.prepare('SELECT COUNT(*) c FROM device_sessions WHERE user_id=?').get(uid) as any).c) || 0;
  const pairIds = (db.prepare('SELECT id FROM pairs WHERE guardian_id=? OR ward_id=?').all(uid, uid) as any[])
    .map((p) => String(p.id));
  const pairMarks = pairIds.map(() => '?').join(',');

  const fileCandidates = new Set<string>();
  const collect = (sql: string, params: any[]) => {
    for (const r of db.prepare(sql).all(...params) as any[]) {
      for (const ref of collectUploadRefs([decField(r.body), decField(r.quote_body)])) fileCandidates.add(ref);
    }
  };
  for (const pid of pairIds) {
    collect('SELECT body, quote_body FROM messages WHERE pair_id=?', [pid]);
    const photoRows = db.prepare('SELECT path FROM album_photos WHERE pair_id=?').all(pid) as any[];
    for (const r of photoRows) {
      const m = /^\/uploads\/(.+)$/.exec(String(r.path || ''));
      if (m) fileCandidates.add(m[1]);
    }
  }
  collect('SELECT body, quote_body FROM messages WHERE from_user=? OR to_user=?', [uid, uid]);
  const userPhotos = db.prepare('SELECT path FROM album_photos WHERE uploader_id=?').all(uid) as any[];
  for (const r of userPhotos) {
    const m = /^\/uploads\/(.+)$/.exec(String(r.path || ''));
    if (m) fileCandidates.add(m[1]);
  }

  const tx = db.transaction(() => {
    if (pairIds.length) {
      const marks = pairMarks;
      db.prepare(`DELETE FROM album_views WHERE pair_id IN (${marks})`).run(...pairIds);
      db.prepare(`DELETE FROM album_records WHERE pair_id IN (${marks})`).run(...pairIds);
      db.prepare(`DELETE FROM album_delete_requests WHERE pair_id IN (${marks})`).run(...pairIds);
      db.prepare(`DELETE FROM album_photos WHERE pair_id IN (${marks})`).run(...pairIds);
      db.prepare(`DELETE FROM messages WHERE pair_id IN (${marks})`).run(...pairIds);
      db.prepare(`DELETE FROM consents WHERE pair_id IN (${marks})`).run(...pairIds);
      db.prepare(`DELETE FROM location_push_daily WHERE partner_id IN (${marks})`).run(...pairIds);
    }
    db.prepare('DELETE FROM messages WHERE from_user=? OR to_user=?').run(uid, uid);
    db.prepare('DELETE FROM album_views WHERE viewer_id=?').run(uid);
    db.prepare('DELETE FROM album_records WHERE author_id=?').run(uid);
    db.prepare('DELETE FROM album_delete_requests WHERE requester_id=? OR responder_id=?').run(uid, uid);
    db.prepare('DELETE FROM album_photos WHERE uploader_id=?').run(uid);
    for (const t of ['location_points', 'trips', 'stays', 'stay_events', 'device_status',
      'device_events', 'app_usage_daily', 'unlock_daily', 'call_stats_daily',
      'usage_device_daily', 'unlock_device_daily', 'movement_daily', 'device_display_locations',
      'device_sessions', 'device_requests', 'memos', 'upload_health', 'upload_health_events',
      'location_push_daily', 'runtime_health_hourly', 'runtime_health_devices']) {
      try { db.prepare(`DELETE FROM ${t} WHERE user_id=?`).run(uid); } catch { /* 表可能不存在 */ }
    }
    try { db.prepare('DELETE FROM sms_codes WHERE phone=?').run(account); } catch { /* 表可能不存在 */ }
    db.prepare('DELETE FROM pair_codes WHERE guardian_id=?').run(uid);
    db.prepare('DELETE FROM consents WHERE user_id=?').run(uid);
    db.prepare('DELETE FROM pairs WHERE guardian_id=? OR ward_id=?').run(uid, uid);
    anonymizeDeletedUser(uid, reason);
  });
  tx();

  const filesRemoved = deleteUnreferencedFiles(fileCandidates);
  return { devicesRemoved: deviceCount, pairsRemoved: pairIds.length, filesRemoved };
}
