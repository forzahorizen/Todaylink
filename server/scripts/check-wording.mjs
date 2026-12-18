#!/usr/bin/env node
// SPDX-License-Identifier: AGPL-3.0-only
/**
 * 对外口径守卫：禁止把当前实现宣传成「端到端加密 / E2EE」。
 *
 * 当前实现是：传输 HTTPS/TLS（也允许显式 HTTP 自建），存储做服务端字段级静态加密
 * （AES-256-GCM，密钥在服务端，服务端可解密）；定位目前明文入库。
 * 允许在明确否认/解释的注释与文档里出现这些词，所以用了白名单。
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..');
const forbidden = /(端到端加密|E2EE|end[- ]to[- ]end\s+encryption)/i;
const allowFiles = new Set([
  'server/src/crypto.ts',
  'server/scripts/check-wording.mjs',
  'docs/SECURITY-MODEL.md',
  'android-app/app/src/main/java/com/todaylink/app/ui/ChatSyncScreen.kt',
]);
const skipDirs = new Set(['node_modules', '.git', '.runtime', 'dist', 'build', 'oh_modules', '.gradle', 'release', 'design']);
const exts = new Set(['.md', '.kt', '.ts', '.mjs', '.js', '.json', '.ets', '.html', '.yml', '.yaml', '.txt', '.sh', '.ps1']);

const hits = [];
function walk(dir) {
  for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
    const abs = path.join(dir, ent.name);
    const rel = path.relative(root, abs).replace(/\\/g, '/');
    if (ent.isDirectory()) {
      if (skipDirs.has(ent.name)) continue;
      walk(abs);
      continue;
    }
    if (!ent.isFile() || !exts.has(path.extname(ent.name).toLowerCase())) continue;
    if (allowFiles.has(rel)) continue;
    let text = '';
    try { text = fs.readFileSync(abs, 'utf8'); } catch { continue; }
    for (const [i, line] of text.split(/\r?\n/).entries()) {
      if (!forbidden.test(line)) continue;
      // 明确的否认/解释句允许出现在任何文档里
      if (/(不是|并非|不冒充|非)\s*(端到端|E2EE)|not\s+(end-to-end|e2ee)/i.test(line)) continue;
      hits.push(`${rel}:${i + 1}: ${line.trim().slice(0, 200)}`);
    }
  }
}
walk(root);

if (hits.length) {
  console.error('发现可能误导的加密口径（当前不是端到端加密）：');
  for (const h of hits) console.error('  ' + h);
  console.error(`共 ${hits.length} 处；请改为「服务端字段级静态加密」或明确说明不是端到端。`);
  process.exit(1);
}
console.log('check-wording OK：未发现误导性的端到端加密宣称');
