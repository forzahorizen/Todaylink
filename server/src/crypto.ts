/**
 * 字段级静态加密：AES-256-GCM
 *
 * 防的是什么：数据库文件被拷走（服务器被入侵、备份盘丢失、云快照泄露）时，
 * 消息正文和备忘录读不出来。防不了的是「服务端进程本身被控」—— 服务端要解密
 * 才能返回明文给客户端，密钥就在进程内存里。这是 encryption at rest，不是端到端。
 *
 * 为什么只加密文本字段、不加密位置和时间戳：
 * 定位点要参与清洗（漂移/尖刺）、按天聚合、范围筛选，坐标一旦变成密文，
 * 这些 SQL 全部要走应用层重算，代价远大于收益。位置的风险本来就靠
 * 「只对配对账号可见 + HTTPS 传输」控着，先不动。
 *
 * 密文格式：
 *   enc:v1:<base64( iv(12B) + tag(16B) + ciphertext )>       旧格式，无密钥 id
 *   enc:v2:<kid>:<base64( iv(12B) + tag(16B) + ciphertext )> 新格式，kid = sha256(key) 前 8 位
 * v2 按 kid 直接选钥，轮换后旧钥只解不写；v1 继续兼容读取（依次尝试 DATA_KEY / DATA_KEY_OLD）。
 *
 * 密钥从环境变量读：
 *   DATA_KEY        32 字节，支持 base64（默认）或 64 位 hex；可加前缀 hex: / b64:
 *   DATA_KEY_OLD    逗号分隔，仅用于解密（轮换期读旧密文），新数据一律用 DATA_KEY
 *
 * 没配 DATA_KEY 时：
 *   - 生产（NODE_ENV=production 或 REQUIRE_DATA_KEY!=0）→ 直接抛错，不启动。
 *     宁可服务起不来，也不要静悄悄退回明文 —— 那样最危险，因为所有人都以为加密了。
 *   - 开发 → 打一条醒目的警告，按明文透传。
 */
import { createCipheriv, createDecipheriv, createHash, createHmac, randomBytes } from 'node:crypto';

const PREFIX_V1 = 'enc:v1:';
const PREFIX_V2 = 'enc:v2:';
const IV_LEN = 12;
const TAG_LEN = 16;
const ALGO = 'aes-256-gcm';

/** 解不开时的占位符。不回退原文：密文当明文显示是一串乱码，比明确的提示更糟。 */
export const UNDECRYPTABLE = '[无法解密]';
export type DecryptError = 'key_missing' | 'corrupt';
export interface DecryptResult {
  text: string;
  error: DecryptError | null;
}

function parseKey(raw: string): Buffer | null {
  const s = String(raw || '').trim();
  if (!s) return null;
  if (s.startsWith('hex:')) {
    const b = Buffer.from(s.slice(4), 'hex');
    return b.length === 32 ? b : null;
  }
  if (s.startsWith('b64:')) {
    const b = Buffer.from(s.slice(4), 'base64');
    return b.length === 32 ? b : null;
  }
  // 64 位纯 hex 优先按 hex 认；其余按 base64
  if (/^[0-9a-fA-F]{64}$/.test(s)) return Buffer.from(s, 'hex');
  const b = Buffer.from(s, 'base64');
  return b.length === 32 ? b : null;
}

const primaryRaw = process.env.DATA_KEY || process.env.DATA_KEY_HEX || '';
const PRIMARY_KEY = parseKey(primaryRaw);
const OLD_KEYS: Buffer[] = [];
for (const raw of String(process.env.DATA_KEY_OLD || '').split(',')) {
  const trimmed = raw.trim();
  if (!trimmed) continue;
  const key = parseKey(trimmed);
  if (key) OLD_KEYS.push(key);
  else console.warn('[crypto] DATA_KEY_OLD 中有无法解析的密钥（需 32 字节 base64 / 64 位 hex），已忽略');
}

function keyId(key: Buffer): string {
  return createHash('sha256').update(key).digest('hex').slice(0, 8);
}

const KEYS_BY_ID = new Map<string, Buffer>();
if (PRIMARY_KEY) KEYS_BY_ID.set(keyId(PRIMARY_KEY), PRIMARY_KEY);
for (const key of OLD_KEYS) {
  const id = keyId(key);
  if (!KEYS_BY_ID.has(id)) KEYS_BY_ID.set(id, key);
}

const decryptErrorCounts: Record<DecryptError, number> = { key_missing: 0, corrupt: 0 };

/** 供后台诊断：本轮进程内字段解密失败计数（只给数量，不给内容） */
export function decryptStats(): { keyMissing: number; corrupt: number } {
  return { keyMissing: decryptErrorCounts.key_missing, corrupt: decryptErrorCounts.corrupt };
}

/*
 * 默认严格：没配 DATA_KEY 就不启动。
 * 只有显式 REQUIRE_DATA_KEY=0（本地开发 / 单元测试）才允许明文透传。
 * 判断依据不挂 NODE_ENV —— 线上 systemd 未必设了 NODE_ENV=production，
 * 靠它决定「要不要加密」等于把安全性交给一个可能没配的变量。
 */
const strict = String(process.env.REQUIRE_DATA_KEY || '1') !== '0';

if (!PRIMARY_KEY) {
  if (strict) {
    throw new Error(
      '[crypto] DATA_KEY 未配置或格式不对（需 32 字节 base64 / 64 位 hex）。' +
        '拒绝以明文模式启动：加密字段会写不进去，静默退回明文比直接失败更危险。',
    );
  }
  console.warn('[crypto] ⚠ 未配置 DATA_KEY，开发模式下字段加密按明文透传');
}

/** 是否配了可用密钥（迁移与启动自检用） */
export function hasDataKey(): boolean {
  return !!PRIMARY_KEY;
}

/** 密钥指纹（sha256 前 8 位）：用来确认两台机器/两次部署用的是同一把钥匙，不泄露密钥 */
export function keyFingerprint(): string {
  if (!PRIMARY_KEY) return 'none';
  return createHash('sha256').update(PRIMARY_KEY).digest('hex').slice(0, 8);
}

/** 用 DATA_KEY 做 HMAC（管理后台审计哈希链用；未配钥时退化为固定开发钥） */
export function hmacDataKey(text: string): string {
  const key = PRIMARY_KEY || Buffer.from('todaylink-dev-audit-key');
  return createHmac('sha256', key).update(text).digest('hex');
}

/** 是否已是密文（迁移幂等判断用） */
export function isEncrypted(value: unknown): boolean {
  return typeof value === 'string' && (value.startsWith(PREFIX_V1) || value.startsWith(PREFIX_V2));
}

function encryptPlain(s: string): string {
  const key = PRIMARY_KEY;
  if (!key) throw new Error('[crypto] DATA_KEY 未配置，无法加密');
  const iv = randomBytes(IV_LEN);
  const cipher = createCipheriv(ALGO, key, iv);
  const ct = Buffer.concat([cipher.update(s, 'utf8'), cipher.final()]);
  const tag = cipher.getAuthTag();
  return PREFIX_V2 + keyId(key) + ':' + Buffer.concat([iv, tag, ct]).toString('base64');
}

/** 已加密则原样返回：重复加密会把密文再包一层，等于把数据锁死。 */
export function encField(plain: unknown): string {
  const s = typeof plain === 'string' ? plain : plain == null ? '' : String(plain);
  if (!s || isEncrypted(s)) return s;
  if (!PRIMARY_KEY) return s; // 开发模式透传
  return encryptPlain(s);
}

function tryDecrypt(key: Buffer | null | undefined, iv: Buffer, tag: Buffer, ct: Buffer): string | null {
  if (!key) return null;
  try {
    const d = createDecipheriv(ALGO, key, iv);
    d.setAuthTag(tag);
    return Buffer.concat([d.update(ct), d.final()]).toString('utf8');
  } catch {
    return null;
  }
}

/** 解密并返回结构化错误，不抛异常；明文（含历史遗留未加密值）原样返回。 */
export function decFieldResult(stored: unknown): DecryptResult {
  const s = typeof stored === 'string' ? stored : stored == null ? '' : String(stored);
  if (!s) return { text: '', error: null };
  if (!isEncrypted(s)) return { text: s, error: null };

  let body = '';
  let key: Buffer | undefined;
  if (s.startsWith(PREFIX_V2)) {
    const rest = s.slice(PREFIX_V2.length);
    const sep = rest.indexOf(':');
    if (sep <= 0) {
      decryptErrorCounts.corrupt += 1;
      return { text: UNDECRYPTABLE, error: 'corrupt' };
    }
    const kid = rest.slice(0, sep);
    key = KEYS_BY_ID.get(kid);
    if (!key) {
      decryptErrorCounts.key_missing += 1;
      return { text: UNDECRYPTABLE, error: 'key_missing' };
    }
    body = rest.slice(sep + 1);
  } else {
    body = s.slice(PREFIX_V1.length);
  }

  let buf: Buffer;
  try {
    buf = Buffer.from(body, 'base64');
  } catch {
    decryptErrorCounts.corrupt += 1;
    return { text: UNDECRYPTABLE, error: 'corrupt' };
  }
  if (buf.length < IV_LEN + TAG_LEN) {
    decryptErrorCounts.corrupt += 1;
    return { text: UNDECRYPTABLE, error: 'corrupt' };
  }

  const iv = buf.subarray(0, IV_LEN);
  const tag = buf.subarray(IV_LEN, IV_LEN + TAG_LEN);
  const ct = buf.subarray(IV_LEN + TAG_LEN);

  if (key) {
    const plain = tryDecrypt(key, iv, tag, ct);
    if (plain !== null) return { text: plain, error: null };
    decryptErrorCounts.corrupt += 1;
    return { text: UNDECRYPTABLE, error: 'corrupt' };
  }

  // v1 没有 kid：依次尝试当前钥与所有旧钥
  for (const candidate of [PRIMARY_KEY, ...OLD_KEYS]) {
    const plain = tryDecrypt(candidate, iv, tag, ct);
    if (plain !== null) return { text: plain, error: null };
  }
  const error: DecryptError = [PRIMARY_KEY, ...OLD_KEYS].some(Boolean) ? 'corrupt' : 'key_missing';
  decryptErrorCounts[error] += 1;
  console.warn(`[crypto] 字段解密失败（${error}）：密钥缺失或密文损坏`);
  return { text: UNDECRYPTABLE, error };
}

/** 兼容旧调用：只返回文本，解不开给占位符。需要错误类型时用 decFieldResult。 */
export function decField(stored: unknown): string {
  return decFieldResult(stored).text;
}

/** 用当前主密钥重新加密一个字段（rekey 脚本用）；解不开时返回 ok=false */
export function reencryptField(stored: unknown): {
  ok: boolean;
  changed: boolean;
  value: string;
  error: DecryptError | null;
} {
  const s = typeof stored === 'string' ? stored : stored == null ? '' : String(stored);
  if (!s) return { ok: true, changed: false, value: s, error: null };
  if (!PRIMARY_KEY) return { ok: false, changed: false, value: s, error: 'key_missing' };
  const currentPrefix = PREFIX_V2 + keyId(PRIMARY_KEY) + ':';
  if (s.startsWith(currentPrefix)) {
    const check = decFieldResult(s);
    if (check.error) return { ok: false, changed: false, value: s, error: check.error };
    return { ok: true, changed: false, value: s, error: null };
  }
  const r = decFieldResult(s);
  if (r.error) return { ok: false, changed: false, value: s, error: r.error };
  const value = encryptPlain(r.text);
  return { ok: true, changed: value !== s, value, error: null };
}

/** 生成一把新钥匙，给部署脚本 / 一次性运维用：npm run keygen */
export function generateKeyB64(): string {
  return randomBytes(32).toString('base64');
}
