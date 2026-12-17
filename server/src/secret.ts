/**
 * JWT 密钥单独放一个模块：auth.ts 和 ws.ts 都要用，
 * 放在 auth.ts 里会让 ws ↔ auth 形成循环依赖（auth 还要用 ws 的广播）。
 *
 * 与 crypto.ts 的 DATA_KEY 保持同一条纪律：**没配就拒绝启动，不静默退到开发默认值**。
 * 之前的 `|| 'dev-secret-change-me'` 是仓库里的公开字符串，生产漏配 JWT_SECRET
 * 时任何人都拿它能签发任意 sub 的合法 token，等于全量接管账号；而只 warn 不阻断，
 * 运维在日志里根本注意不到。
 *
 * 本地开发/单元脚本确实需要跑时，显式设 ALLOW_DEV_JWT_SECRET=1 才会用开发值。
 */
const DEV_SECRET = 'dev-secret-change-me';
const MIN_LEN = 32;

function resolveJwtSecret(): string {
  const value = String(process.env.JWT_SECRET || '').trim();
  if (value) {
    if (value === DEV_SECRET) {
      throw new Error('[todaylink] JWT_SECRET 仍是仓库里的开发默认值，拒绝启动；请换成随机长字符串');
    }
    if (value.length < MIN_LEN && process.env.ALLOW_WEAK_JWT_SECRET !== '1') {
      throw new Error(
        `[todaylink] JWT_SECRET 长度仅 ${value.length}，拒绝启动（需 ≥${MIN_LEN} 位随机串）；` +
        '确有兼容性需要可设 ALLOW_WEAK_JWT_SECRET=1',
      );
    }
    return value;
  }
  if (process.env.ALLOW_DEV_JWT_SECRET === '1') {
    console.warn('[todaylink] ⚠ 使用开发默认 JWT 密钥，仅限本机联调，禁止用于生产');
    return DEV_SECRET;
  }
  throw new Error(
    '[todaylink] JWT_SECRET 未配置，拒绝启动。生成：`node -e "console.log(require(\'crypto\').randomBytes(32).toString(\'hex\'))"`，' +
    '写入 .env；本机联调可设 ALLOW_DEV_JWT_SECRET=1',
  );
}

export const JWT_SECRET = resolveJwtSecret();
