import { abilityAccessCtrl, bundleManager, common, Permissions as Perm } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

/**
 * 运行时权限。
 *
 * 注意：部分设备/系统版本上 requestPermissionsFromUser 会「静默拒绝」——
 * 返回非 0 但根本不弹窗（hilog 里是 state:2 errorReason:3）。
 * 所以调用方必须处理 false 分支，引导用户去系统设置，不能假设弹过窗。
 */
export class Permissions {
  static readonly LOCATION: Perm[] = [
    'ohos.permission.LOCATION',
    'ohos.permission.APPROXIMATELY_LOCATION'
  ];

  static async requestLocation(ctx: common.UIAbilityContext): Promise<boolean> {
    const at = abilityAccessCtrl.createAtManager();
    try {
      const res = await at.requestPermissionsFromUser(ctx, Permissions.LOCATION);
      const results: number[] = res.authResults;
      let all: boolean = true;
      for (let i = 0; i < results.length; i++) {
        if (results[i] !== 0) {
          all = false;
        }
      }
      return all;
    } catch (e) {
      const err = e as BusinessError;
      hilog.error(0x0000, 'TodayLink', `[Permissions] request failed: ${err.code} ${err.message}`);
      return false;
    }
  }

  /** 查单个权限当前是否已授予（不弹窗） */
  static async check(perm: Perm): Promise<boolean> {
    try {
      const info = bundleManager.getBundleInfoForSelfSync(
        bundleManager.BundleFlag.GET_BUNDLE_INFO_WITH_APPLICATION
      );
      const tokenId: number = info.appInfo.accessTokenId;
      const at = abilityAccessCtrl.createAtManager();
      // 用同步版：异步版在部分版本上返回值和实际授权状态对不上
      const st = at.checkAccessTokenSync(tokenId, perm);
      return st === abilityAccessCtrl.GrantStatus.PERMISSION_GRANTED;
    } catch (e) {
      const err = e as BusinessError;
      hilog.error(0x0000, 'TodayLink', `[Permissions] check ${perm} failed: ${err.code} ${err.message}`);
      return false;
    }
  }

  /** 申请指定的一组权限，返回各自是否授予 */
  static async request(ctx: common.UIAbilityContext, perms: Perm[]): Promise<boolean[]> {
    const at = abilityAccessCtrl.createAtManager();
    try {
      const res = await at.requestPermissionsFromUser(ctx, perms);
      const out: boolean[] = [];
      for (let i = 0; i < res.authResults.length; i++) {
        out.push(res.authResults[i] === 0);
      }
      return out;
    } catch (e) {
      return perms.map((p: Perm): boolean => false);
    }
  }

  /** 计步权限。拿不到不影响主流程，只是「是否静止」的判据会退化成只看速度/位移 */
  static async requestActivityMotion(ctx: common.UIAbilityContext): Promise<boolean> {
    const at = abilityAccessCtrl.createAtManager();
    const perms: Perm[] = ['ohos.permission.ACTIVITY_MOTION'];
    try {
      const res = await at.requestPermissionsFromUser(ctx, perms);
      return res.authResults.length > 0 && res.authResults[0] === 0;
    } catch (e) {
      return false;
    }
  }
}
