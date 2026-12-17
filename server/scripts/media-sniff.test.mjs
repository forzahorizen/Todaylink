import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const here = path.dirname(fileURLToPath(import.meta.url));
const { looksLikeMime } = require(path.resolve(here, '..', 'dist', 'mediaSniff.js'));

const B = (...a) => Buffer.from(a);
const S = (s, pad = 0) => Buffer.concat([Buffer.from(s, 'latin1'), Buffer.alloc(pad)]);
const png = B(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00);
const jpeg = B(0xff, 0xd8, 0xff, 0xe0, 0x00);
const gif = S('GIF89a', 4);
const webp = Buffer.concat([S('RIFF', 4), S('WEBP', 4)]);
const wav = Buffer.concat([S('RIFF', 4), S('WAVE', 4)]);
const m4a = Buffer.concat([B(0, 0, 0, 0x20), S('ftypM4A ', 4)]);
const aac = B(0xff, 0xf1, 0x50, 0x80);

let n = 0;
const cases = [
  ['jpeg 正确', () => assert.ok(looksLikeMime('image/jpeg', jpeg))],
  ['png 正确', () => assert.ok(looksLikeMime('image/png', png))],
  ['gif 正确', () => assert.ok(looksLikeMime('image/gif', gif))],
  ['webp 正确', () => assert.ok(looksLikeMime('image/webp', webp))],
  ['wav 正确', () => assert.ok(looksLikeMime('audio/wav', wav))],
  ['m4a 正确', () => assert.ok(looksLikeMime('audio/m4a', m4a))],
  ['aac(ADTS) 正确', () => assert.ok(looksLikeMime('audio/aac', aac))],
  ['jpeg 声明 + png 内容 → 拒绝', () => assert.equal(looksLikeMime('image/jpeg', png), false)],
  ['png 声明 + HTML → 拒绝', () => assert.equal(looksLikeMime('image/png', S('<html>')), false)],
  ['webp 声明 + 只有 RIFF → 拒绝', () => assert.equal(looksLikeMime('image/webp', S('RIFF', 8)), false)],
  ['未知 mime → 拒绝', () => assert.equal(looksLikeMime('application/pdf', S('%PDF')), false)],
];
for (const [name, fn] of cases) {
  fn();
  n += 1;
  console.log(`ok ${n} - ${name}`);
}
console.log(`\n${n}/${cases.length} passed`);
