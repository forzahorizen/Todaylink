import { sensor } from '@kit.SensorServiceKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

/**
 * 计步（对应安卓端 StepCounter.kt）。
 *
 * 鸿蒙 `PEDOMETER` 给的是**累计步数**（重启前一直递增），所以这里做差得到增量。
 * 如果读数比上次还小（传感器重置/重启），当作重置处理，本次增量记 0。
 *
 * 用途：到达判定里「到底动没动」的主判据。没有计步权限的机型只能靠位移兜底，
 * 判定会变钝但不会误报——和安卓版的策略一致。
 */
export class StepCounter {
  private last: number = -1;
  private running: boolean = false;
  private handler: ((data: sensor.PedometerResponse) => void) | undefined = undefined;

  /** 当前是否有可用的步数数据（拿不到权限/传感器时为 false） */
  available: boolean = false;
  /** 设备上是否存在计步传感器 */
  present: boolean = false;

  start(onDelta: (delta: number) => void): void {
    if (this.running) {
      return;
    }

    // 先确认设备真的有计步传感器（有些平板/模拟器没有）
    try {
      const list: Array<sensor.Sensor> = sensor.getSensorListSync();
      let has: boolean = false;
      for (const s of list) {
        if (s.sensorId === sensor.SensorId.PEDOMETER) {
          has = true;
        }
      }
      this.present = has;
      if (!has) {
        return;
      }
    } catch (e) {
      this.present = false;
      return;
    }

    const cb = (data: sensor.PedometerResponse): void => {
      this.available = true;
      const steps: number = data.steps;
      if (this.last < 0 || steps < this.last) {
        this.last = steps;
        return;
      }
      const delta: number = steps - this.last;
      this.last = steps;
      if (delta > 0) {
        onDelta(delta);
      }
    };
    try {
      sensor.on(sensor.SensorId.PEDOMETER, cb, { interval: 1000000000 });
      this.handler = cb;
      this.running = true;
    } catch (e) {
      const err = e as BusinessError;
      hilog.error(0x0000, 'TodayLink', `[StepCounter] start failed: ${err.code} ${err.message}`);
      this.available = false;
    }
  }

  stop(): void {
    const cb = this.handler;
    if (cb !== undefined) {
      try {
        sensor.off(sensor.SensorId.PEDOMETER, cb);
      } catch (e) {
        // 忽略
      }
    }
    this.handler = undefined;
    this.running = false;
    this.last = -1;
  }
}
