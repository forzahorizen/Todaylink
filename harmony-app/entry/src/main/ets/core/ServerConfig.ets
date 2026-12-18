import { preferences } from '@kit.ArkData';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

/**
 * 服务器地址。
 *
 * 自用版本：登录页可以填，填完写进 preferences，下次启动自动带出来。
 * DEFAULT 只是首次启动的占位值，不再写死在业务逻辑里。
 */
export class ServerConfig {
  /** 首次安装留空：强制用户自己填 */
  static readonly DEFAULT: string = '';
  static readonly allowOverride: boolean = true;

  private static current: string = ServerConfig.DEFAULT;

  static get(): string {
    return ServerConfig.current;
  }

  /** 从 preferences 读取上次填的地址（启动最先调用） */
  static async load(ctx: common.UIAbilityContext): Promise<void> {
    try {
      const st = await preferences.getPreferences(ctx, 'todaylink');
      const v = await st.get('serverUrl', '') as string;
      if (v.length > 0) {
        ServerConfig.current = ServerConfig.normalize(v);
      }
      hilog.info(0x0000, 'TodayLink', 'server url = %{public}s', ServerConfig.current);
    } catch (e) {
      // 忽略
    }
  }

  /** 保存用户填的地址 */
  static async save(ctx: common.UIAbilityContext, url: string): Promise<void> {
    const v: string = ServerConfig.normalize(url);
    if (v.length === 0) {
      return;
    }
    ServerConfig.current = v;
    try {
      const st = await preferences.getPreferences(ctx, 'todaylink');
      await st.put('serverUrl', v);
      await st.flush();
    } catch (e) {
      // 忽略
    }
  }

  /** 去掉尾部斜杠、补 https:// */
  static normalize(url: string): string {
    let v: string = url.trim();
    if (v.length === 0) {
      return '';
    }
    if (!v.startsWith('http://') && !v.startsWith('https://')) {
      v = `https://${v}`;
    }
    while (v.endsWith('/')) {
      v = v.substring(0, v.length - 1);
    }
    return v;
  }

  static set(url: string): void {
    if (!ServerConfig.allowOverride) {
      return;
    }
    let v: string = url.trim();
    while (v.endsWith('/')) {
      v = v.substring(0, v.length - 1);
    }
    if (v.length > 0) {
      ServerConfig.current = v;
    }
  }
}
