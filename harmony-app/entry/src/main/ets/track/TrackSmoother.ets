import { Point } from '../net/ApiModels';
import { GeoUtils } from './GeoUtils';

/**
 * 轨迹渲染前的清洗与平滑（纯函数）。
 *
 * 为什么不能对整条路径做最小二乘多项式拟合：
 * 那等于用一个 N 次曲线去近似一条会拐弯的路，拐角会被抹平、甚至画到河里去。
 * 真正该做的是「局部」平滑——这里用 Savitzky-Golay（窗口内最小二乘拟合二次曲线），
 * 它保留拐弯形态，只把逐点的定位抖动压下去。
 *
 * 四步流水线：
 * 1. 精度过滤：accuracy 太差的点直接丢
 * 2. 静止抖动抑制：没怎么移动的点不重复画（这是锯齿的主要来源）
 * 3. SG 局部最小二乘平滑
 * 4. Douglas-Peucker 抽稀：保形的前提下减少点数
 */
export class SmoothConfig {
  /** 精度阈值（米），超过就丢 */
  maxAccuracyM: number = 60;
  /** 相邻保留点之间的最小距离（米），小于此视为原地抖动 */
  minStepM: number = 6;
  /** 抽稀容差（米） */
  simplifyM: number = 4;
  /** SG 平滑窗口（奇数，>=3 才生效） */
  sgWindow: number = 5;
}

export class TrackSmoother {
  static render(points: Point[], cfg?: SmoothConfig): Point[] {
    const c: SmoothConfig = cfg === undefined ? new SmoothConfig() : cfg;
    const cleaned: Point[] = TrackSmoother.clean(points, c);
    const smoothed: Point[] = TrackSmoother.savgol(cleaned, c.sgWindow);
    return TrackSmoother.simplify(smoothed, c.simplifyM);
  }

  /** 精度过滤 + 静止抖动抑制 */
  static clean(points: Point[], cfg: SmoothConfig): Point[] {
    const out: Point[] = [];
    for (const p of points) {
      if (!GeoUtils.isCoordValid(p.lat, p.lon)) {
        continue;
      }
      if (p.accuracy > 0 && p.accuracy > cfg.maxAccuracyM) {
        continue;
      }
      if (out.length > 0) {
        const last: Point = out[out.length - 1];
        const d: number = GeoUtils.distanceMeters(last.lat, last.lon, p.lat, p.lon);
        // 原地抖动：位移小于阈值就跳过，但时间跨度大的（真的待了很久）保留一个
        if (d < cfg.minStepM && (p.ts - last.ts) < 5 * 60_000) {
          continue;
        }
      }
      out.push(p);
    }
    return out;
  }

  /**
   * Savitzky-Golay 平滑（窗口 5，二次多项式的最小二乘解）。
   * 系数 [-3, 12, 17, 12, -3] / 35 是 5 点二次拟合的标准解，端点保持原值。
   */
  static savgol(points: Point[], window: number): Point[] {
    if (points.length < 5 || window < 5) {
      return points.slice();
    }
    const out: Point[] = points.slice();
    for (let i = 2; i < points.length - 2; i++) {
      const lat: number = (-3 * points[i - 2].lat + 12 * points[i - 1].lat + 17 * points[i].lat +
        12 * points[i + 1].lat - 3 * points[i + 2].lat) / 35;
      const lon: number = (-3 * points[i - 2].lon + 12 * points[i - 1].lon + 17 * points[i].lon +
        12 * points[i + 1].lon - 3 * points[i + 2].lon) / 35;
      const p: Point = {
        id: points[i].id,
        ts: points[i].ts,
        lat: lat,
        lon: lon,
        accuracy: points[i].accuracy,
        speed: points[i].speed,
        bearing: points[i].bearing,
        provider: points[i].provider,
        steps: points[i].steps,
        moving: points[i].moving
      };
      out[i] = p;
    }
    return out;
  }

  /** Douglas-Peucker 抽稀（保形，起点终点必留） */
  static simplify(points: Point[], toleranceM: number): Point[] {
    if (points.length < 3 || toleranceM <= 0) {
      return points.slice();
    }
    const keep: boolean[] = new Array<boolean>(points.length).fill(false);
    keep[0] = true;
    keep[points.length - 1] = true;
    TrackSmoother.dp(points, 0, points.length - 1, toleranceM, keep);
    const out: Point[] = [];
    for (let i = 0; i < points.length; i++) {
      if (keep[i]) {
        out.push(points[i]);
      }
    }
    return out;
  }

  private static dp(points: Point[], start: number, end: number, tol: number, keep: boolean[]): void {
    if (end <= start + 1) {
      return;
    }
    let maxD: number = -1;
    let idx: number = -1;
    const a: Point = points[start];
    const b: Point = points[end];
    for (let i = start + 1; i < end; i++) {
      const d: number = TrackSmoother.distToSegment(points[i], a, b);
      if (d > maxD) {
        maxD = d;
        idx = i;
      }
    }
    if (maxD > tol && idx > 0) {
      keep[idx] = true;
      TrackSmoother.dp(points, start, idx, tol, keep);
      TrackSmoother.dp(points, idx, end, tol, keep);
    }
  }

  /** 点到线段的距离（米）：三角形高的近似；退化情形按 0 处理（点就在线上） */
  private static distToSegment(p: Point, a: Point, b: Point): number {
    const ab: number = GeoUtils.distanceMeters(a.lat, a.lon, b.lat, b.lon);
    if (ab < 0.5) {
      return GeoUtils.distanceMeters(p.lat, p.lon, a.lat, a.lon);
    }
    const ap: number = GeoUtils.distanceMeters(a.lat, a.lon, p.lat, p.lon);
    const bp: number = GeoUtils.distanceMeters(b.lat, b.lon, p.lat, p.lon);
    // 海伦公式求三角形高（= 点到直线距离）
    const s: number = (ab + ap + bp) / 2;
    const area2: number = s * (s - ab) * (s - ap) * (s - bp);
    if (area2 <= 0) {
      // 三点共线：垂距为 0，不能拿 ap/bp 顶替（那会把共线点全留下来）
      return 0;
    }
    return 2 * Math.sqrt(area2) / ab;
  }
}
