import { AbilityConstant, ConfigurationConstant, UIAbility, Want } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { ServerConfig } from '../core/ServerConfig';
import { AppVersion } from '../core/AppVersion';
import { window } from '@kit.ArkUI';
import { SelfTest, SelfTestResult } from '../track/SelfTest';
import { initAMap } from '../core/AMapInit';
import { AppState } from '../core/AppState';
import { T } from '../theme/Tokens';
import { trackController } from '../track/TrackController';

const DOMAIN: number = 0x0000;
const TAG: string = 'TodayLink';

export default class EntryAbility extends UIAbility {
  onCreate(want: Want, launchParam: AbilityConstant.LaunchParam): void {
    // 设计稿是浅色蓝调，强制浅色，避免深色模式下默认文字色变白
    try {
      this.context.getApplicationContext().setColorMode(ConfigurationConstant.ColorMode.COLOR_MODE_LIGHT);
    } catch (e) {
      hilog.error(DOMAIN, TAG, 'setColorMode failed');
    }

    // 纯函数自检：不碰网络和设备，启动时跑一遍，结果进 hilog
    const r: SelfTestResult = SelfTest.run();
    if (r.failures.length === 0) {
      hilog.info(DOMAIN, TAG, '%{public}s', r.summary());
    } else {
      hilog.error(DOMAIN, TAG, '%{public}s', r.summary());
    }

    // 高德地图 SDK：隐私合规 + Key，必须在任何地图组件创建之前
    initAMap(this.context);

    hilog.info(DOMAIN, TAG, 'Ability onCreate');
    // 版本号一次打在启动日志里：核对「装的是哪一版」不用翻安装包
    hilog.info(DOMAIN, TAG, 'client version %{public}s (%{public}s)',
      AppVersion.display(), `${AppVersion.versionCode()}`);
  }

  onWindowStageCreate(windowStage: window.WindowStage): void {
    // 先把用户填的服务器地址读出来，再加载页面（否则首个请求会打到默认地址）
    ServerConfig.load(this.context).then((): void => {
      this.loadPage(windowStage);
    }).catch((): void => {
      this.loadPage(windowStage);
    });
  }

  private loadPage(windowStage: window.WindowStage): void {
    windowStage.loadContent('pages/Index', (err) => {
      if (err.code) {
        hilog.error(DOMAIN, TAG, 'loadContent failed: %{public}s', JSON.stringify(err));
        return;
      }
      hilog.info(DOMAIN, TAG, 'Content loaded');
      this.syncSystemBars(windowStage);
    });
  }

  /**
   * 顶部状态栏 / 底部手势条要和页面背景同色，否则上下各有一条白边（之前就踩了）。
   */
  private syncSystemBars(windowStage: window.WindowStage): void {
    const bg: string = '#F0F5FD';
    try {
      const win = windowStage.getMainWindowSync();
      win.setWindowBackgroundColor(bg);
      win.setWindowSystemBarProperties({
        statusBarColor: bg,
        // 手势条区域透明，露出页面自己的底色；给实色会和内容形成一条色带，
        // 「我的」页最明显（卡片白 254 会突然掉到 247）
        navigationBarColor: '#00000000',
        statusBarContentColor: T.sysBarText,
        navigationBarContentColor: T.sysBarText
      });
      hilog.info(DOMAIN, TAG, 'system bars synced');
    } catch (e) {
      hilog.error(DOMAIN, TAG, 'syncSystemBars failed: %{public}s', (e as Error).message);
    }
  }

  onForeground(): void {
    AppState.setBackground(false);
    hilog.info(DOMAIN, TAG, 'Ability onForeground');
  }

  onBackground(): void {
    AppState.setBackground(true);
    // 退后台立刻把采集统计写盘：国内 ROM 清后台时可能没有更多回调
    try {
      trackController.persistCounters(this.context);
    } catch (e) {
      hilog.error(DOMAIN, TAG, 'persistCounters failed');
    }
    hilog.info(DOMAIN, TAG, 'Ability onBackground');
  }
}
