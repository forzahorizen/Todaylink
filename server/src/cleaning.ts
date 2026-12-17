/**
 * 定位数据清洗 + 空窗标注引擎（纯函数、旁路、只读）
 *
 * 设计约束（与 docs/LOCATION-QUALITY-1.0.17.md 一致）：
 * 1. **不静默清洗**：原始点永不删除。每个点的处置（保留/合并/不采纳）都带 reason、
 *    触发的规则 id、当时的规则参数，输出在 decisions[] / audit[] 里，可逐条回溯。
 * 2. **不改写入语义**：本模块只在查询时计算视图，不碰 location_points 表、
 *    不碰 /api/locations/batch 的响应，老客户端零感知、零兼容风险。
 * 3. **不臆造原因**：空窗原因必须由传入的证据（activity / device status / restart）
 *    支撑；证据不足时明确标 UNKNOWN_NO_EVIDENCE 并给 suspected 推测，绝不留空白。
 * 4. **可配置**：规则从 config/location-cleaning.json 读，输出的 rulesHash 让每次
 *    结果都能对应到当时的规则版本。
 *
 * 用法：
 *   const result = cleanWindow({ points, window, rules, activity });
 *   // result.raw / cleanPoints / gaps / decisions / audit / summary
 */
import { createHash } from 'node:crypto';

export type ReasonCode =
  | 'DUPLICATE_ID'
  | 'DUPLICATE_NEAR_POINT'
  | 'MISSING_ACCURACY'
  | 'ACCURACY_WARN'
  | 'ACCURACY_DROP'
  | 'IMPLAUSIBLE_JUMP'
  | 'UNCERTAIN_JUMP'
  | 'STATIONARY_DRIFT'
  | 'SPIKE_RETURN'
  | 'DWELL_MERGED'
  | 'DWELL_ANCHOR'
  | 'MISSING_PROVIDER'
  | 'MISSING_STEPS'
  | 'MISSING_MOVING'
  | 'SENSOR_UNKNOWN_WINDOW'
  | 'OUT_OF_ORDER'
  | 'INVALID_COORD'
  | 'OUT_OF_WINDOW';

export type GapReason =
  | 'LOCATION_GAP'        // 设备在（有状态/心跳/事件），定位点没上来
  | 'LOCATION_MISSING'    // 有点，但全部因精度/坐标不可用被判不可采纳
  | 'DEVICE_LOST'         // 无任何活动证据且静默超过阈值，需活动序列支撑
  | 'NO_REPORT'           // 查询窗口内一条上报都没有
  | 'SERVER_RESTART'      // 运维事件命中（叠加因素，不单独替他原因）
  | 'UNKNOWN_NO_EVIDENCE';// 没有活动序列，无法事后判定，明确标「未知」而非空白

export type DecisionKind = 'keep' | 'merged' | 'drop';

export interface CleaningRules {
  version: string;
  /** 去重：该时间窗内且位移小于阈值视为同一点，保留精度更好的 */
  dedupMs: number;
  dedupDistanceM: number;
  /** 精度：0/缺失不参与阈值判断，单独标 MISSING_ACCURACY */
  accuracyWarnM: number;
  accuracyDropM: number;
  /** 异常跳变：隐含速度 + 单点位移双阈值 */
  maxSpeedMps: number;
  maxJumpM: number;
  /** 两端精度都差时，跳变只标记不丢弃（避免把真行程误删） */
  uncertainJumpOnPoorAccuracy: boolean;
  /**
   * 静止漂移死区：在原点的半径内连续待够这时长，圈内的偏移判为未移动。
   * 典型场景：手机放桌上，GNSS 每隔几秒在 20m 内乱跳，一天能累出好几公里。
   *
   * 1.5.4：从 60s 调到 120s。dwell 的最小合并窗口是 60s，两者都取 60s 时
   * 漂移规则会先把点 drop 掉，dwell 根本没机会合并（location-cleaning 两条用例
   * 一直红）。先让 dwell 吃掉第一个 60s 驻留窗口，2 分钟后再判漂移。
   */
  stationaryDriftRadiusM: number;
  stationaryDriftMinMs: number;
  /**
   * 尖刺回归：先跳出去 spikeOutM 以上、又在 spikeMaxReturnMs 内回到原处，
   * 且首尾两点本身相距小于 spikeReturnM —— 这个中间点不记录。
   */
  spikeOutM: number;
  spikeReturnM: number;
  spikeMaxReturnMs: number;
  /** 驻留合并：连续点落在半径内且跨度达到最小时长 */
  dwellRadiusM: number;
  dwellMinMs: number;
  /** 空窗：相邻上报间隔阈值 */
  gapWarnMs: number;
  gapLostMs: number;
  /** 传感器全窗未知时（steps 全 0/-1），给整窗打一条证据标记 */
  minPointsForSensorUnknown: number;
  markMissing: boolean;
}

export const DEFAULT_RULES: CleaningRules = {
  version: '1.1.1',
  dedupMs: 3_000,
  dedupDistanceM: 3.0,
  accuracyWarnM: 60,
  accuracyDropM: 200,
  maxSpeedMps: 45,
  maxJumpM: 500,
  uncertainJumpOnPoorAccuracy: true,
  stationaryDriftRadiusM: 30,
  stationaryDriftMinMs: 120_000,
  spikeOutM: 50,
  spikeReturnM: 30,
  spikeMaxReturnMs: 180_000,
  dwellRadiusM: 30,
  dwellMinMs: 60_000,
  gapWarnMs: 120_000,
  gapLostMs: 300_000,
  minPointsForSensorUnknown: 10,
  markMissing: true,
};

export interface RawPoint {
  id: string;
  ts: number;
  lat: number;
  lon: number;
  accuracy?: number;
  speed?: number;
  bearing?: number;
  provider?: string;
  steps?: number;
  moving?: boolean;
  deviceId?: string;
}

export interface ActivityEvent {
  ts: number;
  kind: 'heartbeat' | 'status' | 'event' | 'restart';
  label?: string;
}

export interface CleanInput {
  points: RawPoint[];
  window: { start: number; end: number };
  rules?: Partial<CleaningRules>;
  activity?: ActivityEvent[];
  /** 供尾部边沿空窗计算，默认取 window.end，避免把「未来」算成失联 */
  now?: number;
}

export interface PointDecision {
  id: string;
  ts: number;
  decision: DecisionKind;
  reasons: ReasonCode[];
  /** 触发的规则 id，形如 "dedup" / "accuracy" / "jump" / "dwell" */
  ruleIds: string[];
  evidence: Record<string, number | string | boolean | null>;
  mergedInto?: string;
}

export interface CleanPoint extends RawPoint {
  quality: {
    grade: 'good' | 'warn' | 'poor' | 'unknown';
    sourceKind: 'gnss' | 'network' | 'vendor-fused' | 'unknown';
    flags: ReasonCode[];
    dwellCount?: number;
    dwellSpanMs?: number;
  };
}

export interface GapSegment {
  id: string;
  fromTs: number;
  toTs: number;
  durationMs: number;
  level: 'GAP' | 'LOST';
  reason: GapReason;
  reasonLabel: string;
  suspected?: string;
  evidence: {
    prevPointId: string | null;
    nextPointId: string | null;
    prevAccuracyM: number | null;
    nextAccuracyM: number | null;
    pointsInside: number;
    droppedPointsInside: number;
    activityInside: number;
    /** 只有 heartbeat / status 算「设备存活证据」；app_open 这类用户操作事件不算 */
    statusInside: number;
    eventInside: number;
    restartInside: number;
    crossGapDistanceM: number | null;
  };
}

export interface AuditEntry {
  seq: number;
  ruleId: string;
  pointId?: string;
  ts?: number;
  detail: string;
  params: Record<string, number | string | boolean>;
}

export interface CleanResult {
  window: { start: number; end: number };
  ruleVersion: string;
  rulesHash: string;
  rules: CleaningRules;
  generatedAt: number;
  raw: RawPoint[];
  cleanPoints: CleanPoint[];
  decisions: PointDecision[];
  gaps: GapSegment[];
  audit: AuditEntry[];
  summary: {
    rawCount: number;
    kept: number;
    merged: number;
    dropped: number;
    flagged: number;
    gapCount: number;
    gapTotalMs: number;
    coverageMs: number;
    coverageRatio: number;
    byReason: Record<string, number>;
  };
}

const REASON_LABEL: Record<GapReason, string> = {
  LOCATION_GAP: '定位空窗（设备在线，定位未上报）',
  LOCATION_MISSING: '定位不可用（有点但精度/坐标不合格）',
  DEVICE_LOST: '设备失联（无心跳、无状态、无定位）',
  NO_REPORT: '窗口内无上报',
  SERVER_RESTART: '服务端重启窗口',
  UNKNOWN_NO_EVIDENCE: '原因未定（缺少活动证据，待补采）',
};

/** 稳定哈希：同一套规则永远同一个 hash，便于把结论钉在规则版本上 */
export function rulesHash(rules: CleaningRules): string {
  return createHash('sha256').update(JSON.stringify(rules)).digest('hex').slice(0, 16);
}

export function mergeRules(partial?: Partial<CleaningRules>): CleaningRules {
  return { ...DEFAULT_RULES, ...(partial || {}) };
}

export function loadRules(json: unknown): CleaningRules {
  if (!json || typeof json !== 'object') return { ...DEFAULT_RULES };
  const allowed = Object.keys(DEFAULT_RULES) as (keyof CleaningRules)[];
  const out: CleaningRules = { ...DEFAULT_RULES };
  for (const key of allowed) {
    const v = (json as Record<string, unknown>)[key];
    if (v === undefined) continue;
    if (key === 'version') {
      if (typeof v === 'string' && v) out.version = v;
    } else if (key === 'markMissing' || key === 'uncertainJumpOnPoorAccuracy') {
      if (typeof v === 'boolean') (out as any)[key] = v;
    } else if (typeof v === 'number' && Number.isFinite(v) && v >= 0) {
      (out as any)[key] = v;
    }
  }
  return out;
}

function distanceM(a: { lat: number; lon: number }, b: { lat: number; lon: number }): number {
  const r = 6371008.8;
  const p1 = (a.lat * Math.PI) / 180;
  const p2 = (b.lat * Math.PI) / 180;
  const dp = p2 - p1;
  const dl = ((b.lon - a.lon) * Math.PI) / 180;
  const h = Math.sin(dp / 2) ** 2 + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) ** 2;
  return 2 * r * Math.asin(Math.min(1, Math.sqrt(h)));
}

function sourceKindOf(provider?: string): CleanPoint['quality']['sourceKind'] {
  const p = (provider || '').toLowerCase();
  if (!p) return 'unknown';
  if (p === 'gps' || p.includes('gnss')) return 'gnss';
  if (p === 'network' || p.includes('cell') || p.includes('wifi')) return 'network';
  // 实测：华为 HarmonyOS 返回 "harmony"，是厂商融合定位，不是系统 GPS_PROVIDER。
  // 标成 vendor-fused，让 UI/规则能区分「真 GNSS 点」和「融合点」。
  return 'vendor-fused';
}

function gradeOf(accuracy: number | undefined, rules: CleaningRules): CleanPoint['quality']['grade'] {
  if (accuracy === undefined || accuracy === null || accuracy <= 0) return 'unknown';
  if (accuracy > rules.accuracyWarnM) return 'poor';
  if (accuracy > 20) return 'warn';
  return 'good';
}

/**
 * 主入口。输入原始点 + 查询窗口 +（可选）活动证据，输出可回溯的清洗视图。
 */
export function cleanWindow(input: CleanInput): CleanResult {
  const rules = mergeRules(input.rules);
  const hash = rulesHash(rules);
  const generatedAt = Date.now();
  const { start, end } = input.window;
  const activity = (input.activity || []).slice().sort((a, b) => a.ts - b.ts);
  const decisions: PointDecision[] = [];
  const audit: AuditEntry[] = [];
  const byReason: Record<string, number> = {};
  let seq = 0;

  const note = (ruleId: string, detail: string,
    params: Record<string, number | string | boolean>, pointId?: string, ts?: number) => {
    audit.push({ seq: seq++, ruleId, pointId, ts, detail, params });
  };
  const countReason = (r: string) => { byReason[r] = (byReason[r] || 0) + 1; };
  const addReasons = (reasons: ReasonCode[]) => reasons.forEach((r) => countReason(r));

  // ---------- 0. 排序（稳定：ts 升序，同 ts 按 id） ----------
  const sorted = input.points.slice().sort((a, b) => a.ts - b.ts || String(a.id).localeCompare(String(b.id)));
  let outOfOrder = 0;
  for (let i = 1; i < sorted.length; i++) if (input.points[i - 1]?.ts > input.points[i]?.ts) outOfOrder++;
  if (outOfOrder > 0) {
    note('sort', `输入有 ${outOfOrder} 处时间倒序，已按 ts 升序重排`, { outOfOrder });
  }

  const raw: RawPoint[] = [];
  const seenIds = new Set<string>();
  // 不能用 Map<id, decision>：两个点允许同 id（老客户端 id 由 ts+坐标拼成，可能撞），
  // Map 会让前一条决策被覆盖，被替换的点就查不到「为什么没了」。
  const preDecisions: PointDecision[] = [];
  const decisionKey = (id: string, ts: number) => `${id}@${ts}`;

  // ---------- 1. 窗口 / 坐标 / 重复 ----------
  for (const p of sorted) {
    const reasons: ReasonCode[] = [];
    const ruleIds: string[] = [];
    const evidence: PointDecision['evidence'] = {};
    const id = String(p.id);

    const outOfWindow = !(p.ts >= start && p.ts < end);
    const invalidCoord = !Number.isFinite(p.lat) || !Number.isFinite(p.lon)
      || Math.abs(p.lat) > 90 || Math.abs(p.lon) > 180;
    const duplicateId = seenIds.has(id);
    if (outOfWindow) { reasons.push('OUT_OF_WINDOW'); ruleIds.push('window'); }
    if (invalidCoord) { reasons.push('INVALID_COORD'); ruleIds.push('coord'); }
    if (duplicateId) { reasons.push('DUPLICATE_ID'); ruleIds.push('dedup'); }
    seenIds.add(id);

    if (outOfWindow || invalidCoord || duplicateId) {
      addReasons(reasons);
      preDecisions.push({ id, ts: p.ts, decision: 'drop', reasons, ruleIds, evidence });
      note('filter', reasons.join(','), { dedupMs: rules.dedupMs }, id, p.ts);
      continue;
    }

    const last = raw[raw.length - 1];
    if (last && p.ts - last.ts <= rules.dedupMs) {
      const d = distanceM(last, p);
      if (d <= rules.dedupDistanceM) {
        // 近距离重复：保留精度更好的那个，另一个留痕后不进入候选（不静默丢）
        evidence.dedupDistanceM = Math.round(d * 100) / 100;
        evidence.dedupDeltaMs = p.ts - last.ts;
        const better = (p.accuracy ?? Infinity) < (last.accuracy ?? Infinity);
        if (better) {
          const oldId = String(last.id);
          const prev = preDecisions.find((d) => decisionKey(d.id, d.ts) === decisionKey(oldId, last.ts));
          if (prev) {
            prev.decision = 'drop';
            prev.reasons.push('DUPLICATE_NEAR_POINT');
            prev.ruleIds.push('dedup');
            prev.mergedInto = id;
            prev.evidence = evidence;
          } else {
            preDecisions.push({
              id: oldId, ts: last.ts, decision: 'drop',
              reasons: ['DUPLICATE_NEAR_POINT'], ruleIds: ['dedup'],
              evidence, mergedInto: id,
            });
          }
          raw[raw.length - 1] = p;
        } else {
          preDecisions.push({
            id, ts: p.ts, decision: 'drop',
            reasons: ['DUPLICATE_NEAR_POINT'], ruleIds: ['dedup'], evidence, mergedInto: String(last.id),
          });
        }
        addReasons(['DUPLICATE_NEAR_POINT']);
        note('dedup', `重复点 ${d.toFixed(2)}m / ${p.ts - last.ts}ms`,
          { dedupMs: rules.dedupMs, dedupDistanceM: rules.dedupDistanceM }, id, p.ts);
        continue;
      }
    }

    if (reasons.length) {
      addReasons(reasons);
      preDecisions.push({ id, ts: p.ts, decision: 'keep', reasons, ruleIds, evidence });
    }
    raw.push(p);
  }

  // ---------- 2. 精度 / 缺失字段 / 异常跳变 ----------
  const candidates: CleanPoint[] = [];
  let lastKept: CleanPoint | null = null;
  /** 静止漂移锚点：只有走出半径才换，圈内的偏移不更新它 */
  let driftAnchor: RawPoint | null = null;
  let driftAnchorTs = 0;
  for (let idx = 0; idx < raw.length; idx++) {
    const p = raw[idx];
    const d: PointDecision = preDecisions.find(
      (x) => decisionKey(x.id, x.ts) === decisionKey(String(p.id), p.ts) && x.decision !== 'drop',
    ) || {
      id: String(p.id), ts: p.ts, decision: 'keep', reasons: [], ruleIds: [], evidence: {},
    };
    const flags: ReasonCode[] = [...d.reasons];
    const acc = p.accuracy;

    if (rules.markMissing) {
      if (acc === undefined || acc === null || acc <= 0) {
        flags.push('MISSING_ACCURACY'); d.ruleIds.push('missing');
      }
      if (!p.provider) { flags.push('MISSING_PROVIDER'); d.ruleIds.push('missing'); }
      if (p.steps === undefined || p.steps === null || p.steps < 0) {
        flags.push('MISSING_STEPS'); d.ruleIds.push('missing');
      }
      if (p.moving === undefined || p.moving === null) {
        flags.push('MISSING_MOVING'); d.ruleIds.push('missing');
      }
    }

    if (acc !== undefined && acc !== null && acc > 0) {
      d.evidence.accuracyM = Math.round(acc * 10) / 10;
      if (acc > rules.accuracyDropM) {
        flags.push('ACCURACY_DROP'); d.decision = 'drop'; d.ruleIds.push('accuracy');
        note('accuracy', `精度 ${acc.toFixed(1)}m 超过丢弃阈值`, { accuracyDropM: rules.accuracyDropM }, String(p.id), p.ts);
      } else if (acc > rules.accuracyWarnM) {
        flags.push('ACCURACY_WARN'); d.ruleIds.push('accuracy');
        note('accuracy', `精度 ${acc.toFixed(1)}m 超过告警阈值（保留并标记）`, { accuracyWarnM: rules.accuracyWarnM }, String(p.id), p.ts);
      }
    }

    /*
     * 1.1.1 新增：静止漂移 & 尖刺回归。
     * 两条都只看几何关系，不看速度 —— 漂移通常发生在几秒内，
     * 按速度判会被当成「高速移动」，越判越像行程。
     */
    if (d.decision !== 'drop') {
      // 尖刺：A → B → C，B 先远离 A、又很快回到 C，而 A/C 本身很近 → B 是漂移
      if (idx > 0 && idx + 1 < raw.length) {
        const a = raw[idx - 1];
        const c = raw[idx + 1];
        const ab = distanceM(a, p);
        const bc = distanceM(p, c);
        const ac = distanceM(a, c);
        const backMs = c.ts - p.ts;
        if (backMs > 0 && backMs <= rules.spikeMaxReturnMs
          && ab >= rules.spikeOutM && bc >= rules.spikeOutM && ac <= rules.spikeReturnM) {
          flags.push('SPIKE_RETURN');
          d.decision = 'drop';
          d.ruleIds.push('spike');
          d.evidence.spikeOutDistanceM = Math.round(Math.max(ab, bc));
          d.evidence.spikeReturnDistanceM = Math.round(ac);
          note('spike',
            `尖刺回归：出去 ${Math.round(ab)}m / 回来 ${Math.round(bc)}m，首尾只差 ${Math.round(ac)}m，不记录`,
            { spikeOutM: rules.spikeOutM, spikeReturnM: rules.spikeReturnM },
            String(p.id), p.ts);
        }
      }

      // 静止漂移：在锚点圈内且已待够时长 → 判为未移动，不累计距离
      if (d.decision !== 'drop') {
        /*
         * 中间断报超过 gapWarnMs 时重置锚点：这段时间没有任何证据说明人还在原地，
         * 不能拿几十分钟前的锚点把新点判成「漂移」。不重置的话，
         * 「空窗两侧各一个代表点」会被吞成 1 个（location-cleaning 用例）。
         */
        const prevRaw = idx > 0 ? raw[idx - 1] : null;
        if (prevRaw && p.ts - prevRaw.ts > rules.gapWarnMs) driftAnchor = null;
        if (driftAnchor && distanceM(driftAnchor, p) <= rules.stationaryDriftRadiusM) {
          const stayMs = p.ts - driftAnchorTs;
          if (stayMs >= rules.stationaryDriftMinMs) {
            flags.push('STATIONARY_DRIFT');
            d.decision = 'drop';
            d.ruleIds.push('drift');
            d.evidence.stationaryDriftM = Math.round(distanceM(driftAnchor, p));
            d.evidence.stationaryStayMs = stayMs;
            note('drift',
              `静止漂移：${Math.round(distanceM(driftAnchor, p))}m 偏移（同一位置已待 ${Math.round(stayMs / 1000)}s），判为未移动`,
              { stationaryDriftRadiusM: rules.stationaryDriftRadiusM, stationaryDriftMinMs: rules.stationaryDriftMinMs },
              String(p.id), p.ts);
          }
        } else {
          driftAnchor = p;
          driftAnchorTs = p.ts;
        }
      }
    }

    if (lastKept && d.decision !== 'drop') {
      const dt = p.ts - lastKept.ts;
      const dm = distanceM(lastKept, p);
      const v = dt > 0 ? dm / (dt / 1000) : Infinity;
      d.evidence.impliedMps = Math.round(v * 10) / 10;
      d.evidence.jumpDistanceM = Math.round(dm * 10) / 10;
      if (dm > rules.maxJumpM || v > rules.maxSpeedMps) {
        const poorEnds = (acc || 0) > rules.accuracyWarnM || (lastKept.accuracy || 0) > rules.accuracyWarnM;
        if (rules.uncertainJumpOnPoorAccuracy && poorEnds) {
          flags.push('UNCERTAIN_JUMP'); d.ruleIds.push('jump');
          note('jump', `疑似跳变 ${dm.toFixed(0)}m / ${v.toFixed(1)}m/s，但端点精度差，仅标记不丢弃`,
            { maxJumpM: rules.maxJumpM, maxSpeedMps: rules.maxSpeedMps }, String(p.id), p.ts);
        } else {
          flags.push('IMPLAUSIBLE_JUMP'); d.decision = 'drop'; d.ruleIds.push('jump');
          note('jump', `异常跳变 ${dm.toFixed(0)}m / ${v.toFixed(1)}m/s，不进入清洗视图`,
            { maxJumpM: rules.maxJumpM, maxSpeedMps: rules.maxSpeedMps }, String(p.id), p.ts);
        }
      }
    }

    // 只统计本阶段新增的标记：去重阶段已经计过的不再重复
    addReasons(flags.slice(d.reasons.length));
    d.reasons = flags;
    const cp: CleanPoint = {
      ...p,
      quality: {
        grade: gradeOf(acc, rules),
        sourceKind: sourceKindOf(p.provider),
        flags,
      },
    };
    decisions.push(d);
    candidates.push(cp);
    if (d.decision !== 'drop') lastKept = cp;
  }

  // ---------- 3. 驻留合并（在采纳点序列上做） ----------
  const kept = candidates.filter((_, i) => decisions[i].decision !== 'drop');
  const cleanPoints: CleanPoint[] = [];
  let i = 0;
  while (i < kept.length) {
    let j = i;
    const anchor = kept[i];
    // 驻留不能跨空窗合并：中间隔了 gapWarnMs 以上，两端就算坐标相同也不是同一次驻留，
    // 否则「6 分钟没上报」会被抹平成「一直站在这儿」。
    while (j + 1 < kept.length
      && kept[j + 1].ts - kept[j].ts <= rules.gapWarnMs
      && distanceM(anchor, kept[j + 1]) <= rules.dwellRadiusM) j++;
    const span = j > i ? kept[j].ts - anchor.ts : 0;
    if (j > i && span >= rules.dwellMinMs) {
      // 代表点取精度最好的那个，带合并计数与跨度，原始点仍留在 raw[] 与 decisions[] 里
      let best = i;
      for (let k = i + 1; k <= j; k++) {
        if ((kept[k].accuracy ?? Infinity) < (kept[best].accuracy ?? Infinity)) best = k;
      }
      const rep: CleanPoint = {
        ...kept[best],
        quality: { ...kept[best].quality, dwellCount: j - i + 1, dwellSpanMs: span },
      };
      cleanPoints.push(rep);
      for (let k = i; k <= j; k++) {
        const d = decisions.find((x) => x.id === String(kept[k].id));
        if (!d) continue;
        if (k === best) {
          d.reasons.push('DWELL_ANCHOR'); addReasons(['DWELL_ANCHOR']);
        } else {
          d.decision = 'merged';
          d.reasons.push('DWELL_MERGED'); addReasons(['DWELL_MERGED']);
          d.mergedInto = String(kept[best].id);
        }
        d.ruleIds.push('dwell');
      }
      note('dwell', `合并 ${j - i + 1} 个驻留点（${Math.round(span / 1000)}s）`,
        { dwellRadiusM: rules.dwellRadiusM, dwellMinMs: rules.dwellMinMs }, String(kept[best].id), anchor.ts);
      i = j + 1;
    } else {
      cleanPoints.push(kept[i]);
      i++;
    }
  }

  // 去重/坐标/窗口阶段就被挡掉的点不在候选序列里，但**必须出现在决策表中**，
  // 否则「点少了却查不到为什么」又变成静默清洗。
  const earlyDecisions: PointDecision[] = [];
  const seenDecisionIds = new Set(decisions.map((d) => decisionKey(d.id, d.ts)));
  for (const d of preDecisions) {
    if (!seenDecisionIds.has(decisionKey(d.id, d.ts))) earlyDecisions.push(d);
  }
  const allDecisions = [...decisions, ...earlyDecisions]
    .sort((a, b) => a.ts - b.ts || a.id.localeCompare(b.id));

  // ---------- 4. 传感器证据：全窗 steps 恒 0/-1 时明确标记，而不是当作「没动」 ----------
  const sensorKnown = candidates.filter((p) => (p.steps ?? -1) > 0).length;
  if (rules.markMissing && candidates.length >= rules.minPointsForSensorUnknown && sensorKnown === 0) {
    note('sensor', `窗口内 ${candidates.length} 个点全部无有效步数/陀螺仪证据，运动判定须按 UNKNOWN 处理`,
      { minPointsForSensorUnknown: rules.minPointsForSensorUnknown });
    countReason('SENSOR_UNKNOWN_WINDOW');
  }

  // ---------- 5. 空窗：用「原始上报序列」算，含窗口首尾边沿 ----------
  const gaps: GapSegment[] = [];
  const inWindow = sorted.filter((p) => p.ts >= start && p.ts < end && Number.isFinite(p.lat) && Number.isFinite(p.lon));
  const horizon = Math.min(end, input.now ?? end);
  // 空窗按「有效上报」的时间序列算：精度/跳变判定不可用的点不该把一段空窗切成两半，
  // 但它们仍算「有过上报」，用于把空窗原因区分成 LOCATION_MISSING 而不是 DEVICE_LOST。
  const unusableKeys = new Set(allDecisions
    .filter((d) => d.decision === 'drop' && d.reasons.some((r) =>
      r === 'ACCURACY_DROP' || r === 'IMPLAUSIBLE_JUMP' || r === 'INVALID_COORD'))
    .map((d) => decisionKey(d.id, d.ts)));
  const duplicateKeys = new Set(allDecisions
    .filter((d) => d.reasons.includes('DUPLICATE_ID') || d.reasons.includes('DUPLICATE_NEAR_POINT'))
    .map((d) => decisionKey(d.id, d.ts)));
  const usable = inWindow.filter((p) => !unusableKeys.has(decisionKey(String(p.id), p.ts)));

  const activityBetween = (a: number, b: number) => activity.filter((e) => e.ts > a && e.ts < b);
  const buildGap = (fromTs: number, toTs: number, prev: RawPoint | null, next: RawPoint | null) => {
    const durationMs = toTs - fromTs;
    if (durationMs < rules.gapWarnMs) return;
    const inside = inWindow.filter((p) => p.ts > fromTs && p.ts < toTs);
    const droppedInside = inside.filter((p) => unusableKeys.has(decisionKey(String(p.id), p.ts))).length;
    const allUnusableInside = inside.length > 0
      && inside.every((p) => {
        const k = decisionKey(String(p.id), p.ts);
        return unusableKeys.has(k) || duplicateKeys.has(k);
      });
    const acts = activityBetween(fromTs, toTs);
    // 关键：app_open / app_close 是「用户操作」，用户没碰手机时本来就一条都没有，
    // 拿它当存活心跳会把安静待机误判成失联。只有定时状态/心跳上报算数。
    const statusInside = acts.filter((e) => e.kind === 'status' || e.kind === 'heartbeat').length;
    const eventInside = acts.filter((e) => e.kind === 'event').length;
    const restartInside = acts.filter((e) => e.kind === 'restart').length;
    const hasLivenessSeries = activity.some((e) => e.kind === 'status' || e.kind === 'heartbeat');

    let reason: GapReason;
    let suspected: string | undefined;
    if (allUnusableInside) {
      reason = 'LOCATION_MISSING';
    } else if (statusInside > 0) {
      // 设备在报状态/心跳，唯独定位没上来 → 定位空窗，不是失联
      reason = 'LOCATION_GAP';
    } else if (hasLivenessSeries && durationMs >= rules.gapLostMs) {
      // 有完整的存活时间序列、且这段时间内一条心跳/状态都没有 → 才能判失联
      reason = 'DEVICE_LOST';
    } else {
      // 没有存活序列就不能事后定性。明确标「原因未定」+ 推测，绝不留空白、也绝不编造。
      reason = 'UNKNOWN_NO_EVIDENCE';
      suspected = restartInside > 0
        ? '疑似后台定位节流，叠加服务端重启窗口（重启仅为叠加因素，非定因）'
        : '疑似后台定位节流或采集服务被系统挂起；缺少心跳/状态历史序列，无法区分失联';
    }

    const crossGapDistanceM = prev && next ? Math.round(distanceM(prev, next) * 10) / 10 : null;
    const gap: GapSegment = {
      id: `gap_${fromTs}_${toTs}`,
      fromTs, toTs, durationMs,
      level: durationMs >= rules.gapLostMs ? 'LOST' : 'GAP',
      reason,
      reasonLabel: REASON_LABEL[reason],
      ...(suspected ? { suspected } : {}),
      evidence: {
        prevPointId: prev ? String(prev.id) : null,
        nextPointId: next ? String(next.id) : null,
        prevAccuracyM: prev?.accuracy ?? null,
        nextAccuracyM: next?.accuracy ?? null,
        pointsInside: inside.length,
        droppedPointsInside: droppedInside,
        activityInside: acts.length,
        statusInside,
        eventInside,
        restartInside,
        crossGapDistanceM,
      },
    };
    gaps.push(gap);
    note('gap', `${reason} · ${(durationMs / 60000).toFixed(2)}min · 证据 status=${statusInside} event=${eventInside} restart=${restartInside}`,
      { gapWarnMs: rules.gapWarnMs, gapLostMs: rules.gapLostMs }, undefined, fromTs);
  };

  // 首边沿
  if (inWindow.length === 0) {
    gaps.push({
      id: `gap_${start}_${end}`, fromTs: start, toTs: end, durationMs: end - start,
      level: 'LOST', reason: 'NO_REPORT', reasonLabel: REASON_LABEL.NO_REPORT,
      evidence: {
        prevPointId: null, nextPointId: null, prevAccuracyM: null, nextAccuracyM: null,
        pointsInside: 0, droppedPointsInside: 0, activityInside: 0,
        statusInside: 0, eventInside: 0, restartInside: 0, crossGapDistanceM: null,
      },
    });
    note('gap', '窗口内无任何上报', { gapWarnMs: rules.gapWarnMs });
  } else if (usable.length === 0) {
    // 有点但全部不可用：整窗标 LOCATION_MISSING，而不是留白
    gaps.push({
      id: `gap_${start}_${end}`, fromTs: start, toTs: end, durationMs: end - start,
      level: 'LOST', reason: 'LOCATION_MISSING', reasonLabel: REASON_LABEL.LOCATION_MISSING,
      evidence: {
        prevPointId: null, nextPointId: null, prevAccuracyM: null, nextAccuracyM: null,
        pointsInside: inWindow.length, droppedPointsInside: unusableKeys.size,
        activityInside: 0, statusInside: 0, eventInside: 0, restartInside: 0,
        crossGapDistanceM: null,
      },
    });
    note('gap', '窗口内所有点均因精度/坐标不可用而未采纳', { accuracyDropM: rules.accuracyDropM });
  } else {
    buildGap(start, usable[0].ts, null, usable[0]);
    for (let k = 0; k + 1 < usable.length; k++) {
      buildGap(usable[k].ts, usable[k + 1].ts, usable[k], usable[k + 1]);
    }
    buildGap(usable[usable.length - 1].ts, horizon, usable[usable.length - 1], null);
  }

  const gapTotalMs = gaps.reduce((s, g) => s + g.durationMs, 0);
  const span = Math.max(0, horizon - start);
  const keptCount = cleanPoints.length;
  const mergedCount = allDecisions.filter((d) => d.decision === 'merged').length;
  const droppedCount = allDecisions.filter((d) => d.decision === 'drop').length;
  const flaggedCount = allDecisions.filter((d) => d.reasons.length > 0).length;

  return {
    window: { start, end },
    ruleVersion: rules.version,
    rulesHash: hash,
    rules,
    generatedAt,
    raw: sorted,
    cleanPoints,
    decisions: allDecisions,
    gaps,
    audit,
    summary: {
      rawCount: sorted.length,
      kept: keptCount,
      merged: mergedCount,
      dropped: droppedCount,
      flagged: flaggedCount,
      gapCount: gaps.length,
      gapTotalMs,
      coverageMs: Math.max(0, span - gapTotalMs),
      coverageRatio: span > 0 ? Math.round((Math.max(0, span - gapTotalMs) / span) * 1000) / 1000 : 0,
      byReason,
    },
  };
}
