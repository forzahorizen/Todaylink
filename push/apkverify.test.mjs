/**
 * APK v2 验签回归：
 *   - 正式 1.5.3 APK → 返回 release 证书 SHA-256；
 *   - 篡改任意内容字节 → 必须抛错；
 *   - debug APK → 返回 debug 证书 SHA-256。
 */
import assert from 'node:assert/strict';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { verifyApkV2 } from './apkverify.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const releaseApk = path.resolve(here, '..', 'release', 'TodayLink-1.5.3-release.apk');
const debugApk = path.resolve(here, '..', 'android-app', 'app', 'build', 'outputs', 'apk', 'debug', 'app-debug.apk');
const RELEASE_CERT = '472b0b1d97dd01bcd666ff2850ff99bd060760b1aa1c6bad7c64cb022ac98fee';

const got = await verifyApkV2(releaseApk);
assert.equal(got, RELEASE_CERT);
console.log('ok release signer', got);

const tmp = path.join(os.tmpdir(), `tl-apk-tamper-${process.pid}.apk`);
await fsp.copyFile(releaseApk, tmp);
const fd = fs.openSync(tmp, 'r+');
const b = Buffer.alloc(1);
fs.readSync(fd, b, 0, 1, 4096);
b[0] ^= 0xff;
fs.writeSync(fd, b, 0, 1, 4096);
fs.closeSync(fd);
let rejected = false;
try {
  await verifyApkV2(tmp);
} catch {
  rejected = true;
}
await fsp.unlink(tmp).catch(() => {});
assert.equal(rejected, true);
console.log('ok tampered APK rejected');

if (fs.existsSync(debugApk)) {
  const dbg = await verifyApkV2(debugApk);
  assert.match(dbg, /^[0-9a-f]{64}$/);
  assert.notEqual(dbg, RELEASE_CERT);
  console.log('ok debug signer', dbg);
}
console.log('\nALL PASS');
