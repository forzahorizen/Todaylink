#!/usr/bin/env node
/**
 * 端到端延迟探针（P3）
 *
 * 链路：B 发一条 ephemeral 聊天消息 → 服务端 pushTo(A) → A 的 WebSocket 收到。
 * 用 ephemeral 是为了不落库、不留聊天记录，跑完对账号没有副作用。
 *
 * 用法（必须在 server/ 目录下跑，才能找到 ws 依赖）：
 *   node scripts/latency-probe.mjs [时长秒=60] [间隔毫秒=3000]
 *
 * 账号必须用环境变量提供（不内置任何真实账号/密码）：
 *   BASE_URL / A_ACCOUNT / A_PASSWORD / B_ACCOUNT / B_PASSWORD
 * 账号需已在目标服务端完成配对。
 */

import WebSocket from 'ws';

const BASE = process.env.BASE_URL || 'http://127.0.0.1:8787';
for (const key of ['A_ACCOUNT', 'A_PASSWORD', 'B_ACCOUNT', 'B_PASSWORD']) {
  if (!process.env[key]) {
    console.error(`缺少环境变量 ${key}；用法：A_ACCOUNT=... A_PASSWORD=... B_ACCOUNT=... B_PASSWORD=... node scripts/latency-probe.mjs`);
    process.exit(2);
  }
}
const A = {
  account: process.env.A_ACCOUNT,
  password: process.env.A_PASSWORD,
};
const B = {
  account: process.env.B_ACCOUNT,
  password: process.env.B_PASSWORD,
};
const DURATION_S = Number(process.argv[2] || 60);
const INTERVAL_MS = Number(process.argv[3] || 3000);

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function login(user) {
  const res = await fetch(`${BASE}/api/auth/login`, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ account: user.account, password: user.password }),
  });
  const json = await res.json();
  if (!json.token) throw new Error(`登录失败 ${user.account}: ${JSON.stringify(json)}`);
  return json.token;
}

function openSocket(token) {
  const url = `${BASE.replace('https://', 'wss://').replace('http://', 'ws://')}/ws`;
  return new WebSocket(url, { headers: { authorization: `Bearer ${token}` } });
}

function percentile(sorted, p) {
  if (!sorted.length) return 0;
  return sorted[Math.min(sorted.length - 1, Math.floor(sorted.length * p))];
}

async function main() {
  const [tokenA, tokenB] = await Promise.all([login(A), login(B)]);
  const ws = openSocket(tokenA);
  const inflight = new Map(); // body -> 发出时间
  const samples = [];
  let skipped = 0;

  await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('WS 连接超时')), 10_000);
    ws.once('open', () => {
      clearTimeout(timer);
      resolve();
    });
    ws.once('error', (e) => {
      clearTimeout(timer);
      reject(e);
    });
  });

  ws.on('message', (raw) => {
    let msg;
    try {
      msg = JSON.parse(String(raw));
    } catch {
      return;
    }
    if (msg.type !== 'chat:message') return;
    const sentAt = inflight.get(msg.body);
    if (!sentAt) return;
    inflight.delete(msg.body);
    samples.push(Date.now() - sentAt);
  });

  const rounds = Math.max(1, Math.floor((DURATION_S * 1000) / INTERVAL_MS));
  const startedAt = Date.now();
  for (let i = 0; i < rounds; i += 1) {
    const body = `probe-${startedAt}-${i}`;
    inflight.set(body, Date.now());
    try {
      const res = await fetch(`${BASE}/api/messages`, {
        method: 'POST',
        headers: { 'content-type': 'application/json', authorization: `Bearer ${tokenB}` },
        body: JSON.stringify({ body, ephemeral: true }),
      });
      if (!res.ok) {
        inflight.delete(body);
        skipped += 1;
      }
    } catch {
      inflight.delete(body);
      skipped += 1;
    }
    await sleep(INTERVAL_MS);
  }

  // 给尾部几条留点时间
  await sleep(5000);
  ws.close();

  const sorted = [...samples].sort((a, b) => a - b);
  const report = {
    base: BASE,
    sent: rounds,
    received: samples.length,
    skipped,
    p50: percentile(sorted, 0.5),
    p95: percentile(sorted, 0.95),
    max: sorted.length ? sorted[sorted.length - 1] : 0,
    min: sorted.length ? sorted[0] : 0,
    lossRate: rounds ? Number(((rounds - samples.length) / rounds).toFixed(3)) : 0,
  };
  console.log(JSON.stringify(report, null, 2));
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});
