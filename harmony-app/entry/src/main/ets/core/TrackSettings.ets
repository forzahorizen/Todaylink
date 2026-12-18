import { preferences } from '@kit.ArkData';
import { common } from '@kit.AbilityKit';

export const PRESET_POWER: string = 'power';
export const PRESET_BALANCED: string = 'balanced';
export const PRESET_HIGH: string = 'high';

/**
 * 定位档位（对应安卓端 TrackingService 的三档）。
 *
 * 参数照抄安卓版，不要自己调：
 * - 省电：仅网络，120s / 100m
 * - 平衡：GPS+网络，30s / 30m
 * - 高精度：GPS+网络，15s / 10m
 *
 * 鸿蒙的 `ContinuousLocationRequest` 只能给 interval，给不了最小位移，
 * 所以位移阈值只在本地判定里用到——这一点和安卓不完全等价，已知差异。
 */
export class TrackSettings {
  static intervalSec(preset: string): number {
    if (preset === PRESET_POWER) {
      return 120;
    }
    if (preset === PRESET_HIGH) {
      return 15;
    }
    return 30;
  }

  static label(preset: string): string {
    if (preset === PRESET_POWER) {
      return '省电';
    }
    if (preset === PRESET_HIGH) {
      return '高精度';
    }
    return '平衡';
  }

  static detail(preset: string): string {
    if (preset === PRESET_POWER) {
      return '每 120 秒一次，仅网络定位 · 最省电';
    }
    if (preset === PRESET_HIGH) {
      return '每 15 秒一次，GPS+网络 · 最准，耗电明显';
    }
    return '每 30 秒一次，GPS+网络 · 默认';
  }

  static async load(ctx: common.UIAbilityContext): Promise<string> {
    try {
      const store = await preferences.getPreferences(ctx, 'todaylink');
      const v = await store.get('preset', '') as string;
      if (v.length > 0) {
        return v;
      }
    } catch (e) {
      // 读不到用默认
    }
    return PRESET_BALANCED;
  }

  /** 是否锁定采样间隔（锁定后不随静止/移动自动调整） */
  static async loadLock(ctx: common.UIAbilityContext): Promise<boolean> {
    try {
      const store = await preferences.getPreferences(ctx, 'todaylink');
      return await store.get('lockInterval', false) as boolean;
    } catch (e) {
      return false;
    }
  }

  static async saveLock(ctx: common.UIAbilityContext, on: boolean): Promise<void> {
    try {
      const store = await preferences.getPreferences(ctx, 'todaylink');
      await store.put('lockInterval', on);
      await store.flush();
    } catch (e) {
      // 忽略
    }
  }

  /** 上次退出时是否处于「共享中」——用于启动后自动恢复 */
  static async loadAutoShare(ctx: common.UIAbilityContext): Promise<boolean> {
    try {
      const store = await preferences.getPreferences(ctx, 'todaylink');
      return await store.get('autoShare', false) as boolean;
    } catch (e) {
      return false;
    }
  }

  static async saveAutoShare(ctx: common.UIAbilityContext, on: boolean): Promise<void> {
    try {
      const store = await preferences.getPreferences(ctx, 'todaylink');
      await store.put('autoShare', on);
      await store.flush();
    } catch (e) {
      // 忽略
    }
  }

  static async save(ctx: common.UIAbilityContext, preset: string): Promise<void> {
    try {
      const store = await preferences.getPreferences(ctx, 'todaylink');
      await store.put('preset', preset);
      await store.flush();
    } catch (e) {
      // 忽略
    }
  }
}
