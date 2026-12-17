#!/usr/bin/env node
/**
 * 时区标准合规自检（可随开源仓库分发、CI 也可跑）：
 *   cd server && npm run build && npm run test:timezone
 *
 * 校验两件事：
 *  1. 所有官方部署入口（Dockerfile / 两份 compose / install.sh / 平台 / .env 模板）
 *     都固定 Asia/Shanghai（北京时间，UTC+8），防止后续修改把标准时区改丢；
 *  2. 运行时即使宿主机/容器是 TZ=UTC，加载 dist/tz.js 后 Node 本地时间也是 UTC+8。
 */
import fs from 'node:fs';
import path from 'node:path';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const HERE = path.dirname(fileURLToPath(import.meta.url));
const SERVER = path.resolve(HERE, '..');
const ROOT = path.resolve(SERVER, '..');

let failed = 0;
function check(name, ok, detail = '') {
  console.log(`${ok ? '✓' : '✗'} ${name}${detail ? ' — ' + detail : ''}`);
  if (!ok) failed += 1;
}
function read(rel) {
  try { return fs.readFileSync(path.join(ROOT, rel), 'utf8'); } catch { return ''; }
}

const TZ = 'Asia/Shanghai';

// 1) 静态约定：官方部署链路必须包含标准时区
check('server/src/tz.ts 强制 Asia/Shanghai',
  /process\.env\.TZ\s*=\s*['"]Asia\/Shanghai['"]/.test(read('server/src/tz.ts')));
check('server/src/index.ts 首行导入 tz',
  /import\s+\{[^}]*\}\s+from\s+['"]\.\/tz['"]/.test(read('server/src/index.ts').slice(0, 400)));

const dockerfile = read('server/Dockerfile');
check('Dockerfile ENV TZ=Asia/Shanghai', dockerfile.includes(`TZ=${TZ}`));
check('Dockerfile 安装 tzdata 并设置 /etc/localtime',
  dockerfile.includes('tzdata') && dockerfile.includes('/etc/localtime'));

for (const rel of ['server/docker-compose.yml', 'deploy/linux/docker-compose.bundle.yml']) {
  const text = read(rel);
  check(`${rel} 固定 TZ`, new RegExp(`TZ:\\s*["']?${TZ}["']?`).test(text));
}

const install = read('deploy/linux/install.sh');
check('install.sh 设置系统时区 Asia/Shanghai',
  install.includes('set-timezone Asia/Shanghai') && install.includes(`TZ=${TZ}`));
check('install.sh .env 固定 TZ=Asia/Shanghai',
  install.includes(`TZ=${TZ}`) || /set_env TZ Asia\/Shanghai/.test(install));

check('server/.env.example 固定 TZ=Asia/Shanghai', read('server/.env.example').includes(`TZ=${TZ}`));
check('deploy/platform/server.mjs 固定北京时间',
  read('deploy/platform/server.mjs').includes(`process.env.TZ = '${TZ}'`));
check('admin/admin.js 固定北京时间展示',
  read('admin/admin.js').includes(`Asia/Shanghai`));
check('Android TimeUtils 固定北京时间', read('android-app/app/src/main/java/com/todaylink/app/core/TimeUtils.kt').includes(TZ));

// 2) 运行时：强制先把进程时区设成 UTC，再加载 dist/tz.js，应恢复为 UTC+8
const distTz = path.join(SERVER, 'dist', 'tz.js');
if (!fs.existsSync(distTz)) {
  check('server/dist/tz.js 存在（先 npm run build）', false);
} else {
  process.env.TZ = 'UTC';
  const before = new Date().getTimezoneOffset();
  const mod = require(distTz);
  const after = new Date().getTimezoneOffset();
  check('tz.ts 导出 APP_TIMEZONE', mod.APP_TIMEZONE === TZ, String(mod.APP_TIMEZONE));
  check('加载后时区偏移为 UTC+8（-480 分钟）', before === 0 && after === -480, `before=${before} after=${after}`);
}

console.log('');
if (failed) {
  console.error(`✗ 时区标准校验未通过：${failed} 项`);
  process.exit(1);
}
console.log('✓ 时区标准校验通过（Asia/Shanghai，UTC+8）');
