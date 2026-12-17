#!/usr/bin/env node
// SPDX-License-Identifier: AGPL-3.0-only
/**
 * TodayLink 推送台 · 上传服务
 *
 * 只监听 127.0.0.1，由 nginx 做客户端证书校验后反代进来。
 * 认证不靠 cookie：nginx 注入 X-Client-Verify / X-Client-Fingerprint / X-Client-Cert，
 * 这里再对指纹白名单做一次校验，双重保险。有证书 PEM 时优先用 SHA-256 指纹，
 * 老客户端/未更新 nginx 时回退 SHA-1。
 *
 * 上传体是原始 APK（application/octet-stream），不走 multipart：
 * 少一个解析库，50MB 的包直接流式落盘，内存占用只有几十 KB。
 */
import http from 'node:http';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import crypto from 'node:crypto';
import tls from 'node:tls';
import { pipeline } from 'node:stream/promises';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { Transform } from 'node:stream';
import { createRequire } from 'node:module';
import { DatabaseSync } from 'node:sqlite';
import { verifyApkV2 } from './apkverify.mjs';

const require = createRequire(import.meta.url);
const apkreader = require('adbkit-apkreader');
const execFileAsync = promisify(execFile);

// ---------------- 配置 ----------------
const PORT = Number(process.env.PORT || 18900);
const HOST = process.env.HOST || '127.0.0.1';
const DL_DIR = process.env.DL_DIR || '/var/lib/todaylink/push/dl/android';
const HARMONY_DIR = process.env.HARMONY_DIR || '/var/lib/todaylink/push/dl/harmony';
const PUBLIC_BASE = (process.env.PUBLIC_BASE || 'https://downloads.example.com/dl/android').replace(/\/+$/, '');
const PUBLIC_BASE_HARMONY = (process.env.PUBLIC_BASE_HARMONY || 'https://downloads.example.com/dl/harmony').replace(/\/+$/, '');
const PUBLIC_HOST = process.env.PUBLIC_HOST || 'push.example.com';
const PKG = process.env.PKG || 'com.todaylink.app';
const BUNDLE = process.env.BUNDLE || 'com.todaylink.app';
const MAX_BYTES = Number(process.env.MAX_BYTES || 200 * 1024 * 1024);
const KEEP_APKS = Number(process.env.KEEP_APKS || 6);
const ALLOWED_FILE = process.env.ALLOWED_FILE || '/var/lib/todaylink/push/allowed.json';
const DB_FILE = process.env.DB_FILE || '/var/lib/todaylink/push/data/upload.db';
const LOG_FILE = process.env.LOG_FILE || '/var/lib/todaylink/push/logs/upload.jsonl';
const TMP_DIR = process.env.TMP_DIR || '/var/lib/todaylink/push/tmp';
const PUBLIC_DIR = process.env.PUBLIC_DIR || '/var/lib/todaylink/push/public';
const DEV_MODE = process.env.DEV_MODE === '1';
const WWW_UID = Number(process.env.WWW_UID || 1000);
const WWW_GID = Number(process.env.WWW_GID || 1000);
const LOCK_MIN = Number(process.env.CERT_LOCK_MIN || 30);
// APK 签名证书 SHA-256（release / debug 分开配）。配了以后只接受这个证书签的包，
// 防止把 debug 包或别人签的包传上来——那类包用户下载后装不上。
const APK_SIGNER_SHA256 = String(process.env.APK_SIGNER_SHA256 || '').toLowerCase().replace(/[^0-9a-f]/g, '');
const APK_SIGNER_SHA256_DEBUG = String(process.env.APK_SIGNER_SHA256_DEBUG || '').toLowerCase().replace(/[^0-9a-f]/g, '');
const ALERT_MAIL = {
  host: String(process.env.ALERT_MAIL_HOST || 'smtp.example.com').trim(),
  port: Number(process.env.ALERT_MAIL_PORT || 465),
  user: String(process.env.ALERT_MAIL_USER || '').trim(),
  pass: String(process.env.ALERT_MAIL_PASS || '').trim(),
  to: String(process.env.ALERT_MAIL_TO || process.env.ALERT_MAIL_USER || '').trim(),
};

const VERSION_RE = /^([A-Za-z]{1,8})(\d+)\.(\d+)\.(\d+)\.(\d{8})$/;
/** 鸿蒙 DevEco 默认的 1.0.0 三段式；安卓不接受这种写法。 */
const VERSION_SIMPLE_RE = /^(\d+)\.(\d+)\.(\d+)$/;
const ORIGINS = new Set(
  (process.env.ALLOWED_ORIGINS ||
    `https://${PUBLIC_HOST},http://127.0.0.1:18900,http://localhost:18900`)
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean),
);

for (const d of [DL_DIR, HARMONY_DIR, TMP_DIR, PUBLIC_DIR, path.dirname(DB_FILE), path.dirname(LOG_FILE)]) {
  fs.mkdirSync(d, { recursive: true });
}

// ---------------- 日志 / 数据库 ----------------
const db = new DatabaseSync(DB_FILE);
db.exec(`
  CREATE TABLE IF NOT EXISTS upload_log (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    ts TEXT NOT NULL,
    action TEXT NOT NULL,
    result TEXT NOT NULL,
    cert_cn TEXT,
    cert_fp TEXT,
    ip TEXT,
    file_name TEXT,
    version_name TEXT,
    version_code INTEGER,
    size_bytes INTEGER,
    sha256 TEXT,
    channel TEXT,
    message TEXT
  );
  CREATE INDEX IF NOT EXISTS idx_upload_log_id ON upload_log(id DESC);
  CREATE TABLE IF NOT EXISTS cert_devices (
    cert_fp TEXT PRIMARY KEY,
    cert_cn TEXT,
    device_id TEXT NOT NULL,
    bound_at TEXT NOT NULL,
    last_seen TEXT NOT NULL,
    locked_until INTEGER NOT NULL DEFAULT 0,
    lock_reason TEXT
  );
  CREATE TABLE IF NOT EXISTS security_alerts (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    ts TEXT NOT NULL,
    cert_fp TEXT,
    cert_cn TEXT,
    ip TEXT,
    device_id TEXT,
    bound_device TEXT,
    message TEXT,
    mailed INTEGER NOT NULL DEFAULT 0,
    mail_error TEXT
  );
  CREATE INDEX IF NOT EXISTS idx_security_alerts_id ON security_alerts(id DESC);
`);
// 老库补 platform 列（安卓/鸿蒙）
const logCols = db.prepare('PRAGMA table_info(upload_log)').all().map((c) => c.name);
if (!logCols.includes('platform')) {
  db.exec("ALTER TABLE upload_log ADD COLUMN platform TEXT NOT NULL DEFAULT 'android'");
}

const insertLog = db.prepare(`
  INSERT INTO upload_log
    (ts, action, result, cert_cn, cert_fp, ip, file_name, version_name, version_code, size_bytes, sha256, channel, platform, message)
  VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
`);

function logEvent(e) {
  const row = {
    ts: nowIso(),
    action: e.action || '',
    result: e.result || 'ok',
    cert_cn: e.certCn || '',
    cert_fp: e.certFp || '',
    ip: e.ip || '',
    file_name: e.fileName || '',
    version_name: e.versionName || '',
    version_code: e.versionCode ?? null,
    size_bytes: e.sizeBytes ?? null,
    sha256: e.sha256 || '',
    channel: e.channel || 'release',
    platform: e.platform || 'android',
    message: e.message || '',
  };
  try {
    insertLog.run(
      row.ts, row.action, row.result, row.cert_cn, row.cert_fp, row.ip,
      row.file_name, row.version_name, row.version_code, row.size_bytes,
      row.sha256, row.channel, row.platform, row.message,
    );
  } catch (err) {
    console.error('[tlpush] sqlite log failed:', err.message);
  }
  try {
    fs.appendFileSync(LOG_FILE, JSON.stringify(row) + '\n');
  } catch (err) {
    console.error('[tlpush] file log failed:', err.message);
  }
}

// ---------------- 时间 ----------------
function shanghaiDate(ms = Date.now()) {
  return new Date(ms + 8 * 3600_000);
}
function nowIso() {
  return shanghaiDate().toISOString().replace('Z', '+08:00');
}
function todayYmd() {
  return shanghaiDate().toISOString().slice(0, 10).replace(/-/g, '');
}

// ---------------- 证书白名单 ----------------
let allowedCache = { mtime: -1, map: {} };
function loadAllowed() {
  try {
    const st = fs.statSync(ALLOWED_FILE);
    if (st.mtimeMs !== allowedCache.mtime) {
      const raw = JSON.parse(fs.readFileSync(ALLOWED_FILE, 'utf8'));
      const map = {};
      for (const [fp, name] of Object.entries(raw || {})) {
        map[String(fp).toLowerCase().replace(/:/g, '')] = String(name);
      }
      allowedCache = { mtime: st.mtimeMs, map };
    }
  } catch (err) {
    if (allowedCache.mtime !== -2) {
      console.error('[tlpush] allowed.json 读取失败:', err.message);
      allowedCache = { mtime: -2, map: {} };
    }
  }
  return allowedCache.map;
}

function certSha256Of(req) {
  const raw = String(req.headers['x-client-cert'] || '');
  if (!raw) return '';
  try {
    // nginx 的 $ssl_client_escaped_cert 是 URL-encoded PEM
    const pem = decodeURIComponent(raw);
    if (!pem.includes('BEGIN CERTIFICATE')) return '';
    return new crypto.X509Certificate(pem).fingerprint256.replace(/:/g, '').toLowerCase();
  } catch {
    return '';
  }
}

function authOf(req) {
  if (DEV_MODE && req.headers['x-dev-user']) {
    return { cn: String(req.headers['x-dev-user']), fp: 'dev', dev: true };
  }
  const verify = String(req.headers['x-client-verify'] || '');
  const fp1 = String(req.headers['x-client-fingerprint'] || '').toLowerCase().replace(/:/g, '');
  const dn = String(req.headers['x-client-dn'] || '');
  if (verify !== 'SUCCESS') return null;

  const map = loadAllowed();
  const fp256 = certSha256Of(req);
  if (fp256 && map[fp256]) {
    return { cn: map[fp256], fp: fp256, dn, dev: false };
  }
  // 兼容：qi 的证书 SHA-256 尚未登记 / nginx 还没注入 X-Client-Cert
  if (!fp1) return null;
  const name = map[fp1];
  if (!name) return null;
  return { cn: name, fp: fp1, dn, dev: false };
}

// ---------------- 邮件告警 ----------------
const b64 = (v) => Buffer.from(v, 'utf8').toString('base64');
const mimeWord = (v) => `=?UTF-8?B?${b64(v)}?=`;
const wrap76 = (v) => (v.match(/.{1,76}/g) || []).join('\r\n');

function buildMailMessage(subject, body) {
  const headers = [
    `From: ${mimeWord('TodayLink 推送台')} <${ALERT_MAIL.user}>`,
    `To: ${ALERT_MAIL.to}`,
    `Subject: ${mimeWord(subject)}`,
    `Date: ${new Date().toUTCString()}`,
    `Message-ID: <${Date.now()}.${Math.random().toString(36).slice(2)}@push.example.com>`,
    'MIME-Version: 1.0',
    'Content-Type: text/plain; charset=UTF-8',
    'Content-Transfer-Encoding: base64',
  ];
  const text = headers.join('\r\n') + '\r\n\r\n' + wrap76(b64(body.replace(/\r?\n/g, '\r\n')));
  return text.split('\r\n').map((l) => (l.startsWith('.') ? '.' + l : l)).join('\r\n');
}

function smtpReader(sock) {
  let buf = '';
  const waiters = [];
  sock.setEncoding('utf8');
  sock.on('data', (chunk) => {
    buf += chunk;
    let m;
    while ((m = buf.match(/^([\s\S]*?)\r?\n/))) {
      const line = m[1];
      buf = buf.slice(m[0].length);
      if (/^\d{3} /.test(line)) {
        const w = waiters.shift();
        if (w) w(Number(line.slice(0, 3)));
      }
    }
  });
  return () => new Promise((resolve) => waiters.push(resolve));
}

async function smtpSend(subject, body) {
  if (!ALERT_MAIL.user || !ALERT_MAIL.pass || !ALERT_MAIL.to) {
    return { ok: false, err: 'NOT_CONFIGURED' };
  }
  return new Promise((resolve) => {
    let settled = false;
    const done = (r) => {
      if (settled) return;
      settled = true;
      try { sock.end(); } catch { /* ignore */ }
      resolve(r);
    };
    const sock = tls.connect({
      host: ALERT_MAIL.host,
      port: ALERT_MAIL.port,
      servername: ALERT_MAIL.host,
      rejectUnauthorized: true,
    }, async () => {
      try {
        const next = smtpReader(sock);
        const cmd = async (line, expect) => {
          sock.write(line + '\r\n');
          const code = await next();
          if (code !== expect) throw new Error(`${line.split(' ')[0]}=${code}`);
        };
        if (await next() !== 220) return done({ ok: false, err: 'GREETING' });
        await cmd('EHLO push.example.com', 250);
        await cmd('AUTH LOGIN', 334);
        await cmd(b64(ALERT_MAIL.user), 334);
        await cmd(b64(ALERT_MAIL.pass), 235);
        await cmd(`MAIL FROM:<${ALERT_MAIL.user}>`, 250);
        await cmd(`RCPT TO:<${ALERT_MAIL.to}>`, 250);
        await cmd('DATA', 354);
        sock.write(buildMailMessage(subject, body) + '\r\n.\r\n');
        if (await next() !== 250) throw new Error('DATA');
        sock.write('QUIT\r\n');
        done({ ok: true });
      } catch (err) {
        done({ ok: false, err: err.message });
      }
    });
    sock.on('error', (err) => done({ ok: false, err: err.message }));
    sock.setTimeout(15000, () => done({ ok: false, err: 'TIMEOUT' }));
  });
}

async function sendAlertMail(subject, body) {
  const r = await smtpSend(subject, body);
  if (!r.ok) console.error('[tlpush] alert mail failed:', r.err);
  return r;
}

// ---------------- 设备绑定 / 锁定 ----------------
const getDevice = db.prepare('SELECT * FROM cert_devices WHERE cert_fp=?');
const insertDevice = db.prepare(`
  INSERT INTO cert_devices (cert_fp, cert_cn, device_id, bound_at, last_seen, locked_until, lock_reason)
  VALUES (?,?,?,?,?,0,'')
`);
const touchDevice = db.prepare('UPDATE cert_devices SET last_seen=?, locked_until=0, lock_reason=? WHERE cert_fp=?');
const lockDevice = db.prepare('UPDATE cert_devices SET locked_until=?, lock_reason=? WHERE cert_fp=?');
const insertAlert = db.prepare(`
  INSERT INTO security_alerts (ts, cert_fp, cert_cn, ip, device_id, bound_device, message, mailed, mail_error)
  VALUES (?,?,?,?,?,?,?,?,?)
`);
const updateAlertMail = db.prepare('UPDATE security_alerts SET mailed=?, mail_error=? WHERE id=?');

function deviceIdOf(req, url) {
  const raw = String(req.headers['x-device-id'] || url?.searchParams?.get('dt') || '').trim();
  return /^[A-Za-z0-9_-]{16,128}$/.test(raw) ? raw : '';
}

function recentSecurity(limit = 10) {
  return db.prepare(
    `SELECT id, ts, cert_cn, ip, device_id, bound_device, message, mailed, mail_error
     FROM security_alerts ORDER BY id DESC LIMIT ?`,
  ).all(Math.max(1, Math.min(50, Number(limit) || 10)));
}

function enforceDevice(auth, req, url, res) {
  const deviceId = deviceIdOf(req, url);
  if (!deviceId) {
    fail(res, 400, '设备标识缺失，请刷新页面');
    return false;
  }
  const now = Date.now();
  const row = getDevice.get(auth.fp);
  if (row && Number(row.locked_until) > now) {
    fail(res, 423, '该证书已被锁定，请稍后再试', {
      code: 'CERT_LOCKED',
      lockedUntil: Number(row.locked_until),
      lockReason: row.lock_reason || '',
    });
    return false;
  }
  if (!row) {
    insertDevice.run(auth.fp, auth.cn, deviceId, nowIso(), nowIso());
    logEvent({
      action: 'security', result: 'bind', certCn: auth.cn, certFp: auth.fp,
      ip: clientIp(req), platform: 'push', message: `首次绑定设备 ${deviceId.slice(0, 12)}…`,
    });
    return true;
  }
  if (row.device_id !== deviceId) {
    const until = now + LOCK_MIN * 60_000;
    lockDevice.run(until, 'device_mismatch', auth.fp);
    const msg = `证书在陌生设备上使用，已锁定 ${LOCK_MIN} 分钟`;
    const inserted = insertAlert.run(
      nowIso(), auth.fp, auth.cn, clientIp(req),
      deviceId.slice(0, 16), String(row.device_id).slice(0, 16), msg, 0, '',
    );
    const alertId = Number(inserted.lastInsertRowid);
    logEvent({
      action: 'security', result: 'lock', certCn: auth.cn, certFp: auth.fp,
      ip: clientIp(req), platform: 'push',
      message: `${msg}；新设备 ${deviceId.slice(0, 12)}…，已绑定 ${String(row.device_id).slice(0, 12)}…`,
    });
    const body = [
      'TodayLink 推送台检测到客户端证书在另一台设备上使用，已按规则锁定。',
      '',
      `证书：${auth.cn}`,
      `指纹：${auth.fp}`,
      `来源 IP：${clientIp(req)}`,
      `本次设备：${deviceId.slice(0, 24)}…`,
      `已绑定设备：${String(row.device_id).slice(0, 24)}…`,
      `锁定至：${new Date(until + 8 * 3600_000).toISOString().replace('Z', '+08:00')}`,
      '',
      '如果不是本人操作，说明证书私钥可能已泄露，请立即从 allowed.json 吊销该证书并重新签发。',
    ].join('\n');
    sendAlertMail(`[TodayLink] 证书在陌生设备使用，已锁定 ${LOCK_MIN} 分钟`, body)
      .then((r) => updateAlertMail.run(r.ok ? 1 : 0, r.ok ? '' : String(r.err).slice(0, 120), alertId))
      .catch((e) => updateAlertMail.run(0, String(e.message).slice(0, 120), alertId));
    fail(res, 423, msg, {
      code: 'CERT_LOCKED',
      lockedUntil: until,
      lockReason: 'device_mismatch',
    });
    return false;
  }
  touchDevice.run(nowIso(), '', auth.fp);
  return true;
}

function clientIp(req) {
  const real = String(req.headers['x-real-ip'] || '').trim();
  if (real) return real;
  const xff = String(req.headers['x-forwarded-for'] || '').split(',')[0].trim();
  if (xff) return xff;
  return String(req.socket.remoteAddress || '');
}

// ---------------- CSRF token ----------------
const tokens = new Map(); // token -> { fp, exp }
const TOKEN_TTL = 30 * 60_000;

function issueToken(auth) {
  const token = crypto.randomBytes(24).toString('base64url');
  tokens.set(token, { fp: auth.fp, exp: Date.now() + TOKEN_TTL });
  return token;
}
function checkToken(req, auth) {
  const token = String(req.headers['x-csrf-token'] || '');
  const rec = tokens.get(token);
  if (!rec) return false;
  if (rec.exp < Date.now()) {
    tokens.delete(token);
    return false;
  }
  return rec.fp === auth.fp;
}
function checkOrigin(req) {
  const origin = String(req.headers.origin || '');
  if (!origin) return DEV_MODE; // 浏览器 POST 一定带 Origin；curl 测试请自己加
  return ORIGINS.has(origin);
}

// ---------------- HTTP 工具 ----------------
const SEC_HEADERS = {
  'X-Content-Type-Options': 'nosniff',
  'X-Frame-Options': 'DENY',
  'Referrer-Policy': 'no-referrer',
  'Content-Security-Policy':
    "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'",
  'Cache-Control': 'no-store',
};

function sendJson(res, status, obj) {
  const body = Buffer.from(JSON.stringify(obj));
  res.writeHead(status, {
    ...SEC_HEADERS,
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': body.length,
  });
  res.end(body);
}
function fail(res, status, message, extra = {}) {
  sendJson(res, status, { ok: false, message, ...extra });
}

function readJson(req, limit = 64 * 1024) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let n = 0;
    req.on('data', (c) => {
      n += c.length;
      if (n > limit) {
        reject(new Error('BODY_TOO_LARGE'));
        req.destroy();
        return;
      }
      chunks.push(c);
    });
    req.on('end', () => {
      try {
        resolve(JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}'));
      } catch {
        reject(new Error('BAD_JSON'));
      }
    });
    req.on('error', reject);
  });
}

// ---------------- 版本 / 平台 ----------------
function platformOf(value) {
  return String(value || '').toLowerCase() === 'harmony' ? 'harmony' : 'android';
}
function dlDirOf(platform) {
  return platform === 'harmony' ? HARMONY_DIR : DL_DIR;
}
function publicBaseOf(platform) {
  return platform === 'harmony' ? PUBLIC_BASE_HARMONY : PUBLIC_BASE;
}
function manifestFileOf(platform, channel) {
  const dir = dlDirOf(platform);
  if (platform === 'harmony') return path.join(dir, 'latest-harmony.json');
  return path.join(dir, channel === 'debug' ? 'latest-debug.json' : 'latest.json');
}
function readManifest(platform = 'android', channel = 'release') {
  try {
    return JSON.parse(fs.readFileSync(manifestFileOf(platform, channel), 'utf8'));
  } catch {
    return null;
  }
}

/**
 * 版本名规则：
 *   安卓：五段式（前缀+主.副.修订.日期），日期段必须是真实存在的 YYYYMMDD；
 *   鸿蒙：也推荐五段式，但 DevEco 的默认值与既有文档是 1.0.0 三段式，
 *         硬拒会把正常的 HAP 挡在门外 —— 三段式放行，发布时给一条提醒。
 * 两端升级判定都只看 versionCode，versionName 只影响展示与排查。
 */
function validateVersionName(name, platform = 'android') {
  const text = String(name || '');
  const m = VERSION_RE.exec(text);
  if (m) {
    const [, prefix, major, minor, patch, date] = m;
    const y = Number(date.slice(0, 4));
    const mo = Number(date.slice(4, 6));
    const d = Number(date.slice(6, 8));
    const dt = new Date(Date.UTC(y, mo - 1, d));
    if (dt.getUTCFullYear() !== y || dt.getUTCMonth() !== mo - 1 || dt.getUTCDate() !== d) {
      return { ok: false, message: '日期段不是有效的 YYYYMMDD' };
    }
    return {
      ok: true,
      style: 'five',
      parts: { prefix, major: Number(major), minor: Number(minor), patch: Number(patch), date },
    };
  }
  if (platform === 'harmony') {
    const s = VERSION_SIMPLE_RE.exec(text);
    if (s) {
      return {
        ok: true,
        style: 'three',
        parts: { prefix: '', major: Number(s[1]), minor: Number(s[2]), patch: Number(s[3]), date: '' },
      };
    }
    return {
      ok: false,
      message: '版本名不合法：鸿蒙可写 DevEco 的三段式 1.0.0，或推送台五段式 v1.5.1.20261123（前缀只能是字母）',
    };
  }
  return {
    ok: false,
    message: '版本名必须是「前缀+主.副.修订.日期」，例如 v1.5.1.20261123（前缀只能是字母）',
  };
}

function nextVersion(cur) {
  let prefix = 'v';
  let major = 1;
  let minor = 0;
  let patch = 0;
  const m = VERSION_RE.exec(String(cur?.versionName || ''));
  if (m) {
    prefix = m[1];
    major = Number(m[2]);
    minor = Number(m[3]);
    patch = Number(m[4]) + 1;
  } else {
    const old = /^(\d+)\.(\d+)\.(\d+)$/.exec(String(cur?.versionName || ''));
    if (old) {
      major = Number(old[1]);
      minor = Number(old[2]);
      patch = Number(old[3]) + 1;
    }
  }
  return {
    prefix,
    major,
    minor,
    patch,
    date: todayYmd(),
    versionName: `${prefix}${major}.${minor}.${patch}.${todayYmd()}`,
    versionCode: Number(cur?.versionCode || 0) + 1,
  };
}

function buildCommand(next) {
  return [
    'cd android-app',
    './gradlew assembleRelease -PVERSION_CODE=' + next.versionCode + ' -PVERSION_NAME=' + next.versionName,
  ].join('\n');
}

function recentLogs(limit = 50, platform = '') {
  const n = Math.max(1, Math.min(200, Number(limit) || 50));
  if (platform) {
    return db.prepare(
      `SELECT id, ts, action, result, cert_cn, ip, file_name, version_name,
              version_code, size_bytes, sha256, channel, platform, message
       FROM upload_log WHERE platform=? ORDER BY id DESC LIMIT ?`,
    ).all(platform, n);
  }
  return db.prepare(
    `SELECT id, ts, action, result, cert_cn, ip, file_name, version_name,
            version_code, size_bytes, sha256, channel, platform, message
     FROM upload_log ORDER BY id DESC LIMIT ?`,
  ).all(n);
}

// ---------------- 安装包 ----------------
async function readApk(file) {
  const reader = await apkreader.open(file);
  const m = await reader.readManifest();
  return {
    package: String(m.package || ''),
    versionCode: Number(m.versionCode || 0),
    versionName: String(m.versionName || ''),
    minSdk: Number(m.usesSdk?.minSdkVersion || 0),
  };
}

/* ---------- APK 签名证书（只比对身份，不做签名验证） ----------
 *
 * 目的：挡住「debug 包 / 别人签的包被传上来」——那种包用户下载后装不上，
 * 是真实发生过的运维事故。不是防逆向：证书是公开的，攻击者若拿到上传权限
 * 仍可能拼一个带同样证书但不能安装的包；真正的完整性由客户端 sha256 与
 * Android 安装器的签名校验兜底。
 *
 * 只解析 APK Signature Scheme v2 块（AGP 默认 v2+v3，v2 一定在）。
 * 不解压、不读 46MB 之外的任何内容。
 */
function readLen(buf, pos) {
  if (pos + 4 > buf.length) throw new Error('bad length');
  const len = buf.readUInt32LE(pos);
  const start = pos + 4;
  if (start + len > buf.length) throw new Error('bad length');
  return [buf.subarray(start, start + len), start + len];
}

/** v2 块：signers → signer → signedData → certificates → 第一张证书 */
/**
 * 读 APK 签名证书：先做完整 v2 验签 + 内容摘要，再返回证书 SHA-256。
 * 不是 v2 包、签名对不上内容、或签名者公钥与证书不符，都返回空串（上传会被拒绝）。
 */
async function readApkSignerSha256(file) {
  try {
    return await verifyApkV2(file);
  } catch (err) {
    console.warn('[tlpush] APK v2 校验失败:', err.message);
    return '';
  }
}

/**
 * HAP 是 zip；module.json / pack.info 里带 app 段。unzip -p 只解这两个小文件。
 *
 * 不同 DevEco 版本字段位置不一样，三种都要认：
 *   module.json → app.versionCode / app.versionName / app.minAPIVersion
 *   pack.info   → summary.app.version.code / summary.app.version.name
 *   pack.info   → summary.app.apiVersion.compatible
 * 之前只读 app.versionCode，遇到只带 pack.info 的包会解析成 0，被当成「无效 HAP」。
 */
async function readHap(file) {
  const pick = async (name) => {
    try {
      const { stdout } = await execFileAsync('unzip', ['-p', file, name], { maxBuffer: 4 * 1024 * 1024 });
      return JSON.parse(stdout);
    } catch {
      return null;
    }
  };
  const moduleJson = await pick('module.json');
  const packInfo = await pick('pack.info');
  const app = moduleJson?.app || packInfo?.summary?.app || {};
  const version = app.version || {};
  const apiVersion = app.apiVersion || {};
  const versionCode = Number(app.versionCode ?? version.code ?? 0);
  const versionName = String(app.versionName ?? version.name ?? '');
  const minApi = Number(app.minAPIVersion ?? app.minApiVersion ?? apiVersion.compatible ?? 0);
  return {
    package: String(app.bundleName || ''),
    bundleName: String(app.bundleName || ''),
    versionCode,
    versionName,
    minSdk: minApi,
    minApiVersion: minApi,
  };
}

async function readPackage(platform, file) {
  return platform === 'harmony' ? readHap(file) : readApk(file);
}

async function sha256File(file) {
  const h = crypto.createHash('sha256');
  await pipeline(fs.createReadStream(file), new Transform({
    transform(chunk, _enc, cb) {
      h.update(chunk);
      cb();
    },
  }));
  return h.digest('hex');
}

function chownWWW(file) {
  try {
    if (typeof process.getuid === 'function' && process.getuid() === 0) {
      fs.chownSync(file, WWW_UID, WWW_GID);
    }
  } catch (err) {
    console.error('[tlpush] chown failed:', err.message);
  }
}

// ---------------- 待发布记录 ----------------
const pending = new Map(); // id -> { tmp, sha256, sizeBytes, apk, channel, fp, createdAt, fileName }
const PENDING_TTL = 2 * 3600_000;

function cleanPending() {
  const now = Date.now();
  for (const [id, rec] of pending) {
    if (now - rec.createdAt > PENDING_TTL) {
      pending.delete(id);
      fsp.unlink(rec.tmp).catch(() => {});
    }
  }
}

// ---------------- 上传 ----------------
async function handleUpload(req, res, auth, url) {
  if (!checkOrigin(req)) return fail(res, 403, '来源不被允许');
  if (!checkToken(req, auth)) return fail(res, 403, '会话已失效，请刷新页面');

  const platform = platformOf(url.searchParams.get('platform'));
  const channel = url.searchParams.get('channel') === 'debug' ? 'debug' : 'release';
  const ext = platform === 'harmony' ? '.hap' : '.apk';
  const label = platform === 'harmony' ? 'HAP' : 'APK';
  const rawName = decodeURIComponent(String(req.headers['x-file-name'] || `upload${ext}`));
  if (!rawName.toLowerCase().endsWith(ext) || /[\\/]/.test(rawName)) {
    return fail(res, 400, `只接受 ${ext} 文件`);
  }
  const declared = Number(req.headers['content-length'] || 0);
  if (!declared || declared > MAX_BYTES) {
    return fail(res, 413, `文件为空或超过上限（${Math.round(MAX_BYTES / 1024 / 1024)} MB）`);
  }

  const id = crypto.randomUUID();
  const tmp = path.join(TMP_DIR, `${id}${ext}`);
  const hash = crypto.createHash('sha256');
  let bytes = 0;

  try {
    await pipeline(
      req,
      new Transform({
        transform(chunk, _enc, cb) {
          bytes += chunk.length;
          if (bytes > MAX_BYTES) return cb(new Error('TOO_LARGE'));
          hash.update(chunk);
          cb(null, chunk);
        },
      }),
      fs.createWriteStream(tmp, { mode: 0o600 }),
    );
  } catch (err) {
    await fsp.unlink(tmp).catch(() => {});
    if (err.message === 'TOO_LARGE') return fail(res, 413, '文件超过上限');
    console.error('[tlpush] upload stream failed:', err.message);
    return fail(res, 400, '上传中断');
  }

  let info;
  try {
    info = await readPackage(platform, tmp);
  } catch {
    await fsp.unlink(tmp).catch(() => {});
    logEvent({
      action: 'upload', result: 'reject', certCn: auth.cn, certFp: auth.fp,
      ip: clientIp(req), fileName: rawName, sizeBytes: bytes,
      sha256: hash.digest('hex'), channel, platform, message: `不是有效的 ${label}`,
    });
    return fail(res, 400, `这个文件不是有效的 ${label}（解析版本信息失败）`);
  }

  const digest = hash.digest('hex');
  const cur = readManifest(platform, channel) || { versionCode: 0, versionName: '' };
  const next = nextVersion(cur);
  const problems = [];
  const warnings = [];
  const expectedPkg = platform === 'harmony' ? BUNDLE : PKG;

  let apkSigner = '';
  if (platform === 'android') {
    const pinned = channel === 'debug' ? APK_SIGNER_SHA256_DEBUG : APK_SIGNER_SHA256;
    // 无论是否配置 pin，都先做 v2 验签；生产未配置 pin 直接拒绝，避免静默放行
    apkSigner = await readApkSignerSha256(tmp);
    if (!pinned) {
      problems.push('服务端未配置 APK 签名证书（APK_SIGNER_SHA256 / _DEBUG），按策略拒绝上传');
    } else if (!apkSigner) {
      problems.push('APK v2 签名或内容摘要校验失败，拒绝上传（可能被篡改或不是 v2 签名包）');
    } else if (apkSigner !== pinned) {
      problems.push(
        `APK 签名证书不匹配：包内 ${apkSigner.slice(0, 16)}…，期望 ${pinned.slice(0, 16)}…；`
        + '这个包不是正式 keystore 签的，用户下载后装不上',
      );
    }
  }

  if (info.package !== expectedPkg) {
    problems.push(`${platform === 'harmony' ? 'bundleName' : '包名'}是 ${info.package || '(空)'}，期望 ${expectedPkg}`);
  }
  const v = validateVersionName(info.versionName, platform);
  if (!v.ok) problems.push(v.message);
  if (info.versionCode <= Number(cur.versionCode || 0)) {
    problems.push(`versionCode ${info.versionCode} 不大于线上 ${cur.versionCode}，客户端不会认为有更新`);
  } else if (info.versionCode !== next.versionCode) {
    warnings.push(`versionCode 是 ${info.versionCode}，按自增应为 ${next.versionCode}（跳号不阻止发布）`);
  }
  if (v.ok && info.versionName !== next.versionName) {
    if (platform === 'harmony' && v.style === 'three') {
      warnings.push(`版本名是 ${info.versionName}，三段式可以用；推送台推荐五段式（如 ${next.versionName}），便于和安卓对齐`);
    } else {
      warnings.push(`版本名是 ${info.versionName}，建议的下一个是 ${next.versionName}`);
    }
  }
  if (v.ok && v.style === 'five' && v.parts.date !== todayYmd()) {
    warnings.push(`日期段 ${v.parts.date} 不是今天 ${todayYmd()}`);
  }

  if (problems.length) {
    await fsp.unlink(tmp).catch(() => {});
    logEvent({
      action: 'upload', result: 'reject', certCn: auth.cn, certFp: auth.fp,
      ip: clientIp(req), fileName: rawName, versionName: info.versionName,
      versionCode: info.versionCode, sizeBytes: bytes, sha256: digest, channel, platform,
      message: problems.join('；'),
    });
    return fail(res, 409, `${label} 校验不通过`, { problems, apk: info, info, current: cur, next, platform });
  }

  pending.set(id, {
    tmp, sha256: digest, sizeBytes: bytes, info, platform, channel, fp: auth.fp,
    createdAt: Date.now(), fileName: rawName,
  });

  logEvent({
    action: 'upload', result: 'ok', certCn: auth.cn, certFp: auth.fp,
    ip: clientIp(req), fileName: rawName, versionName: info.versionName,
    versionCode: info.versionCode, sizeBytes: bytes, sha256: digest, channel, platform,
    message: warnings.length ? warnings.join('；') : (apkSigner ? `校验通过；签名证书 ${apkSigner.slice(0, 12)}…` : '校验通过'),
  });

  return sendJson(res, 200, {
    ok: true,
    uploadId: id,
    platform,
    fileName: rawName,
    sizeBytes: bytes,
    sha256: digest,
    signer: apkSigner,
    apk: info,
    info,
    current: cur,
    next,
    warnings,
  });
}

// ---------------- 发布 ----------------
async function handlePublish(req, res, auth) {
  if (!checkOrigin(req)) return fail(res, 403, '来源不被允许');
  if (!checkToken(req, auth)) return fail(res, 403, '会话已失效，请刷新页面');

  let body;
  try {
    body = await readJson(req);
  } catch (err) {
    return fail(res, err.message === 'BODY_TOO_LARGE' ? 413 : 400, '请求体不合法');
  }

  const rec = pending.get(String(body.uploadId || ''));
  if (!rec) return fail(res, 404, '上传记录已过期，请重新上传');
  if (rec.fp !== auth.fp) return fail(res, 403, '这条上传记录不属于当前证书');

  const { platform, channel, info } = rec;
  const cur = readManifest(platform, channel) || { versionCode: 0, versionName: '' };
  if (Number(cur.versionCode || 0) >= info.versionCode) {
    return fail(res, 409, `线上已经是 ${cur.versionName}(${cur.versionCode})，这个包版本没有更高`);
  }

  let changelog = Array.isArray(body.changelog)
    ? body.changelog.map((x) => String(x).trim()).filter(Boolean).slice(0, 10)
    : [];
  changelog = changelog.map((x) => x.slice(0, 200));
  if (!changelog.length) return fail(res, 400, '至少写一条更新说明');

  const suffix = channel === 'debug' ? '-debug' : '';
  const fileName = platform === 'harmony'
    ? `todaylink-${info.versionName}-harmony.hap`
    : `todaylink-${info.versionName}${suffix}.apk`;
  const dir = dlDirOf(platform);
  const target = path.join(dir, fileName);
  const tmpTarget = path.join(dir, `.${fileName}.tmp`);

  try {
    let existingHash = '';
    try {
      existingHash = await sha256File(target);
    } catch {
      existingHash = '';
    }
    if (existingHash && existingHash !== rec.sha256 && !body.overwrite) {
      return fail(res, 409, '同名安装包已存在且内容不同，确认要覆盖请勾选「允许覆盖」');
    }
    if (existingHash === rec.sha256) {
      await fsp.unlink(rec.tmp).catch(() => {});
    } else {
      await fsp.copyFile(rec.tmp, tmpTarget);
      await fsp.rename(tmpTarget, target);
      await fsp.unlink(rec.tmp).catch(() => {});
    }
    await fsp.chmod(target, 0o644);
    chownWWW(target);
  } catch (err) {
    console.error('[tlpush] publish copy failed:', err.message);
    return fail(res, 500, '写入安装包失败');
  }

  const url = `${publicBaseOf(platform)}/${fileName}`;
  const manifest = platform === 'harmony'
    ? {
      ok: true,
      platform: 'harmony',
      channel,
      bundleName: info.bundleName,
      versionName: info.versionName,
      versionCode: info.versionCode,
      minApiVersion: info.minApiVersion,
      pkgUrl: url,
      sizeBytes: rec.sizeBytes,
      sha256: rec.sha256,
      changelog,
      force: false,
      publishedAt: nowIso(),
    }
    : {
      ok: true,
      platform: 'android',
      channel,
      package: info.package,
      versionName: info.versionName,
      versionCode: info.versionCode,
      minSdk: info.minSdk,
      apkUrl: url,
      sizeBytes: rec.sizeBytes,
      sha256: rec.sha256,
      changelog,
      force: false,
      publishedAt: nowIso(),
    };

  const manifestFile = manifestFileOf(platform, channel);
  const tmpManifest = `${manifestFile}.tmp`;
  try {
    await fsp.writeFile(tmpManifest, JSON.stringify(manifest, null, 2) + '\n', { mode: 0o644 });
    await fsp.rename(tmpManifest, manifestFile);
    await fsp.chmod(manifestFile, 0o644);
    chownWWW(manifestFile);
  } catch (err) {
    console.error('[tlpush] manifest write failed:', err.message);
    return fail(res, 500, '写版本清单失败');
  }

  pending.delete(body.uploadId);
  await cleanupOldPackages(platform, channel, fileName);

  logEvent({
    action: 'publish', result: 'ok', certCn: auth.cn, certFp: auth.fp,
    ip: clientIp(req), fileName, versionName: info.versionName,
    versionCode: info.versionCode, sizeBytes: rec.sizeBytes,
    sha256: rec.sha256, channel, platform,
    message: changelog.join(' / ').slice(0, 300),
  });

  return sendJson(res, 200, { ok: true, manifest, url });
}

async function cleanupOldPackages(platform, channel, keepName) {
  try {
    const dir = dlDirOf(platform);
    const re = platform === 'harmony' ? /^todaylink-.*\.hap$/ : /^todaylink-.*\.apk$/;
    const all = await fsp.readdir(dir);
    const list = [];
    for (const name of all) {
      if (!re.test(name)) continue;
      const isDebug = name.endsWith('-debug.apk');
      if (platform === 'android' && (channel === 'debug' ? !isDebug : isDebug)) continue;
      const st = await fsp.stat(path.join(dir, name));
      list.push({ name, mtime: st.mtimeMs });
    }
    list.sort((a, b) => b.mtime - a.mtime);
    const keepCount = platform === 'harmony' ? 3 : KEEP_APKS;
    const keep = new Set([keepName, ...list.slice(0, keepCount).map((x) => x.name)]);
    for (const item of list) {
      if (keep.has(item.name)) continue;
      await fsp.unlink(path.join(dir, item.name)).catch(() => {});
    }
  } catch (err) {
    console.error('[tlpush] cleanup failed:', err.message);
  }
}

// ---------------- 静态页 ----------------
const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
};

async function serveStatic(res, name) {
  const safe = name.replace(/^\/+/, '').replace(/\.\./g, '');
  const file = path.join(PUBLIC_DIR, safe || 'index.html');
  try {
    const buf = await fsp.readFile(file);
    res.writeHead(200, {
      ...SEC_HEADERS,
      'Cache-Control': 'no-cache',
      'Content-Type': MIME[path.extname(file)] || 'application/octet-stream',
      'Content-Length': buf.length,
    });
    res.end(buf);
  } catch {
    fail(res, 404, 'Not Found');
  }
}

async function handleDownload(req, res, auth, url) {
  const platform = platformOf(url.searchParams.get('platform'));
  const file = String(url.searchParams.get('file') || '');
  if (!/^todaylink-[A-Za-z0-9._-]+\.(apk|hap)$/.test(file)) {
    return fail(res, 400, '文件名不合法');
  }
  const dir = dlDirOf(platform);
  const target = path.join(dir, file);
  let st;
  try {
    st = await fsp.stat(target);
  } catch {
    return fail(res, 404, '安装包不存在');
  }
  if (!st.isFile()) return fail(res, 404, '安装包不存在');

  logEvent({
    action: 'download', result: 'ok', certCn: auth.cn, certFp: auth.fp,
    ip: clientIp(req), fileName: file, sizeBytes: st.size, platform,
    message: '页面下载',
  });

  res.writeHead(200, {
    ...SEC_HEADERS,
    'Content-Type': platform === 'harmony' ? 'application/octet-stream' : 'application/vnd.android.package-archive',
    'Content-Length': st.size,
    'Content-Disposition': `attachment; filename="${file}"`,
  });
  fs.createReadStream(target).on('error', () => res.destroy()).pipe(res);
}

// ---------------- 路由 ----------------
const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, 'http://localhost');
  const auth = authOf(req);

  try {
    if (req.method === 'GET' && url.pathname === '/favicon.ico') {
      res.writeHead(204, SEC_HEADERS);
      res.end();
      return;
    }

    if (req.method === 'GET' && url.pathname === '/health') {
      return sendJson(res, 200, {
        ok: true, service: 'tlpush', version: '1.1.1',
        uptimeSec: Math.round(process.uptime()), time: nowIso(),
      });
    }

    if (!auth) return fail(res, 401, '需要客户端证书');

    if (req.method === 'GET' && (url.pathname === '/' || url.pathname === '/index.html')) {
      return serveStatic(res, 'index.html');
    }
    if (req.method === 'GET' && ['/app.js', '/style.css', '/cert-help.html'].includes(url.pathname)) {
      return serveStatic(res, url.pathname);
    }

    if (req.method === 'GET' && url.pathname === '/api/state') {
      if (!enforceDevice(auth, req, url, res)) return;
      const platform = platformOf(url.searchParams.get('platform'));
      const channel = url.searchParams.get('channel') === 'debug' ? 'debug' : 'release';
      const cur = readManifest(platform, channel);
      const next = nextVersion(cur || { versionCode: 0, versionName: '' });
      const bound = getDevice.get(auth.fp);
      return sendJson(res, 200, {
        ok: true,
        identity: { name: auth.cn, fingerprint: auth.fp },
        platform,
        channel,
        current: cur,
        next,
        buildCommand: platform === 'android' ? buildCommand(next) : '',
        token: issueToken(auth),
        tokenTtlSec: TOKEN_TTL / 1000,
        logs: recentLogs(30, platform),
        security: recentSecurity(10),
        device: bound ? { id: String(bound.device_id).slice(0, 12) + '…', boundAt: bound.bound_at } : null,
        limits: { maxBytes: MAX_BYTES, keepApks: KEEP_APKS },
      });
    }

    if (req.method === 'GET' && url.pathname === '/api/logs') {
      if (!enforceDevice(auth, req, url, res)) return;
      const platform = platformOf(url.searchParams.get('platform'));
      return sendJson(res, 200, { ok: true, logs: recentLogs(url.searchParams.get('limit'), platform) });
    }

    if (req.method === 'GET' && url.pathname === '/api/security') {
      if (!enforceDevice(auth, req, url, res)) return;
      return sendJson(res, 200, { ok: true, security: recentSecurity(20) });
    }

    if (req.method === 'GET' && url.pathname === '/api/download') {
      if (!enforceDevice(auth, req, url, res)) return;
      return await handleDownload(req, res, auth, url);
    }

    if (req.method === 'POST' && url.pathname === '/api/upload') {
      if (!enforceDevice(auth, req, url, res)) return;
      return await handleUpload(req, res, auth, url);
    }

    if (req.method === 'POST' && url.pathname === '/api/publish') {
      if (!enforceDevice(auth, req, url, res)) return;
      return await handlePublish(req, res, auth);
    }

    return fail(res, 404, 'Not Found');
  } catch (err) {
    console.error('[tlpush] request failed:', err);
    return fail(res, 500, '服务器内部错误');
  }
});

server.listen(PORT, HOST, () => {
  console.log(`[tlpush] listening on http://${HOST}:${PORT}`);
  console.log(`[tlpush] android=${DL_DIR} harmony=${HARMONY_DIR} dev=${DEV_MODE}`);
});

setInterval(() => {
  cleanPending();
  const now = Date.now();
  for (const [k, v] of tokens) if (v.exp < now) tokens.delete(k);
}, 60_000).unref();

// 启动时清一次超过 2 小时的临时包
(async () => {
  try {
    const now = Date.now();
    for (const name of await fsp.readdir(TMP_DIR)) {
      if (!/\.(apk|hap)$/.test(name)) continue;
      const p = path.join(TMP_DIR, name);
      const st = await fsp.stat(p);
      if (now - st.mtimeMs > PENDING_TTL) await fsp.unlink(p).catch(() => {});
    }
  } catch {
    /* ignore */
  }
})();

function shutdown() {
  console.log('[tlpush] shutting down');
  server.close(() => {
    try { db.close(); } catch { /* ignore */ }
    process.exit(0);
  });
  setTimeout(() => process.exit(0), 3000).unref();
}
process.on('SIGTERM', shutdown);
process.on('SIGINT', shutdown);
