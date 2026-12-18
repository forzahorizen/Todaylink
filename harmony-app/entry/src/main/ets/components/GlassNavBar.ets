import { uiMaterial } from '@kit.ArkUI';
import { T } from '../theme/Tokens';

export interface NavItem {
  label: string;
}

/**
 * 悬浮胶囊导航栏。
 *
 * 选中框不再是“每个 tab 自己画一个”，而是**一个**胶囊，靠 position 平移过去，
 * 这样切换 tab 时有滑动过渡，不会硬跳。
 * 底色由页面传入（tint），和页面/手势条保持一致。
 */
@Component
export struct GlassNavBar {
  @Prop active: number = 0;
  /** 聊天 tab 的未读角标，0 表示不显示 */
  @Prop unread: number = 0;
  /** 底栏底色：由页面传入，和页面/手势条同色，避免出现分界线 */
  @Prop tint: string = '#F6F8FB';
  /** 兼容调用方（本版本不消费材质档位） */
  @Prop navStyle: number = 1;
  /**
   * 是否改用官方沉浸光感材质（实验开关）。
   * ⚠️ 官方限定普通组件的材质只在 `Navigation` 标题栏与 `barPosition: End` 的 `Tabs`
   * 底部 TabBar 区域生效；这里是自绘 `Stack`，属于范围外，多半 inactive。
   * 开启时底色/边框/阴影让给系统材质接管（叠加会被纯色挡住或重复处理）。
   */
  @Prop material: boolean = false;

  /** 材质对象提出来复用，避免每次 build 都 new（官方功耗建议） */
  private mat: uiMaterial.ImmersiveMaterial = new uiMaterial.ImmersiveMaterial({
    style: uiMaterial.ImmersiveStyle.ULTRA_THIN,
    materialColor: '#26FFFFFF',
    interactive: true,
    lightEffect: { color: Color.White }
  });

  onSelect: (index: number) => void = (): void => {};



  private items: NavItem[] = [
    { label: '位置' },
    { label: '聊天' },
    { label: '报告' },
    { label: '我的' }
  ];

  /** 图标颜色：选中主色、未选中灰（在绘制时算，避免 @Builder 参数不刷新） */
  private iconColor(index: number): ResourceColor {
    return this.active === index ? T.primary : '#94A3B8';
  }

  /** 用基础图形拼图标：Path 的缩放单位不可控（实测偏小），基本图形按 vp 走更稳 */
  @Builder
  tabIcon(index: number) {
    if (index === 0) {
      // 定位针：圆 + 下尖角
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
      // 聊天气泡：本体居中，尾巴偏左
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
      // 柱状图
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
      // 人像
      Column({ space: 2 }) {
        Circle({ width: 9, height: 9 }).fill(this.iconColor(index))
        Rect().width(17).height(7).radius(4).fill(this.iconColor(index))
      }
      .width(24)
      .height(24)
      .justifyContent(FlexAlign.Center)
    }
  }

  build() {
    Stack({ alignContent: Alignment.TopStart }) {
      // ---- 滑动胶囊：宽度固定 25%（正好一格），用自身宽度百分比平移 ----
      Row() {
        Row()
          .width('100%')
          .height(50)
          .borderRadius(T.rBar)
          .backgroundColor('#1A2563EB')
          .border({ width: 1, color: '#332563EB' })
      }
      .width('25%')
      .height(50)
      .padding({ left: 6, right: 6 })
      .translate({ x: `${this.active * 100}%` })
      .animation({ duration: 260, curve: Curve.FastOutSlowIn })
      .position({ x: 1, y: 8 })

      // ---- 四个 tab（背景透明，只放图标和文字） ----
      Row() {
        ForEach(this.items, (item: NavItem, index: number) => {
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

            Text(item.label)
              .fontSize(T.fsCaption)
              .fontWeight(this.active === index ? FontWeight.Medium : FontWeight.Normal)
              .fontColor(this.active === index ? T.primary : T.textSecondary)
          }
          .layoutWeight(1)
          .height(66)
          .justifyContent(FlexAlign.Center)
          .onClick((): void => {
            this.onSelect(index);
          })
        }, (item: NavItem, index: number) => `${index}_${item.label}`)
      }
      .width('100%')
    }
    .width('100%')
    .height(66)
    .padding({ left: 4, right: 4 })
    .borderRadius(T.rBar)
    .border({ width: 1, color: T.glassBorder })
    .backgroundColor(this.tint)
    .shadow({ radius: 14, color: '#12000000', offsetY: 3 })
    // 实测本机/本容器输出 "Material inactive: out of scope"（自绘 Stack 不在生效范围），
    // 因此**不撤**上面的自绘底色/边框/阴影——撤了只会让导航栏变全透明，是纯劣化。
    // 若将来系统放开范围，材质会叠加在上述样式之上，届时再按需去掉 tint/shadow。
    .systemMaterial(this.material ? this.mat : uiMaterial.Material.empty)
    .clip(true)
  }
}
