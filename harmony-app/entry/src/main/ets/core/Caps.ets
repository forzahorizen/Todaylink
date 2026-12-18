/**
 * 服务端能力位（来自 `GET /api/health`，服务端 1.5.0 起）。
 *
 * 这里只存「客户端要据它决定界面」的字段：
 * - `smsLogin`：服务端有没有短信通道。鸿蒙端不做短信登录，所以现在不渲染入口；
 *   以后要做也必须先读这个位，避免服务端没配通道时用户点了报错。
 * - `updateBase`：分发站地址前缀（安卓是 `/dl/android`）。HAP 里不写死域名，
 *   更新清单地址由它推出来（见 core/UpdateChecker）。
 *
 * 探活、登录后都会刷新一次；读不到就保持默认值（全部关闭）。
 */
export class Caps {
  /** 服务端是否支持短信验证码登录 */
  static smsLogin: boolean = false;
  /** 分发站前缀，形如 https://dfwce.cn/dl/android；空串表示服务端没下发 */
  static updateBase: string = '';
  /** 服务端版本，设置页展示用 */
  static serverVersion: string = '';
  /** 最近一次探活是否成功（用于区分「没探过」和「探过是空」） */
  static probed: boolean = false;

  static applySmsLogin(on: boolean): void {
    Caps.smsLogin = on;
    Caps.probed = true;
  }

  static applyUpdateBase(base: string): void {
    Caps.updateBase = base !== undefined && base !== null ? base : '';
  }

  static applyServerVersion(v: string): void {
    Caps.serverVersion = v !== undefined && v !== null ? v : '';
  }
}
