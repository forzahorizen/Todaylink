import { Api } from '../../net/Api';
import { T } from '../../theme/Tokens';
import { StatTile, TodayCard } from '../../components/Common';
import { NowMap } from '../../components/NowMap';
import { trackController } from '../../track/TrackController';

/**
 * 位置（首页）tab：共享开关 / 对方位置 / 内嵌地图 / 设备与距离 / 轨迹停留 / 我的位置。
 *
 * 纯展示 + 转发：数据由 Index 传，动作走回调；日期条等纯展示小工具留在本组件内。
 */
@Component
export struct HomeTab {
  // 账号 / 设备
  @Prop deviceRole: string;
  @Prop ownerName: string;
  @Prop permMissing: boolean;
  @Prop permText: string;
  // 共享状态
  @Prop tracking: boolean;
  @Prop shareOn: boolean;
  @Prop starting: boolean;
  @Prop bgRunning: boolean;
  @Prop stepsReady: boolean;
  @Prop arrivals: number;
  @Prop departures: number;
  @Prop agoText: string;
  @Prop accText: string;
  @Prop showStats: boolean;
  @Prop collected: number;
  @Prop uploaded: number;
  @Prop pending: number;
  @Prop serverLatest: string;
  @Prop trackLog: string;
  // 对方
  @Prop partnerId: string;
  @Prop partnerName: string;
  @Prop partnerAddr: string;
  @Prop partnerPos: string;
  @Prop partnerMeta: string;
  @Prop partnerLat: number;
  @Prop partnerLon: number;
  @Prop myLat: number;
  @Prop myLon: number;
  @Prop myAvatar: string;
  @Prop partnerAvatar: string;
  @Prop deviceMeta: string;
  // 对方设备四格（设计稿 2×2 栅格）
  @Prop devBattery: string;
  @Prop devCharging: string;
  @Prop devNetwork: string;
  @Prop devSignal: string;
  @Prop devStorage: string;
  @Prop fixSource: string;
  @Prop devUpdated: string;
  @Prop distanceText: string;
  @Prop myAddr: string;
  @Prop myPos: string;
  @Prop myMeta: string;
  // 轨迹停留
  @Prop stayOpen: boolean;
  @Prop stayCount: number;
  @Prop stayDurText: string;
  @Prop moveText: string;
  @Prop timelineWho: string;
  @Prop timeline: string[];
  @Prop timelineEmpty: boolean;
  @Prop selDayStart: number;
  @Prop myTrips: number;
  @Prop myStays: number;
  @Prop pairHint: string;

  onOpenPermissions: () => void = (): void => {};
  onToggleStats: () => void = (): void => {};
  onShareSwitch: (on: boolean) => void = (on: boolean): void => {};
  onUploadNow: () => void = (): void => {};
  onReadBack: () => void = (): void => {};
  onRefreshPartner: () => void = (): void => {};
  onOpenMap: () => void = (): void => {};
  onOpenDevice: () => void = (): void => {};
  onToggleStay: () => void = (): void => {};
  onSelectWho: (who: string) => void = (who: string): void => {};
  onSelectDay: (day: number) => void = (day: number): void => {};

  /** 单个来源 → 短名（GPS 统一叫 GNSS） */
  private nameOf(src: string): string {
    if (src === 'rtk') {
      return 'RTK';
    }
    if (src === 'gnss') {
      return 'GNSS';
    }
    if (src === 'network') {
      return '网络';
    }
    if (src === 'indoor') {
      return '室内';
    }
    return '';
  }

  /**
   * 当前定位方式。
   *
   * 约定（与设计一致）：
   * - 有卫星/RTK 参与 → 如实列出（GNSS / RTK / GNSS · 网络）
   * - 系统只报 NETWORK 但精度很好（≤30 m）→ 显示「融合 定位」，因为鸿蒙的
   *   sourceType 在 AGNSS 场景下也常报 NETWORK，照抄会出现「10 m · 网络定位」的矛盾
   * - 其余 → 如实列出（网络 / 室内）
   */
  private sourceLabel(): string {
    if (this.fixSource.length === 0) {
      return this.tracking ? '定位中…' : '未定位';
    }
    const parts: string[] = this.fixSource.split('+');
    const names: string[] = [];
    for (const p of parts) {
      const n: string = this.nameOf(p);
      if (n.length > 0) {
        names.push(n);
      }
    }
    if (names.length === 0) {
      return this.tracking ? '定位中…' : '未定位';
    }
    const hasSat: boolean = this.fixSource.indexOf('gnss') >= 0 ||
      this.fixSource.indexOf('rtk') >= 0;
    const acc: number = parseFloat(this.accText);
    const accGood: boolean = !isNaN(acc) && acc > 0 && acc <= 30;
    if (!hasSat && accGood) {
      return '融合 定位';
    }
    return `${names.join(' · ')} 定位`;
  }

  /** 颜色：有卫星或精度≤30m → 绿；纯网络/室内 → 琥珀；未知灰 */
  private sourceColor(): string {
    if (this.fixSource.indexOf('gnss') >= 0 || this.fixSource.indexOf('rtk') >= 0) {
      return T.success;
    }
    const acc: number = parseFloat(this.accText);
    if (!isNaN(acc) && acc > 0 && acc <= 30) {
      return T.success;
    }
    if (this.fixSource.indexOf('network') >= 0 || this.fixSource.indexOf('indoor') >= 0) {
      return T.warning;
    }
    return T.textTertiary;
  }

  /** 这个点算不算「差定位」：没有卫星参与，且精度差于 50 m */
  private fixPoor(): boolean {
    const hasSat: boolean = this.fixSource.indexOf('gnss') >= 0 ||
      this.fixSource.indexOf('rtk') >= 0;
    if (hasSat) {
      return false;
    }
    const acc: number = parseFloat(this.accText);
    return !isNaN(acc) && acc > 50;
  }

  private todayStart(): number {
    const d = new Date();
    d.setHours(0, 0, 0, 0);
    return d.getTime();
  }

  /** 最近 7 天的 0 点时间戳，从今天往前 */
  private weekDays(): number[] {
    const out: number[] = [];
    const base: number = this.todayStart();
    for (let i = 6; i >= 0; i--) {
      out.push(base - i * 86400000);
    }
    return out;
  }

  private dayLabel(ts: number): string {
    const w: string[] = ['日', '一', '二', '三', '四', '五', '六'];
    return w[new Date(ts).getDay()];
  }

  private dayNum(ts: number): string {
    return `${new Date(ts).getDate()}`;
  }

  private selectedDay(): number {
    return this.selDayStart === 0 ? this.todayStart() : this.selDayStart;
  }

  private whoColor(): string {
    return this.timelineWho === 'me' ? T.primary : T.success;
  }

  @Builder
  devTile(label: string, value: string, sub: string, color: string) {
    Row({ space: 8 }) {
      Column()
        .width(8)
        .height(8)
        .borderRadius(4)
        .backgroundColor(color)
      Column({ space: 1 }) {
        Text(label)
          .fontSize(T.fsCaption)
          .fontColor(T.textTertiary)
        // 数值与副标题同一行：两块格子的数值基线才对得齐
        Row({ space: 6 }) {
          Text(value.length > 0 ? value : '—')
            .fontSize(13)
            .fontWeight(FontWeight.Medium)
            .fontColor(T.textPrimary)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .layoutWeight(1)
          if (sub.length > 0) {
            Text(sub)
              .fontSize(9)
              .fontColor(T.textTertiary)
              .maxLines(1)
          }
        }
        .width('100%')
      }
      .alignItems(HorizontalAlign.Start)
      .layoutWeight(1)
    }
    .layoutWeight(1)
    .padding(10)
    .borderRadius(T.rTile)
    .backgroundColor(T.sunken)
  }

  @Builder
  whoChip(label: string) {
    Text(label)
      .fontSize(11)
      .fontColor((label === '我' ? 'me' : 'partner') === this.timelineWho ? Color.White : T.textSecondary)
      .padding({ left: 12, right: 12, top: 5, bottom: 5 })
      .borderRadius(10)
      .backgroundColor((label === '我' ? 'me' : 'partner') === this.timelineWho ? this.whoColor() : Color.Transparent)
      .onClick((): void => {
        this.onSelectWho(label === '我' ? 'me' : 'partner');
      })
  }

  build() {
    Column({ space: 12 }) {
      if (this.deviceRole === 'guest') {
        Row({ space: 10 }) {
          Text('ℹ')
            .fontSize(14)
            .fontColor(T.primary)
          Column({ space: 2 }) {
            Text('共享查看设备')
              .fontSize(13)
              .fontWeight(FontWeight.Medium)
              .fontColor(T.textPrimary)
            Text(`这台手机由${this.ownerName.length > 0 ? `「${this.ownerName}」` : '主设备'}授权共享：可以查看和发消息，不能修改账号设置`)
              .fontSize(10)
              .fontColor(T.textSecondary)
          }
          .alignItems(HorizontalAlign.Start)
          .layoutWeight(1)
        }
        .width('100%')
        .padding(T.s16)
        .borderRadius(T.rCard)
        .backgroundColor('#EAF1FF')
      }
      if (this.permMissing) {
        Row({ space: 10 }) {
          Text('⚠')
            .fontSize(16)
            .fontColor(T.warning)
          Column({ space: 2 }) {
            Text(`${this.permText}权限未开启`)
              .fontSize(13)
              .fontColor(T.textPrimary)
            Text('不开的话位置共享和到达报备都不完整')
              .fontSize(10)
              .fontColor(T.textTertiary)
          }
          .alignItems(HorizontalAlign.Start)
          .layoutWeight(1)
          Text('去开启')
            .fontSize(13)
            .fontColor(T.primary)
            .onClick((): void => {
              this.onOpenPermissions();
            })
        }
        .width('100%')
        .padding(T.s16)
        .borderRadius(T.rCard)
        .backgroundColor('#FFF7E6')
      }
      // 位置共享开关
      Column({ space: 12 }) {
        Row({ space: 10 }) {
          // 图标底：蓝色圆角方块 + 定位针
          Stack({ alignContent: Alignment.Center }) {
            Column()
              .width(34)
              .height(34)
              .borderRadius(11)
              .backgroundColor(this.tracking ? T.primary : T.sunken)
            Column() {
              Circle({ width: 9, height: 9 }).fill(Color.White)
              Polygon()
                .width(5)
                .height(4)
                .points([[0, 0], [5, 0], [2.5, 4]])
                .fill(Color.White)
                .margin({ top: -1 })
            }
            .alignItems(HorizontalAlign.Center)
          }

          Column({ space: 2 }) {
            Text(this.tracking ? '正在共享位置' : '未共享位置')
              .fontSize(13)
              .fontWeight(FontWeight.Medium)
              .fontColor(T.textPrimary)
            Row({ space: 5 }) {
              if (this.starting) {
                LoadingProgress()
                  .width(12)
                  .height(12)
                  .color(T.primary)
              }
              Text(this.starting ? '正在开启共享…'
                : (this.tracking ? `对方可以看到你的实时位置 · ${this.accText}` : '对方现在看不到你的位置'))
                .fontSize(T.fsCaption)
                .fontColor(T.textTertiary)
                .maxLines(1)
                .textOverflow({ overflow: TextOverflow.Ellipsis })
            }
            .width('100%')
          }
          .alignItems(HorizontalAlign.Start)
          .layoutWeight(1)

          Column({ space: 2 }) {
            Toggle({ type: ToggleType.Switch, isOn: this.shareOn || this.starting })
              .enabled(!this.starting)
              .opacity(this.starting ? 0.55 : 1)
              .onChange((on: boolean): void => {
                if (on !== this.shareOn) {
                  this.onShareSwitch(on);
                }
              })
            Text(this.sourceLabel())
              .fontSize(9)
              .fontColor(this.sourceColor())
            Text(this.agoText)
              .fontSize(9)
              .fontColor(T.textTertiary)
          }
          .alignItems(HorizontalAlign.End)
        }
        .width('100%')

        if (this.tracking) {
          Text(this.bgRunning ? '长时任务运行中 · 熄屏后继续采集' : '⚠ 未拿到长时任务，熄屏后可能被系统回收')
            .fontSize(10)
            .fontColor(this.bgRunning ? T.success : T.warning)
            .width('100%')
          Text(`计步${this.stepsReady ? '已就绪' : '等待数据'} · 报备 到达 ${this.arrivals} / 离开 ${this.departures}`)
            .fontSize(10)
            .fontColor(T.textTertiary)
            .width('100%')
        }

        // 采集统计收起来：默认只露精度，点开才看四个数字
        Row({ space: 8 }) {
          Text(this.fixPoor() ? `精度 ${this.accText} · 网络定位` : `精度 ${this.accText}`)
            .fontSize(10)
            .fontColor(this.fixPoor() ? T.warning : T.textTertiary)
          Blank()
          Text(this.showStats ? '收起统计 ∧' : `统计 · ${this.collected} 点 ∨`)
            .fontSize(10)
            .fontColor(T.primary)
            .onClick((): void => {
              this.onToggleStats();
            })
        }
        .width('100%')

        if (this.showStats) {
          Row({ space: 12 }) {
            StatTile({ label: '已采集', value: `${this.collected}`, color: T.primary })
            StatTile({ label: '已上传', value: `${this.uploaded}`, color: T.success })
            StatTile({ label: '待上传', value: `${this.pending}`, color: T.warning })
            StatTile({ label: '精度', value: this.accText, color: T.textPrimary })
          }
          .width('100%')
        }

        Row({ space: 10 }) {
          Button('立即上传')
            .layoutWeight(1)
            .height(38)
            .fontSize(14)
            .backgroundColor(T.primarySoft)
            .fontColor(T.primary)
            .onClick((): void => {
              trackController.flushNow();
              this.onUploadNow();
            })
          Button('从服务端读回')
            .layoutWeight(1)
            .height(38)
            .fontSize(14)
            .backgroundColor('#F2F3F7')
            .fontColor(T.textSecondary)
            .onClick((): void => {
              this.onReadBack();
            })
        }
        .width('100%')

        if (this.serverLatest.length > 0) {
          Text(this.serverLatest)
            .fontSize(10)
            .fontColor(T.textSecondary)
            .width('100%')
        }

        if (this.trackLog.length > 0) {
          Text(this.trackLog)
            .fontSize(10)
            .fontColor(T.textTertiary)
            .width('100%')
        }
      }
      .width('100%')
      .alignItems(HorizontalAlign.Start)
      .padding(T.s16)
      .borderRadius(T.rCard)
      .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })
      .shadow({ radius: 10, color: '#0F000000', offsetY: 3 })

      if (this.partnerId.length > 0) {
        Column({ space: 5 }) {
          Text(`对方位置 · ${this.partnerName}`)
            .fontSize(T.fsSection)
            .fontColor(T.textSecondary)
            .width('100%')
          Text(this.partnerAddr.length > 0 ? this.partnerAddr : this.partnerPos)
            .fontSize(this.partnerAddr.length > 0 ? 18 : 26)
            .fontWeight(this.partnerAddr.length > 0 ? FontWeight.Medium : FontWeight.Bold)
            .fontColor(T.textPrimary)
            .width('100%')
            .maxLines(2)
          if (this.partnerAddr.length > 0) {
            Text(this.partnerPos)
              .fontSize(11)
              .fontColor(T.textTertiary)
              .width('100%')
          }
          Text(this.partnerMeta)
            .fontSize(10)
            .fontColor(T.textTertiary)
            .width('100%')
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)
        .padding(T.s16)
        .borderRadius(T.rCard)
        .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })
        .shadow({ radius: 10, color: '#0F000000', offsetY: 3 })

        // ---- 内嵌地图：双方头像 ----
        if (this.partnerLat !== 0 && this.partnerLon !== 0) {
          Stack() {
            NowMap({
              userId: this.partnerId,
              partnerLat: this.partnerLat,
              partnerLon: this.partnerLon,
              myLat: this.myLat,
              myLon: this.myLon,
              myAvatar: this.myAvatar,
              partnerAvatar: this.partnerAvatar,
              mapHeight: 210
            })

            // 浮层：距离 / 刷新 / 全屏
            Column() {
              Row({ space: 4 }) {
                Text(this.distanceText.length > 0 ? `相距 ${this.distanceText}` : '双方实时位置')
                  .fontSize(T.fsCaption)
                  .fontColor(T.textPrimary)
              }
              .padding({ left: 10, right: 10, top: 5, bottom: 5 })
              .borderRadius(T.rChip)
              .backgroundColor('#E6FFFFFF')

              Blank()

              Row({ space: 8 }) {
                Row({ space: 4 }) {
                  Text('↻')
                    .fontSize(T.fsCaption)
                    .fontColor(T.primary)
                  Text(this.agoText.length > 0 ? `更新于 ${this.agoText}` : '刷新')
                    .fontSize(T.fsCaption)
                    .fontColor(T.textSecondary)
                }
                .padding({ left: 10, right: 10, top: 5, bottom: 5 })
                .borderRadius(T.rChip)
                .backgroundColor('#E6FFFFFF')
                .onClick((): void => {
                  this.onRefreshPartner();
                })

                Blank()

                Text('全屏 ›')
                  .fontSize(T.fsCaption)
                  .fontColor(T.primary)
                  .padding({ left: 10, right: 10, top: 5, bottom: 5 })
                  .borderRadius(T.rChip)
                  .backgroundColor('#E6FFFFFF')
                  .onClick((): void => {
                    this.onOpenMap();
                  })
              }
              .width('100%')
            }
            .width('100%')
            .height('100%')
            .padding(10)
          }
          .width('100%')
          .height(210)
          .borderRadius(T.rCard)
          .clip(true)
          .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })
        }

        Column({ space: 10 }) {
          Row() {
            Text('对方设备')
              .fontSize(T.fsSection)
              .fontColor(T.textSecondary)
            Blank()
            Text('详情 ›')
              .fontSize(T.fsCaption)
              .fontColor(T.primary)
              .onClick((): void => {
                this.onOpenDevice();
              })
          }
          .width('100%')

          if (this.devBattery.length > 0 && this.devBattery !== '-') {
            Row({ space: 8 }) {
              this.devTile('电量', this.devBattery, this.devCharging, T.success)
              this.devTile('网络', this.devNetwork, this.devSignal, T.primary)
            }
            .width('100%')

            Row({ space: 8 }) {
              this.devTile('剩余存储', this.devStorage, '', T.violet)
              this.devTile('相距', this.distanceText, '', T.warning)
            }
            .width('100%')
          } else {
            Text('对方设备状态暂未上报，点右上角「详情」或下面的按钮拉一次')
              .fontSize(T.fsCaption)
              .fontColor(T.textTertiary)
              .width('100%')
          }

          if (this.devUpdated.length > 0) {
            Text(`对方最近一次上报 · ${this.devUpdated}`)
              .fontSize(T.fsCaption)
              .fontColor(T.textTertiary)
              .width('100%')
          }
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)
        .padding(T.s16)
        .borderRadius(T.rCard)
        .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })
        .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })

        Button('刷新对方状态')
          .width('100%')
          .height(36)
          .fontSize(13)
          .backgroundColor(T.primarySoft)
          .fontColor(T.primary)
          .onClick((): void => {
            this.onRefreshPartner();
          })

        // ---- 轨迹停留（可折叠：整行都是开关）----
        Column() {
          Row({ space: 8 }) {
            Text('轨迹停留')
              .fontSize(T.fsSection)
              .fontColor(T.textSecondary)

            if (!this.stayOpen) {
              Text(`${this.stayCount} 处 · ${this.stayDurText} · ${this.moveText}`)
                .fontSize(10)
                .fontColor(T.textTertiary)
                .layoutWeight(1)
                .maxLines(1)
                .textOverflow({ overflow: TextOverflow.Ellipsis })
            } else {
              Blank()
            }

            Text(this.stayOpen ? '收起 ⌃' : '展开 ⌄')
              .fontSize(11)
              .fontColor(T.primary)
          }
          .width('100%')
          .padding({ left: 12, right: 12, top: 12, bottom: 12 })
          .onClick((): void => {
            this.onToggleStay();
          })

          if (this.stayOpen) {
            // 分段：对方 / 我 —— 单独一行，不和「收起」抢点击
            Row({ space: 8 }) {
              Row({ space: 0 }) {
                this.whoChip('对方')
                this.whoChip('我')
              }
              .padding(2)
              .borderRadius(12)
              .backgroundColor('#F0F3FA')

              Text(this.timelineWho === 'me' ? '我 · 本机记录' :
                (this.partnerName.length > 0 ? `对方 · ${this.partnerName}` : '对方'))
                .fontSize(10)
                .fontColor(this.whoColor())
                .layoutWeight(1)
            }
            .width('100%')
            .padding({ left: 12, right: 12, bottom: 10 })

            // 日期周条：最近 7 天
            Row() {
              ForEach(this.weekDays(), (day: number) => {
                Column({ space: 2 }) {
                  Text(this.dayLabel(day))
                    .fontSize(9)
                    .fontColor(this.selectedDay() === day ? Color.White : T.textTertiary)
                  Text(this.dayNum(day))
                    .fontSize(12)
                    .fontWeight(FontWeight.Medium)
                    .fontColor(this.selectedDay() === day ? Color.White : T.textPrimary)
                }
                .layoutWeight(1)
                .padding({ top: 6, bottom: 6 })
                .borderRadius(10)
                .backgroundColor(this.selectedDay() === day ? this.whoColor() : Color.Transparent)
                .onClick((): void => {
                  this.onSelectDay(day);
                })
              }, (day: number) => `${day}`)
            }
            .width('100%')
            .padding(4)
            .margin({ left: 12, right: 12, bottom: 8 })
            .borderRadius(T.rCard)
            .backgroundColor('#F7F9FE')

            // 统计条
            Row({ space: 8 }) {
              StatTile({ label: '停留点', value: `${this.stayCount} 处`, color: this.whoColor() })
              StatTile({ label: '停留时长', value: this.stayDurText.length > 0 ? this.stayDurText : '—', color: T.success })
              StatTile({ label: '移动距离', value: this.moveText.length > 0 ? this.moveText : '—', color: T.warning })
            }
            .width('100%')
            .padding({ left: 12, right: 12, bottom: 10 })

            if (this.timelineEmpty) {
              Text('这一天还没有行程记录')
                .fontSize(T.fsCaption)
                .fontColor(T.textTertiary)
                .width('100%')
                .padding({ left: 12, right: 12, bottom: 12 })
            } else {
              // 明细：左侧一条竖色条，颜色 = 当前看的是谁
              Row() {
                Column()
                  .width(3)
                  .borderRadius(2)
                  .backgroundColor(this.whoColor())
                  .margin({ right: 10 })
                Column({ space: 0 }) {
                  ForEach(this.timeline, (line: string, i: number) => {
                    Row() {
                      Rect()
                        .width(6)
                        .height(6)
                        .radius(3)
                        .fill(this.whoColor())
                        .margin({ right: 8, top: 7 })
                      Text(line)
                        .fontSize(T.fsCaption)
                        .fontColor(T.textPrimary)
                        .layoutWeight(1)
                    }
                    .width('100%')
                    .alignItems(VerticalAlign.Top)
                    .padding({ top: 6, bottom: 6 })
                  }, (line: string, i: number) => `${i}_${line}`)
                }
                .layoutWeight(1)
                .alignItems(HorizontalAlign.Start)
              }
              .width('100%')
              .alignItems(VerticalAlign.Top)
              .padding({ left: 12, right: 12, bottom: 12 })
            }
          }
        }
        .width('100%')
        .borderRadius(T.rCard)
        .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })

        // ---- 我的今日活动 ----
        Row() {
          Text('我的今日活动')
            .fontSize(T.fsSection)
            .fontColor(T.textSecondary)
        }
        .width('100%')
        .margin({ top: 6 })

        Row({ space: 12 }) {
          StatTile({ label: '今日行程', value: `${this.myTrips} 段`, color: T.primary })
          StatTile({ label: '停留', value: `${this.myStays} 处`, color: T.success })
        }
        .width('100%')
        .padding(T.s16)
        .borderRadius(T.rCard)
        .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })

        // ---- 我的位置 ----
        Column({ space: 4 }) {
          Text('我的位置 · 仅对方可见')
            .fontSize(T.fsSection)
            .fontColor(T.textSecondary)
            .width('100%')
          Text(this.myAddr.length > 0 ? this.myAddr : (this.myPos.length > 0 ? this.myPos : '还没有我的位置'))
            .fontSize(15)
            .fontWeight(FontWeight.Medium)
            .fontColor(T.textPrimary)
            .width('100%')
            .maxLines(2)
          if (this.myAddr.length > 0) {
            Text(this.myPos)
              .fontSize(10)
              .fontColor(T.textTertiary)
              .width('100%')
          }
          Text(this.myMeta)
            .fontSize(10)
            .fontColor(T.textTertiary)
            .width('100%')
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)
        .padding(T.s16)
        .borderRadius(T.rCard)
        .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })
      } else {
        TodayCard({
          title: '还没有配对',
          subtitle: this.pairHint.length > 0 ? this.pairHint : '去「我的 → 配对与授权」绑定对方'
        })
      }
    }
    .width('100%')
  }
}
