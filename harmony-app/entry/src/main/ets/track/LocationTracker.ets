import { geoLocationManager } from '@kit.LocationKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

/** 一个定位点（内部用） */
export class TrackPoint {
  ts: number = 0;
  lat: number = 0;
  lon: number = 0;
  accuracy: number = 0;
  speed: number = 0;
  bearing: number = 0;
  provider: string = 'harmony';
  /** 定位来源：rtk / gnss / network / indoor / unknown */
  source: string = 'unknown';
}

/**
 * 定位封装（对应安卓端 LocationTracker.kt）。
 *
 * 三条精度要点，从安卓版继承：
 * 1. 只接受足够新鲜的点，避免把几小时前的 lastKnown 当当前位置
 * 2. 冷启动时主动要一次当前位置，不必干等
 * 3. 定位档位决定 interval 与场景
 */
export class LocationTracker {
  private request: geoLocationManager.ContinuousLocationRequest | undefined = undefined;
  private handler: ((loc: geoLocationManager.Location) => void) | undefined = undefined;

  /**
   * 取一次当前位置（高精度）。
   * 用于「我」的地图图钉：即使没在共享，也要能实时看到自己真实位置，
   * 而不是服务端那条几分钟前的旧点。
   */
  static async once(timeoutMs: number = 6000): Promise<TrackPoint | undefined> {
    try {
      const single: geoLocationManager.SingleLocationRequest = {
        locatingPriority: geoLocationManager.LocatingPriority.PRIORITY_ACCURACY,
        locatingTimeoutMs: timeoutMs
      };
      const cur = await geoLocationManager.getCurrentLocation(single);
      return LocationTracker.toPoint(cur);
    } catch (e) {
      const err = e as BusinessError;
      hilog.error(0x0000, 'TodayLink', `[LocationTracker] once failed: ${err.code} ${err.message}`);
      return undefined;
    }
  }
  /**
   * 取一次「尽量准」的当前位置。
   *
   * 只调一次 getCurrentLocation 的话，室内/刚亮屏时 GNSS 还是冷的，
   * 6 秒超时一到系统就把网络定位（常见 100 米级）交差。
   * 第一次请求本身会把 GNSS 唤醒，所以精度不达标时再要一次，两次取更优的那个。
   *
   * @param preferAccuracyM 可接受精度（米），达到就提前返回
   * @param timeoutMs 第二次请求的超时时间
   */
  static async onceBest(preferAccuracyM: number = 50,
    timeoutMs: number = 12000,
    hardMaxM: number = 60): Promise<TrackPoint | undefined> {
    const first: TrackPoint | undefined = await LocationTracker.once(6000);
    if (first !== undefined && first.accuracy > 0 && first.accuracy <= preferAccuracyM) {
      return first;
    }
    // 第一次不达标：GNSS 已被唤醒，再给足收敛时间要一次
    const second: TrackPoint | undefined = await LocationTracker.once(timeoutMs);
    let best: TrackPoint | undefined = first;
    if (best === undefined) {
      best = second;
    } else if (second !== undefined && second.accuracy > 0 && second.accuracy < best.accuracy) {
      best = second;
    }
    // 两次都不达标：宁可返回 undefined 让调用方保留旧点，
    // 也不要把一个 100 米级的网络点当成当前位置（室内最容易踩这个）
    if (best === undefined || best.accuracy <= 0 || best.accuracy > hardMaxM) {
      hilog.info(0x0000, 'TodayLink',
        `[LocationTracker] onceBest rejected: ${best === undefined ? 'none' : best.accuracy.toFixed(0) + 'm'}`);
      return undefined;
    }
    return best;
  }

  /** @param intervalSec 期望采样间隔（秒） */
  async start(intervalSec: number, onPoint: (p: TrackPoint) => void,
    skipInitialFix: boolean = false,
    scenario: geoLocationManager.UserActivityScenario =
      geoLocationManager.UserActivityScenario.NAVIGATION): Promise<void> {
    // 0) 先解绑可能残留的监听：重复 start 会叠加回调，
    //    一次定位被记成好几次「已采集」，之前就踩过这个坑
    this.stop();

    // 1) 先拿一次当前位置（冷启动别干等）
    //    但要“运行中切换间隔”时不能等这一次（最长 8s），否则切个开关要转 8 秒
    if (!skipInitialFix) {
    try {
      const single: geoLocationManager.SingleLocationRequest = {
        locatingPriority: geoLocationManager.LocatingPriority.PRIORITY_ACCURACY,
        locatingTimeoutMs: 8000
      };
      const cur = await geoLocationManager.getCurrentLocation(single);
      onPoint(LocationTracker.toPoint(cur));
    } catch (e) {
      const err = e as BusinessError;
      hilog.error(0x0000, 'TodayLink', `[LocationTracker] getCurrentLocation failed: ${err.code} ${err.message}`);
    }
    }

    // 2) 连续定位
    const req: geoLocationManager.ContinuousLocationRequest = {
      interval: intervalSec,
      locationScenario: scenario
    };
    const cb = (loc: geoLocationManager.Location): void => {
      onPoint(LocationTracker.toPoint(loc));
    };
    this.request = req;
    this.handler = cb;
    geoLocationManager.on('locationChange', req, cb);
  }

  stop(): void {
    const cb = this.handler;
    if (cb !== undefined) {
      try {
        // off('locationChange') 只接受回调，不接受 request
        geoLocationManager.off('locationChange', cb);
      } catch (e) {
        // 忽略
      }
    }
    this.request = undefined;
    this.handler = undefined;
  }

  /** 系统给的定位来源枚举 → 便于展示的短名 */
  private static sourceOf(t: geoLocationManager.LocationSourceType | undefined): string {
    if (t === geoLocationManager.LocationSourceType.RTK) {
      return 'rtk';
    }
    if (t === geoLocationManager.LocationSourceType.GNSS) {
      return 'gnss';
    }
    if (t === geoLocationManager.LocationSourceType.NETWORK) {
      return 'network';
    }
    if (t === geoLocationManager.LocationSourceType.INDOOR) {
      return 'indoor';
    }
    return 'unknown';
  }

  private static toPoint(loc: geoLocationManager.Location): TrackPoint {
    const p: TrackPoint = new TrackPoint();
    p.ts = loc.timeStamp > 0 ? loc.timeStamp : Date.now();
    p.lat = loc.latitude;
    p.lon = loc.longitude;
    p.accuracy = loc.accuracy;
    p.speed = loc.speed;
    p.bearing = loc.direction;
    p.provider = 'harmony';
    p.source = LocationTracker.sourceOf(loc.sourceType);
    return p;
  }
}
