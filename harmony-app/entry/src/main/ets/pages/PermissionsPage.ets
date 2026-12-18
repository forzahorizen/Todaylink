import { common } from '@kit.AbilityKit';
import { Permissions } from '../core/Permissions';
import { NavBar } from '../components/NavBar';
import { T } from '../theme/Tokens';

/**
 * 权限状态页：逐项检查 + 申请，并说明「静默拒绝」这种机型行为。
 * 从首页/设置的权限入口进入。
 */
@Entry
@Component
struct PermissionsPage {
  @State locOk: boolean = false;
  @State locApproxOk: boolean = false;
  @State bgOk: boolean = false;
  @State motionOk: boolean = false;
  @State msg: string = '';
  private recheckDone: boolean = false;

  aboutToAppear(): void {
    this.refresh();
  }

  private async refresh(): Promise<void> {
    this.locOk = await Permissions.check('ohos.permission.LOCATION');
    this.locApproxOk = await Permissions.check('ohos.permission.APPROXIMATELY_LOCATION');
    this.bgOk = await Permissions.check('ohos.permission.LOCATION_IN_BACKGROUND');
    this.motionOk = await Permissions.check('ohos.permission.ACTIVITY_MOTION');

    // 全部未授权通常不是真的都没给，而是刚启动时权限管理器还没就绪 —— 稍后复核一次
    if (!this.locOk && !this.bgOk && !this.motionOk && !this.recheckDone) {
      this.recheckDone = true;
      setTimeout((): void => {
        this.refresh();
      }, 1200);
    }
  }

  private async requestFront(): Promise<void> {
    const ctx = getContext(this) as common.UIAbilityContext;
    const res: boolean[] = await Permissions.request(ctx, [
      'ohos.permission.LOCATION',
      'ohos.permission.APPROXIMATELY_LOCATION'
    ]);
    this.msg = res[0] ? '' : '位置权限未授予：部分机型不会弹窗，请到 设置 → 应用 → TodayLink → 权限 里手动开启';
    await this.refresh();
  }

  private async requestBackground(): Promise<void> {
    const ctx = getContext(this) as common.UIAbilityContext;
    const res: boolean[] = await Permissions.request(ctx, ['ohos.permission.LOCATION_IN_BACKGROUND']);
    this.msg = res[0] ? '' : '后台定位未授予：熄屏后可能停止记录，请在系统设置里选择「始终允许」';
    await this.refresh();
  }

  private async requestMotion(): Promise<void> {
    const ctx = getContext(this) as common.UIAbilityContext;
    const res: boolean[] = await Permissions.request(ctx, ['ohos.permission.ACTIVITY_MOTION']);
    this.msg = res[0] ? '' : '运动权限未授予：到达判定会退化为只看位移';
    await this.refresh();
  }

  @Builder
  row(title: string, detail: string, ok: boolean, onTap: () => void) {
    Column({ space: 6 }) {
      Row() {
        Rect()
          .width(8)
          .height(8)
          .radius(4)
          .fill(ok ? T.success : T.danger)
          .margin({ right: 8 })
        Text(title)
          .fontSize(T.fsBody)
          .fontColor(T.textPrimary)
        Blank()
        Text(ok ? '已授权' : '未授权')
          .fontSize(12)
          .fontColor(ok ? T.success : T.danger)
      }
      .width('100%')

      Text(detail)
        .fontSize(10)
        .fontColor(T.textTertiary)
        .width('100%')

      if (!ok) {
        Button('申请')
          .height(32)
          .fontSize(12)
          .backgroundColor(T.primarySoft)
          .fontColor(T.primary)
          .onClick((): void => {
            onTap();
          })
      }
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
    .padding(T.s16)
    .borderRadius(T.rCard)
    .backgroundColor(T.surface)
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
      NavBar({ title: '权限状态' })

      Scroll() {
        Column({ space: 12 }) {
          if (this.msg.length > 0) {
            Text(this.msg)
              .fontSize(T.fsCaption)
              .fontColor(T.danger)
              .width('100%')
          }

          this.row('定位（精确 + 模糊）', '共享位置需要；精确用于轨迹，模糊用于粗略位置',
            this.locOk && this.locApproxOk,
            (): void => {
              this.requestFront();
            })

          this.row('后台定位', '熄屏后继续记录位置。系统可能要求选择「始终允许」', this.bgOk,
            (): void => {
              this.requestBackground();
            })

          this.row('运动与健身（计步）', '判断「走没走动」，没有它到达判定会变钝', this.motionOk,
            (): void => {
              this.requestMotion();
            })

          Text('提示：鸿蒙部分机型对权限请求会「静默拒绝」（不弹窗直接返回拒绝），' +
            '遇到这种情况只能去系统设置里手动开启。')
            .fontSize(10)
            .fontColor(T.textTertiary)
            .width('100%')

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
