// SPDX-License-Identifier: AGPL-3.0-only
/**
 * 「后台运行排查」纯规则内核。
 *
 * 单独放在不依赖 db / express 的文件里：服务端、单测、脚本都可以直接引，
 * 不因为 import 规则就把数据库打开。
 *
 * 红线（任意一条成立即红条）：
 *  - 明确断开次数 >= 1
 *  - 上传失败次数 >= 30
 *  - 未响应时长 / 已观测时长 >= 50%
 *
 * 其余：
 *  - 未触发红线，但上传有失败或出现未响应 → 琥珀（提醒）
 *  - 已观测且三项都正常 → 绿色
 *  - 尚未开始或无数据 → 灰色
 */

export const RUNTIME_RULES = Object.freeze({
  schemaVersion: 1,
  disconnectLimit: 1,
  uploadFailLimit: 30,
  unresponsiveRatio: 0.5,
  /** 正常心跳约 3 分钟；超过 6 分钟没有任何有效信号才开始计未响应 */
  heartbeatGraceMs: 6 * 60_000,
  rulesNote: '红线任意一条成立即不稳定；边界值取等号。',
});

export type RuntimeStatus = 'green' | 'amber' | 'red' | 'future' | 'gray';

export interface RuntimeCounters {
  disconnectCount: number;
  uploadAttempts: number;
  uploadFailed: number;
  unresponsiveSec: number;
  observedSec: number;
  /** 显式 finalize；未传时由上层按 hour 是否已结束决定 */
  finalized?: boolean;
}

export interface RuntimeTriggers {
  disconnect: boolean;
  upload: boolean;
  unresponsive: boolean;
}

export interface RuntimeJudgement {
  status: 'green' | 'amber' | 'red';
  ratio: number;
  triggers: RuntimeTriggers;
}

function safeCount(value: unknown): number {
  const n = Number(value);
  if (!Number.isFinite(n) || n <= 0) return 0;
  return Math.floor(n);
}

export function judgeRuntimeHour(input: RuntimeCounters): RuntimeJudgement {
  const observedSec = safeCount(input.observedSec);
  const disconnectCount = safeCount(input.disconnectCount);
  const uploadFailed = safeCount(input.uploadFailed);
  const unresponsiveSec = safeCount(input.unresponsiveSec);

  const triggers: RuntimeTriggers = {
    disconnect: disconnectCount >= RUNTIME_RULES.disconnectLimit,
    upload: uploadFailed >= RUNTIME_RULES.uploadFailLimit,
    // 用整数比较，避免 0.5 边界上的浮点误差：2 × 未响应 >= 已观测
    unresponsive: observedSec > 0 && unresponsiveSec * 2 >= observedSec,
  };
  const ratio = observedSec > 0 ? Math.min(1, unresponsiveSec / observedSec) : 0;

  if (triggers.disconnect || triggers.upload || triggers.unresponsive) {
    return { status: 'red', ratio, triggers };
  }
  if (uploadFailed > 0 || unresponsiveSec > 0) {
    return { status: 'amber', ratio, triggers };
  }
  return { status: 'green', ratio, triggers };
}

export interface RuntimeSummaryInput {
  status: RuntimeStatus;
  finalized?: boolean;
}

export interface RuntimeSummary {
  greenHours: number;
  amberHours: number;
  redHours: number;
  completedHours: number;
  /** 今日稳定率 = 绿色完整小时数 / 已结束且有结果的小时数；无已结束小时返回 null */
  rate: number | null;
}

export function summarizeRuntime(hours: RuntimeSummaryInput[]): RuntimeSummary {
  let greenHours = 0;
  let amberHours = 0;
  let redHours = 0;
  let completedHours = 0;
  for (const item of hours) {
    if (!item.finalized) continue;
    if (item.status !== 'green' && item.status !== 'amber' && item.status !== 'red') continue;
    completedHours += 1;
    if (item.status === 'green') greenHours += 1;
    else if (item.status === 'amber') amberHours += 1;
    else redHours += 1;
  }
  return {
    greenHours,
    amberHours,
    redHours,
    completedHours,
    rate: completedHours > 0 ? Number(((greenHours / completedHours) * 100).toFixed(1)) : null,
  };
}
