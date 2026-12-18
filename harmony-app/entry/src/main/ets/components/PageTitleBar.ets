import { uiMaterial } from '@kit.ArkUI';
import { T } from '../theme/Tokens';

/**
 * 标题栏内容高度（vp），**不含**状态栏。
 * 页面给滚动内容补 padding 时用它加上 safeTop，内容才会从标题下面开始排。
 */
export const TITLE_BAR_H: number = 52;

/**
 * 页面大标题栏（自绘 + 官方系统模糊）。
 *
 * 规格取自 `ui-kit/TodayLink-鸿蒙版-UI设计参考.docx`：页面大标题 30vp / 粗体 / 左对齐。
 * 内容滚到标题下面时由系统模糊自然虚化，不做自绘毛玻璃、也不加自绘渐变遮罩。
 *
 * `material` 开关会改用官方沉浸光感（`systemMaterial`）。
 * ⚠️ 注意生效范围：官方限定普通组件的材质只在 `Navigation` / `NavDestination` 标题栏、
 * 以及 `barPosition: End` 的 `Tabs` 底部 TabBar 区域生效；这里是自绘 `Row`，
 * 按文档属于范围外，实测多半输出 `Material inactive: out of scope` 而不渲染。
 * 挂上它的目的就是留一个可切换的对照开关，别指望它在自绘容器里出效果。
 */
@Component
export struct PageTitleBar {
  @Prop title: string = '';
  /** 状态栏高度（vp）：整页顶到屏幕顶时，标题要自己让出这一段 */
  @Prop topInset: number = 0;
  /**
   * 标题右侧的自定义内容（聊天页放对方头像/姓名）。
   * 不传就是空的，其余三页行为与原来完全一致。
   */
  @BuilderParam trailing: () => void = this.emptyTrailing;
  /**
   * 是否给标题栏铺系统磨砂底。
   * 内容会从标题下面滚过的页面（位置/报告/我的）必须留，否则文字会叠在标题上；
   * 聊天页的列表在标题下方正常排布、不会滚到标题底下，磨砂底只会显成一块多余的白板。
   */
  @Prop glass: boolean = true;
  /** 是否改用官方沉浸光感材质（实验开关，自绘容器多半 inactive） */
  @Prop material: boolean = false;

  /** 材质对象提出来复用，避免每次 build 都 new（官方功耗建议） */
  private mat: uiMaterial.ImmersiveMaterial = new uiMaterial.ImmersiveMaterial({
    style: uiMaterial.ImmersiveStyle.THIN,
    materialColor: '#26FFFFFF',
    interactive: false,
    lightEffect: { color: Color.White }
  });

  @Builder
  emptyTrailing() {
  }

  build() {
    Row() {
      Text(this.title)
        .fontSize(30)
        .fontWeight(FontWeight.Bold)
        .fontColor(T.textPrimary)
        .maxLines(1)
      Blank()
      this.trailing()
    }
    .width('100%')
    .height(this.topInset + TITLE_BAR_H)
    .alignItems(VerticalAlign.Bottom)
    .padding({ left: T.pagePadding, right: T.pagePadding, bottom: 8 })
    // 实测本机输出 "Material inactive: out of scope"，自绘 Row 不在生效范围，
    // 所以保留原生磨砂底；材质只在系统放开范围时才真正接管。
    .backgroundBlurStyle(this.glass ? BlurStyle.COMPONENT_ULTRA_THICK : BlurStyle.NONE,
      { colorMode: ThemeColorMode.LIGHT })
    .systemMaterial(this.material ? this.mat : uiMaterial.Material.empty)
    // 标题栏只是浮层，从这一条往下滑要能带动下面的列表
    .hitTestBehavior(HitTestMode.Transparent)
  }
}
