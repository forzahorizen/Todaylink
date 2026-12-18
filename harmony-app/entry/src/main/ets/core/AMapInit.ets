import { MapsInitializer } from '@amap/amap_lbs_map3d';
import { AMapPrivacyAgreeStatus, AMapPrivacyInfoStatus, AMapPrivacyShowStatus } from '@amap/amap_lbs_common';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { AMAP_HARMONY_KEY } from './LocalSecrets';

/**
 * 高德鸿蒙 SDK 初始化。
 *
 * 两个必须做对的地方：
 * 1. **隐私合规**：必须在任何地图调用之前声明「已展示隐私政策」「已同意」，否则地图不显示（安卓同样要求）。
 * 2. **Key 要在创建 MapView 之前设置**，所以放在 EntryAbility.onCreate 里最稳。
 */
let inited: boolean = false;

export function initAMap(ctx: common.UIAbilityContext): void {
  if (inited) {
    return;
  }
  inited = true;
  try {
    MapsInitializer.updatePrivacyShow(
      AMapPrivacyShowStatus.DidShow,
      AMapPrivacyInfoStatus.DidContain,
      ctx
    );
    MapsInitializer.updatePrivacyAgree(AMapPrivacyAgreeStatus.DidAgree, ctx);
    MapsInitializer.setApiKey(AMAP_HARMONY_KEY);
  } catch (e) {
    hilog.error(0x0000, 'TodayLink', `[AMap] init failed: ${(e as Error).message}`);
  }
}
