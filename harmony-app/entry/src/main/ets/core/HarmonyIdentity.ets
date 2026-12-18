import { asset } from '@kit.AssetStoreKit';
import { util } from '@kit.ArkTS';
import { deviceInfo } from '@kit.BasicServicesKit';
import { cryptoFramework } from '@kit.CryptoArchitectureKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { preferences } from '@kit.ArkData';
import { common } from '@kit.AbilityKit';
import { identifier } from '@kit.ADSKit';
import { abilityAccessCtrl, Permissions } from '@kit.AbilityKit';

const ALIAS: string = 'todaylink.device.seed';

/** 字符串 -> UTF-8 字节 */
function toBuf(s: string): Uint8Array {
  return new util.TextEncoder().encodeInto(s);
}

/** UTF-8 字节 -> 字符串（种子是 ASCII，逐字节转即可） */
function fromBuf(b: Uint8Array): string {
  let out: string = '';
  for (let i = 0; i < b.length; i++) {
    out += String.fromCharCode(b[i]);
  }
  return out;
}

/**
 * 稳定设备 ID（服务端 1.0.18 起要求 u + 30 位 hex）。
 *
 * 鸿蒙不给三方永久设备标识，所以：种子写进关键资产（IS_PERSISTENT），
 * 卸载重装后仍能读回，等价于 Android 的 ANDROID_ID。
 */
export class HarmonyIdentity {
  private static cache: string = '';
  /** 兜底用的持久化种子（preferences）：覆盖安装不丢，卸载才丢 */
  private static prefsSeed: string = '';
  private static ctx: common.UIAbilityContext | undefined = undefined;

  /** 取 OAID：先申请授权，再读（拿不到返回空） */
  private static async tryOaid(): Promise<string> {
    const ctx = HarmonyIdentity.ctx;
    if (ctx === undefined) {
      return '';
    }
    try {
      const atManager = abilityAccessCtrl.createAtManager();
      const perm: Permissions = 'ohos.permission.APP_TRACKING_CONSENT';
      await atManager.requestPermissionsFromUser(ctx, [perm]);
      const id: string = await identifier.getOAID();
      if (id !== undefined && id.length > 0 && !/^0+$/.test(id)) {
        return id;
      }
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', 'oaid failed: %{public}s', (e as Error).message);
    }
    return '';
  }

  static async loadPrefsSeed(ctx: common.UIAbilityContext): Promise<void> {
    HarmonyIdentity.ctx = ctx;
    try {
      const st = await preferences.getPreferences(ctx, 'todaylink');
      const v = await st.get('deviceSeed', '') as string;
      if (v.length > 0) {
        HarmonyIdentity.prefsSeed = v;
        hilog.info(0x0000, 'TodayLink', 'prefs seed loaded len=%{public}s', `${v.length}`);
      }
    } catch (e) {
      // 忽略
    }
  }

  private static async savePrefsSeed(ctx: common.UIAbilityContext, seed: string): Promise<void> {
    try {
      const st = await preferences.getPreferences(ctx, 'todaylink');
      await st.put('deviceSeed', seed);
      await st.flush();
    } catch (e) {
      // 忽略
    }
  }

  private static async readSeed(): Promise<string> {
    try {
      const q: asset.AssetMap = new Map();
      q.set(asset.Tag.ALIAS, toBuf(ALIAS));
      q.set(asset.Tag.RETURN_TYPE, asset.ReturnType.ALL);
      const res = await asset.query(q);
      if (res.length > 0) {
        const sec = res[0].get(asset.Tag.SECRET) as Uint8Array;
        if (sec !== undefined && sec.length > 0) {
          return fromBuf(sec);
        }
      }
    } catch (e) {
      // NOT_FOUND 正常
    }
    return '';
  }

  private static async writeSeed(seed: string): Promise<void> {
    const attr: asset.AssetMap = new Map();
    attr.set(asset.Tag.ALIAS, toBuf(ALIAS));
    attr.set(asset.Tag.SECRET, toBuf(seed));
    attr.set(asset.Tag.IS_PERSISTENT, true);
    await asset.add(attr);
  }

  private static async deviceSeed(): Promise<string> {
    const cached: string = await HarmonyIdentity.readSeed();
    hilog.info(0x0000, 'TodayLink', 'seed cached len=%{public}s', `${cached.length}`);
    if (cached.length > 0) {
      return cached;
    }
    if (HarmonyIdentity.prefsSeed.length > 0) {
      return HarmonyIdentity.prefsSeed;
    }
    // OAID：跨卸载稳定（用户可在设置里重置），拿不到再退 ODID
    const oaid: string = await HarmonyIdentity.tryOaid();
    if (oaid.length > 0) {
      const seed0: string = `oaid|${oaid}`;
      if (HarmonyIdentity.ctx !== undefined) {
        await HarmonyIdentity.savePrefsSeed(HarmonyIdentity.ctx, seed0);
      }
      hilog.info(0x0000, 'TodayLink', 'seed from oaid');
      return seed0;
    }
    let seed: string = '';
    try {
      const odid: string = String(deviceInfo.ODID === undefined ? '' : deviceInfo.ODID);
      hilog.info(0x0000, 'TodayLink', 'odid len=%{public}s', `${odid.length}`);
      if (odid.length >= 8) {
        seed = `odid|${odid}`;
      }
    } catch (e) {
      // 某些设备取不到
    }
    if (seed.length === 0) {
      seed = `uuid|${util.generateRandomUUID()}`;
    }
    try {
      await HarmonyIdentity.writeSeed(seed);
      hilog.info(0x0000, 'TodayLink', 'seed written, src=%{public}s',
        seed.slice(0, 5));
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', 'seed write failed: %{public}s', (e as Error).message);
    }
    return seed;
  }

  /** u + SHA-256 前 15 字节，31 位，与 Android 端同口径 */
  static async stableDeviceId(): Promise<string> {
    if (HarmonyIdentity.cache.length > 0) {
      return HarmonyIdentity.cache;
    }
    const seed: string = await HarmonyIdentity.deviceSeed();
    const md = cryptoFramework.createMd('SHA256');
    await md.update({ data: toBuf(`todaylink.device|${seed}`) });
    const digest = await md.digest();
    let hex: string = '';
    for (let i = 0; i < 15 && i < digest.data.length; i++) {
      hex += digest.data[i].toString(16).padStart(2, '0');
    }
    HarmonyIdentity.cache = `u${hex}`;
    hilog.info(0x0000, 'TodayLink', 'stable id=%{public}s len=%{public}s',
      HarmonyIdentity.cache.slice(0, 9), `${HarmonyIdentity.cache.length}`);
    return HarmonyIdentity.cache;
  }
}
