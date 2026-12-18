import { batteryInfo, deviceInfo, systemDateTime } from '@kit.BasicServicesKit';
import { connection } from '@kit.NetworkKit';
import { radio, sim } from '@kit.TelephonyKit';
import { statfs } from '@kit.CoreFileKit';
import { display } from '@kit.ArkUI';
import { preferences } from '@kit.ArkData';
import { HarmonyIdentity } from '../core/HarmonyIdentity';
import { DeviceName } from '../core/DeviceName';
import { common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { Api } from '../net/Api';
import { DeviceStatusPayload } from '../net/ApiModels';
import { hilog } from '@kit.PerformanceAnalysisKit';

/** 蜂窝网络详情（与 network 字段分开传，wifi 下这些字段留空） */
class CellularInfo {
  active: boolean = false;
  operator: string = '';
  plmn: string = '';
  tech: string = '';
  dbm: number = -1;
  level: number = -1;
  roaming: boolean = false;
  simState: string = '';
  simOperator: string = '';
  slot: number = -1;
}

/**
 * 设备状态上报（对应安卓端 DeviceStatusCollector.kt）。
 *
 * 鸿蒙能拿到的：电量、充电、网络类型、存储、机型/芯片、开机时长、电池温度。
 * **拿不到的**：流量统计（`NetworkStatsManager` 无对应），这两项服务端会是 0。
 */
export class DeviceStatus {
  /** 鸿蒙端是否把蜂窝文案统一写成 5A（系统不暴露 NR，只能文案约定） */
  private static readonly NET_LABEL_5A: boolean = false;
  private static networkText(): string {
    try {
      const net = connection.getDefaultNetSync();
      if (net.netId === 0) {
        return 'none';
      }
      const caps = connection.getNetCapabilitiesSync(net);
      const types: number[] = caps.bearerTypes;
      if (types.indexOf(connection.NetBearType.BEARER_WIFI) >= 0) {
        return 'wifi';
      }
      if (types.indexOf(connection.NetBearType.BEARER_CELLULAR) >= 0) {
        return 'cellular';
      }
      if (types.indexOf(connection.NetBearType.BEARER_ETHERNET) >= 0) {
        return 'ethernet';
      }
      return 'other';
    } catch (e) {
      return 'unknown';
    }
  }

  /** 蜂窝网络补充运营商和制式，如「中国移动 5G」 */
  private static async cellularDetail(): Promise<string> {
    try {
      const st = await radio.getNetworkState();
      const op: string = st.shortOperatorName.length > 0 ? st.shortOperatorName : st.longOperatorName;
      const tech: string = DeviceStatus.techText(st.cfgTech);
      if (op.length > 0 && tech.length > 0) {
        return `${op} ${tech}`;
      }
      if (op.length > 0) {
        return op;
      }
      return tech;
    } catch (e) {
      return '';
    }
  }

  private static techText(t: radio.RadioTechnology): string {
    if (t === radio.RadioTechnology.RADIO_TECHNOLOGY_NR) {
      // 鸿蒙端把 NR 标成 5A（5G-Advanced 口径），仅影响上报文案，不改判定逻辑
      return '5A';
    }
    if (t === radio.RadioTechnology.RADIO_TECHNOLOGY_LTE ||
      t === radio.RadioTechnology.RADIO_TECHNOLOGY_LTE_CA) {
      // 实测（Mate 80 Pro / HarmonyOS 7）：radio.isNrSupported() 恒为 false、
      // psRadioTech 恒为 LTE(9)，系统不向应用暴露 NR。所以这里只能拿到 4G，
      // 是否伪造成 5A 由 NET_LABEL_5A 开关控制，目前关闭（如实显示 4G）。
      return DeviceStatus.NET_LABEL_5A ? '5A' : '4G';
    }
    if (t === radio.RadioTechnology.RADIO_TECHNOLOGY_WCDMA ||
      t === radio.RadioTechnology.RADIO_TECHNOLOGY_HSPA ||
      t === radio.RadioTechnology.RADIO_TECHNOLOGY_HSPAP ||
      t === radio.RadioTechnology.RADIO_TECHNOLOGY_TD_SCDMA) {
      return '3G';
    }
    if (t === radio.RadioTechnology.RADIO_TECHNOLOGY_GSM) {
      return '2G';
    }
    return '';
  }

  /** 给界面/服务端看的网络描述：蜂窝带运营商和制式，WiFi 直接写 WiFi */
  private static async networkLabel(): Promise<string> {
    const base: string = DeviceStatus.networkText();
    if (base === 'cellular') {
      const d: string = await DeviceStatus.cellularDetail();
      return d.length > 0 ? d : '移动数据';
    }
    if (base === 'wifi') {
      return 'WiFi';
    }
    if (base === 'ethernet') {
      return '以太网';
    }
    if (base === 'none') {
      return '无网络';
    }
    return base;
  }

  /** 存储按 10^9 算（和手机包装、系统设置里的「GB」一致），不是 GiB */
  private static gb(bytes: number): number {
    return bytes / 1000000000;
  }

  /**
   * 找出正在用（数据业务）的那张卡。
   *
   * 不能用 sim.getSimOperatorNumeric 判断：它需要系统级权限，三方应用拿到的是空串。
   * 改用 radio.getNetworkState(slot) 的注册状态 —— 已注册的那个槽就是用着的卡。
   */
  private static async dataSlot(): Promise<number> {
    for (let slot = 0; slot < 2; slot++) {
      try {
        const st: radio.NetworkState = await radio.getNetworkState(slot);
        if (st.regState === radio.RegState.REG_STATE_IN_SERVICE && st.plmnNumeric.length > 0) {
          return slot;
        }
      } catch (e) {
        // 该槽无卡或不可用
      }
    }
    return -1;
  }

  /** 蜂窝详情：运营商 / PLMN / 制式 / RSRP / 信号格 / 漫游 / SIM */
  private static async collectCellular(): Promise<CellularInfo> {
    const c: CellularInfo = new CellularInfo();
    try {
      const st = await radio.getNetworkState();
      c.active = DeviceStatus.networkText() === 'cellular';
      c.operator = st.shortOperatorName.length > 0 ? st.shortOperatorName : st.longOperatorName;
      c.plmn = st.plmnNumeric;
      c.roaming = st.isRoaming;
      c.tech = DeviceStatus.techText(st.cfgTech);
      if (c.active) {
        // 信号：取当前制式对应那条；dBm 语义随制式不同（LTE/NR 是 RSRP）
        const list: radio.SignalInformation[] = await radio.getSignalInformation(0);
        let best: radio.SignalInformation | undefined = undefined;
        for (const si of list) {
          if (best === undefined || si.signalLevel > best.signalLevel) {
            best = si;
          }
        }
        if (best !== undefined) {
          c.level = best.signalLevel;
          c.dbm = Math.round(best.dBm);
        }
      }
    } catch (e) {
      hilog.info(0x0000, 'TodayLink', '[DeviceStatus] cellular unavailable');
    }
    try {
      c.slot = await DeviceStatus.dataSlot();
      const use: number = c.slot >= 0 ? c.slot : 0;
      c.simOperator = await sim.getSimOperatorNumeric(use);
      const state: sim.SimState = await sim.getSimState(use);
      c.simState = state === sim.SimState.SIM_STATE_READY ? 'ready' : 'absent';
    } catch (e) {
      // 忽略
    }
    hilog.info(0x0000, 'TodayLink',
      'cellular detail: active=%{public}s op=%{public}s tech=%{public}s dbm=%{public}s lvl=%{public}s slot=%{public}s',
      `${c.active}`, c.operator, c.tech, `${c.dbm}`, `${c.level}`, `${c.slot}`);
    return c;
  }

  /** 对外暴露：登录登记设备会话时也要用同一个 id */
  static async ensureDeviceId(ctx: common.UIAbilityContext): Promise<string> {
    // 服务端 1.0.18 要求 u+30hex；旧随机 ID 会被标成待迁移设备
    return await HarmonyIdentity.stableDeviceId();
  }

  static async collect(ctx: common.UIAbilityContext): Promise<DeviceStatusPayload> {
    let free: number = 0;
    let total: number = 0;
    try {
      free = statfs.getFreeSizeSync(ctx.filesDir);
      total = statfs.getTotalSizeSync(ctx.filesDir);
    } catch (e) {
      // 拿不到就算了
    }

    let uptimeMs: number = 0;
    try {
      uptimeMs = await systemDateTime.getRealActiveTime();
    } catch (e) {
      uptimeMs = 0;
    }

    let screenW: number = 0;
    let screenH: number = 0;
    try {
      const d = display.getDefaultDisplaySync();
      screenW = d.width;
      screenH = d.height;
    } catch (e) {
      // 忽略
    }

    const cell: CellularInfo = await DeviceStatus.collectCellular();
    const p: DeviceStatusPayload = {
      // 必须与登录 / 设备登记用同一个稳定 ID（HarmonyIdentity 的 u+30hex）：
      // 之前这里读的是 preferences 里另一套 hm_ 随机 ID，状态会被算到「另一台设备」上
      deviceId: await DeviceStatus.ensureDeviceId(ctx),
      // 用户改过设备名就用改过的：状态上报是常驻通道，能让云端尽快一致
      deviceName: DeviceName.display(),
      battery: batteryInfo.batterySOC,
      charging: batteryInfo.chargingStatus === batteryInfo.BatteryChargeState.ENABLE ||
        batteryInfo.chargingStatus === batteryInfo.BatteryChargeState.FULL,
      network: await DeviceStatus.networkLabel(),
      storageFreeBytes: free,
      storageTotalBytes: total,
      brand: deviceInfo.brand,
      model: deviceInfo.productModel,
      soc: deviceInfo.marketName,
      uptimeMs: uptimeMs,
      // 鸿蒙这个字段的单位是 0.1℃，直接上传安卓端会显示成 310℃
      batteryTemp: Math.round(batteryInfo.batteryTemperature) / 10,
      screenW: screenW,
      screenH: screenH,
      cellularActive: cell.active,
      cellularOperator: cell.operator,
      cellularPlmn: cell.plmn,
      cellularNetworkType: cell.tech,
      cellularSignalDbm: cell.dbm,
      cellularSignalLevel: cell.level,
      cellularRoaming: cell.roaming,
      cellularSimState: cell.simState,
      cellularSimOperator: cell.simOperator,
      cellularSimSlot: cell.slot
    };
    return p;
  }

  static async report(ctx: common.UIAbilityContext): Promise<boolean> {
    try {
      const payload: DeviceStatusPayload = await DeviceStatus.collect(ctx);
      await Api.postDeviceStatus(payload);
      return true;
    } catch (e) {
      const err = e as BusinessError;
      hilog.error(0x0000, 'TodayLink', `[DeviceStatus] report failed: ${err.message}`);
      return false;
    }
  }
}
