import { preferences } from '@kit.ArkData';
import { common } from '@kit.AbilityKit';

/** 上一次看到的位置快照：冷启动先用它把地图画出来，网络回来再刷新 */
export class PosSnapshot {
  myLat: number = 0;
  myLon: number = 0;
  partnerLat: number = 0;
  partnerLon: number = 0;
  ts: number = 0;
}

const STORE: string = 'todaylink';
const KEY: string = 'lastPos';

export class LastPos {
  static async load(ctx: common.UIAbilityContext): Promise<PosSnapshot | undefined> {
    try {
      const store = await preferences.getPreferences(ctx, STORE);
      const raw = await store.get(KEY, '') as string;
      if (raw.length === 0) {
        return undefined;
      }
      const v = JSON.parse(raw) as PosSnapshot;
      if (!Number.isFinite(v.myLat) || !Number.isFinite(v.partnerLat)) {
        return undefined;
      }
      return v;
    } catch (e) {
      return undefined;
    }
  }

  static async save(ctx: common.UIAbilityContext, snap: PosSnapshot): Promise<void> {
    try {
      const store = await preferences.getPreferences(ctx, STORE);
      await store.put(KEY, JSON.stringify(snap));
      await store.flush();
    } catch (e) {
      // 忽略
    }
  }
}
