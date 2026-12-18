import { Api } from '../net/Api';
import { UploadPoint, UploadTrip, UploadStay, UploadResp } from '../net/ApiModels';
import { TrackPoint } from './LocationTracker';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { TripDetector, DetectPoint, DetectResult, DetectedTrip, DetectedStay } from './TripDetector';

const BATCH_SIZE: number = 20;
const FLUSH_MS: number = 60_000;
const MAX_QUEUE: number = 200;
const MAX_HISTORY: number = 3000;

/**
 * 批量上传（对应安卓端 Uploader.kt）。
 *
 * 策略：**采到一个点就发一次**（add 里直接触发 flush）；
 * 定时器只作兜底（60 秒），防止某次失败后队列里积压太久没机会重发。
 *
 * **失败也清空队列**——这是安卓版的刻意设计（宁可丢点，也不让失败批次
 * 无限堆积拖垮内存）。要改成重试必须先确认服务端幂等没问题。
 */
export class Uploader {
  private queue: UploadPoint[] = [];
  /** 今天的全部点，用来在本地跑 TripDetector */
  private history: DetectPoint[] = [];
  private sentTripIds: Set<string> = new Set<string>();
  private sentStayIds: Set<string> = new Set<string>();
  private timer: number = -1;
  /** 上传中标志：定时器/积压/手动按钮三条路径都会触发 flush，必须互斥 */
  private flushing: boolean = false;
  /** 历史点有变化（新点 / 补历史 / 跨天清空）时置 true，让「没有新点也能补识别」的 flush 知道要跑 */
  private detectDirty: boolean = true;
  /** 429 冷却截止时间 */
  private cooldownUntil: number = 0;

  accepted: number = 0;
  failed: number = 0;
  /** 上报的行程/停留条数，用于界面显示 */
  tripsSent: number = 0;
  staysSent: number = 0;

  onChanged: () => void = (): void => {};
  onLog: (line: string) => void = (line: string): void => {};

  start(): void {
    if (this.timer >= 0) {
      return;
    }
    this.timer = setInterval((): void => {
      this.flush();
    }, FLUSH_MS);
  }

  /** 上传点的稳定 id：ts + 坐标，重复上传会被服务端 IGNORE 掉 */
  private static pointId(p: TrackPoint): string {
    return `${p.ts}_${p.lat.toFixed(6)}_${p.lon.toFixed(6)}`;
  }

  stop(): void {
    if (this.timer >= 0) {
      clearInterval(this.timer);
      this.timer = -1;
    }
  }

  add(p: TrackPoint): void {
    const u: UploadPoint = {
      // 稳定 id：同一时刻同一坐标永远是同一条，服务端 INSERT OR IGNORE 才生效
      id: Uploader.pointId(p),
      ts: p.ts,
      lat: p.lat,
      lon: p.lon,
      accuracy: p.accuracy,
      speed: p.speed,
      bearing: p.bearing,
      provider: p.provider,
      steps: 0,
      moving: p.speed > 1.0
    };
    this.queue.push(u);
    if (this.queue.length > MAX_QUEUE) {
      this.queue.splice(0, this.queue.length - MAX_QUEUE);
    }

    const dp: DetectPoint = { ts: p.ts, lat: p.lat, lon: p.lon, accuracy: p.accuracy };
    this.history.push(dp);
    if (this.history.length > MAX_HISTORY) {
      this.history.splice(0, this.history.length - MAX_HISTORY);
    }
    this.detectDirty = true;

    // 采集即上传：不再等批量
    this.onChanged();
    this.flush();
  }

  /**
   * 用今天的既有定位点初始化识别历史。
   *
   * history 只存在内存里，进程一重启就清空 —— 于是重启之后的第一段路
   * 因为「前面没有点」而成不了行程，表现就是「这两天线少了很多」。
   * 启动时从服务端把今天的点拉回来补上。
   */
  seedHistory(points: DetectPoint[]): void {
    if (points.length === 0) {
      return;
    }
    const seen: Set<number> = new Set<number>();
    for (const p of this.history) {
      seen.add(p.ts);
    }
    for (const p of points) {
      if (!seen.has(p.ts)) {
        this.history.push(p);
      }
    }
    this.history.sort((a: DetectPoint, b: DetectPoint): number => a.ts - b.ts);
    if (this.history.length > MAX_HISTORY) {
      this.history.splice(0, this.history.length - MAX_HISTORY);
    }
    this.detectDirty = true;
    hilog.info(0x0000, 'TodayLink', `history seeded: ${this.history.length} points`);
  }

  /** 跨天时清掉用于行程识别的历史点，避免拿昨天的点算今天的行程 */
  clearHistory(): void {
    this.history = [];
    this.sentTripIds.clear();
    this.sentStayIds.clear();
    this.detectDirty = true;
  }

  /** 退出登录 / 换账号时清空全部本机队列与计数，避免把上一个账号的数据带过去 */
  resetAll(): void {
    this.queue = [];
    this.history = [];
    this.sentTripIds.clear();
    this.sentStayIds.clear();
    this.cooldownUntil = 0;
    this.accepted = 0;
    this.failed = 0;
    this.tripsSent = 0;
    this.staysSent = 0;
    this.detectDirty = true;
  }

  pendingCount(): number {
    return this.queue.length;
  }

  async flush(): Promise<void> {
    if (Date.now() < this.cooldownUntil) {
      return;
    }
    // 互斥：上一次还没发完就跳过——上一轮结束后会自己把剩下的队列排空
    if (this.flushing) {
      return;
    }
    // 没点可发、历史也没变：什么都不用做（避免定时器每分钟白跑一次 TripDetector）
    if (this.queue.length === 0 && !this.detectDirty) {
      return;
    }
    this.flushing = true;
    try {
      // 一次最多发 50 个；队列里还有就继续发，直到排空。
      // 队列为空但历史变了（补历史 / 跨天后 / 上一轮只发了点）时也要跑一次：
      // 只上报新识别出来的行程与停留（batch 为空也允许）。
      let guard: number = 0;
      while (guard < 8) {
        const before: number = this.queue.length;
        await this.flushInternal();
        guard += 1;
        if (before === 0 || this.queue.length === 0 || this.queue.length === before) {
          break;
        }
      }
    } finally {
      this.flushing = false;
    }
  }

  private async flushInternal(): Promise<void> {
    // 先本地识别行程/停留，只上报还没上报过的（服务端按 id 幂等）
    const date: string = Uploader.localDate();
    const det: DetectResult = TripDetector.detect(date, this.history);
    hilog.info(0x0000, 'TodayLink',
      `trip detect: points=${this.history.length} trips=${det.trips.length} stays=${det.stays.length}`);
    const newTrips: DetectedTrip[] = [];
    for (const t of det.trips) {
      if (!this.sentTripIds.has(t.id)) {
        newTrips.push(t);
      }
    }
    const newStays: DetectedStay[] = [];
    for (const s of det.stays) {
      if (!this.sentStayIds.has(s.id)) {
        newStays.push(s);
      }
    }

    if (this.queue.length === 0 && newTrips.length === 0 && newStays.length === 0) {
      this.detectDirty = false;
      return;
    }
    // 这一轮把「截至当前」的历史识别完了；发送失败时在 catch 里会重新标脏
    this.detectDirty = false;

    const batch: UploadPoint[] = this.queue.slice(0, 50);
    const tripRows: UploadTrip[] = [];
    for (const t of newTrips) {
      const row: UploadTrip = {
        id: t.id, startTs: t.startTs, endTs: t.endTs,
        distanceM: t.distanceM, durationMs: t.durationMs, mode: t.mode, polyline: t.polyline
      };
      tripRows.push(row);
    }
    const stayRows: UploadStay[] = [];
    for (const s of newStays) {
      const row: UploadStay = {
        id: s.id, arrivalTs: s.arrivalTs, departureTs: s.departureTs,
        lat: s.lat, lon: s.lon, radiusM: s.radiusM, address: ''
      };
      stayRows.push(row);
    }

    try {
      hilog.info(0x0000, 'TodayLink',
        `upload trips=${tripRows.length} stays=${stayRows.length} points=${batch.length}`);
      const r: UploadResp = await Api.uploadPoints(batch, tripRows, stayRows);
      const n: number = r.accepted;
      // dropped = 服务端判为跳飞（位移速度 > 70 m/s）的点。只展示，不重传：
      // 重传的还是同一个点，仍然会被判掉
      const dropped: number = r.dropped !== undefined ? r.dropped : 0;
      hilog.info(0x0000, 'TodayLink', `upload ok accepted=${n} dropped=${dropped}`);
      this.accepted += n;
      this.queue.splice(0, batch.length);
      for (const t of newTrips) {
        this.sentTripIds.add(t.id);
      }
      for (const s of newStays) {
        this.sentStayIds.add(s.id);
      }
      this.tripsSent += newTrips.length;
      if (newTrips.length > 0 || newStays.length > 0) {
        // 刚写进服务端：报告页的 30 秒缓存必须作废，否则还是显示旧的 0 段
        Api.invalidateTrips();
      }
      this.staysSent += newStays.length;
      let msg: string = `↑ 上传 ${batch.length} 点，服务端接受 ${n}`;
      if (dropped > 0) {
        msg += `（判跳飞 ${dropped}）`;
      }
      if (newTrips.length > 0 || newStays.length > 0) {
        msg += `（行程 ${newTrips.length} / 停留 ${newStays.length}）`;
      }
      this.onLog(msg);
    } catch (e) {
      const msg: string = (e as Error).message;
      // 这两类不是「数据有问题」，而是「这台设备没资格上传」：
      // 丢掉就等于永久丢点，必须保留队列等权限恢复
      const keepQueue: boolean = msg.indexOf('NOT_PRIMARY') >= 0 ||
        msg.indexOf('DEVICE_APPROVAL_REQUIRED') >= 0 ||
        msg.indexOf('SESSION_REVOKED') >= 0;
      this.failed += 1;
      if (msg.indexOf('NOT_PRIMARY') >= 0 && batch.length > 0) {
        // 非主设备：改走展示定位通道，只报最新一点
        const last = batch[batch.length - 1];
        try {
          await Api.displayLocation(last.lat, last.lon, last.ts, last.accuracy);
          this.onLog('↪ 非主设备，已改用展示定位');
        } catch (e2) {
          this.onLog(`✗ 展示定位失败：${(e2 as Error).message}`);
        }
        this.queue.splice(0, batch.length);
      } else if (msg.indexOf('RATE_LIMITED') >= 0) {
        // 429：保留队列，按 Retry-After 退避
        const sec: number = parseInt(msg.split(':')[1], 10);
        this.cooldownUntil = Date.now() + (isNaN(sec) ? 60 : sec) * 1000;
        this.onLog(`⏸ 上传被限流，${isNaN(sec) ? 60 : sec} 秒后重试`);
      } else if (!keepQueue) {
        // 与安卓一致：其余失败清掉这批，不无限重试
        this.queue.splice(0, batch.length);
      }
      if (newTrips.length > 0 || newStays.length > 0) {
        // 行程/停留没有成功送出：下次 flush 要重新识别再试
        this.detectDirty = true;
      }
      this.onLog(keepQueue && msg.indexOf('NOT_PRIMARY') < 0 ? `⏸ 无权上传，已保留 ${batch.length} 点待恢复` : '');
    }
    this.onChanged();
  }

  private static localDate(): string {
    const d = new Date();
    const m: string = String(d.getMonth() + 1).padStart(2, '0');
    const day: string = String(d.getDate()).padStart(2, '0');
    return `${d.getFullYear()}-${m}-${day}`;
  }
}
