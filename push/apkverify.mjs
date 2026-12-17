/**
 * APK Signature Scheme v2 完整性校验（纯 Node，无 Java/apksigner 依赖）。
 *
 * 之前只从 v2 块里读第一张证书的 SHA-256 做「签名者身份」比对 ——
 * 这挡不住「保留证书、改 APK 内容」的包。这里补上真正的 v2 校验：
 *   1. 解析 APK Signing Block，取 v2 signer 的 signedData / signatures / publicKey；
 *   2. 用 publicKey 验证 signatures 对 signedData 的签名；
 *   3. 按 v2 规范重算 APK 内容摘要，和 signedData 里的 digest 比对；
 *   4. 校验证书公钥与 signer publicKey 一致，返回证书 SHA-256。
 *
 * 只支持单 signer、v2 块（本项目 release APK 的实际情况）；多 signer / 只有 v1 的包
 * 一律拒绝，避免「第一张证书是正式证书、第二张是攻击者证书」这类绕过。
 */
import fsp from 'node:fs/promises';
import crypto from 'node:crypto';

const V2_BLOCK_ID = 0x7109871a;
const SIG_BLOCK_MAGIC = 'APK Sig Block 42';
const CHUNK = 1024 * 1024;

function u32(b, o) {
  if (o + 4 > b.length) throw new Error('truncated u32');
  return b.readUInt32LE(o);
}

function u64(b, o) {
  if (o + 8 > b.length) throw new Error('truncated u64');
  const v = b.readBigUInt64LE(o);
  if (v > BigInt(Number.MAX_SAFE_INTEGER)) throw new Error('u64 too large');
  return Number(v);
}

/** 读一个 uint32 长度前缀的切片，返回 [slice, nextOffset] */
function readLen(b, o) {
  const len = u32(b, o);
  const start = o + 4;
  if (start + len > b.length) throw new Error('truncated length-prefixed field');
  return [b.subarray(start, start + len), start + len];
}

function parseV2Value(value) {
  const [signers] = readLen(value, 0);
  let p = 0;
  const [signer, afterSigner] = readLen(signers, p);
  if (afterSigner !== signers.length) throw new Error('multiple APK signers not supported');
  p = 0;
  const [signedData, p1] = readLen(signer, p);
  const [signatures, p2] = readLen(signer, p1);
  const [publicKey, p3] = readLen(signer, p2);
  if (p3 !== signer.length) throw new Error('unexpected signer trailing bytes');

  const [digestsSeq] = readLen(signedData, 0);
  const [certsSeq] = readLen(signedData, readLen(signedData, 0)[1]);

  const digests = [];
  for (let q = 0; q < digestsSeq.length;) {
    // 每个 digest 是「长度前缀记录」：uint32 alg + length-prefixed digest
    const [record, next] = readLen(digestsSeq, q);
    const alg = u32(record, 0);
    const [digest] = readLen(record, 4);
    digests.push({ alg, digest });
    q = next;
  }

  const certs = [];
  for (let q = 0; q < certsSeq.length;) {
    const [cert, next] = readLen(certsSeq, q);
    certs.push(cert);
    q = next;
  }

  const sigs = [];
  for (let q = 0; q < signatures.length;) {
    // 每个签名同样是「长度前缀记录」：uint32 alg + length-prefixed signature
    const [record, next] = readLen(signatures, q);
    const alg = u32(record, 0);
    const [sig] = readLen(record, 4);
    sigs.push({ alg, sig });
    q = next;
  }

  if (!certs.length) throw new Error('no certificate in v2 signer');
  if (!sigs.length) throw new Error('no signature in v2 signer');
  if (!digests.length) throw new Error('no digest in v2 signer');
  return { signedData, publicKey, digests, certs, sigs };
}

/** v2 签名算法 ID → Node crypto 参数 */
function algOf(id) {
  switch (id) {
    case 0x0101: return { hash: 'sha256', pss: true };
    case 0x0102: return { hash: 'sha512', pss: true };
    case 0x0103: return { hash: 'sha256', pss: false };
    case 0x0104: return { hash: 'sha512', pss: false };
    case 0x0201: return { hash: 'sha256', pss: false };
    case 0x0202: return { hash: 'sha512', pss: false };
    case 0x0301: return { hash: 'sha256', pss: false };
    default: return null;
  }
}

async function readAt(fh, buf, offset) {
  let done = 0;
  while (done < buf.length) {
    const { bytesRead } = await fh.read(buf, done, buf.length - done, offset + done);
    if (!bytesRead) throw new Error('unexpected EOF');
    done += bytesRead;
  }
}

/**
 * 按 v2 规范算 APK 内容摘要：
 *   分节：内容 [0, signingBlockStart) / 中央目录 [cdOffset, eocdOffset) /
 *        EOCD（CD offset 改为 signingBlockStart）
 *   每节独立按 1MB 切块；每块：H(0xa5 || uint32 块长 || 块内容)
 *   最后：H(0x5a || uint32 总块数 || 各块 hash)
 */
async function contentDigest(fh, size, hashAlg, blockStart, cdOffset, eocdOffset) {
  const hashes = [];

  const digestRange = async (start, end) => {
    let pos = start;
    while (pos < end) {
      const n = Math.min(CHUNK, end - pos);
      const buf = Buffer.allocUnsafe(n);
      await readAt(fh, buf, pos);
      const h = crypto.createHash(hashAlg);
      h.update(Buffer.from([0xa5]));
      const len = Buffer.alloc(4);
      len.writeUInt32LE(n, 0);
      h.update(len);
      h.update(buf);
      hashes.push(h.digest());
      pos += n;
    }
  };

  await digestRange(0, blockStart);
  await digestRange(cdOffset, eocdOffset);

  const eocdLen = size - eocdOffset;
  if (eocdLen < 22) throw new Error('EOCD too short');
  const eocd = Buffer.allocUnsafe(eocdLen);
  await readAt(fh, eocd, eocdOffset);
  if (eocd.readUInt32LE(0) !== 0x06054b50) throw new Error('bad EOCD');
  eocd.writeUInt32LE(blockStart, 16); // 把 CD offset 改成 signing block 起点
  {
    const h = crypto.createHash(hashAlg);
    h.update(Buffer.from([0xa5]));
    const len = Buffer.alloc(4);
    len.writeUInt32LE(eocd.length, 0);
    h.update(len);
    h.update(eocd);
    hashes.push(h.digest());
  }

  const final = crypto.createHash(hashAlg);
  final.update(Buffer.from([0x5a]));
  const count = Buffer.alloc(4);
  count.writeUInt32LE(hashes.length, 0);
  final.update(count);
  for (const h of hashes) final.update(h);
  return final.digest();
}

/**
 * 校验 APK v2 签名，返回签名证书 SHA-256（小写无冒号）。
 * 失败抛错；调用方应把「抛错」当作拒绝上传。
 */
export async function verifyApkV2(file) {
  let fh;
  try {
    fh = await fsp.open(file, 'r');
    const { size } = await fh.stat();
    if (size < 1024) throw new Error('file too small');

    const tailLen = Math.min(size, 22 + 65535);
    const tail = Buffer.allocUnsafe(tailLen);
    await readAt(fh, tail, size - tailLen);
    let eocd = -1;
    for (let i = tail.length - 22; i >= 0; i -= 1) {
      if (tail.readUInt32LE(i) === 0x06054b50) { eocd = i; break; }
    }
    if (eocd < 0) throw new Error('EOCD not found');
    const eocdOffset = size - tailLen + eocd;
    const cdOffset = tail.readUInt32LE(eocd + 16);
    const commentLen = tail.readUInt16LE(eocd + 20);
    if (eocdOffset + 22 + commentLen !== size) throw new Error('bad EOCD comment length');
    if (cdOffset < 32 || cdOffset > eocdOffset) throw new Error('bad CD offset');

    const footer = Buffer.alloc(24);
    await readAt(fh, footer, cdOffset - 24);
    if (footer.subarray(8, 24).toString('latin1') !== SIG_BLOCK_MAGIC) {
      throw new Error('APK Signing Block not found');
    }
    const blockSize = u64(footer, 0);
    if (blockSize < 32 || blockSize > 4 * 1024 * 1024) throw new Error('bad signing block size');
    const blockStart = cdOffset - 8 - blockSize;
    if (blockStart < 0) throw new Error('bad signing block start');
    const block = Buffer.allocUnsafe(blockSize + 8);
    await readAt(fh, block, blockStart);
    if (u64(block, 0) !== blockSize) throw new Error('signing block size mismatch');

    let v2 = null;
    for (let pos = 8; pos + 12 <= block.length - 24;) {
      const pairLen = u64(block, pos);
      if (pairLen < 4 || pos + 8 + pairLen > block.length - 24) throw new Error('bad block pair');
      const id = u32(block, pos + 8);
      if (id === V2_BLOCK_ID) {
        v2 = block.subarray(pos + 12, pos + 8 + pairLen);
        break;
      }
      pos += 8 + pairLen;
    }
    if (!v2) throw new Error('APK v2 block not found');

    const { signedData, publicKey, digests, certs, sigs } = parseV2Value(v2);
    const cert = new crypto.X509Certificate(certs[0]);
    const certSpki = cert.publicKey.export({ type: 'spki', format: 'der' });
    if (!certSpki.equals(publicKey)) throw new Error('signer public key does not match certificate');
    const signerKey = crypto.createPublicKey({ key: publicKey, format: 'der', type: 'spki' });

    for (const sig of sigs) {
      const alg = algOf(sig.alg);
      if (!alg) continue;
      const digestRec = digests.find((d) => d.alg === sig.alg);
      if (!digestRec) continue;

      let ok = false;
      try {
        if (alg.pss) {
          ok = crypto.verify(
            alg.hash,
            signedData,
            {
              key: signerKey,
              padding: crypto.constants.RSA_PKCS1_PSS_PADDING,
              saltLength: crypto.constants.RSA_PSS_SALTLEN_DIGEST,
            },
            sig.sig,
          );
        } else {
          ok = crypto.verify(alg.hash, signedData, signerKey, sig.sig);
        }
      } catch {
        ok = false;
      }
      if (!ok) {
        continue;
      }

      const actual = await contentDigest(fh, size, alg.hash, blockStart, cdOffset, eocdOffset);
      if (actual.length !== digestRec.digest.length) continue;
      if (!crypto.timingSafeEqual(actual, digestRec.digest)) {
        continue;
      }
      return cert.fingerprint256.replace(/:/g, '').toLowerCase();
    }
    throw new Error('no valid v2 signature / content digest');
  } finally {
    await fh?.close().catch(() => {});
  }
}
