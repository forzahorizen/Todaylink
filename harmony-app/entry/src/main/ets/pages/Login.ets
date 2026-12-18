import { router, promptAction } from '@kit.ArkUI';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { window } from '@kit.ArkUI';
import { preferences } from '@kit.ArkData';
import { common } from '@kit.AbilityKit';
import { deviceInfo } from '@kit.BasicServicesKit';
import { Api } from '../net/Api';
import { Session } from '../store/Session';
import { DeviceStatus } from '../track/DeviceStatus';
import { LoginResult, RequestStatusResp, HealthResp } from '../net/ApiModels';
import { T } from '../theme/Tokens';
import { ServerConfig } from '../core/ServerConfig';

const KEY_ACCOUNT: string = 'lastAccount';

/** 两屏：首次使用先填服务器地址并探活，通过后才进登录表单 */
const STAGE_SERVER: string = 'server';
const STAGE_LOGIN: string = 'login';

/** 从设置页「更改服务器地址」push 进来时带的参数 */
interface LoginParams {
  editServer?: boolean;
}

@Entry
@Component
struct Login {
  @State account: string = '';
  /** 服务器地址（用户可填，探活通过才落盘） */
  @State serverUrl: string = '';
  @State password: string = '';
  /** 换设备人机验证：服务端给一道算术题，答对才发 token（1.5.7） */
  @State verifyQuestion: string = '';
  @State verifyAnswer: string = '';
  @State verifyOnline: string = '';
  private challengeId: string = '';
  @State loading: boolean = false;
  @State testing: boolean = false;
  /** server = 填地址；login = 账号密码 */
  @State stage: string = STAGE_LOGIN;
  /** 探活成功后的一行回执（切到登录页也保留，方便确认连的是哪台） */
  @State serverOkText: string = '';
  @State error: string = '';
  @State waitText: string = '';
  private cancelWait: boolean = false;
  /**
   * 从设置页「服务器地址 → 更改」进来的：只改地址，改完返回，
   * 不要求重新登录（已经登录的会话还在）。
   */
  private editMode: boolean = false;

  /** 登录页也要把状态栏/导航条/窗口底色刷成页面色，否则上下露一条别的颜色 */
  private syncChrome(): void {
    const chrome: string = T.bg;
    try {
      window.getLastWindow(getContext(this)).then((win: window.Window) => {
        win.setWindowBackgroundColor(chrome);
        win.setWindowSystemBarProperties({
          statusBarColor: chrome,
          navigationBarColor: chrome,
          statusBarContentColor: T.sysBarText,
          navigationBarContentColor: T.sysBarText
        });
      }).catch((): void => {
        // 忽略
      });
    } catch (e) {
      // 忽略
    }
  }

  aboutToAppear(): void {
    this.syncChrome();
    try {
      const p: LoginParams = router.getParams() as LoginParams;
      this.editMode = p !== undefined && p !== null && p.editServer === true;
    } catch (e) {
      this.editMode = false;
    }
    this.loadServer();
    this.loadAccount();
  }

  private async loadAccount(): Promise<void> {
    try {
      const store = await preferences.getPreferences(getContext(this), 'todaylink');
      const a = await store.get(KEY_ACCOUNT, '') as string;
      if (a.length > 0) {
        this.account = a;
      }
    } catch (e) {
      // 读不到就算了
    }
  }

  private async saveAccount(): Promise<void> {
    try {
      const store = await preferences.getPreferences(getContext(this), 'todaylink');
      await store.put(KEY_ACCOUNT, this.account);
      await store.flush();
    } catch (e) {
      // 忽略
    }
  }

  private async saveUid(uid: string): Promise<void> {
    try {
      const st = await preferences.getPreferences(getContext(this), 'todaylink');
      await st.put('uid', uid);
      await st.flush();
    } catch (e) {
      // 忽略
    }
  }

  /**
   * 启动时只有「已经存过地址」才直接进登录页；
   * 没存过就停在填地址那屏 —— 安装包里不再内置任何服务器地址。
   */
  private async loadServer(): Promise<void> {
    try {
      await ServerConfig.load(getContext(this) as common.UIAbilityContext);
      this.serverUrl = ServerConfig.get();
    } catch (e) {
      this.serverUrl = ServerConfig.DEFAULT;
    }
    this.stage = this.editMode || this.serverUrl.length === 0 ? STAGE_SERVER : STAGE_LOGIN;
  }

  /** 测试连接：GET /api/health 探活，成功才保存地址并进登录页 */
  private async testServer(): Promise<void> {
    if (this.testing) {
      return;
    }
    const url: string = ServerConfig.normalize(this.serverUrl);
    if (url.length === 0) {
      this.error = '请填写服务器地址';
      return;
    }
    this.testing = true;
    this.error = '';
    this.serverOkText = '';
    try {
      const h: HealthResp = await Api.healthAt(url);
      await ServerConfig.save(getContext(this) as common.UIAbilityContext, url);
      this.serverUrl = ServerConfig.get();
      this.clearChallenge();
      const ver: string = h.version !== undefined && h.version.length > 0 ? h.version : '未知版本';
      this.serverOkText = `已连接 · 服务端 v${ver} · proto ${h.proto}`;
      if (this.editMode) {
        // 只改地址：会话还在，直接回设置页（但换了服务器等于换了账号体系，
        // 继续用旧 token 会 401，上层会自己退回登录页）
        promptAction.showToast({ message: '服务器地址已更新', duration: 1500 });
        router.back();
        return;
      }
      this.stage = STAGE_LOGIN;
    } catch (e) {
      // 失败不保存：地址留着方便改，但不会写进 preferences
      this.error = `连不上：${(e as Error).message}`;
    } finally {
      this.testing = false;
    }
  }

  /** 账号 / 密码改了，旧题不再对应这套凭据：清掉重来（下次点登录会重新取题） */
  private clearChallenge(): void {
    if (this.verifyQuestion.length > 0) {
      this.challengeId = '';
      this.verifyQuestion = '';
      this.verifyOnline = '';
      this.verifyAnswer = '';
    }
  }

  private async doLogin(): Promise<void> {
    if (this.loading) {
      return;
    }
    if (this.account.length === 0 || this.password.length === 0) {
      this.error = '请填写账号和密码';
      return;
    }
    const url: string = ServerConfig.normalize(this.serverUrl);
    if (url.length === 0) {
      this.stage = STAGE_SERVER;
      this.error = '请先填写服务器地址';
      return;
    }
    if (!url.startsWith('https://') && !url.startsWith('http://')) {
      this.error = '服务器地址要以 https:// 开头';
      return;
    }
    await ServerConfig.save(getContext(this) as common.UIAbilityContext, url);
    this.serverUrl = ServerConfig.get();
    this.loading = true;
    this.error = '';
    this.waitText = '';
    this.cancelWait = false;
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const did: string = await DeviceStatus.ensureDeviceId(ctx);
      const devName: string = `${deviceInfo.brand} ${deviceInfo.productModel}`;
      hilog.info(0x0000, 'TodayLink', 'login try: did=%{public}s name=%{public}s',
        did.length > 10 ? did.slice(0, 10) : did, devName);
      let r: LoginResult;
      if (this.verifyQuestion.length > 0) {
        // 界面上已经有题：走 /api/auth/login/verify 交答案（服务端要求数字）
        const raw: string = this.verifyAnswer.trim();
        // 空串的 Number('') 是 0，是有限数：不先挡住的话会把空答案当 0 发给服务端
        if (raw.length === 0 || !/^-?\d+$/.test(raw)) {
          this.error = '请填写题目答案（数字）';
          return;
        }
        const ans: number = Number(raw);
        try {
          r = await Api.loginVerify(this.account, this.password, did, devName, this.challengeId, ans);
        } catch (e) {
          const m: string = (e as Error).message;
          // 题目失效 / 过期 / 错满 3 次：重取一道，省得用户再点一次「登录」
          if (m.indexOf('失效') >= 0 || m.indexOf('过期') >= 0 || m.indexOf('重新获取') >= 0) {
            r = await Api.login(this.account, this.password, did, devName);
          } else {
            throw new Error(m);
          }
        }
      } else {
        r = await Api.login(this.account, this.password, did, devName);
      }

      if (r.pending) {
        // 账号已在主设备上使用：需要主设备同意，这里等它
        this.waitText = r.message;
        await this.waitForApproval(r.requestId, r.requestSecret);
        this.waitText = '';
      }

      if (r.needVerify) {
        // 服务端回了题目：把题挂到界面上，用户答完再提交一次（带 challengeId）
        this.challengeId = r.challengeId;
        this.verifyQuestion = r.question;
        this.verifyOnline = r.onlineName;
        this.verifyAnswer = '';
        return;
      }

      // 登录成功：清掉验证态
      this.challengeId = '';
      this.verifyQuestion = '';
      this.verifyOnline = '';
      this.verifyAnswer = '';
      await this.enterHome();
    } catch (e) {
      this.waitText = '';
      this.error = (e as Error).message;
    } finally {
      this.loading = false;
    }
  }

  /** 拿到 token 之后的收尾 */
  private async enterHome(): Promise<void> {
    const me = await Api.me();
    if (!me.ok) {
      throw new Error('登录后校验失败');
    }
    await this.saveUid(me.user !== undefined ? me.user.id : '');

    Session.setUser(me.user);
    await this.saveAccount();
    // 顺手刷一次能力位与更新地址（不阻塞进主页）
    Api.health().catch((): void => {});
    promptAction.showToast({ message: `欢迎，${me.user !== undefined ? me.user.name : ''}`, duration: 1500 });
    router.replaceUrl({ url: 'pages/Index' });
  }

  /** 轮询绑定申请状态；approved 时 token 已被 Api 层落到本地 */
  private async waitForApproval(requestId: string, secret: string): Promise<void> {
    for (let i = 0; i < 40; i++) {
      await Login.sleep(3000);
      if (this.cancelWait) {
        throw new Error('已取消，可重新登录');
      }
      const st: RequestStatusResp = await Api.requestStatus(requestId, secret);
      if (st.status === 'approved') {
        return;
      }
      if (st.status === 'rejected') {
        throw new Error('原手机拒绝了本次登录');
      }
      if (st.status === 'expired') {
        throw new Error('申请已过期，请重新登录');
      }
    }
    throw new Error('等待超时，请让原手机确认后重试');
  }

  private static sleep(ms: number): Promise<void> {
    return new Promise<void>((resolve: () => void): void => {
      setTimeout(resolve, ms);
    });
  }

  /** 登录页顶部那行「服务器 · 更改」：明确当前连的是哪台，别连错也不知道 */
  @Builder
  serverLine() {
    Row({ space: 6 }) {
      Text(`服务器 ${this.serverUrl}`)
        .fontSize(10)
        .fontColor(T.textTertiary)
        .maxLines(1)
        .textOverflow({ overflow: TextOverflow.Ellipsis })
        .layoutWeight(1)
      Text('更改')
        .fontSize(11)
        .fontColor(T.primary)
        .onClick((): void => {
          this.stage = STAGE_SERVER;
          this.error = '';
        })
    }
    .width('100%')
    .margin({ bottom: 4 })
  }

  /**
   * 页面转场：从右侧轻微推入并淡入，退场缩小淡出。
   * 设置里改服务器会跳到这里，和其余二级页保持一致。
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
      Column({ space: 8 }) {
        Text('TodayLink')
          .fontSize(32)
          .fontWeight(FontWeight.Bold)
          .fontColor(T.textPrimary)
        Text(this.stage === STAGE_SERVER
          ? (this.editMode ? '更改服务器地址' : '先填写服务器地址')
          : '把今天的位置，留给在意的人')
          .fontSize(T.fsCaption)
          .fontColor(T.textTertiary)
      }
      .alignItems(HorizontalAlign.Start)
      .width('100%')
      .margin({ top: 96, bottom: 40 })

      Column({ space: 12 }) {
        if (this.stage === STAGE_SERVER) {
          Text('服务器地址')
            .fontSize(T.fsCaption)
            .fontColor(T.textSecondary)
            .width('100%')
          TextInput({ text: this.serverUrl, placeholder: 'https://your-server.example.com' })
            .height(50)
            .borderRadius(14)
            .backgroundColor(T.surface)
            .type(InputType.Normal)
            .onChange((v: string): void => {
              this.serverUrl = v;
              this.error = '';
            })
            .onSubmit((): void => {
              this.testServer();
            })
          Text('只保存到本机，不会写进安装包或日志。点「测试连接」通过后才会保存。')
            .fontSize(10)
            .fontColor(T.textTertiary)
            .width('100%')

          if (this.error.length > 0) {
            Text(this.error)
              .fontSize(T.fsCaption)
              .fontColor(T.danger)
              .width('100%')
          }

          Button(this.testing ? '连接中…' : '测试连接')
            .width('100%')
            .height(50)
            .borderRadius(25)
            .backgroundColor(T.primary)
            .fontColor(Color.White)
            .enabled(!this.testing)
            .onClick((): void => {
              this.testServer();
            })
        } else {
          this.serverLine()

          if (this.serverOkText.length > 0) {
            Text(this.serverOkText)
              .fontSize(10)
              .fontColor(T.success)
              .width('100%')
          }

          TextInput({ text: this.account, placeholder: '账号' })
            .height(50)
            .borderRadius(14)
            .backgroundColor(T.surface)
            .onChange((v: string): void => {
              this.account = v;
              this.error = '';
              this.clearChallenge();
            })

          TextInput({ text: this.password, placeholder: '密码' })
            .type(InputType.Password)
            .height(50)
            .borderRadius(14)
            .backgroundColor(T.surface)
            .onChange((v: string): void => {
              this.password = v;
              this.error = '';
              this.clearChallenge();
            })

          if (this.verifyQuestion.length > 0) {
            Column({ space: 8 }) {
              Text(this.verifyOnline.length > 0
                ? `账号正在「${this.verifyOnline}」上使用`
                : '账号正在另一台设备上使用')
                .fontSize(13)
                .fontWeight(FontWeight.Medium)
                .fontColor(T.textPrimary)
                .width('100%')
              Text(`请回答：${this.verifyQuestion}`)
                .fontSize(T.fsCaption)
                .fontColor(T.textSecondary)
                .width('100%')
              TextInput({ text: this.verifyAnswer, placeholder: '答案' })
                .type(InputType.Number)
                .height(46)
                .borderRadius(12)
                .backgroundColor(T.bg)
                .onChange((v: string): void => {
                  this.verifyAnswer = v;
                  this.error = '';
                })
                .onSubmit((): void => {
                  this.doLogin();
                })
              Text('答对即可接手登录，题目 5 分钟内有效')
                .fontSize(10)
                .fontColor(T.textTertiary)
                .width('100%')
            }
            .width('100%')
            .alignItems(HorizontalAlign.Start)
            .padding(14)
            .borderRadius(14)
            .backgroundColor('#FFF7E6')
          }

          if (this.waitText.length > 0) {
            Column({ space: 8 }) {
              Row({ space: 8 }) {
                LoadingProgress()
                  .width(20)
                  .height(20)
                  .color(T.primary)
                Text('等待原手机确认')
                  .fontSize(13)
                  .fontWeight(FontWeight.Medium)
                  .fontColor(T.textPrimary)
              }
              .width('100%')
              Text(this.waitText)
                .fontSize(T.fsCaption)
                .fontColor(T.textSecondary)
                .width('100%')
              Text('在原手机「设备管理」里同意后，这里会自动进入')
                .fontSize(10)
                .fontColor(T.textTertiary)
                .width('100%')
              Text('取消')
                .fontSize(12)
                .fontColor(T.danger)
                .onClick((): void => {
                  this.cancelWait = true;
                })
            }
            .width('100%')
            .alignItems(HorizontalAlign.Start)
            .padding(14)
            .borderRadius(14)
            .backgroundColor('#FFF7E6')
          }

          if (this.error.length > 0) {
            Text(this.error)
              .fontSize(T.fsCaption)
              .fontColor(T.danger)
              .width('100%')
          }

          Button(this.loading ? '登录中…' : (this.verifyQuestion.length > 0 ? '验证并登录' : '登录'))
            .width('100%')
            .height(50)
            .borderRadius(25)
            .backgroundColor(T.primary)
            .fontColor(Color.White)
            .enabled(!this.loading)
            .onClick((): void => {
              this.doLogin();
            })

          // 服务端 1.3.0 起关闭了注册（ALLOW_REGISTRATION=false），
          // 所以界面上干脆不提供入口，只说明账号从哪来
          Text('账号由管理员开通，客户端不提供注册')
            .fontSize(10)
            .fontColor(T.textTertiary)
            .width('100%')
            .textAlign(TextAlign.Center)
        }
      }
      .width('100%')

      Blank()

      Text('鸿蒙版 · 与服务端 proto 1 对接')
        .fontSize(10)
        .fontColor(T.textTertiary)
        .margin({ bottom: 24 })
    }
    .width('100%')
    .height('100%')
    .padding({ left: 24, right: 24 })
    .backgroundColor(T.bg)
  }
}
