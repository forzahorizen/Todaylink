import { T } from '../theme/Tokens';

/** 通用卡片。对应安卓端 ui/Common.kt 的 TodayCard */
@Component
export struct TodayCard {
  @Prop title: string = '';
  @Prop subtitle: string = '';
  @Prop value: string = '';
  @Prop valueColor: string = T.textPrimary;

  build() {
    Column({ space: 6 }) {
      if (this.title.length > 0) {
        Text(this.title)
          .fontSize(T.fsBody)
          .fontWeight(FontWeight.Medium)
          .fontColor(T.textPrimary)
          .width('100%')
      }
      if (this.value.length > 0) {
        Text(this.value)
          .fontSize(T.fsTitle)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.valueColor)
          .width('100%')
      }
      if (this.subtitle.length > 0) {
        Text(this.subtitle)
          .fontSize(T.fsCaption)
          .fontColor(T.textTertiary)
          .width('100%')
      }
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
    .padding(T.s16)
    .borderRadius(T.rCard)
    .backgroundColor(T.surface)
    .shadow({ radius: 10, color: '#0F000000', offsetY: 3 })
  }
}

/** 指标格子 */
@Component
export struct StatTile {
  @Prop label: string = '';
  @Prop value: string = '';
  @Prop color: string = T.textPrimary;

  build() {
    Column({ space: 4 }) {
      Text(this.value)
        .fontSize(T.fsMetric)
        .fontWeight(FontWeight.Medium)
        .fontColor(this.color)
      Text(this.label)
        .fontSize(T.fsCaption)
        .fontColor(T.textTertiary)
    }
    .layoutWeight(1)
    .alignItems(HorizontalAlign.Center)
  }
}

/** 分区标题 */
@Component
export struct SectionTitle {
  @Prop text: string = '';

  build() {
    Text(this.text)
      .fontSize(T.fsSection)
      .fontColor(T.textTertiary)
      .width('100%')
      .margin({ top: T.s20, bottom: T.s8 })
  }
}
