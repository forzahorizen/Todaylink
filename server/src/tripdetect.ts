/**
 * 服务端行程识别 —— 与安卓端 `track/TripDetector.kt` 同一套算法。
 *
 * 为什么服务端也要有一份：
 * 客户端的识别器出过版本差异（安卓端把 1.0 m/s 的慢速步行判成静止，
 * 行程恒为 0），历史数据已经缺了一截。服务端手里有全量原始点，
 * 补算一次就能把缺的天补回来，也不依赖各端实现。
 *
 * 改动必须与安卓端同步，否则同一天两端口径不一致。两侧算法逐行对照，
 * 阈值写在 DEFAULT_CONFIG 里，改一处就要改另一处。
 *
 * 算法需与安卓端保持同步。
 */

export interface RawPoint {
  ts: number;
  lat: number;
  lon: number;
  accuracy: number;
}

export interface DetectConfig {
  /** 精度超过这个值的点直接丢弃 */
  maxAccuracyM: number;
  /** 移动速度下限（m/s）。0.5 ≈ 1.8km/h：真人正常步速 1.0~1.4 m/s 必须算移动 */
  minMoveSpeedMs: number;
  /** 一段行程最少走多远（米） */
  minTripDistanceM: number;
  /** 一段行程最少持续多久（毫秒） */
  minTripDurationMs: number;
  /** 一个停留点最少持续多久（毫秒） */
  minStayDurationMs: number;
  /** 点间隔超过这个值视为断档，分段处理 */
  maxGapMs: number;
  /** 相邻点位移小于这个值算抖动 */
  jitterDistanceM: number;
  /** 静止漂移死区半径（米），实际半径还会随精度放大 */
  stationaryRadiusM: number;
  /** 位移门槛随精度放大的系数：门槛 = max(静止半径, 精度 × 本系数) */
  accuracyFactor: number;
  /** 尖刺剔除：出去多远算跳出去 */
  spikeOutM: number;
  /** 尖刺剔除：回到多远算回来了 */
  spikeReturnM: number;
  /** 尖刺剔除：多少毫秒内回来还算跳出去又跳回来 */
  spikeMaxReturnMs: number;
  /** 测速平滑窗口（区间个数） */
  speedWindow: number;
  /** 移动区间之间允许的静态空档（毫秒） */
  mergeGapMs: number;
  /** 速度上限（m/s），超过就是坐标跳飞 */
  maxPlausibleSpeedMs: number;
}

export const DEFAULT_CONFIG: DetectConfig = {
  maxAccuracyM: 100,
  minMoveSpeedMs: 0.5,
  minTripDistanceM: 120,
  minTripDurationMs: 2 * 60_000,
  minStayDurationMs: 8 * 60_000,
  maxGapMs: 10 * 60_000,
  jitterDistanceM: 8,
  stationaryRadiusM: 30,
  accuracyFactor: 1.5,
  spikeOutM: 50,
  spikeReturnM: 30,
  spikeMaxReturnMs: 3 * 60_000,
  speedWindow: 3,
  mergeGapMs: 90_000,
  maxPlausibleSpeedMs: 70,
};

export interface DetectedTrip {
  /** 与客户端同一套 id 格式：客户端后补同一段时直接覆盖，不会出现两条 */
  id: string;
  startTs: number;
  endTs: number;
  distanceM: number;
  durationMs: number;
  mode: string;
  polyline: string;
}

export interface DetectedStay {
  id: string;
  arrivalTs: number;
  departureTs: number;
  lat: number;
  lon: number;
  radiusM: number;
  address: string;
}

const EARTH_RADIUS_M = 6_371_000;

/** Haversine 距离（米），与安卓端 GeoUtils.distanceMeters 同一公式 */
export function distanceMeters(lat1: number, lon1: number, lat2: number, lon2: number): number {
  const dLat = (lat2 - lat1) * Math.PI / 180;
  const dLon = (lon2 - lon1) * Math.PI / 180;
  const a = Math.sin(dLat / 2) ** 2
    + Math.cos(lat1 * Math.PI / 180) * Math.cos(lat2 * Math.PI / 180) * Math.sin(dLon / 2) ** 2;
  return 2 * EARTH_RADIUS_M * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
}

function accuracyOf(p: RawPoint): number {
  return p.accuracy > 0 ? p.accuracy : 0;
}

function isCoordValid(lat: number, lon: number): boolean {
  if (!(lat >= -90 && lat <= 90 && lon >= -180 && lon <= 180)) return false;
  return !(lat === 0 && lon === 0);
}

/** 精度差的点过滤 + 3 秒内重复点合并 */
function sanitize(raw: RawPoint[], config: DetectConfig): RawPoint[] {
  const sorted = [...raw].sort((a, b) => a.ts - b.ts);
  const out: RawPoint[] = [];
  for (const p of sorted) {
    if (!isCoordValid(p.lat, p.lon)) continue;
    if (p.accuracy > 0 && p.accuracy > config.maxAccuracyM) continue;
    const last = out[out.length - 1];
    if (last) {
      if (p.ts - last.ts < 3_000) {
        if (distanceMeters(last.lat, last.lon, p.lat, p.lon) < 3) continue;
      }
    }
    out.push(p);
  }
  return out;
}

/** 尖刺剔除：出去很远又在几分钟内回来 → 那是定位漂移 */
function despike(points: RawPoint[], config: DetectConfig): RawPoint[] {
  if (points.length < 3) return points;
  let cur = points;
  for (let round = 0; round < 3; round++) {
    if (cur.length < 3) return cur;
    const out: RawPoint[] = [cur[0]];
    let removed = false;
    let i = 1;
    while (i < cur.length - 1) {
      const a = out[out.length - 1];
      const b = cur[i];
      const c = cur[i + 1];
      const ab = distanceMeters(a.lat, a.lon, b.lat, b.lon);
      const bc = distanceMeters(b.lat, b.lon, c.lat, c.lon);
      const ac = distanceMeters(a.lat, a.lon, c.lat, c.lon);
      const quickReturn = c.ts - b.ts >= 1 && c.ts - b.ts <= config.spikeMaxReturnMs;
      if (quickReturn && ab >= config.spikeOutM && bc >= config.spikeOutM && ac <= config.spikeReturnM) {
        removed = true;
        i += 1;
        continue;
      }
      out.push(b);
      i += 1;
    }
    out.push(cur[cur.length - 1]);
    cur = out;
    if (!removed) return cur;
  }
  return cur;
}

/** 静止漂移抑制：锚点模型，半径随精度放大 */
function suppressStationaryDrift(points: RawPoint[], config: DetectConfig): RawPoint[] {
  if (points.length < 2) return points;
  const out: RawPoint[] = [points[0]];
  let anchor = points[0];
  for (const p of points.slice(1)) {
    const radius = Math.max(
      config.stationaryRadiusM,
      Math.max(accuracyOf(anchor), accuracyOf(p)) * config.accuracyFactor,
    );
    if (distanceMeters(anchor.lat, anchor.lon, p.lat, p.lon) <= radius) continue;
    anchor = p;
    out.push(p);
  }
  const last = points[points.length - 1];
  if (out[out.length - 1].ts !== last.ts) out.push(last);
  return out;
}

function splitByGap(points: RawPoint[], maxGapMs: number): RawPoint[][] {
  const segments: RawPoint[][] = [];
  let current: RawPoint[] = [];
  for (const p of points) {
    if (current.length && p.ts - current[current.length - 1].ts > maxGapMs) {
      segments.push(current);
      current = [];
    }
    current.push(p);
  }
  if (current.length) segments.push(current);
  return segments;
}

/** 坐标跳飞保护：implied 速度超上限就断开（实测抓到过北京天安门的坐标） */
function splitByImplausibleSpeed(points: RawPoint[], config: DetectConfig): RawPoint[][] {
  if (points.length < 2) return [points];
  const out: RawPoint[][] = [];
  let current: RawPoint[] = [points[0]];
  for (let i = 0; i < points.length - 1; i++) {
    const dt = points[i + 1].ts - points[i].ts;
    const d = distanceMeters(points[i].lat, points[i].lon, points[i + 1].lat, points[i + 1].lon);
    if (dt > 0 && d / (dt / 1000) > config.maxPlausibleSpeedMs) {
      if (current.length >= 2) out.push(current);
      current = [points[i + 1]];
    } else {
      current.push(points[i + 1]);
    }
  }
  if (current.length >= 2) out.push(current);
  return out;
}

interface Run { moving: boolean; start: number; end: number }

function detectSegment(
  points: RawPoint[],
  config: DetectConfig,
  date: string,
): { trips: DetectedTrip[]; stays: DetectedStay[] } {
  const trips: DetectedTrip[] = [];
  const stays: DetectedStay[] = [];
  const n = points.length;
  const intervals = n - 1;
  if (intervals < 1) return { trips, stays };

  const distance = new Array<number>(intervals).fill(0);
  const seconds = new Array<number>(intervals).fill(0);
  const rawSpeed = new Array<number>(intervals).fill(0);
  const minDistance = new Array<number>(intervals).fill(0);

  for (let i = 0; i < intervals; i++) {
    seconds[i] = (points[i + 1].ts - points[i].ts) / 1000;
    distance[i] = distanceMeters(points[i].lat, points[i].lon, points[i + 1].lat, points[i + 1].lon);
    rawSpeed[i] = seconds[i] > 0 ? distance[i] / seconds[i] : 0;
    minDistance[i] = Math.max(
      config.stationaryRadiusM,
      Math.max(accuracyOf(points[i]), accuracyOf(points[i + 1])) * config.accuracyFactor,
    );
  }

  // 滑动窗口测速
  const speed = new Array<number>(intervals).fill(0);
  const win = Math.max(1, config.speedWindow);
  for (let i = 0; i < intervals; i++) {
    const lo = Math.max(0, i - win + 1);
    let d = 0;
    let t = 0;
    for (let k = lo; k <= i; k++) {
      d += distance[k];
      t += seconds[k];
    }
    speed[i] = t > 0 ? d / t : 0;
  }

  const moving = new Array<boolean>(intervals).fill(false);
  for (let i = 0; i < intervals; i++) {
    moving[i] = seconds[i] > 0
      && distance[i] >= minDistance[i]
      && distance[i] >= config.jitterDistanceM
      && speed[i] >= config.minMoveSpeedMs;
  }

  // 切成连续区间
  const runs: Run[] = [];
  let i = 0;
  while (i < intervals) {
    const mv = moving[i];
    let j = i;
    while (j < intervals && moving[j] === mv) j += 1;
    runs.push({ moving: mv, start: i, end: j });
    i = j;
  }

  // 移动段之间只隔着很短的静态段 → 并成一段行程
  const merged: Run[] = [];
  let k = 0;
  while (k < runs.length) {
    const r = runs[k];
    if (!r.moving) {
      merged.push(r);
      k += 1;
      continue;
    }
    let end = r.end;
    let j = k + 1;
    while (j + 1 < runs.length && !runs[j].moving && runs[j + 1].moving) {
      let gap = 0;
      for (let x = runs[j].start; x < runs[j].end; x++) gap += seconds[x];
      if (gap > config.mergeGapMs / 1000) break;
      end = runs[j + 1].end;
      j += 2;
    }
    merged.push({ moving: true, start: r.start, end });
    k = j > k + 1 ? j : k + 1;
  }

  for (const run of merged) {
    const start = run.start;
    const end = Math.min(run.end, n - 1);
    if (end <= start) continue;
    const durationMs = points[end].ts - points[start].ts;
    let dist = 0;
    for (let x = start; x < end; x++) dist += distance[x];
    if (run.moving) {
      if (durationMs >= config.minTripDurationMs && dist >= config.minTripDistanceM) {
        const durationSec = Math.max(durationMs / 1000, 1);
        const avg = dist / durationSec;
        const mode = avg < 2.2 ? 'walking' : avg < 5.5 ? 'cycling' : 'driving';
        trips.push({
          id: `trip_${date}_${points[start].ts}`,
          startTs: points[start].ts,
          endTs: points[end].ts,
          distanceM: dist,
          durationMs,
          mode,
          polyline: buildPolyline(points, start, end),
        });
      }
    } else if (durationMs >= config.minStayDurationMs) {
      const slice = points.slice(start, end + 1);
      const lat = slice.reduce((s, p) => s + p.lat, 0) / slice.length;
      const lon = slice.reduce((s, p) => s + p.lon, 0) / slice.length;
      const radius = Math.max(...slice.map((p) => distanceMeters(lat, lon, p.lat, p.lon)));
      stays.push({
        id: `stay_${date}_${slice[0].ts}`,
        arrivalTs: slice[0].ts,
        departureTs: slice[slice.length - 1].ts,
        lat,
        lon,
        radiusM: radius,
        address: '',
      });
    }
  }
  void rawSpeed;
  return { trips, stays };
}

/** 折线最多 200 个点，和安卓端 downsample 一致 */
function buildPolyline(points: RawPoint[], start: number, end: number, maxCount = 200): string {
  const count = end - start + 1;
  let picked: RawPoint[];
  if (count <= maxCount) {
    picked = points.slice(start, end + 1);
  } else {
    const step = (count - 1) / (maxCount - 1);
    picked = [];
    for (let i = 0; i < maxCount; i++) {
      const offset = Math.min(Math.max(Math.round(i * step), 0), count - 1);
      picked.push(points[start + offset]);
    }
  }
  return picked.map((p) => `${p.lat},${p.lon}`).join(';');
}

/**
 * 对一天的点做行程 / 停留识别。
 * date 是「本地日期键」（YYYY-MM-DD），用来拼 id，必须和客户端的 localDate 一致。
 */
export function detect(
  date: string,
  raw: RawPoint[],
  config: DetectConfig = DEFAULT_CONFIG,
): { trips: DetectedTrip[]; stays: DetectedStay[] } {
  const points = sanitize(raw, config);
  if (points.length < 2) return { trips: [], stays: [] };

  const trips: DetectedTrip[] = [];
  const stays: DetectedStay[] = [];
  for (const segment of splitByGap(points, config.maxGapMs)) {
    for (const piece of splitByImplausibleSpeed(segment, config)) {
      const cleaned = suppressStationaryDrift(despike(piece, config), config);
      if (cleaned.length < 2) continue;
      const r = detectSegment(cleaned, config, date);
      trips.push(...r.trips);
      stays.push(...r.stays);
    }
  }
  trips.sort((a, b) => a.startTs - b.startTs);
  stays.sort((a, b) => a.arrivalTs - b.arrivalTs);
  return { trips, stays };
}
