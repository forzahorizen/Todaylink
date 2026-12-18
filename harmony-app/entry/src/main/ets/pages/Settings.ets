import { router } from '@kit.ArkUI';
import { common } from '@kit.AbilityKit';
import { promptAction } from '@kit.ArkUI';
import { NavBar } from '../components/NavBar';
import { T } from '../theme/Tokens';
import { TrackSettings, PRESET_POWER, PRESET_BALANCED, PRESET_HIGH } from '../core/TrackSettings';
import { Notifier } from '../core/Notifier';
import { AppVersion } from '../core/AppVersion';
import { Caps } from '../core/Caps';
import { UpdateChecker, UpdateInfo } from '../core/UpdateChecker';
import { ServerConfig } from '../core/ServerConfig';

@Entry
@Component
struct SettingsPage {
  @State preset: string = PRESET_BALANCED;
  @State appVer: string = AppVersion.displayV();
  @State checking: boolean = false;
  @State serverUrl: string = '';

  aboutToAppear(): void {
    this.load();
  }

  private async load(): Promise<void> {
    const ctx = getContext(this) as common.UIAbilityContext;
    this.preset = await TrackSettings.load(ctx);
    this.serverUrl = ServerConfig.get();
  }

  private async pick(p: string): Promise<void> {
    const ctx = getContext(this) as common.UIAbilityContext;
    this.preset = p;
    await TrackSettings.save(ctx, p);
  }

  /** 手动检查更新：清单地址来自服务端下发的 updateBase，不在包里写死 */
  private async checkUpdate(): Promise<void> {
    if (this.checking) {
      return;
    }
    this.checking = true;
    try {
      const info: UpdateInfo = await UpdateChecker.check();
      if (!info.ok) {
        promptAction.showToast({ message: info.message, duration: 2500 });
        return;
      }
      if (!info.available) {
        promptAction.showToast({ message: `已是最新版本 ${AppVersion.displayV()}`, duration: 2000 });
        return;
      }
      const notes: string = info.notes.length > 0 ? `· ${info.notes.join('\n· ')}` : '（这次没有写更新说明）';
      const r = await promptAction.showDialog({
        title: `发现新版本 ${AppVersion.withV(info.versionName)}`,
        message: `当前 ${AppVersion.displayV()} → ${AppVersion.withV(info.versionName)}\n\n${notes}`,
        buttons: [
          { text: '稍后', color: '#666666' },
          { text: '去下载', color: T.primary }
        ]
      });
      if (r.index === 1) {
        if (info.url.length > 0) {
          this.openUrl(info.url);
        } else {
          // 清单里 versionCode 说「有新版本」但没给下载地址：不要静默，否则用户以为按钮坏了
          promptAction.showToast({ message: '清单里没有下载地址', duration: 2500 });
        }
      }
    } catch (e) {
      // 用户取消弹窗
    } finally {
      this.checking = false;
    }
  }

  /** HAP 不能在应用内自装，交给浏览器下载，装的时候系统会校验签名 */
  private openUrl(url: string): void {
    const ctx = getContext(this) as common.UIAbilityContext;
    ctx.startAbility({ action: 'ohos.want.action.viewData', uri: url }).catch((e: Error): void => {
      promptAction.showToast({ message: `打不开下载页：${e.message}`, duration: 2500 });
    });
  }

  private updateHint(): string {
    const last: UpdateInfo | undefined = UpdateChecker.last;
    if (last !== undefined && last.ok && last.available) {
      return `可更新到 ${AppVersion.withV(last.versionName)}`;
    }
    if (Caps.updateBase.length === 0) {
      return '服务端未下发更新地址';
    }
    return last !== undefined && last.ok ? '已是最新版本' : '点右侧检查';
  }





  @Builder
  presetRow(p: string) {
    Row() {
      Column({ space: 3 }) {
        Text(TrackSettings.label(p))
          .fontSize(T.fsBody)
          .fontColor(this.preset === p ? T.primary : T.textPrimary)
        Text(TrackSettings.detail(p))
          .fontSize(10)
          .fontColor(T.textTertiary)
      }
      .alignItems(HorizontalAlign.Start)
      .layoutWeight(1)

      if (this.preset === p) {
        Text('✓')
          .fontSize(16)
          .fontColor(T.primary)
      }
    }
    .width('100%')
    .padding({ top: 10, bottom: 10 })
    .onClick((): void => {
      this.pick(p);
    })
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
      NavBar({ title: '设置' })

      Scroll() {
        Column({ space: 12 }) {
          Column({ space: 4 }) {
            Text('定位档位')
              .fontSize(T.fsSection)
              .fontColor(T.textSecondary)
              .width('100%')
            this.presetRow(PRESET_POWER)
            Divider().color(T.divider)
            this.presetRow(PRESET_BALANCED)
            Divider().color(T.divider)
            this.presetRow(PRESET_HIGH)
            Text('改动在下次「开始共享」时生效')
              .fontSize(10)
              .fontColor(T.textTertiary)
              .width('100%')
              .margin({ top: 6 })
          }
          .width('100%')
          .alignItems(HorizontalAlign.Start)
          .padding(T.s16)
          .borderRadius(T.rCard)
          .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })

          Row() {
            Text('权限状态')
              .fontSize(T.fsBody)
              .fontColor(T.textPrimary)
            Blank()
            Text('查看 ›')
              .fontSize(12)
              .fontColor(T.primary)
          }
          .width('100%')
          .padding(T.s16)
          .borderRadius(T.rCard)
          .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })
          .onClick((): void => {
            router.pushUrl({ url: 'pages/PermissionsPage' });
          })

          Column({ space: 6 }) {
            Row() {
              Text('通知')
                .fontSize(T.fsBody)
                .fontColor(T.textPrimary)
              Blank()
              Text(Notifier.isEnabled() ? '已开启' : '未开启')
                .fontSize(12)
                .fontColor(Notifier.isEnabled() ? T.success : T.textTertiary)
            }
            .width('100%')
            Text('在应用运行时，新消息和设备登录请求会用系统通知提醒。应用退到后台时鸿蒙会断开实时连接，' +
              '真正「杀掉也能收」需要 Push Kit（要 AGC 配置 + 服务器发推送）')
              .fontSize(10)
              .fontColor(T.textTertiary)
              .width('100%')
            Text('发一条测试通知')
              .fontSize(12)
              .fontColor(T.primary)
              .onClick((): void => {
                Notifier.notify('TodayLink 测试通知', '能看到这条，说明通知可用');
                promptAction.showToast({ message: '已发送，下拉通知栏看看', duration: 2000 });
              })
            Text('模拟两条聊天消息（验证合并）')
              .fontSize(12)
              .fontColor(T.primary)
              .onClick((): void => {
                Notifier.chatMessage('测试', '第一条模拟消息', 'chat', `test-${Date.now()}-1`);
                Notifier.chatMessage('测试', '第二条模拟消息', 'chat', `test-${Date.now()}-2`);
                promptAction.showToast({ message: '已发送两条，应合并成一条', duration: 2000 });
              })
          }
          .width('100%')
          .alignItems(HorizontalAlign.Start)
          .padding(T.s16)
          .borderRadius(T.rCard)
          .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })

          Column({ space: 6 }) {
            Row() {
              Text('服务器地址')
                .fontSize(T.fsBody)
                .fontColor(T.textPrimary)
              Blank()
              Text('更改 ›')
                .fontSize(12)
                .fontColor(T.primary)
            }
            .width('100%')
            .onClick((): void => {
              // 走登录页的「填地址」那屏：测试连接通过才覆盖，不会存坏地址
              router.pushUrl({ url: 'pages/Login', params: { editServer: true } });
            })
            Text(this.serverUrl.length > 0 ? this.serverUrl : '未设置')
              .fontSize(10)
              .fontColor(T.textTertiary)
              .width('100%')
          }
          .width('100%')
          .alignItems(HorizontalAlign.Start)
          .padding(T.s16)
          .borderRadius(T.rCard)
          .backgroundColor(T.cardGlass)
          .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })

          Column({ space: 6 }) {
            Row() {
              Text('版本')
                .fontSize(T.fsBody)
                .fontColor(T.textPrimary)
              Blank()
              Text(this.appVer)
                .fontSize(12)
                .fontColor(T.textSecondary)
            }
            .width('100%')

            Row() {
              Text(this.updateHint())
                .fontSize(10)
                .fontColor(UpdateChecker.last !== undefined && UpdateChecker.last.available
                  ? T.primary : T.textTertiary)
                .layoutWeight(1)
              Text(this.checking ? '检查中…' : '检查更新')
                .fontSize(12)
                .fontColor(this.checking ? T.textTertiary : T.primary)
                .onClick((): void => {
                  if (!this.checking) {
                    this.checkUpdate();
                  }
                })
            }
            .width('100%')

            Text(Caps.serverVersion.length > 0 ? `服务端 v${Caps.serverVersion}` : '服务端版本未读取')
              .fontSize(10)
              .fontColor(T.textTertiary)
              .width('100%')
          }
          .width('100%')
          .alignItems(HorizontalAlign.Start)
          .padding(T.s16)
          .borderRadius(T.rCard)
          .backgroundColor(T.cardGlass)
          .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })

          Blank().height(30)
        }
        .padding({ left: 16, right: 16 })
      }
      .layoutWeight(1)
      .scrollBar(BarState.Off)
      // 内容铺到屏幕底：手势条区域背景透明后，内容要一直延伸下去，
      // 手势条才会浮在内容上（和首页一致）
      .expandSafeArea([SafeAreaType.SYSTEM], [SafeAreaEdge.BOTTOM])
    }
    .width('100%')
    .height('100%')
    .backgroundColor(T.bg)
    // 页面底色也要铺到屏幕底，否则手势条那 32vp 露出的是窗口底色（#F0F5FD），
    // 和页面 #F6F8FB 有色差，看起来就是底部一条带
    .expandSafeArea([SafeAreaType.SYSTEM], [SafeAreaEdge.BOTTOM])
  }
}
