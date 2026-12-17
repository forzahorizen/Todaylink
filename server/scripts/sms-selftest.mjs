#!/usr/bin/env node
/**
 * 短信验证码接入自检（默认不发请求）。
 *
 *   node scripts/sms-selftest.mjs              # 只看配置与参数校验，不联网
 *   node scripts/sms-selftest.mjs --send       # 真发一条（需要 SMS_TEST_TO / SMS_TEST_CODE）
 *
 * 真实发送必须显式给环境变量，脚本里不写任何真实号码或验证码 ——
 * 这是防止「跑个自检顺手给陌生人发短信」的最后一道闸。
 */
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import fs from 'node:fs';

const require = createRequire(import.meta.url);
const HERE = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(HERE, '..');

// dist 里的模块自己读 process.env，先按服务端的方式加载 .env
const envPath = path.join(ROOT, '.env');
if (fs.existsSync(envPath)) {
  for (const line of fs.readFileSync(envPath, 'utf8').split(/\r?\n/)) {
    const m = line.match(/^\s*([A-Z0-9_]+)\s*=\s*(.*)\s*$/);
    if (!m) continue;
    if (process.env[m[1]] === undefined) process.env[m[1]] = m[2];
  }
}

const distFile = path.join(ROOT, 'dist', 'sms.js');
if (!fs.existsSync(distFile)) {
  console.error('✗ 找不到 dist/sms.js，先在 server 目录跑 npm run build');
  process.exit(2);
}

const { readSmsConfig, sendSmsCode, maskPhone } = require(distFile);

const cfg = readSmsConfig();
console.log('===== 配置 =====');
if (!cfg) {
  console.log('未生效：SMS_ENABLED=0 或缺少 SMS_TEMPLATE_CODE');
} else {
  console.log(`模板编码  ${cfg.template}`);
  console.log(`接口地址  ${cfg.base}/sms/${encodeURIComponent(cfg.template)}`);
  console.log(`超时      ${cfg.timeoutMs}ms`);
  console.log(`默认时长  ${cfg.defaultValidMinutes} 分钟`);
}

console.log('\n===== 参数校验（不会联网） =====');
const cases = [
  ['手机号太短', { to: '1380000', code: '123456' }],
  ['非国内号段', { to: '12800000000', code: '123456' }],
  ['验证码 3 位', { to: '13800000000', code: '123' }],
  ['验证码含符号', { to: '13800000000', code: '12ab!' }],
];
let bad = 0;
for (const [name, input] of cases) {
  const r = await sendSmsCode(input);
  const pass = !r.ok && r.failure && r.failure.startsWith('BAD_');
  if (!pass) bad += 1;
  console.log(`${pass ? '✓' : '✗'} ${name.padEnd(12)} → ${r.failure || '未拦住'} ${r.msg}`);
}

if (!process.argv.includes('--send')) {
  console.log('\n（未加 --send，未发送任何请求）');
  process.exit(bad ? 1 : 0);
}

const to = process.env.SMS_TEST_TO || '';
const code = process.env.SMS_TEST_CODE || '';
if (!to || !code) {
  console.log('\n✗ --send 需要同时给 SMS_TEST_TO 与 SMS_TEST_CODE（真实值只在环境变量里）');
  process.exit(3);
}

console.log(`\n===== 真实发送 → ${maskPhone(to)} =====`);
const r = await sendSmsCode({ to, code });
console.log(JSON.stringify(r, null, 2));
process.exit(r.ok ? 0 : 1);
