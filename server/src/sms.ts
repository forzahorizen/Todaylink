/**
 * 短信验证码（push.spug.cc）。
 *
 * 只做一件事：**把一条验证码短信发出去**。不生成验证码、不存、不校验 ——
 * 那三件事属于业务（登录 / 注册 / 改密），放在这里会让「发短信」这个动作
 * 悄悄带上状态，后面谁调用都得先搞清楚它记了什么。
 *
 * 零新依赖：Node 22 自带 fetch + AbortSignal.timeout。
 *
 * 三条硬约束（都是被坑出来的常识，写在这里免得后面有人「优化」掉）：
 *  1. **不自动重试**。验证码短信重试 = 用户收到两条不同编号的码，
 *     填哪条都可能被判错，还多花钱。失败就把结果原样交回调用方。
 *  2. **日志不落验证码、手机号打码**。日志会被捞、会被贴进对话，
 *     验证码是短期凭据，泄露一次就等于把账号交出去。
 *  3. **配置缺失时明确返回 NOT_CONFIGURED，不静默成功**。
 *     静默成功会让调用方以为「短信发了，等用户填」，实际用户什么也没收到。
 */
import { db } from './db';

export interface SmsSettings {
  enabled: boolean;
  templateCode: string;
  apiBase: string;
  timeoutMs: number;
  validMinutes: string;
}

/**
 * 后台「配置中心 → 短信验证码登录」写入 app_config，优先于 .env。
 * 管理后台保存后立即生效，不需要重启服务端。
 */
function dbSetting(key: string): string | undefined {
  try {
    const row = db.prepare('SELECT value FROM app_config WHERE key=?').get(key) as any;
    if (!row || row.value === undefined || row.value === null) return undefined;
    const val = String(row.value).trim();
    return val === '' ? undefined : val;
  } catch {
    return undefined;
  }
}

/** 当前生效的短信配置（后台设置优先，未设置时回落 .env） */
export function readSmsSettings(): SmsSettings {
  const dbEnabled = dbSetting('sms.enabled');
  const enabled = dbEnabled !== undefined
    ? dbEnabled !== '0'
    : String(process.env.SMS_ENABLED ?? '1').trim() !== '0';
  const templateCode = String(dbSetting('sms.templateCode') ?? process.env.SMS_TEMPLATE_CODE ?? '').trim();
  const rawBase = String(dbSetting('sms.apiBase') ?? process.env.SMS_API_BASE ?? 'https://push.spug.cc').trim();
  const apiBase = (rawBase || 'https://push.spug.cc').replace(/\/+$/, '');
  const rawTimeout = Number(dbSetting('sms.timeoutMs') ?? process.env.SMS_TIMEOUT_MS ?? 8000);
  const timeoutMs = Number.isFinite(rawTimeout) && rawTimeout > 0 ? Math.round(rawTimeout) : 8000;
  const validMinutes = String(dbSetting('sms.validMinutes') ?? process.env.SMS_VALID_MINUTES ?? '10').trim() || '10';
  return { enabled, templateCode, apiBase, timeoutMs, validMinutes };
}

export interface SmsConfig {
  /** 上游基地址，默认 https://push.spug.cc（自建/代理时改这里） */
  base: string;
  /** 模板编码，对应 URL 里的 <TEMPLATE_CODE>，每个模板一个 */
  template: string;
  /** 单次请求超时（毫秒）。短信接口正常在 1 秒内返回，8 秒足够 */
  timeoutMs: number;
  /** 业务不传有效时长时用的默认值，模板里 ${number} 分钟 */
  defaultValidMinutes: string;
}

export type SmsFailure =
  | 'DISABLED'
  | 'NOT_CONFIGURED'
  | 'BAD_PHONE'
  | 'BAD_CODE'
  | 'BAD_NUMBER'
  | 'NETWORK'
  | 'TIMEOUT'
  | 'UPSTREAM_HTTP'
  | 'UPSTREAM_REJECT'
  | 'EXCEPTION';

export interface SmsResult {
  ok: boolean;
  /** 上游返回的业务码（200 = 成功）；本地校验失败时为 -1 */
  code: number;
  msg: string;
  requestId: string;
  failure?: SmsFailure;
  elapsedMs: number;
}

/**
 * 读配置。缺模板编码或通道关闭就返回 null —— 没有模板编码这个接口根本拼不出来，
 * 与其发一个注定 404 的请求，不如让调用方看到「没配」。
 */
export function readSmsConfig(): SmsConfig | null {
  const s = readSmsSettings();
  if (!s.enabled || !s.templateCode) return null;
  return {
    base: s.apiBase,
    template: s.templateCode,
    timeoutMs: s.timeoutMs,
    defaultValidMinutes: s.validMinutes,
  };
}

/** 13800001234 → 138****1234：日志里只留前后各三位，够定位问题，不够拿去发短信 */
export function maskPhone(phone: string): string {
  const s = String(phone || '');
  if (s.length < 8) return s ? '***' : '';
  return `${s.slice(0, 3)}****${s.slice(-4)}`;
}

/** 国内手机号：1 开头、第二位 3-9、共 11 位。国际号不在这个接口的适用范围 */
const PHONE_RE = /^1[3-9]\d{9}$/;
/** 验证码：4~6 位数字或字母（文档口径） */
const CODE_RE = /^[0-9A-Za-z]{4,6}$/;
/** 有效时长：数字（分钟）或中文数字，文档两种都收 */
const NUMBER_RE = /^(\d{1,3}|[一二三四五六七八九十两]{1,4})$/;

function fail(failure: SmsFailure, msg: string, elapsedMs = 0): SmsResult {
  return { ok: false, code: -1, msg, requestId: '', failure, elapsedMs };
}

/**
 * 发送一条验证码短信。
 *
 * 成功判定是「HTTP 2xx **且** body.code === 200」两层：
 * 上游偶尔会用 200 包一个业务失败（比如模板不存在），只看 HTTP 状态会把失败当成功。
 */
export async function sendSmsCode(input: {
  to: string;
  code: string;
  number?: string;
}): Promise<SmsResult> {
  const started = Date.now();
  const to = String(input?.to || '').trim();
  const code = String(input?.code || '').trim();

  if (!PHONE_RE.test(to)) return fail('BAD_PHONE', '手机号格式不正确（需 11 位国内号码）');
  if (!CODE_RE.test(code)) return fail('BAD_CODE', '验证码需为 4~6 位数字或字母');

  const cfg = readSmsConfig();
  if (!cfg) {
    // 不区分「显式关闭」和「没配模板」：对调用方来说都是「现在发不了」
    const disabled = !readSmsSettings().enabled;
    return fail(disabled ? 'DISABLED' : 'NOT_CONFIGURED',
      disabled ? '短信通道已关闭（SMS_ENABLED=0）' : '未配置短信模板编码（SMS_TEMPLATE_CODE）');
  }

  const number = String(input?.number || cfg.defaultValidMinutes).trim();
  if (!NUMBER_RE.test(number)) return fail('BAD_NUMBER', '有效时长需为数字或中文数字');

  // 模板编码进路径，其余走查询串；用 URL 构造而不是手拼，避免手机号/编码里的特殊字符
  const url = new URL(`${cfg.base}/sms/${encodeURIComponent(cfg.template)}`);
  url.searchParams.set('to', to);
  url.searchParams.set('code', code);
  url.searchParams.set('number', number);

  /*
   * 兼容不同短信网关：有的使用 GET + 查询串，有的使用 POST + JSON body。
   * 两边的参数名一致，只有方法不同 —— 所以先按 GET 发，遇到 405（方法不允许）
   * 再用 POST 兜一次。
   *
   * 只在 405 回退，不在超时/5xx 回退：GET 可能已经把短信发出去了，
   * 再补一发就是两条不同编号的码，用户填哪条都可能错。
   */
  const signal = () => AbortSignal.timeout(cfg.timeoutMs);
  let res: Response;
  try {
    res = await fetch(url, {
      method: 'GET',
      signal: signal(),
      headers: { Accept: 'application/json' },
    });
    if (res.status === 405) {
      console.warn('[sms] GET 被拒（405），回退 POST');
      res = await fetch(url, {
        method: 'POST',
        signal: signal(),
        headers: { Accept: 'application/json', 'Content-Type': 'application/json' },
        body: JSON.stringify({ to, code, number }),
      });
    }
  } catch (e) {
    const elapsed = Date.now() - started;
    const isTimeout = (e as any)?.name === 'TimeoutError' || (e as any)?.code === 'ABORT_ERR';
    console.warn(`[sms] ${maskPhone(to)} ${isTimeout ? '超时' : '网络失败'} ${elapsed}ms`);
    return fail(isTimeout ? 'TIMEOUT' : 'NETWORK',
      isTimeout ? `短信接口超时（${cfg.timeoutMs}ms）` : '短信接口连不上', elapsed);
  }

  const elapsed = Date.now() - started;
  const text = await res.text().catch(() => '');
  let body: any = null;
  try {
    body = text ? JSON.parse(text) : null;
  } catch {
    /* 上游返回了非 JSON（网关错误页之类），下面按 HTTP 状态判 */
  }

  if (!res.ok) {
    console.warn(`[sms] ${maskPhone(to)} HTTP ${res.status} ${elapsed}ms ${text.slice(0, 120)}`);
    return fail('UPSTREAM_HTTP', `短信接口返回 HTTP ${res.status}`, elapsed);
  }

  const bizCode = Number(body?.code);
  const ok = bizCode === 200;
  const msg = String(body?.msg || (ok ? '请求成功' : '上游未返回 msg'));
  const requestId = String(body?.request_id || '');

  const line = `[sms] ${maskPhone(to)} ${ok ? 'ok' : 'reject'} code=${Number.isFinite(bizCode) ? bizCode : '?'} `
    + `${elapsed}ms${requestId ? ` req=${requestId}` : ''}`;
  if (ok) console.log(line);
  else console.warn(`${line} msg=${msg.slice(0, 80)}`);

  return {
    ok,
    code: Number.isFinite(bizCode) ? bizCode : -1,
    msg,
    requestId,
    ...(ok ? {} : { failure: 'UPSTREAM_REJECT' as SmsFailure }),
    elapsedMs: elapsed,
  };
}
