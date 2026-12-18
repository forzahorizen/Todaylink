import { promptAction } from '@kit.ArkUI';
import { Api } from '../net/Api';
import { AlbumPhoto, AlbumRecord, AlbumViewSummary } from '../net/ApiModels';
import { ServerConfig } from '../core/ServerConfig';
import { Session } from '../store/Session';
import { T } from '../theme/Tokens';
import { NavBar } from './NavBar';

/**
 * 照片库详情（全屏浮层，不是独立页面）。
 *
 * 为什么不放 pages/：缩略图 → 大图要做「从哪来、回哪去」的共享元素转场，
 * 而 ArkUI 的 geometryTransition 只在同一页面内生效。所以这个层由 Index 的根 Stack 渲染，
 * 和 AlbumTab 里的缩略图在同一棵树上——两边用同一个 id（见 hero()），
 * 由 Index 在 animateTo 里切换 openPhotoId 来触发一镜到底。
 *
 * 转场的前置条件：hero 必须一创建就有图。所以 photoUrl 从网格里直接带过来先用，
 * 详情接口（记录 / 浏览数 / 删除状态）后面再补，不等网络。
 *
 * 大图本身就地缩放 / 拖动（不再跳全屏看图）：双指 Pinch 缩放，放大后单指 Pan 平移；
 * 没放大时单指拖动由外层 Scroll 接管（见 onGestureJudgeBegin）。
 */
@Component
export struct AlbumDetailView {
  @Prop photoId: string = '';
  /** 网格里那张缩略图的原始 url，用来让大图立刻可渲染（转场需要） */
  @Prop photoUrl: string = '';
  /**
   * 共享元素 id：从相册网格进来是 album_hero_<photoId>，从聊天卡片进来是 chat_album_<消息id>。
   * 空串时退回网格那一套，保证单独调用也能转场。
   */
  @Prop heroId: string = '';
  /** 返回：由 Index 在 animateTo 里收起本层 */
  onClose: () => void = () => {
  };
  /** 发到聊天：交给 Index 构造 album_ref 消息 */
  onShareToChat: (photoId: string, url: string) => void = (photoId: string, url: string): void => {
  };

  @State photo: AlbumPhoto | undefined = undefined;
  @State records: AlbumRecord[] = [];
  @State views: AlbumViewSummary = { mine: 0, partner: 0, recent: [] };
  @State loading: boolean = true;
  @State err: string = '';
  @State recText: string = '';
  @State busy: boolean = false;

  /** 大图缩放倍数（1 = 原始适配） */
  @State zoomScale: number = 1;
  /** 放大后的平移量（vp） */
  @State shiftX: number = 0;
  @State shiftY: number = 0;
  private zoomStart: number = 1;
  private shiftStartX: number = 0;
  private shiftStartY: number = 0;
  /** 视口宽度（vp），由 onAreaChange 量出来，用来算平移边界 */
  private viewW: number = 0;
  /** 本次打开只上报一次「我看了一次」：删除/撤销操作后的刷新不能重复计浏览 */
  private viewReported: boolean = false;
  /** 照片原始宽高比（宽/高），onComplete 拿到；未知时按容器比例兜底 */
  private imgRatio: number = 0;
  private readonly VIEW_H: number = 320;
  private readonly ZOOM_MAX: number = 4;

  aboutToAppear(): void {
    this.load();
  }

  /** 与来源处缩略图/卡片封面的 geometryTransition id 必须完全一致 */
  private hero(): string {
    return this.heroId.length > 0 ? this.heroId : `album_hero_${this.photoId}`;
  }

  private get myId(): string {
    const u = Session.getUser();
    return u !== undefined ? u.id : '';
  }

  /** 待确认的删除请求是不是我发起的 */
  private pendingMine(): boolean {
    const p = this.photo;
    return p !== undefined && p.pendingDelete !== null && p.pendingDelete.requesterId === this.myId;
  }

  private pendingId(): string {
    const p = this.photo;
    return p !== undefined && p.pendingDelete !== null ? p.pendingDelete.requestId : '';
  }

  private async load(): Promise<void> {
    this.loading = true;
    this.err = '';
    let ok: boolean = false;
    try {
      const d = await Api.albumDetail(this.photoId);
      this.photo = d.photo;
      this.records = d.records !== undefined ? d.records : [];
      this.views = d.views !== undefined ? d.views : { mine: 0, partner: 0, recent: [] };
      ok = true;
    } catch (e) {
      this.err = (e as Error).message;
    } finally {
      this.loading = false;
    }
    if (ok) {
      this.reportView();
    }
  }

  /** 打开即上报「我看了一次」；服务端 60 秒内同一人去重 */
  private async reportView(): Promise<void> {
    if (this.viewReported) {
      return;
    }
    this.viewReported = true;
    try {
      const r = await Api.albumView(this.photoId);
      if (r.views !== undefined) {
        this.views = r.views;
      }
    } catch (e) {
      // 上报失败不影响浏览
    }
  }

  private fullUrl(path: string): string {
    if (path.startsWith('http') || path.startsWith('data:')) {
      return path;
    }
    return `${ServerConfig.get()}${path}`;
  }

  /** 大图地址：接口回来之前先用网格带过来的，保证转场一开始就有内容 */
  private heroSrc(): string {
    const p: AlbumPhoto | undefined = this.photo;
    const raw: string = p !== undefined ? p.url : this.photoUrl;
    // 没地址就留空：空串拼上域名会变成服务器根地址，Image 会去拉一个不是图片的响应
    return raw.length > 0 ? this.fullUrl(raw) : '';
  }

  /**
   * Contain 之后（再乘缩放倍数）照片真正占的宽度/高度（vp）。
   *
   * 边界不能用容器尺寸算：竖长图按高度撑满、宽度本来就窄，放大后左右可能仍未溢出，
   * 用容器算会允许把图拖出视口露出底色。这里按照片真实比例还原 Contain 的显示尺寸。
   */
  private shownW(scale: number): number {
    const boxR: number = this.viewW > 0 ? this.viewW / this.VIEW_H : 1;
    const r: number = this.imgRatio > 0 ? this.imgRatio : boxR;
    return (r > boxR ? this.viewW : this.VIEW_H * r) * scale;
  }

  private shownH(scale: number): number {
    const boxR: number = this.viewW > 0 ? this.viewW / this.VIEW_H : 1;
    const r: number = this.imgRatio > 0 ? this.imgRatio : boxR;
    return (r > boxR ? this.viewW / r : this.VIEW_H) * scale;
  }

  /** 缩放后左右可以移动的最大距离（缩放以中心为基准，两侧各溢出这些） */
  private maxShiftX(scale: number): number {
    const over: number = this.shownW(scale) - this.viewW;
    return over > 0 ? over / 2 : 0;
  }

  private maxShiftY(scale: number): number {
    const over: number = this.shownH(scale) - this.VIEW_H;
    return over > 0 ? over / 2 : 0;
  }

  private clampShift(v: number, max: number): number {
    if (v > max) {
      return max;
    }
    if (v < -max) {
      return -max;
    }
    return v;
  }

  /** 手势结束收尾：倍率夹在 1~4，越界的位移弹回边界（缩回 1 倍时位移自动归零） */
  private settleZoom(): void {
    let s: number = this.zoomScale;
    if (s < 1) {
      s = 1;
    } else if (s > this.ZOOM_MAX) {
      s = this.ZOOM_MAX;
    }
    const mx: number = this.maxShiftX(s);
    const my: number = this.maxShiftY(s);
    this.getUIContext().animateTo({ duration: 200, curve: Curve.EaseOut }, (): void => {
      this.zoomScale = s;
      this.shiftX = this.clampShift(this.shiftX, mx);
      this.shiftY = this.clampShift(this.shiftY, my);
    });
  }

  private async addRecord(): Promise<void> {
    const body: string = this.recText.trim();
    if (body.length === 0 || this.busy) {
      return;
    }
    this.busy = true;
    try {
      const r = await Api.albumAddRecord(this.photoId, body);
      this.records.push(r.record);
      this.recText = '';
    } catch (e) {
      promptAction.showToast({ message: (e as Error).message, duration: 2000 });
    } finally {
      this.busy = false;
    }
  }

  private async delRecord(id: string): Promise<void> {
    try {
      await Api.albumDelRecord(this.photoId, id);
      this.records = this.records.filter((r: AlbumRecord): boolean => r.id !== id);
    } catch (e) {
      promptAction.showToast({ message: (e as Error).message, duration: 2000 });
    }
  }

  /** 把当前这张照片发到聊天（album_ref），封面用照片自己的地址 */
  private shareToChat(): void {
    const p: AlbumPhoto | undefined = this.photo;
    const url: string = p !== undefined ? p.url : this.photoUrl;
    if (this.photoId.length === 0 || url.length === 0) {
      return;
    }
    this.onShareToChat(this.photoId, url);
  }

  private async requestDelete(): Promise<void> {
    try {
      const r = await promptAction.showDialog({
        title: '删除这张照片？',
        message: '需要对方确认后才会真正删除。',
        buttons: [
          { text: '取消', color: '#666666' },
          { text: '发起删除', color: T.danger }
        ]
      });
      if (r.index !== 1) {
        return;
      }
      this.busy = true;
      await Api.albumRequestDelete(this.photoId);
      promptAction.showToast({ message: '已发起，等对方确认', duration: 1500 });
      await this.load();
    } catch (e) {
      promptAction.showToast({ message: (e as Error).message, duration: 2500 });
    } finally {
      this.busy = false;
    }
  }

  private async respondDelete(requestId: string, approve: boolean): Promise<void> {
    try {
      this.busy = true;
      await Api.albumRespondDelete(requestId, approve);
      promptAction.showToast({ message: approve ? '已删除' : '已拒绝', duration: 1500 });
      await this.load();
    } catch (e) {
      promptAction.showToast({ message: (e as Error).message, duration: 2500 });
    } finally {
      this.busy = false;
    }
  }

  private async cancelDelete(requestId: string): Promise<void> {
    try {
      this.busy = true;
      await Api.albumCancelDelete(requestId);
      promptAction.showToast({ message: '已撤销', duration: 1500 });
      await this.load();
    } catch (e) {
      promptAction.showToast({ message: (e as Error).message, duration: 2500 });
    } finally {
      this.busy = false;
    }
  }

  private fmtTime(ms: number): string {
    const d = new Date(ms);
    const mo = `${d.getMonth() + 1}`.padStart(2, '0');
    const dd = `${d.getDate()}`.padStart(2, '0');
    const hh = `${d.getHours()}`.padStart(2, '0');
    const mm = `${d.getMinutes()}`.padStart(2, '0');
    return `${mo}-${dd} ${hh}:${mm}`;
  }

  @Builder
  recordRow(r: AlbumRecord) {
    Row() {
      Column({ space: 3 }) {
        Text(r.body)
          .fontSize(T.fsBody)
          .fontColor(T.textPrimary)
          .width('100%')
        Row({ space: 6 }) {
          Text(r.authorId === this.myId ? '我' : 'TA')
            .fontSize(10)
            .fontColor(T.primary)
          Text(this.fmtTime(r.createdAt))
            .fontSize(10)
            .fontColor(T.textTertiary)
        }
      }
      .layoutWeight(1)
      .alignItems(HorizontalAlign.Start)

      if (r.authorId === this.myId) {
        Text('删除')
          .fontSize(11)
          .fontColor(T.textTertiary)
          .onClick((): void => {
            this.delRecord(r.id);
          })
      }
    }
    .width('100%')
    .padding(12)
    .borderRadius(T.rTile)
    .backgroundColor(T.surface)
  }

  build() {
    Stack() {
      // 底色单独一层：转场时大图在上面飞，这层淡入淡出，避免整屏白一下
      Column()
        .width('100%')
        .height('100%')
        .backgroundColor(T.bg)
        .transition(TransitionEffect.OPACITY.animation({ duration: 240, curve: Curve.EaseOut }))

      Column() {
        NavBar({
          title: '照片',
          onBack: (): void => {
            this.onClose();
          }
        })

        Scroll() {
          Column({ space: 14 }) {
            // 这行高度固定、始终存在：加载完成后若把它抽掉，大图会被上顶一截，
            // 恰好撞上 360ms 的转场就会看到「飞一半跳一下」
            Row({ space: 6 }) {
              Text(this.loading && this.photo === undefined ? '正在读取记录…' : '')
                .fontSize(11)
                .fontColor(T.textTertiary)
            }
            .width('100%')
            .height(16)

            // 大图：与网格缩略图共享元素，点开/返回由它完成「放大 / 缩回」。
            // 就地支持双指缩放 + 放大后单指拖动，不再跳全屏看图页
            Stack() {
              // 平移层单独一层：它不跟着缩放，translate 就是 1:1 的 vp，位移量不用换算
              Stack() {
                Image(this.heroSrc())
                  .width('100%')
                  .height('100%')
                  .objectFit(ImageFit.Contain)
                  .backgroundColor(T.sunken)
                  // 圆角只给 1 倍时用：转场飞行中的替身要跟缩略图圆角一致；
                  // 放大后圆角会跟着一起被放大，所以放大时交回外层裁剪
                  .borderRadius(this.zoomScale > 1.001 ? 0 : T.rTile)
                  .scale({ x: this.zoomScale, y: this.zoomScale })
                  // HDR：默认 STANDARD 会把高光压回 SDR；相册看的就是原图，这里放开
                  .dynamicRangeMode(DynamicRangeMode.HIGH)
                  .hdrBrightness(1)
                  .geometryTransition(this.hero())
                  .onComplete((event): void => {
                    // 记录原始比例，拖动边界才不会被算成「整块视口都是图」
                    if (event !== undefined && event.width > 0 && event.height > 0) {
                      this.imgRatio = event.width / event.height;
                    }
                  })
              }
              .width('100%')
              .height('100%')
              .translate({ x: this.shiftX, y: this.shiftY })
            }
            .width('100%')
            .height(this.VIEW_H)
            .backgroundColor(T.sunken)
            .borderRadius(T.rTile)
            .clip(true)
            .gesture(
              GestureGroup(GestureMode.Parallel,
                PinchGesture({ fingers: 2 })
                  .onActionStart((): void => {
                    this.zoomStart = this.zoomScale;
                  })
                  .onActionUpdate((e: GestureEvent): void => {
                    let s: number = this.zoomStart * e.scale;
                    if (s < 1) {
                      s = 1;
                    } else if (s > this.ZOOM_MAX) {
                      s = this.ZOOM_MAX;
                    }
                    this.zoomScale = s;
                  })
                  .onActionEnd((): void => {
                    this.settleZoom();
                  }),
                PanGesture({ fingers: 1, distance: 5 })
                  .onActionStart((): void => {
                    this.shiftStartX = this.shiftX;
                    this.shiftStartY = this.shiftY;
                  })
                  .onActionUpdate((e: GestureEvent): void => {
                    if (this.zoomScale <= 1.001) {
                      return;
                    }
                    this.shiftX = this.clampShift(this.shiftStartX + e.offsetX, this.maxShiftX(this.zoomScale));
                    this.shiftY = this.clampShift(this.shiftStartY + e.offsetY, this.maxShiftY(this.zoomScale));
                  })
              )
            )
            .onGestureJudgeBegin((info: GestureInfo, event: BaseGestureEvent): GestureJudgeResult => {
              // 没放大时单指拖动要让给外层 Scroll，否则手指落在图片上页面就滚不动了
              if (info.type === GestureControl.GestureType.PAN_GESTURE && this.zoomScale <= 1.001) {
                return GestureJudgeResult.REJECT;
              }
              return GestureJudgeResult.CONTINUE;
            })
            .onAreaChange((oldArea: Area, newArea: Area): void => {
              this.viewW = Number(newArea.width);
            })

            if (this.err.length > 0) {
              Text(this.err)
                .fontSize(T.fsBody)
                .fontColor(T.textSecondary)
                .width('100%')
                .textAlign(TextAlign.Center)
            }

            if (this.photo !== undefined) {
              // 浏览次数
              Text(`你看了 ${this.views.mine} 次 · TA 看了 ${this.views.partner} 次`)
                .fontSize(11)
                .fontColor(T.textTertiary)
                .width('100%')
                .textAlign(TextAlign.Center)

              // 删除状态区
              if (this.photo.state === 'deleted') {
                Text('这张照片已删除')
                  .fontSize(T.fsBody)
                  .fontColor(T.textTertiary)
                  .width('100%')
                  .padding(14)
                  .textAlign(TextAlign.Center)
              } else if (this.photo.state === 'pending_delete' && this.photo.pendingDelete !== null) {
                Column({ space: 10 }) {
                  Text(this.pendingMine() ? '等待对方确认删除' : 'TA 请求删除这张照片')
                    .fontSize(13)
                    .fontWeight(FontWeight.Medium)
                    .fontColor(T.amberText)
                    .width('100%')
                  if (this.pendingMine()) {
                    Button('撤销删除')
                      .width('100%')
                      .height(44)
                      .fontColor(T.primary)
                      .backgroundColor(T.surface)
                      .borderRadius(22)
                      .enabled(!this.busy)
                      .onClick((): void => {
                        this.cancelDelete(this.pendingId());
                      })
                  } else {
                    Row({ space: 10 }) {
                      Button('拒绝')
                        .layoutWeight(1)
                        .height(44)
                        .fontColor(T.textSecondary)
                        .backgroundColor(T.surface)
                        .borderRadius(22)
                        .enabled(!this.busy)
                        .onClick((): void => {
                          this.respondDelete(this.pendingId(), false);
                        })
                      Button('同意删除')
                        .layoutWeight(1)
                        .height(44)
                        .fontColor(Color.White)
                        .backgroundColor(T.danger)
                        .borderRadius(22)
                        .enabled(!this.busy)
                        .onClick((): void => {
                          this.respondDelete(this.pendingId(), true);
                        })
                    }
                    .width('100%')
                  }
                }
                .width('100%')
                .padding(14)
                .borderRadius(T.rTile)
                .backgroundColor(T.amberBg)
              } else {
                Column({ space: 10 }) {
                  // 发到聊天：发一条 kind=album_ref 的消息，对方点开能直接回到这张照片
                  Button('发到聊天')
                    .width('100%')
                    .height(44)
                    .fontColor(T.primary)
                    .backgroundColor(T.primarySoft)
                    .borderRadius(22)
                    .enabled(!this.busy)
                    .onClick((): void => {
                      this.shareToChat();
                    })
                  Button('删除这张照片')
                    .width('100%')
                    .height(44)
                    .fontColor(T.danger)
                    .backgroundColor(T.surface)
                    .borderRadius(22)
                    .enabled(!this.busy)
                    .onClick((): void => {
                      this.requestDelete();
                    })
                }
                .width('100%')
              }

              // 背面记录
              Text(`记录 · ${this.records.length}`)
                .fontSize(13)
                .fontWeight(FontWeight.Medium)
                .fontColor(T.textPrimary)
                .width('100%')

              ForEach(this.records, (r: AlbumRecord): void => {
                this.recordRow(r)
              }, (r: AlbumRecord): string => r.id)

              // 写记录
              Row({ space: 8 }) {
                TextInput({ text: this.recText, placeholder: '写一句，留在这张照片的背面…' })
                  .height(44)
                  .fontSize(T.fsBody)
                  .backgroundColor(T.sunken)
                  .borderRadius(22)
                  .layoutWeight(1)
                  .onChange((v: string): void => {
                    this.recText = v;
                  })
                  .onSubmit((): void => {
                    this.addRecord();
                  })
                Button('写下')
                  .height(44)
                  .fontSize(13)
                  .fontColor(Color.White)
                  .backgroundColor(T.primary)
                  .borderRadius(22)
                  .enabled(!this.busy)
                  .onClick((): void => {
                    this.addRecord();
                  })
              }
              .width('100%')
            }
          }
          .width('100%')
          .padding({ left: T.pagePadding, right: T.pagePadding, bottom: 40 })
          .alignItems(HorizontalAlign.Start)
        }
        .layoutWeight(1)
        .scrollBar(BarState.Off)
        .align(Alignment.TopStart)
      }
      .width('100%')
      .height('100%')
    }
    .width('100%')
    .height('100%')
    .alignContent(Alignment.TopStart)
  }
}
