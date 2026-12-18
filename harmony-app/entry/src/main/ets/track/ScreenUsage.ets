import { commonEventManager, power } from '@kit.BasicServicesKit';
import { preferences } from '@kit.ArkData';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

/**
 * 亮屏时长 / 解锁次数统计。
 *
 * 鸿蒙不给第三方「分应用使用时长」（健康使用设备的数据不开放），
 * 但「亮屏多久、解锁几次」可以用系统公共事件自己算：
 *   usual.event.SCREEN_ON / SCREEN_OFF / SCREEN_UNLOCKED
 *
 * 数值按天累计并落盘，跨天清零；重启接着累加。
 */
export class ScreenUsage {
  private static readonly KEY: string = 'screenUsage';
  /** 数据版本：2 起改用「主动查询亮屏状态」的算法，旧数据不可信，升级时清零一次 */
  private static readonly VER: number = 2;
  private static readonly EVENTS: string[] = [
    commonEventManager.Support.COMMON_EVENT_SCREEN_ON,
    commonEventManager.Support.COMMON_EVENT_SCREEN_OFF,
    commonEventManager.Support.COMMON_EVENT_SCREEN_UNLOCKED
  ];

  private subscriber: commonEventManager.CommonEventSubscriber | undefined = undefined;
  private ctx: common.UIAbilityContext | undefined = undefined;
  /** 本次亮屏开始时间，0 表示当前灭屏 */
  private screenOnAt: number = 0;
  /** 当天已累计的亮屏毫秒 */
  private accMs: number = 0;
  private unlocks: number = 0;
  private day: string = '';
  /** 定时落盘：把正在进行的亮屏段折算进去，减少进程被杀时的丢失 */
  private timer: number = -1;

  private static today(): string {
    const d = new Date();
    const m: string = String(d.getMonth() + 1).padStart(2, '0');
    const day: string = String(d.getDate()).padStart(2, '0');
    return `${d.getFullYear()}-${m}-${day}`;
  }

  async start(ctx: common.UIAbilityContext): Promise<void> {
    if (this.subscriber !== undefined) {
      return;
    }
    this.ctx = ctx;
    await this.restore();
    // 启动时如果屏幕是亮的，从此刻开始计
    try {
      const on: boolean = await power.isScreenOn();
      this.screenOnAt = on ? Date.now() : 0;
    } catch (e) {
      this.screenOnAt = 0;
    }

    const info: commonEventManager.CommonEventSubscribeInfo = { events: ScreenUsage.EVENTS };
    try {
      this.subscriber = await commonEventManager.createSubscriber(info);
      commonEventManager.subscribe(this.subscriber, (err, data) => {
        if (err !== undefined) {
          return;
        }
        this.onEvent(data.event);
      });
      hilog.info(0x0000, 'TodayLink', 'screen usage tracking started');
      if (this.timer >= 0) {
        clearInterval(this.timer);
      }
      this.timer = setInterval((): void => {
        this.flushNow();
      }, 5 * 60_000);
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', 'screen usage subscribe failed');
    }
  }

  /**
   * 结算当前亮屏段并落盘。
   *
   * 关键：不能只靠 SCREEN_ON/OFF 事件累加 —— 系统公共事件偶尔会漏投递
   * （进程刚起、事件被限流、跨天），一旦漏掉 SCREEN_OFF，`screenOnAt` 就会
   * 一直挂着，把整夜的时间都算成亮屏，表现就是「早上 10 点就看到 10 小时」。
   * 所以这里主动问一次 power.isScreenOn()，以实际状态为准。
   */
  async flushNow(): Promise<void> {
    this.rollover();
    const now: number = Date.now();
    let on: boolean = false;
    try {
      on = await power.isScreenOn();
    } catch (e) {
      on = this.screenOnAt > 0;
    }
    if (on) {
      if (this.screenOnAt === 0) {
        // 之前误判为灭屏：从现在开始计，不补历史
        this.screenOnAt = now;
      } else {
        this.accMs += now - this.screenOnAt;
        this.screenOnAt = now;
      }
    } else {
      // 实际是灭屏：丢弃这段（大概率是漏了 SCREEN_OFF）
      this.screenOnAt = 0;
    }
    this.clampToElapsed();
    await this.persist();
  }

  /** 累计值不能超过「今天已经过去的时间」——超过说明计时出错了 */
  private clampToElapsed(): void {
    const d: Date = new Date();
    const midnight: number = new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
    const elapsed: number = Date.now() - midnight;
    if (this.accMs > elapsed) {
      this.accMs = elapsed;
    }
    if (this.accMs < 0) {
      this.accMs = 0;
    }
  }

  stop(): void {
    if (this.timer >= 0) {
      clearInterval(this.timer);
      this.timer = -1;
    }
    const sub = this.subscriber;
    if (sub !== undefined) {
      try {
        commonEventManager.unsubscribe(sub);
      } catch (e) {
        // 忽略
      }
    }
    this.subscriber = undefined;
    this.rollover();
    this.persist();
    this.screenOnAt = 0;
  }

  private onEvent(event: string): void {
    this.rollover();
    const now: number = Date.now();
    if (event === commonEventManager.Support.COMMON_EVENT_SCREEN_ON) {
      if (this.screenOnAt === 0) {
        this.screenOnAt = now;
      }
    } else if (event === commonEventManager.Support.COMMON_EVENT_SCREEN_OFF) {
      if (this.screenOnAt > 0) {
        this.accMs += now - this.screenOnAt;
        this.screenOnAt = 0;
      }
      this.clampToElapsed();
      this.persist();
    } else if (event === commonEventManager.Support.COMMON_EVENT_SCREEN_UNLOCKED) {
      this.unlocks += 1;
      this.persist();
    }
  }

  /** 当前总亮屏毫秒（含正在进行的这段，且不超过今天已过去的时间） */
  screenOnMs(): number {
    this.rollover();
    let total: number = this.accMs;
    if (this.screenOnAt > 0) {
      total += Date.now() - this.screenOnAt;
    }
    const d: Date = new Date();
    const midnight: number = new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
    const elapsed: number = Date.now() - midnight;
    return Math.max(0, Math.min(total, elapsed));
  }

  unlockCount(): number {
    this.rollover();
    return this.unlocks;
  }

  /** 跨天清零 */
  private rollover(): void {
    const today: string = ScreenUsage.today();
    if (this.day === '') {
      this.day = today;
      return;
    }
    if (this.day !== today) {
      this.day = today;
      this.accMs = 0;
      this.unlocks = 0;
      this.screenOnAt = this.screenOnAt > 0 ? Date.now() : 0;
    }
  }

  private async restore(): Promise<void> {
    const ctx = this.ctx;
    if (ctx === undefined) {
      return;
    }
    try {
      const store = await preferences.getPreferences(ctx, 'todaylink');
      const raw = await store.get(ScreenUsage.KEY, '') as string;
      if (raw.length === 0) {
        this.day = ScreenUsage.today();
        return;
      }
      const v = JSON.parse(raw) as Record<string, number | string>;
      const ver: number = Number(v.ver === undefined ? 1 : v.ver);
      const day: string = String(v.day === undefined ? '' : v.day);
      if (ver !== ScreenUsage.VER) {
        // 老版本把漏投的 SCREEN_OFF 算成了整夜亮屏，累计值不可信：清零重新开始
        hilog.info(0x0000, 'TodayLink', 'screen usage: legacy data reset');
        this.day = ScreenUsage.today();
        this.accMs = 0;
        this.unlocks = 0;
        this.persist();
        return;
      }
      if (day !== ScreenUsage.today()) {
        this.day = ScreenUsage.today();
        return;
      }
      this.day = day;
      this.accMs = Number(v.accMs === undefined ? 0 : v.accMs);
      this.unlocks = Number(v.unlocks === undefined ? 0 : v.unlocks);
    } catch (e) {
      this.day = ScreenUsage.today();
    }
  }

  private async persist(): Promise<void> {
    const ctx = this.ctx;
    if (ctx === undefined) {
      return;
    }
    try {
      const store = await preferences.getPreferences(ctx, 'todaylink');
      const payload: string = JSON.stringify({
        ver: ScreenUsage.VER,
        day: this.day,
        accMs: this.accMs,
        unlocks: this.unlocks
      });
      await store.put(ScreenUsage.KEY, payload);
      await store.flush();
    } catch (e) {
      // 忽略
    }
  }
}
