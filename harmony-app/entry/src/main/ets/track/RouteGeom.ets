import { GeoUtils, Gps } from './GeoUtils';
import { Stay, Trip } from '../net/ApiModels';

/**
 * 轨迹几何：把服务端存的 polyline 解析成坐标串，并累计包围盒。
 *
 * 之前这段逻辑散落在 RouteMap / MapPage / StaticMap 三处，
 * 各自都写了一遍「split(';') → split(',') → 转 GCJ」，改一处漏两处。
 */
export interface RouteBounds {
  swLat: number;
  swLon: number;
  neLat: number;
  neLon: number;
  /** 是否累计到过有效点 */
  valid: boolean;
}

/** 带时间戳的轨迹点：彩虹渐变要按「一天中的时刻」取色，光有坐标不够 */
export interface RoutePoint {
  ts: number;
  lat: number;
  lon: number;
}

/** 当天可画的路径：若干条互不相连的连续段 + 用于分配彩虹色的总点数 */
export interface DayLine {
  runs: RoutePoint[][];
  total: number;
}

export class RouteGeom {
  /**
   * 「当天路线」兜底轨迹取点的精度上限（米）：精度差于此值的点不参与连线。
   *
   * 内嵌小地图（RouteMap）和全屏路线（MapPage）共用这一份，
   * 以前两处各写一个 100，改一处必然漏另一处。
   */
  static readonly HIST_MAX_ACCURACY_M: number = 50;

  /**
   * 三点滑动平均：只用于画线，不改原始数据。
   * GPS 单点漂移造成的锯齿能明显缓解，端点保持原样。
   */
  static smoothPoints(pts: Gps[]): Gps[] {
    if (pts.length < 3) {
      return pts;
    }
    const out: Gps[] = [];
    out.push(pts[0]);
    for (let i = 1; i < pts.length - 1; i++) {
      const a: Gps = pts[i - 1];
      const b: Gps = pts[i];
      const c: Gps = pts[i + 1];
      out.push(new Gps((a.lat + b.lat + c.lat) / 3, (a.lon + b.lon + c.lon) / 3));
    }
    out.push(pts[pts.length - 1]);
    return out;
  }

  static emptyBounds(): RouteBounds {
    const b: RouteBounds = { swLat: 90, swLon: 180, neLat: -90, neLon: -180, valid: false };
    return b;
  }

  /** 把一个点并进包围盒 */
  static extend(b: RouteBounds, lat: number, lon: number): void {
    b.swLat = Math.min(b.swLat, lat);
    b.swLon = Math.min(b.swLon, lon);
    b.neLat = Math.max(b.neLat, lat);
    b.neLon = Math.max(b.neLon, lon);
    b.valid = true;
  }

  /** 解析单段 polyline（格式 "lat,lon;lat,lon"），返回 GCJ-02 坐标 */
  static parsePolyline(polyline: string, bounds: RouteBounds): Gps[] {
    const out: Gps[] = [];
    if (polyline.length === 0) {
      return out;
    }
    for (const pair of polyline.split(';')) {
      const seg: string[] = pair.split(',');
      if (seg.length !== 2) {
        continue;
      }
      const lat: number = Number.parseFloat(seg[0]);
      const lon: number = Number.parseFloat(seg[1]);
      if (!Number.isFinite(lat) || !Number.isFinite(lon)) {
        continue;
      }
      // 注意：包围盒必须用转换后的 GCJ 坐标，否则镜头会偏出去几百米
      const g: Gps = GeoUtils.wgs84ToGcj02(lat, lon);
      RouteGeom.extend(bounds, g.lat, g.lon);
      out.push(g);
    }
    return out;
  }

  /** 收集当天所有行程的折线段（每段单独一条，不在行程之间连线） */
  static tripSegments(trips: Trip[], bounds: RouteBounds): Gps[][] {
    const segs: Gps[][] = [];
    for (const t of trips) {
      const pts: Gps[] = RouteGeom.parsePolyline(t.polyline, bounds);
      if (pts.length >= 2) {
        // 原始点只用来算 bounds，画线用平滑后的，避免 GPS 单点漂移画成锯齿
        segs.push(RouteGeom.smoothPoints(pts));
      }
    }
    return segs;
  }

  /** 停留点按到达时间排序（地图编号要用） */
  static sortedStays(stays: Stay[]): Stay[] {
    const out: Stay[] = stays.slice();
    out.sort((a: Stay, b: Stay): number => a.arrivalTs - b.arrivalTs);
    return out;
  }

  /**
   * 当天路线合成一条线之后的彩虹渐变：t=0（最早的点）蓝 → t=1（最晚的点）红。
   *
   * 以前每段一条折线、各用一个颜色，同一条路走两趟时后画的会把先画的盖掉，
   * 看起来像「前面那段没了」。现在全天连成一条线，颜色沿路径连续变化，
   * 既看得出先后，也不存在谁盖谁。
   */
  static rainbowColor(t: number): number {
    const k: number = t < 0 ? 0 : (t > 1 ? 1 : t);
    // 色相 215°（蓝）→ 0°（红）；饱和度/亮度固定，浅色端才不会在浅色地图上糊掉
    const hue: number = 215 - 215 * k;
    const s: number = 0.78;
    const l: number = 0.5;
    const c: number = (1 - Math.abs(2 * l - 1)) * s;
    const hp: number = hue / 60;
    const x: number = c * (1 - Math.abs(hp % 2 - 1));
    let r1: number = 0;
    let g1: number = 0;
    let b1: number = 0;
    if (hp < 1) {
      r1 = c;
      g1 = x;
    } else if (hp < 2) {
      r1 = x;
      g1 = c;
    } else if (hp < 3) {
      g1 = c;
      b1 = x;
    } else if (hp < 4) {
      g1 = x;
      b1 = c;
    } else if (hp < 5) {
      r1 = x;
      b1 = c;
    } else {
      r1 = c;
      b1 = x;
    }
    const m: number = l - c / 2;
    const r: number = Math.round((r1 + m) * 255);
    const g: number = Math.round((g1 + m) * 255);
    const b: number = Math.round((b1 + m) * 255);
    // 用加法拼 32 位 ARGB：位运算会把 0xFF000000 变成负数
    return 0xFF000000 + r * 65536 + g * 256 + b;
  }

  /** 把当天各段按时间顺序接成一条点串，相邻重复点去掉（段与段之间直接用直线接上） */
  static joinSegments(segs: Gps[][]): Gps[] {
    const out: Gps[] = [];
    for (const seg of segs) {
      for (const p of seg) {
        if (out.length > 0) {
          const last: Gps = out[out.length - 1];
          if (last.lat === p.lat && last.lon === p.lon) {
            continue;
          }
        }
        out.push(p);
      }
    }
    return out;
  }

  /** 断档阈值：相邻两点间隔超过它就断开，避免定位空窗期间在地图上拉一条假直线 */
  static readonly RUN_MAX_GAP_MS: number = 15 * 60_000;

  /**
   * 相邻两点算出来的速度上限（米/秒）：超过它说明是定位漂移/瞬移，该处同样断开。
   * 30 m/s ≈ 108 km/h，高于正常骑行/驾车速度，不会误伤真实轨迹；
   * 不设这条的话，一个跳出去几百米的漂移点就会在地图上横穿一条根本没走过的直线。
   */
  static readonly RUN_MAX_SPEED_MPS: number = 30;

  /** 一段轨迹的最短长度（米）：短于此值的碎片是原地漂移，不画 */
  static readonly MIN_RUN_M: number = 40;

  /**
   * 相邻两点的距离上限（米）：超过它就说明中间一段时间没有采样点，
   * 连起来只是把两点「编」成一条直线。这种地方直接断开、让路径留空，
   * 比画一条根本没走过的斜线更接近事实。
   *
   * 取值依据：实测正常行走/骑行的采样密度是 20~30 m 一个点，
   * 250 m 相当于连续七八个采样点丢失——那一段本来就「不知道走了哪」。
   */
  static readonly RUN_MAX_STEP_M: number = 250;

  /** 停留区间向外扩的余量（毫秒）：刚到/刚走的瞬间定位还会飘几下 */
  static readonly STAY_PAD_MS: number = 60_000;

  /**
   * 剔除落在停留区间内的点。
   *
   * 人停着的时候 GPS 仍在漂，50 m 精度的点能在几十米内来回跳，
   * 连起来就是一团来回折返的乱线——那里本来就没有「路」。
   */
  static stripStays(pts: RoutePoint[], stays: Stay[]): RoutePoint[] {
    if (stays.length === 0) {
      return pts;
    }
    const out: RoutePoint[] = [];
    for (const p of pts) {
      let inside: boolean = false;
      for (const s of stays) {
        if (p.ts >= s.arrivalTs - RouteGeom.STAY_PAD_MS &&
          p.ts <= s.departureTs + RouteGeom.STAY_PAD_MS) {
          inside = true;
          break;
        }
      }
      if (!inside) {
        out.push(p);
      }
    }
    return out;
  }

  /** 一段轨迹的总长度（米） */
  static runLengthM(pts: RoutePoint[]): number {
    let m: number = 0;
    for (let i = 1; i < pts.length; i++) {
      m += GeoUtils.distanceMeters(pts[i - 1].lat, pts[i - 1].lon, pts[i].lat, pts[i].lon);
    }
    return m;
  }

  /**
   * 三点加权滑动平均（1/4、1/2、1/4），只用于画线，时间戳保持不变。
   * 抑制 GPS 左右摆动，线才不会在同一条路上「编织」成两三条。
   */
  static smoothRun(pts: RoutePoint[]): RoutePoint[] {
    if (pts.length < 3) {
      return pts;
    }
    const out: RoutePoint[] = [];
    out.push(pts[0]);
    for (let i = 1; i < pts.length - 1; i++) {
      const a: RoutePoint = pts[i - 1];
      const b: RoutePoint = pts[i];
      const c: RoutePoint = pts[i + 1];
      const p: RoutePoint = {
        ts: b.ts,
        lat: a.lat * 0.25 + b.lat * 0.5 + c.lat * 0.25,
        lon: a.lon * 0.25 + b.lon * 0.5 + c.lon * 0.25
      };
      out.push(p);
    }
    out.push(pts[pts.length - 1]);
    return out;
  }

  /**
   * 按时间断档、以及定位瞬移（速度异常）切成若干连续段。
   * 段与段之间不连线：没有数据的那截就空着，不补假直线。
   */
  static splitRuns(pts: RoutePoint[], maxGapMs: number): RoutePoint[][] {
    const runs: RoutePoint[][] = [];
    let cur: RoutePoint[] = [];
    for (const p of pts) {
      if (cur.length > 0) {
        const last: RoutePoint = cur[cur.length - 1];
        const dt: number = p.ts - last.ts;
        const dm: number = GeoUtils.distanceMeters(last.lat, last.lon, p.lat, p.lon);
        // dt <= 0：同一时刻多个点或时间倒退，先后无从判断，同样断开
        const jump: boolean = dt <= 0 || dm > RouteGeom.RUN_MAX_SPEED_MPS * (dt / 1000);
        // 两点相距太远：中间根本没有采样，连起来就是一条编造的直线
        const sparse: boolean = dm > RouteGeom.RUN_MAX_STEP_M;
        if (dt > maxGapMs || jump || sparse) {
          runs.push(cur);
          cur = [];
        }
      }
      cur.push(p);
    }
    if (cur.length > 1) {
      runs.push(cur);
    }
    return runs;
  }

  /**
   * 由当天原始定位点构造「可画的路径」：
   * 剔除停留漂移 → 按断档/瞬移切段 → 丢掉过短碎片 → 画线前平滑。
   *
   * 内嵌小地图和全屏页都走这里，避免两处各判一套、改一处漏一处。
   */
  static dayLine(pts: RoutePoint[], stays: Stay[]): DayLine {
    const kept: RoutePoint[] = RouteGeom.stripStays(pts, stays);
    const runs: RoutePoint[][] = RouteGeom.splitRuns(kept, RouteGeom.RUN_MAX_GAP_MS);
    const out: RoutePoint[][] = [];
    let total: number = 0;
    for (const run of runs) {
      if (run.length < 2 || RouteGeom.runLengthM(run) < RouteGeom.MIN_RUN_M) {
        continue;
      }
      const sm: RoutePoint[] = RouteGeom.smoothRun(run);
      out.push(sm);
      total += sm.length;
    }
    const res: DayLine = { runs: out, total: total };
    return res;
  }

  /** 把 src 的范围并进 dst（dst 无效时直接取 src 的对角点） */
  static merge(dst: RouteBounds, src: RouteBounds): void {
    if (!src.valid) {
      return;
    }
    RouteGeom.extend(dst, src.swLat, src.swLon);
    RouteGeom.extend(dst, src.neLat, src.neLon);
  }

  /** 在包围盒基础上外扩一点，别让标记贴边 */
  static padded(b: RouteBounds, pad: number): RouteBounds {
    const out: RouteBounds = {
      swLat: b.swLat - pad,
      swLon: b.swLon - pad,
      neLat: b.neLat + pad,
      neLon: b.neLon + pad,
      valid: b.valid
    };
    return out;
  }
}
