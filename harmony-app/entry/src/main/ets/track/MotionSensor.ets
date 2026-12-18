import { sensor } from '@kit.SensorServiceKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

/**
 * 运动感知：用加速度计判断「手机是不是被拿起来/晃动了」。
 *
 * 用途：自适应采样。长时间静止时把定位间隔拉长到 10 分钟，
 * 但用户一拿起手机（加速度变化超过阈值）就要立刻恢复常规间隔，
 * 否则会出现「人在路上、位置还停在原地」的错觉。
 *
 * 注意：
 * - 优先用 SIGNIFICANT_MOTION：硬件中断，静止时几乎不耗电
 * - 没有该传感器的机型退回加速度计（需要 ACCELEROMETER 权限）
 * - 回调做了节流，最多 2 秒一次，避免高频触发切间隔
 */
export class MotionSensor {
  private handler: ((data: sensor.AccelerometerResponse) => void) | undefined = undefined;
  private sigHandler: (() => void) | undefined = undefined;
  private sigCallback: (() => void) | undefined = undefined;
  private running: boolean = false;
  private lastNotifyAt: number = 0;
  /** 静止时的重力模长基线，用来算偏离 */
  private baseline: number = 9.8;
  private baselineReady: boolean = false;

  present: boolean = false;
  /** 用的是硬件级 significant motion，而不是加速度计 */
  usingSignificant: boolean = false;
  /** 加速度计采样周期（毫秒），夜间可放宽到 1000 省电 */
  private sampleMs: number = 300;

  /**
   * @param threshold 判定为「在动」的加速度偏离（m/s²）。
   *
   * 默认 0.9：这台机器没有硬件级 SIGNIFICANT_MOTION（日志里
   * `significant=false`），只能靠加速度计回退。1.2 对「手机在口袋/包里
   * 慢走」偏钝 —— 检测不到就一直按静止档 5 分钟才采一次点，
   * 表现就是人在走、地图上的人不动。0.9 能覆盖慢走，2 秒节流也挡住了误触发。
   */
  start(onMotion: () => void, threshold: number = 0.9): void {
    if (this.running) {
      return;
    }
    let hasAccel: boolean = false;
    let hasSignificant: boolean = false;
    try {
      const list: Array<sensor.Sensor> = sensor.getSensorListSync();
      for (const s of list) {
        if (s.sensorId === sensor.SensorId.ACCELEROMETER) {
          hasAccel = true;
        }
        if (s.sensorId === sensor.SensorId.SIGNIFICANT_MOTION) {
          hasSignificant = true;
        }
      }
    } catch (e) {
      this.present = false;
      return;
    }

    // 优先硬件级「显著运动」：只在真的走动/拿起时触发，静止期几乎零功耗
    if (hasSignificant) {
      const sigCb = (): void => {
        if (Date.now() - this.lastNotifyAt < 2000) {
          return;
        }
        this.lastNotifyAt = Date.now();
        hilog.info(0x0000, 'TodayLink', 'significant motion trigger');
        onMotion();
        // 这是一次性中断：触发后重新订阅
        this.resubscribeSignificant(onMotion);
      };
      try {
        sensor.on(sensor.SensorId.SIGNIFICANT_MOTION, sigCb);
        this.sigHandler = sigCb;
        this.sigCallback = onMotion;
        this.usingSignificant = true;
        this.present = true;
        this.running = true;
        hilog.info(0x0000, 'TodayLink', 'motion sensor: significant motion');
        return;
      } catch (e) {
        hilog.error(0x0000, 'TodayLink', 'significant motion failed, fallback to accel');
      }
    }

    if (!hasAccel) {
      this.present = false;
      hilog.info(0x0000, 'TodayLink', 'motion sensor: none available');
      return;
    }
    this.present = true;
    hilog.info(0x0000, 'TodayLink', 'motion sensor: accel fallback (significant=%{public}s)',
      `${hasSignificant}`);

    const cb = (data: sensor.AccelerometerResponse): void => {
      const mag: number = Math.sqrt(
        data.x * data.x + data.y * data.y + data.z * data.z);
      if (!this.baselineReady) {
        this.baseline = mag;
        this.baselineReady = true;
        return;
      }
      // 基线缓慢跟随，避免长期漂移后一直误判
      this.baseline = this.baseline * 0.98 + mag * 0.02;
      const deviation: number = Math.abs(mag - this.baseline);
      if (deviation < threshold) {
        return;
      }
      const now: number = Date.now();
      if (now - this.lastNotifyAt < 2000) {
        return;
      }
      this.lastNotifyAt = now;
      hilog.info(0x0000, 'TodayLink', 'motion sensor trigger dev=%{public}s thr=%{public}s',
        deviation.toFixed(2), `${threshold}`);
      onMotion();
    };

    try {
      // 300ms 一次足够判断「拿起来了」，比 5Hz 省电
      sensor.on(sensor.SensorId.ACCELEROMETER, cb, { interval: this.sampleMs * 1_000_000 });
      this.handler = cb;
      this.running = true;
    } catch (e) {
      const err = e as BusinessError;
      hilog.error(0x0000, 'TodayLink', `[MotionSensor] start failed: ${err.code} ${err.message}`);
      this.present = false;
    }
  }

  /**
   * 调整加速度计采样周期（毫秒）。
   * 夜间/长期静止时放宽到 1000ms，只为「拿起手机」这一件事，没必要高频。
   */
  setIntervalMs(ms: number): void {
    if (ms === this.sampleMs) {
      return;
    }
    this.sampleMs = ms;
    if (!this.running || this.usingSignificant || this.handler === undefined) {
      return;
    }
    const cb = this.handler;
    try {
      sensor.off(sensor.SensorId.ACCELEROMETER, cb);
      sensor.on(sensor.SensorId.ACCELEROMETER, cb, { interval: ms * 1_000_000 });
      hilog.info(0x0000, 'TodayLink', 'motion sample -> %{public}s ms', `${ms}`);
    } catch (e) {
      // 忽略
    }
  }

  /** significant motion 是一次性中断，触发后要重新订阅 */
  private resubscribeSignificant(onMotion: () => void): void {
    const old = this.sigHandler;
    if (old !== undefined) {
      try {
        sensor.off(sensor.SensorId.SIGNIFICANT_MOTION, old);
      } catch (e) {
        // 忽略
      }
    }
    const cb = (): void => {
      if (Date.now() - this.lastNotifyAt < 2000) {
        return;
      }
      this.lastNotifyAt = Date.now();
      hilog.info(0x0000, 'TodayLink', 'significant motion trigger');
      onMotion();
      this.resubscribeSignificant(onMotion);
    };
    try {
      sensor.on(sensor.SensorId.SIGNIFICANT_MOTION, cb);
      this.sigHandler = cb;
    } catch (e) {
      // 忽略
    }
  }

  stop(): void {
    const sig = this.sigHandler;
    if (sig !== undefined) {
      try {
        sensor.off(sensor.SensorId.SIGNIFICANT_MOTION, sig);
      } catch (e) {
        // 忽略
      }
    }
    this.sigHandler = undefined;
    this.sigCallback = undefined;
    this.usingSignificant = false;
    const cb = this.handler;
    if (cb !== undefined) {
      try {
        sensor.off(sensor.SensorId.ACCELEROMETER, cb);
      } catch (e) {
        // 忽略
      }
    }
    this.handler = undefined;
    this.running = false;
    this.baselineReady = false;
    this.lastNotifyAt = 0;
  }
}
