import { router } from '@kit.ArkUI';
import { Api, DAY_MS } from '../../net/Api';
import { TripsResp, UsageApp } from '../../net/ApiModels';
import { AddressResolver } from '../../core/AddressResolver';
import { RouteMap } from '../../components/RouteMap';
import { StatTile } from '../../components/Common';
import { T } from '../../theme/Tokens';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { NetText } from '../../core/NetText';

interface RouteParams {
  userId: string;
  dayStart: number;
}

interface DetailParams {
  userId: string;
  name: string;
}

interface RepRow {
  ts: number;
  stay: boolean;
  text: string;
  /** 定位空窗（一段时间没有任何点位上报） */
  gap?: boolean;
}

/**
 * 报告 tab：日期切换 / 当天概览 / 当天路线 / 当天明细 / 设备状态 + 不可用项说明。
 *
 * 数据自己拉（Api.trips），只从父页面接收「对方是谁」和「设备状态」这些外部数据，
 * 这样 Index 不用再为报告页维护一堆状态。
 */
@Component
export struct ReportTab {
  @Prop partnerId: string;
  @Prop partnerName: string;

  @State repDay: number = 0;
  @State repTrips: number = 0;
  @State repStays: number = 0;
  @State repMove: string = '—';
  @State repStayDur: string = '—';
  @State repItems: RepRow[] = [];
  @State repDayStart: number = 0;
  /** 对方上报的屏幕使用 / 通话（鸿蒙本地拿不到，只能看对方安卓端） */
  @State usageReady: boolean = false;
  @State usageErr: string = '';
  @State usageScreenMs: number = 0;
  @State usageUnlock: number = 0;
  @State usageApps: UsageApp[] = [];
  @State callsIn: number = 0;
  @State callsOut: number = 0;
  @State callsMissed: number = 0;
  @State callsMs: number = 0;
  @State callsReady: boolean = false;
  /** 当天明细是否展开 */
  @State detailOpen: boolean = true;

  aboutToAppear(): void {
    this.loadReport();
  }

  /** YYYY-MM-DD（本地时区） */
  private dateKey(ts: number): string {
    const d = new Date(ts);
    const m: string = `${d.getMonth() + 1}`.padStart(2, '0');
    const day: string = `${d.getDate()}`.padStart(2, '0');
    return `${d.getFullYear()}-${m}-${day}`;
  }

  private humanMs(ms: number): string {
    const min: number = Math.round(ms / 60000);
    if (min < 60) {
      return `${min} 分钟`;
    }
    const h: number = Math.floor(min / 60);
    const m: number = min % 60;
    return m === 0 ? `${h} 小时` : `${h} 小时 ${m} 分`;
  }

  /** 拉对方今天上报的屏幕使用 / 通话（服务器聚合，需要「使用情况」「通话」授权） */
  private async loadUsage(): Promise<void> {
    if (this.partnerId.length === 0) {
      return;
    }
    const day: string = this.dateKey(this.repDayStart > 0 ? this.repDayStart : this.todayStart());
    this.usageErr = '';
    try {
      const days = await Api.usageDaily(this.partnerId, day, day);
      if (days.length === 0) {
        this.usageReady = false;
        this.usageApps = [];
      } else {
        const d = days[0];
        this.usageReady = true;
        this.usageScreenMs = d.screenOnMs;
        this.usageUnlock = d.unlockCount;
        this.usageApps = d.apps.slice(0, 8);
      }
    } catch (e) {
      this.usageReady = false;
      this.usageApps = [];
      this.usageErr = '对方未授权查看使用情况';
    }
    try {
      const calls = await Api.callsDaily(this.partnerId, day, day);
      if (calls.length > 0) {
        const c = calls[0];
        this.callsReady = true;
        this.callsIn = c.incoming;
        this.callsOut = c.outgoing;
        this.callsMissed = c.missed;
        this.callsMs = c.totalDurationMs;
      } else {
        this.callsReady = false;
      }
    } catch (e) {
      this.callsReady = false;
    }
  }

  /** 用量文案：不足 1 分钟就写「不足1分钟」，和安卓端一致 */
  private appMin(ms: number): string {
    const min: number = Math.round(ms / 60000);
    return min < 1 ? '不足1分钟' : `${min}分钟`;
  }

  /** 条形图占比（相对最大项） */
  private appRatio(ms: number): number {
    let max: number = 0;
    for (const a of this.usageApps) {
      if (a.totalMs > max) {
        max = a.totalMs;
      }
    }
    return max <= 0 ? 0 : ms / max;
  }

  private todayStart(): number {
    const d = new Date();
    d.setHours(0, 0, 0, 0);
    return d.getTime();
  }

  private timeOf(ts: number): string {
    const d = new Date(ts);
    const h: string = `${d.getHours()}`.padStart(2, '0');
    const m: string = `${d.getMinutes()}`.padStart(2, '0');
    return `${h}:${m}`;
  }

  private durText(ms: number): string {
    const min: number = Math.floor(ms / 60000);
    if (min < 60) {
      return `${min} 分钟`;
    }
    const h: number = Math.floor(min / 60);
    const m: number = min % 60;
    return m === 0 ? `${h} 小时` : `${h} 小时 ${m} 分`;
  }

  private modeText(mode: string): string {
    if (mode === 'walking') {
      return '步行';
    }
    if (mode === 'cycling') {
      return '骑行';
    }
    if (mode === 'driving') {
      return '驾车';
    }
    return '移动';
  }



  private repDayLabel(): string {
    const d = new Date(this.todayStart() + this.repDay * DAY_MS);
    const w: string[] = ['日', '一', '二', '三', '四', '五', '六'];
    return `${d.getMonth() + 1} 月 ${d.getDate()} 日 · 周${w[d.getDay()]}`;
  }

  private shiftReportDay(delta: number): void {
    const next: number = this.repDay + delta;
    if (next > 0) {
      return;
    }
    this.repDay = next;
    this.loadReport();
  }

  private async loadReport(): Promise<void> {
    const start: number = this.todayStart() + this.repDay * DAY_MS;
    this.repDayStart = start;
    if (this.partnerId.length === 0) {
      this.repTrips = 0;
      this.repStays = 0;
      this.repMove = '—';
      this.repStayDur = '—';
      this.repItems = [];
      return;
    }
    try {
      const r: TripsResp = await Api.trips(this.partnerId, start, start + DAY_MS);
      let moveM: number = 0;
      let stayMs: number = 0;
      for (const t of r.trips) {
        moveM += t.distanceM;
      }
      for (const s of r.stays) {
        stayMs += Math.max(0, s.departureTs - s.arrivalTs);
      }
      hilog.info(0x0000, 'TodayLink', `rep trips: ${r.trips.length} stays=${r.stays.length}`);
      this.repTrips = r.trips.length;
      this.repStays = r.stays.length;
      this.repMove = moveM >= 1000 ? `${(moveM / 1000).toFixed(1)} km` : `${Math.round(moveM)} m`;
      this.repStayDur = this.durText(stayMs);

      // 当天明细：行程 + 停留按时间合流
      const rows: RepRow[] = [];
      for (const t of r.trips) {
        const km: string = `${(t.distanceM / 1000).toFixed(1)} km`;
        const min: number = Math.max(1, Math.round(t.durationMs / 60000));
        rows.push({
          ts: t.startTs,
          stay: false,
          text: `${this.timeOf(t.startTs)}–${this.timeOf(t.endTs)} ${this.modeText(t.mode)} ${km} · ${min} 分钟`
        });
      }
      for (const s of r.stays) {
        const dur: number = Math.max(1, Math.round((s.departureTs - s.arrivalTs) / 60000));
        let addr: string = s.address;
        if (addr.length === 0) {
          addr = await AddressResolver.resolve(s.lat, s.lon);
        }
        const place: string = addr.length > 0 ? addr : `${s.lat.toFixed(4)}, ${s.lon.toFixed(4)}`;
        rows.push({
          ts: s.arrivalTs,
          stay: true,
          text: `${this.timeOf(s.arrivalTs)}–${this.timeOf(s.departureTs)} 停留 ${dur} 分钟 · ${place}`
        });
      }
      // ---- 定位空窗：相邻两点间隔 ≥ 10 分钟且中间没有行程/停留覆盖 ----
      try {
        const h = await Api.history(this.partnerId, start, start + DAY_MS);
        const pts = h.points;
        for (let i = 1; i < pts.length; i++) {
          const dt: number = pts[i].ts - pts[i - 1].ts;
          const dLat: number = pts[i].lat - pts[i - 1].lat;
          const dLon: number = pts[i].lon - pts[i - 1].lon;
          const moved: number = Math.sqrt(dLat * dLat + dLon * dLon) * 111000;
          const impliedSpeed: number = dt > 0 ? moved / (dt / 1000) : 0;

          // 车上断连（≥3 分钟且推算速度 ≥8 m/s）→ 疑似隧道/信号中断
          // 长时间断连（≥30 分钟且确实挪了位置）→ 普通定位空窗
          let label: string = '';
          if (dt >= 3 * 60_000 && impliedSpeed >= 8) {
            label = '疑似隧道 / 信号中断';
          } else if (dt >= 30 * 60_000 && moved >= 30) {
            label = '定位空窗';
          } else {
            continue;
          }
          const mid: number = pts[i - 1].ts + dt / 2;
          let covered: boolean = false;
          for (const t of r.trips) {
            if (mid >= t.startTs && mid <= t.endTs) {
              covered = true;
              break;
            }
          }
          if (covered) {
            continue;
          }
          const min: number = Math.round(dt / 60000);
          const gapRow: RepRow = {
            ts: pts[i - 1].ts,
            stay: false,
            gap: true,
            text: `${this.timeOf(pts[i - 1].ts)}–${this.timeOf(pts[i].ts)} ${label} ${min} 分钟 · 移动中无定位上报`
          };
          rows.push(gapRow);
        }
      } catch (e) {
        // 历史点拉不到就只显示行程/停留
      }

      rows.sort((a: RepRow, b: RepRow): number => a.ts - b.ts);
      this.repItems = rows;
      this.loadUsage();
    } catch (e) {
      this.repTrips = 0;
      this.repStays = 0;
      this.repMove = '—';
      this.repStayDur = '—';
      this.repItems = [];
    }
  }

  @Builder
  callTile(label: string, value: number, color: string) {
    Column({ space: 4 }) {
      Text(label)
        .fontSize(10)
        .fontColor(T.textSecondary)
      Row({ space: 2 }) {
        Text(`${value}`)
          .fontSize(17)
          .fontWeight(FontWeight.Medium)
          .fontColor(color)
        Text('次')
          .fontSize(11)
          .fontColor(color)
      }
    }
    .layoutWeight(1)
    .alignItems(HorizontalAlign.Start)
    .padding(10)
    .borderRadius(10)
    .backgroundColor('#F2F5FC')
  }

  build() {
    Column({ space: 12 }) {
      // ---- 日期切换（工具条，不是内容卡） ----
      Row() {
        Text('‹')
          .fontSize(20)
          .fontColor(T.primary)
          .padding({ left: 10, right: 10 })
          .onClick((): void => {
            this.shiftReportDay(-1);
          })
        Column({ space: 1 }) {
          Text(this.repDayLabel())
            .fontSize(14)
            .fontWeight(FontWeight.Medium)
            .fontColor(T.textPrimary)
          Text(this.repDay === 0 ? '今天' : `${-this.repDay} 天前`)
            .fontSize(9)
            .fontColor(T.textTertiary)
        }
        .layoutWeight(1)
        .alignItems(HorizontalAlign.Center)
        Text('›')
          .fontSize(20)
          .fontColor(this.repDay < 0 ? T.primary : T.textTertiary)
          .padding({ left: 10, right: 10 })
          .onClick((): void => {
            if (this.repDay < 0) {
              this.shiftReportDay(1);
            }
          })
      }
      .width('100%')
      .height(56)
      .borderRadius(T.rCard)
      .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })

      // ---- 当天概览 ----
      Row({ space: 8 }) {
        StatTile({ label: '行程', value: `${this.repTrips} 段`, color: T.primary })
        StatTile({ label: '停留', value: `${this.repStays} 处`, color: T.success })
        StatTile({ label: '移动', value: this.repMove, color: T.warning })
        StatTile({ label: '停留时长', value: this.repStayDur, color: T.textPrimary })
      }
      .width('100%')
      .padding(T.s16)
      .borderRadius(T.rCard)
      .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })

      // ---- 当天路线（内嵌地图，点开全屏） ----
      Column({ space: 6 }) {
        RouteMap({
          userId: this.partnerId,
          dayStart: this.repDayStart,
          mapHeight: 210
        })
        Row() {
          Text('当天路线')
            .fontSize(11)
            .fontColor(T.textSecondary)
          Blank()
          Text('蓝 → 红 = 由早到晚')
            .fontSize(9)
            .fontColor(T.textTertiary)
          Text('  全屏 ›')
            .fontSize(11)
            .fontColor(T.primary)
            .onClick((): void => {
              const rp: RouteParams = { userId: this.partnerId, dayStart: this.repDayStart };
              router.pushUrl({ url: 'pages/MapPage', params: rp });
            })
        }
        .width('100%')
      }
      .width('100%')

      // ---- 当天明细（标题和折叠按钮都在卡片里）----
      if (this.repItems.length > 0) {
        Column() {
          Row() {
            Text('当天明细')
              .fontSize(T.fsSection)
              .fontColor(T.textSecondary)
            Blank()
            Text(this.detailOpen ? `收起 ⌃ (${this.repItems.length})` : `展开 ⌄ (${this.repItems.length})`)
              .fontSize(10)
              .fontColor(T.primary)
          }
          .width('100%')
          .padding({ left: 12, right: 12, top: 12, bottom: 12 })
          .onClick((): void => {
            this.detailOpen = !this.detailOpen;
          })

          if (this.detailOpen) {
            Column({ space: 10 }) {
              ForEach(this.repItems, (it: RepRow, idx: number) => {
                Row({ space: 8 }) {
                  Rect()
                    .width(6)
                    .height(6)
                    .radius(3)
                    .fill(it.gap === true ? T.warning : (it.stay ? T.success : T.primary))
                    .margin({ top: 5 })
                  Text(it.text)
                    .fontSize(12)
                    .fontColor(T.textPrimary)
                    .layoutWeight(1)
                }
                .width('100%')
                .alignItems(VerticalAlign.Top)
              }, (it: RepRow, idx: number): string => `${idx}-${it.ts}`)
            }
            .width('100%')
            .alignItems(HorizontalAlign.Start)
            .padding({ left: 12, right: 12, bottom: 12 })
          }
        }
        .width('100%')
        .borderRadius(T.rCard)
        .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })
      }

      // ---- 屏幕使用（对方设备上报，按安卓端样式展示）----
      Column({ space: 10 }) {
        Column({ space: 2 }) {
          Text('屏幕使用')
            .fontSize(15)
            .fontWeight(FontWeight.Medium)
            .fontColor(T.textPrimary)
          Text('来自对方设备的系统使用情况统计')
            .fontSize(10)
            .fontColor(T.textTertiary)
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)

        if (this.usageErr.length > 0) {
          Text(this.usageErr)
            .fontSize(12)
            .fontColor(T.textPrimary)
            .width('100%')
          Text('需要在「配对与授权」里允许查看对方的使用情况。')
            .fontSize(10)
            .fontColor(T.textTertiary)
            .width('100%')
        } else if (!this.usageReady) {
          Text('对方今天还没有上报')
            .fontSize(12)
            .fontColor(T.textPrimary)
            .width('100%')
          Text('数据由对方安卓端采集后上传，鸿蒙这边只做展示。')
            .fontSize(10)
            .fontColor(T.textTertiary)
            .width('100%')
        } else {
          // 两块并排指标
          Row({ space: 8 }) {
            Column({ space: 4 }) {
              Text('屏幕时长')
                .fontSize(10)
                .fontColor(T.textSecondary)
              Text(this.humanMs(this.usageScreenMs))
                .fontSize(17)
                .fontWeight(FontWeight.Medium)
                .fontColor(T.primary)
            }
            .layoutWeight(1)
            .alignItems(HorizontalAlign.Start)
            .padding(10)
            .borderRadius(10)
            .backgroundColor('#F2F5FC')

            Column({ space: 4 }) {
              Text('解锁')
                .fontSize(10)
                .fontColor(T.textSecondary)
              Row({ space: 2 }) {
                Text(`${this.usageUnlock}`)
                  .fontSize(17)
                  .fontWeight(FontWeight.Medium)
                  .fontColor(T.success)
                Text('次')
                  .fontSize(11)
                  .fontColor(T.success)
              }
            }
            .layoutWeight(1)
            .alignItems(HorizontalAlign.Start)
            .padding(10)
            .borderRadius(10)
            .backgroundColor('#F2F5FC')
          }
          .width('100%')

          // 应用用量条形列表
          Column({ space: 10 }) {
            ForEach(this.usageApps, (a: UsageApp) => {
              Column({ space: 5 }) {
                Row() {
                  Text(a.appName)
                    .fontSize(12)
                    .fontColor(T.textPrimary)
                    .layoutWeight(1)
                    .maxLines(1)
                    .textOverflow({ overflow: TextOverflow.Ellipsis })
                  Text(this.appMin(a.totalMs))
                    .fontSize(10)
                    .fontColor(T.textSecondary)
                }
                .width('100%')

                Row() {
                  Row()
                    .width(`${Math.round(this.appRatio(a.totalMs) * 100)}%`)
                    .height(4)
                    .borderRadius(2)
                    .backgroundColor(T.primary)
                }
                .width('100%')
                .height(4)
                .borderRadius(2)
                .backgroundColor('#EDF1F8')
              }
              .width('100%')
              .alignItems(HorizontalAlign.Start)
            }, (a: UsageApp) => a.package)
          }
          .width('100%')

          Text('来自对方设备上报')
            .fontSize(9)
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

      // ---- 通话统计（同上）----
      Column({ space: 10 }) {
        Column({ space: 2 }) {
          Text('通话统计')
            .fontSize(15)
            .fontWeight(FontWeight.Medium)
            .fontColor(T.textPrimary)
          Text('不含号码与内容')
            .fontSize(10)
            .fontColor(T.textTertiary)
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)

        if (!this.callsReady) {
          Text('对方今天还没有上报')
            .fontSize(12)
            .fontColor(T.textPrimary)
            .width('100%')
          Text('需要对方允许查看通话统计（只统计次数与时长）。')
            .fontSize(10)
            .fontColor(T.textTertiary)
            .width('100%')
        } else {
          Row({ space: 8 }) {
            this.callTile('来电', this.callsIn, T.primary)
            this.callTile('去电', this.callsOut, T.success)
            this.callTile('未接', this.callsMissed, T.danger)
          }
          .width('100%')

          Text(`总通话时长 ${this.humanMs(this.callsMs)}`)
            .fontSize(11)
            .fontColor(T.textSecondary)
            .width('100%')

          Text('来自对方设备上报')
            .fontSize(9)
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

      // ---- 流量 ----
      Text('流量统计')
        .fontSize(T.fsSection)
        .fontColor(T.textSecondary)
        .width('100%')
      Column({ space: 6 }) {
        Text('本版本不提供')
          .fontSize(13)
          .fontColor(T.textPrimary)
          .width('100%')
        Text('服务端目前没有流量接口，两边都没有上报，所以这项仍然空着。')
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

      Button('刷新报告')
        .width('100%')
        .height(36)
        .fontSize(13)
        .backgroundColor(T.primarySoft)
        .fontColor(T.primary)
        .onClick((): void => {
          this.loadReport();
        })

      if (this.partnerId.length === 0) {
        Text('配对之后才能看到对方的报告')
          .fontSize(T.fsCaption)
          .fontColor(T.textTertiary)
          .width('100%')
      }
    }
    .width('100%')
  }
}
