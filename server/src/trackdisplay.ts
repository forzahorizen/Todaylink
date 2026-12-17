/**
 * 轨迹展示折叠（只影响 /locations/history 的返回，不改库、不改行程/停留）
 *
 * 为什么需要它：
 * 手机停在原地时，GNSS / 网络定位仍会每隔几十秒给出一个几十米内的新坐标。
 * 这些点单看都「合法」，但连起来就是一团长在同一个地方打转的乱线 ——
 * 地图上看起来像在移动，实际人没动。轨迹页不该把这个噪声画出来。
 *
 * 算法（只看几何 + 时间，不看速度）：
 * 1. 先按时间排序，去掉非法坐标 / 精度过差的点，合并 1 分钟内 2 米内的重复点；
 * 2. 从某个点开始，只要后续点都在它的 radiusM 内、且相邻间隔不超过 maxGapMs，
 *    就认为这段时间「没离开过这里」；
 * 3. 这段持续超过 minStayMs（默认 10 分钟）时，只保留**首、尾两个点**
 *    （首点保留到达位置，尾点保留最新位置），中间漂移点全部收起；
 * 4. 真实的步行 / 乘车会很快越出 radiusM，不会被折叠。
 *
 * 为什么保留首尾而不是只留一个点：
 * - 尾点是「现在在哪」，地图的终点标记不能漂到较早的坐标上；
 * - 首尾之间最多 radiusM，画出来是一小段，不会重新出现乱线。
 *
 * 参数默认值对应线上数据（鸿蒙精度约 11m、安卓约 30m）：50m / 10min。
 * 半径太小挡不住漂移，太大可能吞掉在小区里绕一圈的慢走；50m 是两者的折中。
 */
export interface TrackPointLike {
  ts: number;
  lat: number;
  lon: number;
  accuracy?: number | null;
}

export interface TrackFoldOptions {
  /** 认为「还在原地」的半径（米） */
  radiusM?: number;
  /** 持续多久才算一次停留（毫秒） */
  minStayMs?: number;
  /** 相邻两点间隔超过它就不算同一段（毫秒） */
  maxGapMs?: number;
  /** 单段最多合并多久，防止一整天的点被并成一段（毫秒） */
  maxSpanMs?: number;
  /** 精度差于它的点直接不上图（米） */
  maxAccuracyM?: number;
}

const DEFAULTS = {
  radiusM: 50,
  minStayMs: 10 * 60_000,
  maxGapMs: 30 * 60_000,
  maxSpanMs: 4 * 3600_000,
  maxAccuracyM: 200,
} as const;

/** 球面距离（米），与 Android GeoUtils / 清洗引擎同一套近似 */
export function distanceMeters(a: TrackPointLike, b: TrackPointLike): number {
  const R = 6_371_000;
  const rad = Math.PI / 180;
  const p1 = a.lat * rad;
  const p2 = b.lat * rad;
  const dp = p2 - p1;
  const dl = (b.lon - a.lon) * rad;
  const h = Math.sin(dp / 2) ** 2 + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) ** 2;
  return 2 * R * Math.asin(Math.min(1, Math.sqrt(h)));
}

function usable(p: TrackPointLike, maxAccuracyM: number): boolean {
  if (!Number.isFinite(p.ts) || !Number.isFinite(p.lat) || !Number.isFinite(p.lon)) return false;
  if (p.lat < -90 || p.lat > 90 || p.lon < -180 || p.lon > 180) return false;
  const acc = p.accuracy;
  if (acc != null && Number.isFinite(acc) && acc > maxAccuracyM) return false;
  return true;
}

/**
 * 返回折叠后的点序列（保持原对象引用，调用方仍可用 id/deviceId 等字段）。
 * 空输入返回空数组；只有一个点原样返回。
 */
export function simplifyTrackForDisplay<T extends TrackPointLike>(
  input: T[],
  opts: TrackFoldOptions = {},
): T[] {
  const radiusM = opts.radiusM ?? DEFAULTS.radiusM;
  const minStayMs = opts.minStayMs ?? DEFAULTS.minStayMs;
  const maxGapMs = opts.maxGapMs ?? DEFAULTS.maxGapMs;
  const maxSpanMs = opts.maxSpanMs ?? DEFAULTS.maxSpanMs;
  const maxAccuracyM = opts.maxAccuracyM ?? DEFAULTS.maxAccuracyM;

  const sorted = input
    .filter((p) => usable(p, maxAccuracyM))
    .slice()
    .sort((a, b) => a.ts - b.ts);

  // 1 分钟内 2 米内的重复点：鸿蒙端静止时约有一半点是同一坐标重复上报
  const points: T[] = [];
  for (const p of sorted) {
    const last = points[points.length - 1];
    if (last && p.ts - last.ts <= 60_000 && distanceMeters(last, p) < 2) continue;
    points.push(p);
  }
  if (points.length <= 2) return points;

  const out: T[] = [];
  let i = 0;
  while (i < points.length) {
    const anchor = points[i];
    let j = i + 1;
    while (j < points.length) {
      const p = points[j];
      if (p.ts - points[j - 1].ts > maxGapMs) break;
      if (p.ts - anchor.ts > maxSpanMs) break;
      if (distanceMeters(anchor, p) > radiusM) break;
      j += 1;
    }
    const spanMs = j > i ? points[j - 1].ts - anchor.ts : 0;
    if (j - i >= 3 && spanMs >= minStayMs) {
      out.push(anchor);
      out.push(points[j - 1]);
      i = j;
    } else {
      out.push(anchor);
      i += 1;
    }
  }
  return out;
}
