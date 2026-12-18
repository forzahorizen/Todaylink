import { T } from '../theme/Tokens';
import { NetText } from '../core/NetText';
import { StickerStore } from '../core/StickerStore';
import { NavStyle } from '../core/NavStyle';
import { NavBarTabs } from '../components/NavBarTabs';
import { PageTitleBar, TITLE_BAR_H } from '../components/PageTitleBar';
import { Api, DAY_MS } from '../net/Api';
import { Http } from '../net/Http';
import { Session } from '../store/Session';
import { SelfTest, SelfTestResult } from '../track/SelfTest';
import { trackController } from '../track/TrackController';
import { LocationTracker, TrackPoint } from '../track/LocationTracker';
import { Message, QuoteRef } from '../net/ApiModels';
import { TrackSettings } from '../core/TrackSettings';
import { LastPos, PosSnapshot } from '../core/LastPos';
import { Realtime } from '../net/Realtime';
import { Permissions } from '../core/Permissions';
import { AddressResolver } from '../core/AddressResolver';
import { ReportTab } from './tabs/ReportTab';
import { ProfileTab } from './tabs/ProfileTab';
import { ChatTab } from './tabs/ChatTab';
import { HomeTab } from './tabs/HomeTab';
import { AlbumTab } from './tabs/AlbumTab';
import { AlbumDetailView } from '../components/AlbumDetailView';
import { PhotoViewer } from '../components/PhotoViewer';
import { DeviceStatus } from '../track/DeviceStatus';
import { DeviceName } from '../core/DeviceName';
import { HarmonyIdentity } from '../core/HarmonyIdentity';
import { AppVersion } from '../core/AppVersion';
import { UpdateChecker, UpdateInfo } from '../core/UpdateChecker';
import { Notifier } from '../core/Notifier';
import { TripsResp, User, LatestResp, Point, ProfileUser, DevicesResp, DeviceSession,
  DeviceStatus as DeviceStatusInfo } from '../net/ApiModels';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { window } from '@kit.ArkUI';
import { display } from '@kit.ArkUI';
import { inputMethod } from '@kit.IMEKit';
import { KeyboardAvoidMode } from '@kit.ArkUI';
import { GeoUtils } from '../track/GeoUtils';
import { preferences } from '@kit.ArkData';
import { router, promptAction } from '@kit.ArkUI';
import { common } from '@kit.AbilityKit';

interface TimelineRow {
  ts: number;
  text: string;
}

interface MapParams {
  userId: string;
}

interface DetailParams {
  userId: string;
  name: string;
}

interface WsDeviceRequest {
  id: string;
  deviceName: string;
  platform: string;
}

interface WsDeviceRequestMsg {
  type: string;
  request: WsDeviceRequest;
}

/** WS location:update：对方上报了新点 */
interface WsLocationMsg {
  type: string;
  userId: string;
  point: Point;
}

/**
 * 采纳一个新坐标的精度上限（米）。
 * 超过它只记日志、不动图钉：室内蜂窝/网络点常见 100~300 m，
 * 让这种点成为「当前位置」就是之前图钉甩到隔壁街区的原因。
 */
const ACC_ADOPT_MAX: number = 60;

const CHAT_CHROME: string = '#F5F5F5';

interface RouteParams {
  userId: string;
  dayStart: number;
}

interface RepRow {
  ts: number;
  text: string;
  stay: boolean;
}

interface WsChatMsg {
  id: string;
  from: string;
  body: string;
  kind: string;
}

@Entry
@Component
struct Index {
  @State tab: number = 0;
  /** 照片库刷新信号：从详情页返回时自增，让 AlbumTab 重拉（其余页面无感） */
  @State albumTick: number = 0;
  /** 打开的照片详情（空=关闭）。浮层和相册网格同页，才能做共享元素转场 */
  @State openPhotoId: string = '';
  @State openPhotoUrl: string = '';
  /** 详情大图的共享元素 id：相册网格 / 聊天卡片两种来源，从哪张图来就缩回哪张 */
  @State openPhotoHero: string = '';
  /** 聊天图片全屏浮层：消息 id 同时当共享元素 id 的后缀 */
  @State viewerId: string = '';
  @State viewerSrc: string = '';
  /** 收起时置 true，让浮层把黑幕淡掉（和缩回动画同一段时长） */
  @State viewerClosing: boolean = false;
  /** 状态栏高度（vp）：沉浸式布局下页面从屏幕顶开始，内容要让开这一段 */
  @State safeTop: number = 0;
  /** 手势条高度（vp）：全屏后布局不再避让底部，底栏容器要用它补偿回原位 */
  @State safeBottom: number = 0;
  @State netState: string = '未检测';
  @State netOk: boolean = false;
  /** 冷启动静默查到的可用更新：首页顶部横幅就靠这三项 */
  @State updVer: string = '';
  @State updUrl: string = '';
  @State updShow: boolean = false;
  @State loggedIn: boolean = false;
  @State nickname: string = '未登录';
  @State selfTest: string = '未运行';
  @State selfTestOk: boolean = false;

  // 采集状态
  @State tracking: boolean = false;
  /** 开关的受控状态：启动失败时能真正把它拨回去 */
  @State shareOn: boolean = false;
  /** 正在启动/停止：期间禁用开关，避免连点造成并发 start */
  @State starting: boolean = false;
  @State bgRunning: boolean = false;
  @State collected: number = 0;
  /** 上次把统计写盘的时间 / 数值，避免每秒都写 */
  /** 自动恢复共享只尝试一次 */
  private autoResumeTried: boolean = false;
  private lastPersistAt: number = 0;
  private lastPersistCount: number = -1;
  @State uploaded: number = 0;
  @State pending: number = 0;
  @State accText: string = '-';
  @State agoText: string = '-';
  @State trackLog: string = '';
  @State serverLatest: string = '';
  @State stepsReady: boolean = false;
  @State arrivals: number = 0;
  @State departures: number = 0;
  @State preset: string = 'balanced';
  @State partnerAddr: string = '';
  /** 对方当前坐标（首页内嵌地图用） */
  @State partnerLat: number = 0;
  @State partnerLon: number = 0;
  @State distanceText: string = '';
  @State myAddr: string = '';
  @State myPos: string = '';
  @State myMeta: string = '';
  @State myTrips: number = 0;
  @State myStays: number = 0;
  /** 我自己的坐标，用来在地图卡上打第二个标记 */
  @State myLat: number = 0;
  @State myLon: number = 0;
  /** 上一次「我」的定位时间与精度：用来挡掉更差的网络点覆盖更好的卫星点 */
  private myFixTs: number = 0;
  private myFixAcc: number = 0;
  /** 正在拉高精度定位，避免 onPageShow 和定时器并发重复请求 */
  private myFixBusy: boolean = false;
  /** 上一次「尝试」定位的时刻（含失败），用于失败退避，防止反复唤醒 GNSS */
  private myFixTryTs: number = 0;
  @State permMissing: boolean = false;
  @State permText: string = '';
  private permRecheck: boolean = false;

  // 对方（真实数据）
  @State partnerId: string = '';
  @State partnerName: string = '';
  @State partnerPos: string = '';
  @State partnerMeta: string = '';
  @State deviceMeta: string = '';
  /** 是否已与对方完成配对授权（四项里任一开启即算已授权） */
  @State pairOk: boolean = false;
  /** 授权状态：none / partnerOnly / mineOnly / partial / ok */
  @State pairState: string = 'none';
  /** 授权状态文案（带方向与数量） */
  @State pairStateText: string = '未授权';
  /** 本机已开启的授权项数（0-4） */
  @State pairMine: number = 0;
  /** 被合并掉的历史会话条数（UI 提示用） */
  @State devMerged: number = 0;
  /** 设备别名表：{ deviceId: 备注名 }，仅本机保存（历史数据，只读兼容） */
  private devAliases: Map<string, string> = new Map();
  /** 本机设备名（用户可改，云端同步；空串表示没改过，用出厂名） */
  @State myDeviceName: string = '';
  /** 对方已开启的授权项数（0-4） */
  @State pairPartner: number = 0;
  /** 对方最新点的原始值（用于每秒刷新「N 分钟前」，避免文字冻住） */
  private partnerTs: number = 0;
  private partnerAcc: number = 0;
  private partnerSpeed: number = 0;
  /** 对方设备状态的时间戳（判断「设备在线但定位停更」） */
  private partnerDevTs: number = 0;
  /** 对方自动刷新节流 */
  private partnerTick: number = 0;
  /** 上次解析地址用的坐标 key（节流） */
  private lastAddrKey: string = '';
  /** 当前定位方式（rtk/gnss/network/indoor） */
  @State fixSource: string = '';
  /** 极光漂移进度 0→1（无限往复） */
  /** 屏幕高度（vp）：极光背景按这个高度固定排版，键盘弹起时不被压扁 */
  @State screenH: number = 0;
  @State pairHint: string = '';
  @State timeline: string[] = [];
  @State timelineEmpty: boolean = true;
  /** partner = 对方的时间线；me = 我自己的（同一套行程/停留数据） */
  @State timelineWho: string = 'partner';
  /** 轨迹停留默认收起，展开才显示日期条/统计/明细 */
  @State stayOpen: boolean = false;
  /** 手动刷新中（按钮转圈/置灰用） */
  @State refreshing: boolean = false;
  /** 对方数据刷新占用中：地图浮层与「刷新对方状态」两处入口共用，防连点重复请求 */
  private peerBusy: boolean = false;
  /** 选中的日期（当天 0 点），0 表示今天 */
  @State selDayStart: number = 0;
  @State stayDurText: string = '';
  @State moveText: string = '';
  @State tripCount: number = 0;
  @State stayCount: number = 0;
  @State devBattery: string = '-';
  @State devCharging: string = '';
  @State devNetwork: string = '-';
  /** 信号格文案（▂▄▆ 等），没有蜂窝信息时为空 */
  @State devSignal: string = '';
  /** 导航栏材质档位（设置页可改，回到前台时重读） */
  @State navStyle: number = 0;
  /** 标题栏 / 导航栏是否改用官方系统材质（沉浸光感，材质验证页可切） */
  @State navMaterial: boolean = true;
  @State devModel: string = '-';
  @State devStorage: string = '-';
  /** 报告页：0 = 今天，负数 = 往前几天 */
  @State repUpdated: string = '';
  /** 报告页当天明细行 */
  /** 本机在当前账号下的设备角色：owner / guest */
  @State deviceRole: string = '';
  @State myAccount: string = '';
  /** 自己的 userId（区分 WS 推送是不是对方发的、引用块里认「我」） */
  @State myUserId: string = '';
  @State myNick: string = '';
  @State devList: DeviceSession[] = [];
  /** 首页采集统计是否展开 */
  @State showStats: boolean = false;
  /** 输入法高度（px）；>0 表示键盘弹起 */
  @State kbHeight: number = 0;
  @State ownerName: string = '';

  private ticker: number = -1;
  private chatTimer: number = -1;

  @State messages: Message[] = [];
  @State msgDayLabels: string[] = [];
  @State myAvatar: string = '';
  @State partnerAvatar: string = '';
  /** 是否停在列表底部：在底部才自动跟随新消息，避免翻历史时被拽走 */
  /** 是否贴在底部：贴住时新消息/键盘变化都跟随，翻历史时不动 */
  /** 精确采集：5 秒一次，3 分钟没走远就自动关 */
  @State preciseOn: boolean = false;
  @State preciseLeft: number = 180;
  /** 锁定采样间隔：开启后不自动调节 */
  @State lockOn: boolean = false;
  private preciseTimer: number = -1;
  private preciseAnchorLat: number = 0;
  private preciseAnchorLon: number = 0;
  /** 用户是否正在手动拖动（程序自动滚底不算） */
  /** 上一次的滚动偏移，用来判断用户是往上翻还是往下滑 */
  /** 翻历史时新到的消息条数，>0 就在列表底部浮一个「N 条新消息 ↓」 */
  /** 聊天 tab 未读角标 */
  @State unread: number = 0;
  private lastReadTs: number = 0;

  @State draft: string = '';
  @State chatErr: string = '';
  @State sending: boolean = false;
  @State peerTyping: boolean = false;
  @State wsState: string = 'off';
  @State pendingRequests: number = 0;

  private rt: Realtime = new Realtime();
  private rtOn: boolean = false;
  private lastTypingSentAt: number = 0;
  private typingHideTimer: number = -1;

  /** 监听输入法高度：键盘弹起时要收掉导航栏 */
  private watchKeyboard(): void {
    try {
      window.getLastWindow(getContext(this)).then((win: window.Window) => {
        win.on('avoidAreaChange', (data: window.AvoidAreaOptions) => {
          if (data.type === window.AvoidAreaType.TYPE_KEYBOARD) {
            const prev: number = this.kbHeight;
            this.kbHeight = data.area.bottomRect.height;
            hilog.info(0x0000, 'TodayLink', 'kb height px=%{public}d vp=%{public}d', this.kbHeight, px2vp(this.kbHeight));
            // 键盘弹起会把列表可视区压矮，停在原偏移就会「看不见最后一条」；
                      }
        });
      }).catch((): void => {
        // 拿不到窗口就退化为不处理
      });
    } catch (e) {
      // 忽略
    }
  }

  /** 手势条跟当前页底色走：聊天页底部是半透明白条，其它页是页面底色 */
  private syncNavBarColor(): void {
    const chrome: string = this.tab === 1 ? CHAT_CHROME : T.bg;
    // 手势条区域系统会自己压暗约 3 个灰阶，这里预先补上去，肉眼才是一整片
    // 手势条区域透明，交给页面内容自己铺到底（实色会和内容形成一条色带）
    const navColor: string = '#00000000';
    try {
      window.getLastWindow(getContext(this)).then((win: window.Window) => {
        // 窗口底色也一起改：手势条最底下那条缝是窗口背景画的
        win.setWindowBackgroundColor(chrome);
        // 沉浸式布局：页面从屏幕最顶开始排，内容才能铺到状态栏后面（抖音那效果）。
        // 代价是布局同时也不再避让底部安全区，底部那层要自己补偿（见底栏容器 padding）
        win.setWindowLayoutFullScreen(true).then((): void => {
          const sys: window.AvoidArea = win.getWindowAvoidArea(window.AvoidAreaType.TYPE_SYSTEM);
          // 全屏布局下 TYPE_SYSTEM 的底部有时返回 0，手势条区域要看 NAVIGATION_INDICATOR
          let bottomPx: number = sys.bottomRect.height;
          try {
            const ind: window.AvoidArea =
              win.getWindowAvoidArea(window.AvoidAreaType.TYPE_NAVIGATION_INDICATOR);
            if (ind.bottomRect.height > bottomPx) {
              bottomPx = ind.bottomRect.height;
            }
          } catch (e) {
            // 低版本没有这个枚举，忽略
          }
          this.safeTop = px2vp(sys.topRect.height);
          this.safeBottom = px2vp(bottomPx);
          hilog.info(0x0000, 'TodayLink',
            'immersive: topPx=' + sys.topRect.height + ' bottomPx=' + bottomPx +
            ' safeTop=' + this.safeTop + ' safeBottom=' + this.safeBottom);
        }).catch((e: BusinessError): void => {
          hilog.error(0x0000, 'TodayLink', 'layoutFullScreen failed %{public}d', e.code);
        });
        // 状态栏必须刷成全透明：它默认是 #66000000 半透明黑，会把铺上来的内容压暗盖住
        win.setWindowSystemBarProperties({
          statusBarColor: '#00000000',
          navigationBarColor: navColor,
          statusBarContentColor: '#1A1D26',
          navigationBarContentColor: '#1A1D26'
        }).catch((): void => {
          // 忽略
        });
      }).catch((): void => {
        // 忽略
      });
    } catch (e) {
      // 忽略
    }
  }

  /** 收起输入法（点空白处调用） */
  private hideKeyboard(): void {
    try {
      inputMethod.getController().stopInputSession();
    } catch (e) {
      // 忽略
    }
  }
  /** 启动时算一次稳定 ID 并打日志（验证卸载重装后是否一致） */
  private async logStableId(): Promise<void> {
    try {
      await DeviceStatus.ensureDeviceId(getContext(this) as common.UIAbilityContext);
    } catch (e) {
      // 忽略
    }
  }

  /** 用稳定 ID 补登记/升级设备（旧会话绑定的是 hm_ 开头的随机 ID） */
  private async registerDeviceOnce(): Promise<void> {
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      // 先读回用户改过的设备名：注册与改名共用同一个值，
      // 否则每次启动都拿「品牌 型号」去注册，会把改过的名字盖回去。
      await DeviceName.load(ctx);
      this.myDeviceName = DeviceName.custom();
      const did: string = await DeviceStatus.ensureDeviceId(ctx);
      const name: string = DeviceName.display();
      await Api.registerDevice(did, name);
      hilog.info(0x0000, 'TodayLink', 'device registered id=%{public}s',
        did.length > 8 ? `${did.slice(0, 8)}…(${did.length})` : did);
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', 'register device failed: %{public}s', (e as Error).message);
    }
  }

  aboutToAppear(): void {
    // 极光背景改成静态：光斑位置固定，不再缓慢漂移
    // 背景层要按整屏高度排版，键盘把页面压矮时光斑才不会跟着基准点往上移
    try {
      this.screenH = px2vp(display.getDefaultDisplaySync().height);
    } catch (e) {
      // 忽略
    }
    // 自己的 userId：WS 分发和引用块都要用，从会话里取一次（登录态已恢复）
    const self: User | undefined = Session.getUser();
    if (self !== undefined) {
      this.myUserId = self.id;
    }
    // 先用上次的位置把地图画出来（毫秒级），网络回来再覆盖
    this.loadLastPos();
    HarmonyIdentity.loadPrefsSeed(getContext(this) as common.UIAbilityContext);
    this.logStableId();
    // 冷启动先要一次自己的真实位置，别等 loadMySide 读回服务端旧点
    setTimeout((): void => {
      this.refreshMyFix();
    }, 800);
    // 默认 OFFSET 会把整页顶上去，和我们自己的布局叠加导致对不齐；改成 RESIZE，页面直接缩到键盘上方
    try {
      this.getUIContext().setKeyboardAvoidMode(KeyboardAvoidMode.RESIZE);
    } catch (e) {
      // 忽略
    }
    this.watchKeyboard();
    this.syncNavBarColor();
    Http.onUnauthorized = (): void => {
      Session.clear();
      // 401 退登时把持久 token 也删掉：之前只清 Session，进程重启后又拿旧 token 反复恢复
      Api.logout().catch((): void => {});
      router.replaceUrl({ url: 'pages/Login' });
    };
    // 纯函数自检：不碰网络，跑一遍确认判定引擎移植正确
    const r: SelfTestResult = SelfTest.run();
    this.selfTest = r.summary();
    this.selfTestOk = r.failures.length === 0;

    trackController.onChanged = (): void => {
      this.syncTrack();
    };
    trackController.onLog = (line: string): void => {
      this.trackLog = line;
      this.syncTrack();
    };
    this.ticker = setInterval((): void => {
      this.syncTrack();
      this.maybePersistCounters();
      this.refreshPartnerMeta();
      this.partnerTick++;
      // 我的位置看门狗：停在首页时，手上的点太旧就补一次。
      // 没有这个，60 秒一次的 loadPartnerData 会不断拿服务端采集点覆盖图钉，
      // 而那个点的新鲜度是被「静止降频」控制的 —— 降到 600 秒就是 10 分钟前的位置。
      if (this.tab === 0 && this.partnerTick % 30 === 0) {
        this.ensureMyFixFresh();
      }
      // 对方数据 20 秒自动拉一次（WS 通了会更快，这里是兜底）
      if (this.partnerTick % 20 === 0 && this.partnerId.length > 0 && this.tab === 0) {
        this.loadPartnerData();
      }
      // 跨天清零：每秒判一次字符串比较，成本可以忽略
      if (trackController.running) {
        trackController.checkDayRollover(getContext(this) as common.UIAbilityContext);
      }
    }, 1000);

    // 先恢复到登录态（拿到 token）再做依赖鉴权的加载：见 bootstrap()
    this.bootstrap();
    this.loadPreset();
    this.loadLock();
    NavStyle.load(getContext(this) as common.UIAbilityContext).then((v: number): void => {
      this.navStyle = v;
    });
    NavStyle.loadMaterial(getContext(this) as common.UIAbilityContext).then((on: boolean): void => {
      this.navMaterial = on;
    });
    this.restoreCounters();
    this.checkPerms();
    this.maybeGuide();
    AddressResolver.loadKey(getContext(this) as common.UIAbilityContext);
    Notifier.init(getContext(this) as common.UIAbilityContext);
  }

  aboutToDisappear(): void {
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      trackController.persistCounters(ctx);
    } catch (e) {
      // 忽略
    }
    if (this.ticker >= 0) {
      clearInterval(this.ticker);
      this.ticker = -1;
    }
    if (this.preciseTimer >= 0) {
      clearInterval(this.preciseTimer);
      this.preciseTimer = -1;
    }
    if (this.typingHideTimer >= 0) {
      clearTimeout(this.typingHideTimer);
      this.typingHideTimer = -1;
    }
    this.stopChatPolling();
    this.stopRealtime();
  }

  private onTabChange(i: number): void {
    // 切到「我的」时重查一次授权，避免开关改了界面不跟着变（5-tab 里「我的」是 4）
    if (i === 4) {
      this.loadPairState();
    }
    this.tab = i;
    if (i === 1) {
      this.markChatRead();
      this.loadMessages();
      this.startChatPolling();
    } else {
      this.stopChatPolling();
    }
    this.syncNavBarColor();
    if (i === 0) {
      // 切回首页立刻对齐一次，否则会显示离开时的旧点
      this.loadPartnerData();
    }
    if (i === 3) {
      // 报告页的行程有 30 秒缓存，切过来时强制拿一次新的（5-tab 里「报告」是 3）
      Api.invalidateTrips();
    }
    // WS 不随 tab 断开：设备审批请求可能在任何页面到达
    this.startRealtime();
  }

  private relTime(ts: number): string {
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
    if (sec < 86400) {
      return `${Math.floor(sec / 3600)} 小时前`;
    }
    return `${Math.floor(sec / 86400)} 天前`;
  }

  /** 把短时间内连续到达的消息攒成一条通知，避免刷屏（合并逻辑在 Notifier 内，不用定时器） */
  private queueChatNotify(m: WsChatMsg): void {
    Notifier.chatMessage(this.partnerName, m.body, m.kind, m.id);
  }

  /** 进入聊天页：清未读并记住已读水位 */
  private async markChatRead(): Promise<void> {
    this.unread = 0;
    this.lastReadTs = Date.now();
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const store = await preferences.getPreferences(ctx, 'todaylink');
      await store.put('lastReadTs', this.lastReadTs);
      await store.flush();
    } catch (e) {
      // 忽略
    }
  }

  /** 启动时按「上次已读时间」算未读条数 */
  private async loadUnread(): Promise<void> {
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const store = await preferences.getPreferences(ctx, 'todaylink');
      this.lastReadTs = await store.get('lastReadTs', 0) as number;
      if (this.lastReadTs <= 0) {
        this.unread = 0;
        return;
      }
      const list: Message[] = await Api.messages(0);
      let n: number = 0;
      for (const m of list) {
        if (!m.mine && m.ts > this.lastReadTs) {
          n += 1;
        }
      }
      this.unread = n;
    } catch (e) {
      this.unread = 0;
    }
  }

  /** 实时通道：新消息、正在输入、设备审批请求都走这里 */
  private startRealtime(): void {
    if (this.rtOn) {
      return;
    }
    if (Http.token.length === 0) {
      return;
    }
    this.rt.onEvent = (type: string, raw: string): void => {
      this.handleWsEvent(type, raw);
    };
    // onState 要在 connect 之前挂：connect 里会同步回调一次 'connecting'
    this.rt.onState = (s: string): void => {
      this.wsState = s;
      trackController.setWsReady(s === 'ready');
    };
    this.rt.connect(Http.token);
    this.rtOn = true;
  }

  private handleWsEvent(type: string, raw: string): void {
    hilog.info(0x0000, 'TodayLink', 'ws event=%{public}s', type);
    if (type === 'chat:message') {
      if (this.tab === 1) {
        this.loadMessages();
        this.markChatRead();
      } else {
        this.unread += 1;
        // 不在聊天页就发系统通知，否则消息静悄悄过去
        try {
          const m: WsChatMsg = JSON.parse(raw) as WsChatMsg;
          this.queueChatNotify(m);
        } catch (e) {
          // 忽略解析失败
        }
      }
    } else if (type === 'chat:typing') {
      if (this.tab !== 1) {
        return;
      }
      this.peerTyping = true;
      if (this.typingHideTimer >= 0) {
        clearTimeout(this.typingHideTimer);
      }
      this.typingHideTimer = setTimeout((): void => {
        this.peerTyping = false;
        this.typingHideTimer = -1;
      }, 4000);
    } else if (type === 'device:request') {
      try {
        const m: WsDeviceRequestMsg = JSON.parse(raw) as WsDeviceRequestMsg;
        Notifier.deviceRequest(m.request.deviceName, m.request.platform, m.request.id);
      } catch (e) {
        // 忽略
      }
      this.onDeviceRequest(raw);
    } else if (type === 'location:update') {
      // 对方上报了新点：立刻更新首页，不用等轮询
      try {
        const m = JSON.parse(raw) as WsLocationMsg;
        // 只认「当前配对的那个人」的点：同账号可能还有别的关系 / 别的设备在线
        if (m.point !== undefined && m.userId !== this.myUserId &&
          (this.partnerId.length === 0 || m.userId === this.partnerId)) {
          this.applyPartnerPoint(m.point);
          this.loadMySide(m.point.lat, m.point.lon);
        }
      } catch (e) {
        // 忽略
      }
    } else if (type === 'profile:update') {
      this.loadPartnerData();
    } else if (type === 'device:renamed') {
      // 某台设备改了名（服务端广播）：直接重拉设备列表，本机行也会跟着更新
      this.loadDeviceRole();
    }
  }

  /** 别的设备请求登录 → 立刻弹窗，让主设备同意/拒绝 */
  private async onDeviceRequest(raw: string): Promise<void> {
    try {
      const msg: WsDeviceRequestMsg = JSON.parse(raw) as WsDeviceRequestMsg;
      const req: WsDeviceRequest = msg.request;
      const r = await promptAction.showDialog({
        title: '新设备请求登录',
        message: `「${req.deviceName}」（${req.platform}）请求登录此账号。\n同意后它会成为共享设备，可查看位置；拒绝则无法登录。`,
        buttons: [
          { text: '拒绝', color: '#666666' },
          { text: '同意', color: T.primary }
        ]
      });
      if (r.index === 1) {
        await Api.approveDevice(req.id);
        promptAction.showToast({ message: '已同意该设备', duration: 1500 });
      } else {
        await Api.rejectDevice(req.id);
        promptAction.showToast({ message: '已拒绝该设备', duration: 1500 });
      }
      this.refreshPending();
    } catch (e) {
      // 用户关掉弹窗或网络失败：不打扰
    }
  }

  private async refreshPending(): Promise<void> {
    try {
      const d = await Api.devices();
      this.pendingRequests = d.requests.length;
    } catch (e) {
      this.pendingRequests = 0;
    }
  }

  private stopRealtime(): void {
    if (!this.rtOn) {
      return;
    }
    this.rt.close();
    this.rtOn = false;
    this.peerTyping = false;
  }

  /** 输入时节流上报「正在输入」，服务端 2 秒内只放行一条 */
  private notifyTyping(): void {
    const now: number = Date.now();
    if (now - this.lastTypingSentAt < 3000) {
      return;
    }
    this.lastTypingSentAt = now;
    Api.typing();
  }

  private startChatPolling(): void {
    if (this.chatTimer >= 0) {
      return;
    }
    // 3 秒轮询：比 WS 简单，消息量小时够用；后续可换 Realtime
    this.chatTimer = setInterval((): void => {
      this.loadMessages();
    }, 3000);
  }

  private stopChatPolling(): void {
    if (this.chatTimer >= 0) {
      clearInterval(this.chatTimer);
      this.chatTimer = -1;
    }
  }

  /**
   * 合并同一台设备的多条会话。
   *
   * 设备 ID 换过几次（hm_ / u0b62d55 / u6b16fb05 / ubd768db8），服务端按 session 存，
   * 于是同一台手机在列表里出现好几行。按「设备名 + 平台」归并，保留最后活跃的那条。
   */
  private mergeDevices(list: DeviceSession[]): DeviceSession[] {
    const map: Map<string, DeviceSession> = new Map();
    for (const d of list) {
      const key: string = `${d.deviceName}|${d.platform}`;
      const cur: DeviceSession | undefined = map.get(key);
      if (cur === undefined || d.lastSeenAt > cur.lastSeenAt) {
        map.set(key, d);
      }
    }
    const out: DeviceSession[] = [];
    map.forEach((v: DeviceSession): void => {
      out.push(v);
    });
    out.sort((a: DeviceSession, b: DeviceSession): number => b.lastSeenAt - a.lastSeenAt);
    return out;
  }

  /** 判断本机是主设备还是被授权共享的设备，guest 要在首页提示权限受限 */
  /** 读设备别名（preferences 里存 JSON） */
  private async loadDevAliases(): Promise<void> {
    try {
      const st = await preferences.getPreferences(getContext(this) as common.UIAbilityContext, 'todaylink');
      const raw: string = await st.get('devAliases', '') as string;
      if (raw.length > 0) {
        const obj = JSON.parse(raw) as Record<string, string>;
        this.devAliases = new Map();
        for (const k of Object.keys(obj)) {
          this.devAliases.set(k, String(obj[k]));
        }
      }
    } catch (e) {
      // 忽略
    }
  }

  /** 本机在设备列表里的会话 id（改名要按会话定位） */
  private mySessionId(): string {
    for (const s of this.devList) {
      if (s.deviceId.length > 0 && s.deviceId === this.thisDeviceId) {
        return s.id;
      }
    }
    return '';
  }

  /**
   * 改本机设备名。
   *
   * 语义是「设备自己的名字」（类似微信昵称）：改一次跟着账号走，
   * 其他登录设备拉 GET /api/devices 就能看到同一个名字。
   *
   * 三步，任一步失败都不影响本地：
   *   1. 写 preferences 并立刻更新界面（不等网络）
   *   2. 调专用改名接口 POST /api/devices/:id/name
   *   3. 该接口在旧服务端上还不存在，兜底走设备登记接口（按 deviceId upsert，可改写 device_name）
   */
  private async renameMyDevice(sessionId: string, name: string): Promise<boolean> {
    const v: string = DeviceName.normalize(name);
    if (v.length === 0) {
      promptAction.showToast({ message: '设备名不能为空', duration: 1500 });
      return false;
    }
    if (v === DeviceName.display()) {
      return true;
    }
    const ctx = getContext(this) as common.UIAbilityContext;
    if (v === DeviceName.system()) {
      // 输入的就是出厂名：当成「恢复默认」，清掉本地自定义值
      await DeviceName.clear(ctx);
      this.myDeviceName = '';
    } else {
      await DeviceName.save(ctx, v);
      this.myDeviceName = v;
    }

    let synced: boolean = false;
    const sid: string = sessionId.length > 0 ? sessionId : this.mySessionId();
    if (sid.length > 0) {
      synced = await Api.tryRenameDevice(sid, v);
    }
    if (!synced) {
      try {
        const did: string = await DeviceStatus.ensureDeviceId(ctx);
        await Api.registerDevice(did, v);
        synced = true;
      } catch (e) {
        hilog.warn(0x0000, 'TodayLink', 'rename sync failed: %{public}s', (e as Error).message);
      }
    }
    await this.loadDeviceRole();
    promptAction.showToast({
      message: synced ? '设备名已同步，其他设备刷新后可见' : '已在手机生效，云端同步暂不可用',
      duration: 2000
    });
    hilog.info(0x0000, 'TodayLink', 'rename device -> %{public}s synced=%{public}s', v, `${synced}`);
    return true;
  }

  private async loadDeviceRole(): Promise<void> {
    try {
      const me: User | undefined = Session.getUser();
      if (me !== undefined) {
        this.myAccount = me.account;
        this.myNick = me.name;
      }
      const ctx = getContext(this) as common.UIAbilityContext;
      const did: string = await DeviceStatus.ensureDeviceId(ctx);
      this.thisDeviceId = did;
      const d: DevicesResp = await Api.devices();
      const merged: DeviceSession[] = this.mergeDevices(d.devices);
      this.devMerged = d.devices.length - merged.length;
      if (this.devAliases.size === 0) {
        await this.loadDevAliases();
      }
      for (const s of merged) {
        const a = this.devAliases.get(s.deviceId);
        if (a !== undefined && a.length > 0) {
          s.alias = a;
        }
      }
      this.devList = merged;
      for (const s of d.devices) {
        if (s.deviceId === did) {
          this.deviceRole = s.role;
          // 本机没改过名时，用服务端返回的名字兜底展示；改过就以本地为准，别被旧值盖回去
          if (DeviceName.custom().length === 0 && s.deviceName.length > 0) {
            this.myDeviceName = s.deviceName;
          }
        }
        if (s.role === 'owner') {
          this.ownerName = s.deviceName;
        }
      }
    } catch (e) {
      this.deviceRole = '';
    }
  }

  /** 聊天页头像：我和对方的 */
  private async loadAvatars(): Promise<void> {
    try {
      const u: ProfileUser = await Api.profile();
      this.myAvatar = u.avatar;
    } catch (e) {
      this.myAvatar = '';
    }
    try {
      const p: ProfileUser = await Api.partnerProfile();
      this.partnerAvatar = p.avatar;
    } catch (e) {
      this.partnerAvatar = '';
    }
  }

  private async loadMessages(): Promise<void> {
    try {
      const list = await Api.messages(0);
      this.messages = list;
      // 每天的第一条前面插一个日期分隔
      this.msgDayLabels = this.buildDayLabels(list);
      this.chatErr = '';
    } catch (e) {
      this.chatErr = `读取消息失败：${(e as Error).message}`;
    }
  }

  /** 给每条消息算一个「日期分隔」文案，同一天内为空 */
  private buildDayLabels(list: Message[]): string[] {
    const out: string[] = [];
    let lastDay: string = '';
    const today: string = this.dayKey(Date.now());
    const yesterday: string = this.dayKey(Date.now() - DAY_MS);
    for (const m of list) {
      const key: string = this.dayKey(m.ts);
      if (key !== lastDay) {
        lastDay = key;
        if (key === today) {
          out.push('今天');
        } else if (key === yesterday) {
          out.push('昨天');
        } else {
          const d = new Date(m.ts);
          out.push(`${d.getMonth() + 1} 月 ${d.getDate()} 日`);
        }
      } else {
        out.push('');
      }
    }
    return out;
  }

  private dayKey(ts: number): string {
    const d = new Date(ts);
    return `${d.getFullYear()}-${d.getMonth()}-${d.getDate()}`;
  }

  /** 返回是否发送成功：失败时上层要保留草稿与引用条（不能把用户打的字清掉） */
  private async sendDraft(quote?: QuoteRef): Promise<boolean> {
    const text: string = this.draft.trim();
    if (text.length === 0 || this.sending) {
      return false;
    }
    this.sending = true;
    try {
      await Api.sendMessage(text, '', quote);
      this.draft = '';
      await this.loadMessages();
      return true;
    } catch (e) {
      this.chatErr = (e as Error).message;
      return false;
    } finally {
      this.sending = false;
    }
  }

  /** 把一张相册照片以「相册引用」发到聊天：对方点开卡片就能回到那张照片 */
  private async sendAlbumRef(photoId: string, url: string): Promise<void> {
    if (this.sending) {
      return;
    }
    this.sending = true;
    try {
      await Api.sendAlbumRef([photoId], url);
      await this.loadMessages();
      promptAction.showToast({ message: '已发到聊天', duration: 1500 });
    } catch (e) {
      this.chatErr = `分享失败：${(e as Error).message}`;
      promptAction.showToast({ message: this.chatErr, duration: 2500 });
    } finally {
      this.sending = false;
    }
  }

  /** 发图片：压缩后的 data URI 先上传拿地址，再发一条 kind=image 的消息 */
  /** 收藏表情：落到沙箱，表情面板里会多一个 */
  private async saveSticker(dataUri: string): Promise<void> {
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      let name: string = '';
      if (dataUri.startsWith('data:')) {
        name = await StickerStore.save(ctx, dataUri);
      } else {
        // 对方发来的表情是服务端地址，先下载再存
        name = await StickerStore.saveFromUrl(ctx, dataUri);
      }
      if (name.length > 0) {
        promptAction.showToast({ message: '已收藏，长按可删除', duration: 1800 });
      } else {
        promptAction.showToast({ message: '收藏失败', duration: 1800 });
      }
    } catch (e) {
      promptAction.showToast({ message: `收藏失败：${(e as Error).message}`, duration: 2000 });
    }
  }

  /** 发表情包：同样先上传拿地址，再发 kind=sticker */
  private async sendSticker(dataUri: string): Promise<void> {
    this.sending = true;
    try {
      const up = await Api.uploadFile(dataUri);
      await Api.sendMessage(up.url, 'sticker');
      await this.loadMessages();
    } catch (e) {
      const msg: string = (e as Error).message;
      this.chatErr = `表情发送失败：${msg}`;
      promptAction.showToast({ message: this.chatErr, duration: 2500 });
    } finally {
      this.sending = false;
    }
  }

  private async sendImage(dataUri: string): Promise<void> {
    this.sending = true;
    try {
      const up = await Api.uploadFile(dataUri);
      hilog.info(0x0000, 'TodayLink', 'image uploaded %{public}s (%{public}s B)',
        up.url, `${up.bytes}`);
      await Api.sendMessage(up.url, 'image');
      await this.loadMessages();
    } catch (e) {
      const msg: string = (e as Error).message;
      hilog.error(0x0000, 'TodayLink', 'image send failed: %{public}s', msg);
      this.chatErr = `图片发送失败：${msg}`;
      promptAction.showToast({ message: this.chatErr, duration: 2500 });
    } finally {
      this.sending = false;
    }
  }

  /**
   * 发语音：录音文件 → data URI → 上传拿地址 → 发 kind=voice。
   * body 只放地址：对方客户端（安卓端）发来的语音也是纯路径，
   * 这里带任何后缀都会让对方拼出的 URL 失效。时长在本机按地址记住。
   * 返回服务端给的相对地址，供调用方记录时长。
   */
  private async sendVoice(dataUri: string, ms: number): Promise<string> {
    this.sending = true;
    try {
      const up = await Api.uploadFile(dataUri);
      hilog.info(0x0000, 'TodayLink', 'voice uploaded %{public}s (%{public}s B, %{public}s ms)',
        up.url, `${up.bytes}`, `${ms}`);
      await Api.sendMessage(up.url, 'voice');
      await this.loadMessages();
      return up.url;
    } catch (e) {
      const msg: string = (e as Error).message;
      hilog.error(0x0000, 'TodayLink', 'voice send failed: %{public}s', msg);
      this.chatErr = `语音发送失败：${msg}`;
      promptAction.showToast({ message: this.chatErr, duration: 2500 });
      return '';
    } finally {
      this.sending = false;
    }
  }

  private syncTrack(): void {
    this.fixSource = trackController.sourceSummary();
    this.tracking = trackController.running;
    this.shareOn = this.tracking;
    this.bgRunning = trackController.bgRunning;
    this.stepsReady = trackController.stepsReady();
    this.arrivals = trackController.arrivals;
    this.departures = trackController.departures;
    this.collected = trackController.collected;
    this.uploaded = trackController.uploadedCount();
    this.pending = trackController.pendingCount();
    const p = trackController.lastPoint;
    if (p === undefined) {
      this.accText = '-';
      this.agoText = '-';
    } else {
      this.accText = `${p.accuracy.toFixed(1)} m`;
      const sec: number = Math.max(0, Math.floor((Date.now() - p.ts) / 1000));
      this.agoText = sec < 60 ? `${sec}s 前` : `${Math.floor(sec / 60)}m${sec % 60}s 前`;
      // 共享在跑的时候，采集点比「进页面时那一次单点定位」更新，
      // 之前 myLat/myLon 只在 onPageShow 刷一次，人走了图钉还杵在原地。
      // 只接受 100 米内的点，避免网络点把图钉甩到隔壁街区。
      if (this.tracking && p.ts > this.myFixTs && p.accuracy > 0 && p.accuracy <= ACC_ADOPT_MAX) {
        this.myLat = p.lat;
        this.myLon = p.lon;
        this.myFixTs = p.ts;
        this.myFixAcc = p.accuracy;
      }
    }
  }

  private async readBack(): Promise<void> {
    const u = Session.getUser();
    if (u === undefined) {
      this.serverLatest = '未登录';
      return;
    }
    // 「从服务端读回」也要把今天的点数对账一次，否则只读了最新位置
    this.syncCountersFromServer();
    this.serverLatest = '读取中…';
    try {
      const r = await Api.latest(u.id);
      if (r.ok && r.point !== null) {
        const p = r.point;
        const ago: number = Math.floor((Date.now() - p.ts) / 1000);
        this.serverLatest = `服务端最近一点：${p.lat.toFixed(5)}, ${p.lon.toFixed(5)} · 精度 ${p.accuracy.toFixed(1)}m · ${ago}s 前`;
      } else {
        this.serverLatest = '服务端还没有点位';
      }
    } catch (e) {
      this.serverLatest = `读取失败：${(e as Error).message}`;
    }
  }

  private async loadPartner(): Promise<void> {
    try {
      const ps = await Api.pairs();
      if (ps.length === 0) {
        this.partnerId = '';
        this.pairHint = '还没有配对，去「我的 → 配对与授权」里绑定';
        return;
      }
      const p = ps[0];
      this.partnerId = p.partner.id;
      this.partnerName = p.partner.name.length > 0 ? p.partner.name : p.partner.account;
      this.pairHint = '';
      await this.loadPartnerData();
    } catch (e) {
      this.pairHint = `读取配对失败：${(e as Error).message}`;
    }
  }

  /** 我这一侧：当前位置、地址、与对方的直线距离、今日行程/停留数 */
  private async loadMySide(partnerLat: number, partnerLon: number): Promise<void> {
    const me: User | undefined = Session.getUser();
    if (me === undefined) {
      return;
    }
    try {
      const l: LatestResp = await Api.latest(me.id);
      if (l.point !== null) {
        const p: Point = l.point;
        // 服务端 latest 只是「最后一次上传的采集点」。静止降频时它可能是
        // 5~10 分钟甚至 1 小时前的点，而这里原来是无条件覆盖 myLat/myLon，
        // 会把 refreshMyFix() 刚拿到的卫星点顶回去 —— 表现就是「明明有 GNSS，
        // 图钉还是偏在老位置」。只有本地还没有点、或服务端点确实更新且精度
        // 可接受时才采用，否则保留手上的实时点。
        const newer: boolean = this.myFixTs <= 0 || p.ts > this.myFixTs;
        const accOk: boolean = p.accuracy > 0 && p.accuracy <= ACC_ADOPT_MAX;
        const adopted: boolean = this.myLat === 0 || (newer && accOk);
        if (adopted) {
          this.myLat = p.lat;
          this.myLon = p.lon;
          this.myFixTs = p.ts;
          this.myFixAcc = p.accuracy;
          this.myPos = `${p.lat.toFixed(5)}, ${p.lon.toFixed(5)}`;
          this.myMeta = `精度 ${p.accuracy.toFixed(0)} 米 · ${this.timeOf(p.ts)}`;
          this.saveLastPos();
        }
        if (this.myLat !== 0 && this.myLon !== 0) {
          this.myAddr = await AddressResolver.resolve(this.myLat, this.myLon);
        }
        // 距离必须用「地图上正在画的坐标」算：之前用刚读回的服务端旧点，
        // 会出现地图画一个位置、下面那行距离又是另一个位置算出来的
        if (this.myLat !== 0 && partnerLat !== 0 && partnerLon !== 0) {
          const d: number = GeoUtils.distanceMeters(this.myLat, this.myLon, partnerLat, partnerLon);
          this.distanceText = d >= 1000 ? `${(d / 1000).toFixed(1)} km` : `${Math.round(d)} m`;
        }
      } else {
        this.myPos = '还没有上报位置';
        this.distanceText = '';
      }
    } catch (e) {
      this.distanceText = '';
    }

    try {
      const d0 = new Date();
      d0.setHours(0, 0, 0, 0);
      const r: TripsResp = await Api.trips(me.id, d0.getTime(), Date.now());
      this.myTrips = r.trips.length;
      this.myStays = r.stays.length;
    } catch (e) {
      // 忽略
    }
  }


  /** 读上次位置快照，先让地图有地方可画 */
  private async loadLastPos(): Promise<void> {
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const snap: PosSnapshot | undefined = await LastPos.load(ctx);
      if (snap === undefined) {
        return;
      }
      if (this.myLat === 0 && snap.myLat !== 0) {
        this.myLat = snap.myLat;
        this.myLon = snap.myLon;
      }
      if (this.partnerLat === 0 && snap.partnerLat !== 0) {
        this.partnerLat = snap.partnerLat;
        this.partnerLon = snap.partnerLon;
      }
    } catch (e) {
      // 忽略
    }
  }

  /** 把当前位置写进快照（下次冷启动用） */
  private async saveLastPos(): Promise<void> {
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const snap: PosSnapshot = new PosSnapshot();
      snap.myLat = this.myLat;
      snap.myLon = this.myLon;
      snap.partnerLat = this.partnerLat;
      snap.partnerLon = this.partnerLon;
      snap.ts = Date.now();
      await LastPos.save(ctx, snap);
    } catch (e) {
      // 忽略
    }
  }

  /**
   * 「我」的位置新鲜度看门狗（前台首页每 30 秒检查一次）。
   *
   * 为什么要单独做：采集间隔是可变的（移动 10~30 秒，静止降频到 300~3600 秒），
   * 而界面每 60 秒就会从服务端读一次「最后一次上传的点」。只要采集被降过频，
   * 读回来的就是几分钟前的坐标 —— 有 GNSS 也一样偏，因为偏的是时间不是精度。
   *
   * 处理顺序：
   * 1. 手上的点还新鲜（<60 秒）→ 什么都不做
   * 2. 采集在跑且最近一个采集点够新 → 直接复用（它来自同一个系统定位，
   *    不额外唤醒 GNSS，省电）
   * 3. 否则补一次单点高精度定位
   */
  private ensureMyFixFresh(): void {
    const age: number = this.myFixTs > 0 ? Date.now() - this.myFixTs : Number.MAX_SAFE_INTEGER;
    if (age < 60_000) {
      return;
    }
    // 失败退避：定位失败时 myFixTs 不会更新，不加这个会每 30 秒重来一次，
    // 每次都白唤醒 6~18 秒的 GNSS，续航会明显变差
    if (Date.now() - this.myFixTryTs < 45_000) {
      return;
    }
    const lp: TrackPoint | undefined = trackController.lastPoint;
    if (this.tracking && lp !== undefined && Date.now() - lp.ts < 60_000) {
      if (lp.ts > this.myFixTs && lp.accuracy > 0 && lp.accuracy <= ACC_ADOPT_MAX) {
        this.myLat = lp.lat;
        this.myLon = lp.lon;
        this.myFixTs = lp.ts;
        this.myFixAcc = lp.accuracy;
        if (this.partnerLat !== 0 && this.partnerLon !== 0) {
          const d: number = GeoUtils.distanceMeters(lp.lat, lp.lon, this.partnerLat, this.partnerLon);
          this.distanceText = d >= 1000 ? `${(d / 1000).toFixed(1)} km` : `${Math.round(d)} m`;
        }
        return;
      }
      // 采集点够新但精度不够（降频后常见的是网络点）：继续往下走，
      // 用单点高精度定位兜底，别把一个 100 米以上的点当当前位置
    }
    this.refreshMyFix();
  }

  /**
   * 用系统定位刷新「我」的图钉。
   *
   * 之前的坑：myLat/myLon 只从服务端 latest 读，一旦没在共享，就是几分钟甚至几小时前的点，
   * 人已经走到别处，图钉还停在老地方 —— 看起来就像“定位偏得离谱”。
   * 这里直接向系统要高精度的一次定位，页面显示和最上面那条「双方距离」都跟着实时变。
   */
  private async refreshMyFix(): Promise<void> {
    if (this.myFixBusy) {
      return;
    }
    this.myFixBusy = true;
    this.myFixTryTs = Date.now();
    try {
      // 精度不到 50 米会自动再要一次（第一次请求顺手把 GNSS 唤醒）
      const p = await LocationTracker.onceBest(50, 12000, ACC_ADOPT_MAX);
      if (p === undefined || p.accuracy <= 0) {
        return;
      }
      // 精度守卫：新点明显差于手上的好点、且好点还很新时就别覆盖，
      // 否则一次 300 米的网络点能把 10 米的卫星点顶掉，图钉直接跳到隔壁街区
      const fresh: boolean = this.myLat !== 0 && Date.now() - this.myFixTs < 90_000;
      const worse: boolean = fresh && p.accuracy > 80 && p.accuracy > this.myFixAcc * 2;
      // 差精度直接丢弃：不动坐标，也不动显示的精度（否则会出现
      // 「图钉在原地，精度却写着 120 m」这种自相矛盾的界面）
      if (worse || p.accuracy > ACC_ADOPT_MAX) {
        hilog.info(0x0000, 'TodayLink',
          `[myFix] rejected acc=${p.accuracy.toFixed(0)}m (kept ${this.myFixAcc.toFixed(0)}m)`);
        return;
      }
      this.myLat = p.lat;
      this.myLon = p.lon;
      // 统一用「这个坐标的定位时刻」而不是「刷新时刻」：
      // syncTrack / loadMySide 里拿到的都是点的 ts，两处语义不一致会让
      // 「谁更新」的比较全部错位（系统定位的 timeStamp 可能比 now 早几秒）
      this.myFixTs = p.ts > 0 ? p.ts : Date.now();
      this.myFixAcc = p.accuracy;
      this.accText = `${p.accuracy.toFixed(1)} m`;
      const place: string = await AddressResolver.resolve(p.lat, p.lon);
      if (place.length > 0) {
        this.myAddr = place;
      }
      if (this.partnerLat !== 0 && this.partnerLon !== 0) {
        const d: number = GeoUtils.distanceMeters(p.lat, p.lon, this.partnerLat, this.partnerLon);
        this.distanceText = d >= 1000 ? `${(d / 1000).toFixed(1)} km` : `${Math.round(d)} m`;
      }
      this.myPos = `${p.lat.toFixed(5)}, ${p.lon.toFixed(5)}`;
      this.saveLastPos();
    } finally {
      this.myFixBusy = false;
    }
  }
  /** 每秒重算「N 分钟前」；定位停更但设备仍在线时给出提示 */
  /**
   * 应用一个对方定位点（WS 推送 / REST 拉取共用）。
   * 只接受比当前更新的点，避免慢请求把新点盖回旧点。
   */
  private applyPartnerPoint(pt: Point): void {
    if (pt === undefined || pt.lat === 0 || pt.lon === 0) {
      return;
    }
    if (this.partnerTs > 0 && pt.ts <= this.partnerTs) {
      return;
    }
    this.partnerLat = pt.lat;
    this.partnerLon = pt.lon;
    this.partnerTs = pt.ts;
    this.partnerAcc = pt.accuracy;
    this.partnerSpeed = pt.speed;
    this.partnerPos = `${pt.lat.toFixed(5)}, ${pt.lon.toFixed(5)}`;
    this.refreshPartnerMeta();
    // 地址解析走网络，节流一下：同一坐标 2 分钟内只查一次
    const key: string = `${pt.lat.toFixed(4)},${pt.lon.toFixed(4)}`;
    if (key !== this.lastAddrKey) {
      this.lastAddrKey = key;
      AddressResolver.resolve(pt.lat, pt.lon).then((a: string): void => {
        if (a.length > 0) {
          this.partnerAddr = a;
        }
      });
    }
  }

  /** 制式归一：安卓那边会传「5G NR」「LTE」，统一成 5G/4G */
  private techLabel(raw: string): string {
    const v: string = raw.toUpperCase();
    if (v === '5A') {
      return '5A';
    }
    if (v.indexOf('NR') >= 0 || v === '5G') {
      return '5G';
    }
    if (v.indexOf('LTE') >= 0 || v === '4G') {
      return '4G';
    }
    if (v.indexOf('HSPA') >= 0 || v.indexOf('WCDMA') >= 0 || v.indexOf('TD-SCDMA') >= 0 || v === '3G') {
      return '3G';
    }
    if (v.indexOf('GSM') >= 0 || v === '2G') {
      return '2G';
    }
    return raw;
  }

  /** 网络格文案：优先「中国移动 5G」，退回 NetText */
  private cellLabel(s: DeviceStatusInfo): string {
    const op: string = s.cellularOperator !== undefined ? s.cellularOperator : '';
    const raw: string = s.cellularNetworkType !== undefined ? s.cellularNetworkType : '';
    const tech: string = raw.length > 0 ? this.techLabel(raw) : '';
    if (s.cellularActive === true && op.length > 0) {
      return tech.length > 0 ? `${op} ${tech}` : op;
    }
    return NetText.of(s.network);
  }

  /** 网络格副标题：正在使用哪张卡（拿不到卡号就留空） */
  private simLabel(slot: number): string {
    if (slot < 0) {
      return '';
    }
    return `卡 ${slot + 1}`;
  }


  private refreshPartnerMeta(): void {
    if (this.partnerTs <= 0) {
      return;
    }
    const sec: number = Math.floor((Date.now() - this.partnerTs) / 1000);
    const ago: string = sec < 60 ? `${sec}s 前` : `${Math.floor(sec / 60)} 分钟前`;
    let base: string = `精度 ${this.partnerAcc.toFixed(1)}m · 速度 ${this.partnerSpeed.toFixed(1)}m/s · ${ago}`;
    // 设备状态是新的、定位却是旧的 → 多半是对方关了位置共享或不是主设备
    if (this.partnerDevTs > 0 && sec > 15 * 60 && Date.now() - this.partnerDevTs < 5 * 60_000) {
      base += '（设备在线，但位置共享已关闭）';
    }
    this.partnerMeta = base;
  }

  /** 查配对授权状态：四项任一为 true 即视为「已授权」 */
  /** 把某台共享设备升为主设备（本机降为共享），仅主设备可用 */
  private async switchPrimaryTo(sessionId: string): Promise<void> {
    if (this.deviceRole !== 'owner') {
      promptAction.showToast({ message: '只有主设备能切换', duration: 2000 });
      return;
    }
    try {
      const list = await Api.switchPrimary(sessionId);
      this.devList = list;
      for (const s of list) {
        if (s.deviceId === this.thisDeviceId) {
          this.deviceRole = s.role;
        }
      }
      // 本机降为共享设备：不能再采集，直接把共享关掉
      if (this.deviceRole !== 'owner' && this.tracking) {
        await trackController.stop();
        this.shareOn = false;
        this.tracking = false;
      }
      promptAction.showToast({
        message: this.deviceRole === 'owner' ? '已切换' : '已把主设备交给对方，本机转为共享设备',
        duration: 2500
      });
      hilog.info(0x0000, 'TodayLink', 'primary switched, this role=%{public}s', this.deviceRole);
    } catch (e) {
      promptAction.showToast({ message: (e as Error).message, duration: 2500 });
    }
  }

  private async loadPairState(): Promise<void> {
    try {
      const list = await Api.pairs();
      let mine: number = 0;
      let partner: number = 0;
      for (const p of list) {
        const a = p.myConsent;
        const b = p.partnerConsent;
        mine = Math.max(mine,
          (a.location ? 1 : 0) + (a.device ? 1 : 0) + (a.usage ? 1 : 0) + (a.calls ? 1 : 0));
        partner = Math.max(partner,
          (b.location ? 1 : 0) + (b.device ? 1 : 0) + (b.usage ? 1 : 0) + (b.calls ? 1 : 0));
      }

      let st: string = 'none';
      let txt: string = '未授权';
      if (mine === 0 && partner === 0) {
        st = 'none';
        txt = '未授权';
      } else if (mine === 0) {
        st = 'partnerOnly';
        txt = '仅对方共享给我';
      } else if (partner === 0) {
        st = mine === 4 ? 'mineOnly' : 'partial';
        txt = mine === 4 ? '仅我共享给对方' : `部分授权 ${mine}/4 · 仅我共享给对方`;
      } else if (mine === 4) {
        st = 'ok';
        txt = '已授权';
      } else {
        st = 'partial';
        txt = `部分授权 ${mine}/4`;
      }
      this.pairMine = mine;
      this.pairPartner = partner;
      this.pairState = st;
      this.pairStateText = txt;
      this.pairOk = (st === 'ok');
      hilog.info(0x0000, 'TodayLink', 'pair state: pairs=%{public}s mine=%{public}s partner=%{public}s state=%{public}s',
        `${list.length}`, `${mine}`, `${partner}`, st);
    } catch (e) {
      // 忽略：拿不到就保持原值
    }
  }

  private async loadPartnerData(): Promise<void> {
    if (this.partnerId.length === 0) {
      return;
    }
    try {
      const l = await Api.latest(this.partnerId);
      if (l.ok && l.point !== null) {
        const pt = l.point;
        this.applyPartnerPoint(pt);
        await this.loadMySide(pt.lat, pt.lon);
      } else {
        this.partnerPos = '对方还没有上报位置';
        this.partnerMeta = '';
      }
    } catch (e) {
      this.partnerPos = '读取对方位置失败';
      this.partnerMeta = (e as Error).message;
    }

    try {
      const d = await Api.deviceStatus(this.partnerId);
      let s: DeviceStatusInfo | null = null;
      if (d.devices.length > 0) {
        s = d.devices[0];
      } else {
        s = d.status;
      }
      if (s !== null) {
        this.deviceMeta = `电量 ${s.battery}% · ${NetText.of(s.network)} · ${s.model}`;
        this.devBattery = `${s.battery}%`;
        this.devCharging = s.charging ? '充电中' : '未充电';
        // 有蜂窝详情就用「运营商 + 制式 + 信号」，拿不到再退回 network 字段
        this.devNetwork = this.cellLabel(s);
        this.devSignal = this.simLabel(s.cellularSimSlot ?? -1);
        this.devModel = `${s.brand} ${s.model}`;
        this.partnerDevTs = s.ts;
        this.repUpdated = this.relTime(s.ts);
        if (s.storageFreeBytes > 0) {
          // 10^9 口径，和手机标注一致；这里是「剩余可用」
          this.devStorage = `${(s.storageFreeBytes / 1000000000).toFixed(0)} GB`;
        } else {
          this.devStorage = '未知';
        }
      } else {
        this.deviceMeta = '对方暂无设备状态';
      }
    } catch (e) {
      this.deviceMeta = '设备状态读取失败';
    }

    trackController.setPeerName(this.partnerName);
    await this.loadTimeline();
  }

  /**
   * 刷新对方「所有」数据，首页两个入口共用这一套：
   * - 地图浮层的「更新于 xx」
   * - 下方的「刷新对方状态」
   *
   * loadPartnerData 内部已经把三件事串起来：最新定位（地图图钉）+ 对方设备状态 + 我的侧距离/时间线，
   * 所以设备与地图天然是同一批数据、同时落地。
   * 唯一要额外做的是清 trips 缓存：时间线/路线走 30 秒缓存，不清就还是旧数据。
   */
  private async refreshPeerAll(): Promise<void> {
    // 连点保护：两个入口共用一个闸门，避免同一时刻发好几轮请求
    if (this.peerBusy) {
      return;
    }
    this.peerBusy = true;
    try {
      Api.invalidateTrips();
      await this.loadPartnerData();
      await this.refreshPending();
      // 一条日志看清「这次刷新到底刷到了什么」：定位/设备/我 三个时间戳必须同批更新
      hilog.info(0x0000, 'TodayLink', 'refreshPeer %{public}s',
        `partnerTs=${this.partnerTs} devTs=${this.partnerDevTs} myTs=${this.myFixTs}`);
    } finally {
      this.peerBusy = false;
    }
  }

  /** 一键刷新：我的实时位置 + 对方全部数据（同 refreshPeerAll） */
  private async refreshAll(): Promise<void> {
    if (this.refreshing) {
      return;
    }
    this.refreshing = true;
    try {
      // 手动刷新要拿最新的，别用缓存
      await this.refreshMyFix();
      await this.refreshPeerAll();
    } catch (e) {
      this.chatErr = '';
    } finally {
      this.refreshing = false;
    }
  }

  /** 「看对方 / 看我」的颜色：对方绿、我蓝，全程一致 */
  private whoColor(): string {
    return this.timelineWho === 'me' ? T.primary : T.success;
  }

  private async loadTimeline(): Promise<void> {
    const me: User | undefined = Session.getUser();
    const uid: string = this.timelineWho === 'me'
      ? (me === undefined ? '' : me.id)
      : this.partnerId;
    if (uid.length === 0) {
      return;
    }
    const dayStart: number = this.selDayStart > 0 ? this.selDayStart : this.todayStart();
    const dayEnd: number = dayStart + DAY_MS;
    try {
      const r: TripsResp = await Api.trips(uid, dayStart, dayEnd);
      const rows: TimelineRow[] = [];
      let moveM: number = 0;
      let stayMs: number = 0;
      for (const t of r.trips) {
        moveM += t.distanceM;
        const row: TimelineRow = {
          ts: t.startTs,
          text: `${this.timeOf(t.startTs)}–${this.timeOf(t.endTs)} ${this.modeText(t.mode)} ` +
            `${(t.distanceM / 1000).toFixed(1)} km · ${Math.max(1, Math.round(t.durationMs / 60000))} 分钟`
        };
        rows.push(row);
      }
      for (const s of r.stays) {
        stayMs += Math.max(0, s.departureTs - s.arrivalTs);
        const dur: number = Math.max(1, Math.round((s.departureTs - s.arrivalTs) / 60000));
        // 有地址就用地址，没有就解析一次；都拿不到才退回经纬度
        let addr: string = s.address;
        if (addr.length === 0) {
          addr = await AddressResolver.resolve(s.lat, s.lon);
        }
        const place: string = addr.length > 0 ? addr : `${s.lat.toFixed(4)}, ${s.lon.toFixed(4)}`;
        const row: TimelineRow = {
          ts: s.arrivalTs,
          text: `${this.timeOf(s.arrivalTs)}–${this.timeOf(s.departureTs)} 停留 ${dur} 分钟 · ${place}`
        };
        rows.push(row);
      }
      // 行程和停留混排成一条时间流
      rows.sort((a: TimelineRow, b: TimelineRow): number => a.ts - b.ts);
      const lines: string[] = [];
      for (const row of rows) {
        lines.push(row.text);
      }
      this.timeline = lines;
      this.timelineEmpty = lines.length === 0;
      this.tripCount = r.trips.length;
      this.stayCount = r.stays.length;
      this.stayDurText = this.durText(stayMs);
      this.moveText = moveM >= 1000 ? `${(moveM / 1000).toFixed(1)} km` : `${Math.round(moveM)} m`;
    } catch (e) {
      this.timeline = [`时间线读取失败：${(e as Error).message}`];
      this.timelineEmpty = false;
    }
  }

  private todayStart(): number {
    const d = new Date();
    d.setHours(0, 0, 0, 0);
    return d.getTime();
  }

  /** 毫秒 → 「2小时31分」 */
  private durText(ms: number): string {
    const mins: number = Math.round(ms / 60000);
    if (mins < 60) {
      return `${mins} 分钟`;
    }
    return `${Math.floor(mins / 60)} 小时 ${mins % 60} 分`;
  }

  /** 最近 7 天的起始时间（今天在最后） */
  /** 服务端存的是简写（cellular/wifi），显示时翻译；已经是详细描述就原样 */


  private modeText(mode: string): string {    if (mode === 'walking') {
      return '步行';
    }
    if (mode === 'cycling') {
      return '骑行';
    }
    if (mode === 'driving') {
      return '驾车';
    }
    return mode;
  }

  onPageShow(): void {
    this.refreshMyFix();
    // 从别的页面/后台回来时窗口设置可能被重置，重新拉一次沉浸式和状态栏颜色
    this.syncNavBarColor();
    // 从全屏地图/设置等页面返回：立刻对齐对方数据
    if (this.tab === 0) {
      this.loadPartnerData();
    }
    // 从照片库详情页返回：照片可能被增删/确认删除，让 AlbumTab 重拉
    // （详情现在是本页浮层，收起时自己会 +1，这里只处理从全屏看图等页面回来的情况）
    if (this.tab === 2 && this.openPhotoId.length === 0) {
      this.albumTick++;
    }
    // 从「配对与授权」页返回时，状态可能刚被改过
    this.loadPairState();
    // 从设置页返回时重新读取档位
    this.loadPreset();
    this.loadLock();
    NavStyle.load(getContext(this) as common.UIAbilityContext).then((v: number): void => {
      this.navStyle = v;
    });
    NavStyle.loadMaterial(getContext(this) as common.UIAbilityContext).then((on: boolean): void => {
      this.navMaterial = on;
    });
    this.checkPerms();
    // 回到前台：后台期间 WS 会被系统断开，这里强制重建并补齐数据
    this.reconnectRealtime();
    this.refreshPending();
    this.loadUnread();
    this.loadDeviceRole();
    this.loadPairState();
    if (this.tab === 1) {
      this.loadMessages();
    }
  }

  /**
   * 打开照片详情。state 变更必须包在 animateTo 里，
   * geometryTransition 才会把缩略图和大图接起来，做出「从图片处放大」的一镜到底。
   */
  private openAlbumPhoto(id: string, url: string, hero: string): void {
    this.openPhotoUrl = url;
    this.openPhotoHero = hero.length > 0 ? hero : 'album_hero_' + id;
    this.getUIContext().animateTo({ duration: 360, curve: Curve.Friction }, (): void => {
      this.openPhotoId = id;
    });
  }

  /** 收起详情：同一套动画反着跑，大图缩回它原来那一格；落地后再刷新网格 */
  private closeAlbumPhoto(): void {
    this.getUIContext().animateTo({
      duration: 320,
      curve: Curve.Friction,
      onFinish: (): void => {
        this.openPhotoUrl = '';
        // 等缩回去了再重拉：提前重拉会把网格重建，缩回的落点会跳
        this.albumTick++;
      }
    }, (): void => {
      this.openPhotoId = '';
    });
  }

  /** 点聊天图片：缩略图那一格 → 全屏，共享元素接上，体感是从聊天里「起飞」 */
  private openChatPhoto(id: string, url: string): void {
    if (id.length === 0 || url.length === 0) {
      return;
    }
    this.viewerSrc = url;
    this.viewerClosing = false;
    this.getUIContext().animateTo({ duration: 320, curve: Curve.Friction }, (): void => {
      this.viewerId = id;
    });
  }

  /** 收起全屏图：缩回原来那条气泡，落在原位后再清地址 */
  private closeChatPhoto(): void {
    this.getUIContext().animateTo({
      duration: 280,
      curve: Curve.Friction,
      onFinish: (): void => {
        this.viewerSrc = '';
        this.viewerClosing = false;
      }
    }, (): void => {
      this.viewerClosing = true;
      this.viewerId = '';
    });
  }

  /** 详情浮层开着时，系统返回键先收浮层，而不是退出应用 */
  onBackPress(): boolean {
    if (this.viewerId.length > 0) {
      this.closeChatPhoto();
      return true;
    }
    if (this.openPhotoId.length > 0) {
      this.closeAlbumPhoto();
      return true;
    }
    return false;
  }

  /** 回到前台时按需重建实时通道（已经连着就别动，避免反复建连） */
  private reconnectRealtime(): void {
    if (this.wsState === 'ready' || this.wsState === 'open' || this.wsState === 'connecting') {
      return;
    }
    if (this.rtOn) {
      this.rt.close();
      this.rtOn = false;
    }
    this.startRealtime();
  }

  /** 权限缺失时在首页顶部提示，藏起来的话用户只会觉得「定位不准」 */
  private async checkPerms(): Promise<void> {
    const loc: boolean = await Permissions.check('ohos.permission.LOCATION');
    const bg: boolean = await Permissions.check('ohos.permission.LOCATION_IN_BACKGROUND');
    const motion: boolean = await Permissions.check('ohos.permission.ACTIVITY_MOTION');
    const miss: string[] = [];
    if (!loc) {
      miss.push('定位');
    }
    if (!bg) {
      miss.push('后台定位');
    }
    if (!motion) {
      miss.push('计步');
    }
    this.permMissing = miss.length > 0;
    this.permText = miss.join(' / ');

    // 启动瞬间查权限可能全判为未授权（权限管理器还没就绪），复核一次再下结论
    if (this.permMissing && !this.permRecheck) {
      this.permRecheck = true;
      setTimeout((): void => {
        this.checkPerms();
      }, 1500);
    }
  }

  /** 首次登录后引导一次权限申请 */
  private async maybeGuide(): Promise<void> {
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const store = await preferences.getPreferences(ctx, 'todaylink');
      const shown = await store.get('guideShown', false) as boolean;
      if (!shown) {
        await store.put('guideShown', true);
        await store.flush();
        // 启动瞬间权限管理器可能还没就绪，查出来会全是「未授权」，稍等再跳
        setTimeout((): void => {
          router.pushUrl({ url: 'pages/PermissionsPage' });
        }, 1500);
      }
    } catch (e) {
      // 忽略
    }
  }

  /** 读取「锁定采样间隔」设置 */
  private async loadLock(): Promise<void> {
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      this.lockOn = await TrackSettings.loadLock(ctx);
      await trackController.setLock(this.lockOn);
    } catch (e) {
      // 忽略
    }
  }

  /** 切换锁定 */
  private async onLockChange(on: boolean): Promise<void> {
    this.lockOn = on;
    const ctx = getContext(this) as common.UIAbilityContext;
    await TrackSettings.saveLock(ctx, on);
    await trackController.setLock(on);
    promptAction.showToast({
      message: on ? '已锁定采样间隔，不再自动调节' : '已恢复自动调节',
      duration: 1800
    });
  }

  private async loadPreset(): Promise<void> {
    const ctx = getContext(this) as common.UIAbilityContext;
    this.preset = await TrackSettings.load(ctx);
  }

  /**
   * 采集统计定时落库。
   * 之前只在「停止共享 / 退出登录」时写盘，所以清后台直接把这一天的增量丢了，
   * 下次启动读回来还是老数字（用户看到的一直是 52）。
   */
  private maybePersistCounters(): void {
    if (!trackController.running) {
      return;
    }
    const now: number = Date.now();
    if (this.collected === this.lastPersistCount) {
      return;
    }
    if (now - this.lastPersistAt < 15_000) {
      return;
    }
    this.lastPersistCount = this.collected;
    this.lastPersistAt = now;
    const ctx = getContext(this) as common.UIAbilityContext;
    trackController.persistCounters(ctx);
  }

  private async restoreCounters(): Promise<void> {
    const ctx = getContext(this) as common.UIAbilityContext;
    await trackController.restoreCounters(ctx);
    this.syncTrack();
  }

  /** 开关变化：先接管视觉状态，启动失败再拨回去 */
  private async onShareSwitch(on: boolean): Promise<void> {
    if (this.starting) {
      return;
    }
    this.shareOn = on;
    this.starting = true;
    try {
      if (!on) {
        await this.stopShare();
        return;
      }
      const ok: boolean = await this.startShare();
      if (!ok) {
        this.shareOn = false;
      }
    } finally {
      this.starting = false;
      this.syncTrack();
    }
  }

  /** 开启精确采集：切到 5 秒一次；3 分钟内位移不到 30 米就自动关 */
  private async enablePrecise(): Promise<void> {
    hilog.info(0x0000, 'TodayLink', 'enablePrecise enter on=%{public}s running=%{public}s',
      `${this.preciseOn}`, `${trackController.running}`);
    if (this.preciseOn) {
      return;
    }
    if (!trackController.running) {
      const ok: boolean = await this.startShare();
      if (!ok) {
        promptAction.showToast({ message: '先开启共享才能精确采集', duration: 2000 });
        return;
      }
      this.shareOn = true;
    }
    const ok2: boolean = await trackController.setPrecise(true);
    if (!ok2) {
      promptAction.showToast({ message: '切换采样间隔失败', duration: 2000 });
      return;
    }
    const lp = trackController.lastPoint;
    this.preciseAnchorLat = lp === undefined ? this.myLat : lp.lat;
    this.preciseAnchorLon = lp === undefined ? this.myLon : lp.lon;
    this.preciseLeft = 180;
    this.preciseOn = true;
    hilog.info(0x0000, 'TodayLink', 'precise ON, interval=5s');
    this.startPreciseTimer();
    this.syncTrack();
  }

  /** 关闭精确采集，恢复档位对应的间隔 */
  private async disablePrecise(quiet: boolean = false): Promise<void> {
    if (this.preciseTimer >= 0) {
      clearInterval(this.preciseTimer);
      this.preciseTimer = -1;
    }
    if (!this.preciseOn) {
      return;
    }
    this.preciseOn = false;
    this.preciseLeft = 180;
    await trackController.setPrecise(false);
    if (!quiet) {
      promptAction.showToast({ message: '已关闭精确采集', duration: 1800 });
    }
    this.syncTrack();
  }

  private startPreciseTimer(): void {
    if (this.preciseTimer >= 0) {
      clearInterval(this.preciseTimer);
    }
    this.preciseTimer = setInterval((): void => {
      if (!this.preciseOn) {
        return;
      }
      this.preciseLeft -= 1;
      // 走远了（>=30m）就重置窗口：精度约 10m，漂移半径 ~20m，30m 已经能排除噪声
      const lp = trackController.lastPoint;
      if (lp !== undefined) {
        const d: number = GeoUtils.distanceMeters(this.preciseAnchorLat, this.preciseAnchorLon, lp.lat, lp.lon);
        // 阈值跟着当前精度走：室内 10m → 30m，户外 5m → 30m（下限 30），
        // 精度很差（50m）时抬到 150m，避免噪声一直重置窗口
        const acc: number = lp.accuracy > 0 ? lp.accuracy : 10;
        const thr: number = Math.max(30, 3 * acc);
        if (d >= thr) {
          this.preciseAnchorLat = lp.lat;
          this.preciseAnchorLon = lp.lon;
          this.preciseLeft = 180;
          return;
        }
      }
      if (this.preciseLeft <= 0) {
        this.disablePrecise(true);
        promptAction.showToast({ message: '三分钟没怎么移动，已自动关闭精确采集', duration: 2500 });
      }
    }, 1000);
  }

  private async startShare(): Promise<boolean> {
    const ctx = getContext(this) as common.UIAbilityContext;

    // 开共享前先确认权限：没有定位权限时开关能拨动、采集却起不来，
    // 会变成「看起来在共享其实没有」，这里直接拦住并引导去开权限。
    await this.checkPerms();
    if (this.permMissing) {
      promptAction.showToast({ message: '定位权限未开启，先开启再共享', duration: 2500 });
      router.pushUrl({ url: 'pages/PermissionsPage' });
      return false;
    }

    this.preset = await TrackSettings.load(ctx);
    const interval: number = TrackSettings.intervalSec(this.preset);
    const ok: boolean = await trackController.start(ctx, interval);
    if (ok) {
      TrackSettings.saveAutoShare(ctx, true);
      await trackController.setLock(this.lockOn);
    }
    hilog.info(0x0000, 'TodayLink', 'startShare ok=%{public}s denied=%{public}s',
      `${ok}`, `${trackController.permissionDenied}`);
    if (!ok) {
      promptAction.showToast({
        message: trackController.permissionDenied ? '定位权限被拒，需到系统设置里开启' : '共享启动失败',
        duration: 2500
      });
    }
    this.syncTrack();
    return ok;
  }

  private async stopShare(): Promise<void> {
    await this.disablePrecise(true);
    await trackController.stop();
    const ctx0 = getContext(this) as common.UIAbilityContext;
    TrackSettings.saveAutoShare(ctx0, false);
    await trackController.persistCounters(ctx0);
    this.syncTrack();
  }

  private tabTitle(): string {
    const names: string[] = ['位置', '聊天', '照片库', '报告', '我的'];
    return names[this.tab];
  }

  /**
   * 杀后台/重启后自动恢复共享。
   * 只在「上次退出时确实在共享」且四项权限都在的情况下静默拉起，
   * 权限不全就什么都不做（避免启动就弹权限框）。
   */
  private async maybeAutoResumeShare(): Promise<void> {
    if (this.autoResumeTried || trackController.running) {
      return;
    }
    this.autoResumeTried = true;
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const want: boolean = await TrackSettings.loadAutoShare(ctx);
      if (!want) {
        return;
      }
      const locOk: boolean = await Permissions.check('ohos.permission.LOCATION');
      const bgOk: boolean = await Permissions.check('ohos.permission.LOCATION_IN_BACKGROUND');
      if (!locOk || !bgOk) {
        // 权限被回收（比如重装），保持关闭并清掉标记，下次用户手动开
        await TrackSettings.saveAutoShare(ctx, false);
        return;
      }
      const ok: boolean = await this.startShare();
      if (ok) {
        this.shareOn = true;
        this.starting = false;
        this.syncTrack();
        hilog.info(0x0000, 'TodayLink', 'auto resume sharing ok');
      }
    } catch (e) {
      // 忽略
    }
  }

  /**
   * 冷启动引导：先恢复到登录态（token 就位），再发依赖鉴权的加载请求。
   * 以前这些请求在 restore() 之前就并发发出，第一次往往没带 token（401 被当成未登录忽略）。
   */
  private async bootstrap(): Promise<void> {
    const ok: boolean = await this.restore();
    if (!ok) {
      return;
    }
    this.registerDeviceOnce();
    this.syncCountersFromServer();
    this.loadAvatars();
    this.loadUnread();
    this.loadDeviceRole();
    this.loadPairState();
  }

  private async restore(): Promise<boolean> {
    try {
      const ok: boolean = await Api.restore();
      if (!ok) {
        router.replaceUrl({ url: 'pages/Login' });
        return false;
      }
      const me = await Api.me();
      if (me.ok) {
        Session.setUser(me.user);
        this.myUserId = me.user.id;
        this.nickname = Session.getDisplayName();
        this.myAccount = me.user.account;
        this.myNick = me.user.name;
      }
      this.loggedIn = true;
      this.netState = '已登录';
      this.netOk = true;
      // 登录后立刻连 WS：设备审批请求要在任何页面都能收到
      this.startRealtime();
      this.refreshPending();
      // 冷启动恢复会话时也刷一次 health：能力位与更新地址只在 health 里有，
      // 缺了它设置页会显示「服务端未读取 / 未下发更新地址」
      Api.health().then((): void => {
        this.checkUpdateQuiet();
      }).catch((): void => {});
      await this.loadPartner();
      this.maybeAutoResumeShare();
      return true;
    } catch (e) {
      this.netState = `本地恢复失败：${(e as Error).message}`;
      this.netOk = false;
      router.replaceUrl({ url: 'pages/Login' });
      return false;
    }
  }

  /**
   * 静默检查一次更新（每次进程只查一次，失败不打扰）。
   * 查到新版本就在首页顶部挂一条横幅——用户不点进设置页也能知道。
   * 点过「稍后」的版本写进 preferences，下次启动不再提；换版本会重新提。
   */
  private async checkUpdateQuiet(): Promise<void> {
    if (UpdateChecker.lastAt > 0) {
      return;
    }
    const info: UpdateInfo = await UpdateChecker.check();
    if (info.ok && info.available) {
      hilog.info(0x0000, 'TodayLink',
        'update available %{public}s -> %{public}s', AppVersion.display(), info.versionName);
      let skip: string = '';
      try {
        const st = await preferences.getPreferences(getContext(this) as common.UIAbilityContext, 'todaylink');
        skip = await st.get('updateSkip', '') as string;
      } catch (e) {
        skip = '';
      }
      // 清单版本名可能自带 v（五段式），统一交给 withV 归一化后再比对
      if (skip !== AppVersion.withV(info.versionName)) {
        this.updVer = info.versionName;
        this.updUrl = info.url;
        this.updShow = true;
      }
    }
  }

  /** 横幅「稍后」：收起，并把版本写盘 */
  private async skipUpdate(): Promise<void> {
    const ver: string = this.updVer;
    this.updShow = false;
    if (ver.length === 0) {
      return;
    }
    try {
      const st = await preferences.getPreferences(getContext(this) as common.UIAbilityContext, 'todaylink');
      await st.put('updateSkip', AppVersion.withV(ver));
      await st.flush();
      hilog.info(0x0000, 'TodayLink', 'update skip saved %{public}s', ver);
    } catch (e) {
      // 记不住只是下次会再提一次，不影响使用
    }
  }

  /** HAP 不能在应用内自装：交给浏览器下载，安装时由系统校验签名 */
  private openUpdate(): void {
    if (this.updUrl.length === 0) {
      promptAction.showToast({ message: '清单里没有下载地址', duration: 2500 });
      return;
    }
    const ctx = getContext(this) as common.UIAbilityContext;
    ctx.startAbility({ action: 'ohos.want.action.viewData', uri: this.updUrl }).catch((e: Error): void => {
      hilog.error(0x0000, 'TodayLink', 'open update url failed: %{public}s', e.message);
    });
  }

  /** 重新登录后校准计数：以服务端今天的点数为准 */  private async syncCountersFromServer(): Promise<void> {
    try {
      // 会话是内存态，冷启动时可能还没恢复 → 优先用落盘的 uid
      let uid: string = '';
      const u = Session.getUser();
      if (u !== undefined && u.id.length > 0) {
        uid = u.id;
      } else {
        try {
          const store = await preferences.getPreferences(getContext(this), 'todaylink');
          uid = await store.get('uid', '') as string;
        } catch (e) {
          uid = '';
        }
      }
      if (uid.length === 0) {
        hilog.info(0x0000, 'TodayLink', 'sync skipped: no uid yet');
        return;
      }
      const d = new Date();
      d.setHours(0, 0, 0, 0);
      hilog.info(0x0000, 'TodayLink', 'sync begin uid=%{public}s',
        uid.length > 6 ? uid.slice(0, 6) : uid);
      const r = await Api.history(uid, d.getTime(), Date.now());
      hilog.info(0x0000, 'TodayLink', 'sync ok ok=%{public}s points=%{public}s',
        `${r.ok}`, `${r.points.length}`);
      trackController.applyServerCount(r.points.length);
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', 'sync failed: %{public}s', (e as Error).message);
    }
  }

  private async doLogout(): Promise<void> {
    if (trackController.running) {
      await trackController.stop();
    }
    trackController.reset();
    this.preciseOn = false;
    if (this.preciseTimer >= 0) {
      clearInterval(this.preciseTimer);
      this.preciseTimer = -1;
    }
    await Api.logout();
    Session.clear();
    promptAction.showToast({ message: '已退出登录', duration: 1500 });
    router.replaceUrl({ url: 'pages/Login' });
  }

  private async checkHealth(): Promise<void> {
    this.netState = '检测中…';
    try {
      const h = await Api.health();
      this.netState = `服务端 v${h.version} · proto ${h.proto}`;
      this.netOk = true;
    } catch (e) {
      this.netState = (e as Error).message;
      this.netOk = false;
    }
  }

  /**
   * 更新横幅：首页内容第一条，进来就能看到。
   * 用系统的 Want 跳浏览器下载，不在应用内自装（HAP 不支持，且签名由系统校验）。
   */
  @Builder
  updateBar() {
    Row({ space: 8 }) {
      Text('↑')
        .fontSize(12)
        .fontColor('#B45309')
      Column({ space: 2 }) {
        Text(`有新版本 ${AppVersion.withV(this.updVer)}`)
          .fontSize(13)
          .fontColor(T.textPrimary)
        Text('当前版本已可继续使用')
          .fontSize(10)
          .fontColor(T.textSecondary)
      }
      .alignItems(HorizontalAlign.Start)
      .layoutWeight(1)

      Text('更新')
        .fontSize(12)
        .fontColor('#FFFFFF')
        .padding({ left: 12, right: 12, top: 6, bottom: 6 })
        .backgroundColor(T.primary)
        .borderRadius(14)
        .onClick((): void => {
          this.openUpdate();
        })
      Text('稍后')
        .fontSize(11)
        .fontColor(T.textSecondary)
        .padding({ left: 6, right: 2, top: 6, bottom: 6 })
        .onClick((): void => {
          this.skipUpdate();
        })
    }
    .width('100%')
    .padding({ left: 12, right: 6, top: 9, bottom: 9 })
    .borderRadius(12)
    .backgroundColor('#FFF8E8')
    .border({ width: 1, color: '#FDE2A8' })
  }

  /**
   * 首页转场：进出二级页时整页轻微后退再回弹，形成「上一页被压下」的层次感。
   * 二级页自己定义推入/淡出，两边各管一段，返回时正好对称。
   */
  pageTransition() {
    PageTransitionEnter({ duration: 280, curve: Curve.FastOutSlowIn })
      .opacity(0.35)
      .scale({ x: 0.975, y: 0.975 })
    PageTransitionExit({ duration: 220, curve: Curve.FastOutSlowIn })
      .opacity(0.35)
      .scale({ x: 0.975, y: 0.975 })
  }

  build() {
    Stack() {
      // ---- 纯灰白底 ----
      // 只留一层纯色：不再铺彩色光斑，卡片和文字才是页面上唯一有颜色的东西。
      // 高度按整屏固定：键盘弹起时页面被 RESIZE 压矮，若用 100% 底色会跟着缩，底部露窗口色。
      Column()
        .width('100%')
        .height(this.screenH > 0 ? this.screenH : '100%')
        .position({ x: 0, y: 0 })
        .backgroundColor(T.bg)
        // 底色必须铺进底部安全区：否则内容区到 912vp 就截止，
        // 手势条那 32vp 露出窗口底色，导航栏下面出现一条横向色缝；
        // 顶部同理：沉浸式布局下状态栏是透明的，铺上去的这层就是它透出来的东西
        .expandSafeArea([SafeAreaType.SYSTEM], [SafeAreaEdge.TOP, SafeAreaEdge.BOTTOM])

      if (this.tab === 1) {
        ChatTab({
          partnerId: this.partnerId,
          partnerName: this.partnerName,
          partnerAvatar: this.partnerAvatar,
          myAvatar: this.myAvatar,
          peerTyping: this.peerTyping,
          wsState: this.wsState,
          chatErr: this.chatErr,
          sending: this.sending,
          messages: this.messages,
          msgDayLabels: this.msgDayLabels,
          topInset: this.safeTop,
          bottomInset: this.safeBottom,
          material: this.navMaterial,
          myId: this.myUserId,
          onSend: async (text: string, quote?: QuoteRef): Promise<boolean> => {
            this.draft = text;
            return await this.sendDraft(quote);
          },
          onSendImage: async (dataUri: string): Promise<void> => {
            await this.sendImage(dataUri);
          },
          onSendSticker: async (dataUri: string): Promise<void> => {
            await this.sendSticker(dataUri);
          },
          onSendVoice: async (dataUri: string, ms: number): Promise<string> => {
            return await this.sendVoice(dataUri, ms);
          },
          onOpenAlbumPhoto: (photoId: string, url: string, heroId: string): void => {
            this.openAlbumPhoto(photoId, url, heroId);
          },
          onOpenImage: (msgId: string, url: string): void => {
            this.openChatPhoto(msgId, url);
          },
          onSaveSticker: (dataUri: string): void => {
            this.saveSticker(dataUri);
          },
          onTyping: (): void => {
            this.notifyTyping();
          },
          onKbChange: (h: number): void => {
            this.kbHeight = h;
          }
        })
      }

      Scroll() {
        Column({ space: 12 }) {
          // 更新提示放在最上面：冷启动查到新版本时，进来第一眼就能看到
          if (this.updShow) {
            this.updateBar()
          }
          if (this.tab === 0 && this.partnerName.length > 0) {
            Row() {
              // 在线状态点 + 副标题（设计稿：绿点 + 灰字）
              Circle({ width: 5, height: 5 })
                .fill(T.success)
                .margin({ right: 5, top: 1 })
              Text(`与 ${this.partnerName} 实时共享`)
                .fontSize(T.fsCaption)
                .fontColor(T.textSecondary)
                .layoutWeight(1)
              Row({ space: 3 }) {
                Text(this.refreshing ? '刷新中' : '刷新')
                  .fontSize(11)
                  .fontColor(this.refreshing ? T.textTertiary : T.primary)
              }
              .padding({ left: 10, right: 10, top: 5, bottom: 5 })
              .borderRadius(12)
              .backgroundColor(T.primarySoft)
              .onClick((): void => {
                this.refreshAll();
              })
            }
            .width('100%')
            .margin({ bottom: 4 })
          } else {
            Row().height(4)
          }

          if (this.tab === 0) {
            HomeTab({
              deviceRole: this.deviceRole,
              ownerName: this.ownerName,
              permMissing: this.permMissing,
              permText: this.permText,
              tracking: this.tracking,
              shareOn: this.shareOn,
              starting: this.starting,
              bgRunning: this.bgRunning,
              stepsReady: this.stepsReady,
              arrivals: this.arrivals,
              departures: this.departures,
              agoText: this.agoText,
              accText: this.accText,
              showStats: this.showStats,
              collected: this.collected,
              uploaded: this.uploaded,
              pending: this.pending,
              serverLatest: this.serverLatest,
              trackLog: this.trackLog,
              partnerId: this.partnerId,
              partnerName: this.partnerName,
              partnerAddr: this.partnerAddr,
              partnerPos: this.partnerPos,
              partnerMeta: this.partnerMeta,
              partnerLat: this.partnerLat,
              partnerLon: this.partnerLon,
              myLat: this.myLat,
              myLon: this.myLon,
              myAvatar: this.myAvatar,
              partnerAvatar: this.partnerAvatar,
              deviceMeta: this.deviceMeta,
              fixSource: this.fixSource,
              devBattery: this.devBattery,
              devCharging: this.devCharging,
              devNetwork: this.devNetwork,
              devSignal: this.devSignal,
              devStorage: this.devStorage,
              devUpdated: this.repUpdated,
              distanceText: this.distanceText,
              myAddr: this.myAddr,
              myPos: this.myPos,
              myMeta: this.myMeta,
              stayOpen: this.stayOpen,
              stayCount: this.stayCount,
              stayDurText: this.stayDurText,
              moveText: this.moveText,
              timelineWho: this.timelineWho,
              timeline: this.timeline,
              timelineEmpty: this.timelineEmpty,
              selDayStart: this.selDayStart,
              myTrips: this.myTrips,
              myStays: this.myStays,
              pairHint: this.pairHint,
              onOpenPermissions: (): void => {
                router.pushUrl({ url: 'pages/PermissionsPage' });
              },
              onToggleStats: (): void => {
                this.showStats = !this.showStats;
              },
              onShareSwitch: (on: boolean): void => {
                this.onShareSwitch(on);
              },
              onUploadNow: (): void => {},
              onReadBack: (): void => {
                this.readBack();
              },
              onRefreshPartner: (): void => {
                // 与顶部刷新共用同一套：地图图钉 + 对方设备状态 + 时间线 一起拿最新的
                this.refreshPeerAll();
              },
              onOpenMap: (): void => {
                router.pushUrl({ url: 'pages/MapPage', params: { userId: this.partnerId } as MapParams });
              },
              onOpenDevice: (): void => {
                router.pushUrl({
                  url: 'pages/DeviceDetail',
                  params: { userId: this.partnerId, name: this.partnerName } as DetailParams
                });
              },
              onToggleStay: (): void => {
                this.stayOpen = !this.stayOpen;
              },
              onSelectWho: (who: string): void => {
                if (who !== this.timelineWho) {
                  this.timelineWho = who;
                  this.loadTimeline();
                }
              },
              onSelectDay: (day: number): void => {
                this.selDayStart = day;
                this.loadTimeline();
              }
            })
          } else if (this.tab === 2) {
            AlbumTab({
              albumTick: this.albumTick,
              onOpenPhoto: (id: string, url: string): void => {
                this.openAlbumPhoto(id, url, 'album_hero_' + id);
              }
            })
          } else if (this.tab === 3) {
            ReportTab({
              partnerId: this.partnerId,
              partnerName: this.partnerName,
                                                                                  })
          } else {
            ProfileTab({
              deviceRole: this.deviceRole,
              ownerName: this.ownerName,
              loggedIn: this.loggedIn,
              nickname: this.nickname,
              netOk: this.netOk,
              netState: this.netState,
              myAccount: this.myAccount,
              myNick: this.myNick,
              partnerName: this.partnerName,
              pendingRequests: this.pendingRequests,
              preset: this.preset,
              lockOn: this.lockOn,
              preciseOn: this.preciseOn,
              preciseLeft: this.preciseLeft,
              selfTest: this.selfTest,
              selfTestOk: this.selfTestOk,
              thisDeviceId: this.thisDeviceId,
              devList: this.devList,
              devMerged: this.devMerged,
              myDeviceName: this.myDeviceName,
              pairOk: this.pairOk,
              pairState: this.pairState,
              pairStateText: this.pairStateText,
              pairMine: this.pairMine,
              pairPartner: this.pairPartner,
              onCheckHealth: (): void => {
                this.checkHealth();
              },
              onLogout: (): void => {
                this.doLogout();
              },
              onRefreshDevices: (): void => {
                this.loadDeviceRole();
                this.loadPairState();
              },
              onRenameDevice: (sessionId: string, name: string): Promise<boolean> => {
                return this.renameMyDevice(sessionId, name);
              },
              onSwitchPrimary: (sessionId: string): void => {
                this.switchPrimaryTo(sessionId);
              },
              onLockChange: (on: boolean): void => {
                this.onLockChange(on);
              },
              onPreciseChange: (on: boolean): void => {
                if (on) {
                  this.enablePrecise();
                } else {
                  this.disablePrecise();
                }
              }
            })
          }

          // 悬浮栏的材质板比 barHeight 高（HDS 会向外扩约 33vp），
          // 底部留白要让最后一行内容停在板材上沿之上
          // 官方 Tabs 版底栏更高，留白从 96 加到 116，滚到底时最后一行不被胶囊压住
          Blank().height(116)
        }
        .width('100%')
        .padding({ left: T.pagePadding, right: T.pagePadding })
        .alignItems(HorizontalAlign.Start)
      }
      .width('100%')
      .height('100%')
      .scrollBar(BarState.Off)
      .align(Alignment.TopStart)
      // 标题栏是悬浮的：内容要给「状态栏 + 标题栏」让出位置，才不会被压在标题底下。
      // padding 只挪起始位置、不裁剪，滚动时内容仍会从标题后面滑过（模糊就是这么来的）
      .padding({ top: this.safeTop + TITLE_BAR_H + 8 })
      // 内容一直铺到屏幕底：手势条直接浮在内容上，不再压着一块纯色底
      .expandSafeArea([SafeAreaType.SYSTEM], [SafeAreaEdge.BOTTOM])
      .visibility(this.tab === 1 ? Visibility.None : Visibility.Visible)

      // 页面大标题固定悬浮，内容从下面滑过时由官方材质自然模糊。
      // 聊天页不用这条：它的顶栏是头像/昵称行，标题栏在 ChatTab 里单独排
      if (this.tab !== 1) {
        PageTitleBar({
          title: this.tabTitle(),
          topInset: this.safeTop,
          material: this.navMaterial
        })
      }

      Column() {
        // 官方 Tabs 内核：只有它能拿到系统材质（自绘 GlassNavBar 材质会 inactive）。
        // 与实验页一致——Tabs **占满整屏**，胶囊浮在底部；内容区透明且点击穿透，
        // 真实内容仍由上层按 this.tab 渲染。给固定高度会露出页面底色、形成灰框
        NavBarTabs({
          tab: this.tab,
          unread: this.unread,
          material: this.navMaterial,
          onSelect: (i: number): void => {
            this.onTabChange(i);
          }
        })
      }
      .width('100%')
      .height('100%')
      // 伸进底部安全区，导航栏才能贴着底部（不然会被系统手势条顶起一大截）
      .expandSafeArea([SafeAreaType.SYSTEM], [SafeAreaEdge.BOTTOM])
      // 键盘弹起时收掉导航栏，避免它露在输入法外面
      .visibility(this.kbHeight > 0 ? Visibility.None : Visibility.Visible)
      // 这个容器占满全屏却没有背景，默认会吃掉底层滚动的手势
      .hitTestBehavior(HitTestMode.Transparent)

      // 照片详情浮层：放在最后 = 盖住导航栏。和相册网格同页，共享元素转场才成立
      if (this.openPhotoId.length > 0) {
        AlbumDetailView({
          photoId: this.openPhotoId,
          photoUrl: this.openPhotoUrl,
          heroId: this.openPhotoHero,
          onClose: (): void => {
            this.closeAlbumPhoto();
          },
          onShareToChat: (id: string, url: string): void => {
            this.sendAlbumRef(id, url);
          }
        })
      }

      // 聊天图片全屏浮层：放在最后 = 盖住导航栏；和 ChatTab 里的缩略图共享元素，点哪张从哪张放大
      if (this.viewerId.length > 0) {
        PhotoViewer({
          src: this.viewerSrc,
          heroId: 'chat_pic_' + this.viewerId,
          closing: this.viewerClosing,
          onClose: (): void => {
            this.closeChatPhoto();
          }
        })
      }
    }
    .width('100%')
    .height('100%')
    // 标题栏是 Stack 的子项，Stack 默认居中会把它放到屏幕中间，这里统一顶对齐
    .alignContent(Alignment.TopStart)
    // 聊天页整页和顶栏/输入条/系统栏统一成同一个色，杜绝底部色差
    .backgroundColor(this.tab === 1 ? CHAT_CHROME : T.bg)
    // 铺到手势条区域，否则安全区边界会留下一条整屏宽的深色细线
    .expandSafeArea([SafeAreaType.SYSTEM], [SafeAreaEdge.BOTTOM])
  }

  private timeOf(ts: number): string {
    const d = new Date(ts);
    const hh: string = String(d.getHours()).padStart(2, '0');
    const mm: string = String(d.getMinutes()).padStart(2, '0');
    return `${hh}:${mm}`;
  }

  /** 是不是本机（拿 deviceId 比对） */
  private thisDeviceId: string = '';


}
