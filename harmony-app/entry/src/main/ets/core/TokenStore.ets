import { asset } from '@kit.AssetStoreKit';
import { util } from '@kit.ArkTS';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

const ALIAS_PREFIX: string = 'todaylink.';

/**
 * 凭据的加密存储。
 *
 * Asset Store Kit 的密钥由系统（TEE/HUKS）托管，应用只拿别名，
 * 读不到明文密钥，也访问不到别的应用的资产。
 *
 * 不要用 preferences 存 token——那是应用沙箱里的明文文件。
 */
export class TokenStore {
  private static toBytes(s: string): Uint8Array {
    return new util.TextEncoder().encodeInto(s);
  }

  private static toStr(b: Uint8Array): string {
    return util.TextDecoder.create('utf-8').decodeToString(b);
  }

  static async save(key: string, value: string): Promise<boolean> {
    try {
      await TokenStore.remove(key);
      const attrs: asset.AssetMap = new Map();
      attrs.set(asset.Tag.ALIAS, TokenStore.toBytes(`${ALIAS_PREFIX}${key}`));
      attrs.set(asset.Tag.SECRET, TokenStore.toBytes(value));
      attrs.set(asset.Tag.ACCESSIBILITY, asset.Accessibility.DEVICE_FIRST_UNLOCKED);
      await asset.add(attrs);
      return true;
    } catch (e) {
      const err = e as BusinessError;
      hilog.error(0x0000, 'TodayLink', `[TokenStore] save ${key} failed: ${err.code} ${err.message}`);
      return false;
    }
  }

  static async load(key: string): Promise<string> {
    try {
      const q: asset.AssetMap = new Map();
      q.set(asset.Tag.ALIAS, TokenStore.toBytes(`${ALIAS_PREFIX}${key}`));
      q.set(asset.Tag.RETURN_TYPE, asset.ReturnType.ALL);
      const res: Array<asset.AssetMap> = await asset.query(q);
      if (res.length === 0) {
        return '';
      }
      return TokenStore.toStr(res[0].get(asset.Tag.SECRET) as Uint8Array);
    } catch (e) {
      // 资产不存在也走这里，属正常
      return '';
    }
  }

  static async remove(key: string): Promise<void> {
    try {
      const q: asset.AssetMap = new Map();
      q.set(asset.Tag.ALIAS, TokenStore.toBytes(`${ALIAS_PREFIX}${key}`));
      await asset.remove(q);
    } catch (e) {
      // 忽略
    }
  }
}
