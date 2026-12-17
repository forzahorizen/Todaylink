#!/usr/bin/env node
/**
 * 两侧版本一致性检查
 *
 * 比对四处版本号，任何一处不一致就退出码 1：
 *   1. Android app/build.gradle.kts 的 versionName / versionCode
 *   2. 已打出的 APK 清单（release/TodayLink-*.apk，用 aapt 读，读不到就跳过）
 *   3. 服务端 package.json 的 version
 *   4. 线上 /api/health 返回的 version（BASE 可指定，默认线上地址）
 *
 * 用法：
 *   node scripts/version-check.mjs
 *   BASE=http://127.0.0.1:8787 node scripts/version-check.mjs
 */
import fs from 'node:fs';
import path from 'node:path';
import { execFileSync } from 'node:child_process';

const ROOT = path.resolve(import.meta.dirname, '..', '..'); // repo root
const GRADLE = path.join(ROOT, 'android-app', 'app', 'build.gradle.kts');
const PKG = path.join(ROOT, 'server', 'package.json');
const APK_DIR = path.join(ROOT, 'android-app', 'release');
const BASE = (process.env.BASE || 'http://127.0.0.1:8787').replace(/\/$/, '');

function readGradleVersion() {
  const text = fs.readFileSync(GRADLE, 'utf8');
  const name = /versionName\s*=\s*"([^"]+)"/.exec(text)?.[1];
  const code = /versionCode\s*=\s*(\d+)/.exec(text)?.[1];
  return { name, code };
}

function readApkVersion() {
  try {
    const apks = fs
      .readdirSync(APK_DIR)
      .filter((f) => f.endsWith('.apk'))
      .sort()
      .reverse();
    if (!apks.length) return null;
    const apk = path.join(APK_DIR, apks[0]);
    const aapt = process.env.AAPT || 'aapt';
    const out = execFileSync(aapt, ['dump', 'badging', apk], { encoding: 'utf8' });
    const m = /versionCode='(\d+)' versionName='([^']+)'/.exec(out);
    return m ? { file: apks[0], name: m[2], code: m[1] } : null;
  } catch {
    return null; // 没装 aapt 就跳过，不阻塞
  }
}

async function readServerHealth() {
  try {
    const ctrl = new AbortController();
    const t = setTimeout(() => ctrl.abort(), 8000);
    const res = await fetch(`${BASE}/api/health`, { signal: ctrl.signal });
    clearTimeout(t);
    if (!res.ok) return { error: `HTTP ${res.status}` };
    const body = await res.json();
    return { version: body.version || '(未返回版本号)', uptimeSec: body.uptimeSec };
  } catch (e) {
    return { error: e.message };
  }
}

const gradle = readGradleVersion();
const apk = readApkVersion();
const serverPkg = JSON.parse(fs.readFileSync(PKG, 'utf8'));
const health = await readServerHealth();

const rows = [
  ['Android build.gradle.kts', `${gradle.name} (${gradle.code})`],
  ['APK 清单', apk ? `${apk.name} (${apk.code}) · ${apk.file}` : '跳过（未找到 aapt 或 APK）'],
  ['服务端 package.json', serverPkg.version],
  ['线上 /api/health', health.error ? `不可达：${health.error}` : `${health.version} · uptime ${health.uptimeSec}s`],
];

console.log('===== TodayLink 版本一致性 =====');
for (const [k, v] of rows) console.log(`${k.padEnd(24)}: ${v}`);

const problems = [];
if (!gradle.name || !gradle.code) problems.push('build.gradle.kts 缺少 versionName/versionCode');
if (apk && apk.name !== gradle.name) problems.push(`APK(${apk.name}) ≠ gradle(${gradle.name})`);
if (apk && apk.code !== gradle.code) problems.push(`APK versionCode(${apk.code}) ≠ gradle(${gradle.code})`);
if (serverPkg.version !== gradle.name) problems.push(`服务端(${serverPkg.version}) ≠ 客户端(${gradle.name})`);
if (health.error) {
  problems.push(`服务端不可达（${BASE}）：${health.error}`);
} else if (health.version !== gradle.name) {
  problems.push(`线上服务(${health.version}) ≠ 客户端(${gradle.name})，需要重新部署`);
}

if (problems.length) {
  console.log('\n❌ 不一致：');
  for (const p of problems) console.log(' - ' + p);
  process.exit(1);
}
console.log('\n✅ VERSION CONSISTENT');
