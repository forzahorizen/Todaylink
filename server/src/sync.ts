/**
 * 实时推送的序号与短期补发缓冲
 *
 * 背景：1.0.6 之前 broadcastToUser 在客户端离线时直接丢弃，
 * 断线期间的 device:update / usage:update / chat:message 全部丢失，
 * 重连后只能靠一次全量 REST 兜底，失败就长期陈旧。
 *
 * 方案：
 * - 每个「收件人」维护一个单调递增 seq，任何推给它的消息都带上 seq；
 * - 最近 5 分钟 / 200 条放进环形缓冲，客户端重连时带 since 补发；
 * - 客户端按 seq 去重、发现跳号就触发一次全量刷新。
 *
 * 注意：seq 只在内存里，进程重启会归零。所以每条 hello 都带 epoch
 * （进程启动时间戳），客户端发现 epoch 变了就把本地 lastSeq 归零，
 * 否则新消息的 seq 会小于旧 lastSeq 被误丢。
 */

/** 单个用户最多保留的推送条数 */
const MAX_BUFFER = 200;
/** 超过这个时间的推送不再补发（REST 全量刷新足够覆盖） */
const TTL_MS = 5 * 60_000;

/** 进程启动标识：客户端用它判断服务端是否重启过 */
export const EPOCH = `${process.pid}-${Date.now()}`;

const seqs = new Map<string, number>();
const buffers = new Map<string, { seq: number; ts: number; payload: any }[]>();

/* ---------------- 延迟埋点（P3） ----------------
 * 只保留内存中的最近 1000 个样本，进程重启即清空。
 * push：数据产生（payload.ts）→ 入队发送
 * ack ：入队发送 → 客户端确认收到
 */
const MAX_SAMPLES = 1000;
const pushSamples: number[] = [];
const ackSamples: number[] = [];

function recordSample(arr: number[], ms: number): void {
  if (!Number.isFinite(ms) || ms < 0 || ms > 24 * 3600_000) return;
  arr.push(Math.round(ms));
  if (arr.length > MAX_SAMPLES) arr.shift();
}

function summarize(arr: number[]) {
  if (arr.length === 0) return { n: 0, p50: 0, p95: 0, max: 0 };
  const sorted = [...arr].sort((a, b) => a - b);
  const at = (p: number) => sorted[Math.min(sorted.length - 1, Math.floor(sorted.length * p))];
  return { n: sorted.length, p50: at(0.5), p95: at(0.95), max: sorted[sorted.length - 1] };
}

export function metricsSnapshot() {
  return {
    push: summarize(pushSamples),
    ack: summarize(ackSamples),
    ...syncStats(),
  };
}

export function currentSeq(userId: string): number {
  return seqs.get(userId) || 0;
}

/** 缓冲里最旧的一条 seq；没有缓冲时返回当前 seq + 1 */
export function oldestSeq(userId: string): number {
  const buf = buffers.get(userId);
  if (!buf || buf.length === 0) return currentSeq(userId) + 1;
  return buf[0].seq;
}

/**
 * 给消息分配 seq 并放进补发缓冲。
 * 调用方负责真正发送（broadcastToUser），这里不依赖 ws，避免循环引用。
 */
export function enqueue(userId: string, payload: any): any {
  const seq = (seqs.get(userId) || 0) + 1;
  seqs.set(userId, seq);
  const now = Date.now();
  const msg = { ...payload, seq, serverTs: now };
  // 采集→入队：位置/设备/聊天都带 ts，用它算真实延迟
  const eventTs = Number(payload?.ts ?? payload?.point?.ts ?? 0);
  recordSample(pushSamples, eventTs > 0 ? now - eventTs : NaN);
  const buf = buffers.get(userId) || [];
  buf.push({ seq, ts: Date.now(), payload: msg });
  const cutoff = Date.now() - TTL_MS;
  while (buf.length > MAX_BUFFER) buf.shift();
  while (buf.length && buf[0].ts < cutoff) buf.shift();
  buffers.set(userId, buf);
  return msg;
}

/** 取出 since 之后、仍在有效期内的消息，按 seq 升序 */
export function replaySince(userId: string, since: number): any[] {
  const buf = buffers.get(userId) || [];
  const cutoff = Date.now() - TTL_MS;
  return buf.filter((e) => e.seq > since && e.ts >= cutoff).map((e) => e.payload);
}

/** 是否存在无法补发的缺口（客户端 since 早于缓冲最旧一条） */
export function hasGap(userId: string, since: number): boolean {
  if (since <= 0) return false;
  return since < oldestSeq(userId) - 1;
}

/**
 * 记录客户端确认进度。
 * 只用于观测，不据此裁剪缓冲：同一账号可能有两台手机（owner + companion），
 * 一台 ack 了不代表另一台也收到了。
 */
export function ackUpTo(userId: string, seq: number): void {
  if (!Number.isFinite(seq) || seq <= 0) return;
  /*
   * 1.4.0：删掉原来的 acks Map。
   *
   * 它只在这个函数里 get/set，值从不导出、不影响任何行为 —— 纯观测残留，
   * 而且是按用户无界增长的（账号删了也不会回收）。延迟埋点只依赖下面这段，
   * 删掉 Map 之后统计口径不变。
   */
  // 入队→客户端确认：缓冲里还留着这条就能算
  const entry = (buffers.get(userId) || []).find((e) => e.seq === seq);
  const serverTs = Number(entry?.payload?.serverTs || 0);
  if (serverTs > 0) recordSample(ackSamples, Date.now() - serverTs);
}

export function syncStats(): { users: number; buffered: number } {
  let buffered = 0;
  for (const buf of buffers.values()) buffered += buf.length;
  return { users: buffers.size, buffered };
}
