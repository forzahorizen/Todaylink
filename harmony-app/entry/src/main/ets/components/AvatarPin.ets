import { T } from '../theme/Tokens';

/**
 * 地图上的头像图钉。
 *
 * 圆形头像 + 下方同色小尖，构成图钉（水滴）形状。
 * 地图上统一用 anchor(0.5, 1.0)，让尖端正好落在坐标点上。
 *
 * 之前 NowMap 和 MapPage 各写了一份几乎一样的 builder（含回退首字圆），
 * 现在统一在这里，颜色/文案由调用方传。
 */
@Component
export struct AvatarPin {
  @Prop avatar: string;
  @Prop ringColor: string;
  /** 没有头像时显示的字符（「我」/「他」） */
  @Prop fallbackText: string;
  /** 头像直径，默认 44（含白边）。不能叫 size，会和 CustomComponent 的 size 冲突 */
  @Prop pinSize: number;
  /** 图钉尖端高度，默认 8；锚点取整张图的底部中心 */
  @Prop tailSize: number = 8;

  build() {
    Column() {
      Stack() {
        if (this.avatar.length > 0) {
          Image(this.avatar)
            .width(this.pinSize - 6)
            .height(this.pinSize - 6)
            .borderRadius((this.pinSize - 6) / 2)
            .objectFit(ImageFit.Cover)
        } else {
          Column() {
            Text(this.fallbackText)
              .fontSize(this.pinSize > 40 ? 14 : 12)
              .fontColor(Color.White)
          }
          .width(this.pinSize - 6)
          .height(this.pinSize - 6)
          .borderRadius((this.pinSize - 6) / 2)
          .backgroundColor(this.ringColor)
          .justifyContent(FlexAlign.Center)
        }
      }
      .width(this.pinSize)
      .height(this.pinSize)
      .borderRadius(this.pinSize / 2)
      .backgroundColor(T.surface)
      .border({ width: 2, color: this.ringColor })

      // 尖端：与圆环同色，向下收成尖角；上移 2vp 与圆底重叠，避免出现接缝
      Polygon({ width: this.pinSize * 0.22, height: this.tailSize })
        .points([[0, 0], [this.pinSize * 0.22, 0], [this.pinSize * 0.11, this.tailSize]])
        .fill(this.ringColor)
        .margin({ top: -2 })
    }
    .width(this.pinSize)
    .alignItems(HorizontalAlign.Center)
  }
}
