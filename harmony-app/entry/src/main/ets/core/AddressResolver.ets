import { http } from '@kit.NetworkKit';
import { preferences } from '@kit.ArkData';
import { common } from '@kit.AbilityKit';
import { GeoUtils, Gps } from '../track/GeoUtils';
import { AMAP_WEB_KEY } from './LocalSecrets';

/**
 * 逆地理编码（对应安卓端 AddressResolver.kt）。
 *
 * 安卓用高德 Web 服务 `restapi.amap.com/v3/geocode/regeo`，这里保持一致：
 * 需要在高德开放平台申请 **Web 服务** 类型的 Key，填到 `AMAP_KEY` 或
 * 运行时写进 preferences 的 `amapKey`。
 *
 * 没配 Key 时不发请求，直接返回 ''，上层继续用经纬度（和当前行为一致）。
 * 任何异常都吞掉返回 ''，不能让「拿不到地址」影响报备本身。
 */

/** 高德 Web 服务 Key（逆地理编码用）。留空 = 不解析地址 */
export const AMAP_KEY: string = AMAP_WEB_KEY;

interface AmapRegeoResp {
  status: string;
  info: string;
  regeocode?: AmapRegeocode;
}

interface AmapRegeocode {
  formatted_address?: string;
}

export class AddressResolver {
  private static key: string = AMAP_KEY;
  private static loaded: boolean = false;
  /** 3 位小数约 100 米，同一格子内的点复用结果 */
  private static cache: Map<string, string> = new Map<string, string>();
  private static lastError: string = '';

  static async loadKey(ctx: common.UIAbilityContext): Promise<void> {
    if (AddressResolver.loaded) {
      return;
    }
    AddressResolver.loaded = true;
    // 运行时在设置页填的 Key 优先于代码里的常量，方便临时换 Key 不重新打包
    try {
      const store = await preferences.getPreferences(ctx, 'todaylink');
      const k = await store.get('amapKey', '') as string;
      if (k.length > 0) {
        AddressResolver.key = k;
      }
    } catch (e) {
      // 忽略
    }
  }

  static enabled(): boolean {
    return AddressResolver.key.length > 0;
  }

  static currentKey(): string {
    return AddressResolver.key;
  }

  static async setKey(ctx: common.UIAbilityContext, key: string): Promise<void> {
    AddressResolver.key = key.trim();
    AddressResolver.loaded = true;
    try {
      const store = await preferences.getPreferences(ctx, 'todaylink');
      await store.put('amapKey', AddressResolver.key);
      await store.flush();
    } catch (e) {
      // 忽略
    }
  }

  /**
   * 诊断用：走**和报备完全相同**的解析路径，失败时把原因带出来。
   * 之前这里是另一段实现，导致「测试通过」不代表报备能用。
   */
  static async probe(lat: number, lon: number): Promise<string> {
    if (!AddressResolver.enabled()) {
      return '未配置 Key';
    }
    AddressResolver.lastError = '';
    const addr: string = await AddressResolver.resolve(lat, lon);
    if (addr.length > 0) {
      return `地址：${addr}`;
    }
    return `失败：${AddressResolver.lastError.length > 0 ? AddressResolver.lastError : '无结果'}`;
  }

  /** 返回空串表示没有地址（未配置 Key / 请求失败 / 无结果） */
  static async resolve(lat: number, lon: number): Promise<string> {
    if (!AddressResolver.enabled()) {
      return '';
    }
    const cacheKey: string = `${lat.toFixed(3)},${lon.toFixed(3)}`;
    const hit = AddressResolver.cache.get(cacheKey);
    if (hit !== undefined) {
      return hit;
    }
    // 高德要 GCJ-02，库里存的是 WGS-84
    const g: Gps = GeoUtils.wgs84ToGcj02(lat, lon);

    const url: string = 'https://restapi.amap.com/v3/geocode/regeo?key=' +
      encodeURIComponent(AddressResolver.key) +
      `&location=${g.lon.toFixed(6)},${g.lat.toFixed(6)}&extensions=base`;

    const req = http.createHttp();
    try {
      const res = await req.request(url, {
        method: http.RequestMethod.GET,
        connectTimeout: 3000,
        readTimeout: 3000
      });
      if (res.responseCode !== 200) {
        AddressResolver.lastError = `HTTP ${res.responseCode}`;
        return '';
      }
      const text: string = typeof res.result === 'string' ? res.result as string : '';
      const body: AmapRegeoResp = JSON.parse(text) as AmapRegeoResp;
      if (body.status !== '1') {
        AddressResolver.lastError = body.info;
        return '';
      }
      if (body.regeocode === undefined) {
        AddressResolver.lastError = '返回无 regeocode';
        return '';
      }
      const addr: string = body.regeocode.formatted_address ?? '';
      if (addr.length > 0) {
        // 上限保护：按 3 位小数（约 100 米）做 key，长期跑下来城市里能攒出几千条，
        // 只增不删的 Map 在长会话里就是内存泄漏
        if (AddressResolver.cache.size >= 256) {
          AddressResolver.cache.clear();
        }
        AddressResolver.cache.set(cacheKey, addr);
      } else {
        AddressResolver.lastError = '地址为空';
      }
      return addr;
    } catch (e) {
      AddressResolver.lastError = (e as Error).message;
      return '';
    } finally {
      req.destroy();
    }
  }
}
