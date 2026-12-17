#!/usr/bin/env node
/**
 * 1.0.18 多设备语义回归测试（不需要联网、不需要起服务）
 *
 * 覆盖两条最容易回退的规则：
 *   1) 「在不在」只看主设备心跳 —— 共享设备的心跳不能把账号刷成在线；
 *   2) 主设备判定按 device_id，切换主设备后以新主设备为准。
 *
 * 跑法：
 *   cd server && node scripts/multi-device-1.0.18.test.mjs
 * 依赖 dist/（先 npm run build 或 ./node_modules/.bin/tsc -p tsconfig.json）。
 */
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'tl-multi-'));
process.env.DB_PATH = path.join(tmpDir, 'todaylink.db');
// 避免任何环境依赖：这两条在 db.ts 里被读取前就要设好
process.env.JWT_SECRET = process.env.JWT_SECRET || 'test-secret';

const { db, uuid, nowMs } = await import('../dist/db.js');
const { createSession, switchPrimary } = await import('../dist/sessions.js');
const { touchPresence } = await import('../dist/presence.js');
const { aliveState } = await import('../dist/alive.js');

let passed = 0;
let failed = 0;

function check(name, cond, extra = '') {
  if (cond) {
    passed += 1;
    console.log(`  ✓ ${name}`);
  } else {
    failed += 1;
    console.log(`  ✗ ${name} ${extra}`);
  }
}

function insertOldPoint(userId, deviceId, ageMs) {
  const ts = nowMs() - ageMs;
  db.prepare(
    `INSERT INTO location_points (id,user_id,device_id,ts,lat,lon,accuracy,speed,bearing,provider,steps,moving)
     VALUES (?,?,?,?,0,0,10,0,0,'gps',0,0)`,
  ).run(uuid(), userId, deviceId, ts);
}

try {
  console.log('== 1. 共享设备在线 ≠ 人在线 ==');
  const u1 = uuid();
  db.prepare('INSERT INTO users (id,account,password_hash,name,created_at) VALUES (?,?,?,?,?)')
    .run(u1, `u${u1.slice(0, 6)}`, 'x', '测试用户', nowMs());
  createSession(u1, 'device-owner', '主设备', 'android', 'owner');
  createSession(u1, 'device-share', '共享设备', 'android', 'companion');
  // 主设备 40 分钟前最后一次上报：人早就不在了
  insertOldPoint(u1, 'device-owner', 40 * 60_000);
  // 共享设备刚刚还有心跳：以前这会把账号刷成「在线」
  touchPresence(u1, 'device-share');
  const st1 = aliveState(u1);
  check('只有共享设备有心跳时判为离线', st1.online === false, `online=${st1.online}`);
  check('静默时长按主设备算（≈40 分钟）', st1.silentMs >= 39 * 60_000, `silentMs=${st1.silentMs}`);

  // 主设备恢复心跳 → 在线
  touchPresence(u1, 'device-owner');
  const st2 = aliveState(u1);
  check('主设备有心跳时判为在线', st2.online === true, `online=${st2.online}`);

  console.log('== 2. 切换主设备后按新主设备判定 ==');
  const u2 = uuid();
  db.prepare('INSERT INTO users (id,account,password_hash,name,created_at) VALUES (?,?,?,?,?)')
    .run(u2, `v${u2.slice(0, 6)}`, 'x', '测试用户2', nowMs());
  const s1 = createSession(u2, 'a-phone', 'A', 'android', 'owner');
  const s2 = createSession(u2, 'b-phone', 'B', 'android', 'companion');
  insertOldPoint(u2, 'a-phone', 40 * 60_000);
  insertOldPoint(u2, 'b-phone', 40 * 60_000);
  touchPresence(u2, 'a-phone'); // 旧主设备还在发心跳
  check('切换前：旧主设备在线', aliveState(u2).online === true);

  switchPrimary(u2, s2.id);
  const st3 = aliveState(u2);
  check('切换后：旧主设备的心跳不再算数', st3.online === false, `online=${st3.online}`);
  touchPresence(u2, 'b-phone');
  check('切换后：新主设备心跳生效', aliveState(u2).online === true);
  check('会话角色已互换', (() => {
    const a = db.prepare('SELECT role FROM device_sessions WHERE id=?').get(s1.id);
    return a.role === 'companion';
  })());

  console.log(`\n${failed === 0 ? 'ALL PASS' : 'FAILED'}  ${passed} passed, ${failed} failed`);
} finally {
  try {
    db.close();
  } catch {
    /* ignore */
  }
  fs.rmSync(tmpDir, { recursive: true, force: true });
}

process.exit(failed === 0 ? 0 : 1);
