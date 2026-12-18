import { bundleManager } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

/**
 * 本机 HAP 的版本号。
 *
 * 唯一来源是 AppScope/app.json5（versionName / versionCode），运行时从包信息读，
 * 不在代码里另抄一份 —— 抄一份的下场就是「改包名忘了改常量」，
 * 后台看到的版本和实际装的包对不上。
 *
 * 服务端 `X-Client-Version` 限 24 字符（见 HARMONY-TODO 4.2）。
 */
export class AppVersion {
  private static loaded: boolean = false;
  private static verName: string = '';
  private static verCode: number = 0;

  private static ensure(): void {
    if (AppVersion.loaded) {
      return;
    }
    AppVersion.loaded = true;
    try {
      const info = bundleManager.getBundleInfoForSelfSync(bundleManager.BundleFlag.GET_BUNDLE_INFO_DEFAULT);
      AppVersion.verName = info.versionName;
      AppVersion.verCode = info.versionCode;
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', 'read bundle version failed: %{public}s', (e as Error).message);
    }
    if (AppVersion.verName.length === 0) {
      AppVersion.verName = '0.0.0';
    }
  }

  /**
   * 展示用：1.5.0 → 'v1.5.0'；versionName 已带 v 时原样返回。
   *
   * 包内 versionName 固定三段 `x.y.z`（推送台上传接口只认三段，四段日期式
   * `1.5.3.20261124` 会报「版本名不合法」），日期记在 buildVersion。
   * 展示一律走 withV()，不要在调用处手写 `v${...}`。
   */
  static display(): string {
    AppVersion.ensure();
    return AppVersion.verName;
  }

  /** 保证带 v 前缀：'1.5.2' → 'v1.5.2'；'v1.5.3.20261124' 原样返回 */
  static withV(name: string): string {
    if (name.length === 0) {
      return name;
    }
    const c: string = name.charAt(0);
    return c === 'v' || c === 'V' ? name : `v${name}`;
  }

  /** 本机版本的展示串（一定带 v） */
  static displayV(): string {
    return AppVersion.withV(AppVersion.display());
  }

  /** 与更新清单比对用 */
  static versionCode(): number {
    AppVersion.ensure();
    return AppVersion.verCode;
  }

  /** 请求头值（服务端只在「与库里不同」时写库） */
  static header(): string {
    const v: string = AppVersion.display();
    return v.length <= 24 ? v : v.substring(0, 24);
  }
}
