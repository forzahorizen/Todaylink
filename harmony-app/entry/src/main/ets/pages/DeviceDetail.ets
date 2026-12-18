import { router } from '@kit.ArkUI';
import { Api } from '../net/Api';
import { DeviceResp, DeviceStatus } from '../net/ApiModels';
import { NavBar } from '../components/NavBar';
import { T } from '../theme/Tokens';
import { NetText } from '../core/NetText';

interface DetailParams {
  userId: string;
  name: string;
}

/**
 * 一行「标签 + 值」。
 * 必须是 @Component + @Prop：@Builder 按值传参在异步数据回来后不会重绘（踩过三次）。
 */
@Component
struct InfoRow {
  @Prop label: string = '';
  @Prop value: string = '';

  build() {
    Row() {
      Text(this.label)
        .fontSize(13)
        .fontColor(T.textSecondary)
      Blank()
      Text(this.value)
        .fontSize(13)
        .fontColor(T.textPrimary)
    }
    .width('100%')
    .padding({ top: 9, bottom: 9 })
  }
}

/**
 * 对方设备详情：把 device/status 的字段一次列全。
 * 鸿蒙拿不到的项（流量、屏幕使用）明确标注，不编数据。
 */
@Entry
@Component
struct DeviceDetail {
  @State err: string = '';
  @State name: string = '对方';
  private userId: string = '';
  private s: DeviceStatus | null = null;

  @State battery: string = '-';
  @State charging: string = '-';
  @State network: string = '-';
  @State storage: string = '-';
  @State model: string = '-';
  @State brand: string = '-';
  @State soc: string = '-';
  @State uptime: string = '-';
  @State screen: string = '-';
  @State temp: string = '-';
  @State updated: string = '-';

  aboutToAppear(): void {
    const p = router.getParams() as DetailParams;
    if (p !== undefined) {
      this.userId = p.userId !== undefined ? p.userId : '';
      this.name = p.name !== undefined && p.name.length > 0 ? p.name : '对方';
    }
    this.load();
  }

  private ago(ts: number): string {
    if (ts <= 0) {
      return '未知';
    }
    const sec: number = Math.floor((Date.now() - ts) / 1000);
    if (sec < 60) {
      return `${sec} 秒前`;
    }
    if (sec < 3600) {
      return `${Math.floor(sec / 60)} 分钟前`;
    }
    return `${Math.floor(sec / 3600)} 小时前`;
  }

  private gb(bytes: number): string {
    if (bytes <= 0) {
      return '-';
    }
    // 和手机包装 / 系统设置里的 GB 一致，用 10^9 而不是 2^30
    return `${(bytes / 1000000000).toFixed(1)} GB`;
  }

  /** 对方上报的是简写（cellular/wifi）就翻译一下；已经是详细描述（如「中国移动 5G」）就原样显示 */


  private async load(): Promise<void> {
    if (this.userId.length === 0) {
      this.err = '缺少对方 ID';
      return;
    }
    try {
      const r: DeviceResp = await Api.deviceStatus(this.userId);
      const d: DeviceStatus | null = r.devices.length > 0 ? r.devices[0] : r.status;
      if (d === null) {
        this.err = '对方还没有上报设备状态';
        return;
      }
      this.s = d;
      this.battery = `${d.battery}%`;
      this.charging = d.charging ? '充电中' : '未充电';
      this.network = NetText.of(d.network);
      this.storage = `${this.gb(d.storageFreeBytes)} / ${this.gb(d.storageTotalBytes)}`;
      this.model = d.model;
      this.brand = d.brand;
      this.soc = d.soc.length > 0 ? d.soc : '-';
      this.uptime = d.uptimeMs > 0 ? this.durText(d.uptimeMs) : '-';
      this.screen = d.screenW > 0 ? `${d.screenW} × ${d.screenH}` : '-';
      this.temp = d.batteryTemp > 0 ? `${d.batteryTemp.toFixed(1)} ℃` : '-';
      this.updated = this.ago(d.ts);
    } catch (e) {
      this.err = `读取失败：${(e as Error).message}`;
    }
  }

  private durText(ms: number): string {
    const mins: number = Math.round(ms / 60000);
    if (mins < 60) {
      return `${mins} 分钟`;
    }
    const hours: number = Math.floor(mins / 60);
    if (hours < 24) {
      return `${hours} 小时 ${mins % 60} 分`;
    }
    return `${Math.floor(hours / 24)} 天 ${hours % 24} 小时`;
  }

  /**
   * 页面转场：从右侧轻微推入并淡入，退场缩小淡出。
   * 用官方 pageTransition，路由栈和返回手势都不受影响。
   */
  pageTransition() {
    PageTransitionEnter({ duration: 260, curve: Curve.FastOutSlowIn })
      .opacity(0)
      .translate({ x: 24 })
    PageTransitionExit({ duration: 200, curve: Curve.FastOutSlowIn })
      .opacity(0)
      .scale({ x: 0.98, y: 0.98 })
  }

  build() {
    Column() {
      NavBar({ title: `${this.name} 的设备` })

      Scroll() {
        Column({ space: 12 }) {
          if (this.err.length > 0) {
            Text(this.err)
              .fontSize(T.fsCaption)
              .fontColor(T.danger)
              .width('100%')
          }

          Column({ space: 2 }) {
            Text('状态')
              .fontSize(T.fsSection)
              .fontColor(T.textSecondary)
              .width('100%')
              .margin({ bottom: 4 })
            InfoRow({ label: '电量', value: this.battery })
            Divider().color(T.divider)
            InfoRow({ label: '充电', value: this.charging })
            Divider().color(T.divider)
            InfoRow({ label: '网络', value: this.network })
            Divider().color(T.divider)
            InfoRow({ label: '剩余 / 总存储', value: this.storage })
            Text('按 10^9 计（与手机标注一致），系统分区和保留空间另算，所以不等于包装盒上的 512 GB')
              .fontSize(9)
              .fontColor(T.textTertiary)
              .width('100%')
              .padding({ bottom: 6 })
            Divider().color(T.divider)
            InfoRow({ label: '电池温度', value: this.temp })
            Divider().color(T.divider)
            InfoRow({ label: '数据更新于', value: this.updated })
          }
          .width('100%')
          .alignItems(HorizontalAlign.Start)
          .padding(T.s16)
          .borderRadius(T.rCard)
          .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })

          Column({ space: 2 }) {
            Text('设备')
              .fontSize(T.fsSection)
              .fontColor(T.textSecondary)
              .width('100%')
              .margin({ bottom: 4 })
            InfoRow({ label: '品牌', value: this.brand })
            Divider().color(T.divider)
            InfoRow({ label: '机型', value: this.model })
            Divider().color(T.divider)
            InfoRow({ label: '芯片', value: this.soc })
            Divider().color(T.divider)
            InfoRow({ label: '分辨率', value: this.screen })
            Divider().color(T.divider)
            InfoRow({ label: '开机时长', value: this.uptime })
          }
          .width('100%')
          .alignItems(HorizontalAlign.Start)
          .padding(T.s16)
          .borderRadius(T.rCard)
          .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })

          Column({ space: 6 }) {
            Text('数据说明')
              .fontSize(T.fsSection)
              .fontColor(T.textSecondary)
              .width('100%')
            Text('上面这些数据由对方设备上报，鸿蒙端只负责展示。')
              .fontSize(10)
              .fontColor(T.textTertiary)
              .width('100%')
            Text('屏幕使用、通话统计在「报告」页可以看到对方的数据；本机鸿蒙只能统计亮屏时长与解锁次数。')
              .fontSize(10)
              .fontColor(T.textTertiary)
              .width('100%')
            Text('流量统计服务端暂无接口，两边都没有数据；应用事件流鸿蒙端暂未接入。')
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

          Button('刷新')
            .width('100%')
            .height(36)
            .fontSize(13)
            .backgroundColor(T.primarySoft)
            .fontColor(T.primary)
            .onClick((): void => {
              this.err = '';
              this.load();
            })

          Blank().height(30)
        }
        .padding({ left: 16, right: 16 })
      }
      .layoutWeight(1)
      .scrollBar(BarState.Off)
      .align(Alignment.TopStart)
      // 内容铺到屏幕底：手势条区域背景透明后，内容要一直延伸下去，
      // 手势条才会浮在内容上（和首页一致）
      .expandSafeArea([SafeAreaType.SYSTEM], [SafeAreaEdge.BOTTOM])
    }
    .width('100%')
    .height('100%')
    .backgroundColor(T.bg)
    // 页面底色也要铺到屏幕底，否则手势条那 32vp 露出的是窗口底色（#F0F5FD），
    // 和页面 #F6F8FB 有色差，看起来就是底部一条带
    .expandSafeArea([SafeAreaType.SYSTEM], [SafeAreaEdge.BOTTOM])
  }
}
