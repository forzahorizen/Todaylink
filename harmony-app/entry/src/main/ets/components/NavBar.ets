import { router, window } from '@kit.ArkUI';
import { T } from '../theme/Tokens';

/**
 * 二级页面通用顶栏：返回 + 居中标题。
 *
 * 窗口在 Index 里设成了 layoutFullScreen，页面从屏幕最顶开始排，
 * 自绘顶栏不会自动避让，标题会被状态栏/前置摄像头挖孔压住。
 * 这里统一把那段高度算进 padding，各页面不用再各写一遍。
 */
let cachedTopInset: number = -1;

@Component
export struct NavBar {
  @Prop title: string = '';
  /** 自定义返回：不传就按页面栈返回（浮层类界面要传，它不在路由栈里） */
  onBack?: () => void;
  @State topInset: number = 0;

  aboutToAppear(): void {
    if (cachedTopInset >= 0) {
      this.topInset = cachedTopInset;
      return;
    }
    try {
      window.getLastWindow(getContext(this)).then((win: window.Window) => {
        const sys: window.AvoidArea = win.getWindowAvoidArea(window.AvoidAreaType.TYPE_SYSTEM);
        const vp: number = px2vp(sys.topRect.height);
        // 窗口还没就绪时可能拿到 0，这种值不缓存，留给下一个页面重试
        if (vp > 0) {
          cachedTopInset = vp;
        }
        this.topInset = vp;
      }).catch((): void => {
        // 取不到就按 0 处理，至少不会把内容挡住两遍
      });
    } catch (e) {
      // 忽略
    }
  }

  build() {
    Row() {
      Text('← 返回')
        .fontSize(15)
        .fontColor(T.primary)
        .onClick((): void => {
          const cb: (() => void) | undefined = this.onBack;
          if (cb !== undefined) {
            cb();
          } else {
            router.back();
          }
        })
      Blank()
      Text(this.title)
        .fontSize(17)
        .fontWeight(FontWeight.Medium)
        .fontColor(T.textPrimary)
      Blank()
      // 右侧站一个和返回键等宽的隐形占位：两边等宽，标题才是屏幕正中，
      // 否则被「← 返回」挤到偏右（原来这里只放了 3 个空格，宽度对不上）
      Text('← 返回')
        .fontSize(15)
        .visibility(Visibility.Hidden)
    }
    .width('100%')
    .padding({ left: 16, right: 16, top: this.topInset + 8, bottom: 8 })
  }
}
