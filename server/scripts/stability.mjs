#!/usr/bin/env node
/**
 * TodayLink 稳定性压测
 *
 * 目标：验证「后台不断」这条底线，而不是刷 QPS。
 *  1) 连续 K 条 WebSocket 长连接，每 5 秒 ping，统计 RTT 与掉线次数
 *  2) 期间持续打 /api/health，统计可用率
 *  3) 主动掐断一半连接，验证服务端不受影响、客户端能立刻重连
 *
 * 用法：
 *   BASE=http://127.0.0.1:8787 ACCOUNT=xxx PASSWORD=xxx CONNS=4 DURATION=60 \
 *     node scripts/stability.mjs
 */
import WebSocket from 'ws';

const BASE = (process.env.BASE || 'http://127.0.0.1:8787').replace(/\/$/, '');
const ACCOUNT = process.env.ACCOUNT || '';
const PASSWORD = process.env.PASSWORD || '';
const CONNS = Number(process.env.CONNS || 4);
const DURATION = Number(process.env.DURATION || 60);
const PING_MS = Number(process.env.PING_MS || 5000);

if (!ACCOUNT || !PASSWORD) {
  console.error('缺少 ACCOUNT / PASSWORD 环境变量');
  process.exit(2);
}

const wsBase = BASE.replace(/^http/, 'ws');
const stats = {
  healthOk: 0,
  healthFail: 0,
  pings: 0,
  pongs: 0,
  drops: 0,
  reconnects: 0,
  rtt: [],
};

async function login() {
  const res = await fetch(`${BASE}/api/auth/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ account: ACCOUNT, password: PASSWORD }),
  });
  const body = await res.json();
  if (!res.ok || !body.token) throw new Error(`登录失败: ${res.status} ${JSON.stringify(body)}`);
  return body.token;
}

function openSocket(token, id) {
  return new Promise((resolve) => {
    const ws = new WebSocket(`${wsBase}/ws?token=${encodeURIComponent(token)}`);
    let opened = false;
    ws.on('open', () => {
      opened = true;
      resolve(ws);
    });
    ws.on('message', (raw) => {
      try {
        const msg = JSON.parse(String(raw));
        if (msg.type === 'pong') {
          stats.pongs += 1;
          if (msg.echo) stats.rtt.push(Date.now() - msg.echo);
        }
      } catch {
        /* ignore */
      }
    });
    ws.on('error', () => {
      if (!opened) resolve(null);
    });
    ws.on('close', () => {
      if (opened) stats.drops += 1;
    });
    setTimeout(() => {
      if (!opened) resolve(null);
    }, 8000);
    void id;
  });
}

async function main() {
  console.log(`[stability] ${BASE} 连接数=${CONNS} 时长=${DURATION}s`);
  const token = await login();
  console.log('[stability] 登录成功');

  const sockets = [];
  for (let i = 0; i < CONNS; i += 1) {
    const ws = await openSocket(token, i);
    if (ws) sockets.push(ws);
    else console.warn(`[stability] 第 ${i + 1} 条连接建立失败`);
  }
  console.log(`[stability] 已建立 ${sockets.length}/${CONNS} 条长连接`);

  const pingTimer = setInterval(() => {
    for (const ws of sockets) {
      if (ws.readyState === WebSocket.OPEN) {
        stats.pings += 1;
        ws.send(JSON.stringify({ type: 'ping', echo: Date.now() }));
      }
    }
  }, PING_MS);

  const healthTimer = setInterval(async () => {
    try {
      const ctrl = new AbortController();
      const t = setTimeout(() => ctrl.abort(), 5000);
      const res = await fetch(`${BASE}/api/health`, { signal: ctrl.signal });
      clearTimeout(t);
      if (res.ok) stats.healthOk += 1;
      else stats.healthFail += 1;
    } catch {
      stats.healthFail += 1;
    }
  }, 2000);

  // 中途掐断一半，验证服务端不被拖垮、重连可用
  setTimeout(async () => {
    const half = sockets.slice(0, Math.max(1, Math.floor(sockets.length / 2)));
    for (const ws of half) {
      try {
        ws.terminate();
      } catch {
        /* ignore */
      }
    }
    console.log(`[stability] 主动掐断 ${half.length} 条连接`);
    for (let i = 0; i < half.length; i += 1) {
      const ws = await openSocket(token, 100 + i);
      if (ws) {
        stats.reconnects += 1;
        sockets.push(ws);
      }
    }
    console.log(`[stability] 重连成功 ${stats.reconnects}/${half.length}`);
  }, Math.floor(DURATION * 1000 * 0.5));

  await new Promise((r) => setTimeout(r, DURATION * 1000));
  clearInterval(pingTimer);
  clearInterval(healthTimer);

  // 先统计存活连接，再关闭，否则永远是 0
  const alive = sockets.filter((w) => w.readyState === WebSocket.OPEN).length;

  for (const ws of sockets) {
    try {
      ws.close(1000, 'bye');
    } catch {
      /* ignore */
    }
  }

  const rtt = stats.rtt.sort((a, b) => a - b);
  const pct = (p) => (rtt.length ? rtt[Math.min(rtt.length - 1, Math.floor(rtt.length * p))] : -1);
  const totalHealth = stats.healthOk + stats.healthFail;

  console.log('\n===== 结果 =====');
  console.log(`健康检查可用率 : ${totalHealth ? ((stats.healthOk / totalHealth) * 100).toFixed(2) : '0'}% (${stats.healthOk}/${totalHealth})`);
  console.log(`心跳            : ping ${stats.pings} / pong ${stats.pongs}`);
  console.log(`RTT p50/p95/max : ${pct(0.5)} / ${pct(0.95)} / ${rtt.length ? rtt[rtt.length - 1] : -1} ms`);
  console.log(`掉线 / 重连     : ${stats.drops} / ${stats.reconnects}`);
  console.log(`结束时存活连接  : ${alive}`);

  const pass =
    totalHealth > 0 &&
    stats.healthOk / totalHealth >= 0.99 &&
    stats.pongs >= stats.pings * 0.9 &&
    stats.reconnects >= 1 &&
    alive >= Math.max(1, Math.floor(CONNS / 2));
  console.log(pass ? '✅ STABILITY PASS' : '❌ STABILITY FAIL');
  process.exit(pass ? 0 : 1);
}

main().catch((e) => {
  console.error('[stability] 失败', e);
  process.exit(1);
});
