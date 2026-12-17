/**
 * 在本地测试服务端把 qa_a / qa_b 配成一对，并把 token 写到 server/.qa-tokens.json
 * 用法：node scripts/pair-qa.mjs
 * 可用环境变量覆盖：BASE_URL（默认 http://127.0.0.1:8799）、QA_PASSWORD
 */
import fs from 'node:fs';
import path from 'node:path';

const BASE = process.env.BASE_URL || 'http://127.0.0.1:8799';
const QA_PASSWORD = process.env.QA_PASSWORD || 'pass123456';

async function post(path, body, token) {
  const res = await fetch(BASE + path, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: JSON.stringify(body || {}),
  });
  return { status: res.status, json: await res.json().catch(() => ({})) };
}

async function login(account) {
  const r = await post('/api/auth/login', { account, password: QA_PASSWORD });
  if (!r.json.ok) throw new Error(`登录失败 ${account}: ${JSON.stringify(r.json)}`);
  return r.json.token;
}

const tokenA = await login('qa_a');
const tokenB = await login('qa_b');

// 已经配过就直接复用
const pairsA = await fetch(`${BASE}/api/pairs`, { headers: { Authorization: `Bearer ${tokenA}` } })
  .then((r) => r.json())
  .catch(() => ({}));

let paired = Array.isArray(pairsA.pairs) && pairsA.pairs.length > 0;

if (!paired) {
  const code = await post('/api/pairs/code', {}, tokenA);
  if (!code.json.ok) throw new Error(`生成配对码失败 ${JSON.stringify(code.json)}`);
  const redeem = await post('/api/pairs/redeem', { code: code.json.code }, tokenB);
  if (!redeem.json.ok) throw new Error(`兑换失败 ${JSON.stringify(redeem.json)}`);
  console.log(`已配对，code=${code.json.code}`);
} else {
  console.log('已存在配对，跳过');
}

const out = { tokenA, tokenB, base: BASE };
const outFile = path.join(import.meta.dirname, '..', '.qa-tokens.json');
fs.writeFileSync(outFile, JSON.stringify(out, null, 2));
console.log(`token 已写入 ${outFile}`);
