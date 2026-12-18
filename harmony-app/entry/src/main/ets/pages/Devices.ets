import { router, promptAction } from '@kit.ArkUI';
import { common } from '@kit.AbilityKit';
import { Api } from '../net/Api';
import { DeviceSession, DeviceRequest, DevicesResp } from '../net/ApiModels';
import { DeviceStatus } from '../track/DeviceStatus';
import { DeviceName } from '../core/DeviceName';
import { Session } from '../store/Session';
import { NavBar } from '../components/NavBar';
import { T } from '../theme/Tokens';

@Entry
@Component
struct DevicesPage {
  @State devices: DeviceSession[] = [];
  @State requests: DeviceRequest[] = [];
  @State msg: string = '';
  @State busy: boolean = false;

  aboutToAppear(): void {
    this.load();
  }

  private async load(): Promise<void> {
    try {
      const r: DevicesResp = await Api.devices();
      this.devices = r.devices;
      this.requests = r.requests;
      this.msg = '';
    } catch (e) {
      this.msg = `读取设备失败：${(e as Error).message}`;
    }
  }

  private async approve(id: string): Promise<void> {
    this.busy = true;
    try {
      await Api.approveDevice(id);
      promptAction.showToast({ message: '已同意', duration: 1500 });
      await this.load();
    } catch (e) {
      this.msg = (e as Error).message;
    } finally {
      this.busy = false;
    }
  }

  private async reject(id: string): Promise<void> {
    this.busy = true;
    try {
      await Api.rejectDevice(id);
      await this.load();
    } catch (e) {
      this.msg = (e as Error).message;
    } finally {
      this.busy = false;
    }
  }

  private async revoke(id: string): Promise<void> {
    this.busy = true;
    try {
      await Api.revokeDevice(id);
      promptAction.showToast({ message: '已撤销该设备', duration: 1500 });
      await this.load();
    } catch (e) {
      this.msg = (e as Error).message;
    } finally {
      this.busy = false;
    }
  }

  private async registerSelf(): Promise<void> {
    this.busy = true;
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const did: string = await DeviceStatus.ensureDeviceId(ctx);
      // 上报「显示名」而不是出厂名：注册是按 deviceId upsert 覆盖 device_name，
      // 传出厂名会把用户改过的昵称盖回去。
      await DeviceName.load(ctx);
      await Api.registerDevice(did, DeviceName.display());
      promptAction.showToast({ message: '本机已登记', duration: 1500 });
      await this.load();
    } catch (e) {
      const msg: string = (e as Error).message;
      this.msg = msg;
      if (msg.indexOf('另一台手机') >= 0) {
        this.askRelogin(msg);
      }
    } finally {
      this.busy = false;
    }
  }

  /** 409：需要旧设备审批 —— 引导退出重登，走正常共享申请流程 */
  private async askRelogin(msg: string): Promise<void> {
    try {
      const r = await promptAction.showDialog({
        title: '需要旧设备审批',
        message: `${msg}\n\n退出后重新登录，旧设备会收到共享申请，由它同意后本机才能继续使用。`,
        buttons: [
          { text: '取消', color: '#666666' },
          { text: '退出并重登', color: T.primary }
        ]
      });
      if (r.index === 1) {
        await Api.logout();
        Session.clear();
        router.replaceUrl({ url: 'pages/Login' });
      }
    } catch (e) {
      // 用户取消
    }
  }

  private ago(ts: number): string {
    if (ts <= 0) {
      return '未知';
    }
    const sec: number = Math.floor((Date.now() - ts) / 1000);
    if (sec < 60) {
      return `${sec} 秒前`;
    }
    if (sec < 3600) {
      return `${Math.floor(sec / 60)} 分钟前`;
    }
    if (sec < 86400) {
      return `${Math.floor(sec / 3600)} 小时前`;
    }
    return `${Math.floor(sec / 86400)} 天前`;
  }

  /**
   * 页面转场：从右侧轻微推入并淡入，退场缩小淡出。
   * 用官方 pageTransition，路由栈和返回手势都不受影响。
   */
  pageTransition() {
    PageTransitionEnter({ duration: 260, curve: Curve.FastOutSlowIn })
      .opacity(0)
      .translate({ x: 24 })
    PageTransitionExit({ duration: 200, curve: Curve.FastOutSlowIn })
      .opacity(0)
      .scale({ x: 0.98, y: 0.98 })
  }

  build() {
    Column() {
      NavBar({ title: '设备管理' })

      Scroll() {
        Column({ space: 12 }) {
          if (this.msg.length > 0) {
            Text(this.msg)
              .fontSize(T.fsCaption)
              .fontColor(T.danger)
              .width('100%')
          }

          // 待审批
          if (this.requests.length > 0) {
            Text('待审批的设备')
              .fontSize(T.fsSection)
              .fontColor(T.textSecondary)
              .width('100%')
            ForEach(this.requests, (r: DeviceRequest) => {
              Column({ space: 8 }) {
                Text(r.deviceName)
                  .fontSize(T.fsBody)
                  .fontColor(T.textPrimary)
                  .width('100%')
                Text(`${r.platform} · 申请于 ${this.ago(r.createdAt)}`)
                  .fontSize(10)
                  .fontColor(T.textTertiary)
                  .width('100%')
                Row({ space: 10 }) {
                  Button('同意')
                    .layoutWeight(1)
                    .height(34)
                    .fontSize(13)
                    .backgroundColor(T.primary)
                    .fontColor(Color.White)
                    .enabled(!this.busy)
                    .onClick((): void => {
                      this.approve(r.id);
                    })
                  Button('拒绝')
                    .layoutWeight(1)
                    .height(34)
                    .fontSize(13)
                    .backgroundColor('#F2F3F7')
                    .fontColor(T.textSecondary)
                    .enabled(!this.busy)
                    .onClick((): void => {
                      this.reject(r.id);
                    })
                }
                .width('100%')
              }
              .width('100%')
              .padding(T.s16)
              .borderRadius(T.rCard)
              .backgroundColor(T.surface)
            }, (r: DeviceRequest) => r.id)
          }

          Text('已登录的设备')
            .fontSize(T.fsSection)
            .fontColor(T.textSecondary)
            .width('100%')
            .margin({ top: 6 })

          Button('登记本机为设备')
            .width('100%')
            .height(36)
            .fontSize(13)
            .backgroundColor(T.primarySoft)
            .fontColor(T.primary)
            .enabled(!this.busy)
            .onClick((): void => {
              this.registerSelf();
            })

          if (this.devices.length === 0) {
            Text('没有活跃设备（当前会话还没登记为设备）')
              .fontSize(T.fsCaption)
              .fontColor(T.textTertiary)
              .width('100%')
              .padding(T.s16)
              .borderRadius(T.rCard)
              .backgroundColor(T.surface)
          }

          ForEach(this.devices, (d: DeviceSession) => {
            Column({ space: 6 }) {
              Row() {
                Text(d.deviceName)
                  .fontSize(T.fsBody)
                  .fontWeight(FontWeight.Medium)
                  .fontColor(T.textPrimary)
                Text(d.role === 'owner' ? ' · 主设备' : ' · 共享设备')
                  .fontSize(T.fsCaption)
                  .fontColor(d.role === 'owner' ? T.primary : T.textTertiary)
                Blank()
                Text('撤销')
                  .fontSize(12)
                  .fontColor(T.danger)
                  .onClick((): void => {
                    this.revoke(d.id);
                  })
              }
              .width('100%')

              Text(`${d.platform} · 最后活跃 ${this.ago(d.lastSeenAt)}`)
                .fontSize(10)
                .fontColor(T.textTertiary)
                .width('100%')
            }
            .width('100%')
            .padding(T.s16)
            .borderRadius(T.rCard)
            .backgroundColor(T.surface)
          }, (d: DeviceSession) => d.id)

          Text('说明：撤销主设备会让它退回登录页；共享设备被撤销后实时连接会被服务端断开。')
            .fontSize(10)
            .fontColor(T.textTertiary)
            .width('100%')
            .margin({ top: 4 })

          Blank().height(30)
        }
        .padding({ left: 16, right: 16 })
      }
      .layoutWeight(1)
      .scrollBar(BarState.Off)
      .align(Alignment.TopStart)
    }
    .width('100%')
    .height('100%')
    .backgroundColor(T.bg)
  }
}
