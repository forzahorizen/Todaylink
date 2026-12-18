import { notificationManager } from '@kit.NotificationKit';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

/**
 * 本地通知（消息、设备审批请求）。
 *
 * 两个关键点（都是踩过的坑）：
 * 1. **不能用 setTimeout 延迟发**：应用退到后台时定时器会被冻结，通知永远发不出去。
 *    改成「立即发 + 同 id 覆盖」，连发多条时用同一个通知 id 更新条数。
 * 2. 能力边界：这是应用还活着（前台或长时任务保活）时的本地通知。
 *    进程被系统杀掉后收不到任何东西——真正的离线推送要接 Push Kit。
 */
export class Notifier {
  private static enabled: boolean = false;
  private static seq: number = 1;

  /** 聊天类通知固定用这个 id，多条合并靠覆盖同一条 */
  private static readonly CHAT_ID: number = 9001;
  private static chatCount: number = 0;
  private static chatLastAt: number = 0;
  /** 最近通知过的消息 id：WS 和后台轮询都会触发，靠这个去重 */
  private static recentKeys: string[] = [];

  /** 同一条消息只提醒一次（WS 和轮询可能前后脚都拿到） */
  private static alreadyNotified(key: string): boolean {
    if (key.length === 0) {
      return false;
    }
    if (Notifier.recentKeys.indexOf(key) >= 0) {
      return true;
    }
    Notifier.recentKeys.push(key);
    if (Notifier.recentKeys.length > 30) {
      Notifier.recentKeys.shift();
    }
    return false;
  }

  static async init(ctx: common.UIAbilityContext): Promise<void> {
    try {
      const on: boolean = await notificationManager.isNotificationEnabled();
      if (!on) {
        await notificationManager.requestEnableNotification(ctx);
      }
      // 关键：默认通道 OTHER 是静默的（无横幅、无图标、无声音）。
      // 必须显式建一个 SOCIAL_COMMUNICATION 通道（= LEVEL_HIGH），否则通知只躺在通知栏里。
      try {
        await notificationManager.addSlot(notificationManager.SlotType.SOCIAL_COMMUNICATION);
      } catch (e) {
        // 通道已存在会报错，忽略
      }
      // 把通道等级打出来：HIGH 才有横幅/声音，默认通道是静默的
      try {
        const slot = await notificationManager.getSlot(notificationManager.SlotType.SOCIAL_COMMUNICATION);
        hilog.info(0x0000, 'TodayLink', 'slot level=%{public}d', slot.level);
      } catch (e) {
        hilog.error(0x0000, 'TodayLink', 'getSlot failed: %{public}s', (e as Error).message);
      }
      Notifier.enabled = await notificationManager.isNotificationEnabled();
      hilog.info(0x0000, 'TodayLink', 'Notifier enabled=%{public}s', `${Notifier.enabled}`);
    } catch (e) {
      Notifier.enabled = false;
      hilog.error(0x0000, 'TodayLink', 'Notifier init failed: %{public}s', (e as Error).message);
    }
  }

  static isEnabled(): boolean {
    return Notifier.enabled;
  }

  /** 发一条普通文本通知（自增 id） */
  static notify(title: string, text: string): void {
    Notifier.publish(Notifier.seq, title, text);
    Notifier.seq += 1;
  }

  /**
   * 聊天消息通知：1.5 秒内连发多条合并成一条（同 id 覆盖），
   * 不依赖定时器，所以后台也能发出去。
   */
  static chatMessage(sender: string, body: string, kind: string, msgId: string): void {
    // 去重：同一条消息可能先由 WS 到达、半分钟后又被打包进后台轮询
    if (Notifier.alreadyNotified(`chat:${msgId}`)) {
      hilog.info(0x0000, 'TodayLink', 'notify dedup chat %{public}s', msgId);
      return;
    }
    const now: number = Date.now();
    if (now - Notifier.chatLastAt > 1500) {
      Notifier.chatCount = 0;
    }
    Notifier.chatCount += 1;
    Notifier.chatLastAt = now;

    let title: string = '';
    if (kind === 'stay') {
      title = '到达报备';
    } else if (Notifier.chatCount > 1) {
      title = `${sender} 发来 ${Notifier.chatCount} 条消息`;
    } else {
      title = `${sender} 发来消息`;
    }
    // 媒体消息的 body 是地址 / JSON，直接当通知正文会看到一长串 URL，
    // 统一换成一句话（album_ref 的 body 是 {photoIds,cover,count}，更不能原样弹出来）
    let text: string = body;
    if (kind === 'image') {
      text = '[图片]';
    } else if (kind === 'sticker') {
      text = '[表情]';
    } else if (kind === 'voice') {
      text = '[语音]';
    } else if (kind === 'album_ref') {
      text = '[共享照片]';
    } else if (kind === 'stay') {
      text = body;
    }
    Notifier.publish(Notifier.CHAT_ID, title, text);
  }

  /** 设备审批请求：同一条申请（同一 requestId）只提醒一次 */
  static deviceRequest(deviceName: string, platform: string, requestId: string): void {
    if (Notifier.alreadyNotified(`req:${requestId}`)) {
      hilog.info(0x0000, 'TodayLink', 'notify dedup req %{public}s', requestId);
      return;
    }
    Notifier.notify('新设备请求登录', `${deviceName}（${platform}）请求登录此账号`);
  }

  private static publish(id: number, title: string, text: string): void {
    if (!Notifier.enabled) {
      hilog.warn(0x0000, 'TodayLink', 'notify skipped: notification disabled');
      return;
    }
    const req: notificationManager.NotificationRequest = {
      id: id,
      // SOCIAL_COMMUNICATION = LEVEL_HIGH：状态栏图标 + 横幅 + 声音
      notificationSlotType: notificationManager.SlotType.SOCIAL_COMMUNICATION,
      content: {
        notificationContentType: notificationManager.ContentType.NOTIFICATION_CONTENT_BASIC_TEXT,
        normal: {
          title: title,
          text: text
        }
      }
    };
    try {
      notificationManager.publish(req).then((): void => {
        hilog.info(0x0000, 'TodayLink', 'notify ok id=%{public}d', id);
      }).catch((e: Error): void => {
        hilog.error(0x0000, 'TodayLink', 'notify failed: %{public}s', e.message);
      });
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', 'notify throw: %{public}s', (e as Error).message);
    }
  }
}
