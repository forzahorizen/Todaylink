/**
 * 全屏图片浮层（聊天图片用）。
 *
 * 为什么不做成 pages/ImageViewer 独立页面：要和聊天里的缩略图做「从哪来、回哪去」的
 * 共享元素转场，而 geometryTransition 只在同一页面内生效。所以这一层由 Index 根 Stack
 * 渲染，和 ChatTab 的气泡在同一棵树上，两边用同一个 id（chat_pic_<消息id>）。
 *
 * 背景黑幕单独一层：挂载时 0→1 淡入、收起时 1→0 淡出，
 * 图片本身不透明，全程压在上面，转场时不会看到整屏闪黑。
 */
@Component
export struct PhotoViewer {
  /** 大图地址 */
  @Prop src: string = '';
  /** 与聊天缩略图共用的共享元素 id */
  @Prop heroId: string = '';
  /** Index 在收起的 animateTo 里置 true，用来把黑幕淡掉 */
  @Prop @Watch('onClosingChanged') closing: boolean = false;
  /** 点一下（未放大时）关闭 */
  onClose: () => void = (): void => {
  };

  @State zoom: number = 1;
  @State tx: number = 0;
  @State ty: number = 0;
  /** 黑幕不透明度：内部自己淡入淡出，不依赖父组件的动画时序 */
  @State dim: number = 0;

  private baseZoom: number = 1;
  private baseX: number = 0;
  private baseY: number = 0;
  private viewW: number = 0;
  private viewH: number = 0;
  /** 图片原始宽高比（宽/高），onComplete 拿到；未知时按视口比例兜底 */
  private imgRatio: number = 0;
  private readonly ZOOM_MAX: number = 4;

  aboutToAppear(): void {
    this.getUIContext().animateTo({ duration: 200, curve: Curve.EaseOut }, (): void => {
      this.dim = 1;
    });
  }

  private onClosingChanged(): void {
    if (this.closing) {
      // 收起时把倍率/位移一起归零：不然缩回气泡的过程中还带着放大倍数，落点会显得偏大
      this.getUIContext().animateTo({ duration: 240, curve: Curve.EaseOut }, (): void => {
        this.dim = 0;
        this.zoom = 1;
        this.tx = 0;
        this.ty = 0;
      });
    }
  }

  /** Contain 之后照片真正占的宽度（未乘倍率） */
  private fitW(): number {
    if (this.viewW <= 0 || this.viewH <= 0) {
      return 0;
    }
    const r: number = this.imgRatio > 0 ? this.imgRatio : this.viewW / this.viewH;
    return this.viewW / r <= this.viewH ? this.viewW : this.viewH * r;
  }

  private fitH(): number {
    if (this.viewW <= 0 || this.viewH <= 0) {
      return 0;
    }
    const r: number = this.imgRatio > 0 ? this.imgRatio : this.viewW / this.viewH;
    return this.viewW / r <= this.viewH ? this.viewW / r : this.viewH;
  }

  private maxShiftX(scale: number): number {
    const over: number = this.fitW() * scale - this.viewW;
    return over > 0 ? over / 2 : 0;
  }

  private maxShiftY(scale: number): number {
    const over: number = this.fitH() * scale - this.viewH;
    return over > 0 ? over / 2 : 0;
  }

  /** 松手后把倍率和位移都夹回边界，不要停在半截 */
  private settle(): void {
    const s: number = Math.max(1, Math.min(this.ZOOM_MAX, this.zoom));
    const mx: number = this.maxShiftX(s);
    const my: number = this.maxShiftY(s);
    const nx: number = Math.max(-mx, Math.min(mx, this.tx));
    const ny: number = Math.max(-my, Math.min(my, this.ty));
    if (Math.abs(s - this.zoom) > 0.001 || Math.abs(nx - this.tx) > 0.5 || Math.abs(ny - this.ty) > 0.5) {
      this.getUIContext().animateTo({ duration: 200, curve: Curve.Friction }, (): void => {
        this.zoom = s;
        this.tx = nx;
        this.ty = ny;
      });
    }
  }

  build() {
    Stack({ alignContent: Alignment.Center }) {
      Column() {
      }
      .width('100%')
      .height('100%')
      .backgroundColor(Color.Black)
      .opacity(this.dim)
      .onClick((): void => {
        // 点在图片外的黑幕上也关闭
        if (this.zoom <= 1.001) {
          this.onClose();
        }
      })

      Image(this.src)
        .width('100%')
        .height('100%')
        .objectFit(ImageFit.Contain)
        // HDR：默认 STANDARD 会把高光压回 SDR，这里显式放开
        .dynamicRangeMode(DynamicRangeMode.HIGH)
        .hdrBrightness(1)
        .scale({ x: this.zoom, y: this.zoom })
        .translate({ x: this.tx, y: this.ty })
        .geometryTransition(this.heroId)
        .onComplete((event): void => {
          // 记录原始比例，放大后的拖动边界才不会被算成「整块视口都是图」
          if (event !== undefined && event.width > 0 && event.height > 0) {
            this.imgRatio = event.width / event.height;
          }
        })
        .gesture(
          GestureGroup(GestureMode.Parallel,
            PinchGesture({ fingers: 2 })
              .onActionStart((): void => {
                this.baseZoom = this.zoom;
              })
              .onActionUpdate((e: GestureEvent): void => {
                this.zoom = Math.max(1, Math.min(this.ZOOM_MAX, this.baseZoom * e.scale));
              })
              .onActionEnd((): void => {
                this.settle();
              }),
            PanGesture({ fingers: 1, distance: 5 })
              .onActionStart((): void => {
                this.baseX = this.tx;
                this.baseY = this.ty;
              })
              .onActionUpdate((e: GestureEvent): void => {
                if (this.zoom <= 1.001) {
                  return;
                }
                const mx: number = this.maxShiftX(this.zoom);
                const my: number = this.maxShiftY(this.zoom);
                this.tx = Math.max(-mx, Math.min(mx, this.baseX + e.offsetX));
                this.ty = Math.max(-my, Math.min(my, this.baseY + e.offsetY));
              })
              .onActionEnd((): void => {
                this.settle();
              })
          )
        )
        .onClick((): void => {
          if (this.zoom <= 1.001) {
            this.onClose();
          }
        })
    }
    .width('100%')
    .height('100%')
    .onAreaChange((oldArea: Area, newArea: Area): void => {
      this.viewW = Number(newArea.width);
      this.viewH = Number(newArea.height);
    })
  }
}
