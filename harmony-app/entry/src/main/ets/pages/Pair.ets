import { promptAction } from '@kit.ArkUI';
import { Api } from '../net/Api';
import { Pair, Consent } from '../net/ApiModels';
import { NavBar } from '../components/NavBar';
import { T } from '../theme/Tokens';

@Entry
@Component
struct PairPage {
  @State pairs: Pair[] = [];
  @State code: string = '';
  @State codeLeft: string = '';
  @State inputCode: string = '';
  @State busy: boolean = false;
  @State msg: string = '';

  private ticker: number = -1;
  private expiresAt: number = 0;

  aboutToAppear(): void {
    this.reload();
    this.ticker = setInterval((): void => {
      this.tickCode();
    }, 1000);
  }

  aboutToDisappear(): void {
    if (this.ticker >= 0) {
      clearInterval(this.ticker);
      this.ticker = -1;
    }
  }

  private tickCode(): void {
    if (this.expiresAt <= 0) {
      this.codeLeft = '';
      return;
    }
    const left: number = Math.floor((this.expiresAt - Date.now()) / 1000);
    if (left <= 0) {
      this.codeLeft = '已过期';
      return;
    }
    const m: number = Math.floor(left / 60);
    const s: number = left % 60;
    this.codeLeft = `${m}:${s < 10 ? '0' : ''}${s}`;
  }

  private async reload(): Promise<void> {
    try {
      this.pairs = await Api.pairs();
    } catch (e) {
      this.msg = `加载配对失败：${(e as Error).message}`;
    }
  }

  private async genCode(): Promise<void> {
    if (this.busy) {
      return;
    }
    this.busy = true;
    this.msg = '';
    try {
      const r = await Api.createCode();
      this.code = r.code;
      this.expiresAt = r.expiresAt;
      this.tickCode();
    } catch (e) {
      this.msg = (e as Error).message;
    } finally {
      this.busy = false;
    }
  }

  private async redeem(): Promise<void> {
    if (this.busy) {
      return;
    }
    if (this.inputCode.length !== 6) {
      this.msg = '配对码是 6 位数字';
      return;
    }
    this.busy = true;
    this.msg = '';
    try {
      await Api.redeem(this.inputCode);
      this.inputCode = '';
      promptAction.showToast({ message: '配对成功', duration: 1500 });
      await this.reload();
    } catch (e) {
      this.msg = (e as Error).message;
    } finally {
      this.busy = false;
    }
  }

  private async toggle(pair: Pair, which: string): Promise<void> {
    const c: Consent = {
      location: pair.myConsent.location,
      device: pair.myConsent.device,
      usage: pair.myConsent.usage,
      calls: pair.myConsent.calls
    };
    if (which === 'location') {
      c.location = !c.location;
    } else if (which === 'device') {
      c.device = !c.device;
    } else if (which === 'usage') {
      c.usage = !c.usage;
    } else {
      c.calls = !c.calls;
    }
    try {
      await Api.setConsent(pair.id, c);
      await this.reload();
    } catch (e) {
      this.msg = `授权失败：${(e as Error).message}`;
    }
  }

  private async unpair(pair: Pair): Promise<void> {
    try {
      await Api.unpair(pair.id);
      await this.reload();
    } catch (e) {
      this.msg = `解除失败：${(e as Error).message}`;
    }
  }

  @Builder
  consentRow(label: string, on: boolean, onTap: () => void) {
    Row() {
      Text(label)
        .fontSize(13)
        .fontColor(T.textSecondary)
      Blank()
      Text(on ? '已授权' : '未授权')
        .fontSize(12)
        .fontColor(on ? T.success : T.textTertiary)
      Toggle({ type: ToggleType.Switch, isOn: on })
        .onChange((): void => {
          onTap();
        })
    }
    .width('100%')
    .padding({ top: 8, bottom: 8 })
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
      NavBar({ title: '配对与授权' })

      Scroll() {
        Column({ space: 12 }) {
          // 我的配对码
          Column({ space: 10 }) {
            Text('我的配对码')
              .fontSize(T.fsSection)
              .fontColor(T.textSecondary)
              .width('100%')
            if (this.code.length > 0) {
              Text(this.code)
                .fontSize(34)
                .fontWeight(FontWeight.Bold)
                .fontColor(T.primary)
                .letterSpacing(6)
              Text(this.codeLeft.length > 0 ? `有效期剩余 ${this.codeLeft}` : '')
                .fontSize(T.fsCaption)
                .fontColor(T.textTertiary)
            } else {
              Text('生成后让对方在「输入对方码」里填写')
                .fontSize(T.fsCaption)
                .fontColor(T.textTertiary)
                .width('100%')
            }
            Button(this.code.length > 0 ? '重新生成' : '生成配对码')
              .width('100%')
              .height(40)
              .backgroundColor(T.primary)
              .fontColor(Color.White)
              .enabled(!this.busy)
              .onClick((): void => {
                this.genCode();
              })
          }
          .width('100%')
          .alignItems(HorizontalAlign.Start)
          .padding(T.s16)
          .borderRadius(T.rCard)
          .backgroundColor(T.surface)

          // 输入对方码
          Column({ space: 10 }) {
            Text('输入对方的配对码')
              .fontSize(T.fsSection)
              .fontColor(T.textSecondary)
              .width('100%')
            TextInput({ text: this.inputCode, placeholder: '6 位数字' })
              .type(InputType.Number)
              .maxLength(6)
              .height(46)
              .borderRadius(12)
              .backgroundColor(T.inputBg)
              .onChange((v: string): void => {
                this.inputCode = v;
              })
            Button('配对')
              .width('100%')
              .height(40)
              .backgroundColor(T.primarySoft)
              .fontColor(T.primary)
              .enabled(!this.busy)
              .onClick((): void => {
                this.redeem();
              })
          }
          .width('100%')
          .alignItems(HorizontalAlign.Start)
          .padding(T.s16)
          .borderRadius(T.rCard)
          .backgroundColor(T.surface)

          if (this.msg.length > 0) {
            Text(this.msg)
              .fontSize(T.fsCaption)
              .fontColor(T.danger)
              .width('100%')
          }

          // 已配对
          Text('已配对')
            .fontSize(T.fsSection)
            .fontColor(T.textTertiary)
            .width('100%')
            .margin({ top: 8 })

          if (this.pairs.length === 0) {
            Text('还没有配对')
              .fontSize(T.fsCaption)
              .fontColor(T.textTertiary)
              .width('100%')
              .padding(T.s16)
              .borderRadius(T.rCard)
              .backgroundColor(T.surface)
          }

          ForEach(this.pairs, (p: Pair) => {
            Column({ space: 8 }) {
              Row() {
                Text(p.partner.name.length > 0 ? p.partner.name : p.partner.account)
                  .fontSize(T.fsBody)
                  .fontWeight(FontWeight.Medium)
                  .fontColor(T.textPrimary)
                Text(p.role === 'guardian' ? ' · 我在守护' : ' · 被守护')
                  .fontSize(T.fsCaption)
                  .fontColor(T.textTertiary)
                Blank()
                Text('解除')
                  .fontSize(12)
                  .fontColor(T.danger)
                  .onClick((): void => {
                    this.unpair(p);
                  })
              }
              .width('100%')

              Text('我共享给对方的内容')
                .fontSize(11)
                .fontColor(T.textTertiary)
                .width('100%')

              this.consentRow('位置', p.myConsent.location, (): void => {
                this.toggle(p, 'location');
              })
              this.consentRow('设备状态', p.myConsent.device, (): void => {
                this.toggle(p, 'device');
              })
              this.consentRow('使用情况', p.myConsent.usage, (): void => {
                this.toggle(p, 'usage');
              })
              this.consentRow('通话统计', p.myConsent.calls, (): void => {
                this.toggle(p, 'calls');
              })
            }
            .width('100%')
            .padding(T.s16)
            .borderRadius(T.rCard)
            .backgroundColor(T.surface)
          }, (p: Pair) => `${p.id}_${p.myConsent.location}_${p.myConsent.device}_${p.myConsent.usage}_${p.myConsent.calls}`)

          Blank().height(30)
        }
        .padding({ left: 16, right: 16 })
      }
      .layoutWeight(1)
      .scrollBar(BarState.Off)
    }
    .width('100%')
    .height('100%')
    .backgroundColor(T.bg)
  }
}
