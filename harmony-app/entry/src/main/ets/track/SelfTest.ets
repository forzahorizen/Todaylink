import { StayEngine, StayConfig, StayEvent, StayKind, StayReason } from './StayEngine';
import { TripDetector, DetectPoint, DetectResult } from './TripDetector';
import { GeoUtils, Gps } from './GeoUtils';
import { TrackSmoother, SmoothConfig } from './TrackSmoother';
import { Point } from '../net/ApiModels';

export class SelfTestResult {
  total: number = 0;
  passed: number = 0;
  failures: string[] = [];

  summary(): string {
    return `SELFTEST ${this.passed}/${this.total}` + (this.failures.length > 0 ? ` FAIL: ${this.failures.join(' | ')}` : ' PASS');
  }
}

const BASE_LAT: number = 26.57;
const BASE_LON: number = 101.72;
/** 纬度 1 度约 111320 米，用它把「米」换算成坐标偏移 */
const M_PER_DEG: number = 111320;

function latOffset(meters: number): number {
  return meters / M_PER_DEG;
}

/**
 * 停留判定引擎的自检。
 *
 * 对应安卓端 StayDepartureEngineTest 的 10 条用例，用纯函数跑，
 * 不依赖设备，也不依赖网络。App 启动时跑一遍，结果进 hilog。
 */
export class SelfTest {
  private static r: SelfTestResult = new SelfTestResult();

  private static check(name: string, cond: boolean): void {
    SelfTest.r.total += 1;
    if (cond) {
      SelfTest.r.passed += 1;
    } else {
      SelfTest.r.failures.push(name);
    }
  }

  private static countKind(events: StayEvent[], kind: StayKind): number {
    let n: number = 0;
    for (const e of events) {
      if (e.kind === kind) {
        n += 1;
      }
    }
    return n;
  }

  static run(): SelfTestResult {
    SelfTest.r = new SelfTestResult();
    SelfTest.caseStillNoArrive();
    SelfTest.caseMoveThenStop();
    SelfTest.caseAlwaysMoving();
    SelfTest.caseNotIdleEnough();
    SelfTest.caseDepartureGrace();
    SelfTest.caseDriftBack();
    SelfTest.caseAccuracyGate();
    SelfTest.caseGapReset();
    SelfTest.caseNoRepeatArrive();
    SelfTest.caseConfigSanitize();
    SelfTest.caseTripDetectorStay();
    SelfTest.caseTripDetectorTrip();
    SelfTest.caseTripDetectorGap();
    SelfTest.caseTripDetectorLongGapWalk();
    SelfTest.caseGcjOffset();
    SelfTest.caseGcjRoundTrip();
    SelfTest.caseSmoothClean();
    SelfTest.caseSmoothAccuracy();
    SelfTest.caseSmoothSimplify();
    return SelfTest.r;
  }

  // ---------------- 坐标系 ----------------

  /** WGS-84 → GCJ-02 的偏移应在几百米量级（攀枝花实测约 500m） */
  private static caseGcjOffset(): void {
    const g: Gps = GeoUtils.wgs84ToGcj02(26.5706, 101.7256);
    const d: number = GeoUtils.distanceMeters(26.5706, 101.7256, g.lat, g.lon);
    SelfTest.check('GCJ-02 偏移量合理', d > 100 && d < 1000);
  }

  /** 往返转换误差应小于 2 米 */
  private static caseGcjRoundTrip(): void {
    const g: Gps = GeoUtils.wgs84ToGcj02(26.5706, 101.7256);
    const back: Gps = GeoUtils.gcj02ToWgs84(g.lat, g.lon);
    const d: number = GeoUtils.distanceMeters(26.5706, 101.7256, back.lat, back.lon);
    SelfTest.check('GCJ-02 往返误差 < 2m', d < 2);
  }

  // ---------------- 轨迹清洗 ----------------

  private static mkPoint(ts: number, lat: number, lon: number, acc: number): Point {
    const p: Point = {
      id: `${ts}_${lat}`,
      ts: ts,
      lat: lat,
      lon: lon,
      accuracy: acc,
      speed: 0,
      bearing: 0,
      provider: 'selftest',
      steps: 0,
      moving: false
    };
    return p;
  }

  /** 原地抖动（±2m 以内）应被压成一两个点，而不是画出一个毛球 */
  private static caseSmoothClean(): void {
    const pts: Point[] = [];
    for (let i = 0; i < 20; i++) {
      // 抖动幅度 ±2m：相邻两点最多差 4m，小于 minStepM(6m)，应全部被抑制
      const jitter: number = ((i % 5) - 2) * 1;
      pts.push(SelfTest.mkPoint(1000 + i * 20000, BASE_LAT + latOffset(jitter), BASE_LON, 20));
    }
    const cleaned: Point[] = TrackSmoother.clean(pts, new SmoothConfig());
    SelfTest.check('轨迹清洗去抖动', cleaned.length <= 2);
  }

  /** 精度差的点要丢掉 */
  private static caseSmoothAccuracy(): void {
    const pts: Point[] = [
      SelfTest.mkPoint(1000, BASE_LAT, BASE_LON, 200),
      SelfTest.mkPoint(40000, BASE_LAT + latOffset(100), BASE_LON, 10)
    ];
    const cleaned: Point[] = TrackSmoother.clean(pts, new SmoothConfig());
    SelfTest.check('轨迹精度过滤', cleaned.length === 1);
  }

  /** 一条直线上 20 个共线点，抽稀后应只剩首尾，且端点不变 */
  private static caseSmoothSimplify(): void {
    const pts: Point[] = [];
    for (let i = 0; i < 20; i++) {
      pts.push(SelfTest.mkPoint(1000 + i * 30000, BASE_LAT + latOffset(i * 30), BASE_LON, 10));
    }
    const out: Point[] = TrackSmoother.simplify(pts, 4);
    const ok: boolean = out.length <= 3 &&
      out[0].ts === pts[0].ts &&
      out[out.length - 1].ts === pts[pts.length - 1].ts;
    SelfTest.check('轨迹抽稀保形', ok);
  }

  // ---------------- TripDetector ----------------

  private static pointAt(ts: number, metersNorth: number): DetectPoint {
    const p: DetectPoint = { ts: ts, lat: BASE_LAT + latOffset(metersNorth), lon: BASE_LON, accuracy: 10 };
    return p;
  }

  /** 连续静止 10 分钟 → 一个停留点 */
  private static caseTripDetectorStay(): void {
    const pts: DetectPoint[] = [];
    for (let i = 0; i < 11; i++) {
      pts.push(SelfTest.pointAt(1000 + i * 60000, 0));
    }
    const r: DetectResult = TripDetector.detect('2026-11-10', pts);
    SelfTest.check('TripDetector 识别停留', r.stays.length === 1 && r.trips.length === 0);
  }

  /** 连续移动 3 分钟 500 米 → 一段行程，按速度判定为骑行 */
  private static caseTripDetectorTrip(): void {
    const pts: DetectPoint[] = [];
    for (let i = 0; i <= 6; i++) {
      pts.push(SelfTest.pointAt(1000 + i * 30000, i * (500 / 6)));
    }
    const r: DetectResult = TripDetector.detect('2026-11-10', pts);
    const ok: boolean = r.trips.length === 1 && r.trips[0].mode === 'cycling' && r.stays.length === 0;
    SelfTest.check('TripDetector 识别行程', ok);
  }

  /** 中间断档 20 分钟 → 分成两段，各成一个行程 */
  private static caseTripDetectorGap(): void {
    const pts: DetectPoint[] = [];
    let ts: number = 1000;
    for (let i = 0; i <= 6; i++) {
      pts.push(SelfTest.pointAt(ts, i * 70));
      ts += 30000;
    }
    ts += 20 * 60000; // 断档
    for (let i = 0; i <= 6; i++) {
      pts.push(SelfTest.pointAt(ts, 600 + i * 70));
      ts += 30000;
    }
    const r: DetectResult = TripDetector.detect('2026-11-10', pts);
    SelfTest.check('TripDetector 断档分段', r.trips.length === 2);
  }

  /**
   * 长间隔步行：app 被挂起后 6 分钟才来一个点，位移 400 米。
   * 老逻辑按瞬时速度算（400/360 ≈ 1.1 m/s < 1.2）会判成静止，距离直接丢；
   * 新逻辑用位移兜底，必须识别成一段行程。
   */
  private static caseTripDetectorLongGapWalk(): void {
    const pts: DetectPoint[] = [];
    pts.push(SelfTest.pointAt(1000, 0));
    pts.push(SelfTest.pointAt(1000 + 60000, 60));
    pts.push(SelfTest.pointAt(1000 + 120000, 120));
    // 挂起 6 分钟后恢复，期间走了 400 米
    pts.push(SelfTest.pointAt(1000 + 480000, 520));
    pts.push(SelfTest.pointAt(1000 + 540000, 580));
    const r: DetectResult = TripDetector.detect('2026-11-10', pts);
    let dist: number = 0;
    for (const t of r.trips) {
      dist += t.distanceM;
    }
    SelfTest.check('TripDetector 长间隔步行不丢距离', r.trips.length >= 1 && dist >= 500);
  }
  /** 1. 原地不动，坐 10 分钟也不该报到达 */
  private static caseStillNoArrive(): void {
    const eng = new StayEngine(new StayConfig());
    let arrivals: number = 0;
    for (let i = 0; i < 20; i++) {
      const ev: StayEvent[] = eng.onPoint(BASE_LAT, BASE_LON, 10, 0, 1000 + i * 30000, 0);
      arrivals += SelfTest.countKind(ev, StayKind.Arrived);
    }
    SelfTest.check('原地不动不报到达', arrivals === 0);
  }

  /** 2. 先走一段（够步数），再静止够久 → 报一次到达 */
  private static caseMoveThenStop(): void {
    const eng = new StayEngine(new StayConfig());
    let t: number = 1000;
    let arrivals: number = 0;
    // 移动：每 30s 一点，步数 10，位置前进 40 米
    for (let i = 0; i < 5; i++) {
      eng.onPoint(BASE_LAT + latOffset(40 * i), BASE_LON, 10, 2.5, t, 10);
      t += 30000;
    }
    // 静止：位置固定在终点，步数 0
    const stopLat: number = BASE_LAT + latOffset(200);
    for (let i = 0; i < 15; i++) {
      const ev: StayEvent[] = eng.onPoint(stopLat, BASE_LON, 10, 0, t, 0);
      arrivals += SelfTest.countKind(ev, StayKind.Arrived);
      t += 60000;
    }
    SelfTest.check('走一段再停会报到达', arrivals === 1);
  }

  /** 3. 一直走，不停 → 不报到达 */
  private static caseAlwaysMoving(): void {
    const eng = new StayEngine(new StayConfig());
    let t: number = 1000;
    let arrivals: number = 0;
    for (let i = 0; i < 20; i++) {
      const ev: StayEvent[] = eng.onPoint(BASE_LAT + latOffset(60 * i), BASE_LON, 10, 2.0, t, 12);
      arrivals += SelfTest.countKind(ev, StayKind.Arrived);
      t += 30000;
    }
    SelfTest.check('一直在走不报到达', arrivals === 0);
  }

  /** 4. 停了，但不够 idle 时间 → 先不报 */
  private static caseNotIdleEnough(): void {
    const eng = new StayEngine(new StayConfig());
    let t: number = 1000;
    for (let i = 0; i < 5; i++) {
      eng.onPoint(BASE_LAT + latOffset(40 * i), BASE_LON, 10, 2.5, t, 10);
      t += 30000;
    }
    // 只静止 2 分钟（idleMs = 3 分钟）
    const stopLat: number = BASE_LAT + latOffset(200);
    let arrivals: number = 0;
    for (let i = 0; i < 2; i++) {
      const ev: StayEvent[] = eng.onPoint(stopLat, BASE_LON, 10, 0, t, 0);
      arrivals += SelfTest.countKind(ev, StayKind.Arrived);
      t += 60000;
    }
    SelfTest.check('静止不满 idle 不报', arrivals === 0);
  }

  /** 5. 出了离开半径，宽限期到了才落锤 */
  private static caseDepartureGrace(): void {
    const eng = SelfTest.arriveAt();
    // 停留中心在 base+200m，这里要到 base+700m 才离中心 500m，稳稳超出 leaveRadius(200)
    const farLat: number = BASE_LAT + latOffset(700);
    let t: number = 1000 + 1_200_000;
    // 第一个出圈点：只记 departAt
    let ev: StayEvent[] = eng.onPoint(farLat, BASE_LON, 10, 3, t, 20);
    SelfTest.check('刚出圈不立刻判离开', SelfTest.countKind(ev, StayKind.Departed) === 0);
    // 60 秒后仍在宽限期内
    ev = eng.onPoint(farLat, BASE_LON, 10, 3, t + 60000, 20);
    SelfTest.check('宽限期内不判离开', SelfTest.countKind(ev, StayKind.Departed) === 0);
    // 120 秒后超过 90s 宽限
    ev = eng.onPoint(farLat, BASE_LON, 10, 3, t + 120000, 20);
    SelfTest.check('宽限期过后判离开', SelfTest.countKind(ev, StayKind.Departed) === 1);
  }

  /** 6. 飘出停留半径但没出离开半径 → 不算离开 */
  private static caseDriftBack(): void {
    const eng = SelfTest.arriveAt();
    // 距停留中心（base+200m）约 150m：在 stayRadius(120) 外、leaveRadius(200) 内，正是迟滞区
    const driftLat: number = BASE_LAT + latOffset(350);
    const t: number = 1000 + 1_200_000;
    let ev: StayEvent[] = eng.onPoint(driftLat, BASE_LON, 10, 0.5, t, 0);
    SelfTest.check('迟滞区内不判离开', SelfTest.countKind(ev, StayKind.Departed) === 0);
    ev = eng.onPoint(BASE_LAT + latOffset(200), BASE_LON, 10, 0, t + 60000, 0);
    SelfTest.check('飘回来仍在停留中', eng.insideStay());
  }

  /** 7. 精度不合格的点直接丢弃 */
  private static caseAccuracyGate(): void {
    const eng = new StayEngine(new StayConfig());
    eng.onPoint(BASE_LAT, BASE_LON, 10, 0, 1000, 0);
    const ev: StayEvent[] = eng.onPoint(BASE_LAT, BASE_LON, 200, 0, 31000, 0);
    SelfTest.check('精度不合格被丢弃', ev.length === 0 && eng.lastRejectReason === StayReason.AccuracyTooLow);
  }

  /** 8. 断档 → 清候选，记 GapReset */
  private static caseGapReset(): void {
    const eng = new StayEngine(new StayConfig());
    eng.onPoint(BASE_LAT, BASE_LON, 10, 0, 1000, 0);
    const ev: StayEvent[] = eng.onPoint(BASE_LAT, BASE_LON, 10, 0, 1000 + 31 * 60000, 0);
    SelfTest.check('断档触发 GapReset', ev.length === 0 && eng.lastRejectReason === StayReason.GapReset);
  }

  /** 9. 报过一次到达后，继续原地待着不重复报 */
  private static caseNoRepeatArrive(): void {
    const eng = SelfTest.arriveAt();
    let t: number = 1000 + 1_200_000;
    let extra: number = 0;
    const stopLat: number = BASE_LAT + latOffset(200);
    for (let i = 0; i < 20; i++) {
      const ev: StayEvent[] = eng.onPoint(stopLat, BASE_LON, 10, 0, t, 0);
      extra += SelfTest.countKind(ev, StayKind.Arrived);
      t += 60000;
    }
    SelfTest.check('报过之后不重报', extra === 0);
  }

  /** 10. 服务端下发非法配置时收敛到合理区间 */
  private static caseConfigSanitize(): void {
    const c: StayConfig = new StayConfig();
    c.stayRadiusM = 300;
    c.leaveRadiusM = 100; // 比进入半径还小，非法
    c.graceMs = -5000;
    c.idleMs = 10;
    const s: StayConfig = c.sanitized();
    SelfTest.check('配置收敛', s.leaveRadiusM >= s.stayRadiusM + 30 && s.graceMs >= 0 && s.idleMs >= 60000);
  }

  /** 造一段「已经确认到达」的场景，供离开相关用例复用 */
  private static arriveAt(): StayEngine {
    const eng = new StayEngine(new StayConfig());
    let t: number = 1000;
    for (let i = 0; i < 5; i++) {
      eng.onPoint(BASE_LAT + latOffset(40 * i), BASE_LON, 10, 2.5, t, 10);
      t += 30000;
    }
    const stopLat: number = BASE_LAT + latOffset(200);
    for (let i = 0; i < 15; i++) {
      eng.onPoint(stopLat, BASE_LON, 10, 0, t, 0);
      t += 60000;
    }
    return eng;
  }
}
