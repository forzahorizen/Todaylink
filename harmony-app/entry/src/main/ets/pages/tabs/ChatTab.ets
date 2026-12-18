import { window } from '@kit.ArkUI';
import { inputMethod } from '@kit.IMEKit';
import { Message, QuoteRef, AlbumRefBody } from '../../net/ApiModels';
import { Api } from '../../net/Api';
import { T } from '../../theme/Tokens';
import { PageTitleBar } from '../../components/PageTitleBar';
import { ServerConfig } from '../../core/ServerConfig';
import { Stickers } from '../../core/Stickers';
import { StickerStore, SavedSticker } from '../../core/StickerStore';
import { ImagePicker, PickedImage } from '../../core/ImagePicker';
import { VoiceRecorder, VoiceClip } from '../../core/VoiceRecorder';
import { VoicePlayer } from '../../core/VoicePlayer';
import { common } from '@kit.AbilityKit';
import { promptAction } from '@kit.ArkUI';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { preferences } from '@kit.ArkData';

/**
 * 语音地址 → 时长（毫秒）。
 *
 * 服务端只存地址，时长是本机信息：发出去的记在发送时，收到的靠第一次播放读到。
 * 放在模块级而不是组件字段：切 tab 会把 ChatTab 重建，组件字段一重建就丢了，
 * 表现为「刚发的语音刚开始有秒数，切回来又变回『语音』」。
 */
const VOICE_SECS: Map<string, number> = new Map<string, number>();

/** 时长表是否已从 preferences 读回（整个进程只读一次） */
let VOICE_SECS_LOADED: boolean = false;

/**
 * album_ref 消息没有自带封面时，按 photoId 反查到的地址（key = 消息 id）。
 *
 * 对端（安卓）发引用时只写 photoIds、不写 cover，不能指望协议的另一半总带封面。
 * 放模块级：切 tab 重建组件不用重新拉一遍。
 */
const ALBUM_COVERS: Map<string, string> = new Map();

/** 持久化用的行结构：不用动态 key，避免 ArkTS 的索引访问限制 */
interface VoiceSecRow {
  u: string;
  s: number;
}

/**
 * 聊天 tab：顶栏 / 消息列表 / 输入条。
 *
 * 自己管滚动（贴底、翻历史时的新消息提示）和键盘高度，
 * 数据（消息列表、发送状态）由 Index 传进来，发送和输入用回调回传。
 */
@Component
export struct ChatTab {
  @Prop partnerId: string;
  @Prop partnerName: string;
  @Prop partnerAvatar: string;
  @Prop myAvatar: string;
  @Prop peerTyping: boolean;
  @Prop wsState: string;
  @Prop chatErr: string;
  @Prop sending: boolean;
  @Prop @Watch('onMsgsChanged') messages: Message[];
  @Prop msgDayLabels: string[];
  /** 状态栏高度（vp）：沉浸式布局下顶栏要自己让出这一段，背景仍然铺满状态栏 */
  @Prop topInset: number;
  /** 手势条高度（vp）：全屏后整页多下沉这一段，输入条要补回来才不会被悬浮栏压住 */
  @Prop bottomInset: number;
  /** 标题栏是否改用官方系统材质（跟随首页总开关） */
  @Prop material: boolean = false;
  /** 当前账号 userId：引用块里区分「我」和对方 */
  @Prop myId: string = '';

  /** 返回 true = 已发出（清空输入框与引用条）；false = 没发出（保留草稿） */
  onSend: (text: string, quote?: QuoteRef) => Promise<boolean> =
    async (text: string, quote?: QuoteRef): Promise<boolean> => false;
  onTyping: () => void = (): void => {};
  onKbChange: (h: number) => void = (h: number): void => {};
  onSendImage: (dataUri: string) => Promise<void> = async (dataUri: string): Promise<void> => {};
  onSendSticker: (dataUri: string) => Promise<void> = async (dataUri: string): Promise<void> => {};
  /** 语音：dataUri 是 base64 音频，ms 是说话时长；返回服务端地址用于记住时长 */
  onSendVoice: (dataUri: string, ms: number) => Promise<string> =
    async (dataUri: string, ms: number): Promise<string> => '';
  onSaveSticker: (dataUri: string) => void = (dataUri: string): void => {};
  /** 点相册引用卡片：交给 Index 打开照片详情浮层；heroId 是卡片封面的共享元素 id */
  onOpenAlbumPhoto: (photoId: string, url: string, heroId: string) => void =
    (photoId: string, url: string, heroId: string): void => {};
  /** 点聊天图片：交给 Index 用共享元素放大（id 要和 Index 里的浮层一致） */
  onOpenImage: (msgId: string, url: string) => void =
    (msgId: string, url: string): void => {};

  @State picking: boolean = false;
  /** 输入区当前形态：'' 打字 | 'actions' 三个入口 | 'stickers' 表情包 */
  @State panelMode: string = '';
  /** 收藏的表情（打开面板时重新读） */
  @State savedStickers: SavedSticker[] = [];
  /** 输入条是否切到「按住说话」 */
  @State voiceMode: boolean = false;
  /** 录音中已录毫秒数，0 表示没在录（浮层也靠它开关） */
  @State recMs: number = 0;
  /** 手指已滑到取消区 */
  @State recCancel: boolean = false;
  /** 正在播放的语音消息 id */
  @State playingKey: string = '';
  /** 时长表的版本号：Map 本身不触发刷新，改完 +1 让气泡重算秒数 */
  @State secTick: number = 0;
  /** 加载失败（多为 404：文件已被删）的图片/表情消息 id，气泡里改显示「已失效」 */
  @State brokenImgs: string[] = [];

  @State text: string = '';
  @State kbHeight: number = 0;
  @State stick: boolean = true;
  @State hint: number = 0;
  /** 正在引用回复的消息（长按「引用」后出现在输入条上方，发完清空） */
  @State quoteMsg: Message | undefined = undefined;
  /** 封面反查的版本号：ALBUM_COVERS 是普通 Map，改完 +1 让气泡重算 */
  @State coverTick: number = 0;
  /** 已发起过封面反查的消息 id，避免每次重渲染都打接口 */
  private coverTried: Set<string> = new Set<string>();

  private scroller: Scroller = new Scroller();
  private dragging: boolean = false;
  private prevLen: number = 0;
  private kbCb: ((data: window.AvoidAreaOptions) => void) | undefined = undefined;
  private recorder: VoiceRecorder = new VoiceRecorder();
  private player: VoicePlayer = new VoicePlayer();
  private recTimer: number = -1;
  private recStartY: number = 0;
  /** 手指在录音初始化完成前就抬起了（按下即松手），等 start 回来后补收尾 */
  private recPendingUp: boolean = false;
  private recPendingCancel: boolean = false;

  aboutToAppear(): void {
    this.prevLen = this.messages.length;
    this.player.onState = (key: string, playing: boolean): void => {
      this.playingKey = playing ? key : '';
    };
    // 播放器读到时长后回填：对方发来的语音第一次播放前不知道多长
    this.player.onDuration = (key: string, ms: number): void => {
      for (const m of this.messages) {
        if (m.id === key) {
          this.rememberSec(this.voiceUrl(m.body), ms);
          break;
        }
      }
    };
    this.watchKeyboard();
    this.scrollBottomSoon();
    this.loadVoiceSecs();
  }

  aboutToDisappear(): void {
    this.unwatchKeyboard();
    this.stopRecTimer();
    this.recorder.cancel();
    this.player.stop();
    if (this.bottomTimer >= 0) {
      clearTimeout(this.bottomTimer);
      this.bottomTimer = -1;
    }
  }

  /** 贴底防抖定时器。键盘动画时长不固定，固定延迟会漏；改成「最后一次高度变化后」再贴 */
  private bottomTimer: number = -1;

  /** 贴底。调用方在「该跟随」的场景调它，滚不滚由 stick 决定见 onAreaChange */
  private scrollBottomSoon(): void {
    this.scroller.scrollEdge(Edge.Bottom);
  }

  /**
   * 视口高度变化时贴底。
   * 键盘动画期间 List 高度会连变好几次，固定延迟（0 / 280ms）会漏：
   * 动画比预期长就停在中间，表现为「键盘起来了、消息没跟上」。
   * 这里立即滚一次让画面先跟上，再把「最后一次变化后 200ms」作为兜底，
   * 不依赖动画时长。两次都看 stick，翻历史时不会被拽回底部。
   */
  private scheduleBottom(): void {
    if (!this.stick) {
      return;
    }
    this.scroller.scrollEdge(Edge.Bottom);
    if (this.bottomTimer >= 0) {
      clearTimeout(this.bottomTimer);
    }
    this.bottomTimer = setTimeout((): void => {
      this.bottomTimer = -1;
      if (this.stick) {
        this.scroller.scrollEdge(Edge.Bottom);
      }
    }, 200);
  }

  private onMsgsChanged(): void {
    const len: number = this.messages.length;
    if (len > this.prevLen) {
      if (this.stick) {
        this.stick = true;
        this.hint = 0;
        this.scrollBottomSoon();
      } else {
        this.hint += len - this.prevLen;
      }
    }
    this.prevLen = len;
  }

  private watchKeyboard(): void {
    window.getLastWindow(getContext(this)).then((win: window.Window): void => {
      const cb = (data: window.AvoidAreaOptions): void => {
        if (data.type !== window.AvoidAreaType.TYPE_KEYBOARD) {
          return;
        }
        const h: number = data.area.bottomRect.height;
        this.kbHeight = h;
        this.onKbChange(h);
        // 键盘事件是最可靠的信号：即使 List 的 onAreaChange 没触发（高度恰好没变），
        // 这里也能兜住一次贴底
        this.scheduleBottom();
        // 滚动统一由 List 的 onAreaChange 处理：键盘弹起/收起各滚一次，
        // 不会像之前那样两个定时器互相推翻
      };
      this.kbCb = cb;
      win.on('avoidAreaChange', cb);
    });
  }

  private unwatchKeyboard(): void {
    const cb = this.kbCb;
    if (cb === undefined) {
      return;
    }
    window.getLastWindow(getContext(this)).then((win: window.Window): void => {
      win.off('avoidAreaChange', cb);
    });
    this.kbCb = undefined;
  }

  private hideKeyboard(): void {
    try {
      inputMethod.getController().stopInputSession();
    } catch (e) {
      // 忽略
    }
  }

  /** 图片地址：服务端存的是 /uploads/xxx.jpg，要拼上当前服务器域名 */
  private imgSrc(body: string): string {
    if (body.startsWith('data:') || body.startsWith('http')) {
      return body;
    }
    return `${ServerConfig.get()}${body}`;
  }

  private timeOf(ts: number): string {
    const d = new Date(ts);
    const hh: string = String(d.getHours()).padStart(2, '0');
    const mm: string = String(d.getMinutes()).padStart(2, '0');
    return `${hh}:${mm}`;
  }

  /**
   * 报备文案拆两行：第一行「动作 + 省市区」，第二行「具体位置 + 停留时长」。
   * 拆不出行政区划就整条放第一行。
   */
  private stayLines(body: string): string[] {
    const out: string[] = [];
    let rest: string = body;
    let head: string = '';
    if (body.startsWith('到达 ')) {
      head = '到达 ';
      rest = body.slice(3);
    } else if (body.startsWith('离开 ')) {
      head = '离开 ';
      rest = body.slice(3);
    }
    // 把「· 停留 X」切出来
    let tail: string = '';
    const sep: number = rest.indexOf(' · ');
    let addr: string = rest;
    if (sep > 0) {
      addr = rest.slice(0, sep);
      tail = rest.slice(sep);
    }
    // 在省/市/区（县）之后断开
    let cut: number = -1;
    for (const kw of ['区', '县', '旗']) {
      const i: number = addr.indexOf(kw);
      if (i > 0 && i < 24 && (cut < 0 || i < cut)) {
        cut = i;
      }
    }
    if (cut < 0) {
      out.push(`${head}${addr}`);
      if (tail.length > 0) {
        out.push(tail.replace(' · ', ''));
      }
      return out;
    }
    // 行政区之后如果紧跟「街道/镇/乡」，也并入第一行
    const after: string = addr.slice(cut + 1);
    for (const kw of ['街道', '镇', '乡']) {
      const i: number = after.indexOf(kw);
      if (i >= 0 && i < 8) {
        cut = cut + 1 + i + kw.length - 1;
        break;
      }
    }
    out.push(`${head}${addr.slice(0, cut + 1)}`);
    out.push(`${addr.slice(cut + 1)}`);
    if (tail.length > 0) {
      out.push(tail.replace(' · ', ''));
    }
    return out;
  }

  private firstIndex(): number {
    return this.messages.length > 0 ? this.messages.length - 1 : 0;
  }

  private statusText(): string {
    if (this.wsState === 'ready') {
      return '实时连接';
    }
    if (this.wsState === 'connecting') {
      return '连接中…';
    }
    return '连接断开，3 秒轮询兜底';
  }

  @Builder
  avatar(avatar: string, name: string) {
    if (avatar.length > 0) {
      Image(avatar)
        .width(32)
        .height(32)
        .borderRadius(16)
        .objectFit(ImageFit.Cover)
        .backgroundColor('#EEF1F5')
    } else {
      Column() {
        Text(name.length > 0 ? name.substring(0, 1) : '?')
          .fontSize(13)
          .fontColor(Color.White)
      }
      .width(32)
      .height(32)
      .borderRadius(16)
      .backgroundColor(T.primary)
      .justifyContent(FlexAlign.Center)
    }
  }

  /**
   * 标题右侧的对方标识：姓名 + 在线状态 + 头像。
   * 放在「聊天」大标题同一行，替代原来单独一行顶栏（省掉 50 多 vp 竖向空间）。
   */
  @Builder
  peerHeader() {
    if (this.partnerId.length > 0) {
      Row({ space: 8 }) {
        Column({ space: 1 }) {
          Text(this.partnerName.length > 0 ? this.partnerName : '对方')
            .fontSize(15)
            .fontWeight(FontWeight.Medium)
            .fontColor(T.textPrimary)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          Row({ space: 4 }) {
            Circle({ width: 4, height: 4 })
              .fill(this.wsState === 'ready' ? T.success : T.textTertiary)
            Text(this.statusText())
              .fontSize(9)
              .fontColor(this.wsState === 'ready' ? T.success : T.textTertiary)
              .maxLines(1)
          }
        }
        .alignItems(HorizontalAlign.End)
        // 名字最长 16 字：限宽 + 尾部省略，保证「聊天」标题永远不被挤走
        .constraintSize({ maxWidth: 170 })

        this.avatar(this.partnerAvatar, this.partnerName)
      }
      .alignItems(VerticalAlign.Center)
    }
  }

  @Builder
  bubble(m: Message) {
    Row({ space: 8 }) {
      if (m.mine) {
        Blank()
      } else {
        this.avatar(this.partnerAvatar, this.partnerName)
      }
      Column({ space: 4 }) {
        // 引用块：被引用的原文冗余在每个气泡里，原消息撤回也还读得通
        if (m.quoteId !== undefined && m.quoteId.length > 0) {
          this.quoteBlock(m)
        }
        if (m.kind === 'sticker' && m.body.length > 0) {
          // 表情包不套气泡：透明 PNG 直接贴在背景上
          if (this.brokenImgs.indexOf(m.id) >= 0) {
            Text('表情已失效')
              .fontSize(11)
              .fontColor(T.textTertiary)
          } else {
            Image(this.imgSrc(m.body))
              .width(104)
              .height(104)
              .objectFit(ImageFit.Contain)
              .draggable(false)
              .onError((): void => {
                this.markBroken(m.id);
              })
          }
        } else if (m.kind === 'image' && m.body.length > 0) {
          // 服务端 1.5.1 起「文件不存在」是 404（不再是 500）：
          // 图片被删了就明确说失效，不要显示成一个空白框
          if (this.brokenImgs.indexOf(m.id) >= 0) {
            Text('图片已失效')
              .fontSize(12)
              .fontColor(m.mine ? Color.White : T.textSecondary)
              .padding({ top: 6, bottom: 6 })
          } else {
            Image(this.imgSrc(m.body))
              .width(160)
              .height(160)
              .objectFit(ImageFit.Cover)
              .borderRadius(10)
              .draggable(false)
              // 与 Index 里的全屏浮层共用同一个 id：点开从这一格放大，返回缩回这里
              .geometryTransition('chat_pic_' + m.id)
              .onError((): void => {
                this.markBroken(m.id);
              })
              .onClick((): void => {
                this.onOpenImage(m.id, this.imgSrc(m.body));
              })
          }
        } else if (m.kind === 'album_ref') {
          this.albumRefCard(m)
        } else if (this.isVoice(m)) {
          // 语音条：图标 + 秒数，点一下播放，再点停止
          Row({ space: 7 }) {
            Text(this.playingKey === m.id ? '⏸' : '🔊')
              .fontSize(15)
            Text(this.voiceSec(m) > 0 ? `${this.voiceSec(m)}″` : '语音')
              .fontSize(14)
              .fontColor(m.mine ? Color.White : T.textPrimary)
          }
          .padding({ left: 2, right: 4 })
          // 固定最小宽度：有时长和没时长（「语音」）宽窄不一样，跳来跳去很难看
          .constraintSize({ minWidth: 62 })
          .onClick((): void => {
            this.togglePlay(m);
          })
        } else {
          Text(m.body)
            .fontSize(14)
            .fontColor(m.mine ? Color.White : T.textPrimary)
        }
        if (m.kind !== 'sticker') {
          Text(this.timeOf(m.ts))
            .fontSize(9)
            .fontColor(m.mine ? '#B3FFFFFF' : T.textTertiary)
        }
      }
      .padding(m.kind === 'sticker'
        ? { left: 0, right: 0, top: 0, bottom: 0 }
        : { left: 12, right: 12, top: 9, bottom: 9 })
      .borderRadius(m.kind === 'sticker' ? 0 : 18)
      .backgroundColor(m.kind === 'sticker' ? Color.Transparent : (m.mine ? T.primary : T.surface))
      .alignItems(m.kind === 'sticker' ? HorizontalAlign.End : HorizontalAlign.Start)
      .constraintSize({ maxWidth: '70%' })
      // 长按菜单挂在气泡上：文字也能「引用」，媒体额外多一个「收藏为表情」。
      // 必须用 parallelGesture：普通 gesture 会和子组件（相册卡片、图片）的 onClick 竞争，
      // 把点击吞掉，表现为「点卡片没反应」。
      .parallelGesture(LongPressGesture().onAction((): void => {
        this.onLongPressMessage(m);
      }))
      if (m.mine) {
        this.avatar(this.myAvatar, '我')
      } else {
        Blank()
      }
    }
    .width('100%')
    .alignItems(VerticalAlign.Top)
  }

  /**
   * 气泡里的引用块：底色 + 左侧色条 + 「谁说的 / 原文摘要」。
   * 点一下滚回原消息；原消息已不在当前列表时给个提示，不静默失败。
   */
  @Builder
  quoteBlock(m: Message) {
    Column({ space: 2 }) {
      Text(this.quoteWho(m))
        .fontSize(9)
        .fontColor(m.mine ? '#CCFFFFFF' : T.primary)
      Text(this.quoteText(m))
        .fontSize(11)
        .fontColor(m.mine ? '#B3FFFFFF' : T.textSecondary)
        .maxLines(2)
        .textOverflow({ overflow: TextOverflow.Ellipsis })
    }
    .alignItems(HorizontalAlign.Start)
    .width('100%')
    .padding({ left: 8, right: 8, top: 5, bottom: 5 })
    .borderRadius(7)
    .backgroundColor(m.mine ? '#1FFFFFFF' : '#0A000000')
    .border({ width: { left: 2 }, color: { left: m.mine ? '#B3FFFFFF' : T.primary } })
    .onClick((): void => {
      this.scrollToMessage(m.quoteId);
    })
  }

  /** 相册引用卡片：封面 + 「共享照片 · 共 N 张」，点开回到那张照片 */
  @Builder
  albumRefCard(m: Message) {
    if (this.parseAlbumRef(m) === undefined) {
      // body 不是合法 JSON：不猜，明确说失效
      Text('照片引用已失效')
        .fontSize(12)
        .fontColor(m.mine ? Color.White : T.textSecondary)
        .padding({ top: 6, bottom: 6 })
    } else {
      Column({ space: 0 }) {
        if (this.albumCover(m).length > 0) {
          Image(this.imgSrc(this.albumCover(m)))
            .width(180)
            .height(180)
            .objectFit(ImageFit.Cover)
            .borderRadius(10)
            .draggable(false)
            // 和相册详情大图共享元素：从聊天里打开也能「从这张卡片放大」
            .geometryTransition('chat_album_' + m.id)
            .onError((): void => {
              this.markBroken(m.id);
            })
        } else {
          // 没有封面或封面挂了：留一个同尺寸占位，卡片高度不跳
          Column() {
            Text('🖼')
              .fontSize(30)
          }
          .width(180)
          .height(180)
          .justifyContent(FlexAlign.Center)
          .borderRadius(10)
          // 照片已被删 / 封面还没回来时也要留一个转场源：
          // 否则点开就只剩「卡片消失、详情页出现」，看不出是从这张卡放大的
          .geometryTransition('chat_album_' + m.id)
          .backgroundColor(m.mine ? '#33FFFFFF' : T.sunken)
        }
        Row({ space: 6 }) {
          Text('共享照片')
            .fontSize(12)
            .fontColor(m.mine ? Color.White : T.textPrimary)
          if (this.albumCount(m) > 1) {
            Text(`共 ${this.albumCount(m)} 张`)
              .fontSize(10)
              .fontColor(m.mine ? '#CCFFFFFF' : T.textTertiary)
          }
        }
        .width(180)
        .padding({ left: 2, right: 2, top: 7 })
        .justifyContent(FlexAlign.Start)
      }
      .alignItems(HorizontalAlign.Start)
      // 卡片真正出现在屏幕上时才去补封面：滚到这儿才需要图，也没必要提前打接口
      .onAppear((): void => {
        this.loadCoverIfNeeded(m);
      })
      .onClick((): void => {
        const r: AlbumRefBody | undefined = this.parseAlbumRef(m);
        if (r !== undefined && r.photoIds.length > 0) {
          this.onOpenAlbumPhoto(r.photoIds[0], this.albumCover(m), 'chat_album_' + m.id);
        }
      })
    }
  }

  // ---------------- 引用回复 / 相册引用 ----------------

  /** 解析 kind=album_ref 的 body；不合法就返回 undefined，由调用方决定怎么显示 */
  private parseAlbumRef(m: Message): AlbumRefBody | undefined {
    try {
      const r: AlbumRefBody = JSON.parse(m.body) as AlbumRefBody;
      if (r !== undefined && r.photoIds !== undefined && Array.isArray(r.photoIds) && r.photoIds.length > 0) {
        // 老消息（local_ 前缀）把封面存在 coverUrl 里：并到 cover，后面只认一个字段。
        // 不认会导致封面为空 → 卡片只剩占位 → 没有 geometryTransition 的源，
        // 点开就变成「卡片消失、详情页直接出现」，没有从卡片放大的过程。
        if ((r.cover === undefined || r.cover.length === 0) &&
          r.coverUrl !== undefined && r.coverUrl.length > 0) {
          r.cover = r.coverUrl;
        }
        return r;
      }
    } catch (e) {
      // 非 JSON
    }
    return undefined;
  }

  /** 卡片封面：自带 cover 优先；没有就按 photoId 反查（结果进 ALBUM_COVERS） */
  private albumCover(m: Message): string {
    if (this.brokenImgs.indexOf(m.id) >= 0) {
      return '';
    }
    const r: AlbumRefBody | undefined = this.parseAlbumRef(m);
    if (r === undefined) {
      return '';
    }
    if (r.cover !== undefined && r.cover.length > 0) {
      return r.cover;
    }
    // 依赖 coverTick 才重算：Map 本身不会触发刷新
    const rev: number = this.coverTick;
    if (rev >= 0) {
      const cached: string | undefined = ALBUM_COVERS.get(m.id);
      if (cached !== undefined) {
        return cached;
      }
    }
    return '';
  }

  /**
   * 对方客户端发的 album_ref 只带 photoIds（没有 cover），这里补一次详情查询。
   * 幂等：coverTried 记一笔，渲染多少次都只请求一次。
   */
  private loadCoverIfNeeded(m: Message): void {
    const r: AlbumRefBody | undefined = this.parseAlbumRef(m);
    if (r === undefined || r.photoIds.length === 0) {
      return;
    }
    const hasCover: boolean = r.cover !== undefined && r.cover.length > 0;
    if (hasCover || this.coverTried.has(m.id) || ALBUM_COVERS.has(m.id)) {
      return;
    }
    this.coverTried.add(m.id);
    const photoId: string = r.photoIds[0];
    Api.albumDetail(photoId).then((d): void => {
      if (d.photo !== undefined && d.photo.url.length > 0) {
        ALBUM_COVERS.set(m.id, d.photo.url);
        this.coverTick++;
      }
    }).catch((): void => {
      // 照片已删 / 网络失败：留占位，不打扰
    });
  }

  private albumCount(m: Message): number {
    const r: AlbumRefBody | undefined = this.parseAlbumRef(m);
    if (r === undefined) {
      return 0;
    }
    return r.count !== undefined && r.count > 0 ? r.count : r.photoIds.length;
  }

  /** 引用块首行：自己是「我」，对方用昵称 */
  private quoteWho(m: Message): string {
    const from: string = m.quoteFrom !== undefined ? m.quoteFrom : '';
    if (from.length > 0 && from === this.myId) {
      return '我';
    }
    return this.partnerName.length > 0 ? this.partnerName : '对方';
  }

  private quoteText(m: Message): string {
    const b: string = m.quoteBody !== undefined ? m.quoteBody : '';
    return b.length > 0 ? b : '原消息已不可用';
  }

  /** 引用时写进 quoteBody 的摘要：媒体只留一个标记，文字截断 */
  private quotePreview(m: Message): string {
    if (m.kind === 'album_ref') {
      return '[共享照片]';
    }
    if (m.kind === 'image') {
      return '[图片]';
    }
    if (m.kind === 'sticker') {
      return '[表情]';
    }
    if (this.isVoice(m)) {
      return '[语音]';
    }
    return m.body.length > 60 ? `${m.body.substring(0, 60)}…` : m.body;
  }

  /** 点引用块：滚到原消息；找不到（历史已翻过 / 被清理）就明确提示 */
  private scrollToMessage(id: string | undefined): void {
    if (id === undefined || id.length === 0) {
      return;
    }
    const i: number = this.messages.findIndex((x: Message): boolean => x.id === id);
    if (i < 0) {
      promptAction.showToast({ message: '原消息已不在当前记录里', duration: 1500 });
      return;
    }
    this.scroller.scrollToIndex(i, true, ScrollAlign.CENTER);
  }

  /** 长按消息：媒体多一个收藏，所有消息都能引用 */
  private onLongPressMessage(m: Message): void {
    const isMedia: boolean = (m.kind === 'sticker' || m.kind === 'image') && m.body.length > 0;
    const title: string = isMedia ? (m.kind === 'sticker' ? '这个表情' : '这张图片') : '这条消息';
    promptAction.showActionMenu({
      title: title,
      buttons: isMedia
        ? [{ text: '收藏为表情', color: T.primary }, { text: '引用', color: T.primary }]
        : [{ text: '引用', color: T.primary }]
    }).then((r: promptAction.ActionMenuSuccessResponse): void => {
      if (isMedia) {
        if (r.index === 0) {
          this.onSaveSticker(this.imgSrc(m.body));
        } else if (r.index === 1) {
          this.startQuote(m);
        }
      } else if (r.index === 0) {
        this.startQuote(m);
      }
    }).catch((): void => {
      // 用户取消
    });
  }

  private startQuote(m: Message): void {
    this.quoteMsg = m;
  }

  build() {
    // 外层 Stack 只为了录音浮层：浮层居中盖在内容上，不参与 Column 的流式布局
    Stack({ alignContent: Alignment.Center }) {
      // 常规流式：标题/输入条各占一行，列表夹在中间，消息不会被任何东西盖住
      Column() {
      // ---- 页面大标题（设计文档：30vp 粗体左对齐，四页一致）----
      // 对方姓名/头像/在线状态贴在标题右侧，不再单独占一行顶栏
      PageTitleBar({ title: '聊天', topInset: this.topInset, glass: false, material: this.material }) {
        this.peerHeader()
      }

      if (this.chatErr.length > 0) {
        Text(this.chatErr)
          .fontSize(T.fsCaption)
          .fontColor(T.danger)
          .width('100%')
          .padding({ left: T.pagePadding, right: T.pagePadding, top: 6, bottom: 2 })
      }

      // ---- 消息列表 ----
      if (this.messages.length === 0) {
        Column() {
          Text(this.partnerId.length > 0 ? '还没有聊天记录，说点什么吧' : '配对之后才能聊天')
            .fontSize(T.fsCaption)
            .fontColor(T.textTertiary)
        }
        .width('100%')
        .layoutWeight(1)
        .justifyContent(FlexAlign.Center)
        .padding(T.pagePadding)
      } else {
        Stack({ alignContent: Alignment.Bottom }) {
          List({ space: 8, scroller: this.scroller, initialIndex: this.firstIndex() }) {
            ForEach(this.messages, (m: Message, i: number) => {
              ListItem() {
                Column({ space: 8 }) {
                  if (i < this.msgDayLabels.length && this.msgDayLabels[i].length > 0) {
                    Text(this.msgDayLabels[i])
                      .fontSize(10)
                      .fontColor(T.textTertiary)
                      .padding({ top: 6, bottom: 2 })
                  }
                  if (m.kind === 'stay') {
                    // 报备只保留对方的；本机的不再显示（不占气泡、不加颜色）
                    if (!m.mine) {
                      Row({ space: 6 }) {
                        Text('·').fontSize(10).fontColor(T.textTertiary)
                        Column({ space: 1 }) {
                          Text(this.stayLines(m.body)[0])
                            .fontSize(9)
                            .fontColor(T.textTertiary)
                            .textAlign(TextAlign.Center)
                            .maxLines(1)
                            .textOverflow({ overflow: TextOverflow.Ellipsis })
                          if (this.stayLines(m.body).length > 1) {
                            Text(this.stayLines(m.body)[1])
                              .fontSize(11)
                              .fontColor(T.textSecondary)
                              .textAlign(TextAlign.Center)
                              .maxLines(1)
                          }
                          if (this.stayLines(m.body).length > 2) {
                            Text(this.stayLines(m.body)[2])
                              .fontSize(9)
                              .fontColor(T.textTertiary)
                              .textAlign(TextAlign.Center)
                              .maxLines(1)
                          }
                        }
                        .constraintSize({ maxWidth: '82%' })
                        Text('·').fontSize(10).fontColor(T.textTertiary)
                      }
                      .width('100%')
                      .justifyContent(FlexAlign.Center)
                      .padding({ left: 12, right: 12, top: 3, bottom: 3 })
                    }
                  } else {
                    this.bubble(m)
                  }
                }
                .width('100%')
              }
            }, (m: Message) => m.id)
          }
          .width('100%')
          .height('100%')
          .padding({ left: T.pagePadding, right: T.pagePadding, top: 8, bottom: 8 })
          .scrollBar(BarState.Off)
          .edgeEffect(EdgeEffect.Spring)
          .onScrollIndex((start: number, end: number): void => {
            // 只有手指拖动时才改变「贴底」语义，程序滚动不算
            if (this.dragging) {
              this.stick = end >= this.messages.length - 2;
              if (this.stick && this.hint > 0) {
                this.hint = 0;
              }
            }
          })
          .onScrollStart((): void => {
            this.dragging = true;
          })
          .onScrollStop((): void => {
            this.dragging = false;
          })
          .onAreaChange((oldArea: Area, newArea: Area): void => {
            this.scheduleBottom();
          })

          .onClick((): void => {
            this.hideKeyboard();
          })

          // 翻历史时来了新消息：浮一个可点的提示，而不是把人拽到底部
          if (this.hint > 0) {
            Row({ space: 4 }) {
              Text(this.hint > 1 ? `${this.hint} 条新消息` : '有新消息')
                .fontSize(11)
                .fontColor(Color.White)
              Text('↓')
                .fontSize(11)
                .fontColor(Color.White)
            }
            .padding({ left: 12, right: 12, top: 6, bottom: 6 })
            .borderRadius(14)
            .backgroundColor(T.primary)
            .shadow({ radius: 8, color: '#33000000', offsetY: 2 })
            .margin({ bottom: 10 })
            .onClick((): void => {
              this.hint = 0;
              this.stick = true;
              this.scroller.scrollEdge(Edge.Bottom);
            })
          }
        }
        .layoutWeight(1)
        .width('100%')
      }

      if (this.peerTyping) {
        Text('对方正在输入…')
          .fontSize(10)
          .fontColor(T.textTertiary)
          .width('100%')
          .padding({ left: T.pagePadding, right: T.pagePadding, bottom: 4 })
      }

      // ---- 输入条 ----
      Column() {
        // 引用条：长按「引用」后出现在输入框上方，发出去或点 × 才消失
        if (this.quoteMsg !== undefined) {
          this.quoteBar(this.quoteMsg)
        }
        if (this.panelMode === 'actions') {
          // 点 + 之后：输入框换成三个入口
          Row({ space: 10 }) {
            this.actionItem('拍照', 'camera')
            this.actionItem('相册', 'album')
            this.actionItem('表情包', 'sticker')
            Text('取消')
              .fontSize(12)
              .fontColor(T.textTertiary)
              .onClick((): void => {
                this.panelMode = '';
              })
          }
          .width('100%')
          .height(42)
        } else if (this.panelMode === 'stickers') {
          Column({ space: 8 }) {
            Row() {
              Text('表情包')
                .fontSize(11)
                .fontColor(T.textTertiary)
              Blank()
              Text('返回')
                .fontSize(11)
                .fontColor(T.primary)
                .onClick((): void => {
                  this.panelMode = 'actions';
                })
            }
            .width('100%')

            Grid() {
              // 收藏的排前面
              ForEach(this.savedStickers, (st: SavedSticker) => {
                GridItem() {
                  Stack({ alignContent: Alignment.TopEnd }) {
                    Image(st.uri)
                      .width(52)
                      .height(52)
                      .objectFit(ImageFit.Contain)
                      .onClick((): void => {
                        this.sendSavedSticker(st);
                      })
                    // 角标比长按可靠：Grid 里长按容易被拖拽手势吃掉
                    Text('×')
                      .fontSize(11)
                      .fontColor(Color.White)
                      .width(16)
                      .height(16)
                      .textAlign(TextAlign.Center)
                      .borderRadius(8)
                      .backgroundColor('#99000000')
                      .onClick((): void => {
                        this.removeSavedSticker(st);
                      })
                  }
                  .width(52)
                  .height(52)
                }
              }, (st: SavedSticker) => st.name)
              ForEach(Stickers.NAMES, (name: string) => {
                GridItem() {
                  Image($rawfile(Stickers.rawPath(name)))
                    .width(52)
                    .height(52)
                    .objectFit(ImageFit.Contain)
                    .onClick((): void => {
                      this.sendSticker(name);
                    })
                }
              }, (name: string) => name)
            }
            .columnsTemplate('1fr 1fr 1fr 1fr 1fr 1fr')
            .rowsGap(6)
            .columnsGap(6)
            .height(116)
            .scrollBar(BarState.Off)
          }
          .width('100%')
        } else {
          Row({ space: 6 }) {
            // 语音 / 键盘切换
            Text(this.voiceMode ? '⌨' : '🎤')
              .fontSize(17)
              .width(34)
              .height(42)
              .textAlign(TextAlign.Center)
              .onClick((): void => {
                this.voiceMode = !this.voiceMode;
                if (this.voiceMode) {
                  this.hideKeyboard();
                }
              })

            if (this.voiceMode) {
              // 按住说话：松开发送，上滑取消。按下即开录，不靠长按判定
              Text(this.sending
                ? '发送中…'
                : (this.recMs > 0
                  ? (this.recCancel ? '松开手指，取消发送' : `${Math.ceil(this.recMs / 1000)}″ 松开发送`)
                  : '按住 说话'))
                .layoutWeight(1)
                .height(42)
                .fontSize(13)
                .fontColor(this.recMs > 0 ? (this.recCancel ? T.danger : T.primary) : T.textSecondary)
                .textAlign(TextAlign.Center)
                .borderRadius(21)
                .backgroundColor(this.recMs > 0 ? (this.recCancel ? '#FFECEC' : '#EAF1FF') : '#FFFFFF')
                .border({
                  width: 1,
                  color: this.recMs > 0 ? (this.recCancel ? T.danger : T.primary) : '#E3E7F0'
                })
                .onTouch((e: TouchEvent): void => {
                  if (this.sending) {
                    return;
                  }
                  this.onTalkTouch(e);
                })
            } else {
              TextInput({ text: this.text, placeholder: '说点什么…' })
                .layoutWeight(1)
                .height(42)
                .borderRadius(21)
                .backgroundColor('#FFFFFF')
                .border({ width: 1, color: '#E3E7F0' })
                .onChange((v: string): void => {
                  this.text = v;
                  if (v.length > 0) {
                    this.onTyping();
                  }
                })
                .onSubmit((): void => {
                  this.submit();
                })
            }

            // ＋ 打开三个入口
            Text('＋')
              .fontSize(20)
              .fontColor(T.textSecondary)
              .width(30)
              .height(42)
              .textAlign(TextAlign.Center)
              .onClick((): void => {
                this.panelMode = 'actions';
              })

            // 圆形箭头发送键（语音模式下用「按住说话」取代，避免按错）
            if (!this.voiceMode) {
              Stack({ alignContent: Alignment.Center }) {
                Circle({ width: 42, height: 42 })
                  .fill(this.sending ? '#802563EB' : T.primary)
                if (this.sending) {
                  LoadingProgress()
                    .width(18)
                    .height(18)
                    .color(Color.White)
                } else {
                  Polygon()
                    .width(18)
                    .height(18)
                    .points([[2, 2], [17, 9], [2, 16], [5, 9]])
                    .fill(Color.White)
                }
              }
              .width(42)
              .height(42)
              .onClick((): void => {
                if (!this.sending) {
                  this.submit();
                }
              })
            }
          }
          .width('100%')
        }
      }
      .width('100%')
      .padding({
        left: T.pagePadding, right: T.pagePadding, top: 8,
        // 未弹键盘时给悬浮栏留位：官方 Tabs 版底栏比原自绘栏更高（胶囊顶距屏幕底约 99vp），
        // 原来按 56 留会把输入条和发送键压掉一半，这里按实测值补到 76 + 安全区
        // 沉浸式布局下整页铺到屏幕底，比非全屏多发散了手势条那一段，要补回来
        bottom: this.kbHeight > 0 ? 12 : 76 + this.bottomInset
      })
      .animation({ duration: 220, curve: Curve.FastOutSlowIn })
      // 输入条底色用纯白：消息列表区的极光只到输入条上沿为止，
      // 输入区单独成块，不再与背景混色
      .backgroundColor(T.surface)
      .expandSafeArea([SafeAreaType.SYSTEM], [SafeAreaEdge.BOTTOM])

    }
    .width('100%')
    .height('100%')

      // 录音浮层：只显示秒数，不做假波形
      if (this.recMs > 0) {
        this.recOverlay()
      }
    }
    .width('100%')
    .height('100%')
  }

  /** 输入区上方的引用条：谁说的 + 摘要 + 取消 */
  @Builder
  quoteBar(m: Message) {
    Row({ space: 8 }) {
      Column({ space: 2 }) {
        Text(`引用 ${this.quoteWho(m)}`)
          .fontSize(9)
          .fontColor(T.primary)
        Text(this.quotePreview(m))
          .fontSize(11)
          .fontColor(T.textSecondary)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
      }
      .alignItems(HorizontalAlign.Start)
      .layoutWeight(1)
      .padding({ left: 8, top: 4, bottom: 4 })
      .border({ width: { left: 2 }, color: { left: T.primary } })

      Text('✕')
        .fontSize(13)
        .fontColor(T.textTertiary)
        .padding(6)
        .onClick((): void => {
          this.quoteMsg = undefined;
        })
    }
    .width('100%')
    .padding({ left: 8, right: 4, top: 2, bottom: 2 })
    .backgroundColor(T.sunken)
    .borderRadius(8)
    .margin({ bottom: 6 })
  }

  @Builder
  recOverlay() {
    Column({ space: 6 }) {
      Text(this.recCancel ? '松开取消' : `${Math.ceil(this.recMs / 1000)}″`)
        .fontSize(24)
        .fontWeight(FontWeight.Medium)
        .fontColor(Color.White)
      Text(this.recCancel ? '手指已移出' : '上滑取消')
        .fontSize(11)
        .fontColor('#CCFFFFFF')
    }
    .width(116)
    .height(116)
    .justifyContent(FlexAlign.Center)
    .borderRadius(18)
    .backgroundColor(this.recCancel ? '#CCE5484D' : '#CC1B1F2A')
    // 浮层只做展示，不能吃掉「按住说话」的手势
    .hitTestBehavior(HitTestMode.None)
  }

  @Builder
  actionItem(label: string, kind: string) {
    Row({ space: 6 }) {
      Text(label === '拍照' ? '📷' : (label === '相册' ? '🖼' : '😀'))
        .fontSize(15)
      Text(label)
        .fontSize(12)
        .fontColor(T.textPrimary)
    }
    .layoutWeight(1)
    .height(42)
    .justifyContent(FlexAlign.Center)
    .borderRadius(T.rChip)
    .backgroundColor(T.sunken)
    .onClick((): void => {
      if (kind === 'sticker') {
        this.openStickerPanel();
        return;
      }
      this.panelMode = '';
      this.pickImage(kind === 'camera');
    })
  }

  /** 打开表情面板并刷新收藏列表 */
  private async openStickerPanel(): Promise<void> {
    this.panelMode = 'stickers';
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      this.savedStickers = await StickerStore.list(ctx);
    } catch (e) {
      this.savedStickers = [];
    }
  }

  private async removeSavedSticker(st: SavedSticker): Promise<void> {
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const r = await promptAction.showDialog({
        title: '删除表情',
        message: '从收藏里移除这个表情？',
        buttons: [
          { text: '取消', color: T.textSecondary },
          { text: '删除', color: '#E5484D' }
        ]
      });
      if (r.index === 1) {
        StickerStore.delete(ctx, st.name);
        this.openStickerPanel();
      }
    } catch (e) {
      // 忽略
    }
  }

  private async sendSavedSticker(st: SavedSticker): Promise<void> {
    if (this.picking) {
      return;
    }
    this.picking = true;
    try {
      if (st.uri.length > 0) {
        await this.onSendSticker(st.uri);
      }
    } catch (e) {
      promptAction.showToast({ message: (e as Error).message, duration: 2000 });
    } finally {
      this.picking = false;
    }
  }

  private async sendSticker(name: string): Promise<void> {
    if (this.picking) {
      return;
    }
    this.picking = true;
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const uri: string = await Stickers.dataUri(ctx, name);
      if (uri.length > 0) {
        await this.onSendSticker(uri);
      }
    } catch (e) {
      promptAction.showToast({ message: (e as Error).message, duration: 2000 });
    } finally {
      this.picking = false;
    }
  }

  /** 拍照 / 相册 → 压缩 → 回调发送 */
  private async pickImage(camera: boolean): Promise<void> {
    if (this.picking) {
      return;
    }
    this.picking = true;
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const img: PickedImage | undefined = camera
        ? await ImagePicker.fromCamera(ctx)
        : await ImagePicker.fromAlbum(ctx);
      if (img === undefined) {
        return;
      }
      if (img.bytes > 0) {
        await this.onSendImage(img.dataUri);
      }
    } catch (e) {
      promptAction.showToast({ message: (e as Error).message, duration: 2000 });
    } finally {
      this.picking = false;
    }
  }

  private async submit(): Promise<void> {
    const t: string = this.text.trim();
    if (t.length === 0 || this.sending) {
      return;
    }
    // 引用只在发送这一刻定格：发完清空，避免下一条还带着旧引用
    const q: Message | undefined = this.quoteMsg;
    let quote: QuoteRef | undefined = undefined;
    if (q !== undefined) {
      quote = { id: q.id, body: this.quotePreview(q), from: q.from };
    }
    this.stick = true;
    this.hint = 0;
    const ok: boolean = await this.onSend(t, quote);
    if (!ok) {
      // 发送失败 / 上一条还在发：草稿和引用条都留着，别让用户重打
      return;
    }
    this.text = '';
    this.quoteMsg = undefined;
    this.scrollBottomSoon();
  }

  // ---------------- 语音 ----------------

  /** 语音消息 body 是「地址|毫秒」，拆不开时整串当地址（兼容纯地址的老数据） */
  private voiceUrl(body: string): string {
    const i: number = body.lastIndexOf('|');
    return i > 0 ? body.substring(0, i) : body;
  }

  /** 图片加载失败（404/格式不支持）：标记一下，气泡换成「已失效」文案 */
  private markBroken(id: string): void {
    if (id.length === 0 || this.brokenImgs.indexOf(id) >= 0) {
      return;
    }
    this.brokenImgs = this.brokenImgs.concat([id]);
  }

  /**
   * 语音秒数：先查本机时长表（自己发的记时长，播放过的用播放器读到的时长），
   * 都没有再兼容老格式 body=地址|毫秒，最后才返回 0（气泡显示「语音」）。
   */
  private voiceSec(m: Message): number {
    // rev 只是刷新依赖：@State secTick 变了这里才会重算
    const rev: number = this.secTick;
    const url: string = this.voiceUrl(m.body);
    let ms: number = 0;
    if (rev >= 0) {
      const v: number | undefined = VOICE_SECS.get(url);
      if (v !== undefined) {
        ms = v;
      }
    }
    if (ms <= 0) {
      const i: number = m.body.lastIndexOf('|');
      if (i > 0) {
        const parsed: number = Number.parseInt(m.body.substring(i + 1), 10);
        if (!Number.isNaN(parsed)) {
          ms = parsed;
        }
      }
    }
    if (ms <= 0) {
      return 0;
    }
    return Math.max(1, Math.round(ms / 1000));
  }

  /**
   * 是不是语音消息。
   *
   * 本机发的带 kind=voice；对方客户端（安卓端）发的是 kind 为空、
   * body 直接是 /uploads/xxx.wav 的音频地址，这里按扩展名兼容，
   * 免得别人发来的语音在鸿蒙上显示成一串路径。
   */
  private isVoice(m: Message): boolean {
    if (m.body.length === 0) {
      return false;
    }
    if (m.kind === 'voice') {
      return true;
    }
    if (m.kind.length > 0) {
      return false;
    }
    const b: string = this.voiceUrl(m.body).toLowerCase();
    if (!b.startsWith('/uploads/') && !b.startsWith('http')) {
      return false;
    }
    const exts: string[] = ['.wav', '.m4a', '.mp3', '.aac', '.amr', '.ogg', '.opus'];
    for (const e of exts) {
      if (b.endsWith(e)) {
        return true;
      }
    }
    return false;
  }

  /** 记一条语音的时长并触发气泡刷新 */
  private rememberSec(url: string, ms: number): void {
    if (url.length === 0 || ms <= 0) {
      return;
    }
    if (VOICE_SECS.has(url)) {
      return;
    }
    VOICE_SECS.set(url, ms);
    this.secTick++;
    this.saveVoiceSecs();
  }

  /** 从 preferences 读回时长表：重启后自己发的语音还能显示秒数 */
  private async loadVoiceSecs(): Promise<void> {
    if (VOICE_SECS_LOADED) {
      return;
    }
    VOICE_SECS_LOADED = true;
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const st: preferences.Preferences = await preferences.getPreferences(ctx, 'todaylink');
      const raw: string = await st.get('voiceSecs', '') as string;
      if (raw.length === 0) {
        return;
      }
      const rows: VoiceSecRow[] = JSON.parse(raw) as VoiceSecRow[];
      for (const r of rows) {
        if (r.u.length > 0 && r.s > 0 && !VOICE_SECS.has(r.u)) {
          VOICE_SECS.set(r.u, r.s);
        }
      }
      this.secTick++;
    } catch (e) {
      // 读不到就当没有，不影响发语音
    }
  }

  /** 写回偏好；只留最近 200 条，避免越存越大 */
  private async saveVoiceSecs(): Promise<void> {
    try {
      const keys: string[] = Array.from(VOICE_SECS.keys());
      const start: number = Math.max(0, keys.length - 200);
      const rows: VoiceSecRow[] = [];
      for (let i = start; i < keys.length; i++) {
        const ms: number | undefined = VOICE_SECS.get(keys[i]);
        if (ms !== undefined) {
          const row: VoiceSecRow = { u: keys[i], s: ms };
          rows.push(row);
        }
      }
      const ctx = getContext(this) as common.UIAbilityContext;
      const st: preferences.Preferences = await preferences.getPreferences(ctx, 'todaylink');
      await st.put('voiceSecs', JSON.stringify(rows));
      await st.flush();
    } catch (e) {
      // 存不下不影响当前会话
    }
  }

  /** 点语音气泡：没在播就播，正播着就停 */
  private async togglePlay(m: Message): Promise<void> {
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      await this.player.play(ctx, this.imgSrc(this.voiceUrl(m.body)), m.id);
    } catch (e) {
      promptAction.showToast({ message: (e as Error).message, duration: 2000 });
    }
  }

  private async startRec(): Promise<void> {
    if (this.recMs > 0) {
      return;
    }
    hilog.info(0x0000, 'TodayLink', 'voice: startRec enter');
    // 录音期间把正在播的语音停掉，否则录进去的是对方的声音
    await this.player.stop();
    const ctx = getContext(this) as common.UIAbilityContext;
    const ok: boolean = await this.recorder.start(ctx);
    hilog.info(0x0000, 'TodayLink', 'voice: recorder.start -> %{public}s pendingUp=%{public}s',
      `${ok}`, `${this.recPendingUp}`);
    if (!ok) {
      promptAction.showToast({ message: '需要麦克风权限才能发语音', duration: 2200 });
      return;
    }
    this.recCancel = false;
    this.recMs = 1;
    this.tickRec();
    // 按下就松手：Up 比初始化先到，这里补一次收尾，否则录音一直挂着
    if (this.recPendingUp) {
      const c: boolean = this.recPendingCancel;
      this.recPendingUp = false;
      this.recPendingCancel = false;
      this.finishRec(c);
    }
  }

  /** 100ms 刷一次秒数；到上限自动收尾发送 */
  private tickRec(): void {
    this.stopRecTimer();
    this.recTimer = setTimeout((): void => {
      this.recTimer = -1;
      if (this.recMs <= 0) {
        return;
      }
      const ms: number = this.recorder.elapsed();
      this.recMs = ms;
      if (ms >= VoiceRecorder.MAX_MS) {
        this.finishRec(false);
        return;
      }
      this.tickRec();
    }, 100);
  }

  private stopRecTimer(): void {
    if (this.recTimer >= 0) {
      clearTimeout(this.recTimer);
      this.recTimer = -1;
    }
  }

  /** 松手：正常发送；上滑或系统取消：丢弃 */
  private async finishRec(cancel: boolean): Promise<void> {
    this.stopRecTimer();
    const drop: boolean = cancel || this.recCancel;
    hilog.info(0x0000, 'TodayLink', 'voice: finishRec drop=%{public}s ms=%{public}s',
      `${drop}`, `${this.recMs}`);
    this.recCancel = false;
    this.recMs = 0;
    if (drop) {
      await this.recorder.cancel();
      return;
    }
    const clip: VoiceClip | undefined = await this.recorder.stop();
    if (clip === undefined) {
      promptAction.showToast({ message: '说话时间太短', duration: 1500 });
      return;
    }
    const uri: string = this.recorder.readDataUri(clip);
    this.recorder.removeFile(clip.path);
    if (uri.length === 0) {
      promptAction.showToast({ message: '录音读取失败，请重试', duration: 1800 });
      return;
    }
    try {
      const url: string = await this.onSendVoice(uri, clip.ms);
      this.rememberSec(url, clip.ms);
      // 和打字发送一致：发完强制贴底，否则新气泡会落在视野外面
      this.stick = true;
      this.hint = 0;
      this.scrollBottomSoon();
    } catch (e) {
      promptAction.showToast({ message: (e as Error).message, duration: 2000 });
    }
  }

  /**
   * 按住说话的手势：
   * 按下即开录（不用长按判定，否则前 500ms 会被吞掉），
   * 手指上滑超过 56vp 进入取消态，抬起时按状态二选一。
   *
   * 注意 Up 事件里 e.touches 已经是空数组（手指已离开），
   * 抬起判断不能依赖它，否则录音永远停不下来。
   */
  private onTalkTouch(e: TouchEvent): void {
    const up: boolean = e.type === TouchType.Up || e.type === TouchType.Cancel;
    const moved: boolean = e.type === TouchType.Move;
    const pt: TouchObject | undefined = e.touches.length > 0
      ? e.touches[0]
      : (e.changedTouches.length > 0 ? e.changedTouches[0] : undefined);

    if (e.type === TouchType.Down) {
      if (pt !== undefined) {
        this.recStartY = pt.y;
      }
      this.startRec();
      return;
    }
    if (moved) {
      if (this.recMs > 0 && pt !== undefined) {
        this.recCancel = (this.recStartY - pt.y) > 56;
      }
      return;
    }
    if (up) {
      if (this.recMs > 0) {
        this.finishRec(e.type === TouchType.Cancel);
      } else if (this.recorder.isRecording()) {
        // 初始化还没完成就抬起了：记下来，等 startRec 收尾
        this.recPendingUp = true;
        this.recPendingCancel = e.type === TouchType.Cancel;
      }
    }
  }
}
