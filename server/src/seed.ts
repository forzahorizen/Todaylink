import bcrypt from 'bcryptjs';
import { randomUUID } from 'node:crypto';
import { db } from './db';

const PHONE_RE = /^1[3-9]\d{9}$/;

function maskPhone(phone: string): string {
  return `${phone.slice(0, 3)}****${phone.slice(-4)}`;
}

/**
 * 可选：首次启动按手机号创建初始 App 账号（手机号 + 密码登录）。
 *
 * 账号/密码只从部署配置（INITIAL_USER_PHONE / INITIAL_USER_PASSWORD）读取，
 * 不在源码里写死任何真实手机号；标准格式为 1[3-9] 开头的 11 位数字。
 * 账号已存在时不覆盖密码；清空两个变量即可关闭初始账号功能。
 */
export function seedInitialUser(): void {
  const phone = String(process.env.INITIAL_USER_PHONE || '').trim();
  const password = String(process.env.INITIAL_USER_PASSWORD || '');
  if (!phone || !password) return;
  if (!PHONE_RE.test(phone)) {
    console.warn('[seed] INITIAL_USER_PHONE 需为标准 11 位手机号（1[3-9] 开头），已跳过初始账号');
    return;
  }
  if (password.length < 6 || password.length > 72) {
    console.warn('[seed] INITIAL_USER_PASSWORD 长度需在 6-72 个字符之间，已跳过初始账号');
    return;
  }
  const exists = db.prepare('SELECT id FROM users WHERE account=?').get(phone) as { id?: string } | undefined;
  if (exists) {
    console.log(`[seed] 初始手机号账号已存在：${maskPhone(phone)}（跳过，不覆盖密码）`);
    return;
  }
  const name = String(process.env.INITIAL_USER_NAME || '').trim().slice(0, 40) || `用户${phone.slice(-4)}`;
  db.prepare('INSERT INTO users (id, account, password_hash, name, created_at) VALUES (?,?,?,?,?)')
    .run(randomUUID(), phone, bcrypt.hashSync(password, 10), name, Date.now());
  console.log(`[seed] 已创建初始 App 账号（手机号）：${maskPhone(phone)}`);
}
