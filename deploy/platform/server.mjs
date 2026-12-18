#!/usr/bin/env node
/**
 * FinalTask / TodayLink 可视化一键部署平台（本地控制台）
 *
 * 仅绑定 127.0.0.1，默认端口 8977。零第三方依赖，Node.js 20/22 直接运行。
 *
 * 功能：
 *  - 环境检测（Node / npm / Docker / JDK / Android SDK / adb）
 *  - 服务端：配置 .env、Docker 容器或直接运行（Node）构建/启动/停止、健康检查、日志
 *  - 安卓端：Debug / Release APK 构建（自动处理 JDK/SDK/local.properties/签名）
 *  - 一键打包：生成 Linux 部署包（Docker 镜像 + 源码 + APK + 一键 install.sh）
 *  - 服务器部署指引：自动生成上传/安装/SSH 隧道命令
 */
// 部署平台统一使用北京时间（任务时间、日志、打包时间等）
process.env.TZ = 'Asia/Shanghai';

import http from 'node:http';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import crypto from 'node:crypto';
import zlib from 'node:zlib';
import { spawn } from 'node:child_process';
import { pipeline } from 'node:stream/promises';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const ROOT = path.resolve(__dirname, '..', '..');
const DEPLOY_DIR = path.join(ROOT, 'deploy');
const PUBLIC_DIR = path.join(__dirname, 'public');
const SERVER_DIR = path.join(ROOT, 'server');
const ADMIN_DIR = path.join(ROOT, 'admin');
const ANDROID_DIR = path.join(ROOT, 'android-app');
const RUNTIME_DIR = path.join(ROOT, '.runtime');
const PLATFORM_RUNTIME = path.join(RUNTIME_DIR, 'deploy-platform');
const LOG_DIR = path.join(RUNTIME_DIR, 'logs');
const DIST_DIR = path.join(RUNTIME_DIR, 'dist');
const DIST_DEPLOY = path.join(ROOT, 'dist-deploy');
const ENV_FILE = path.join(SERVER_DIR, '.env');
const SETTINGS_FILE = path.join(PLATFORM_RUNTIME, 'settings.json');
const PID_FILE = path.join(PLATFORM_RUNTIME, 'server.pid');
const MODE_FILE = path.join(PLATFORM_RUNTIME, 'server-mode.json');
const NPM_MARKER = path.join(PLATFORM_RUNTIME, 'npm-lock.sha256');

const HOST = process.env.DEPLOY_PLATFORM_HOST || '127.0.0.1';
const PORT = Number(process.env.DEPLOY_PLATFORM_PORT || 8977);
const OPEN_BROWSER = !process.argv.includes('--no-open') && process.env.DEPLOY_PLATFORM_NO_OPEN !== '1';
const IS_WIN = process.platform === 'win32';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ---------------------------------------------------------------------------
// 基础工具
// ---------------------------------------------------------------------------
function ensureDir(p) {
  fs.mkdirSync(p, { recursive: true });
}
function exists(p) {
  try {
    fs.accessSync(p);
    return true;
  } catch {
    return false;
  }
}
function readJson(file, fallback = null) {
  try {
    return JSON.parse(fs.readFileSync(file, 'utf8'));
  } catch {
    return fallback;
  }
}
function writeJson(file, data) {
  ensureDir(path.dirname(file));
  fs.writeFileSync(file, JSON.stringify(data, null, 2) + '\n');
}
function readFileSafe(file, fallback = '') {
  try {
    return fs.readFileSync(file, 'utf8');
  } catch {
    return fallback;
  }
}
function sha256File(file) {
  const h = crypto.createHash('sha256');
  const fd = fs.openSync(file, 'r');
  try {
    const buf = Buffer.allocUnsafe(1024 * 1024);
    let n;
    while ((n = fs.readSync(fd, buf, 0, buf.length, null)) > 0) h.update(buf.subarray(0, n));
  } finally {
    fs.closeSync(fd);
  }
  return h.digest('hex');
}
function fmtBytes(n) {
  const v = Number(n || 0);
  if (v >= 1073741824) return (v / 1073741824).toFixed(2) + ' GB';
  if (v >= 1048576) return (v / 1048576).toFixed(1) + ' MB';
  if (v >= 1024) return Math.round(v / 1024) + ' KB';
  return v + ' B';
}
function genToken(bytes = 24) {
  return crypto.randomBytes(bytes).toString('base64url');
}
function genDataKey() {
  return crypto.randomBytes(32).toString('base64');
}
function genTotpSecret() {
  const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';
  const buf = crypto.randomBytes(20);
  let bits = 0;
  let value = 0;
  let out = '';
  for (const b of buf) {
    value = (value << 8) | b;
    bits += 8;
    while (bits >= 5) {
      bits -= 5;
      out += alphabet[(value >>> bits) & 31];
    }
  }
  if (bits > 0) out += alphabet[(value << (5 - bits)) & 31];
  return out;
}
function lanIp() {
  const nets = os.networkInterfaces();
  let fallback = '';
  for (const list of Object.values(nets)) {
    for (const ni of list || []) {
      const family = typeof ni.family === 'string' ? ni.family : ni.family === 4 ? 'IPv4' : '';
      if (family !== 'IPv4' || ni.internal) continue;
      if (/^(192\.168\.|10\.|172\.(1[6-9]|2\d|3[01])\.)/.test(ni.address)) return ni.address;
      if (!fallback) fallback = ni.address;
    }
  }
  return fallback || '127.0.0.1';
}

function readLocalAndroidProps() {
  const out = {};
  const text = readFileSafe(path.join(ANDROID_DIR, 'local.properties'), '');
  for (const line of text.split(/\r?\n/)) {
    const raw = line.trim();
    if (!raw || raw.startsWith('#') || raw.startsWith('!')) continue;
    const eq = raw.indexOf('=');
    if (eq <= 0) continue;
    out[raw.slice(0, eq).trim()] = raw.slice(eq + 1).trim();
  }
  return out;
}
function loadSettings() {
  const s = readJson(SETTINGS_FILE, {}) || {};
  const local = readLocalAndroidProps();
  // 高德 Key 要持久化：以前只在前端输入框里，刷新/重启部署台后就被当成「未填写」而打包成无地图轻量包。
  const amapKey = s.amapKey !== undefined ? String(s.amapKey || '') : String(local.AMAP_KEY || '');
  const amapWebKey = s.amapWebKey !== undefined ? String(s.amapWebKey || '') : String(local.AMAP_WEB_KEY || '');
  const rawMapMode = String(s.mapMode || 'auto').toLowerCase();
  return {
    jdkDir: String(s.jdkDir || ''),
    androidSdkDir: String(s.androidSdkDir || ''),
    gradleUserHome: String(s.gradleUserHome || ''),
    amapKey: amapKey.trim(),
    amapWebKey: amapWebKey.trim(),
    mapMode: ['auto', 'full', 'lite'].includes(rawMapMode) ? rawMapMode : 'auto',
  };
}
function saveSettings(patch) {
  const cur = loadSettings();
  const next = { ...cur };
  for (const k of ['jdkDir', 'androidSdkDir', 'gradleUserHome', 'amapKey', 'amapWebKey', 'mapMode']) {
    if (patch && patch[k] !== undefined) next[k] = String(patch[k] || '').trim();
  }
  if (!['auto', 'full', 'lite'].includes(next.mapMode)) next.mapMode = 'auto';
  writeJson(SETTINGS_FILE, next);
  try {
    fs.chmodSync(SETTINGS_FILE, 0o600);
  } catch { /* Windows */ }
  return next;
}

// ---------------------------------------------------------------------------
// 高德 Key 构建前校验
// ---------------------------------------------------------------------------
const AMAP_KEY_RE = /^[0-9a-fA-F]{32}$/;
const AMAP_PROBE_BASE = 'https://restapi.amap.com/v3/geocode/regeo';

async function probeAmapKey(key, timeoutMs = 8000) {
  const q = new URLSearchParams({
    key,
    location: '116.397428,39.90923',
    radius: '100',
    extensions: 'base',
    output: 'json',
  });
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), timeoutMs);
  try {
    const res = await fetch(`${AMAP_PROBE_BASE}?${q.toString()}`, {
      signal: ctrl.signal,
      headers: { 'User-Agent': 'TodayLink-DeployPlatform/1.0' },
    });
    if (!res.ok) return { reachable: false, reason: `HTTP ${res.status}` };
    const data = await res.json();
    return {
      reachable: true,
      status: String(data?.status ?? ''),
      info: String(data?.info ?? ''),
      infocode: String(data?.infocode ?? ''),
    };
  } catch (err) {
    return {
      reachable: false,
      reason: err?.name === 'AbortError' ? '请求超时' : String(err?.message || err),
    };
  } finally {
    clearTimeout(timer);
  }
}

function classifyAmapKeyProbe(probe, kind) {
  if (!probe.reachable) return { ok: null, reason: probe.reason || '无法联网校验' };
  const wrongPlatform = probe.infocode === '10009' || /PLAT_NOMATCH/i.test(probe.info);
  const invalidKey = probe.infocode === '10001' || /INVALID_USER_KEY/i.test(probe.info);
  if (kind === 'android') {
    if (probe.status === '1') {
      return { ok: false, reason: '这是 Web 服务平台的 Key，不能用于 Android 地图 SDK（AMAP_KEY 应选 Android 平台）' };
    }
    if (wrongPlatform) {
      return { ok: true, reason: 'Android 平台 Key 有效（REST 返回 USERKEY_PLAT_NOMATCH 属预期）' };
    }
    if (invalidKey) return { ok: false, reason: 'Key 无效（INVALID_USER_KEY）' };
  } else {
    if (probe.status === '1') return { ok: true, reason: 'Web 服务 Key 可正常调用' };
    if (wrongPlatform) {
      return { ok: false, reason: '这是 Android 平台的 Key，不能用于 Web 服务逆地理（AMAP_WEB_KEY 应选 Web 服务平台）' };
    }
    if (invalidKey) return { ok: false, reason: 'Key 无效（INVALID_USER_KEY）' };
  }
  return { ok: null, reason: `未能判定 Key 状态：${probe.info || '未知错误'}（${probe.infocode || '?'}）` };
}

async function resolveAndroidMapPlan(job, { requestedMode, amapKey, amapWebKey }) {
  const mode = ['auto', 'full', 'lite'].includes(requestedMode) ? requestedMode : 'auto';
  if (mode === 'lite') {
    pushLog(job, amapKey
      ? '高德地图: 已选择轻量化构建（即使已配置 AMAP_KEY，也不打包地图 SDK / 不申请定位权限）'
      : '高德地图: 已选择轻量化构建 → 无地图轻量包');
    return { mode: 'lite' };
  }
  if (!amapKey) {
    if (mode === 'full') {
      throw new Error('地图构建方式选择了「全量展示」，但没有填写 AMAP_KEY。请填写高德 Android SDK Key，或改选「轻量化」。');
    }
    pushLog(job, '高德地图: 未填写 AMAP_KEY → 自动按无地图轻量包构建（地图代码仍保留，填写 Key 后可重建完整包）');
    return { mode: 'lite' };
  }
  if (!AMAP_KEY_RE.test(amapKey)) {
    const reason = `AMAP_KEY 格式不正确（应为 32 位十六进制，当前长度 ${amapKey.length}）`;
    if (mode === 'full') throw new Error(`无法构建完整地图包：${reason}`);
    pushLog(job, `⚠ 高德地图: ${reason} → 自动按无地图轻量包构建`);
    return { mode: 'lite' };
  }

  pushLog(job, `高德地图: 正在校验 AMAP_KEY（…${amapKey.slice(-6)}）是否可调用…`);
  const androidCheck = classifyAmapKeyProbe(await probeAmapKey(amapKey), 'android');
  if (androidCheck.ok === false) {
    if (mode === 'full') throw new Error(`无法构建完整地图包：${androidCheck.reason}`);
    pushLog(job, `⚠ 高德地图: AMAP_KEY 校验失败（${androidCheck.reason}）→ 自动按无地图轻量包构建`);
    return { mode: 'lite' };
  }
  if (androidCheck.ok === true) {
    pushLog(job, `✓ 高德地图: AMAP_KEY 校验通过（${androidCheck.reason}）→ 构建完整地图包`);
  } else {
    pushLog(job, `⚠ 高德地图: 暂时无法联网校验 AMAP_KEY（${androidCheck.reason}），按已填写 Key 继续构建完整地图包`);
  }

  if (amapWebKey) {
    pushLog(job, `高德逆地理: 正在校验 AMAP_WEB_KEY（…${amapWebKey.slice(-6)}）是否可调用…`);
    const webCheck = classifyAmapKeyProbe(await probeAmapKey(amapWebKey), 'web');
    if (webCheck.ok === true) {
      pushLog(job, `✓ 高德逆地理: AMAP_WEB_KEY 校验通过（${webCheck.reason}）`);
    } else if (webCheck.ok === false) {
      pushLog(job, `⚠ 高德逆地理: AMAP_WEB_KEY 校验失败（${webCheck.reason}）；地图主功能可用，但逆地理地址解析不可用`);
    } else {
      pushLog(job, `⚠ 高德逆地理: 暂时无法联网校验 AMAP_WEB_KEY（${webCheck.reason}），继续构建`);
    }
  } else {
    pushLog(job, '高德逆地理: 未填写 AMAP_WEB_KEY（可选；不填则地址解析不可用）');
  }
  return { mode: 'full' };
}

// ---------------------------------------------------------------------------
// .env 读写
// ---------------------------------------------------------------------------
const ENV_ORDER = [
  'TZ', 'PORT', 'HTTP_BIND_HOST', 'HTTPS_BIND_HOST', 'HTTPS_PORT', 'ADMIN_PORT', 'ADMIN_BIND_HOST',
  'LOOPBACK_ADMIN', 'TRUST_PROXY', 'JWT_SECRET', 'DATA_KEY', 'REQUIRE_DATA_KEY', 'DB_PATH',
  'RETENTION_DAYS', 'ALLOW_REGISTRATION', 'CORS_ORIGIN', 'SMS_ENABLED', 'SMS_API_BASE',
  'SMS_TEMPLATE_CODE', 'SMS_TIMEOUT_MS', 'SMS_VALID_MINUTES',
  'ADMIN_PASSWORD', 'ADMIN_TOTP_SECRET', 'ADMIN_MAIL_ENABLED', 'ADMIN_MAIL_HOST',
  'ADMIN_MAIL_PORT', 'ADMIN_MAIL_USER', 'ADMIN_MAIL_PASS', 'ADMIN_MAIL_TO',
  'INITIAL_USER_PHONE', 'INITIAL_USER_PASSWORD', 'INITIAL_USER_NAME',
];

function parseEnvText(text) {
  const out = {};
  for (const line of String(text || '').split(/\r?\n/)) {
    const raw = line.trim();
    if (!raw || raw.startsWith('#')) continue;
    const eq = raw.indexOf('=');
    if (eq <= 0) continue;
    const key = raw.slice(0, eq).trim();
    if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(key)) continue;
    let val = raw.slice(eq + 1).trim();
    if ((val.startsWith('"') && val.endsWith('"')) || (val.startsWith("'") && val.endsWith("'"))) {
      val = val.slice(1, -1);
    }
    out[key] = val;
  }
  return out;
}
function readEnvFile(file = ENV_FILE) {
  return parseEnvText(readFileSafe(file, ''));
}
function writeEnvFile(values, file = ENV_FILE) {
  const lines = ['# FinalTask 服务端配置（由部署平台维护）。包含密钥，请勿提交到版本库。'];
  const seen = new Set();
  for (const k of ENV_ORDER) {
    if (values[k] !== undefined && values[k] !== null) {
      lines.push(`${k}=${String(values[k]).replace(/[\r\n]/g, '')}`);
      seen.add(k);
    }
  }
  for (const k of Object.keys(values)) {
    if (seen.has(k)) continue;
    if (values[k] === undefined || values[k] === null) continue;
    lines.push(`${k}=${String(values[k]).replace(/[\r\n]/g, '')}`);
  }
  ensureDir(path.dirname(file));
  fs.writeFileSync(file, lines.join('\n') + '\n', { mode: 0o600 });
  try {
    fs.chmodSync(file, 0o600);
  } catch { /* Windows */ }
}

function fillConfigDefaults(values, { generate = true } = {}) {
  const v = { ...(values || {}) };
  const generated = [];
  const fill = (key, val) => {
    if (v[key] === undefined || v[key] === null || v[key] === '') {
      v[key] = val;
      generated.push(key);
    }
  };
  const plain = {
    TZ: 'Asia/Shanghai',
    PORT: '8787',
    HTTP_BIND_HOST: '0.0.0.0',
    HTTPS_BIND_HOST: 'off',
    ADMIN_PORT: 'off',
    LOOPBACK_ADMIN: '1',
    TRUST_PROXY: '0',
    REQUIRE_DATA_KEY: '1',
    DB_PATH: './data/todaylink.db',
    RETENTION_DAYS: '30',
    ALLOW_REGISTRATION: 'true',
    CORS_ORIGIN: '',
    SMS_ENABLED: '0',
    SMS_API_BASE: 'https://push.spug.cc',
    SMS_TEMPLATE_CODE: '',
    SMS_TIMEOUT_MS: '8000',
    SMS_VALID_MINUTES: '10',
    ADMIN_MAIL_ENABLED: '0',
    // 标准格式示例手机号（非真实用户号码）；可在控制台改成任意 1[3-9] 开头的 11 位号码
    INITIAL_USER_PHONE: '13800138000',
  };
  for (const [k, val] of Object.entries(plain)) {
    if (v[k] === undefined || v[k] === null) {
      v[k] = val;
      generated.push(k);
    }
  }
  if (generate) {
    fill('JWT_SECRET', genToken(32));
    fill('DATA_KEY', genDataKey());
    fill('ADMIN_PASSWORD', genToken(24));
    fill('ADMIN_TOTP_SECRET', genTotpSecret());
    fill('INITIAL_USER_PASSWORD', genToken(18));
  }
  return { values: v, generated };
}

function ensureServerConfig() {
  const existing = readEnvFile();
  const hadFile = exists(ENV_FILE);
  const { values, generated } = fillConfigDefaults(existing, { generate: true });
  // 没有文件或补出了关键密钥时落盘
  const secretKeys = ['JWT_SECRET', 'DATA_KEY', 'ADMIN_PASSWORD', 'ADMIN_TOTP_SECRET', 'INITIAL_USER_PASSWORD'];
  if (!hadFile || generated.some((k) => secretKeys.includes(k))) {
    writeEnvFile(values);
  }
  return { values, generated, hadFile };
}

function configForUi() {
  const envExists = exists(ENV_FILE);
  const existing = readEnvFile();
  const { values } = fillConfigDefaults(existing, { generate: false });
  const secretMeta = (key) => {
    const v = String(values[key] || '');
    return { configured: !!v, fingerprint: v ? crypto.createHash('sha256').update(v).digest('hex').slice(0, 8) : '' };
  };
  return {
    envExists,
    port: Number(values.PORT || 8787),
    allowRegistration: String(values.ALLOW_REGISTRATION || '').toLowerCase() === 'true',
    retentionDays: Number(values.RETENTION_DAYS || 30),
    smsEnabled: String(values.SMS_ENABLED || '0') === '1',
    smsTemplateCode: values.SMS_TEMPLATE_CODE || '',
    smsApiBase: values.SMS_API_BASE || 'https://push.spug.cc',
    smsValidMinutes: Number(values.SMS_VALID_MINUTES || 10),
    smsTimeoutMs: Number(values.SMS_TIMEOUT_MS || 8000),
    smsLoginAvailable: String(values.SMS_ENABLED || '0') === '1' && !!String(values.SMS_TEMPLATE_CODE || '').trim(),
    initialUserPhone: values.INITIAL_USER_PHONE || '13800138000',
    dbPath: values.DB_PATH || './data/todaylink.db',
    loopbackAdmin: String(values.LOOPBACK_ADMIN || '1') === '1',
    https: values.TLS_CERT && values.TLS_KEY ? 'enabled' : 'off',
    secrets: {
      adminPassword: secretMeta('ADMIN_PASSWORD'),
      adminTotpSecret: secretMeta('ADMIN_TOTP_SECRET'),
      initialUserPassword: secretMeta('INITIAL_USER_PASSWORD'),
      jwtSecret: secretMeta('JWT_SECRET'),
      dataKey: secretMeta('DATA_KEY'),
    },
  };
}

/** 仅在一次生成/轮换的响应里回传新值，供用户立即保存；常规查询绝不回显 */
function pickOneTimeSecrets(values, envKeys) {
  const fieldOf = {
    ADMIN_PASSWORD: 'adminPassword',
    ADMIN_TOTP_SECRET: 'adminTotpSecret',
    INITIAL_USER_PASSWORD: 'initialUserPassword',
    JWT_SECRET: 'jwtSecret',
    DATA_KEY: 'dataKey',
  };
  const out = {};
  for (const envKey of envKeys) {
    if (fieldOf[envKey] && values[envKey]) out[fieldOf[envKey]] = String(values[envKey]);
  }
  return out;
}

function applyConfigUpdate(body) {
  const cur = readEnvFile();
  const v = { ...cur };
  if (body.port !== undefined) {
    const port = Number(body.port);
    if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error('端口必须是 1–65535 的整数');
    v.PORT = String(port);
  }
  if (body.allowRegistration !== undefined) {
    v.ALLOW_REGISTRATION = body.allowRegistration ? 'true' : 'false';
  }
  if (body.smsEnabled !== undefined) {
    v.SMS_ENABLED = body.smsEnabled ? '1' : '0';
  }
  if (body.smsTemplateCode !== undefined) {
    const code = String(body.smsTemplateCode).trim();
    if (code && !/^[A-Za-z0-9_-]{1,128}$/.test(code)) {
      throw new Error('短信模板编码只能包含字母、数字、- 和 _，最长 128 位');
    }
    v.SMS_TEMPLATE_CODE = code;
  }
  if (body.smsApiBase !== undefined) {
    const base = String(body.smsApiBase).trim().replace(/\/+$/, '');
    if (base && !/^https?:\/\/[^\s/]+(?::\d{1,5})?(?:\/[^\s]*)?$/i.test(base)) {
      throw new Error('短信接口地址需以 http:// 或 https:// 开头');
    }
    v.SMS_API_BASE = base || 'https://push.spug.cc';
  }
  if (body.smsValidMinutes !== undefined) {
    const m = Number(body.smsValidMinutes);
    if (!Number.isInteger(m) || m < 1 || m > 60) throw new Error('短信验证码有效期需为 1–60 的整数（分钟）');
    v.SMS_VALID_MINUTES = String(m);
  }
  if (body.smsTimeoutMs !== undefined) {
    const t = Number(body.smsTimeoutMs);
    if (!Number.isInteger(t) || t < 1000 || t > 30000) throw new Error('短信接口超时需为 1000–30000 的整数（毫秒）');
    v.SMS_TIMEOUT_MS = String(t);
  }
  if (String(v.SMS_ENABLED || '0') === '1' && !String(v.SMS_TEMPLATE_CODE || '').trim()) {
    throw new Error('启用短信验证码登录前请填写短信模板编码');
  }
  if (body.retentionDays !== undefined) {
    const days = Number(body.retentionDays);
    if (!Number.isInteger(days) || days < 1 || days > 3650) throw new Error('数据留存天数必须是 1–3650 的整数');
    v.RETENTION_DAYS = String(days);
  }
  if (body.initialUserPhone !== undefined) {
    const phone = String(body.initialUserPhone).trim();
    if (!/^1[3-9]\d{9}$/.test(phone)) throw new Error('App 初始手机号需为标准 11 位手机号（1[3-9] 开头）');
    v.INITIAL_USER_PHONE = phone;
  }
  if (body.initialUserPassword !== undefined) {
    const pass = String(body.initialUserPassword).trim();
    if (pass) v.INITIAL_USER_PASSWORD = pass;
  }
  const secretFields = [
    ['adminPassword', 'ADMIN_PASSWORD'],
    ['adminTotpSecret', 'ADMIN_TOTP_SECRET'],
    ['jwtSecret', 'JWT_SECRET'],
    ['dataKey', 'DATA_KEY'],
  ];
  for (const [field, key] of secretFields) {
    if (body[field] !== undefined) {
      const val = String(body[field]).trim();
      if (val) v[key] = val;
    }
  }
  const { values, generated } = fillConfigDefaults(v, { generate: true });
  writeEnvFile(values);
  return { values, generated };
}

function regenerateSecrets(scope = 'all') {
  const cur = readEnvFile();
  const v = { ...cur };
  if (scope === 'admin' || scope === 'all') {
    v.ADMIN_PASSWORD = genToken(24);
    v.ADMIN_TOTP_SECRET = genTotpSecret();
  }
  if (scope === 'keys' || scope === 'all') {
    v.JWT_SECRET = genToken(32);
    v.DATA_KEY = genDataKey();
  }
  const { values } = fillConfigDefaults(v, { generate: true });
  writeEnvFile(values);
  return values;
}

// ---------------------------------------------------------------------------
// 进程执行
// ---------------------------------------------------------------------------
function quoteArg(a) {
  const s = String(a);
  if (s === '') return '""';
  if (/^[A-Za-z0-9_./:=@%+,~\-\\]+$/.test(s)) return s;
  return `"${s.replace(/"/g, '\\"')}"`;
}

function execCapture(cmd, args = [], { cwd = ROOT, env, timeout = 8000, shell = false } = {}) {
  return new Promise((resolve) => {
    let stdout = '';
    let stderr = '';
    let settled = false;
    let child;
    const finish = (res) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve(res);
    };
    try {
      child = spawn(cmd, args, { cwd, env: env || process.env, shell, windowsHide: true });
    } catch (e) {
      resolve({ ok: false, code: -1, stdout: '', stderr: String(e.message || e) });
      return;
    }
    const timer = setTimeout(() => {
      try { child.kill(); } catch { /* ignore */ }
      finish({ ok: false, code: -1, stdout, stderr: stderr + '\n[timeout]' });
    }, timeout);
    child.stdout?.on('data', (d) => { stdout += d.toString(); });
    child.stderr?.on('data', (d) => { stderr += d.toString(); });
    child.on('error', (e) => finish({ ok: false, code: -1, stdout, stderr: stderr + String(e.message || e) }));
    child.on('close', (code) => finish({ ok: code === 0, code, stdout, stderr }));
  });
}

// ---------------------------------------------------------------------------
// 环境检测
// ---------------------------------------------------------------------------
function firstVersion(text) {
  const m = /(\d+)\.(\d+)(?:\.(\d+))?/.exec(String(text || ''));
  return m ? `${m[1]}.${m[2]}${m[3] ? '.' + m[3] : ''}` : String(text || '').trim().split(/\s+/)[0];
}
function parseJavaMajor(text) {
  const m = /version\s+"(\d+)(?:\.(\d+))?/.exec(String(text || ''));
  if (!m) return 0;
  const a = Number(m[1]);
  const b = Number(m[2] || 0);
  return a === 1 ? b : a;
}
function listDirs(dir) {
  try {
    return fs.readdirSync(dir, { withFileTypes: true }).filter((d) => d.isDirectory()).map((d) => path.join(dir, d.name));
  } catch {
    return [];
  }
}
function jdkJavaExe(dir) {
  if (!dir) return '';
  for (const name of IS_WIN ? ['java.exe', 'java'] : ['java']) {
    const p = path.join(dir, 'bin', name);
    if (exists(p)) return p;
  }
  return '';
}
function jdkCandidates(settings) {
  const out = [];
  const add = (d) => { if (d && !out.includes(d)) out.push(d); };
  const scanPortable = (base) => {
    add(base);
    for (const d of listDirs(base)) {
      add(d);
      for (const e of listDirs(d)) if (/jdk/i.test(path.basename(e))) add(e);
    }
  };
  add(settings.jdkDir);
  add(process.env.JAVA_HOME);
  scanPortable(path.join(RUNTIME_DIR, 'sdk', 'jdk17'));
  for (const d of listDirs(path.join(RUNTIME_DIR, 'sdk'))) if (/jdk/i.test(path.basename(d))) add(d);
  if (IS_WIN) {
    for (const base of [
      'C:/Program Files/Java',
      'C:/Program Files/Eclipse Adoptium',
      'C:/Program Files/Microsoft',
      'C:/Program Files/Zulu',
      path.join(os.homedir(), '.jdks'),
    ]) {
      for (const d of listDirs(base)) add(d);
    }
  } else {
    for (const base of ['/usr/lib/jvm', '/opt', path.join(os.homedir(), '.jdks')]) {
      for (const d of listDirs(base)) if (/jdk|java|temurin/i.test(path.basename(d))) add(d);
    }
  }
  // PATH 上的 java
  const pathDirs = String(process.env.PATH || '').split(path.delimiter);
  for (const d of pathDirs) {
    const exe = path.join(d, IS_WIN ? 'java.exe' : 'java');
    if (exists(exe)) add(path.dirname(path.dirname(fs.realpathSync(exe))));
  }
  return out;
}

function sdkValid(dir, platformOnly = false) {
  if (!dir) return false;
  if (!exists(path.join(dir, 'platforms', 'android-34', 'android.jar'))) return false;
  if (platformOnly) return true;
  const tools = listDirs(path.join(dir, 'build-tools'));
  const adb = exists(path.join(dir, 'platform-tools', IS_WIN ? 'adb.exe' : 'adb'));
  return adb && tools.some((t) => /^34\./.test(path.basename(t)));
}
function parseLocalSdkDir() {
  const text = readFileSafe(path.join(ANDROID_DIR, 'local.properties'), '');
  const m = /^\s*sdk\.dir\s*=\s*(.+)$/m.exec(text);
  if (!m) return '';
  return m[1].trim().replace(/\\\\/g, '\\').replace(/\\:/g, ':');
}
function sdkCandidates(settings) {
  const out = [];
  const add = (d) => { if (d && !out.includes(d)) out.push(d); };
  add(settings.androidSdkDir);
  add(process.env.ANDROID_HOME);
  add(process.env.ANDROID_SDK_ROOT);
  add(parseLocalSdkDir());
  if (IS_WIN) add(path.join(process.env.LOCALAPPDATA || path.join(os.homedir(), 'AppData', 'Local'), 'Android', 'Sdk'));
  else if (process.platform === 'darwin') add(path.join(os.homedir(), 'Library', 'Android', 'sdk'));
  else add(path.join(os.homedir(), 'Android', 'Sdk'));
  const portableRoot = path.join(RUNTIME_DIR, 'sdk');
  add(path.join(portableRoot, 'android-sdk'));
  for (const d of listDirs(portableRoot)) if (/^android-sdk/.test(path.basename(d))) add(d);
  return out;
}

async function detectJdk(settings) {
  for (const dir of jdkCandidates(settings)) {
    const exe = jdkJavaExe(dir);
    if (!exe) continue;
    const r = await execCapture(exe, ['-version'], { timeout: 4000 });
    const major = parseJavaMajor(r.stdout + '\n' + r.stderr);
    if (major >= 17 && major <= 21) {
      return { ok: true, dir, exe, major, version: `Java ${major}` };
    }
  }
  return { ok: false, dir: settings.jdkDir || '', exe: '', major: 0, version: '' };
}

function detectSdk(settings) {
  const candidates = sdkCandidates(settings);
  const valid = candidates.find((d) => sdkValid(d, false));
  if (valid) {
    const adb = path.join(valid, 'platform-tools', IS_WIN ? 'adb.exe' : 'adb');
    return { ok: true, dir: valid, adb };
  }
  const partial = candidates.find((d) => sdkValid(d, true));
  return { ok: false, dir: partial || settings.androidSdkDir || '', adb: '' };
}

async function detectEnv() {
  const settings = loadSettings();
  const [npmRes, dockerVer, dockerInfo, composeRes, composeLegacy, jdk] = await Promise.all([
    (() => {
      const n = npmInvocation();
      return execCapture(n.cmd, [...n.args, '--version'], { timeout: 5000, shell: n.shell });
    })(),
    execCapture('docker', ['--version'], { timeout: 5000 }),
    execCapture('docker', ['info', '--format', '{{.ServerVersion}}'], { timeout: 5000 }),
    execCapture('docker', ['compose', 'version', '--short'], { timeout: 5000 }),
    execCapture('docker-compose', ['version', '--short'], { timeout: 5000 }),
    detectJdk(settings),
  ]);
  const sdk = detectSdk(settings);
  let compose = null;
  if (composeRes.ok) compose = { cmd: ['docker', 'compose'], version: String(composeRes.stdout || '').trim() };
  else if (composeLegacy.ok) compose = { cmd: ['docker-compose'], version: String(composeLegacy.stdout || '').trim() };

  let adbDevices = [];
  if (sdk.ok && sdk.adb) {
    const r = await execCapture(sdk.adb, ['devices'], { timeout: 4000 });
    adbDevices = String(r.stdout || '')
      .split(/\r?\n/)
      .slice(1)
      .map((l) => l.trim().split(/\s+/))
      .filter((parts) => parts.length >= 2 && parts[1] === 'device')
      .map((parts) => parts[0]);
  }
  const nodeMajor = Number(process.versions.node.split('.')[0]);
  return {
    node: {
      ok: nodeMajor >= 20,
      version: process.version,
      path: process.execPath,
      note: nodeMajor === 22 ? '推荐版本' : nodeMajor === 20 ? '支持' : '建议使用 Node 22 LTS',
    },
    npm: { ok: npmRes.ok, version: npmRes.ok ? String(npmRes.stdout || '').trim() : '' },
    docker: {
      ok: dockerVer.ok,
      installed: dockerVer.ok,
      version: dockerVer.ok ? String(dockerVer.stdout || '').trim().replace(/^Docker version\s+/i, '').split(',')[0] : '',
      running: dockerInfo.ok && Boolean(String(dockerInfo.stdout || '').trim()),
      serverVersion: dockerInfo.ok ? String(dockerInfo.stdout || '').trim() : '',
      compose: Boolean(compose),
      composeVersion: compose?.version || '',
      composeCmd: compose?.cmd || null,
      msg: !dockerVer.ok ? '未安装 Docker' : dockerInfo.ok ? '运行中' : 'Docker 守护进程未运行',
    },
    jdk: { ...jdk, ok: jdk.ok, note: jdk.ok ? '可用于 Android 构建' : '需要 JDK 17–21' },
    androidSdk: {
      ok: sdk.ok,
      dir: sdk.dir,
      adb: sdk.adb,
      note: sdk.ok ? 'Android SDK 34 就绪' : '需要 Android SDK 34（platforms;android-34 + build-tools;34.x + platform-tools）',
    },
    adb: { ok: sdk.ok && Boolean(sdk.adb), path: sdk.adb, devices: adbDevices },
  };
}

// ---------------------------------------------------------------------------
// 自签名证书（Docker 模式下管理后台走独立 HTTPS 端口 18443，需要 TLS 证书）
// ---------------------------------------------------------------------------
function derLength(n) {
  if (n < 0x80) return Buffer.from([n]);
  const arr = [];
  let v = n;
  while (v > 0) { arr.unshift(v & 0xff); v = Math.floor(v / 256); }
  return Buffer.from([0x80 | arr.length, ...arr]);
}
function derTlv(tag, content) {
  const body = Buffer.isBuffer(content) ? content : Buffer.concat(content);
  return Buffer.concat([Buffer.from([tag]), derLength(body.length), body]);
}
const derSeq = (...items) => derTlv(0x30, Buffer.concat(items));
const derSet = (...items) => derTlv(0x31, Buffer.concat(items));
function derIntBuf(buf) {
  let b = buf;
  if (b[0] & 0x80) b = Buffer.concat([Buffer.from([0]), b]);
  return derTlv(0x02, b);
}
function derInt(num) {
  let hex = BigInt(num).toString(16);
  if (hex.length % 2) hex = '0' + hex;
  return derIntBuf(Buffer.from(hex, 'hex'));
}
const derOid = (bytes) => derTlv(0x06, Buffer.from(bytes));
const derUtf8 = (s) => derTlv(0x0c, Buffer.from(s, 'utf8'));
const derBool = (b) => derTlv(0x01, Buffer.from([b ? 0xff : 0]));
const derOctet = (buf) => derTlv(0x04, buf);
const derBitString = (buf) => derTlv(0x03, Buffer.concat([Buffer.from([0]), buf]));
function derUtc(date) {
  const p = (n) => String(n).padStart(2, '0');
  const s = `${p(date.getUTCFullYear() % 100)}${p(date.getUTCMonth() + 1)}${p(date.getUTCDate())}${p(date.getUTCHours())}${p(date.getUTCMinutes())}${p(date.getUTCSeconds())}Z`;
  return derTlv(0x17, Buffer.from(s, 'ascii'));
}

/** 生成 ECDSA P-256 自签名证书（纯 Node，无 openssl 依赖） */
function buildSelfSignedCert(commonName = 'TodayLink Admin') {
  const { publicKey, privateKey } = crypto.generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  // ecdsa-with-SHA256: 1.2.840.10045.4.3.2
  const sigAlg = derSeq(derOid([0x2a, 0x86, 0x48, 0xce, 0x3d, 0x04, 0x03, 0x02]));
  // CN=commonName
  const name = derSeq(derSet(derSeq(derOid([0x55, 0x04, 0x03]), derUtf8(commonName))));
  const serial = crypto.randomBytes(16);
  serial[0] &= 0x7f;
  if (serial[0] === 0) serial[0] = 1;
  const notBefore = new Date(Date.now() - 24 * 3600 * 1000);
  const notAfter = new Date(Date.now() + 3650 * 24 * 3600 * 1000);
  const version = derTlv(0xa0, derInt(2));
  const validity = derSeq(derUtc(notBefore), derUtc(notAfter));
  const spki = publicKey.export({ type: 'spki', format: 'der' });
  // basicConstraints: CA:TRUE
  const basicConstraints = derSeq(derOid([0x55, 0x1d, 0x13]), derBool(true), derOctet(derSeq(derBool(true))));
  // subjectAltName: DNS:localhost, IP:127.0.0.1
  const san = derSeq(
    derOid([0x55, 0x1d, 0x11]),
    derOctet(derSeq(derTlv(0x82, Buffer.from('localhost', 'ascii')), derTlv(0x87, Buffer.from([127, 0, 0, 1])))),
  );
  const extensions = derTlv(0xa3, derSeq(basicConstraints, san));
  const tbs = derSeq(version, derIntBuf(serial), sigAlg, name, validity, name, spki, extensions);
  const sig = crypto.sign('sha256', tbs, { key: privateKey, dsaEncoding: 'der' });
  const der = derSeq(tbs, sigAlg, derBitString(sig));
  const certPem = `-----BEGIN CERTIFICATE-----\n${der.toString('base64').match(/.{1,64}/g).join('\n')}\n-----END CERTIFICATE-----\n`;
  const keyPem = privateKey.export({ type: 'pkcs8', format: 'pem' });
  return { certPem, keyPem };
}

function certPaths() {
  const dir = path.join(RUNTIME_DIR, 'certs');
  return { dir, cert: path.join(dir, 'admin.crt'), key: path.join(dir, 'admin.key') };
}
function ensureLocalCerts() {
  const p = certPaths();
  ensureDir(p.dir);
  if (exists(p.cert) && exists(p.key)) return p;
  const { certPem, keyPem } = buildSelfSignedCert();
  fs.writeFileSync(p.key, keyPem, { mode: 0o600 });
  fs.writeFileSync(p.cert, certPem);
  try { fs.chmodSync(p.key, 0o600); } catch { /* Windows */ }
  return p;
}

// ---------------------------------------------------------------------------
// 服务端状态
// ---------------------------------------------------------------------------
function readPid() {
  const pid = Number(String(readFileSafe(PID_FILE, '')).trim());
  return Number.isInteger(pid) && pid > 0 ? pid : 0;
}
function isAlive(pid) {
  if (!pid) return false;
  try {
    process.kill(pid, 0);
    return true;
  } catch {
    return false;
  }
}
function getServerMode() {
  return readJson(MODE_FILE, {})?.mode || '';
}
function setServerMode(mode) {
  writeJson(MODE_FILE, { mode, updatedAt: Date.now() });
}

function fetchHealth(port, timeoutMs = 1800) {
  return new Promise((resolve) => {
    const req = http.get({ host: '127.0.0.1', port, path: '/api/health', timeout: timeoutMs }, (res) => {
      let body = '';
      res.setEncoding('utf8');
      res.on('data', (d) => { body += d; });
      res.on('end', () => {
        try {
          const json = JSON.parse(body);
          resolve({ ok: res.statusCode === 200 && json.ok === true, status: res.statusCode, data: json });
        } catch {
          resolve({ ok: false, status: res.statusCode, data: null });
        }
      });
    });
    req.on('timeout', () => req.destroy(new Error('timeout')));
    req.on('error', () => resolve({ ok: false, status: 0, data: null }));
  });
}

async function getServerStatus(envInfo) {
  const env = readEnvFile();
  const port = Number(env.PORT || 8787);
  const health = await fetchHealth(port);
  let dockerRunning = false;
  if (envInfo?.docker?.running) {
    const r = await execCapture('docker', ['inspect', '-f', '{{.State.Running}}', 'todaylink-server'], { timeout: 4000 });
    dockerRunning = r.ok && String(r.stdout || '').trim() === 'true';
  }
  const pid = readPid();
  const directAlive = isAlive(pid);
  const savedMode = getServerMode();
  let mode = '';
  if (dockerRunning) mode = 'docker';
  else if (directAlive) mode = 'direct';
  else if (savedMode) mode = savedMode;
  const running = Boolean(health.ok);
  const ip = lanIp();
  const adminPort = Number(process.env.ADMIN_HOST_PORT || 18443);
  return {
    running,
    healthy: running,
    processUp: dockerRunning || directAlive,
    mode,
    savedMode,
    port,
    dockerRunning,
    directPid: directAlive ? pid : null,
    health: health.data,
    urls: {
      local: `http://127.0.0.1:${port}`,
      lan: `http://${ip}:${port}`,
      health: `http://127.0.0.1:${port}/api/health`,
      // Docker 模式的管理后台挂在独立 HTTPS 端口（仅宿主机回环发布），直接模式走本机回环 /admin
      admin: dockerRunning ? `https://127.0.0.1:${adminPort}/admin` : `http://127.0.0.1:${port}/admin`,
    },
  };
}

async function tailServerLogs(lines = 120) {
  const n = Math.max(1, Math.min(1000, Number(lines) || 120));
  const env = readEnvFile();
  const port = Number(env.PORT || 8787);
  const health = await fetchHealth(port);
  const mode = getServerMode();
  let text = '';
  let source = '';
  if (mode === 'docker' || (await isDockerContainerRunning())) {
    const r = await execCapture('docker', ['logs', '--tail', String(n), 'todaylink-server'], { timeout: 6000 });
    text = (r.stdout || '') + (r.stderr || '');
    source = 'docker';
  } else {
    const logFile = path.join(LOG_DIR, 'server.log');
    if (exists(logFile)) {
      const all = readFileSafe(logFile, '').split(/\r?\n/);
      text = all.slice(Math.max(0, all.length - n)).join('\n');
      source = 'file';
    }
  }
  return { ok: true, source, lines: text.split(/\r?\n/).filter((l) => l.length > 0), health: health.ok };
}

async function isDockerContainerRunning() {
  const r = await execCapture('docker', ['inspect', '-f', '{{.State.Running}}', 'todaylink-server'], { timeout: 3000 });
  return r.ok && String(r.stdout || '').trim() === 'true';
}

// ---------------------------------------------------------------------------
// 安卓产物
// ---------------------------------------------------------------------------
function appVersionInfo() {
  const text = readFileSafe(path.join(ANDROID_DIR, 'app', 'build.gradle.kts'), '');
  const name =
    /^.*\bversionName\s*=.*?\?:\s*"([^"]+)"/m.exec(text)?.[1] ||
    /\bversionName\s*=\s*"([^"]+)"/.exec(text)?.[1] || '';
  const code =
    /^.*\bversionCode\s*=.*?\?:\s*(\d+)/m.exec(text)?.[1] ||
    /\bversionCode\s*=\s*(\d+)/.exec(text)?.[1] || '';
  return { name, code: code ? Number(code) : 0 };
}
function apkPathFor(variant) {
  if (!['debug', 'release'].includes(variant)) return '';
  const file = variant === 'release' ? 'app-release.apk' : 'app-debug.apk';
  const candidates = [
    path.join(DIST_DIR, `FinalTask-${variant}.apk`),
    path.join(ANDROID_DIR, 'app', 'build', 'outputs', 'apk', variant, file),
  ].filter(exists);
  if (!candidates.length) return '';
  candidates.sort((a, b) => fs.statSync(b).mtimeMs - fs.statSync(a).mtimeMs);
  return candidates[0];
}
function listApks() {
  const out = [];
  for (const variant of ['release', 'debug']) {
    const p = apkPathFor(variant);
    if (!p) continue;
    const st = fs.statSync(p);
    out.push({
      variant,
      label: variant === 'release' ? 'Release 正式包' : 'Debug 调试包',
      name: `FinalTask-${variant}.apk`,
      size: st.size,
      mtime: st.mtimeMs,
      url: `/api/android/download?variant=${variant}`,
    });
  }
  return out;
}
function listPackages() {
  ensureDir(DIST_DEPLOY);
  return fs.readdirSync(DIST_DEPLOY)
    .filter((f) => f.endsWith('.tar.gz'))
    .map((f) => {
      const full = path.join(DIST_DEPLOY, f);
      const st = fs.statSync(full);
      let sha = '';
      const shaFile = full + '.sha256';
      if (exists(shaFile)) sha = String(readFileSafe(shaFile, '')).split(/\s+/)[0] || '';
      return { file: f, size: st.size, mtime: st.mtimeMs, sha256: sha, url: `/api/packages/download?file=${encodeURIComponent(f)}` };
    })
    .sort((a, b) => b.mtime - a.mtime);
}

// ---------------------------------------------------------------------------
// 任务系统（单任务队列 + SSE 日志）
// ---------------------------------------------------------------------------
const jobs = new Map();
let activeJob = null;
const sseClients = new Set();

function snapshotJob(job, withLogs = false) {
  if (!job) return null;
  const snap = {
    id: job.id,
    type: job.type,
    title: job.title,
    status: job.status,
    startedAt: job.startedAt,
    endedAt: job.endedAt,
    exitCode: job.exitCode ?? null,
    error: job.error || null,
    result: job.result || null,
  };
  if (withLogs) snap.logs = job.logs.slice(-800);
  return snap;
}
function broadcast(event, data) {
  const payload = `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`;
  for (const res of sseClients) {
    try { res.write(payload); } catch { /* ignore */ }
  }
}
function cleanAnsi(s) {
  return String(s)
    .replace(/\x1b\[[0-9;?]*[ -/]*[@-~]/g, '')
    .replace(/\x1b\][^\x07]*(?:\x07|\x1b\\)/g, '')
    .replace(/\r/g, '');
}
function pushLog(job, line) {
  if (!job) return;
  for (const raw of String(line).split(/\r?\n/)) {
    const text = cleanAnsi(raw).replace(/\s+$/, '');
    if (!text.trim()) continue;
    job.logs.push(text);
    if (job.logs.length > 5000) job.logs.splice(0, job.logs.length - 5000);
    broadcast('log', { jobId: job.id, line: text, ts: Date.now() });
  }
}
function startJob(type, title, fn) {
  if (activeJob && activeJob.status === 'running') {
    const err = new Error('已有任务正在运行，请等待完成后再操作');
    err.statusCode = 409;
    throw err;
  }
  const job = {
    id: crypto.randomBytes(4).toString('hex'),
    type,
    title,
    status: 'running',
    logs: [],
    startedAt: Date.now(),
    endedAt: null,
    result: null,
    error: null,
  };
  jobs.set(job.id, job);
  activeJob = job;
  broadcast('job', snapshotJob(job));
  setImmediate(async () => {
    try {
      job.result = (await fn(job)) ?? null;
      job.status = 'success';
    } catch (e) {
      job.error = e?.message || String(e);
      pushLog(job, `[失败] ${job.error}`);
      job.status = 'error';
    }
    job.endedAt = Date.now();
    broadcast('job', snapshotJob(job));
  });
  return snapshotJob(job);
}
function runStep(job, cmd, args = [], { cwd = ROOT, env, shell = false, title = '' } = {}) {
  if (title) pushLog(job, `\n▶ ${title}`);
  const printable = [cmd, ...args].map(quoteArg).join(' ');
  pushLog(job, `$ ${printable}`);
  return new Promise((resolve, reject) => {
    let child;
    try {
      child = spawn(cmd, args, { cwd, env: env || process.env, shell, windowsHide: true });
    } catch (e) {
      reject(e);
      return;
    }
    let buf = '';
    const onData = (d) => {
      buf += d.toString();
      let idx;
      // eslint-disable-next-line no-cond-assign
      while ((idx = buf.search(/\r\n|\n|\r/)) >= 0) {
        const line = buf.slice(0, idx);
        const isCrLf = buf[idx] === '\r' && buf[idx + 1] === '\n';
        buf = buf.slice(idx + (isCrLf ? 2 : 1));
        if (line.trim()) pushLog(job, line);
      }
      if (buf.length > 4000) {
        pushLog(job, buf);
        buf = '';
      }
    };
    child.stdout?.on('data', onData);
    child.stderr?.on('data', onData);
    child.on('error', (e) => reject(new Error(`${title || cmd} 启动失败：${e.message}`)));
    child.on('close', (code) => {
      if (buf.trim()) pushLog(job, buf);
      if (code === 0) resolve();
      else reject(new Error(`${title || cmd} 失败（退出码 ${code}）`));
    });
  });
}

function npmInvocation() {
  // 直接用当前 Node 运行 npm-cli.js，避免 Node 安装目录含空格（如 D:\Node js\npm.cmd）
  // 时在 Windows cmd 下因引号处理失败；找不到时退回 PATH 上的 npm。
  const dir = path.dirname(process.execPath);
  const cli = path.join(dir, 'node_modules', 'npm', 'bin', 'npm-cli.js');
  if (exists(cli)) return { cmd: process.execPath, args: [cli], shell: false };
  return { cmd: IS_WIN ? 'npm.cmd' : 'npm', args: [], shell: IS_WIN };
}
function nodePathEnv(extra = {}) {
  const nodeDir = path.dirname(process.execPath);
  const pathKey = Object.keys(process.env).find((k) => k.toLowerCase() === 'path') || 'PATH';
  const env = { ...process.env, ...extra };
  env[pathKey] = `${nodeDir}${path.delimiter}${env[pathKey] || ''}`;
  return env;
}
function gradleUserHome(settings) {
  return settings.gradleUserHome || process.env.GRADLE_USER_HOME || path.join(RUNTIME_DIR, 'gradle');
}

async function waitForHealth(job, port, timeoutMs = 60000, pid = 0) {
  const started = Date.now();
  let lastNote = 0;
  while (Date.now() - started < timeoutMs) {
    // 直接运行模式：进程提前退出说明启动失败（常见于端口被占用），不要拿旧服务/其他进程的健康检查当成功
    if (pid && !isAlive(pid)) {
      const logFile = path.join(LOG_DIR, 'server.log');
      const tail = readFileSafe(logFile, '').trim().split(/\r?\n/).slice(-12).join('\n');
      if (tail) pushLog(job, tail);
      throw new Error(`Node 进程已退出（PID ${pid}），端口 ${port} 可能被占用或启动报错；详见 .runtime/logs/server.log`);
    }
    const h = await fetchHealth(port, 1500);
    if (h.ok) {
      const v = h.data?.version ? ` v${h.data.version}` : '';
      pushLog(job, `✓ 健康检查通过：http://127.0.0.1:${port}/api/health${v}`);
      return h.data;
    }
    if (Date.now() - lastNote > 5000) {
      pushLog(job, `… 等待服务就绪（${Math.round((Date.now() - started) / 1000)}s）`);
      lastNote = Date.now();
    }
    await sleep(1000);
  }
  throw new Error(`等待服务健康检查超时（${Math.round(timeoutMs / 1000)}s）。请查看服务端日志排查。`);
}

async function stopDirect(job) {
  const pid = readPid();
  if (pid && isAlive(pid)) {
    pushLog(job, `停止直接运行的 Node 进程（PID ${pid}）`);
    if (IS_WIN) {
      await execCapture('taskkill', ['/PID', String(pid), '/T', '/F'], { timeout: 8000 });
    } else {
      try { process.kill(-pid, 'SIGTERM'); } catch { try { process.kill(pid, 'SIGTERM'); } catch { /* ignore */ } }
      await sleep(1200);
      if (isAlive(pid)) {
        try { process.kill(-pid, 'SIGKILL'); } catch { try { process.kill(pid, 'SIGKILL'); } catch { /* ignore */ } }
      }
    }
  }
  fs.rmSync(PID_FILE, { force: true });
}

async function dockerCompose(job, envInfo, args, opts = {}) {
  if (!envInfo.docker.running) {
    throw new Error(envInfo.docker.installed ? 'Docker 守护进程未运行，请先启动 Docker（Docker Desktop / systemctl start docker）' : '未检测到 Docker，请安装 Docker 或改用「直接运行」模式');
  }
  if (!envInfo.docker.composeCmd) throw new Error('未检测到 Docker Compose（docker compose 或 docker-compose）');
  const [cmd, ...prefix] = envInfo.docker.composeCmd;
  return runStep(job, cmd, [...prefix, ...args], opts);
}

async function ensureServerForDirect(job, envValues) {
  // 构建/安装阶段不要设置 NODE_ENV=production，否则 npm ci 会跳过 devDependencies（typescript 等）
  const serverEnv = nodePathEnv({ ...readEnvFile(), ...envValues });
  delete serverEnv.NODE_ENV;
  const npm = npmInvocation();
  const nativeOk = exists(path.join(SERVER_DIR, 'node_modules', 'better-sqlite3')) &&
    exists(path.join(SERVER_DIR, 'node_modules', 'typescript'));
  const lockHash = sha256File(path.join(SERVER_DIR, 'package-lock.json'));
  const depsReady = nativeOk && String(readFileSafe(NPM_MARKER, '')).trim() === lockHash;
  if (!depsReady) {
    pushLog(job, '\n▶ 安装服务端依赖（npm ci）');
    try {
      await runStep(job, npm.cmd, [...npm.args, 'ci', '--no-audit', '--no-fund'], { cwd: SERVER_DIR, env: serverEnv, shell: npm.shell });
    } catch (e) {
      pushLog(job, '默认源安装失败，改用 npmmirror 重试…');
      await runStep(job, npm.cmd, [...npm.args, 'ci', '--no-audit', '--no-fund', '--registry=https://registry.npmmirror.com'], {
        cwd: SERVER_DIR, env: serverEnv, shell: npm.shell,
      });
    }
    ensureDir(PLATFORM_RUNTIME);
    fs.writeFileSync(NPM_MARKER, lockHash);
  } else {
    pushLog(job, '服务端依赖已是最新，跳过 npm ci');
  }
  await runStep(job, npm.cmd, [...npm.args, 'run', 'build'], { cwd: SERVER_DIR, env: serverEnv, shell: npm.shell, title: '编译服务端（tsc）' });
}

function spawnDirectServer(envValues) {
  ensureDir(LOG_DIR);
  const logFile = path.join(LOG_DIR, 'server.log');
  const out = fs.openSync(logFile, 'a');
  const env = { ...nodePathEnv(), ...envValues, ADMIN_WEB_DIR: ADMIN_DIR, NODE_ENV: 'production' };
  const child = spawn(process.execPath, ['dist/index.js'], {
    cwd: SERVER_DIR,
    env,
    detached: true,
    windowsHide: true,
    stdio: ['ignore', out, out],
  });
  child.unref();
  ensureDir(PLATFORM_RUNTIME);
  fs.writeFileSync(PID_FILE, String(child.pid));
  return child.pid;
}

async function stopConflictingServer(job, envInfo, targetMode) {
  if (targetMode === 'direct') {
    if (envInfo.docker.running && envInfo.docker.composeCmd && (await isDockerContainerRunning())) {
      pushLog(job, '检测到 Docker 容器正在运行，先停止以释放端口…');
      await dockerCompose(job, envInfo, ['stop'], { cwd: SERVER_DIR, title: '停止 Docker 容器' });
    }
  } else {
    const pid = readPid();
    if (pid && isAlive(pid)) await stopDirect(job);
  }
}

// ---------------------------------------------------------------------------
// 服务端 action
// ---------------------------------------------------------------------------
function deployServerJob(mode) {
  return startJob('server', `服务端部署（${mode === 'docker' ? 'Docker 容器' : '直接运行'}）`, async (job) => {
    const envInfo = await detectEnv();
    const { values, generated, hadFile } = ensureServerConfig();
    if (!hadFile) pushLog(job, '已生成 server/.env（随机 JWT / DATA_KEY / 管理员密码 / TOTP 密钥）');
    else if (generated.length) pushLog(job, `已为 .env 补齐缺失项：${generated.join(', ')}`);
    if (mode === 'docker') {
      await stopConflictingServer(job, envInfo, 'docker');
      // Docker 模式管理后台走独立 HTTPS 端口 18443，需要证书挂载到容器
      ensureLocalCerts();
      await dockerCompose(job, envInfo, ['up', '-d', '--build'], {
        cwd: SERVER_DIR,
        title: '构建镜像并启动 Docker 容器（首次构建可能需要几分钟）',
      });
      setServerMode('docker');
    } else if (mode === 'direct') {
      await stopConflictingServer(job, envInfo, 'direct');
      await ensureServerForDirect(job, values);
      await stopDirect(job);
      const pid = spawnDirectServer(values);
      setServerMode('direct');
      pushLog(job, `已启动 node dist/index.js（PID ${pid}，日志 .runtime/logs/server.log）`);
      const port = Number(values.PORT || 8787);
      const health = await waitForHealth(job, port, 60000, pid);
      const adminUrl = `http://127.0.0.1:${port}/admin`;
      pushLog(job, `App 地址：http://${lanIp()}:${port} · 管理后台：${adminUrl}`);
      return { mode, port, version: health?.version || '', appUrl: `http://${lanIp()}:${port}`, adminUrl };
    } else {
      throw new Error('未知部署模式：' + mode);
    }
    const port = Number(values.PORT || 8787);
    const health = await waitForHealth(job, port);
    const adminUrl = mode === 'docker' ? `https://127.0.0.1:${Number(process.env.ADMIN_HOST_PORT || 18443)}/admin` : `http://127.0.0.1:${port}/admin`;
    pushLog(job, `App 地址：http://${lanIp()}:${port} · 管理后台：${adminUrl}`);
    if (mode === 'docker') pushLog(job, '管理后台使用自签名证书，首次在浏览器打开需选择「高级 → 继续前往」。');
    return {
      mode,
      port,
      version: health?.version || '',
      appUrl: `http://${lanIp()}:${port}`,
      adminUrl,
    };
  });
}

function stopServerJob(mode) {
  return startJob('server', '停止服务端', async (job) => {
    const envInfo = await detectEnv();
    if (mode === 'docker') {
      await dockerCompose(job, envInfo, ['stop'], { cwd: SERVER_DIR, title: '停止 Docker 容器' });
    } else if (mode === 'direct') {
      await stopDirect(job);
    } else {
      // 未指定模式：两个都尝试
      let any = false;
      if (envInfo.docker.running && envInfo.docker.composeCmd) {
        await dockerCompose(job, envInfo, ['stop'], { cwd: SERVER_DIR, title: '停止 Docker 容器' });
        any = true;
      }
      const pid = readPid();
      if (pid && isAlive(pid)) {
        await stopDirect(job);
        any = true;
      }
      if (!any) pushLog(job, '没有正在运行的服务端进程或容器');
    }
    return { stopped: true };
  });
}

function restartServerJob(mode) {
  return startJob('server', '重启服务端', async (job) => {
    const envInfo = await detectEnv();
    const { values, generated, hadFile } = ensureServerConfig();
    if (!hadFile || generated.length) pushLog(job, '已更新 server/.env');
    if (mode === 'docker') {
      await stopConflictingServer(job, envInfo, 'docker');
      if (!envInfo.docker.running) throw new Error('Docker 守护进程未运行');
      ensureLocalCerts();
      await dockerCompose(job, envInfo, ['up', '-d', '--build', '--force-recreate'], { cwd: SERVER_DIR, title: '重建并重启 Docker 容器' });
      setServerMode('docker');
    } else {
      await stopConflictingServer(job, envInfo, 'direct');
      await ensureServerForDirect(job, values);
      await stopDirect(job);
      const pid = spawnDirectServer(values);
      setServerMode('direct');
      pushLog(job, `已重启 node dist/index.js（PID ${pid}）`);
      const port = Number(values.PORT || 8787);
      const health = await waitForHealth(job, port, 60000, pid);
      return { mode, port, version: health?.version || '' };
    }
    const port = Number(values.PORT || 8787);
    const health = await waitForHealth(job, port);
    return { mode, port, version: health?.version || '' };
  });
}

// ---------------------------------------------------------------------------
// 安卓构建
// ---------------------------------------------------------------------------
function ensureReleaseKeystore(job, jdkDir) {
  const propsFile = path.join(ANDROID_DIR, 'keystore.properties');
  if (exists(propsFile)) {
    pushLog(job, '使用已有签名配置 android-app/keystore.properties');
    return;
  }
  const ksDir = path.join(RUNTIME_DIR, 'keystore');
  ensureDir(ksDir);
  const ksPath = path.join(ksDir, 'finaltask-release.jks');
  const keytool = path.join(jdkDir, 'bin', IS_WIN ? 'keytool.exe' : 'keytool');
  if (!exists(keytool)) throw new Error('JDK 中未找到 keytool：' + keytool);
  const pass = genToken(18);
  return runStep(
    job,
    keytool,
    [
      '-genkeypair', '-keystore', ksPath, '-alias', 'finaltask', '-keyalg', 'RSA', '-keysize', '2048',
      '-validity', '10000', '-storepass', pass, '-keypass', pass,
      '-dname', 'CN=FinalTask, OU=Mobile, O=FinalTask, L=Local, ST=Local, C=CN',
    ],
    { title: '生成 Release 签名密钥（仅首次，请备份）' },
  ).then(() => {
    const forward = ksPath.replace(/\\/g, '/');
    const text = [
      '# 由部署平台本地生成。请备份 keystore 与本文件，不要提交到版本库。',
      `storeFile=${forward}`,
      `storePassword=${pass}`,
      'keyAlias=finaltask',
      `keyPassword=${pass}`,
    ].join('\n') + '\n';
    fs.writeFileSync(propsFile, text, 'utf8');
    pushLog(job, `签名密钥已生成：${ksPath}`);
    pushLog(job, '请备份 .runtime/keystore/finaltask-release.jks 与 android-app/keystore.properties；丢失后无法覆盖升级已安装的正式包。');
  });
}

function buildAndroidJob(opts) {
  const variant = opts.variant === 'release' ? 'release' : 'debug';
  return startJob('android', `构建 Android ${variant === 'release' ? 'Release' : 'Debug'} APK`, async (job) => {
    if (opts.jdkDir !== undefined || opts.androidSdkDir !== undefined || opts.amapKey !== undefined || opts.amapWebKey !== undefined || opts.mapMode !== undefined) {
      saveSettings({
        jdkDir: opts.jdkDir,
        androidSdkDir: opts.androidSdkDir,
        gradleUserHome: opts.gradleUserHome,
        amapKey: opts.amapKey,
        amapWebKey: opts.amapWebKey,
        mapMode: opts.mapMode,
      });
    }
    const settings = loadSettings();
    const amapKey = String(opts.amapKey !== undefined ? opts.amapKey : settings.amapKey || '').replace(/[\r\n]/g, '').trim();
    const amapWebKey = String(opts.amapWebKey !== undefined ? opts.amapWebKey : settings.amapWebKey || '').replace(/[\r\n]/g, '').trim();
    const requestedMapMode = String(opts.mapMode !== undefined ? opts.mapMode : settings.mapMode || 'auto').toLowerCase();
    const envInfo = await detectEnv();
    if (!envInfo.jdk.ok) {
      throw new Error('未找到可用的 JDK 17–21。请先安装 JDK 17（或运行 tools/Setup-FinalTask.ps1 -Mode sdk），再在「安卓端 → 构建环境」填写 JDK 目录。');
    }
    if (!envInfo.androidSdk.ok) {
      throw new Error('未找到完整的 Android SDK 34。请安装 Android SDK 34（platforms;android-34、build-tools;34.0.0、platform-tools），再在「安卓端 → 构建环境」填写 SDK 目录。');
    }
    const jdkDir = envInfo.jdk.dir;
    const sdkDir = envInfo.androidSdk.dir;
    pushLog(job, `JDK: ${jdkDir}（Java ${envInfo.jdk.major}）`);
    pushLog(job, `Android SDK: ${sdkDir}`);
    const mapPlan = await resolveAndroidMapPlan(job, { requestedMode: requestedMapMode, amapKey, amapWebKey });
    pushLog(job, `地图构建方式: ${requestedMapMode} → 实际构建 ${mapPlan.mode === 'full' ? '完整地图包（全量展示）' : '无地图轻量包'}`);

    // local.properties
    const localLines = [`sdk.dir=${sdkDir.replace(/\\/g, '/')}`];
    if (amapKey) localLines.push('', '# 高德地图 Key（由部署平台从已保存设置写入；local.properties 不入库）', `AMAP_KEY=${amapKey}`);
    if (amapWebKey) localLines.push(`AMAP_WEB_KEY=${amapWebKey}`);
    fs.writeFileSync(path.join(ANDROID_DIR, 'local.properties'), localLines.join('\n') + '\n', 'utf8');

    if (variant === 'release') await ensureReleaseKeystore(job, jdkDir);

    const androidUserHome = path.join(RUNTIME_DIR, 'android-user');
    const tmpDir = path.join(RUNTIME_DIR, 'tmp');
    ensureDir(androidUserHome);
    ensureDir(tmpDir);
    const gHome = gradleUserHome(settings);
    ensureDir(gHome);
    const env = nodePathEnv({
      JAVA_HOME: jdkDir,
      ANDROID_HOME: sdkDir,
      ANDROID_SDK_ROOT: sdkDir,
      GRADLE_USER_HOME: gHome,
      ANDROID_USER_HOME: androidUserHome,
      GRADLE_OPTS: `-Duser.home=${RUNTIME_DIR} -Djava.io.tmpdir=${tmpDir}`,
      TEMP: tmpDir,
      TMP: tmpDir,
      TMPDIR: tmpDir,
    });
    env.JAVA_HOME = jdkDir;
    env.ANDROID_HOME = sdkDir;
    env.ANDROID_SDK_ROOT = sdkDir;
    env.GRADLE_USER_HOME = gHome;
    env.ANDROID_USER_HOME = androidUserHome;
    env.TEMP = tmpDir;
    env.TMP = tmpDir;
    env.TMPDIR = tmpDir;

    const task = variant === 'release' ? 'assembleRelease' : 'assembleDebug';
    // in-process：不启动独立的 Kotlin 编译守护进程，避免受限环境下守护进程连接失败后回退拖慢构建
    const gradleArgs = [task, '--console=plain', '--no-watch-fs', '-Pkotlin.compiler.execution.strategy=in-process'];
    gradleArgs.push('-PMAP_MODE=' + mapPlan.mode);
    if (amapKey) gradleArgs.push('-PAMAP_KEY=' + amapKey);
    if (amapWebKey) gradleArgs.push('-PAMAP_WEB_KEY=' + amapWebKey);

    const gradlew = IS_WIN ? 'gradlew.bat' : './gradlew';
    const cmd = IS_WIN ? gradlew : 'sh';
    const args = IS_WIN ? gradleArgs : ['gradlew', ...gradleArgs];
    await runStep(job, cmd, args, {
      cwd: ANDROID_DIR,
      env,
      shell: IS_WIN,
      title: `Gradle ${task}（首次构建可能需要数分钟）`,
    });

    const built = path.join(ANDROID_DIR, 'app', 'build', 'outputs', 'apk', variant, variant === 'release' ? 'app-release.apk' : 'app-debug.apk');
    if (!exists(built)) throw new Error('Gradle 已完成但未找到 APK：' + built);
    ensureDir(DIST_DIR);
    const target = path.join(DIST_DIR, `FinalTask-${variant}.apk`);
    fs.copyFileSync(built, target);
    const size = fs.statSync(target).size;
    const sha = sha256File(target);
    pushLog(job, `APK 已生成：${target}（${fmtBytes(size)}，SHA-256 ${sha.slice(0, 16)}…）`);
    return { variant, file: target, size, sha256: sha, url: `/api/android/download?variant=${variant}` };
  });
}

function installApkJob(variant, uninstallFirst = false) {
  return startJob('android', uninstallFirst ? '卸载旧版并安装 APK（adb）' : '安装 APK 到设备（adb）', async (job) => {
    const apk = apkPathFor(variant === 'release' ? 'release' : 'debug');
    if (!apk) throw new Error('还没有构建对应版本的 APK');
    const envInfo = await detectEnv();
    if (!envInfo.androidSdk.ok || !envInfo.androidSdk.adb) throw new Error('未找到 adb（Android SDK platform-tools）');
    if (!envInfo.adb.devices.length) throw new Error('没有检测到已连接的设备（请开启 USB 调试并授权）');
    const serial = envInfo.adb.devices[0];
    pushLog(job, `目标设备：${serial}`);
    if (uninstallFirst) {
      pushLog(job, '先卸载设备上的 com.todaylink.app（会清空该应用在设备上的数据）');
      const u = await execCapture(envInfo.androidSdk.adb, ['-s', serial, 'uninstall', 'com.todaylink.app'], { timeout: 20000 });
      const out = `${u.stdout || ''}${u.stderr || ''}`.trim();
      if (out) pushLog(job, out);
      if (!u.ok && !/Unknown package|not installed|DELETE_FAILED_INTERNAL_ERROR/i.test(out)) {
        pushLog(job, '卸载返回非 0，继续尝试安装（若失败请查看上方输出）');
      }
    }
    try {
      await runStep(job, envInfo.androidSdk.adb, ['-s', serial, 'install', '-r', apk], { title: 'adb install -r' });
    } catch (e) {
      const tail = job.logs.slice(-12).join('\n');
      if (tail.includes('INSTALL_FAILED_UPDATE_INCOMPATIBLE')) {
        pushLog(job, '诊断：设备上已安装不同签名的旧版本（常见于之前装过调试包，或旧版本使用了另一份签名密钥），Android 不允许直接覆盖。');
        pushLog(job, '处理：点击 APK 卡片上的「卸载旧版并安装」（会清空该应用在设备上的数据），或手动执行：adb uninstall com.todaylink.app');
        throw new Error('签名不一致：设备上的旧版本需先卸载');
      }
      if (tail.includes('INSTALL_FAILED_VERSION_DOWNGRADE')) {
        pushLog(job, '诊断：设备上已安装更高 versionCode 的版本，无法降级覆盖。');
        throw new Error('版本降级：设备上的版本更新，需先卸载旧版');
      }
      throw e;
    }
    return { serial, apk };
  });
}

// ---------------------------------------------------------------------------
// 打包
// ---------------------------------------------------------------------------
function copyTree(src, dest, excludeFn) {
  fs.cpSync(src, dest, {
    recursive: true,
    filter: (source) => {
      const rel = path.relative(src, source);
      if (!rel) return true;
      return !excludeFn(rel.split(path.sep).join('/'));
    },
  });
}
function tarBinary() {
  if (IS_WIN && exists('C:/Windows/System32/tar.exe')) return 'C:/Windows/System32/tar.exe';
  return 'tar';
}
function formatStamp(d = new Date()) {
  const p = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}-${p(d.getHours())}${p(d.getMinutes())}`;
}
async function gzipFileAsync(src, dest) {
  await pipeline(fs.createReadStream(src), zlib.createGzip({ level: 6 }), fs.createWriteStream(dest));
}
function sourceExcluded(rel) {
  const segs = rel.split('/');
  const base = segs[segs.length - 1];
  // 依赖/构建/运行期目录（按具体路径排除，不能用任意名为 data/build 的段，
  // 否则会误伤 android-app/.../com/todaylink/app/data 这类源码目录）
  if (segs.some((s) => ['node_modules', '.git', '.gradle', '.idea', '.kotlin', '.cxx', '__pycache__'].includes(s))) return true;
  if (segs.includes('.runtime') || segs[0] === 'dist-deploy') return true;
  if (['data', 'logs', 'dist', 'tmp', '.cache'].includes(segs[0])) return true;
  if (segs[0] === 'server' && ['data', 'dist', 'logs'].includes(segs[1])) return true;
  if (segs[0] === 'push' && ['data', 'logs', 'pki'].includes(segs[1])) return true;
  if (segs[0] === 'android-app' && (segs[1] === 'build' || (segs[1] === 'app' && segs[2] === 'build'))) return true;
  if (['.env', 'local.properties', 'keystore.properties', '.qa-tokens.json', 'admin-init.json'].includes(base)) return true;
  if (/\.(apk|aab|hap|zip|tgz|tar\.gz|jks|keystore|p12|pem|key|db|sqlite3?|log|bak)$/i.test(base)) return true;
  return false;
}
function serverBundleExcluded(rel) {
  const segs = rel.split('/');
  if (segs.includes('node_modules') || segs[0] === 'data' || segs[0] === '.runtime') return true;
  const base = segs[segs.length - 1];
  if (base === '.env') return true;
  if (/\.(db|sqlite3?|log)$/i.test(base)) return true;
  return false;
}

function packageJob(opts) {
  const includeImage = opts.includeImage !== false;
  const includeSource = opts.includeSource !== false;
  const apkVariant = ['auto', 'debug', 'release', 'none'].includes(opts.apkVariant) ? opts.apkVariant : 'auto';
  return startJob('package', '生成服务器部署包', async (job) => {
    const envInfo = await detectEnv();
    const version = readJson(path.join(SERVER_DIR, 'package.json'), {})?.version || '0.0.0';
    const stamp = formatStamp();
    const fingerprint = crypto.createHash('sha256').update(version + stamp).digest('hex').slice(0, 8);
    const bundleName = 'FinalTask-Deploy';
    // 暂存目录放在系统临时目录：源码归档需要把整个项目根目录复制进去，
    // 如果放在项目内的 .runtime 下，fs.cpSync 会拒绝“复制到自己子目录”。
    const stageRoot = path.join(os.tmpdir(), 'finaltask-deploy-stage');
    const stageDir = path.join(stageRoot, 'bundle');
    const bundleDir = path.join(stageDir, bundleName);
    await fsp.rm(stageRoot, { recursive: true, force: true });
    await fsp.mkdir(bundleDir, { recursive: true });

    // 1) server（含已编译 dist）
    if (!exists(path.join(SERVER_DIR, 'dist', 'index.js'))) {
      pushLog(job, '未找到 server/dist/index.js，先编译服务端');
      await ensureServerForDirect(job, readEnvFile());
    }
    pushLog(job, '\n▶ 收集服务端与管理后台');
    copyTree(SERVER_DIR, path.join(bundleDir, 'server'), serverBundleExcluded);
    copyTree(ADMIN_DIR, path.join(bundleDir, 'admin'), () => false);
    for (const f of ['LICENSE', 'NOTICE', 'THIRD_PARTY_NOTICES.md', 'README.md']) {
      if (exists(path.join(ROOT, f))) fs.copyFileSync(path.join(ROOT, f), path.join(bundleDir, f));
    }
    if (exists(path.join(ROOT, 'docs'))) copyTree(path.join(ROOT, 'docs'), path.join(bundleDir, 'docs'), () => false);
    // 可选组件：推送台（安装包上传/发布台）。随包携带源码与 Dockerfile，install.sh --push 时启用。
    if (exists(path.join(ROOT, 'push'))) {
      copyTree(path.join(ROOT, 'push'), path.join(bundleDir, 'push'), serverBundleExcluded);
      pushLog(job, '已包含可选推送台组件：push/');
    }

    // 2) 部署脚本
    const linuxDir = path.join(DEPLOY_DIR, 'linux');
    fs.copyFileSync(path.join(linuxDir, 'install.sh'), path.join(bundleDir, 'install.sh'));
    fs.copyFileSync(path.join(linuxDir, 'manage.sh'), path.join(bundleDir, 'manage.sh'));
    fs.copyFileSync(path.join(linuxDir, 'DEPLOY.md'), path.join(bundleDir, 'DEPLOY.md'));
    const compose = readFileSafe(path.join(linuxDir, 'docker-compose.bundle.yml'), '').replaceAll('__VERSION__', version);
    fs.writeFileSync(path.join(bundleDir, 'docker-compose.yml'), compose, 'utf8');
    fs.writeFileSync(path.join(bundleDir, 'VERSION'), `${version}\n`, 'utf8');
    // 管理后台 HTTPS 自签名证书（随包携带，服务器无需额外生成；仅用于 127.0.0.1 回环管理端口）
    const certs = ensureLocalCerts();
    ensureDir(path.join(bundleDir, 'certs'));
    fs.copyFileSync(certs.cert, path.join(bundleDir, 'certs', 'admin.crt'));
    fs.copyFileSync(certs.key, path.join(bundleDir, 'certs', 'admin.key'));
    try { fs.chmodSync(path.join(bundleDir, 'certs', 'admin.key'), 0o600); } catch { /* Windows */ }

    // 3) APK
    let selectedApk = '';
    if (apkVariant !== 'none') {
      let apk = '';
      if (apkVariant === 'auto') apk = apkPathFor('release') || apkPathFor('debug');
      else apk = apkPathFor(apkVariant);
      if (apk) {
        ensureDir(path.join(bundleDir, 'android'));
        const appVer = appVersionInfo();
        const destName = `TodayLink-${appVer.name || 'latest'}-${apkVariant === 'auto' ? (apk.includes('release') ? 'release' : 'debug') : apkVariant}.apk`;
        selectedApk = destName;
        fs.copyFileSync(apk, path.join(bundleDir, 'android', destName));
        pushLog(job, `已包含 APK：android/${destName}（${fmtBytes(fs.statSync(apk).size)}）`);
      } else {
        pushLog(job, '未找到已构建的 APK，已跳过安卓安装包（可先在「安卓端」构建）');
      }
    }

    // 4) Docker 离线镜像
    if (includeImage) {
      if (envInfo.docker.running && envInfo.docker.installed) {
        const image = `finaltask/todaylink-server:${version}`;
        pushLog(job, `\n▶ 构建 Docker 镜像 ${image}（供服务器离线/低资源部署）`);
        await runStep(job, 'docker', ['build', '-t', image, SERVER_DIR], {
          cwd: ROOT,
          title: 'docker build（首次需要拉取 node:22-bookworm-slim 基础镜像）',
        });
        const tmpTar = path.join(stageRoot, 'server-image.tar');
        await runStep(job, 'docker', ['save', '-o', tmpTar, image], { title: 'docker save 导出镜像' });
        pushLog(job, '压缩镜像为 server-image.tar.gz …');
        await gzipFileAsync(tmpTar, path.join(bundleDir, 'server-image.tar.gz'));
        fs.rmSync(tmpTar, { force: true });
        pushLog(job, `已包含离线镜像 server-image.tar.gz（${fmtBytes(fs.statSync(path.join(bundleDir, 'server-image.tar.gz')).size)}）`);
        // 可选推送台镜像（离线场景 install.sh --push 可直接加载；失败不影响主包）
        const pushDir = path.join(ROOT, 'push');
        if (exists(path.join(pushDir, 'Dockerfile'))) {
          const pushImage = `finaltask/todaylink-push:${version}`;
          try {
            pushLog(job, `\n▶ 构建推送台镜像 ${pushImage}`);
            await runStep(job, 'docker', ['build', '-t', pushImage, pushDir], {
              cwd: ROOT,
              title: 'docker build 推送台',
            });
            const tmpPushTar = path.join(stageRoot, 'push-image.tar');
            await runStep(job, 'docker', ['save', '-o', tmpPushTar, pushImage], { title: 'docker save 导出推送台镜像' });
            pushLog(job, '压缩推送台镜像为 push-image.tar.gz …');
            await gzipFileAsync(tmpPushTar, path.join(bundleDir, 'push-image.tar.gz'));
            fs.rmSync(tmpPushTar, { force: true });
            pushLog(job, `已包含推送台离线镜像 push-image.tar.gz（${fmtBytes(fs.statSync(path.join(bundleDir, 'push-image.tar.gz')).size)}）`);
          } catch (e) {
            pushLog(job, `[警告] 推送台镜像构建/导出失败，已跳过（服务器上 install.sh --push 时会尝试在线构建）：${(e && e.message) || e}`);
          }
        }
        // 推送台 mTLS 反代镜像（nginx，客户端证书门禁；失败同样不影响主包）
        const pushProxyDir = path.join(ROOT, 'push', 'nginx');
        if (exists(path.join(pushProxyDir, 'Dockerfile'))) {
          const proxyImage = `finaltask/todaylink-push-proxy:${version}`;
          try {
            pushLog(job, `\n▶ 构建推送台反代镜像 ${proxyImage}`);
            await runStep(job, 'docker', ['build', '-t', proxyImage, pushProxyDir], {
              cwd: ROOT,
              title: 'docker build 推送台反代',
            });
            const tmpProxyTar = path.join(stageRoot, 'push-proxy-image.tar');
            await runStep(job, 'docker', ['save', '-o', tmpProxyTar, proxyImage], { title: 'docker save 导出推送台反代镜像' });
            pushLog(job, '压缩推送台反代镜像为 push-proxy-image.tar.gz …');
            await gzipFileAsync(tmpProxyTar, path.join(bundleDir, 'push-proxy-image.tar.gz'));
            fs.rmSync(tmpProxyTar, { force: true });
            pushLog(job, `已包含推送台反代离线镜像 push-proxy-image.tar.gz（${fmtBytes(fs.statSync(path.join(bundleDir, 'push-proxy-image.tar.gz')).size)}）`);
          } catch (e) {
            pushLog(job, `[警告] 推送台反代镜像构建/导出失败，已跳过：${(e && e.message) || e}`);
          }
        }
      } else {
        pushLog(job, 'Docker 不可用，跳过离线镜像；服务器将使用源码构建或直接运行模式');
      }
    }

    // 5) 完整对应源码（AGPL 合规）
    if (includeSource) {
      pushLog(job, '\n▶ 归档完整对应源码');
      const srcRoot = path.join(stageRoot, 'source');
      const srcDirName = `FinalTask-${version}-source`;
      const srcDir = path.join(srcRoot, srcDirName);
      await fsp.mkdir(srcRoot, { recursive: true });
      copyTree(ROOT, srcDir, sourceExcluded);
      ensureDir(path.join(bundleDir, 'source'));
      const srcTar = path.join(bundleDir, 'source', `${srcDirName}.tar.gz`);
      await runStep(job, tarBinary(), ['-czf', srcTar, srcDirName], {
        cwd: srcRoot,
        title: `打包源码归档 source/${srcDirName}.tar.gz`,
      });
      fs.rmSync(srcRoot, { recursive: true, force: true });
      pushLog(job, `已包含完整源码：source/${srcDirName}.tar.gz（${fmtBytes(fs.statSync(srcTar).size)}）`);
    }

    // 6) 校验文件
    pushLog(job, '\n▶ 生成 SHA-256 校验');
    const checksumTargets = [];
    const walk = (dir, prefix = '') => {
      for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
        if (ent.name === 'checksums.sha256') continue;
        const full = path.join(dir, ent.name);
        const rel = prefix ? `${prefix}/${ent.name}` : ent.name;
        if (ent.isDirectory()) walk(full, rel);
        else checksumTargets.push(rel);
      }
    };
    walk(bundleDir);
    checksumTargets.sort();
    const lines = [];
    for (const rel of checksumTargets) {
      lines.push(`${sha256File(path.join(bundleDir, rel))}  ${rel}`);
    }
    fs.writeFileSync(path.join(bundleDir, 'checksums.sha256'), lines.join('\n') + '\n', 'utf8');

    // 7) 打成 tar.gz
    ensureDir(DIST_DEPLOY);
    const outName = `FinalTask-Deploy-${version}-${stamp}-${fingerprint}.tar.gz`;
    const outFile = path.join(DIST_DEPLOY, outName);
    pushLog(job, `\n▶ 生成部署包 ${outName}`);
    await runStep(job, tarBinary(), ['-czf', outFile, bundleName], {
      cwd: stageDir,
      title: '压缩整个部署目录',
    });
    const sha = sha256File(outFile);
    fs.writeFileSync(outFile + '.sha256', `${sha}  ${outName}\n`, 'utf8');
    const size = fs.statSync(outFile).size;
    await fsp.rm(stageRoot, { recursive: true, force: true });
    pushLog(job, `✓ 部署包已生成：dist-deploy/${outName}（${fmtBytes(size)}）`);
    pushLog(job, `  SHA-256: ${sha}`);
    return { file: outName, size, sha256: sha, url: `/api/packages/download?file=${encodeURIComponent(outName)}`, apk: selectedApk };
  });
}

// ---------------------------------------------------------------------------
// HTTP 服务
// ---------------------------------------------------------------------------
const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
  '.woff2': 'font/woff2',
  '.md': 'text/markdown; charset=utf-8',
};

function sendJson(res, status, data) {
  const body = JSON.stringify(data);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'X-Content-Type-Options': 'nosniff',
  });
  res.end(body);
}
function httpError(status, message) {
  const e = new Error(message);
  e.statusCode = status;
  return e;
}
function readBody(req) {
  return new Promise((resolve, reject) => {
    let size = 0;
    const chunks = [];
    req.on('data', (c) => {
      size += c.length;
      if (size > 512 * 1024) {
        reject(httpError(413, '请求体过大'));
        req.destroy();
        return;
      }
      chunks.push(c);
    });
    req.on('end', () => {
      if (!chunks.length) return resolve({});
      try {
        const text = Buffer.concat(chunks).toString('utf8');
        resolve(text ? JSON.parse(text) : {});
      } catch {
        reject(httpError(400, '请求 JSON 格式错误'));
      }
    });
    req.on('error', reject);
  });
}

async function buildOverview() {
  const envInfo = await detectEnv();
  const server = await getServerStatus(envInfo);
  const pkg = readJson(path.join(SERVER_DIR, 'package.json'), {}) || {};
  const appVer = appVersionInfo();
  return {
    project: {
      name: 'TodayLink · FinalTask',
      root: ROOT,
      serverVersion: pkg.version || '0.0.0',
      appVersionName: appVer.name,
      appVersionCode: appVer.code,
      license: 'AGPL-3.0-only',
    },
    env: envInfo,
    settings: loadSettings(),
    config: configForUi(),
    server,
    android: { apks: listApks(), version: appVer },
    packages: listPackages(),
    activeJob: activeJob ? snapshotJob(activeJob, true) : null,
    recentJobs: [...jobs.values()].slice(-10).map((j) => snapshotJob(j)),
    lanIp: lanIp(),
  };
}

function serveStatic(req, res, pathname) {
  let rel = pathname === '/' ? 'index.html' : pathname.replace(/^\/+/, '');
  rel = decodeURIComponent(rel);
  const file = path.resolve(PUBLIC_DIR, rel);
  if (!file.startsWith(PUBLIC_DIR + path.sep) && file !== PUBLIC_DIR) {
    res.writeHead(403);
    res.end('Forbidden');
    return;
  }
  let target = file;
  if (exists(target) && fs.statSync(target).isDirectory()) target = path.join(target, 'index.html');
  if (!exists(target)) {
    res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('Not Found');
    return;
  }
  const ext = path.extname(target).toLowerCase();
  res.writeHead(200, {
    'Content-Type': MIME[ext] || 'application/octet-stream',
    'Cache-Control': ext === '.html' ? 'no-cache' : 'no-cache',
    'X-Content-Type-Options': 'nosniff',
  });
  fs.createReadStream(target).pipe(res);
}

function serveFileDownload(req, res, file, downloadName) {
  const st = fs.statSync(file);
  res.writeHead(200, {
    'Content-Type': 'application/octet-stream',
    'Content-Length': st.size,
    'Content-Disposition': `attachment; filename="${downloadName.replace(/"/g, '')}"; filename*=UTF-8''${encodeURIComponent(downloadName)}`,
    'Cache-Control': 'no-store',
  });
  fs.createReadStream(file).pipe(res);
}

async function handleApi(req, res, url) {
  const p = url.pathname;
  const method = req.method || 'GET';

  if (method === 'GET' && p === '/api/overview') {
    sendJson(res, 200, await buildOverview());
    return true;
  }
  if (method === 'GET' && p === '/api/env') {
    sendJson(res, 200, { env: await detectEnv(), settings: loadSettings() });
    return true;
  }
  if (method === 'POST' && p === '/api/settings') {
    const body = await readBody(req);
    saveSettings({
      jdkDir: body.jdkDir,
      androidSdkDir: body.androidSdkDir,
      gradleUserHome: body.gradleUserHome,
      amapKey: body.amapKey,
      amapWebKey: body.amapWebKey,
      mapMode: body.mapMode,
    });
    sendJson(res, 200, { ok: true, env: await detectEnv(), settings: loadSettings() });
    return true;
  }
  if (method === 'GET' && p === '/api/events') {
    res.writeHead(200, {
      'Content-Type': 'text/event-stream; charset=utf-8',
      'Cache-Control': 'no-cache, no-transform',
      Connection: 'keep-alive',
      'X-Accel-Buffering': 'no',
    });
    res.write('retry: 1500\n\n');
    res.write(`event: hello\ndata: ${JSON.stringify({ activeJob: activeJob ? snapshotJob(activeJob, true) : null })}\n\n`);
    sseClients.add(res);
    try { req.socket.setTimeout(0); } catch { /* ignore */ }
    const ping = setInterval(() => {
      try { res.write(': ping\n\n'); } catch { /* ignore */ }
    }, 15000);
    req.on('close', () => {
      clearInterval(ping);
      sseClients.delete(res);
    });
    return true;
  }
  if (method === 'GET' && p === '/api/jobs/active') {
    sendJson(res, 200, {
      job: activeJob ? snapshotJob(activeJob, true) : null,
      recent: [...jobs.values()].slice(-10).map((j) => snapshotJob(j)),
    });
    return true;
  }
  if (method === 'GET' && p === '/api/jobs') {
    sendJson(res, 200, { jobs: [...jobs.values()].map((j) => snapshotJob(j)) });
    return true;
  }
  const jobMatch = /^\/api\/jobs\/([a-f0-9]+)$/.exec(p);
  if (method === 'GET' && jobMatch) {
    const job = jobs.get(jobMatch[1]);
    if (!job) throw httpError(404, '任务不存在');
    sendJson(res, 200, { job: snapshotJob(job, true) });
    return true;
  }

  // ---- server ----
  if (method === 'POST' && p === '/api/server/config') {
    const body = await readBody(req);
    try {
      const { generated } = applyConfigUpdate(body || {});
      const oneTimeSecrets = pickOneTimeSecrets(readEnvFile(), generated);
      sendJson(res, 200, { ok: true, config: configForUi(), generated, oneTimeSecrets });
    } catch (e) {
      throw httpError(400, e.message);
    }
    return true;
  }
  if (method === 'POST' && p === '/api/server/config/regenerate') {
    const body = await readBody(req);
    const scope = ['all', 'admin', 'keys'].includes(body.scope) ? body.scope : 'all';
    const values = regenerateSecrets(scope);
    const envKeys = scope === 'admin'
      ? ['ADMIN_PASSWORD', 'ADMIN_TOTP_SECRET']
      : scope === 'keys'
        ? ['JWT_SECRET', 'DATA_KEY']
        : ['ADMIN_PASSWORD', 'ADMIN_TOTP_SECRET', 'JWT_SECRET', 'DATA_KEY'];
    sendJson(res, 200, {
      ok: true,
      config: configForUi(),
      scope,
      oneTimeSecrets: pickOneTimeSecrets(values, envKeys),
    });
    return true;
  }
  if (method === 'POST' && p === '/api/server/action') {
    const body = await readBody(req);
    const mode = body.mode === 'docker' ? 'docker' : body.mode === 'direct' ? 'direct' : '';
    const action = String(body.action || '');
    let job;
    if (action === 'deploy') job = deployServerJob(mode || 'direct');
    else if (action === 'restart') job = restartServerJob(mode || getServerMode() || 'direct');
    else if (action === 'stop') job = stopServerJob(mode);
    else throw httpError(400, '未知操作：' + action);
    sendJson(res, 200, { ok: true, job });
    return true;
  }
  if (method === 'GET' && p === '/api/server/logs') {
    sendJson(res, 200, await tailServerLogs(url.searchParams.get('lines') || 120));
    return true;
  }
  if (method === 'POST' && p === '/api/server/health') {
    const env = readEnvFile();
    const port = Number(env.PORT || 8787);
    const health = await fetchHealth(port, 3000);
    sendJson(res, 200, { ok: true, health });
    return true;
  }

  // ---- android ----
  if (method === 'POST' && p === '/api/android/build') {
    const body = await readBody(req);
    const job = buildAndroidJob({
      variant: body.variant === 'release' ? 'release' : 'debug',
      amapKey: body.amapKey !== undefined ? body.amapKey : undefined,
      amapWebKey: body.amapWebKey !== undefined ? body.amapWebKey : undefined,
      mapMode: body.mapMode !== undefined ? body.mapMode : undefined,
      jdkDir: body.jdkDir,
      androidSdkDir: body.androidSdkDir,
      gradleUserHome: body.gradleUserHome,
    });
    sendJson(res, 200, { ok: true, job });
    return true;
  }
  if (method === 'POST' && p === '/api/android/install') {
    const body = await readBody(req);
    sendJson(res, 200, { ok: true, job: installApkJob(body.variant === 'release' ? 'release' : 'debug', body.uninstallFirst === true) });
    return true;
  }
  if (method === 'GET' && p === '/api/android/download') {
    const variant = url.searchParams.get('variant') === 'release' ? 'release' : 'debug';
    const file = apkPathFor(variant);
    if (!file) throw httpError(404, '尚未构建该版本的 APK');
    serveFileDownload(req, res, file, `FinalTask-${variant}.apk`);
    return true;
  }

  // ---- package ----
  if (method === 'POST' && p === '/api/package') {
    const body = await readBody(req);
    const job = packageJob({
      includeImage: body.includeImage !== false,
      includeSource: body.includeSource !== false,
      apkVariant: body.apkVariant || 'auto',
    });
    sendJson(res, 200, { ok: true, job });
    return true;
  }
  if (method === 'GET' && p === '/api/packages/download') {
    const name = String(url.searchParams.get('file') || '');
    if (!/^[A-Za-z0-9._-]+\.tar\.gz$/.test(name) || name.includes('..')) throw httpError(400, '文件名不合法');
    const file = path.join(DIST_DEPLOY, name);
    if (!exists(file)) throw httpError(404, '部署包不存在');
    serveFileDownload(req, res, file, name);
    return true;
  }

  return false;
}

const server = http.createServer(async (req, res) => {
  try {
    // 仅允许同源/localhost 来源，避免被其他网页跨站调用本地控制台
    const origin = req.headers.origin;
    if (origin && !/^https?:\/\/(127\.0\.0\.1|localhost|\[::1\])(:\d+)?$/i.test(origin)) {
      sendJson(res, 403, { ok: false, error: 'forbidden origin' });
      return;
    }
    const url = new URL(req.url || '/', `http://${HOST}:${PORT}`);
    if (url.pathname.startsWith('/api/')) {
      const handled = await handleApi(req, res, url);
      if (!handled) sendJson(res, 404, { ok: false, error: '接口不存在' });
      return;
    }
    if (req.method !== 'GET' && req.method !== 'HEAD') {
      res.writeHead(405, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('Method Not Allowed');
      return;
    }
    serveStatic(req, res, url.pathname);
  } catch (e) {
    const status = e?.statusCode || 500;
    if (!res.headersSent) sendJson(res, status, { ok: false, error: e?.message || String(e) });
    else {
      try { res.end(); } catch { /* ignore */ }
    }
  }
});

server.requestTimeout = 0;
server.headersTimeout = 30000;

server.on('error', (e) => {
  if (e.code === 'EADDRINUSE') {
    console.error(`[部署平台] 端口 ${PORT} 已被占用。请关闭占用程序，或使用环境变量 DEPLOY_PLATFORM_PORT=其他端口 重新启动。`);
  } else {
    console.error('[部署平台] 启动失败：', e.message);
  }
  process.exit(1);
});

server.listen(PORT, HOST, () => {
  const address = `http://${HOST}:${PORT}`;
  console.log('');
  console.log('  FinalTask · TodayLink 可视化一键部署平台');
  console.log('  ------------------------------------------------');
  console.log(`  控制台地址 : ${address}`);
  console.log('  仅监听本机回环地址，请勿将端口暴露到公网。');
  console.log('  按 Ctrl+C 退出控制台（已启动的服务端容器/进程不会被停止）。');
  console.log('');
  if (OPEN_BROWSER) {
    try {
      if (IS_WIN) spawn('cmd', ['/c', 'start', '', address], { stdio: 'ignore', detached: true, windowsHide: true }).unref();
      else if (process.platform === 'darwin') spawn('open', [address], { stdio: 'ignore', detached: true }).unref();
      else spawn('xdg-open', [address], { stdio: 'ignore', detached: true }).unref();
    } catch { /* ignore */ }
  }
});

function shutdown() {
  for (const res of sseClients) {
    try { res.end(); } catch { /* ignore */ }
  }
  sseClients.clear();
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(0), 800).unref();
}
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
