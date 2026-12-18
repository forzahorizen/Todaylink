import { common } from '@kit.AbilityKit';
import { Permissions } from '../core/Permissions';
import { LocationTracker, TrackPoint } from './LocationTracker';
import { Uploader } from './Uploader';
import { DetectPoint } from './TripDetector';
import { BackgroundTask } from './BackgroundTask';
import { DeviceStatus } from './DeviceStatus';
import { StepCounter } from './StepCounter';
import { StayEngine, StayConfig, StayEvent, StayKind } from './StayEngine';
import { Api } from '../net/Api';
import { Message, StayEventRow } from '../net/ApiModels';
import { AppState } from '../core/AppState';
import { Session } from '../store/Session';
import { Notifier } from '../core/Notifier';
import { AddressResolver } from '../core/AddressResolver';
import { GeoUtils } from './GeoUtils';
import { preferences } from '@kit.ArkData';
import { batteryInfo } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { geoLocationManager } from '@kit.LocationKit';
import { MotionSensor } from './MotionSensor';
import { ScreenUsage } from './ScreenUsage';
import { deviceInfo } from '@kit.BasicServicesKit';
import { UsageUploadBody } from '../net/ApiModels';

/**
 * 采集控制器：把「权限 → 定位 → 攒批 → 上传」串起来。
 *
 * 现在只做**前台**采集；长时任务（后台驻留）是下一步，
 * 因为那部分要先确认鸿蒙的保活边界（见 docs/03 风险 1）。
 */
/** 设备状态上报间隔 */
const STATUS_REPORT_MS: number = 5 * 60_000;
/** 后台轮询消息的最小间隔（WS 断开时的兜底） */
const MSG_POLL_MIN_MS: number = 30_000;

/**
 * 本地只挡硬错误（对齐服务端 1.5.1 / 安卓 1.3.0）：
 *
 * - 坐标非法 → BAD_COORDS
 * - 精度 > 200 米 → ACCURACY_TOO_COARSE（与采样档位无关）
 *
 * 其余全部上传，跳飞点由服务端用「该账号最后一个点」做锚、
 * 速度 > 70 m/s 判掉。客户端再按档位丢点，报告页的轨迹会比安卓稀一截，
 * 而那不是系统限制。
 */
const ACC_HARD_MAX_M: number = 200;
/** 持续监听被系统冻结的兜底：距上一个点超过这么久就在心跳里单次取位 */
const HEARTBEAT_FIX_GAP_MS: number = 10 * 60_000;

export class TrackController {
  private tracker: LocationTracker = new LocationTracker();
  private uploader: Uploader = new Uploader();
  private bg: BackgroundTask = new BackgroundTask();

  running: boolean = false;
  bgRunning: boolean = false;
  collected: number = 0;
  /** 档位对应的基准间隔（用户选的高精度/平衡/省电） */
  private baseInterval: number = 30;
  /** 当前生效的间隔 */
  private currentInterval: number = 0;
  /** 最近一次「明显移动」的时间，用来判断是否长期静止 */
  private lastMoveAt: number = 0;
  /** 锁定采样间隔：开启后完全不做自适应（精确采集仍可临时覆盖） */
  private locked: boolean = false;
  /** 当前统计值属于哪一天（跨天要清零） */
  private statDay: string = '';
  /** 精确采集模式：期间不做自适应 */
  private precise: boolean = false;
  /** 正在切换间隔，避免并发切换 */
  private switching: boolean = false;
  private motion: MotionSensor = new MotionSensor();
  /** 亮屏/解锁统计（鸿蒙端自己上报） */
  private screenUsage: ScreenUsage = new ScreenUsage();

  /** 保存采集回调，方便运行中切换采样间隔而不重建整个控制器 */
  private pointHandler: ((p: TrackPoint) => void) | undefined = undefined;
  /** 最近一个点的定位来源（rtk/gnss/network/indoor），首页展示用 */
  lastSource: string = '';
  /** 最近一段时间用到的定位来源（可能多种融合） */
  private lastSources: string[] = [];
  /** 待生效的目标间隔 + 起始时间（切档迟滞用） */
  private pendingTarget: number = 0;
  private pendingSince: number = 0;
  lastPoint: TrackPoint | undefined = undefined;
  lastError: string = '';
  permissionDenied: boolean = false;
  /** 记住启动时的上下文，停止长时任务要用 */
  private currentCtx: common.UIAbilityContext | undefined = undefined;
  private statusTimer: number = -1;
  private engine: StayEngine = new StayEngine(new StayConfig());
  private steps: StepCounter = new StepCounter();
  private pendingSteps: number = 0;

  /** 到达/离开报备计数，界面上能看到 */
  arrivals: number = 0;
  departures: number = 0;
  stepsAvailable: boolean = false;

  /** 被本地硬门槛拒掉的点数（排障用，不参与上传） */
  rejectedBadCoords: number = 0;
  rejectedCoarse: number = 0;
  /** 最近一次心跳兜底取点的时间（避免频繁补点） */
  private lastHeartbeatFixAt: number = 0;
  /** 拒收日志节流：室内网络点可能一分钟来好几个 */
  private lastRejectLogAt: number = 0;

  onChanged: () => void = (): void => {};
  onLog: (line: string) => void = (line: string): void => {};

  pendingCount(): number {
    return this.uploader.pendingCount();
  }

  /** 计步传感器是否真的在出数据（拿到权限≠传感器可用） */
  stepsReady(): boolean {
    return this.steps.available;
  }

  uploadedCount(): number {
    return this.uploader.accepted;
  }

  failedCount(): number {
    return this.uploader.failed;
  }

  async start(ctx: common.UIAbilityContext, intervalSec: number): Promise<boolean> {
    if (this.running) {
      return true;
    }
    this.lastError = '';
    this.permissionDenied = false;
    this.currentCtx = ctx;

    const granted: boolean = await Permissions.requestLocation(ctx);
    if (!granted) {
      this.permissionDenied = true;
      this.lastError = '定位权限未授予（部分设备不会弹窗，需要去系统设置里手动开）';
      this.onLog(`✗ ${this.lastError}`);
      this.onChanged();
      return false;
    }

    // 先申请长时任务：拿到之后再开定位，熄屏/切后台才不会被回收
    const bgOk: boolean = await this.bg.start(ctx);
    this.bgRunning = bgOk;
    if (bgOk) {
      this.onLog('✓ 长时任务已启动（通知栏应有常驻通知）');
    } else {
      this.onLog('⚠ 长时任务启动失败，当前只能前台采集');
    }

    // 计步：拿不到权限就退化为速度+位移兜底，不阻断采集
    this.engine.reset();
    this.pendingSteps = 0;
    const motionOk: boolean = await Permissions.requestActivityMotion(ctx);
    this.stepsAvailable = motionOk;
    if (motionOk) {
      this.steps.start((d: number): void => {
        this.pendingSteps += d;
      });
      if (this.steps.present) {
        this.onLog('✓ 计步传感器可用');
      } else {
        this.onLog('⚠ 设备没有计步传感器，静止判定退化为速度+位移');
      }
    } else {
      this.onLog('⚠ 计步权限被拒，静止判定退化为速度+位移');
    }

    const onPoint = (p: TrackPoint): void => {
      // 硬门槛（见文件头常量注释）：只挡「不可能是定位」的两类，不做精度档位筛选
      if (!GeoUtils.isCoordValid(p.lat, p.lon)) {
        this.rejectPoint('BAD_COORDS', p);
        return;
      }
      if (p.accuracy > ACC_HARD_MAX_M) {
        this.rejectPoint('ACCURACY_TOO_COARSE', p);
        return;
      }
      // 去重：系统可能回放缓存定位、或重复注册导致同一批点来多次，
      // 同一时间戳、或 5 秒内位移不足 3 米都视为重复，不重复计数也不重复入库
      const last: TrackPoint | undefined = this.lastPoint;
      if (last !== undefined) {
        if (p.ts === last.ts) {
          return;
        }
        const dt: number = p.ts - last.ts;
        if (dt >= 0 && dt < 5000) {
          const d: number = GeoUtils.distanceMeters(last.lat, last.lon, p.lat, p.lon);
          if (d < 3) {
            return;
          }
        }
      }
      const prev: TrackPoint | undefined = this.lastPoint;
      this.lastSource = p.source;
      if (p.source.length > 0 && p.source !== 'unknown') {
        // 只保留最近 3 个点的来源（不是「最近 3 种」）：
        // 原来是 indexOf<0 才 push，一旦出现过 network 就永远留在列表里，
        // 精度早就回到 20 米的卫星点，界面还挂着琥珀色「网络定位」
        this.lastSources.push(p.source);
        if (this.lastSources.length > 3) {
          this.lastSources.shift();
        }
      }
      this.collected += 1;
      this.lastPoint = p;
      this.adaptInterval(prev, p);
      this.uploader.add(p);
      // 后台时 WS 被系统断开，借定位回调顺带轮询一次消息（节流 30s）
      this.pollMessagesInBackground();

      // 停留判定：步数增量是「到底动没动」的主判据
      const delta: number = this.pendingSteps;
      this.pendingSteps = 0;
      const events: StayEvent[] = this.engine.onPoint(p.lat, p.lon, p.accuracy, p.speed, p.ts, delta);
      if (events.length > 0) {
        this.handleStayEvents(events);
      }

      this.onChanged();
    };

    this.pointHandler = onPoint;
    // 跨天先清再算今天；之前的写法直接覆盖 statDay，会让 checkDayRollover 以为「今天已经清过」
    this.rolloverIfNeeded();
    this.baseInterval = intervalSec;
    this.currentInterval = intervalSec;
    this.lastMoveAt = Date.now();
    this.lastHeartbeatFixAt = 0;
    this.precise = false;
    this.screenUsage.start(ctx);
    this.reportUsage();
    this.motion.start((): void => {
      this.onDeviceMotion();
    });
    try {
      // 首次启动也要走 scenarioOf：以前这里不传场景，吃的是 LocationTracker 的默认值 NAVIGATION，
      // 而运行中切档走 TRANSPORT —— 结果「只要降过一次频就永久降级」，再也回不到高精度。
      await this.tracker.start(intervalSec, onPoint, false, TrackController.scenarioOf(intervalSec));
    } catch (e) {
      this.lastError = `定位启动失败：${(e as Error).message}`;
      this.onLog(`✗ ${this.lastError}`);
      this.onChanged();
      // 回滚：不能让「启动失败」留下监听/计时器，否则下次点开关会叠加
      this.rollbackStart(ctx);
      return false;
    }

    this.uploader.start();
    this.seedFromServer();
    // 只提醒「开始共享之后」到达的消息
    this.lastSeenMsgTs = Date.now();
    this.lastMsgPollAt = 0;
    // 设备状态：启动时先报一次，之后每 5 分钟一次
    this.reportStatus(ctx);
    if (this.statusTimer >= 0) {
      clearInterval(this.statusTimer);
    }
    this.statusTimer = setInterval((): void => {
      this.reportStatus(ctx);
      this.reportUsage();
      this.reportPresence();
      // 心跳里去补点：持续定位回调会被系统单独冻结，但进程和定时器还活着。
      // 只有从「心跳」这条侧路单次取位才能绕开被冻结的监听。
      this.heartbeatFix();
    }, STATUS_REPORT_MS);
    this.uploader.onChanged = (): void => {
      this.onChanged();
    };
    this.uploader.onLog = (line: string): void => {
      this.onLog(line);
    };
    this.running = true;
    this.onLog(`✓ 开始采集，间隔 ${intervalSec}s`);
    this.onChanged();
    return true;
  }

  /**
   * 自适应采样（不显示在界面上）：
   * - 快速移动（≥3 m/s）→ 10 秒一次
   * - 长期静止（3 分钟没有 30 米级位移，也没被拿起）→ 10 分钟一次
   * - 其他情况 → 回到用户选的档位
   * 精确采集期间不参与。
   */
  private adaptInterval(prev: TrackPoint | undefined, cur: TrackPoint): void {
    if (this.precise || this.locked) {
      return;
    }
    let speed: number = 0;
    if (prev !== undefined) {
      const dt: number = cur.ts - prev.ts;
      if (dt > 0) {
        const d: number = GeoUtils.distanceMeters(prev.lat, prev.lon, cur.lat, cur.lon);
        speed = d / (dt / 1000);
        // 30 米以上的位移才算「真的动了」，跟室内漂移区分开
        if (d >= 30) {
          this.lastMoveAt = Date.now();
        }
      }
    }
    // ---- 按档位分别自适应（方案见 docs/自适应采样方案.md）----
    const idle: boolean = Date.now() - this.lastMoveAt > 3 * 60_000;
    let target: number = this.baseInterval;
    if (this.baseInterval >= 120) {
      // 省电档：只做静止降频，不提速
      target = idle ? this.idleInterval() : 120;
    } else if (this.baseInterval >= 30) {
      // 平衡档：静止降频 / 高铁高速 20s / 城区移动 10s / 其余 30s
      if (idle) {
        target = this.idleInterval();
      } else if (speed >= 25.0) {
        target = 20;
      } else if (speed >= 2.0 && speed < 15.0) {
        // 城区兜底判定：低速但有位移（高德 regeo 判定后续接入）
        target = 10;
      } else {
        target = 30;
      }
    } else {
      // 高精度档：交通工具上 10s，否则保持 15s（不降频）
      target = speed >= 2.5 ? 10 : 15;
    }
    // 间隔拉长到 30 分钟以上时，说明人基本没动，加速度计也没必要高频：
    // 1 秒一次足够判断「拿起来了」，比 300ms 更省电
    this.motion.setIntervalMs(target >= 1800 ? 1000 : 300);

    // 切档迟滞：升档要稳定 30 秒，降档要稳定 60 秒，避免阈值附近反复重启定位
    if (target !== this.currentInterval) {
      const now: number = Date.now();
      if (target !== this.pendingTarget) {
        this.pendingTarget = target;
        this.pendingSince = now;
      } else {
        const need: number = target < this.currentInterval ? 30_000 : 60_000;
        if (now - this.pendingSince >= need) {
          this.pendingTarget = 0;
          // 提速（target 比当前短）说明刚从静止/降频里出来，必须立刻补点，
          // 否则要等一整个新间隔，这期间界面显示的还是降频前的旧位置
          this.applyInterval(target, target < this.currentInterval);
        }
      }
    } else {
      this.pendingTarget = 0;
    }
  }

  /**
   * 静止时该多久采一次（省电的关键）。
   *
   * - 充电：不在乎电，5 分钟一次，这样夜里插着充电也能留轨迹
   * - 夜里（23:00–07:00）不充电：**60 分钟一次**（睡觉时没人看，最省电）
   * - 不充电且电量 ≤15%：30 分钟一次
   * - 其余静止：**5 分钟一次**
   *
   * 最后这档原来是 10 分钟。但这是「实时位置共享」应用，对方看到的是
   * 最后一次上传的点：10 分钟一采，首页就会一直挂着「12 分钟前」，
   * 即使人只是坐着没动，体感也像失联。白天静止收到 5 分钟，
   * 换来的是对方永远能在一个可接受的时延内看到你。
   */
  private idleInterval(): number {
    let charging: boolean = false;
    let soc: number = 100;
    try {
      charging = batteryInfo.chargingStatus === batteryInfo.BatteryChargeState.ENABLE ||
        batteryInfo.chargingStatus === batteryInfo.BatteryChargeState.FULL;
      soc = batteryInfo.batterySOC;
    } catch (e) {
      // 拿不到就按不充电处理
    }
    const hour: number = new Date().getHours();
    const night: boolean = hour >= 23 || hour < 7;
    let picked: number = 300;
    if (charging) {
      picked = 300;
    } else if (night) {
      picked = 3600;
    } else if (soc <= 15) {
      picked = 1800;
    }
    hilog.info(0x0000, 'TodayLink',
      'idle tier: charging=%{public}s soc=%{public}s hour=%{public}s -> %{public}ss',
      `${charging}`, `${soc}`, `${hour}`, `${picked}`);
    return picked;
  }

  /** 加速度计检测到明显动静：立刻恢复常规频率 */
  private onDeviceMotion(): void {
    this.lastMoveAt = Date.now();
    hilog.info(0x0000, 'TodayLink',
      'onDeviceMotion locked=%{public}s precise=%{public}s interval=%{public}s',
      `${this.locked}`, `${this.precise}`, `${this.currentInterval}s`);
    if (this.precise || this.locked) {
      return;
    }
    // 原来只判断 === 600，可静止档实际是 300（充电）/1800（低电）/3600（夜里），
    // 拿着手机走了它还在按 5 分钟等下一个点，地图上的人能滞后好几分钟。
    // 只要有被拉长过（比档位间隔长），检测到动静就立刻恢复。
    if (this.currentInterval > this.baseInterval) {
      hilog.info(0x0000, 'TodayLink',
        'motion detected, restore interval from %{public}ss', `${this.currentInterval}`);
      // 立刻补一个点：传感器已经确认「动了」，再等一整个间隔就等于继续报旧位置
      this.applyInterval(this.baseInterval, true);
    }
  }

  /** 真正去切间隔（带并发保护） */
  private applyInterval(target: number, immediateFix: boolean = false): void {
    if (target === this.currentInterval || this.switching) {
      return;
    }
    this.switching = true;
    const wanted: number = target;
    hilog.info(0x0000, 'TodayLink', 'interval -> %{public}s (base=%{public}s) immediate=%{public}s',
      `${wanted}s`, `${this.baseInterval}s`, `${immediateFix}`);
    this.setIntervalSec(wanted, immediateFix).then((ok: boolean): void => {
      if (ok) {
        this.currentInterval = wanted;
      }
      this.switching = false;
    });
  }

  /** 锁定采样间隔：开启后立即回到档位间隔并停止自适应 */
  async setLock(on: boolean): Promise<void> {
    this.locked = on;
    if (on) {
      this.lastMoveAt = Date.now();
      await this.setIntervalSec(this.baseInterval, true);
      this.currentInterval = this.baseInterval;
    } else {
      this.lastMoveAt = Date.now();
    }
  }

  /** 心跳：告诉服务端这台设备还在线（5 分钟一次，服务端 12 分钟判离线） */
  private async reportPresence(): Promise<void> {
    try {
      await Api.postPresence();
    } catch (e) {
      // 心跳失败不影响采集
    }
  }

  /** 记一次本地拒收（日志节流 60 秒，避免室内网络点刷屏） */
  private rejectPoint(reason: string, p: TrackPoint): void {
    if (reason === 'BAD_COORDS') {
      this.rejectedBadCoords += 1;
    } else {
      this.rejectedCoarse += 1;
    }
    const now: number = Date.now();
    if (now - this.lastRejectLogAt < 60_000) {
      return;
    }
    this.lastRejectLogAt = now;
    hilog.info(0x0000, 'TodayLink',
      'point rejected %{public}s lat=%{public}s lon=%{public}s acc=%{public}sm coarse=%{public}s bad=%{public}s',
      reason, p.lat.toFixed(5), p.lon.toFixed(5), p.accuracy.toFixed(0),
      `${this.rejectedCoarse}`, `${this.rejectedBadCoords}`);
  }

  /**
   * 心跳兜底取点。
   *
   * 持续定位监听会被系统单独冻结：进程还活着、心跳还在跳，但位置回调不再触发，
   * 表现是设备状态正常、定位停在几小时前，而且没有任何地方会报警。
   * 这里在心跳里判断「距上一点超过 10 分钟」就单次取一次位置。
   *
   * 注意：**不要靠重新注册监听来救**——被冻结的正是监听本身，
   * 重新 on('locationChange') 拿到的回调同样不会触发。
   */
  private async heartbeatFix(): Promise<void> {
    if (!this.running || this.pointHandler === undefined) {
      return;
    }
    const last: TrackPoint | undefined = this.lastPoint;
    const age: number = last !== undefined ? Date.now() - last.ts : Number.MAX_SAFE_INTEGER;
    if (age < HEARTBEAT_FIX_GAP_MS) {
      return;
    }
    if (Date.now() - this.lastHeartbeatFixAt < HEARTBEAT_FIX_GAP_MS) {
      return;
    }
    this.lastHeartbeatFixAt = Date.now();
    const p: TrackPoint | undefined = await LocationTracker.once(8000);
    if (p === undefined) {
      hilog.info(0x0000, 'TodayLink', 'heartbeat fix: none');
      this.onLog('⚠ 心跳兜底取点失败（距上一点已超 10 分钟）');
      this.onChanged();
      return;
    }
    hilog.info(0x0000, 'TodayLink', 'heartbeat fix: acc=%{public}sm gap=%{public}s',
      p.accuracy.toFixed(0), `${Math.round(age / 1000)}s`);
    this.onLog(`↻ 心跳兜底取点 精度 ${p.accuracy.toFixed(0)}m（间隔 ${Math.round(age / 60000)} 分钟）`);
    this.pointHandler(p);
  }

  /** 上报今天的亮屏时长 / 解锁次数（分应用时长鸿蒙拿不到，apps 传空） */
  private async reportUsage(): Promise<void> {
    try {
      // 服务端是按 (用户, 设备, 日期) 覆盖写入的：
      // 刚启动时累计值必然是 0，直接上传会把当天已有的数字清零，必须跳过
      if (this.screenUsage.screenOnMs() <= 0 && this.screenUsage.unlockCount() === 0) {
        hilog.info(0x0000, 'TodayLink', 'usage skip: nothing to report yet');
        return;
      }
      const d: Date = new Date();
      const m: string = String(d.getMonth() + 1).padStart(2, '0');
      const day: string = String(d.getDate()).padStart(2, '0');
      const body: UsageUploadBody = {
        date: `${d.getFullYear()}-${m}-${day}`,
        deviceId: `${deviceInfo.brand}-${deviceInfo.productModel}`.slice(0, 64),
        deviceName: `${deviceInfo.marketName}`.slice(0, 64),
        unlockCount: this.screenUsage.unlockCount(),
        screenOnMs: this.screenUsage.screenOnMs(),
        apps: []
      };
      await Api.uploadUsage(body);
      hilog.info(0x0000, 'TodayLink', 'usage uploaded screen=%{public}s unlock=%{public}s',
        `${body.screenOnMs}`, `${body.unlockCount}`);
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', 'usage upload failed: %{public}s', (e as Error).message);
    }
  }

  /** 精确采集开关：开启时锁定 5 秒，关闭后回到自适应 */
  async setPrecise(on: boolean): Promise<boolean> {
    this.precise = on;
    if (on) {
      const ok: boolean = await this.setIntervalSec(5);
      if (ok) {
        this.currentInterval = 5;
      }
      return ok;
    }
    this.lastMoveAt = Date.now();
    this.applyInterval(this.baseInterval);
    return true;
  }

  /**
   * 档位 → 系统场景：
   * ≤120 秒 → NAVIGATION（卫星常开，精度 10~30 米）
   * 120~600 秒 → TRANSPORT（精度与电耗折中）
   * ≥600 秒（长时间静止） → DAILY_LIFE_SERVICE
   *
   * 原来 11~599 秒一律 TRANSPORT，看似省电，实际是让系统用网络点凑数：
   * 精度直接掉到 100 米级，首页那行「网络 定位」就是这么来的。
   * 实时位置共享的核心卖点就是准，所以把常见档位（10/15/30/60/120）全划进 NAVIGATION。
   */
  private static scenarioOf(sec: number): geoLocationManager.UserActivityScenario {
    if (sec <= 120) {
      return geoLocationManager.UserActivityScenario.NAVIGATION;
    }
    if (sec >= 600) {
      return geoLocationManager.UserActivityScenario.DAILY_LIFE_SERVICE;
    }
    return geoLocationManager.UserActivityScenario.TRANSPORT;
  }

  /** 最近几个点用到的来源，去重后用 + 连接（首页展示） */
  sourceSummary(): string {
    const uniq: string[] = [];
    for (const s of this.lastSources) {
      if (s.length > 0 && s !== 'unknown' && uniq.indexOf(s) < 0) {
        uniq.push(s);
      }
    }
    return uniq.join('+');
  }

  /**
   * 运行中切换采样间隔（精确采集用）。
   * 只重启定位监听，不动计数器、上传队列和设备状态上报。
   *
   * @param immediateFix 重启后是否立刻补一个当前位置。
   *   从降频/静止档往回提速时必须为 true：原来一律 skipInitialFix=true，
   *   人已经动起来了却还要等一整个新间隔（最长 30 秒）才有第一个点，
   *   首页看到的就是「走了半天图标还在原地」。
   */
  async setIntervalSec(intervalSec: number, immediateFix: boolean = false): Promise<boolean> {
    hilog.info(0x0000, 'TodayLink', 'setIntervalSec running=%{public}s handler=%{public}s',
      `${this.running}`, `${this.pointHandler !== undefined}`);
    if (!this.running || this.pointHandler === undefined) {
      return false;
    }
    this.tracker.stop();
    const handler = this.pointHandler;
    try {
      await this.tracker.start(intervalSec, handler, !immediateFix, TrackController.scenarioOf(intervalSec));
      this.onLog(`✓ 采样间隔已切到 ${intervalSec}s`);
      return true;
    } catch (e) {
      const msg: string = (e as Error).message;
      hilog.error(0x0000, 'TodayLink', 'setIntervalSec failed: %{public}s', msg);
      // 刚 off 完立刻 on 可能撞上"请求已存在"，等一下再试一次
      try {
        await new Promise<void>((resolve: () => void): void => {
          setTimeout(resolve, 400);
        });
        this.tracker.stop();
        await this.tracker.start(intervalSec, handler, !immediateFix, TrackController.scenarioOf(intervalSec));
        this.onLog(`✓ 采样间隔已切到 ${intervalSec}s`);
        return true;
      } catch (e2) {
        hilog.error(0x0000, 'TodayLink', 'setIntervalSec retry failed: %{public}s', (e2 as Error).message);
        this.onLog(`✗ 切换采样间隔失败：${(e2 as Error).message}`);
        return false;
      }
    }
  }

  /** 启动中途失败时的清理：停监听、停计时器、停长时任务，避免叠加 */
  private rollbackStart(ctx: common.UIAbilityContext): void {
    try {
      this.tracker.stop();
    } catch (e) {
      // 忽略
    }
    try {
      this.steps.stop();
    } catch (e) {
      // 忽略
    }
    // 这两个是在 tracker.start 之前就启动的：不收掉的话启动失败后还会继续跑定时器 / 传感器
    try {
      this.screenUsage.stop();
    } catch (e) {
      // 忽略
    }
    try {
      this.motion.stop();
    } catch (e) {
      // 忽略
    }
    this.uploader.stop();
    if (this.statusTimer >= 0) {
      clearInterval(this.statusTimer);
      this.statusTimer = -1;
    }
    if (this.bgRunning) {
      this.bg.stop(ctx).catch((): void => {});
      this.bgRunning = false;
    }
    this.running = false;
    this.onChanged();
  }

  async stop(): Promise<void> {
    this.reportUsage();
    this.screenUsage.stop();
    this.motion.stop();
    this.precise = false;
    this.currentInterval = 0;
    if (!this.running) {
      return;
    }
    this.tracker.stop();
    this.steps.stop();
    this.engine.reset();
    this.pendingSteps = 0;
    this.uploader.stop();
    if (this.statusTimer >= 0) {
      clearInterval(this.statusTimer);
      this.statusTimer = -1;
    }
    await this.uploader.flush();

    const ctx = this.currentCtx;
    if (ctx !== undefined) {
      await this.bg.stop(ctx);
    }
    this.bgRunning = false;

    this.running = false;
    this.onLog('已停止采集');
    this.onChanged();
  }

  async flushNow(): Promise<void> {
    await this.uploader.flush();
  }

  /** 对方名字，通知标题要用 */
  private peerName: string = '';
  private lastMsgPollAt: number = 0;
  private wsReady: boolean = false;
  private lastSeenMsgTs: number = 0;

  setPeerName(name: string): void {
    this.peerName = name;
  }

  /** WS 连着时由它实时推送，轮询只做兜底，避免同一消息提醒两次 */
  setWsReady(ready: boolean): void {
    this.wsReady = ready;
  }

  /**
   * 后台消息轮询：鸿蒙在后台会断 WebSocket，但定位回调还在跑，
   * 所以借这个时机用 HTTP 拉一次消息，有新消息就发本地通知。
   */
  private async pollMessagesInBackground(): Promise<void> {
    if (!AppState.isBackground() || !this.running) {
      return;
    }
    const now: number = Date.now();
    if (now - this.lastMsgPollAt < MSG_POLL_MIN_MS) {
      return;
    }
    this.lastMsgPollAt = now;
    try {
      const list: Message[] = await Api.messages(0);
      let count: number = 0;
      let body: string = '';
      let kind: string = 'chat';
      let newestId: string = '';
      let newestTs: number = 0;
      for (const m of list) {
        if (!m.mine && m.ts > this.lastSeenMsgTs) {
          count += 1;
          body = m.body;
          kind = m.kind;
          newestId = m.id;
          if (m.ts > newestTs) {
            newestTs = m.ts;
          }
        }
      }
      if (count > 0) {
        Notifier.chatMessage(this.peerName.length > 0 ? this.peerName : '对方', body, kind, newestId);
        this.onLog(`✓ 后台收到 ${count} 条消息`);
        this.onChanged();
      }
      if (newestTs > this.lastSeenMsgTs) {
        this.lastSeenMsgTs = newestTs;
      }
    } catch (e) {
      // 后台拉取失败不打扰用户
    }
  }

  private async reportStatus(ctx: common.UIAbilityContext): Promise<void> {
    const ok: boolean = await DeviceStatus.report(ctx);
    this.onLog(ok ? '✓ 设备状态已上报' : '✗ 设备状态上报失败');
    this.onChanged();
  }

  /**
   * 统计落库：只留当天。
   * 之前「已采集/已上传」只在内存，重启就清零，用户会以为数据丢了。
   */
  async restoreCounters(ctx: common.UIAbilityContext): Promise<void> {
    try {
      const store = await preferences.getPreferences(ctx, 'todaylink');
      // 老版本没有跨天清零，存下来的数里可能混着昨天甚至前天的量：
      // 首次升级时清一次，之后按天正常累计
      const schema = await store.get('statSchema', '1') as string;
      if (schema !== '2') {
        await store.put('statCollected', 0);
        await store.put('statUploaded', 0);
        await store.put('statSchema', '2');
        await store.flush();
        this.collected = 0;
        this.uploader.accepted = 0;
        hilog.info(0x0000, 'TodayLink', 'counter schema migrated to 2');
        return;
      }
      const day = await store.get('statDay', '') as string;
      if (day !== TrackController.today()) {
        this.statDay = TrackController.today();
        return;
      }
      this.statDay = day;
      this.collected = await store.get('statCollected', 0) as number;
      this.uploader.accepted = await store.get('statUploaded', 0) as number;
      // 旧版本重复上传导致过「已上传 > 已采集」，钳到合理范围
      if (this.uploader.accepted > this.collected) {
        this.uploader.accepted = this.collected;
      }
      this.onChanged();
    } catch (e) {
      // 忽略
    }
  }

  /**
   * 跨天清零。
   * 计数器是「当天累计」，但进程一直活着时没人帮它归零，
   * 会出现「昨天的点算到今天」——每天第一次检查时清一次并落库。
   */
  checkDayRollover(ctx: common.UIAbilityContext): void {
    if (this.rolloverIfNeeded()) {
      this.persistCounters(ctx);
      this.onChanged();
    }
  }

  /**
   * 把「统计日期」推进到今天；真的从旧的一天跨过来时先清零当天计数与识别历史。
   * 返回值 = 是否发生了真正的跨天（第一次记日期不算）。
   *
   * 必须放在所有会写 statDay 的地方（start / persistCounters / checkDayRollover）统一调用，
   * 否则「跨天后先落了一次盘」会把 statDay 写成今天而跳过清零。
   */
  private rolloverIfNeeded(): boolean {
    const today: string = TrackController.today();
    if (this.statDay === today) {
      return false;
    }
    const hadDay: boolean = this.statDay.length > 0;
    if (hadDay) {
      hilog.info(0x0000, 'TodayLink', 'day rollover %{public}s -> %{public}s',
        this.statDay, today);
      this.collected = 0;
      this.uploader.accepted = 0;
      this.arrivals = 0;
      this.departures = 0;
      this.uploader.clearHistory();
    }
    this.statDay = today;
    return hadDay;
  }

  async persistCounters(ctx: common.UIAbilityContext): Promise<void> {
    try {
      this.screenUsage.flushNow();
      // 先判跨天再写 statDay：否则昨天的数字会被标成今天，之后再也清不掉
      this.rolloverIfNeeded();
      const store = await preferences.getPreferences(ctx, 'todaylink');
      await store.put('statDay', this.statDay);
      await store.put('statCollected', this.collected);
      await store.put('statUploaded', this.uploader.accepted);
      await store.flush();
    } catch (e) {
      // 忽略
    }
  }

  private static today(): string {
    const d = new Date();
    const m: string = String(d.getMonth() + 1).padStart(2, '0');
    const day: string = String(d.getDate()).padStart(2, '0');
    return `${d.getFullYear()}-${m}-${day}`;
  }

  /** 到达/离开 → 上报报备（服务端会顺手生成一条聊天消息） */
  private async handleStayEvents(events: StayEvent[]): Promise<void> {
    const rows: StayEventRow[] = [];
    for (const e of events) {
      // 有地址就一起报，没有就留空（服务端会用经纬度兜底）
      let addr: string = '';
      try {
        addr = await AddressResolver.resolve(e.lat, e.lon);
      } catch (err) {
        addr = '';
      }
      const row: StayEventRow = {
        id: `${e.key}_${e.kind}`,
        kind: e.kind,
        ts: e.at,
        stayKey: e.key,
        lat: e.lat,
        lon: e.lon,
        radiusM: e.radiusM,
        address: addr,
        durationMs: e.durationMs,
        reason: e.reason
      };
      rows.push(row);
      if (e.kind === StayKind.Arrived) {
        this.arrivals += 1;
      } else {
        this.departures += 1;
      }
    }
    try {
      const n: number = await Api.postStayEvents(rows);
      this.onLog(`✓ 报备 ${n} 条（到达 ${this.arrivals} / 离开 ${this.departures}）`);
    } catch (e) {
      this.onLog(`✗ 报备失败：${(e as Error).message}`);
    }
    this.onChanged();
  }

  /** 账号切换时清空计数，避免串数据 */
  /**
   * 用服务端今天的点数校准本地计数（数据跟着账号走）。
   * 重新登录/重启后调用：已上传以服务端为准，已采集取两者较大值。
   */
  applyServerCount(serverCount: number): void {
    if (serverCount <= 0) {
      return;
    }
    this.uploader.accepted = serverCount;
    if (this.collected < serverCount) {
      this.collected = serverCount;
    }
    this.onChanged();
  }

  reset(): void {
    this.collected = 0;
    this.lastPoint = undefined;
    this.lastSource = '';
    this.lastSources = [];
    this.rejectedBadCoords = 0;
    this.rejectedCoarse = 0;
    this.lastHeartbeatFixAt = 0;
    this.lastError = '';
    this.permissionDenied = false;
    this.arrivals = 0;
    this.departures = 0;
    this.stepsAvailable = false;
    this.pendingSteps = 0;
    // 清掉上传队列 / 当天识别历史 / 已发送 id / 计数：退出登录后换账号不能把旧账号的数据带上去
    this.uploader.resetAll();
  }
  /** 从服务端补齐今天的点，供行程识别使用（内存历史重启会丢） */
  private async seedFromServer(): Promise<void> {
    try {
      const me = Session.getUser();
      if (me === undefined) {
        return;
      }
      const d: Date = new Date();
      const dayStart: number = new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
      const h = await Api.history(me.id, dayStart, Date.now());
      const pts: DetectPoint[] = [];
      for (const p of h.points) {
        if (p.accuracy > 0 && p.accuracy <= 100) {
          const dp: DetectPoint = { ts: p.ts, lat: p.lat, lon: p.lon, accuracy: p.accuracy };
          pts.push(dp);
        }
      }
      this.uploader.seedHistory(pts);
      // 历史补齐后立刻跑一次识别+上传：否则要等下一个定位点才触发，
      // 静止降频时可能要等 5 分钟，报告页一直显示 0 段行程
      // flush() 在“正在上传”时会直接返回（互斥），补一次延时重试，
      // 否则行程要等到下一个定位点才会上报，静止时可能要等 5 分钟
      await this.uploader.flush();
      setTimeout((): void => {
        this.uploader.flush();
      }, 2500);
    } catch (e) {
      hilog.info(0x0000, 'TodayLink', 'history seed skipped');
    }
  }

}

export const trackController: TrackController = new TrackController();
