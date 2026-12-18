import { promptAction } from '@kit.ArkUI';
import { common } from '@kit.AbilityKit';
import { Api } from '../net/Api';
import { ProfileUser, ProfileBody, StatusBody } from '../net/ApiModels';
import { Session } from '../store/Session';
import { ImageUtil } from '../core/ImageUtil';
import { NavBar } from '../components/NavBar';
import { T } from '../theme/Tokens';

@Entry
@Component
struct ProfilePage {
  @State name: string = '';
  @State bio: string = '';
  @State gender: string = '保密';
  @State region: string = '';
  @State account: string = '';
  @State statusText: string = '';
  @State retention: boolean = true;
  @State busy: boolean = false;
  @State msg: string = '';
  @State okMsg: string = '';
  @State avatar: string = '';
  @State avatarBusy: boolean = false;

  private genders: string[] = ['保密', '男', '女', '其他'];

  aboutToAppear(): void {
    this.load();
  }

  private async load(): Promise<void> {
    try {
      const u: ProfileUser = await Api.profile();
      this.name = u.name;
      this.bio = u.bio;
      this.region = u.region;
      this.account = u.account;
      this.statusText = u.statusText;
      this.avatar = u.avatar;
      this.retention = u.chatRetention;
      this.gender = u.gender.length > 0 ? u.gender : '保密';
    } catch (e) {
      this.msg = `读取资料失败：${(e as Error).message}`;
    }
  }

  private async save(): Promise<void> {
    if (this.busy) {
      return;
    }
    this.busy = true;
    this.msg = '';
    try {
      const body: ProfileBody = {
        name: this.name,
        gender: this.gender,
        region: this.region,
        bio: this.bio
      };
      const u: ProfileUser = await Api.updateProfile(body);
      Session.setUser({
        id: u.id,
        account: u.account,
        name: u.name
      });
      if (this.statusText.length > 0) {
        const st: StatusBody = { text: this.statusText, bg: '', expiresAt: 0 };
        await Api.updateStatus(st);
      }
      promptAction.showToast({ message: '已保存', duration: 1500 });
    } catch (e) {
      this.msg = (e as Error).message;
    } finally {
      this.busy = false;
    }
  }

  private async uploadAvatar(dataUrl: string): Promise<void> {
    const saved: string = await Api.updateAvatar(dataUrl);
    this.avatar = saved.length > 0 ? saved : dataUrl;
    this.msg = '';
    this.okMsg = `头像已更新（约 ${Math.round(dataUrl.length / 1024)} KB）`;
    promptAction.showToast({ message: '头像已更新', duration: 1500 });
  }

  private async pickAvatar(): Promise<void> {
    if (this.avatarBusy) {
      return;
    }
    this.avatarBusy = true;
    try {
      const dataUrl: string = await ImageUtil.pickAndEncode();
      if (dataUrl.length > 0) {
        await this.uploadAvatar(dataUrl);
      }
    } catch (e) {
      this.msg = `选择图片失败：${(e as Error).message}`;
    } finally {
      this.avatarBusy = false;
    }
  }

  /** 不开相册也能验证整条链路（压缩 → data URL → 上传） */
  private async useSampleAvatar(): Promise<void> {
    if (this.avatarBusy) {
      return;
    }
    this.avatarBusy = true;
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const dataUrl: string = await ImageUtil.sampleAvatar(ctx);
      await this.uploadAvatar(dataUrl);
    } catch (e) {
      this.msg = `示例头像失败：${(e as Error).message}`;
    } finally {
      this.avatarBusy = false;
    }
  }

  private async toggleRetention(on: boolean): Promise<void> {    try {
      const v: boolean = await Api.setChatRetention(on);
      this.retention = v;
    } catch (e) {
      this.msg = `设置失败：${(e as Error).message}`;
      this.retention = !on;
    }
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
      NavBar({ title: '个人资料' })

      Scroll() {
        Column({ space: 12 }) {
          Column({ space: 10 }) {
            Row({ space: 14 }) {
              if (this.avatar.length > 0) {
                Image(this.avatar)
                  .width(64)
                  .height(64)
                  .borderRadius(32)
                  .objectFit(ImageFit.Cover)
                  .backgroundColor('#F0F1F5')
              } else {
                Column() {
                  Text('无')
                    .fontSize(12)
                    .fontColor(T.textTertiary)
                }
                .width(64)
                .height(64)
                .borderRadius(32)
                .justifyContent(FlexAlign.Center)
                .backgroundColor('#F0F1F5')
              }

              Column({ space: 6 }) {
                Button(this.avatarBusy ? '处理中…' : '从相册选择')
                  .height(32)
                  .fontSize(12)
                  .backgroundColor(T.primarySoft)
                  .fontColor(T.primary)
                  .enabled(!this.avatarBusy)
                  .onClick((): void => {
                    this.pickAvatar();
                  })
                Text('用示例图测试上传')
                  .fontSize(10)
                  .fontColor(T.textTertiary)
                  .onClick((): void => {
                    this.useSampleAvatar();
                  })
              }
              .alignItems(HorizontalAlign.Start)
            }
            .width('100%')

            Text('名字')
              .fontSize(11)
              .fontColor(T.textTertiary)
              .width('100%')
            TextInput({ text: this.name })
              .height(44)
              .borderRadius(12)
              .backgroundColor(T.inputBg)
              .onChange((v: string): void => {
                this.name = v;
              })

            Text('性别')
              .fontSize(11)
              .fontColor(T.textTertiary)
              .width('100%')
            Flex({ wrap: FlexWrap.Wrap }) {
              ForEach(this.genders, (g: string) => {
                Text(g)
                  .fontSize(12)
                  .fontColor(this.gender === g ? Color.White : T.textSecondary)
                  .padding({ left: 14, right: 14, top: 7, bottom: 7 })
                  .margin({ right: 8, bottom: 6 })
                  .borderRadius(16)
                  .backgroundColor(this.gender === g ? T.primary : '#F0F1F5')
                  .onClick((): void => {
                    this.gender = g;
                  })
              }, (g: string) => g)
            }
            .width('100%')

            Text('地区')
              .fontSize(11)
              .fontColor(T.textTertiary)
              .width('100%')
            TextInput({ text: this.region })
              .height(44)
              .borderRadius(12)
              .backgroundColor(T.inputBg)
              .onChange((v: string): void => {
                this.region = v;
              })

            Text('签名')
              .fontSize(11)
              .fontColor(T.textTertiary)
              .width('100%')
            TextInput({ text: this.bio })
              .height(44)
              .borderRadius(12)
              .backgroundColor(T.inputBg)
              .onChange((v: string): void => {
                this.bio = v;
              })

            Text('状态')
              .fontSize(11)
              .fontColor(T.textTertiary)
              .width('100%')
            TextInput({ text: this.statusText })
              .height(44)
              .borderRadius(12)
              .backgroundColor(T.inputBg)
              .onChange((v: string): void => {
                this.statusText = v;
              })
          }
          .width('100%')
          .padding(T.s16)
          .borderRadius(T.rCard)
          .backgroundColor(T.surface)

          Column({ space: 8 }) {
            Row() {
              Column({ space: 3 }) {
                Text('聊天记录允许留存服务器')
                  .fontSize(T.fsBody)
                  .fontColor(T.textPrimary)
                Text('关闭后新消息只实时转发，不再存服务端')
                  .fontSize(10)
                  .fontColor(T.textTertiary)
              }
              .alignItems(HorizontalAlign.Start)
              .layoutWeight(1)
              Toggle({ type: ToggleType.Switch, isOn: this.retention })
                .onChange((on: boolean): void => {
                  this.toggleRetention(on);
                })
            }
            .width('100%')
          }
          .width('100%')
          .padding(T.s16)
          .borderRadius(T.rCard)
          .backgroundColor(T.surface)

          if (this.okMsg.length > 0) {
            Text(this.okMsg)
              .fontSize(T.fsCaption)
              .fontColor(T.success)
              .width('100%')
          }

          if (this.msg.length > 0) {
            Text(this.msg)
              .fontSize(T.fsCaption)
              .fontColor(T.danger)
              .width('100%')
          }

          Button(this.busy ? '保存中…' : '保存')
            .width('100%')
            .height(46)
            .borderRadius(23)
            .backgroundColor(T.primary)
            .fontColor(Color.White)
            .enabled(!this.busy)
            .onClick((): void => {
              this.save();
            })

          Text(`账号：${this.account}`)
            .fontSize(10)
            .fontColor(T.textTertiary)
            .width('100%')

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
