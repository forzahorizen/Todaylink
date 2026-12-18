import { uiMaterial } from '@kit.ArkUI';
import { NavBar } from '../components/NavBar';
import { T } from '../theme/Tokens';

/**
 * 官方容器 + systemMaterial 验证页。
 *
 * 目的：在**不改造主工程**的前提下，先确认这两条官方路径在本机（SGT-AL00 / API 26）
 * 到底能不能渲染材质：
 *   ① `Navigation` + `.title()` + `.systemMaterial()`      —— 对应"页面大标题栏"
 *   ② `Tabs(barPosition: End)` + `.barOverlap(true)`
 *      + `.barFloatingStyle({ systemMaterial })`           —— 对应"底部悬浮导航栏"
 *
 * 判据：两块区域都盖在高对比条纹上——材质生效时条纹会被模糊成磨砂、看不清边界；
 * 不生效则条纹清晰锐利。同时看 hilog 是否仍输出 `Material inactive: out of scope`。
 */
@Entry
@Component
struct ContainerProbe {
  private stack: NavPathStack = new NavPathStack();

  private mat: uiMaterial.ImmersiveMaterial = new uiMaterial.ImmersiveMaterial({
    style: uiMaterial.ImmersiveStyle.REGULAR,
    materialColor: '#26FFFFFF',
    interactive: false,
    lightEffect: { color: Color.White }
  });

  private stripes: string[] = [
    '#E5484D', '#F76808', '#FFB224', '#46A758',
    '#12A594', '#0091FF', '#8E4EC6', '#E5484D'
  ];

  @Builder
  stripeBg(label: string) {
    Stack() {
      Column() {
        ForEach(this.stripes, (c: string) => {
          Row()
            .width('100%')
            .layoutWeight(1)
            .backgroundColor(c)
        }, (c: string, i: number) => `${i}_${c}`)
      }
      .width('100%')
      .height('100%')

      Text(label)
        .fontSize(13)
        .fontWeight(FontWeight.Bold)
        .fontColor(Color.White)
    }
    .width('100%')
    .height('100%')
  }

  /**
   * 标题栏内容。官方正例是把 `systemMaterial` 挂在 **title builder 内部**的容器上
   * （"在 Navigation 标题栏中为局部容器设置沉浸式系统材质，材质生效且面积可控"），
   * 而不是挂在 Navigation 根节点——挂根节点实测输出 `Material inactive: out of scope`。
   */
  @Builder
  navTitle() {
    Row() {
      Text('官方标题栏')
        .fontSize(20)
        .fontWeight(FontWeight.Bold)
        .fontColor(T.textPrimary)
    }
    .width('100%')
    .height('100%')
    .padding({ left: 16 })
    .alignItems(VerticalAlign.Center)
    .systemMaterial(this.mat)
  }

  build() {
    Column() {
      NavBar({ title: '官方容器验证' })

      Text('条纹是背景：材质生效时会被模糊成磨砂、条纹边界看不清；不生效则条纹锐利清晰。')
        .fontSize(10)
        .fontColor(T.textSecondary)
        .width('100%')
        .padding({ left: 16, right: 16, bottom: 10 })

      // ---------- ① Navigation 标题栏 ----------
      Text('① Navigation 内部浮层标题栏 + systemMaterial')
        .fontSize(12)
        .fontColor(T.textPrimary)
        .width('100%')
        .padding({ left: 16, right: 16, bottom: 4 })

      // 关键：标题栏是 Navigation **内容区内部的浮层**，压在条纹之上，
      // 这样材质有内容可采样；同时验证"Navigation 内部的自绘容器是否算在作用域内"。
      Navigation(this.stack) {
        Stack({ alignContent: Alignment.TopStart }) {
          this.stripeBg('Navigation 内容区')

          Row() {
            Text('官方标题栏')
              .fontSize(20)
              .fontWeight(FontWeight.Bold)
              .fontColor(T.textPrimary)
          }
          .width('100%')
          .height(56)
          .padding({ left: 16 })
          .alignItems(VerticalAlign.Center)
          .position({ x: 0, y: 0 })
          .systemMaterial(this.mat)
        }
        .width('100%')
        .height('100%')
      }
      .hideTitleBar(true)
      .mode(NavigationMode.Stack)
      .height(240)
      .margin({ left: 16, right: 16 })
      .borderRadius(16)
      .clip(true)

      // ---------- ② Tabs 底部 TabBar ----------
      Text('② Tabs(barPosition=End) + barFloatingStyle.systemMaterial')
        .fontSize(12)
        .fontColor(T.textPrimary)
        .width('100%')
        .padding({ left: 16, right: 16, top: 14, bottom: 4 })

      Tabs({ barPosition: BarPosition.End }) {
        TabContent() {
          this.stripeBg('TabContent 一')
        }
        .tabBar('一')

        TabContent() {
          this.stripeBg('TabContent 二')
        }
        .tabBar('二')
      }
      .barOverlap(true)
      .barFloatingStyle({ systemMaterial: this.mat })
      .height(280)
      .margin({ left: 16, right: 16 })
      .borderRadius(16)
      .clip(true)

      Blank()

      Text('两块都看不到磨砂 = 官方容器在本机也不生效')
        .fontSize(10)
        .fontColor(T.textTertiary)
        .width('100%')
        .padding({ left: 16, right: 16, bottom: 10 })
    }
    .width('100%')
    .height('100%')
    .backgroundColor(T.bg)
  }
}
