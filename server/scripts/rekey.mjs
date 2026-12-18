#!/usr/bin/env node
// SPDX-License-Identifier: AGPL-3.0-only
/**
 * DATA_KEY 轮换收尾：把全库字段级密文用当前 DATA_KEY 重新加密。
 *
 * 用法（在 server/ 目录执行）：
 *   node scripts/rekey.mjs              # 演练，不写库
 *   node scripts/rekey.mjs --apply      # 备份数据库后真正重写
 *
 * 必须先设置 DATA_KEY（新钥），轮换期间把旧钥放进 DATA_KEY_OLD。
 * 预期流程：停写/低峰 → DATA_KEY=新钥 DATA_KEY_OLD=旧钥 → npm run build →
 *   node scripts/rekey.mjs --apply → 验证 ok=0 failed 后移除 DATA_KEY_OLD。
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { createRequire } from 'node:module';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const SERVER = path.resolve(__dirname, '..');
const require = createRequire(import.meta.url);
const apply = process.argv.includes('--apply');

if (!process.env.DATA_KEY) {
  try {
    const dotenv = require('dotenv');
    dotenv.config({ path: path.join(SERVER, '.env') });
  } catch (e) {
    console.warn(`[warn] 读取 .env 失败：${e.message}`);
  }
}
if (!process.env.DATA_KEY) {
  console.error('缺少 DATA_KEY 环境变量（.env 里必须配置当前主密钥）');
  process.exit(2);
}
if (!process.env.DATA_KEY_OLD) {
  console.warn('[warn] DATA_KEY_OLD 为空：如果历史密文是用旧钥写的，无法解密的部分会保留并报错');
}

const cryptoMod = await import(pathToFileURL(path.join(SERVER, 'dist', 'crypto.js')).href);
const { reencryptField, hasDataKey, decryptStats } = cryptoMod;
if (!hasDataKey()) {
  console.error('DATA_KEY 格式不对，无法执行 rekey');
  process.exit(2);
}

const Database = require('better-sqlite3');
const dbPath = process.env.DB_PATH || path.join(SERVER, 'data', 'todaylink.db');
if (!fs.existsSync(dbPath)) {
  console.error(`数据库不存在：${dbPath}`);
  process.exit(2);
}

const TARGETS = [
  { table: 'messages', keyCols: ['id'], cols: ['body', 'quote_body'], exists: 'messages' },
  { table: 'memos', keyCols: ['user_id', 'id'], cols: ['title', 'content'], exists: 'memos' },
  { table: 'album_records', keyCols: ['id'], cols: ['body'], exists: 'album_records' },
  { table: 'device_sessions', keyCols: ['id'], cols: ['last_ip_enc'], exists: 'device_sessions' },
  { table: 'sms_codes', keyCols: ['id'], cols: ['code_enc'], exists: 'sms_codes' },
];

const db = new Database(dbPath);
db.pragma('busy_timeout = 5000');

if (apply) {
  const stamp = new Date().toISOString().replace(/[-:T]/g, '').slice(0, 14);
  const bak = `${dbPath}.bak-rekey-${stamp}`;
  try {
    db.prepare('VACUUM INTO ?').run(bak);
  } catch (e) {
    console.error(`备份数据库失败：${e.message}`);
    process.exit(3);
  }
  console.log(`已备份数据库 → ${bak}`);
}

console.log(`模式：${apply ? '写入（--apply）' : '演练（不写库）'} · 数据库：${dbPath}`);
const totals = { changed: 0, failed: 0, scanned: 0 };

for (const target of TARGETS) {
  const exists = db.prepare("SELECT COUNT(*) c FROM sqlite_master WHERE type='table' AND name=?")
    .get(target.table).c > 0;
  if (!exists) continue;
  const rows = db.prepare(`SELECT rowid AS __rowid, * FROM ${target.table}`).all();
  const setSql = target.cols.map((c) => `${c}=?`).join(', ');
  const whereSql = target.keyCols.map((c) => `${c}=?`).join(' AND ');
  const upd = db.prepare(`UPDATE ${target.table} SET ${setSql} WHERE ${whereSql}`);
  let changed = 0;
  let failed = 0;
  const tx = db.transaction((all) => {
    for (const row of all) {
      const values = [];
      let touching = false;
      let ok = true;
      for (const col of target.cols) {
        const raw = row[col];
        totals.scanned += 1;
        if (!raw) {
          values.push(raw);
          continue;
        }
        const r = reencryptField(raw);
        if (!r.ok) {
          failed += 1;
          ok = false;
          values.push(raw);
          console.error(`  [失败] ${target.table} ${target.keyCols.map((k) => row[k]).join('/')} ${col}: ${r.error}`);
          continue;
        }
        if (r.changed) {
          touching = true;
          changed += 1;
          totals.changed += 1;
        }
        values.push(r.value);
      }
      if (apply && touching && ok) {
        upd.run(...values, ...target.keyCols.map((k) => row[k]));
      }
    }
  });
  tx(rows);
  totals.failed += failed;
  console.log(`${target.table}: rows=${rows.length} changed=${changed} failed=${failed}`);
}

const stats = decryptStats();
console.log('');
console.log(`汇总：扫描字段 ${totals.scanned} · 需重写 ${totals.changed} · 失败 ${totals.failed}`);
console.log(`解密失败计数：key_missing=${stats.keyMissing} corrupt=${stats.corrupt}`);
db.close();
if (totals.failed > 0) {
  console.error('存在无法重加密的字段；请核对 DATA_KEY / DATA_KEY_OLD，修复前不要移除旧钥');
  process.exit(1);
}
if (!apply && totals.changed > 0) {
  console.log('演练结束；确认无误后加 --apply 执行。');
}
