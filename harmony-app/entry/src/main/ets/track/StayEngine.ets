import { GeoUtils } from './GeoUtils';

/**
 * 停留 / 离开判定配置。
 *
 * **阈值一律来自服务端 `/api/config`**，这里的默认值只是「没拿到配置时的兜底」。
 * 迟滞（hysteresis）：进用 stayRadiusM、出用 leaveRadiusM，两个半径拉开，
 * GPS 在边界抖动时状态才不会来回跳。
 */
export class StayConfig {
  /** 超过这个精度的点直接不参与判定 */
  maxAccuracyM: number = 120;
  stayRadiusM: number = 120;
  leaveRadiusM: number = 200;
  minStayMs: number = 5 * 60_000;
  graceMs: number = 90_000;
  maxGapMs: number = 30 * 60_000;
  autoReportStayMs: number = 30 * 60_000;
  // 行为维度（2026-11-09 新增）
  minMoveSteps: number = 40;
  moveDistanceM: number = 150;
  idleMs: number = 3 * 60_000;
  moveSpeedMs: number = 1.0;
  moveStepsPerSample: number = 8;

  /** 服务端下发的值可能不合法，这里兜一层 */
  sanitized(): StayConfig {
    const c: StayConfig = new StayConfig();
    c.maxAccuracyM = StayConfig.clamp(this.maxAccuracyM, 30, 500);
    c.stayRadiusM = StayConfig.clamp(this.stayRadiusM, 50, 1000);
    c.leaveRadiusM = Math.max(this.leaveRadiusM, c.stayRadiusM + 30);
    c.minStayMs = StayConfig.clamp(this.minStayMs, 60_000, 60 * 60_000);
    c.graceMs = StayConfig.clamp(this.graceMs, 0, 15 * 60_000);
    c.maxGapMs = StayConfig.clamp(this.maxGapMs, 5 * 60_000, 6 * 60 * 60_000);
    c.autoReportStayMs = StayConfig.clamp(this.autoReportStayMs, 0, 24 * 60 * 60_000);
    c.minMoveSteps = StayConfig.clamp(this.minMoveSteps, 10, 500);
    c.moveDistanceM = StayConfig.clamp(this.moveDistanceM, 50, 2000);
    c.idleMs = StayConfig.clamp(this.idleMs, 60_000, 30 * 60_000);
    c.moveSpeedMs = StayConfig.clamp(this.moveSpeedMs, 0.3, 5);
    c.moveStepsPerSample = StayConfig.clamp(this.moveStepsPerSample, 2, 100);
    return c;
  }

  private static clamp(v: number, lo: number, hi: number): number {
    return Math.min(hi, Math.max(lo, v));
  }
}

/** 判定依据，出问题时能一眼看出这次靠什么成立 */
export enum StayReason {
  InsideStayRadius = 'inside_stay_radius',
  AccuracyTooLow = 'satellite_accuracy_too_low',
  MotionAndPath = 'motion_and_satellite_path',
  CoherentPath = 'coherent_satellite_path',
  GapReset = 'gap_reset',
  NotMoved = 'not_moved',
  StillMoving = 'still_moving'
}

export enum StayKind {
  Arrived = 'arrived',
  Departed = 'departed'
}

/** 判定产出的事件；到达和离开用同一个 key 配对成一段停留 */
export class StayEvent {
  kind: StayKind = StayKind.Arrived;
  key: string = '';
  lat: number = 0;
  lon: number = 0;
  /** 离开时 = 第一个落在离开半径外的点的时间 */
  at: number = 0;
  radiusM: number = 0;
  arrivedAt: number = 0;
  confirmedAt: number = 0;
  durationMs: number = 0;
  reason: StayReason = StayReason.InsideStayRadius;
}

/**
 * 在线「到达 / 离开」判定状态机（移植自 StayDepartureEngine.kt）。
 *
 * 到达必须同时满足四条：
 * 1. 移动过（累计步数 ≥ minMoveSteps 或离锚点 ≥ moveDistanceM）
 * 2. 现在静止（最近 idleMs 无运动信号）
 * 3. 半径内连续待够 minStayMs
 * 4. 半径与精度合格
 *
 * 报过一次到达就清掉 moved：不重新走动不会再报。
 *
 * 非线程安全，调用方自己保证串行。
 */
export class StayEngine {
  private cfg: StayConfig;
  private lastTs: number = 0;
  private lastLat: number = 0;
  private lastLon: number = 0;

  private candidateLat: number = 0;
  private candidateLon: number = 0;
  private candidateSince: number = 0;
  private candidateHits: number = 0;

  private stayKey: string = '';
  private stayLat: number = 0;
  private stayLon: number = 0;
  private stayArrivalAt: number = 0;

  private departAt: number = 0;

  private anchorLat: number = 0;
  private anchorLon: number = 0;
  private anchorSet: boolean = false;
  private stepsSinceAnchor: number = 0;
  private moved: boolean = false;
  private lastMoveAt: number = 0;

  lastRejectReason: StayReason | undefined = undefined;

  constructor(config?: StayConfig) {
    this.cfg = (config === undefined ? new StayConfig() : config).sanitized();
  }

  updateConfig(config: StayConfig): void {
    this.cfg = config.sanitized();
  }

  currentConfig(): StayConfig {
    return this.cfg;
  }

  insideStay(): boolean {
    return this.stayKey.length > 0;
  }

  /**
   * 喂一个点。
   * @param stepsDelta 距上一个采纳点的步数增量；-1 表示没有计步数据
   */
  onPoint(lat: number, lon: number, accuracy: number, speed: number, ts: number, stepsDelta: number = -1): StayEvent[] {
    this.lastRejectReason = undefined;
    const out: StayEvent[] = [];

    if (!GeoUtils.isCoordValid(lat, lon)) {
      return out;
    }
    if (accuracy > this.cfg.maxAccuracyM) {
      this.lastRejectReason = StayReason.AccuracyTooLow;
      return out;
    }
    if (ts <= 0) {
      return out;
    }

    // 第一个点：锚点与运动基准都从这里开始
    if (!this.anchorSet) {
      this.anchorLat = lat;
      this.anchorLon = lon;
      this.anchorSet = true;
      this.lastMoveAt = ts;
    }

    // 运动信号：步数为主，速度为辅
    const steps: number = Math.max(0, stepsDelta);
    if (steps > 0) {
      this.stepsSinceAnchor += steps;
    }
    const movingNow: boolean = steps >= this.cfg.moveStepsPerSample || speed >= this.cfg.moveSpeedMs;
    if (movingNow) {
      this.lastMoveAt = ts;
    }

    // 「移动过」：走够步数，或离锚点足够远
    if (!this.moved) {
      const fromAnchor: number = GeoUtils.distanceMeters(this.anchorLat, this.anchorLon, lat, lon);
      if (this.stepsSinceAnchor >= this.cfg.minMoveSteps || fromAnchor >= this.cfg.moveDistanceM) {
        this.moved = true;
      }
    }

    // 断档：只清候选，不清已确认的停留（否则关机一夜会被记成凌晨离开）
    if (this.lastTs > 0 && ts - this.lastTs > this.cfg.maxGapMs) {
      this.departAt = 0;
      this.candidateSince = 0;
      this.candidateHits = 0;
      this.lastRejectReason = StayReason.GapReset;
    }

    if (this.stayKey.length === 0) {
      // 还没确认停留：攒候选
      if (this.candidateSince === 0) {
        this.startCandidate(lat, lon, ts);
      } else {
        const d: number = GeoUtils.distanceMeters(this.candidateLat, this.candidateLon, lat, lon);
        if (d > this.cfg.stayRadiusM) {
          this.startCandidate(lat, lon, ts);
        } else {
          this.candidateHits += 1;
          this.candidateLat = this.candidateLat * 0.8 + lat * 0.2;
          this.candidateLon = this.candidateLon * 0.8 + lon * 0.2;
          if (ts - this.candidateSince >= this.cfg.minStayMs && this.candidateHits >= 3) {
            if (!this.moved) {
              this.lastRejectReason = StayReason.NotMoved;
            } else if (ts - this.lastMoveAt < this.cfg.idleMs) {
              this.lastRejectReason = StayReason.StillMoving;
            } else {
              this.stayKey = `stay_${this.candidateSince}`;
              this.stayLat = this.candidateLat;
              this.stayLon = this.candidateLon;
              this.stayArrivalAt = this.candidateSince;
              this.departAt = 0;

              const ev: StayEvent = new StayEvent();
              ev.kind = StayKind.Arrived;
              ev.key = this.stayKey;
              ev.lat = this.stayLat;
              ev.lon = this.stayLon;
              ev.at = this.stayArrivalAt;
              ev.radiusM = this.cfg.stayRadiusM;
              ev.reason = StayReason.InsideStayRadius;
              out.push(ev);

              // 报过一次就清掉：不重新走动不会再报
              this.moved = false;
              this.stepsSinceAnchor = 0;
              this.anchorLat = this.stayLat;
              this.anchorLon = this.stayLon;
            }
          }
        }
      }
    } else {
      // 已确认停留：看是不是要走
      const d: number = GeoUtils.distanceMeters(this.stayLat, this.stayLon, lat, lon);
      if (d <= this.cfg.stayRadiusM) {
        this.departAt = 0;
      } else if (d <= this.cfg.leaveRadiusM) {
        // 迟滞区内，什么都不做
      } else {
        if (this.departAt === 0) {
          this.departAt = ts;
          if (this.cfg.graceMs === 0) {
            out.push(this.confirmDeparture(ts, StayReason.MotionAndPath));
          }
        } else if (ts - this.departAt >= this.cfg.graceMs) {
          out.push(this.confirmDeparture(ts, StayReason.MotionAndPath));
        }
      }
    }

    this.lastTs = ts;
    this.lastLat = lat;
    this.lastLon = lon;
    return out;
  }

  private startCandidate(lat: number, lon: number, ts: number): void {
    this.candidateLat = lat;
    this.candidateLon = lon;
    this.candidateSince = ts;
    this.candidateHits = 1;
  }

  private confirmDeparture(ts: number, reason: StayReason): StayEvent {
    const ev: StayEvent = new StayEvent();
    ev.kind = StayKind.Departed;
    ev.key = this.stayKey;
    ev.lat = this.stayLat;
    ev.lon = this.stayLon;
    ev.at = this.departAt;
    ev.arrivedAt = this.stayArrivalAt;
    ev.confirmedAt = ts;
    ev.durationMs = Math.max(0, this.departAt - this.stayArrivalAt);
    ev.reason = reason;

    // 离开后重新起算：锚点留在原地，步数与位移从头累计
    this.anchorLat = this.stayLat;
    this.anchorLon = this.stayLon;
    this.stepsSinceAnchor = 0;
    this.moved = false;
    this.lastMoveAt = ts;

    this.stayKey = '';
    this.stayLat = 0;
    this.stayLon = 0;
    this.stayArrivalAt = 0;
    this.departAt = 0;
    this.candidateSince = 0;
    this.candidateHits = 0;
    return ev;
  }

  /** 服务重启 / 切账号时复位，避免跨会话攒出错误的停留 */
  reset(): void {
    this.lastTs = 0;
    this.lastLat = 0;
    this.lastLon = 0;
    this.candidateLat = 0;
    this.candidateLon = 0;
    this.candidateSince = 0;
    this.candidateHits = 0;
    this.stayKey = '';
    this.stayLat = 0;
    this.stayLon = 0;
    this.stayArrivalAt = 0;
    this.departAt = 0;
    this.anchorLat = 0;
    this.anchorLon = 0;
    this.anchorSet = false;
    this.stepsSinceAnchor = 0;
    this.moved = false;
    this.lastMoveAt = 0;
    this.lastRejectReason = undefined;
  }
}
