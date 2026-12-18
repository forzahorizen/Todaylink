/**
 * 应用前后台状态。
 *
 * 用途：鸿蒙在应用退到后台后会断掉 WebSocket，但定位回调仍在跑，
 * 所以后台时要靠「定位回调里顺带轮询消息」来补通知（见 TrackController.pollMessages）。
 */
export class AppState {
  private static background: boolean = false;

  static setBackground(v: boolean): void {
    AppState.background = v;
  }

  static isBackground(): boolean {
    return AppState.background;
  }
}
