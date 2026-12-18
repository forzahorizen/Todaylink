import { backgroundTaskManager } from '@kit.BackgroundTasksKit';
import { common, wantAgent } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

/**
 * 长时任务（Continuous Task）。
 *
 * 鸿蒙里这是「后台还能持续跑」的唯一正路：申请后系统会挂一条常驻通知，
 * 进程在这段时间内不会被按后台优先级回收。
 *
 * 安卓版那套「前台服务 + START_STICKY + 3 分钟精确闹钟」在鸿蒙没有对应物，
 * 这里只保留最核心的一层：长时任务。闹钟级的兜底（HeartbeatReceiver）
 * 需要单独设计，见 docs/03 风险 1。
 */
export class BackgroundTask {
  private active: boolean = false;

  isActive(): boolean {
    return this.active;
  }

  async start(ctx: common.UIAbilityContext): Promise<boolean> {
    if (this.active) {
      return true;
    }
    try {
      const info: wantAgent.WantAgentInfo = {
        // 包名从 ability 上下文读，不写死，换 bundleName 时不用改这里
        wants: [{ bundleName: ctx.abilityInfo.bundleName, abilityName: 'EntryAbility' }],
        actionType: wantAgent.OperationType.START_ABILITY,
        requestCode: 0,
        actionFlags: [wantAgent.WantAgentFlags.UPDATE_PRESENT_FLAG]
      };
      const agent = await wantAgent.getWantAgent(info);
      // 用 string[] 重载，不要用已废弃的 BackgroundMode 枚举版本
      await backgroundTaskManager.startBackgroundRunning(ctx, ['location'], agent);
      this.active = true;
      return true;
    } catch (e) {
      const err = e as BusinessError;
      hilog.error(0x0000, 'TodayLink', `[BackgroundTask] start failed: ${err.code} ${err.message}`);
      this.active = false;
      return false;
    }
  }

  async stop(ctx: common.UIAbilityContext): Promise<void> {
    if (!this.active) {
      return;
    }
    try {
      await backgroundTaskManager.stopBackgroundRunning(ctx);
    } catch (e) {
      const err = e as BusinessError;
      hilog.error(0x0000, 'TodayLink', `[BackgroundTask] stop failed: ${err.code} ${err.message}`);
    }
    this.active = false;
  }
}
