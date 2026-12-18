import { uiMaterial } from '@kit.ArkUI';
import { T } from '../theme/Tokens';

/**
 * 正式版底部导航栏：`Tabs` 内核 + 官方沉浸光感材质。
 *
 * 为什么必须是 Tabs：自绘容器（Column/Stack/Row）挂 `systemMaterial` 会被系统判为
 * `Material inactive: out of scope`，只有横向 `Tabs` 且 `barPosition: End` 的 TabBar
 * 区域才真正渲染磨砂（hilog 与截图双重验证，见 `docs/09`）。
 *
 * 用法上它只当"栏"用：5 个 `TabContent` 都是空的，切换由外层 `tab` 驱动。
 * 内容仍留在 `Index.ets` 里按 `this.tab` 渲染，这样聊天页的键盘/滚动逻辑完全不动。
 */
@Component
export struct NavBarTabs {
  /** 当前选中项（受控）。变化时颜色进度跟着平滑推进 */
  @Prop @Watch('syncProgress') tab: number = 0;
  /** 聊天未读角标 */
  @Prop unread: number = 0;
  /** 是否启用系统材质（关掉退回纯透明，仅用于对比） */
  @Prop material: boolean = true;
  onSelect: (index: number) => void = (): void => {};

  /**
   * 选中进度的连续值（0~3，可带小数）。
   * Tabs 切换会重建 tabBar 节点，`animateTo` 对"条件表达式算出的颜色"插值不上，
   * 所以自己维护中间值：由 animateTo 平滑推进，颜色按它逐帧混合。
   */
  @State progress: number = 0;

  private readonly BAR_H: number = 66;
  /** 选中态主色：天蓝（sky-500） */
  private readonly SEL_COLOR: string = '#0EA5E9';
  private labels: string[] = ['位置', '聊天', '照片库', '报告', '我的'];

  /**
   * 材质：超薄 + 15% 白，按压有弹性形变，触点流光用中饱和天蓝。
   * 流光色不用更亮的近白色（白磨砂上对比太低），也不用到 #38BDF8（太饱和显脏），
   * 取 sky-300 这一档。
   */
  private mat: uiMaterial.ImmersiveMaterial = new uiMaterial.ImmersiveMaterial({
    style: uiMaterial.ImmersiveStyle.ULTRA_THIN,
    materialColor: '#26FFFFFF',
    interactive: true,
    lightEffect: { color: '#7DD3FC' }
  });

  aboutToAppear(): void {
    this.progress = this.tab;
  }

  /** 外部 tab 变化 → 进度平滑推进（@Watch 触发） */
  syncProgress(): void {
    this.getUIContext().animateTo({ duration: 260, curve: Curve.EaseOut }, (): void => {
      this.progress = this.tab;
    });
  }

  /** 两个 #RRGGBB 按 t（0~1）线性混合 */
  private blend(a: string, b: string, t: number): string {
    const pa: number = parseInt(a.slice(1), 16);
    const pb: number = parseInt(b.slice(1), 16);
    const ar: number = (pa >> 16) & 0xFF;
    const ag: number = (pa >> 8) & 0xFF;
    const ab: number = pa & 0xFF;
    const br: number = (pb >> 16) & 0xFF;
    const bg: number = (pb >> 8) & 0xFF;
    const bb: number = pb & 0xFF;
    const r: number = Math.round(ar + (br - ar) * t);
    const g: number = Math.round(ag + (bg - ag) * t);
    const bl: number = Math.round(ab + (bb - ab) * t);
    const hex: string = ((1 << 24) + (r << 16) + (g << 8) + bl).toString(16);
    return '#' + hex.slice(1);
  }

  /** 该 tab 距离当前进度的亲近度：选中为 1，相邻一格衰减到 0 */
  private selT(index: number): number {
    return Math.max(0, 1 - Math.abs(this.progress - index));
  }

  private tabColor(index: number): string {
    return this.blend('#94A3B8', this.SEL_COLOR, this.selT(index));
  }

  private iconColor(index: number): ResourceColor {
    return this.tabColor(index);
  }

  /** 与 GlassNavBar 完全一致的图标画法（基础图形按 vp 拼，不用 Path） */
  @Builder
  tabIcon(index: number) {
    if (index === 0) {
      Column() {
        Circle({ width: 15, height: 15 }).fill(this.iconColor(index))
        Polygon()
          .width(7)
          .height(6)
          .points([[0, 0], [7, 0], [3.5, 6]])
          .fill(this.iconColor(index))
          .margin({ top: -2 })
      }
      .width(24)
      .height(24)
      .justifyContent(FlexAlign.Center)
    } else if (index === 1) {
      Column() {
        Rect().width(19).height(13).radius(5).fill(this.iconColor(index))
        Polygon()
          .width(6)
          .height(5)
          .points([[0, 0], [6, 0], [0, 5]])
          .fill(this.iconColor(index))
          .margin({ top: -1, left: -4 })
      }
      .width(24)
      .height(24)
      .alignItems(HorizontalAlign.Center)
      .justifyContent(FlexAlign.Center)
    } else if (index === 2) {
      // 照片库：圆角相框 + 太阳 + 山（剪影）
      Stack() {
        Rect()
          .width(20)
          .height(14)
          .radius(3)
          .fill(Color.Transparent)
          .stroke(this.iconColor(index))
          .strokeWidth(1.8)
          .position({ x: 2, y: 5 })
        Circle({ width: 3.5, height: 3.5 })
          .fill(this.iconColor(index))
          .position({ x: 5, y: 7.5 })
        Polygon()
          .width(9)
          .height(6)
          .points([[0, 0], [9, 0], [4.5, 6]])
          .fill(this.iconColor(index))
          .position({ x: 12, y: 12 })
      }
      .width(24)
      .height(24)
    } else if (index === 3) {
      Row({ space: 3 }) {
        Rect().width(4).height(9).radius(2).fill(this.iconColor(index)).margin({ top: 9 })
        Rect().width(4).height(14).radius(2).fill(this.iconColor(index)).margin({ top: 4 })
        Rect().width(4).height(18).radius(2).fill(this.iconColor(index))
      }
      .width(24)
      .height(24)
      .alignItems(VerticalAlign.Bottom)
      .justifyContent(FlexAlign.Center)
    } else {
      Column({ space: 2 }) {
        Circle({ width: 9, height: 9 }).fill(this.iconColor(index))
        Rect().width(17).height(7).radius(4).fill(this.iconColor(index))
      }
      .width(24)
      .height(24)
      .justifyContent(FlexAlign.Center)
    }
  }

  /**
   * 自定义 tabBar：不画自绘底（药丸/高亮块），选中态只靠颜色渐变，
   * 底栏整体交给系统材质，按压形变与流光也由材质负责。
   */
  @Builder
  tabBarItem(index: number) {
    Column({ space: 2 }) {
      Stack({ alignContent: Alignment.TopEnd }) {
        Row() {
          this.tabIcon(index)
        }
        .width(24)
        .height(24)
        .justifyContent(FlexAlign.Center)

        if (index === 1 && this.unread > 0) {
          Text(this.unread > 99 ? '99+' : `${this.unread}`)
            .fontSize(9)
            .fontColor(Color.White)
            .padding({ left: 4, right: 4, top: 1, bottom: 1 })
            .borderRadius(8)
            .backgroundColor(T.danger)
            .margin({ top: -5, right: -8 })
        }
      }
      .width(24)
      .height(24)

      Text(this.labels[index])
        .fontSize(T.fsCaption)
        .fontWeight(this.selT(index) > 0.5 ? FontWeight.Medium : FontWeight.Normal)
        .fontColor(this.tabColor(index))
    }
    .width('100%')
    .height(this.BAR_H)
    .justifyContent(FlexAlign.Center)
  }

  /**
   * TabContent 只作占位：真实内容由 Index 按 tab 渲染。
   * 必须点击穿透，否则这层空容器会盖住整页、拦掉所有手势。
   */
  @Builder
  emptyPage() {
    Row()
      .width('100%')
      .height('100%')
      .hitTestBehavior(HitTestMode.Transparent)
  }

  build() {
    Tabs({ barPosition: BarPosition.End, index: this.tab }) {
      TabContent() {
        this.emptyPage()
      }
      .tabBar(this.tabBarItem(0))

      TabContent() {
        this.emptyPage()
      }
      .tabBar(this.tabBarItem(1))

      TabContent() {
        this.emptyPage()
      }
      .tabBar(this.tabBarItem(2))

      TabContent() {
        this.emptyPage()
      }
      .tabBar(this.tabBarItem(3))

      TabContent() {
        this.emptyPage()
      }
      .tabBar(this.tabBarItem(4))
    }
    .barMode(BarMode.Fixed)
    .barHeight(this.BAR_H)
    // 底栏浮在内容上；本组件内容为空，只借用它的 TabBar 区域
    .barOverlap(true)
    // 禁止左右滑动切页：切页要由外层内容决定，这里滑了会与主体不同步
    .scrollable(false)
    .barFloatingStyle({
      // 完全照实验页：不传 barBottomMargin。传 0 会让材质板被撑成"外圈大胶囊"，
      // 与内容区形成双层边框——之前那个"灰框"就是这么来的
      systemMaterial: this.material ? this.mat : uiMaterial.Material.empty
    })
    // 点击优先（实测 onChange 有时不回调），两处都兜住
    .onTabBarClick((i: number): void => {
      if (this.tab !== i) {
        this.onSelect(i);
      }
    })
    .onChange((i: number): void => {
      if (this.tab !== i) {
        this.onSelect(i);
      }
    })
    .width('100%')
    // 和实验页一致：**占满整屏**，胶囊浮在底部。
    // 也不再设 backgroundColor / barBackgroundColor —— 实验页没设这些，多设反而多出一层。
    .height('100%')
  }
}
