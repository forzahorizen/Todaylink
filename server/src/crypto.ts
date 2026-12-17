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
 * 密文格式：enc:v1:<base64( iv(12B) + tag(16B) + ciphertext )>
 * 带版本号是为了以后换算法（v2）时能同时读新旧两种。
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
import { createCipheriv, createDecipheriv, createHash, randomBytes } from 'node:crypto';

const PREFIX = 'enc:v1:';
const IV_LEN = 12;
const TAG_LEN = 16;
const ALGO = 'aes-256-gcm';

/** 解不开时的占位符。不回退原文：密文当明文显示是一串乱码，比明确的提示更糟。 */
export const UNDECRYPTABLE = '[无法解密]';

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
const OLD_KEYS = String(process.env.DATA_KEY_OLD || '')
  .split(',')
  .map((k) => parseKey(k))
  .filter((k): k is Buffer => !!k);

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

/** 是否已是密文（迁移幂等判断用） */
export function isEncrypted(value: unknown): boolean {
  return typeof value === 'string' && value.startsWith(PREFIX);
}

/** 已加密则原样返回：重复加密会把密文再包一层，等于把数据锁死。 */
export function encField(plain: unknown): string {
  const s = typeof plain === 'string' ? plain : plain == null ? '' : String(plain);
  if (!s || isEncrypted(s)) return s;
  if (!PRIMARY_KEY) return s; // 开发模式透传
  const iv = randomBytes(IV_LEN);
  const cipher = createCipheriv(ALGO, PRIMARY_KEY, iv);
  const ct = Buffer.concat([cipher.update(s, 'utf8'), cipher.final()]);
  const tag = cipher.getAuthTag();
  return PREFIX + Buffer.concat([iv, tag, ct]).toString('base64');
}

/** 明文（含历史遗留未加密值）原样返回；密文解不开给占位符，不抛异常打断查询。 */
export function decField(stored: unknown): string {
  const s = typeof stored === 'string' ? stored : stored == null ? '' : String(stored);
  if (!s) return '';
  if (!isEncrypted(s)) return s;
  const body = s.slice(PREFIX.length);
  let buf: Buffer;
  try {
    buf = Buffer.from(body, 'base64');
  } catch {
    return UNDECRYPTABLE;
  }
  if (buf.length < IV_LEN + TAG_LEN) return UNDECRYPTABLE;

  const iv = buf.subarray(0, IV_LEN);
  const tag = buf.subarray(IV_LEN, IV_LEN + TAG_LEN);
  const ct = buf.subarray(IV_LEN + TAG_LEN);

  for (const key of [PRIMARY_KEY, ...OLD_KEYS]) {
    if (!key) continue;
    try {
      const d = createDecipheriv(ALGO, key, iv);
      d.setAuthTag(tag);
      return Buffer.concat([d.update(ct), d.final()]).toString('utf8');
    } catch {
      /* 换下一把钥匙 */
    }
  }
  console.warn('[crypto] 有字段用当前密钥解不开（可能是旧钥匙/密钥被换过）');
  return UNDECRYPTABLE;
}

/** 生成一把新钥匙，给部署脚本 / 一次性运维用：npm run keygen */
export function generateKeyB64(): string {
  return randomBytes(32).toString('base64');
}
