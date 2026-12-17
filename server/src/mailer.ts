/**
 * 管理后台登录邮件通知。
 *
 * 设计约束：
 * - 零新依赖：只用 Node 内置 `tls`，不引入 nodemailer，发布包与线上 node_modules 不用改。
 * - 凭据只从环境变量读（服务器 /opt/todaylink/.env，600 权限，不入库、不进日志）。
 * - 尽力而为：发信失败只写一行警告，绝不改变登录结果、不拖慢响应。
 * - QQ 邮箱用 SMTP over SSL（465）直连，AUTH LOGIN，发件人必须与认证账号一致。
 */
import tls from 'node:tls';

export interface MailConfig {
  host: string;
  port: number;
  user: string;
  pass: string;
  to: string;
}

/** 未配置或显式关闭时返回 null，调用方直接跳过。 */
export function readMailConfig(): MailConfig | null {
  if (String(process.env.ADMIN_MAIL_ENABLED || '1').trim() === '0') return null;
  const user = String(process.env.ADMIN_MAIL_USER || '').trim();
  const pass = String(process.env.ADMIN_MAIL_PASS || '').trim();
  const to = String(process.env.ADMIN_MAIL_TO || user).trim();
  if (!user || !pass || !to) return null;
  const port = Number(process.env.ADMIN_MAIL_PORT || 465);
  return {
    host: String(process.env.ADMIN_MAIL_HOST || 'smtp.example.com').trim(),
    port: Number.isFinite(port) && port > 0 ? port : 465,
    user,
    pass,
    to,
  };
}

const b64 = (s: string): string => Buffer.from(s, 'utf8').toString('base64');
const mimeWord = (s: string): string => `=?UTF-8?B?${b64(s)}?=`;
const wrap76 = (s: string): string => s.match(/.{1,76}/g)?.join('\r\n') || '';

/** RFC 2047 主题/显示名 + base64 正文，规避 8-bit 中文与 SMTP 点号问题。 */
function buildMessage(cfg: MailConfig, subject: string, body: string): string {
  const headers = [
    `From: ${mimeWord('TodayLink 后台')} <${cfg.user}>`,
    `To: ${cfg.to}`,
    `Subject: ${mimeWord(subject)}`,
    `Date: ${new Date().toUTCString()}`,
    `Message-ID: <${Date.now()}.${Math.random().toString(36).slice(2)}@todaylink.local>`,
    'MIME-Version: 1.0',
    'Content-Type: text/plain; charset=UTF-8',
    'Content-Transfer-Encoding: base64',
  ];
  const text = headers.join('\r\n') + '\r\n\r\n' + wrap76(b64(body.replace(/\r?\n/g, '\r\n')));
  // SMTP DATA 的行首点号必须转义
  return text.split('\r\n').map((l) => (l.startsWith('.') ? '.' + l : l)).join('\r\n');
}

interface Step { cmd: string | null; expect: number }

/** 最小 SMTP 会话：按序发命令，等每个回复的最终行（第四位是空格）。 */
function smtpSession(cfg: MailConfig, message: string): Promise<void> {
  const steps: Step[] = [
    { cmd: null, expect: 220 },                              // greeting
    { cmd: 'EHLO todaylink.local', expect: 250 },
    { cmd: 'AUTH LOGIN', expect: 334 },
    { cmd: b64(cfg.user), expect: 334 },
    { cmd: b64(cfg.pass), expect: 235 },
    { cmd: `MAIL FROM:<${cfg.user}>`, expect: 250 },
    { cmd: `RCPT TO:<${cfg.to}>`, expect: 250 },
    { cmd: 'DATA', expect: 354 },
    { cmd: message + '\r\n.', expect: 250 },
    { cmd: 'QUIT', expect: 221 },
  ];

  return new Promise((resolve, reject) => {
    const sock = tls.connect({
      host: cfg.host, port: cfg.port, servername: cfg.host, rejectUnauthorized: true,
    });
    sock.setEncoding('utf8');
    let buf = '';
    let stage = 0;
    let finished = false;

    const finish = (err?: Error): void => {
      if (finished) return;
      finished = true;
      clearTimeout(timer);
      sock.destroy();
      if (err) reject(err);
      else resolve();
    };
    const timer = setTimeout(() => finish(new Error('SMTP 超时（12 秒）')), 12_000);

    const sendStage = (): void => {
      if (finished) return;
      if (stage >= steps.length) { finish(); return; }
      const { cmd } = steps[stage];
      if (cmd !== null) sock.write(cmd + '\r\n');
    };

    sock.on('data', (chunk: string) => {
      buf += chunk;
      const parts = buf.split('\r\n');
      buf = parts.pop() || '';
      const end = parts.findIndex((l) => /^\d{3} /.test(l));
      if (end < 0) return;                                   // 多行回复还没到最后一行
      const lines = parts.slice(0, end + 1);
      const code = Number(lines[end].slice(0, 3));
      const expect = steps[stage].expect;
      if (code !== expect) {
        finish(new Error(`SMTP 期望 ${expect}，收到 ${code}：${lines.join(' | ').slice(0, 200)}`));
        return;
      }
      stage += 1;
      sendStage();
    });
    sock.on('error', (e: Error) => finish(e));
    sock.on('close', () => { if (!finished) finish(new Error('SMTP 连接提前关闭')); });
    sendStage();                                             // 第一步只等 greeting
  });
}

export async function sendMail(cfg: MailConfig, subject: string, body: string): Promise<void> {
  await smtpSession(cfg, buildMessage(cfg, subject, body));
}

/**
 * 后台登录成功通知。同步返回，发信在后台跑；失败只记一行日志。
 * 邮件不含密码、TOTP 密钥、CSRF、Cookie 等任何凭据。
 */
export function notifyAdminLogin(ip: string, userAgent: string): void {
  const cfg = readMailConfig();
  if (!cfg) return;
  const time = new Date().toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false });
  const ua = (userAgent || '未知').slice(0, 120);
  const body = [
    'TodayLink 管理后台 · 登录通知',
    '',
    `时间　　：${time}（UTC+8）`,
    `账号　　：admin（唯一超级管理员）`,
    `来源 IP ：${ip || '未知'}`,
    `入口　　：管理端口 18443`,
    `客户端　：${ua}`,
    '',
    '本次为密码 + 动态验证码校验通过，已建立 8 小时单点会话。',
    '',
    '若非本人操作，请立即：',
    '1. 在后台「管理员」页轮换超管密码；',
    '2. 查看审计日志确认操作记录；',
    '3. 检查 18443 防火墙白名单是否需要更新。',
    '',
    '— 本邮件由 TodayLink 服务端自动发送',
  ].join('\n');
  void sendMail(cfg, '[TodayLink 后台] 管理员登录通知', body)
    .then(() => console.log('[admin-mail] 登录通知已发送'))
    .catch((e: Error) => console.warn('[admin-mail] 登录通知发送失败:', e.message));
}
