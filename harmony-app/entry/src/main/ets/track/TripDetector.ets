import { GeoUtils } from './GeoUtils';

export class DetectConfig {
  /**
   * 行程取点的精度上限（米）：差于此值的点不参与识别，也不会进 polyline。
   * 与地图侧「当天路线」的取值保持一致（RouteGeom.HIST_MAX_ACCURACY_M）。
   */
  maxAccuracyM: number = 50;
  /**
   * 步行实测常在 1.0~1.4 m/s；0.9 会把「走走停停」拆成一堆短段，最后一段都不成行程。
   * 现在按「慢走 + 短距离」也能成立来配：0.7 m/s、70 m、90 秒。
   */
  minMoveSpeedMs: number = 0.7;
  minTripDistanceM: number = 70;
  minTripDurationMs: number = 90_000;
  minStayDurationMs: number = 8 * 60_000;
  maxGapMs: number = 15 * 60_000;
  jitterDistanceM: number = 5;
}

export interface DetectPoint {
  ts: number;
  lat: number;
  lon: number;
  accuracy: number;
}

export class DetectedTrip {
  id: string = '';
  startTs: number = 0;
  endTs: number = 0;
  startLat: number = 0;
  startLon: number = 0;
  endLat: number = 0;
  endLon: number = 0;
  distanceM: number = 0;
  durationMs: number = 0;
  avgSpeedMs: number = 0;
  maxSpeedMs: number = 0;
  /** walking / cycling / driving，按平均速度判定 */
  mode: string = '';
  pointCount: number = 0;
  polyline: string = '';
}

export class DetectedStay {
  id: string = '';
  arrivalTs: number = 0;
  departureTs: number = 0;
  lat: number = 0;
  lon: number = 0;
  radiusM: number = 0;
}

export class DetectResult {
  trips: DetectedTrip[] = [];
  stays: DetectedStay[] = [];
}

/**
 * 行程识别（移植自 TripDetector.kt，纯函数）。
 *
 * - 精度差的点先过滤
 * - 连续运动 ≥ 2 分钟且 ≥ 120 米 → 一段行程
 * - 连续静止 ≥ 8 分钟 → 一个停留点
 * - 点间隔 > 10 分钟视为断档，分段处理
 * - 交通方式按平均速度：< 2.2m/s 步行、< 5.5m/s 骑行、其余驾车
 */
export class TripDetector {
  static detect(date: string, raw: DetectPoint[], config?: DetectConfig): DetectResult {
    const cfg: DetectConfig = config === undefined ? new DetectConfig() : config;
    const points: DetectPoint[] = TripDetector.sanitize(raw, cfg);
    const result: DetectResult = new DetectResult();
    if (points.length < 2) {
      return result;
    }

    const segments: DetectPoint[][] = TripDetector.splitByGap(points, cfg.maxGapMs);
    for (const seg of segments) {
      if (seg.length < 2) {
        continue;
      }
      TripDetector.detectSegment(date, seg, cfg, result);
    }

    result.trips.sort((a: DetectedTrip, b: DetectedTrip): number => a.startTs - b.startTs);
    result.stays.sort((a: DetectedStay, b: DetectedStay): number => a.arrivalTs - b.arrivalTs);
    return result;
  }

  private static detectSegment(
    date: string,
    points: DetectPoint[],
    cfg: DetectConfig,
    result: DetectResult
  ): void {
    const n: number = points.length;
    const intervals: number = n - 1;
    const distance: number[] = new Array<number>(intervals).fill(0);
    const speed: number[] = new Array<number>(intervals).fill(0);
    const moving: boolean[] = new Array<boolean>(intervals).fill(false);

    for (let i = 0; i < intervals; i++) {
      const dt: number = points[i + 1].ts - points[i].ts;
      if (dt <= 0) {
        continue;
      }
      const d: number = GeoUtils.distanceMeters(
        points[i].lat, points[i].lon, points[i + 1].lat, points[i + 1].lon
      );
      distance[i] = d;
      speed[i] = d / (dt / 1000);
      // 常规判定：够快 + 挪得动
      let mv: boolean = speed[i] >= cfg.minMoveSpeedMs && d >= cfg.jitterDistanceM;
      // 长间隔补偿：app 被挂起/锁屏后，dt 可能好几分钟，
      // 这时 dt 一大瞬时速度就趋近 0，人会"被静止"，几百米直接丢。
      // 只要这一段位移够大，就按移动算，距离照常累计。
      if (!mv && dt >= 120_000 && d >= 100) {
        mv = true;
      }
      moving[i] = mv;
    }

    // 去掉单点抖动：孤立的 moving / stationary 归并到相邻状态
    const smoothed: boolean[] = moving.slice();
    for (let i = 1; i < intervals - 1; i++) {
      if (moving[i] !== moving[i - 1] && moving[i] !== moving[i + 1]) {
        // 长间隔的移动不许被平滑掉：宁可多记一段，也别把整段路吞了
        const longGap: boolean = (points[i + 1].ts - points[i].ts) >= 120_000 && distance[i] >= 100;
        if (!longGap) {
          smoothed[i] = moving[i - 1];
        }
      }
    }

    let i: number = 0;
    while (i < intervals) {
      const isMoving: boolean = smoothed[i];
      let j: number = i;
      while (j < intervals && smoothed[j] === isMoving) {
        j += 1;
      }

      const start: number = i;
      const end: number = Math.min(j, points.length - 1);
      if (end <= start) {
        i = j;
        continue;
      }

      const duration: number = points[end].ts - points[start].ts;
      let dist: number = 0;
      let maxSpeed: number = 0;
      for (let k = start; k < end; k++) {
        dist += distance[k];
        if (speed[k] > maxSpeed) {
          maxSpeed = speed[k];
        }
      }

      if (isMoving) {
        if (duration >= cfg.minTripDurationMs && dist >= cfg.minTripDistanceM) {
          result.trips.push(TripDetector.buildTrip(date, points, start, end, dist, duration, maxSpeed));
        }
      } else {
        if (duration >= cfg.minStayDurationMs) {
          result.stays.push(TripDetector.buildStay(date, points, start, end));
        }
      }

      i = j;
    }
  }

  private static buildTrip(
    date: string,
    points: DetectPoint[],
    start: number,
    end: number,
    distanceM: number,
    durationMs: number,
    maxSpeedMs: number
  ): DetectedTrip {
    const durationSec: number = Math.max(1, durationMs / 1000);
    const avg: number = distanceM / durationSec;
    let mode: string = 'driving';
    if (avg < 2.2) {
      mode = 'walking';
    } else if (avg < 5.5) {
      mode = 'cycling';
    }
    const first: DetectPoint = points[start];
    const last: DetectPoint = points[end];

    const t: DetectedTrip = new DetectedTrip();
    t.id = `trip_${date}_${first.ts}`;
    t.startTs = first.ts;
    t.endTs = last.ts;
    t.startLat = first.lat;
    t.startLon = first.lon;
    t.endLat = last.lat;
    t.endLon = last.lon;
    t.distanceM = distanceM;
    t.durationMs = durationMs;
    t.avgSpeedMs = avg;
    t.maxSpeedMs = maxSpeedMs;
    t.mode = mode;
    t.pointCount = end - start + 1;
    t.polyline = TripDetector.polyline(points, start, end, 200);
    return t;
  }

  private static buildStay(date: string, points: DetectPoint[], start: number, end: number): DetectedStay {
    let latSum: number = 0;
    let lonSum: number = 0;
    const count: number = end - start + 1;
    for (let i = start; i <= end; i++) {
      latSum += points[i].lat;
      lonSum += points[i].lon;
    }
    const lat: number = latSum / count;
    const lon: number = lonSum / count;
    let radius: number = 0;
    for (let i = start; i <= end; i++) {
      const r: number = GeoUtils.distanceMeters(lat, lon, points[i].lat, points[i].lon);
      if (r > radius) {
        radius = r;
      }
    }

    const s: DetectedStay = new DetectedStay();
    s.id = `stay_${date}_${points[start].ts}`;
    s.arrivalTs = points[start].ts;
    s.departureTs = points[end].ts;
    s.lat = lat;
    s.lon = lon;
    s.radiusM = radius;
    return s;
  }

  private static sanitize(raw: DetectPoint[], cfg: DetectConfig): DetectPoint[] {
    const sorted: DetectPoint[] = raw.slice().sort((a: DetectPoint, b: DetectPoint): number => a.ts - b.ts);
    const out: DetectPoint[] = [];
    for (const p of sorted) {
      if (!GeoUtils.isCoordValid(p.lat, p.lon)) {
        continue;
      }
      if (p.accuracy > 0 && p.accuracy > cfg.maxAccuracyM) {
        continue;
      }
      if (out.length > 0) {
        const last: DetectPoint = out[out.length - 1];
        if (p.ts - last.ts < 3000) {
          const d: number = GeoUtils.distanceMeters(last.lat, last.lon, p.lat, p.lon);
          if (d < 3) {
            continue;
          }
        }
      }
      out.push(p);
    }
    return out;
  }

  private static splitByGap(points: DetectPoint[], maxGapMs: number): DetectPoint[][] {
    const segments: DetectPoint[][] = [];
    let current: DetectPoint[] = [];
    for (const p of points) {
      if (current.length > 0 && p.ts - current[current.length - 1].ts > maxGapMs) {
        segments.push(current);
        current = [];
      }
      current.push(p);
    }
    if (current.length > 0) {
      segments.push(current);
    }
    return segments;
  }

  private static polyline(points: DetectPoint[], start: number, end: number, maxCount: number): string {
    const count: number = end - start + 1;
    const parts: string[] = [];
    if (count <= maxCount) {
      for (let i = start; i <= end; i++) {
        parts.push(`${points[i].lat},${points[i].lon}`);
      }
      return parts.join(';');
    }
    const step: number = (count - 1) / (maxCount - 1);
    for (let k = 0; k < maxCount; k++) {
      const offset: number = Math.min(count - 1, Math.max(0, Math.round(k * step)));
      const p: DetectPoint = points[start + offset];
      parts.push(`${p.lat},${p.lon}`);
    }
    return parts.join(';');
  }
}
