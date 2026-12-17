#!/usr/bin/env node
/**
 * 行程回填 CLI：把「有定位点、却一段行程都没有」的日子补上。
 *
 * 逻辑不在这里 —— 直接复用 src/tripbackfill.ts 的 backfillAll()，
 * 和线上每 20 分钟跑一轮的定时任务**是同一份代码**。
 * 这样「手工补一次」和「后台自动补」不会跑出两种结果。
 *
 * 背景：早期行程识别把慢速步行判成静止，导致报告页「行程 / 移动距离」长期显示 0。
 *
 * 用法（在 server/ 下）：
 *   node scripts/repair-trips.mjs                # 演练，只看会补什么
 *   node scripts/repair-trips.mjs --apply        # 真写
 *   node scripts/repair-trips.mjs --days 30 --apply
 *   node scripts/repair-trips.mjs --user <userId> --apply
 *
 * 安全：--apply 前先把库文件复制一份到 data/backups/。
 */

import fs from 'node:fs';
import path from 'node:path';
import { createRequire } from 'node:module';
import { fileURLToPath, pathToFileURL } from 'node:url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const SERVER = path.join(HERE, '..');

const DB_PATH = process.env.DB_PATH || path.join(SERVER, 'data', 'todaylink.db');
const apply = process.argv.includes('--apply');
const argOf = (name, fallback) => {
  const i = process.argv.indexOf(name);
  return i >= 0 ? process.argv[i + 1] : fallback;
};
const days = Number(argOf('--days', '30'));
const userArg = argOf('--user', null);

if (apply && !fs.existsSync(DB_PATH)) {
  console.error(`找不到数据库：${DB_PATH}`);
  process.exit(1);
}

if (apply) {
  const dir = path.join(path.dirname(DB_PATH), 'backups');
  fs.mkdirSync(dir, { recursive: true });
  const stamp = new Date().toISOString().replace(/[-:T]/g, '').slice(0, 14);
  const dst = path.join(dir, `todaylink.db.bak-repair-${stamp}`);
  fs.copyFileSync(DB_PATH, dst);
  console.log(`备份 → ${dst}`);
}

process.env.DB_PATH = DB_PATH;
const require = createRequire(import.meta.url);

/*
 * dotenv 只在 index.js 里生效，独立跑的脚本必须自己加载 .env。
 * 少了这一步，dist/db.js → dist/crypto.js 会因为「DATA_KEY 未配置」直接抛错
 * （服务进程有密钥，脚本进程没有 —— 1.1.6 回滚脚本就踩过同一个坑）。
 * 必须在 import tripbackfill 之前完成，因为那条 import 链会一路加载到 db/crypto。
 */
if (!process.env.DATA_KEY) {
  try {
    const dotenv = require(path.join(SERVER, 'node_modules', 'dotenv'));
    dotenv.config({ path: path.join(SERVER, '.env') });
  } catch (e) {
    console.warn(`[warn] 读取 .env 失败：${e.message}`);
  }
}

const mod = await import(pathToFileURL(path.join(SERVER, 'dist', 'tripbackfill.js')).href);
const { backfillAll, backfillUser } = mod;

console.log(`窗口 ${days} 天 · ${apply ? '真写' : '演练（加 --apply 才动数据）'}`);
console.log('');

const stats = userArg
  ? backfillUser(userArg, days, Date.now(), !apply)
  : backfillAll(days, Date.now(), !apply);

console.log('');
console.log('=== 汇总 ===');
console.log(`补齐 ${stats.daysFilled} 天 · ${stats.trips} 段行程 · ${stats.stays} 处停留`);
console.log(apply ? '已写入。' : '演练结束，未改数据。');

// 顺手把全库分布打出来，便于核对
if (apply) {
  const Database = require(path.join(SERVER, 'node_modules', 'better-sqlite3'));
  const db = new Database(DB_PATH, { readonly: true });
  const rows = db.prepare(`
    SELECT user_id,
           CASE WHEN id GLOB 'srv_trip_*' THEN 'server' ELSE 'client' END AS src,
           COUNT(*) AS c, ROUND(SUM(distance_m)) AS m
    FROM trips GROUP BY user_id, src ORDER BY user_id
  `).all();
  console.log('');
  console.log('=== 行程分布 ===');
  for (const r of rows) {
    console.log(`  ${r.user_id.slice(0, 8)}  ${r.src.padEnd(6)}  ${String(r.c).padStart(4)} 段 / ${r.m} m`);
  }
  db.close();
}
