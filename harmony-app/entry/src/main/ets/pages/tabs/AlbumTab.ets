import { Api } from '../../net/Api';
import { AlbumPhoto, AlbumPendingItem } from '../../net/ApiModels';
import { ServerConfig } from '../../core/ServerConfig';
import { AlbumPicker } from '../../core/AlbumPicker';
import { Session } from '../../store/Session';
import { T } from '../../theme/Tokens';
import { promptAction } from '@kit.ArkUI';

/**
 * 共享照片库 tab：三列瀑布式缩略图 + 添加 / 刷新 + 删除请求提示。
 *
 * 数据自己拉（Api.albumList），只从父页面接收 albumTick 用于「从详情返回后刷新」。
 * 挂载时（切到本 tab）也会加载一次。真实状态同步走 WS 的事件先不接，
 * 进相册 / 刷新即可看到对方新传的照片。
 *
 * 详情不再是独立页面：点击只是把 id/url 交给 Index，由 Index 在根 Stack 里
 * 浮起 AlbumDetailView。这样缩略图和大图在同一棵树上，能用 geometryTransition
 * 做「点开放大 / 返回缩回」的共享元素转场。
 */
@Component
export struct AlbumTab {
  /** 父页面在返回详情页时自增，触发本组件重拉 */
  @Prop @Watch('onTick') albumTick: number = 0;
  /** 点开某张照片：交给 Index 弹出详情浮层（id + 原始 url） */
  onOpenPhoto: (id: string, url: string) => void = () => {
  };

  @State photos: AlbumPhoto[] = [];
  @State nextCursor: string = '';
  @State pending: AlbumPendingItem[] = [];
  @State loading: boolean = true;
  @State loadingMore: boolean = false;
  @State uploading: boolean = false;
  @State notPaired: boolean = false;
  @State errText: string = '';

  aboutToAppear(): void {
    this.loadFirst();
  }

  onTick(): void {
    this.loadFirst();
  }

  private get myId(): string {
    const u = Session.getUser();
    return u !== undefined ? u.id : '';
  }

  private isMyPending(p: AlbumPhoto): boolean {
    return p.pendingDelete !== null && p.pendingDelete.requesterId === this.myId;
  }

  private async loadFirst(): Promise<void> {
    this.loading = true;
    this.errText = '';
    this.notPaired = false;
    try {
      const r = await Api.albumList('', 40);
      this.photos = r.photos !== undefined ? r.photos : [];
      this.nextCursor = r.nextCursor !== undefined && r.nextCursor !== null ? r.nextCursor : '';
    } catch (e) {
      this.photos = [];
      this.nextCursor = '';
      const m: string = (e as Error).message;
      if (m.indexOf('配对') >= 0) {
        this.notPaired = true;
      } else {
        this.errText = m;
      }
    } finally {
      this.loading = false;
    }
    this.loadPending();
  }

  private async loadPending(): Promise<void> {
    try {
      const r = await Api.albumPendingDeletes();
      this.pending = r.requests !== undefined ? r.requests : [];
    } catch (e) {
      // 拉不到不影响主列表
    }
  }

  private async loadMore(): Promise<void> {
    if (this.loadingMore || this.nextCursor.length === 0) {
      return;
    }
    this.loadingMore = true;
    try {
      const r = await Api.albumList(this.nextCursor, 40);
      const more = r.photos !== undefined ? r.photos : [];
      this.photos = this.photos.concat(more);
      this.nextCursor = r.nextCursor !== undefined && r.nextCursor !== null ? r.nextCursor : '';
    } catch (e) {
      promptAction.showToast({ message: (e as Error).message, duration: 2000 });
    } finally {
      this.loadingMore = false;
    }
  }

  private async addPhoto(): Promise<void> {
    if (this.uploading) {
      return;
    }
    const p = await AlbumPicker.pick();
    if (p === undefined) {
      return;
    }
    this.uploading = true;
    try {
      const r = await Api.albumUpload(p.dataUri, p.width, p.height);
      if (!r.ok) {
        // 同内容已在相册：服务端把已有那张一起返回了，提示并直接打开它
        if (r.code === 'ALBUM_DUPLICATE') {
          promptAction.showToast({ message: '这张照片已在相册里', duration: 1500 });
          if (r.photo !== null && r.photo !== undefined) {
            this.openPhoto(r.photo);
          } else {
            // 并发兜底分支可能不给 photo：至少刷新列表，不能提示「已加入相册」
            await this.loadFirst();
          }
          return;
        }
        promptAction.showToast({
          message: r.message !== undefined && r.message.length > 0 ? r.message : '上传失败，请稍后再试',
          duration: 2500
        });
        return;
      }
      promptAction.showToast({ message: '已加入相册', duration: 1500 });
      await this.loadFirst();
    } catch (e) {
      promptAction.showToast({ message: (e as Error).message, duration: 2500 });
    } finally {
      this.uploading = false;
    }
  }

  private openPhoto(p: AlbumPhoto): void {
    this.onOpenPhoto(p.id, p.url);
  }

  private fullUrl(path: string): string {
    if (path.startsWith('http') || path.startsWith('data:')) {
      return path;
    }
    return `${ServerConfig.get()}${path}`;
  }

  /** 每行 3 张，返回每行的起始下标 */
  private rowStarts(): number[] {
    const n: number = Math.ceil(this.photos.length / 3);
    const arr: number[] = [];
    for (let i = 0; i < n; i++) {
      arr.push(i * 3);
    }
    return arr;
  }

  /** 待我确认的删除请求数（对方发起的） */
  private incoming(): number {
    let c: number = 0;
    for (const p of this.pending) {
      if (!p.mine) {
        c++;
      }
    }
    return c;
  }

  @Builder
  photoCell(p: AlbumPhoto) {
    Stack({ alignContent: Alignment.BottomEnd }) {
      Image(this.fullUrl(p.url))
        .width('100%')
        .aspectRatio(1)
        .objectFit(ImageFit.Cover)
        .borderRadius(T.rTile)
        // 与详情浮层的大图共享元素：同一个 id，点开/返回自动「放大 / 缩回」
        .geometryTransition(`album_hero_${p.id}`)
      if (p.state === 'pending_delete') {
        Text(this.isMyPending(p) ? '等待对方确认' : '待你确认')
          .fontSize(9)
          .fontColor(Color.White)
          .padding({ left: 6, right: 6, top: 2, bottom: 2 })
          .borderRadius(6)
          .backgroundColor(this.isMyPending(p) ? T.textSecondary : T.warning)
          .margin({ right: 6, bottom: 6 })
      }
    }
    .layoutWeight(1)
    .onClick((): void => {
      this.openPhoto(p);
    })
  }

  build() {
    Column({ space: 12 }) {
      // 头部：标题 + 刷新 / 添加
      Row() {
        Text(this.photos.length > 0 ? `共 ${this.photos.length} 张` : '共享照片库')
          .fontSize(13)
          .fontWeight(FontWeight.Medium)
          .fontColor(T.textPrimary)
        Blank()
        Text(this.loading ? '加载中…' : '刷新')
          .fontSize(11)
          .fontColor(this.loading ? T.textTertiary : T.primary)
          .padding({ left: 10, right: 10, top: 5, bottom: 5 })
          .borderRadius(12)
          .backgroundColor(T.primarySoft)
          .onClick((): void => {
            if (!this.loading) {
              this.loadFirst();
            }
          })
        Button(this.uploading ? '上传中…' : '+ 添加照片')
          .height(30)
          .fontSize(12)
          .fontColor(Color.White)
          .backgroundColor(T.primary)
          .borderRadius(15)
          .enabled(!this.uploading)
          .onClick((): void => {
            this.addPhoto();
          })
      }
      .width('100%')

      // 待我确认的删除请求
      if (this.incoming() > 0) {
        Row({ space: 8 }) {
          Text(`TA 请求删除 ${this.incoming()} 张照片，点开带「待你确认」的照片处理`)
            .fontSize(11)
            .fontColor(T.amberText)
            .layoutWeight(1)
        }
        .width('100%')
        .padding(12)
        .borderRadius(T.rTile)
        .backgroundColor(T.amberBg)
      }

      // 错误 / 未配对 / 空态
      if (this.loading && this.photos.length === 0) {
        Text('加载中…')
          .fontSize(T.fsBody)
          .fontColor(T.textTertiary)
          .width('100%')
          .margin({ top: 40 })
          .textAlign(TextAlign.Center)
      } else if (this.notPaired) {
        Text('配对之后，你们共享的照片会出现在这里')
          .fontSize(T.fsBody)
          .fontColor(T.textSecondary)
          .width('100%')
          .margin({ top: 40 })
          .textAlign(TextAlign.Center)
      } else if (this.errText.length > 0) {
        Text(this.errText)
          .fontSize(T.fsBody)
          .fontColor(T.textSecondary)
          .width('100%')
          .margin({ top: 40 })
          .textAlign(TextAlign.Center)
      } else if (this.photos.length === 0) {
        Text('还没有照片，点上方「+ 添加照片」上传第一张')
          .fontSize(T.fsBody)
          .fontColor(T.textSecondary)
          .width('100%')
          .margin({ top: 40 })
          .textAlign(TextAlign.Center)
      } else {
        // 三列网格
        ForEach(this.rowStarts(), (start: number): void => {
          Row({ space: 8 }) {
            ForEach([0, 1, 2], (off: number): void => {
              if (start + off < this.photos.length) {
                this.photoCell(this.photos[start + off])
              } else {
                Blank().layoutWeight(1)
              }
            }, (off: number): string =>
              `${start}_${off}_${start + off < this.photos.length ? this.photos[start + off].id : 'blank'}`)
          }
          .width('100%')
        }, (start: number): string => `row_${start}_${this.photos[start] !== undefined ? this.photos[start].id : ''}`)

        if (this.nextCursor.length > 0) {
          Text(this.loadingMore ? '加载中…' : '加载更多')
            .fontSize(12)
            .fontColor(T.primary)
            .width('100%')
            .padding({ top: 8, bottom: 8 })
            .textAlign(TextAlign.Center)
            .onClick((): void => {
              this.loadMore();
            })
        }
      }
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
  }
}
