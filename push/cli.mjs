#!/usr/bin/env node
// SPDX-License-Identifier: AGPL-3.0-only
/**
 * TodayLink 推送台命令行（mTLS 客户端证书）
 *
 * 一条命令完成：获取建议版本 →（可选）构建 → 上传并校验 → 发布上线。
 * 走的就是推送台网页用的一套 /api/state、/api/upload、/api/publish，
 * 认证方式为 nginx mTLS 客户端证书（证书/私钥/CA 通过 --tls-dir 或 --ca/--cert/--key 指定）。
 *
 * 典型用法（在 todaylink 源码根目录）：
 *   node push/cli.mjs release --build -m "修复消息同步" --tls-dir push-tls
 *   node push/cli.mjs release --file android-app/app/build/outputs/apk/release/app-release.apk -m "更新"
 *   node push/cli.mjs state --tls-dir push-tls
 */
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import crypto from 'node:crypto';
import https from 'node:https';
import http from 'node:http';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(__dirname, '..');
const MAX_BYTES = 200 * 1024 * 1024;
const IS_WIN = process.platform === 'win32';

function camel(s) {
  return s.replace(/-([a-z])/g, (_, c) => c.toUpperCase());
}

function usage() {
  const lines = `
TodayLink 推送台命令行（mTLS 客户端证书）

用法：
  node push/cli.mjs state   [选项]                       查看身份/线上版本/下一个建议版本
  node push/cli.mjs release [文件] [选项]                上传 → 校验 → 发布（一条命令）
  node push/cli.mjs release --build [选项]               按建议版本构建（Android）→ 上传 → 发布

选项：
  -s, --server <url>        推送台地址（默认 env PUSH_SERVER 或 https://127.0.0.1:19443）
  --tls-dir <dir>           mTLS 证书目录，内含 ca.crt / client.crt / client.key
                            （默认 env PUSH_TLS_DIR，或 <仓库根>/push-tls）
  --ca <pem>                CA 证书（覆盖 tls-dir 的 ca.crt；自签服务器需指定，公网受信证书可省略，env PUSH_CA）
  --cert <pem>              客户端证书（env PUSH_CERT）
  --key <pem>               客户端私钥（env PUSH_KEY）
  -p, --platform <name>     android（默认）| harmony
  --channel <name>          release（默认）| debug
  --device-id <id>          设备标识（16-128 位字母数字 _ -；默认 env PUSH_DEVICE_ID
                            或 ~/.todaylink-push/device-id，首次自动生成并复用）
  --build                   Android 先构建：gradlew assembleRelease -PVERSION_CODE=… -PVERSION_NAME=…
  --build-dir <dir>         Android 工程目录（默认 <仓库根>/android-app）
  --map-mode <mode>         地图构建方式 auto（默认）| full（完整地图包，无 Key 报错）| lite（无地图轻量包）；
                            也支持 env PUSH_MAP_MODE
  --build-cmd <cmd>         自定义构建命令（可用 {versionCode} {versionName} {mapMode} 占位符）
  -f, --file <path>         安装包路径（不给 --build 时必填；--build 时默认取 Gradle 输出）
  -m, --message <text>      更新说明，可重复；也可用 --changelog-file <文件>（每行一条）
  --overwrite               同名安装包内容不同时允许覆盖
  --dry-run                 只打印将要执行的动作（含构建命令），不构建/不上传/不发布
  --insecure                跳过服务端证书校验（仅本机调试）
  --origin <url>            覆盖请求 Origin（默认取 --server 的 origin；须在服务端 ALLOWED_ORIGINS 内）
  --timeout <秒>            上传超时，默认 300
  -h, --help                显示本帮助

示例：
  # 使用 install.sh --push 生成的证书（默认 https://127.0.0.1:19443 + push-tls/）
  node push/cli.mjs release --build -m "修复若干问题" \\
    --tls-dir push-tls

  # 只上传已经打好的包
  node push/cli.mjs release "android-app/app/build/outputs/apk/release/app-release.apk" \\
    -m "更新日志 1" -m "更新日志 2" --tls-dir push-tls

  # 上传内部调试包（channel=debug；服务端须配置 APK_SIGNER_SHA256_DEBUG）
  node push/cli.mjs release app-debug.apk --channel debug -m "内部测试" --tls-dir push-tls
`.trim();
  console.log(lines);
}

function parseArgv(argv) {
  const opts = { messages: [], positional: [] };
  const valueOpts = new Set([
    'server', 'tls-dir', 'ca', 'cert', 'key', 'platform', 'channel', 'device-id',
    'build-dir', 'build-cmd', 'map-mode', 'file', 'message', 'changelog-file', 'origin', 'timeout',
  ]);
  const boolOpts = new Set(['build', 'overwrite', 'insecure', 'dry-run', 'help']);
  const alias = { s: 'server', p: 'platform', f: 'file', m: 'message', h: 'help' };
  const assign = (rawKey, val) => {
    if (rawKey === 'message') opts.messages.push(String(val));
    else opts[camel(rawKey)] = val;
  };
  for (let i = 0; i < argv.length; i += 1) {
    const a = argv[i];
    if (a === '--') {
      opts.positional.push(...argv.slice(i + 1));
      break;
    }
    if (a.startsWith('--')) {
      const eq = a.indexOf('=');
      const key = eq > 0 ? a.slice(2, eq) : a.slice(2);
      let val = eq > 0 ? a.slice(eq + 1) : undefined;
      if (valueOpts.has(key)) {
        if (val === undefined) {
          if (i + 1 >= argv.length) throw new Error(`选项 --${key} 缺少参数`);
          val = argv[++i];
        }
        assign(key, val);
      } else if (boolOpts.has(key)) {
        if (val !== undefined) throw new Error(`选项 --${key} 不带参数`);
        assign(key, true);
      } else {
        throw new Error(`未知选项 --${key}（用 --help 查看用法）`);
      }
      continue;
    }
    if (a.startsWith('-') && a.length === 2) {
      const key = alias[a.slice(1)];
      if (!key) throw new Error(`未知选项 ${a}`);
      if (key === 'help') { opts.help = true; continue; }
      if (i + 1 >= argv.length) throw new Error(`选项 ${a} 缺少参数`);
      assign(key, argv[++i]);
      continue;
    }
    opts.positional.push(a);
  }
  return opts;
}

// ---------------------------------------------------------------- URL / 证书 / 设备标识

function resolveConfig(opts) {
  const serverUrl = String(opts.server || process.env.PUSH_SERVER || 'https://127.0.0.1:19443').replace(/\/+$/, '');
  let parsed;
  try {
    parsed = new URL(serverUrl);
  } catch {
    throw new Error(`--server 地址不合法：${serverUrl}`);
  }
  if (parsed.protocol !== 'https:' && parsed.protocol !== 'http:') {
    throw new Error('--server 只支持 http:// 或 https://');
  }
  const origin = String(opts.origin || process.env.PUSH_ORIGIN || parsed.origin).replace(/\/+$/, '');
  const platform = String(opts.platform || 'android').toLowerCase();
  if (!['android', 'harmony'].includes(platform)) throw new Error('--platform 只能是 android 或 harmony');
  const channel = String(opts.channel || 'release').toLowerCase();
  if (!['release', 'debug'].includes(channel)) throw new Error('--channel 只能是 release 或 debug');
  const mapMode = String(opts.mapMode || process.env.PUSH_MAP_MODE || 'auto').toLowerCase();
  if (!['auto', 'full', 'lite'].includes(mapMode)) throw new Error('--map-mode 只能是 auto / full / lite');

  const tlsDir = opts.tlsDir || process.env.PUSH_TLS_DIR || path.join(ROOT, 'push-tls');
  const explicitCa = opts.ca || process.env.PUSH_CA || '';
  const caPath = explicitCa || path.join(tlsDir, 'ca.crt');
  const certPath = opts.cert || process.env.PUSH_CERT || path.join(tlsDir, 'client.crt');
  const keyPath = opts.key || process.env.PUSH_KEY || path.join(tlsDir, 'client.key');

  let tls = null;
  if (parsed.protocol === 'https:') {
    for (const [label, p] of [['客户端证书', certPath], ['客户端私钥', keyPath]]) {
      if (!fs.existsSync(p)) {
        throw new Error(
          `找不到${label}：${p}\n` +
          '请用 --tls-dir <目录>（内含 ca.crt / client.crt / client.key）或 --cert/--key 指定；' +
          '证书由 install.sh --push 生成在 push-tls/。',
        );
      }
    }
    let ca = null;
    if (explicitCa) {
      if (!fs.existsSync(caPath)) {
        throw new Error(`找不到 CA 证书：${caPath}（--ca 需指向服务端证书的 CA；公网受信证书可省略 --ca）`);
      }
      ca = fs.readFileSync(caPath);
    } else if (fs.existsSync(caPath)) {
      ca = fs.readFileSync(caPath);
    }
    tls = { ca, cert: fs.readFileSync(certPath), key: fs.readFileSync(keyPath) };
  }

  const deviceId = resolveDeviceId(opts.deviceId || process.env.PUSH_DEVICE_ID);
  const timeoutSec = Math.max(10, Number(opts.timeout || 300) || 300);
  return { serverUrl, origin, platform, channel, mapMode, tls, deviceId, timeoutMs: timeoutSec * 1000 };
}

function resolveDeviceId(raw) {
  const valid = (s) => /^[A-Za-z0-9_-]{16,128}$/.test(s);
  if (raw) {
    const id = String(raw).trim();
    if (!valid(id)) throw new Error('--device-id 需为 16-128 位字母、数字、下划线或短横线');
    return id;
  }
  const file = path.join(os.homedir(), '.todaylink-push', 'device-id');
  try {
    const saved = fs.readFileSync(file, 'utf8').trim();
    if (valid(saved)) return saved;
  } catch {
    /* 首次使用 */
  }
  const id = crypto.randomBytes(16).toString('hex');
  try {
    fs.mkdirSync(path.dirname(file), { recursive: true });
    fs.writeFileSync(file, `${id}\n`, { mode: 0o600 });
  } catch (e) {
    console.warn(`[警告] 无法保存设备标识文件 ${file}：${e.message}`);
  }
  return id;
}

function friendlyNetError(err) {
  const code = String(err.code || '');
  if (code === 'ECONNREFUSED') return '连不上推送台（连接被拒绝）：确认地址/端口正确且服务已启动';
  if (code === 'ENOTFOUND') return '找不到主机：检查 --server 地址';
  if (code === 'DEPTH_ZERO_SELF_SIGNED_CERT' || code === 'SELF_SIGNED_CERT_IN_CHAIN'
    || code === 'UNABLE_TO_VERIFY_LEAF_SIGNATURE' || code === 'UNABLE_TO_GET_ISSUER_CERT_LOCALLY'
    || code === 'CERT_UNTRUSTED' || code === 'ERR_TLS_CERT_ALTNAME_INVALID') {
    return `TLS 校验失败（${code}）：自签服务器请把 --ca 指向签发服务端证书的 CA；公网受信证书可省略 --ca（用系统 CA）`;
  }
  if (code === 'ERR_SSL_TLSV1_ALERT_UNKNOWN_CA' || code === 'ERR_SSL_TLSV1_ALERT_CERTIFICATE_UNKNOWN'
    || /alert|client certificate/i.test(String(err.message))) {
    return `TLS 客户端证书未被接受（${err.message}）：确认 --cert/--key 是该推送台白名单里的客户端证书`;
  }
  if (code === 'ECONNRESET') return '连接被重置：可能客户端证书未通过 nginx mTLS 校验或上传超时';
  return err.message || String(err);
}

// ---------------------------------------------------------------- HTTP

function makeClient(cfg, opts) {
  const doRequest = (method, pathname, { headers = {}, body = null, timeoutMs = 30_000 } = {}) => new Promise((resolve, reject) => {
    const u = new URL(cfg.serverUrl + pathname);
    const mod = u.protocol === 'https:' ? https : http;
    const reqOpts = { method, headers, timeout: timeoutMs };
    if (u.protocol === 'https:' && cfg.tls) {
      if (cfg.tls.ca) reqOpts.ca = cfg.tls.ca;
      reqOpts.cert = cfg.tls.cert;
      reqOpts.key = cfg.tls.key;
      reqOpts.rejectUnauthorized = !opts.insecure;
    }
    const req = mod.request(u, reqOpts, (res) => {
      const chunks = [];
      res.on('data', (c) => chunks.push(c));
      res.on('end', () => {
        const text = Buffer.concat(chunks).toString('utf8');
        let json = null;
        try { json = JSON.parse(text); } catch { /* 非 JSON（如 nginx 错误页） */ }
        resolve({ status: res.statusCode || 0, text, json });
      });
    });
    req.on('timeout', () => req.destroy(Object.assign(new Error('请求超时'), { code: 'ETIMEDOUT' })));
    req.on('error', (e) => reject(new Error(friendlyNetError(e))));
    if (body && typeof body.pipe === 'function') {
      body.on('error', (e) => req.destroy(e));
      body.pipe(req);
    } else {
      if (body) req.write(body);
      req.end();
    }
  });
  return doRequest;
}

function lockedMessage(json, deviceId) {
  const until = json?.lockedUntil
    ? new Date(Number(json.lockedUntil)).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })
    : '';
  const why = json?.lockReason === 'device_mismatch' ? '（证书在另一台“设备”上使用：设备标识与首次绑定的不一致）' : '';
  return [
    `该客户端证书已被锁定${why}${until ? `，解锁时间：${until}` : ''}。`,
    `本次设备标识：${deviceId}`,
    '首次请求会把证书绑定到当时的设备标识；同一台机器请固定用同一个 --device-id。',
    '如果之前已在浏览器里用过这张证书，可把浏览器 localStorage 的 tl_push_device 值传给 --device-id；',
    '或在推送台服务器上清除 push-data/data/upload.db 里 cert_devices 对应行后重试。',
  ].join('\n');
}

// ---------------------------------------------------------------- 子命令

async function cmdState(cfg, opts) {
  const request = makeClient(cfg, opts);
  const r = await request('GET', `/api/state?platform=${cfg.platform}&channel=${cfg.channel}`, {
    headers: { 'X-Device-Id': cfg.deviceId, Origin: cfg.origin },
  });
  if (r.status === 423) throw new Error(lockedMessage(r.json, cfg.deviceId));
  if (r.status !== 200 || !r.json?.ok) {
    throw new Error(`获取状态失败（HTTP ${r.status}）：${r.json?.message || r.text.slice(0, 200)}`);
  }
  const s = r.json;
  console.log(`推送台   : ${cfg.serverUrl}`);
  console.log(`身份     : ${s.identity?.name || '—'}  (${String(s.identity?.fingerprint || '').slice(0, 16)}…)`);
  console.log(`设备标识 : ${cfg.deviceId}`);
  console.log(`平台/渠道: ${cfg.platform} / ${cfg.channel}`);
  console.log(`线上版本 : ${s.current?.versionName ? `${s.current.versionName} (code ${s.current.versionCode})` : '（尚无）'}`);
  console.log(`建议版本 : ${s.next.versionName} (code ${s.next.versionCode})`);
  if (s.buildCommand) console.log(`构建命令 :\n  ${String(s.buildCommand).split('\n').join('\n  ')}`);
  return s;
}

async function cmdRelease(cfg, opts) {
  const request = makeClient(cfg, opts);
  const state = await cmdState(cfg, opts);

  const next = state.next || {};
  const task = cfg.channel === 'debug' ? 'assembleDebug' : 'assembleRelease';
  const buildDir = path.resolve(String(opts.buildDir || process.env.PUSH_BUILD_DIR || path.join(ROOT, 'android-app')));
  const defaultApk = path.join(
    buildDir, 'app', 'build', 'outputs', 'apk',
    cfg.channel === 'debug' ? 'debug' : 'release',
    cfg.channel === 'debug' ? 'app-debug.apk' : 'app-release.apk',
  );
  const inputFile = opts.file || opts.positional[1] || '';

  if (opts.dryRun) {
    console.log('\n[dry-run] 计划：');
    if (opts.build) {
      if (cfg.platform === 'harmony') {
        console.log('  - 鸿蒙 .hap 需用 DevEco Studio 构建，--build 不适用（请用 --file 指定 .hap）');
      } else if (opts.buildCmd) {
        const cmd = String(opts.buildCmd)
          .replaceAll('{versionCode}', String(next.versionCode ?? ''))
          .replaceAll('{versionName}', String(next.versionName ?? ''))
          .replaceAll('{mapMode}', cfg.mapMode);
        console.log(`  - 构建：${cmd}（cwd=${buildDir}）`);
      } else {
        const g = IS_WIN ? 'gradlew.bat' : './gradlew';
        console.log(`  - 构建：cd "${buildDir}" && ${g} ${task} -PVERSION_CODE=${next.versionCode} -PVERSION_NAME=${next.versionName} -PMAP_MODE=${cfg.mapMode}`);
      }
    }
    console.log(`  - 上传：${opts.build ? (inputFile || defaultApk) : (inputFile || '（缺少 --file）')}`);
    console.log(`  - 发布：${cfg.platform} / ${cfg.channel}，更新说明 ${opts.messages.length ? opts.messages.length + ' 条（命令行）' : (opts.changelogFile ? '来自文件' : '默认「更新至 <versionName>」')}`);
    return;
  }

  // 1) 可选构建
  if (opts.build) {
    if (cfg.platform === 'harmony') {
      throw new Error('鸿蒙 .hap 需用 DevEco Studio 构建，请用 --file 指定已签名 .hap');
    }
    if (opts.buildCmd) {
      const cmd = String(opts.buildCmd)
        .replaceAll('{versionCode}', String(next.versionCode ?? ''))
        .replaceAll('{versionName}', String(next.versionName ?? ''))
        .replaceAll('{mapMode}', cfg.mapMode);
      console.log(`\n▶ 构建（自定义命令）：${cmd}`);
      const r = spawnSync(cmd, { cwd: buildDir, stdio: 'inherit', shell: true, env: process.env });
      if (r.error) throw new Error(`构建命令启动失败：${r.error.message}`);
      if (r.status !== 0) throw new Error(`构建命令失败（退出码 ${r.status ?? 'signal'}）`);
    } else {
      const gradle = IS_WIN ? 'gradlew.bat' : './gradlew';
      const args = [task, `-PVERSION_CODE=${next.versionCode}`, `-PVERSION_NAME=${next.versionName}`, `-PMAP_MODE=${cfg.mapMode}`];
      console.log(`\n▶ 构建：cd "${buildDir}" && ${gradle} ${args.join(' ')}`);
      if (!fs.existsSync(buildDir)) throw new Error(`找不到 Android 工程目录：${buildDir}（用 --build-dir 指定）`);
      const r = spawnSync(gradle, args, { cwd: buildDir, stdio: 'inherit', shell: IS_WIN, env: process.env });
      if (r.error) throw new Error(`无法启动 ${gradle}：${r.error.message}`);
      if (r.status !== 0) throw new Error(`Gradle 构建失败（退出码 ${r.status ?? 'signal'}）`);
    }
  }

  // 2) 定位安装包
  const file = path.resolve(inputFile || (opts.build ? defaultApk : ''));
  if (!inputFile && !opts.build) {
    throw new Error('缺少安装包：把文件放在 release 后面，或用 --file <路径> 指定；Android 也可加 --build 先构建');
  }
  const st = await fsp.stat(file).catch(() => null);
  if (!st || !st.isFile()) throw new Error(`安装包不存在：${file}`);
  const ext = cfg.platform === 'harmony' ? '.hap' : '.apk';
  if (!file.toLowerCase().endsWith(ext)) throw new Error(`当前平台 ${cfg.platform} 只接受 ${ext} 文件：${path.basename(file)}`);
  if (st.size <= 0) throw new Error('安装包是空文件');
  if (st.size > MAX_BYTES) throw new Error(`安装包 ${(st.size / 1048576).toFixed(1)} MB 超过上限 200 MB`);

  // 3) 上传（原始字节流）
  console.log(`\n▶ 上传 ${path.basename(file)}（${(st.size / 1048576).toFixed(1)} MB）→ ${cfg.serverUrl}`);
  const up = await request('POST', `/api/upload?platform=${cfg.platform}&channel=${cfg.channel}`, {
    headers: {
      'X-CSRF-Token': state.token,
      'X-Device-Id': cfg.deviceId,
      'X-File-Name': encodeURIComponent(path.basename(file)),
      'Content-Type': 'application/octet-stream',
      'Content-Length': String(st.size),
      Origin: cfg.origin,
    },
    body: fs.createReadStream(file),
    timeoutMs: cfg.timeoutMs,
  });
  if (up.status === 423) throw new Error(lockedMessage(up.json, cfg.deviceId));
  if (up.status !== 200 || !up.json?.ok) {
    const j = up.json || {};
    const lines = [`上传被拒绝（HTTP ${up.status}）${j.message ? `：${j.message}` : ''}`];
    if (Array.isArray(j.problems)) for (const p of j.problems) lines.push(`  - ${p}`);
    if (!up.json && up.text) lines.push(up.text.slice(0, 300));
    throw new Error(lines.join('\n'));
  }
  const info = up.json.info || up.json.apk || {};
  for (const w of up.json.warnings || []) console.log(`  ⚠ ${w}`);
  console.log(`✓ 上传并通过校验：${info.versionName}（code ${info.versionCode}）`);

  // 4) 发布
  const changelog = [...opts.messages];
  if (opts.changelogFile) {
    let text = '';
    try {
      text = await fsp.readFile(String(opts.changelogFile), 'utf8');
    } catch (e) {
      throw new Error(`读取 --changelog-file 失败：${e.message}`);
    }
    changelog.push(...text.split(/\r?\n/).map((s) => s.trim()).filter(Boolean));
  }
  const lines = changelog.map((s) => String(s).slice(0, 200)).filter(Boolean).slice(0, 10);
  if (!lines.length) lines.push(`更新至 ${info.versionName}`);

  const pub = await request('POST', '/api/publish', {
    headers: {
      'Content-Type': 'application/json',
      'X-CSRF-Token': state.token,
      'X-Device-Id': cfg.deviceId,
      Origin: cfg.origin,
    },
    body: JSON.stringify({ uploadId: up.json.uploadId, changelog: lines, overwrite: !!opts.overwrite }),
    timeoutMs: 60_000,
  });
  if (pub.status === 423) throw new Error(lockedMessage(pub.json, cfg.deviceId));
  if (pub.status !== 200 || !pub.json?.ok) {
    throw new Error(`发布失败（HTTP ${pub.status}）：${pub.json?.message || pub.text.slice(0, 300)}`);
  }
  const m = pub.json.manifest || {};
  console.log(`✓ 已发布 ${m.versionName}（code ${m.versionCode}）至 ${cfg.platform}/${cfg.channel}`);
  console.log(`  下载地址: ${pub.json.url}`);
  console.log(`  SHA-256 : ${m.sha256}`);
  console.log(`  更新说明:`);
  for (const l of m.changelog || lines) console.log(`   - ${l}`);
}

async function main() {
  const opts = parseArgv(process.argv.slice(2));
  if (opts.help || !opts.positional.length) {
    usage();
    process.exitCode = opts.help ? 0 : 1;
    return;
  }
  const cmd = String(opts.positional[0]).toLowerCase();
  if (!['state', 'release', 'push', 'upload'].includes(cmd)) {
    throw new Error(`未知子命令：${opts.positional[0]}（支持 state / release；--help 查看用法）`);
  }
  const cfg = resolveConfig(opts);
  if (cmd === 'state') {
    await cmdState(cfg, opts);
    return;
  }
  await cmdRelease(cfg, opts);
}

main().catch((e) => {
  console.error(`\n✗ ${e.message || e}`);
  process.exit(1);
});
