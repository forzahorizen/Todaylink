#!/usr/bin/env node
/**
 * 1.0.18 HTTP / WS 端到端回归（本地起一个临时服务，不碰线上数据）
 *
 * 覆盖：
 *   1) 老令牌 → 会话令牌（/api/devices/register）；
 *   2) 第二台手机登录 → 生成绑定申请；审批通过后拿到 companion 令牌；
 *   3) 「新设备登录申请」只推给主设备，共享设备的 WS 收不到；
 *   4) 主设备把 device_id 从旧的随机 UUID 迁移到稳定 ID 后，会话与角色保持不变。
 *
 * 跑法：cd server && node scripts/multi-device-http-1.0.18.test.mjs
 */
import { spawn } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import WebSocket from 'ws';

const here = path.dirname(fileURLToPath(import.meta.url));
const serverRoot = path.resolve(here, '..');
const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'tl-http-'));
const PORT = 8899;
const BASE = `http://127.0.0.1:${PORT}`;
const ACCOUNT = `t${Date.now().toString(36)}`;
const PASSWORD = 'test-123456';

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

async function api(pathname, { method = 'GET', body, token } = {}) {
  const res = await fetch(BASE + pathname, {
    method,
    headers: {
      'content-type': 'application/json',
      ...(token ? { authorization: `Bearer ${token}` } : {}),
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  let json = null;
  try {
    json = JSON.parse(text);
  } catch {
    /* ignore */
  }
  return { status: res.status, json, text };
}

function openWs(token) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(`ws://127.0.0.1:${PORT}/ws`, {
      headers: { authorization: `Bearer ${token}` },
    });
    const events = [];
    ws.on('message', (raw) => {
      try {
        events.push(JSON.parse(String(raw)));
      } catch {
        /* ignore */
      }
    });
    ws.on('open', () => resolve({ ws, events }));
    ws.on('error', reject);
  });
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function waitHealth() {
  for (let i = 0; i < 60; i += 1) {
    try {
      const r = await fetch(`${BASE}/api/health`);
      if (r.ok) return true;
    } catch {
      /* not up yet */
    }
    await sleep(300);
  }
  return false;
}

const child = spawn(process.execPath, [path.join(serverRoot, 'dist', 'index.js')], {
  cwd: serverRoot,
  env: {
    ...process.env,
    PORT: String(PORT),
    HTTP_BIND_HOST: '127.0.0.1',
    DB_PATH: path.join(tmpDir, 'todaylink.db'),
    JWT_SECRET: 'test-secret-1018',
    ALLOW_REGISTRATION: 'true',
    ENABLE_APK_DISTRIBUTION: '0',
  },
  stdio: ['ignore', 'pipe', 'pipe'],
});
child.stdout.on('data', () => {});
child.stderr.on('data', (d) => process.stderr.write(String(d)));

try {
  if (!(await waitHealth())) throw new Error('服务没有起来');
  console.log('== 1. 注册 + 老令牌升级 ==');
  const reg = await api('/api/auth/register', {
    method: 'POST',
    body: { account: ACCOUNT, password: PASSWORD, name: '多设备测试' },
  });
  check('注册成功', reg.status === 200 && reg.json?.ok === true, reg.text);
  const legacyToken = reg.json.token;

  const up = await api('/api/devices/register', {
    method: 'POST',
    token: legacyToken,
    body: { deviceId: 'old-uuid-1', deviceName: '主设备 A' },
  });
  check('老令牌换到会话令牌', up.status === 200 && !!up.json?.token, up.text);
  const ownerToken = up.json.token;
  check('角色是 owner', up.json?.deviceRole === 'owner');

  console.log('== 2. 第二台手机申请 → 主设备同意 ==');
  const login2 = await api('/api/auth/login', {
    method: 'POST',
    body: { account: ACCOUNT, password: PASSWORD, deviceId: 'phone-b', deviceName: '共享设备 B' },
  });
  check('第二台手机进入待审批', login2.json?.pending === true, login2.text);
  const { requestId, requestSecret } = login2.json || {};

  const { ws: ownerWs, events: ownerEvents } = await openWs(ownerToken);
  await sleep(300);
  const approve = await api(`/api/devices/requests/${requestId}/approve`, {
    method: 'POST',
    token: ownerToken,
  });
  check('主设备同意成功', approve.status === 200 && approve.json?.ok === true, approve.text);

  const statusRes = await api(`/api/devices/requests/${requestId}/status?secret=${requestSecret}`);
  check('申请方拿到 companion 令牌', statusRes.json?.status === 'approved' && !!statusRes.json?.token);
  const companionToken = statusRes.json.token;
  check('共享设备角色是 companion', statusRes.json?.deviceRole === 'companion');

  console.log('== 3. 新申请只推主设备 ==');
  const { ws: companionWs, events: companionEvents } = await openWs(companionToken);
  await sleep(300);
  ownerEvents.length = 0;
  companionEvents.length = 0;

  const login3 = await api('/api/auth/login', {
    method: 'POST',
    body: { account: ACCOUNT, password: PASSWORD, deviceId: 'phone-c', deviceName: '第三台手机 C' },
  });
  check('第三台手机进入待审批', login3.json?.pending === true, login3.text);
  await sleep(600);

  const ownerGot = ownerEvents.some((e) => e.type === 'device:request');
  const companionGot = companionEvents.some((e) => e.type === 'device:request');
  check('主设备收到 device:request', ownerGot);
  check('共享设备收不到 device:request', !companionGot);

  console.log('== 4. 设备标识迁移（随机 UUID → 稳定 ID） ==');
  const rebind = await api('/api/devices/register', {
    method: 'POST',
    token: ownerToken,
    body: { deviceId: 'u-stable-1', deviceName: '主设备 A' },
  });
  check('迁移后会话 deviceId 已换', rebind.json?.device?.deviceId === 'u-stable-1', rebind.text);
  check('迁移后角色不变（owner）', rebind.json?.deviceRole === 'owner');

  const devices = await api('/api/devices', { token: ownerToken });
  const list = devices.json?.devices || [];
  check('设备列表里旧 id 消失', !list.some((d) => d.deviceId === 'old-uuid-1'));
  check('新 id 是 owner', list.some((d) => d.deviceId === 'u-stable-1' && d.role === 'owner'));

  const me = await api('/api/auth/me', { token: ownerToken });
  check('/auth/me 仍是 owner', me.json?.deviceRole === 'owner');

  ownerWs.close();
  companionWs.close();
  console.log(`\n${failed === 0 ? 'ALL PASS' : 'FAILED'}  ${passed} passed, ${failed} failed`);
} finally {
  child.kill('SIGTERM');
  await sleep(200);
  try {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  } catch {
    /* ignore */
  }
}

process.exit(failed === 0 ? 0 : 1);
