import { router } from '@kit.ArkUI';
import { uiMaterial } from '@kit.ArkUI';
import { window } from '@kit.ArkUI';
import { T } from '../theme/Tokens';

/**
 * 官方 `Tabs` 容器版导航栏——**实验页**，不参与主流程。
 *
 * 背景：自绘容器挂 `systemMaterial` 会被系统判为 out of scope（hilog 实证），
 * 只有 `Tabs(barPosition: End)` + `barOverlap(true)` + `barFloatingStyle.systemMaterial`
 * 能真正渲染出磨砂。本页用来确认：

 *   1. 磨砂材质在真实内容上好不好看（卡片滚动穿过底栏时最明显）；
 *   2. 现有图标画法（Circle / Rect / Polygon 拼）放进 Tabs 的自定义 tabBar 后是否一致；
 *   3. 去掉自绘药丸后，底栏只靠「图标 + 文字变色」区分选中项是否够用；
 *   4. 底栏高度、圆角、离屏幕底的距离能否贴近原设计。
 *
 * 确认后再决定是否用它替换 `components/GlassNavBar.ets`。
 * 注意：`Tabs` 的底栏不能脱离 `TabContent` 独立存在，所以它天生是"容器"而非"独立栏"。
 */
@Entry
@Component
struct NavTabsProbe {
  /**
   * 当前页索引（整数），**必须**作为 `Tabs` 的受控 `index`。
   * 不绑定时每次重绘 Tabs 会回落到默认 0，表现为"先跳到位置再跳回所选页"。
   */
  @State tab: number = 0;
  /**
   * 选中进度的**连续值**（0~3，可带小数）。
   * `Tabs` 切换时会重建 tabBar 节点，`animateTo` 对"条件表达式算出的颜色"插值不上，
   * 所以这里自己维护一个中间值：由 animateTo 平滑推进，颜色按它逐帧混合。
   */
  @State progress: number = 0;
  /** 对比开关：true 走系统材质，false 走 uiMaterial.Material.empty */
  @State useMaterial: boolean = true;
  /** 状态栏高度（vp）：本页是普通路由页，顶栏要自己让开 */
  @State safeTop: number = 0;
  /** 底栏内容高度（vp），用于页面内容底部留白 */
  private readonly BAR_H: number = 66;

  aboutToAppear(): void {
    try {
      window.getLastWindow(getContext(this)).then((win: window.Window) => {
        const sys: window.AvoidArea = win.getWindowAvoidArea(window.AvoidAreaType.TYPE_SYSTEM);
        this.safeTop = px2vp(sys.topRect.height);
      }).catch((): void => {
        // 忽略
      });
    } catch (e) {
      // 忽略
    }
  }

  /**
   * 材质配置。
   * - `lightEffect.color`：触点流光颜色，官方默认白色。这里用**饱和天蓝**（sky-400）而不是更亮的近白色——
   *   底栏本身是白色磨砂，越接近白对比越低，加饱和度才看得出来。
   *   注意这是**手指按下的位置**发出流光并跟随移动，不是"从上一个 tab 滑过来"。
   * - `interactive`：按压弹性形变，松手回弹。
   */
  private mat: uiMaterial.ImmersiveMaterial = new uiMaterial.ImmersiveMaterial({
    style: uiMaterial.ImmersiveStyle.ULTRA_THIN,
    materialColor: '#26FFFFFF',
    interactive: true,
    lightEffect: { color: '#38BDF8' }
  });

  /** 选中态主色：天蓝（sky-500），比品牌蓝更亮、更"天空" */
  private readonly SEL_COLOR: string = '#0EA5E9';

  private labels: string[] = ['位置', '聊天', '报告', '我的'];
  private tints: string[] = ['#E5484D', '#F76808', '#46A758', '#0091FF'];

  private iconColor(index: number): ResourceColor {
    return this.tabColor(index);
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

  /** 该 tab 距离"当前进度"的亲近度：选中为 1，相邻一格衰减到 0 */
  private selT(index: number): number {
    return Math.max(0, 1 - Math.abs(this.progress - index));
  }

  /** 图标/文字颜色：按进度在灰与天蓝之间混合，形成渐变 */
  private tabColor(index: number): string {
    return this.blend('#94A3B8', this.SEL_COLOR, this.selT(index));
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
   * Tabs 的自定义 tabBar。
   *
   * **不画任何自绘底**（药丸/高亮块都去掉）：底栏整体由 `barFloatingStyle.systemMaterial`
   * 的沉浸光感绘制，按压形变与边缘高光也由材质自带（`interactive: true` + `lightEffect`）。
   * 选中态只靠图标与文字的颜色区分，避免在系统材质上再叠一层不透明色块。
   */
  @Builder
  tabBarItem(index: number) {
    Column({ space: 2 }) {
      Row() {
        this.tabIcon(index)
      }
      .width(24)
      .height(24)
      .justifyContent(FlexAlign.Center)

      Text(this.labels[index])
        .fontSize(T.fsCaption)
        .fontWeight(this.selT(index) > 0.5 ? FontWeight.Medium : FontWeight.Normal)
        .fontColor(this.tabColor(index))
    }
    .width('100%')
    .height(this.BAR_H)
    .justifyContent(FlexAlign.Center)
  }

  @Builder
  pageContent(index: number) {
    Scroll() {
      Column({ space: 12 }) {
        // 顶部留白，避免第一张卡顶到标题
        Row().height(4)

        ForEach([0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11], (i: number) => {
          Row() {
            Column({ space: 4 }) {
              Text(`第 ${i + 1} 张卡片`)
                .fontSize(15)
                .fontWeight(FontWeight.Medium)
                .fontColor(Color.White)
              Text('滚动经过底栏时，看磨砂能不能透出这层颜色')
                .fontSize(10)
                .fontColor('#CCFFFFFF')
            }
            .alignItems(HorizontalAlign.Start)
            .layoutWeight(1)

            Text(this.labels[index])
              .fontSize(11)
              .fontColor('#CCFFFFFF')
          }
          .width('100%')
          .padding(16)
          .borderRadius(16)
          .backgroundColor(this.tints[index])
          .opacity(0.92)
        }, (i: number) => `${index}_${i}`)
      }
      .width('100%')
      .padding({ left: 16, right: 16, bottom: this.BAR_H + 40 })
    }
    .width('100%')
    .height('100%')
    .scrollBar(BarState.Off)
    .edgeEffect(EdgeEffect.Spring)
  }

  build() {
    Column() {
      // 简易顶栏：返回 + 标题 + 材质开关
      Row() {
        Text('← 返回')
          .fontSize(15)
          .fontColor(T.primary)
          .onClick((): void => {
            router.back();
          })
        Blank()
        Text('Tabs 导航栏实验')
          .fontSize(16)
          .fontWeight(FontWeight.Medium)
          .fontColor(T.textPrimary)
        Blank()
        Text(this.useMaterial ? '材质开' : '材质关')
          .fontSize(12)
          .fontColor(this.useMaterial ? T.primary : T.textTertiary)
          .onClick((): void => {
            this.useMaterial = !this.useMaterial;
          })
      }
      .width('100%')
      .padding({ left: 16, right: 16, top: this.safeTop + 10, bottom: 6 })

      Text('底栏是 Tabs 的 barFloatingStyle；对比"材质开/关"两态的磨砂强度')
        .fontSize(10)
        .fontColor(T.textTertiary)
        .width('100%')
        .padding({ left: 16, right: 16, bottom: 8 })

      Tabs({ barPosition: BarPosition.End, index: this.tab }) {
        TabContent() {
          this.pageContent(0)
        }
        .tabBar(this.tabBarItem(0))

        TabContent() {
          this.pageContent(1)
        }
        .tabBar(this.tabBarItem(1))

        TabContent() {
          this.pageContent(2)
        }
        .tabBar(this.tabBarItem(2))

        TabContent() {
          this.pageContent(3)
        }
        .tabBar(this.tabBarItem(3))
      }
      .barMode(BarMode.Fixed)
      .barHeight(this.BAR_H)
      .barOverlap(true)
      .barFloatingStyle({
        systemMaterial: this.useMaterial ? this.mat : uiMaterial.Material.empty
      })
      // 点击 tabBar 时立刻推进进度（实测 onChange 有时不回调，不能只靠它）
      .onTabBarClick((i: number): void => {
        // 先同步受控索引，避免本次重绘把 Tabs 拉回 0
        if (this.tab !== i) {
          this.tab = i;
        }
        this.getUIContext().animateTo({ duration: 260, curve: Curve.EaseOut }, (): void => {
          this.progress = i;
        });
      })
      .onChange((i: number): void => {
        // 滑动/程序切换时兜底
        if (this.tab !== i) {
          this.tab = i;
        }
        this.getUIContext().animateTo({ duration: 260, curve: Curve.EaseOut }, (): void => {
          this.progress = i;
        });
      })
      .layoutWeight(1)
    }
    .width('100%')
    .height('100%')
    .backgroundColor(T.bg)
  }
}
