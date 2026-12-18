import { preferences } from '@kit.ArkData';
import { common } from '@kit.AbilityKit';
import { deviceInfo } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

/**
 * 本机设备名。
 *
 * 语义与「给设备起备注」不同：这是设备**自己的名字**（类似微信昵称），
 * 改一次就跟着账号走，所有登录设备拉 GET /api/devices 都看到同一个名字。
 *
 * 三层值：
 *   system()  出厂名 品牌+型号（注册/上报的兜底值，不能为空）
 *   custom()  用户改过的名字（空串表示没改过，落库在 preferences）
 *   display() 实际要展示/上报的值：改过用改过的，没改用出厂名
 *
 * 只在内存里缓存，读取一次后 display() 就没有 IO 开销，
 * 因此高频调用方（设备状态每 60 秒上报一次）可以直接用。
 */
export class DeviceName {
  /** 与服务端列宽保持一致；超长服务端也会截断，这里提前卡住避免「存了却显示不全」 */
  static readonly MAX: number = 16;

  private static cached: string = '';

  /** 出厂名：品牌 + 型号 */
  static system(): string {
    return `${deviceInfo.brand} ${deviceInfo.productModel}`;
  }

  /** 用户改过的名字，空串表示没改过 */
  static custom(): string {
    return DeviceName.cached;
  }

  /** 展示与上报用（一定非空） */
  static display(): string {
    return DeviceName.cached.length > 0 ? DeviceName.cached : DeviceName.system();
  }

  /** 清洗输入：换行/制表折成空格、去首尾空白、截断 */
  static normalize(name: string): string {
    const v: string = name.replace(/[\r\n\t]/g, ' ').trim();
    return v.length > DeviceName.MAX ? v.substring(0, DeviceName.MAX) : v;
  }

  /** 启动时读一次；读不到就保持空（回落到出厂名） */
  static async load(ctx: common.UIAbilityContext): Promise<void> {
    try {
      const st = await preferences.getPreferences(ctx, 'todaylink');
      const raw: string = await st.get('deviceName', '') as string;
      const v: string = DeviceName.normalize(raw);
      // 和出厂名一模一样就视为「没改过」：避免历史遗留的
      // 「自定义名 = 品牌 型号」让后续同步判断误以为用户改过名
      if (v.length > 0 && v === DeviceName.system()) {
        DeviceName.cached = '';
        // 顺手把脏数据抹掉，下次启动就不用再判一次
        await st.delete('deviceName');
        await st.flush();
      } else {
        DeviceName.cached = v;
      }
      hilog.info(0x0000, 'TodayLink', 'device name loaded: %{public}s', DeviceName.display());
    } catch (e) {
      // 读不到就用出厂名，不影响启动
    }
  }

  /** 恢复出厂名：清掉自定义值，后续展示/上报回到 品牌+型号 */
  static async clear(ctx: common.UIAbilityContext): Promise<void> {
    DeviceName.cached = '';
    try {
      const st = await preferences.getPreferences(ctx, 'todaylink');
      await st.delete('deviceName');
      await st.flush();
    } catch (e) {
      // 落盘失败不影响本次运行
    }
  }

  /** 改名：只写本地，云端同步由调用方负责（本地必须先生效，不能等网络） */
  static async save(ctx: common.UIAbilityContext, name: string): Promise<boolean> {
    const v: string = DeviceName.normalize(name);
    if (v.length === 0) {
      return false;
    }
    DeviceName.cached = v;
    try {
      const st = await preferences.getPreferences(ctx, 'todaylink');
      await st.put('deviceName', v);
      await st.flush();
      return true;
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', 'save device name failed: %{public}s', (e as Error).message);
      // 落盘失败也保留内存值：本次运行内显示正确，下次启动回到旧名
      return false;
    }
  }
}
