import { hilog } from '@kit.PerformanceAnalysisKit';
import { Http } from './Http';
import { TokenStore } from '../core/TokenStore';
import { Caps } from '../core/Caps';
import {
  AuthResp, LoginBody, LoginVerifyBody, MeResp, ConfigResp, StayConfig, HealthResp,
  LatestResp, HistoryResp, TripsResp, DeviceResp,
  UploadPoint, UploadBody, UploadResp,
  UploadTrip, UploadStay,
  Pair, PairsResp, CodeResp, RedeemPair, RedeemResp, RedeemBody,
  Consent, ConsentBody, SimpleResp,
  Message, MessagesResp, SendBody, SendResp, OkResp, QuoteRef, AlbumRefBody,
  DeviceStatusPayload,
  StayEventRow, StayEventsBody, StayEventsResp,
  ProfileUser, ProfileResp, ProfileBody, StatusBody,
  ChatRetentionBody, ChatRetentionResp,
  AvatarBody, AvatarResp,
  DeviceSession, DeviceRequest, DevicesResp, RegisterBody, RegisterResp, SwitchPrimaryResp, FileUploadBody, FileUploadResp,
  SendImageBody, SendImageResp,
  AlbumListResp, AlbumDetailResp, AlbumUploadBody, AlbumUploadResp, AlbumRecordResp,
  AlbumViewResp, AlbumDeleteResp, AlbumPendingResp,
  LoginResult, RequestStatusResp,
  UsageResp, CallsResp, UsageDay, CallDay, UsageUploadBody, DisplayLocationBody, PresenceResp
} from './ApiModels';

const TOKEN_KEY: string = 'token';

/** 一天的毫秒数（原来到处写 86400000） */
export const DAY_MS: number = 86400000;

/** 行程数据的缓存时长：报告页/首页/时间线会同时问同一天的数据，没必要每次都打网络 */
const TRIPS_CACHE_MS: number = 30_000;

class TripsCacheEntry {
  at: number = 0;
  data: TripsResp | undefined = undefined;
}



/**
 * 业务接口层。
 *
 * 每个方法只做三件事：拼参数、发请求、把 JSON 断成强类型。
 * 服务端统一返回 { ok, message }，失败一律抛 Error，由 UI 层决定怎么展示。
 */
export class Api {
  // ---------------- 账号 ----------------

  static async health(): Promise<HealthResp> {
    const text: string = await Http.get('/api/health');
    return Api.parseHealth(text);
  }

  /** 登录前「测试连接」：探一个还没保存的地址（不带 token） */
  static async healthAt(base: string): Promise<HealthResp> {
    const text: string = await Http.probe(base);
    return Api.parseHealth(text);
  }

  private static parseHealth(text: string): HealthResp {
    let r: HealthResp;
    try {
      r = JSON.parse(text) as HealthResp;
    } catch (e) {
      throw new Error('这个地址不是 TodayLink 服务端（返回的不是 JSON）');
    }
    if (r.ok === false) {
      throw new Error('服务端健康检查未通过');
    }
    // 能力位与更新地址顺手落进 Caps：以后要显示短信登录/检查更新都读这里
    Caps.applyServerVersion(r.version !== undefined ? r.version : '');
    Caps.applyUpdateBase(r.updateBase !== undefined && r.updateBase !== null ? r.updateBase : '');
    Caps.applySmsLogin(r.features !== undefined && r.features.smsLogin === true);
    return r;
  }

  /**
   * 登录。带 deviceId 才会走服务端的换设备判断：
   * 本机会话有效 / 没有别的设备在线 → 直接发 token；
   * 已有另一台在用 → 回 needVerify + 一道算术题，拿题去 loginVerify 换 token。
   */
  static async login(account: string, password: string, deviceId: string,
    deviceName: string): Promise<LoginResult> {
    const payload: LoginBody = {
      account: account,
      password: password,
      deviceId: deviceId,
      deviceName: deviceName,
      platform: 'harmony'
    };
    const r: AuthResp = await Api.postLogin('/api/auth/login', JSON.stringify(payload));
    return Api.toLoginResult(r);
  }

  /**
   * 换设备登录：把题目答案发给 /api/auth/login/verify 换 token。
   * 服务端答对后会立刻把其它设备踢下线（接手 = 踢人）。
   */
  static async loginVerify(account: string, password: string, deviceId: string, deviceName: string,
    challengeId: string, answer: number): Promise<LoginResult> {
    const payload: LoginVerifyBody = {
      account: account,
      password: password,
      deviceId: deviceId,
      deviceName: deviceName,
      platform: 'harmony',
      challengeId: challengeId,
      answer: answer
    };
    const r: AuthResp = await Api.postLogin('/api/auth/login/verify', JSON.stringify(payload));
    return Api.toLoginResult(r);
  }

  private static async postLogin(path: string, body: string): Promise<AuthResp> {
    const text: string = await Http.post(path, body);
    const r: AuthResp = JSON.parse(text) as AuthResp;
    // 只打结论，不打整段响应：里面是 JWT，hilog 会落盘
    hilog.info(0x0000, 'TodayLink', 'login resp: ok=%{public}s verify=%{public}s token=%{public}s msg=%{public}s',
      `${r.ok}`, `${r.needVerify}`,
      r.token !== undefined && r.token.length > 0 ? 'yes' : 'no',
      r.message !== undefined ? r.message : '');
    return r;
  }

  /** 登录类响应统一翻译：pending / needVerify / token / 报错 */
  private static async toLoginResult(r: AuthResp): Promise<LoginResult> {
    // 旧协议的「等主设备点同意」还留着，1.5.7 已经不用了
    if (r.pending === true) {
      const waiting: LoginResult = {
        pending: true,
        message: r.message !== undefined ? r.message : '等待主设备同意',
        requestId: r.requestId !== undefined ? r.requestId : '',
        requestSecret: r.requestSecret !== undefined ? r.requestSecret : '',
        ownerDeviceName: r.ownerDeviceName !== undefined ? r.ownerDeviceName : '',
        needVerify: false, challengeId: '', question: '', challengeExpiresAt: 0, onlineName: ''
      };
      return waiting;
    }
    if (r.needVerify === true && r.challenge !== undefined) {
      const verify: LoginResult = {
        pending: false,
        message: r.message !== undefined ? r.message : '需要验证',
        requestId: '', requestSecret: '', ownerDeviceName: '',
        needVerify: true,
        challengeId: r.challenge.id,
        question: r.challenge.question,
        challengeExpiresAt: r.challenge.expiresAt,
        onlineName: r.onlineDevice !== undefined ? r.onlineDevice.name : ''
      };
      return verify;
    }
    if (r.token !== undefined && r.token.length > 0) {
      Http.token = r.token;
      await TokenStore.save(TOKEN_KEY, r.token);
      const ok: LoginResult = {
        pending: false, message: '', requestId: '', requestSecret: '', ownerDeviceName: '',
        needVerify: false, challengeId: '', question: '', challengeExpiresAt: 0, onlineName: ''
      };
      return ok;
    }
    throw new Error(r.message !== undefined && r.message.length > 0 ? r.message : '登录失败');
  }

  /** 查绑定申请状态；approved 时会把 token 落到本地 */
  static async requestStatus(requestId: string, secret: string): Promise<RequestStatusResp> {
    const text: string = await Http.get(
      `/api/devices/requests/${encodeURIComponent(requestId)}/status?secret=${encodeURIComponent(secret)}`
    );
    const r: RequestStatusResp = JSON.parse(text) as RequestStatusResp;
    if (r.token.length > 0) {
      Http.token = r.token;
      await TokenStore.save(TOKEN_KEY, r.token);
    }
    return r;
  }

  static async me(): Promise<MeResp> {
    const text: string = await Http.get('/api/auth/me');
    return JSON.parse(text) as MeResp;
  }

  /**
   * 启动时恢复会话：有 token 就验一次。
   *
   * 只有服务端明确判 token 失效（Http 层在 401 / 账号停用时会把 Http.token 清空）才删本地 token。
   * 断网 / 超时 / 5xx 不能删：否则弱网冷启动会把用户的登录态直接抹掉，下次还得重新登录。
   */
  static async restore(): Promise<boolean> {
    const tk: string = await TokenStore.load(TOKEN_KEY);
    if (tk.length === 0) {
      return false;
    }
    Http.token = tk;
    try {
      const r: MeResp = await Api.me();
      return r.ok;
    } catch (e) {
      if (Http.token.length === 0) {
        // Http 层已经清掉内存 token = 明确是 401 / 账号停用，这时才真的删掉持久 token
        await TokenStore.remove(TOKEN_KEY);
      }
      return false;
    }
  }

  static async logout(): Promise<void> {
    Http.token = '';
    await TokenStore.remove(TOKEN_KEY);
  }

  // ---------------- 配置 ----------------

  /** 停留判定阈值，30 分钟拉一次即可；改参数不用发版 */
  static async config(): Promise<StayConfig> {
    const text: string = await Http.get('/api/config');
    const r: ConfigResp = JSON.parse(text) as ConfigResp;
    if (!r.ok) {
      throw new Error(r.message);
    }
    return r.config;
  }

  // ---------------- 位置与行程 ----------------

  static async latest(userId: string): Promise<LatestResp> {
    const text: string = await Http.get(`/api/locations/latest?userId=${encodeURIComponent(userId)}`);
    return JSON.parse(text) as LatestResp;
  }

  static async history(userId: string, start: number, end: number): Promise<HistoryResp> {
    const url: string =
      `/api/locations/history?userId=${encodeURIComponent(userId)}&start=${start}&end=${end}`;
    const text: string = await Http.get(url);
    return JSON.parse(text) as HistoryResp;
  }

  /** 行程缓存：同一 (用户, 时间段) 30 秒内复用，forceRefresh 可绕过 */
  private static tripsCache: Map<string, TripsCacheEntry> = new Map<string, TripsCacheEntry>();

  /** 数据有更新（刚上传/手动刷新）时清掉缓存 */
  static invalidateTrips(): void {
    Api.tripsCache.clear();
  }

  static async trips(userId: string, start: number, end: number,
    forceRefresh: boolean = false): Promise<TripsResp> {
    const key: string = `${userId}_${start}_${end}`;
    const now: number = Date.now();
    const hit: TripsCacheEntry | undefined = Api.tripsCache.get(key);
    if (!forceRefresh && hit !== undefined && hit.data !== undefined &&
        now - hit.at < TRIPS_CACHE_MS) {
      return hit.data;
    }
    const url: string = `/api/trips?userId=${encodeURIComponent(userId)}&start=${start}&end=${end}`;
    const text: string = await Http.get(url);
    const data: TripsResp = JSON.parse(text) as TripsResp;
    const entry: TripsCacheEntry = new TripsCacheEntry();
    entry.at = now;
    entry.data = data;
    // 简单上限，避免长会话里无限增长
    if (Api.tripsCache.size > 32) {
      Api.tripsCache.clear();
    }
    Api.tripsCache.set(key, entry);
    return data;
  }

  /** 上报本机的屏幕使用（亮屏时长/解锁次数；分应用时长鸿蒙拿不到，传空数组） */
  static async uploadUsage(body: UsageUploadBody): Promise<void> {
    const text: string = await Http.post('/api/usage/daily', JSON.stringify(body));
    const r: OkResp = JSON.parse(text) as OkResp;
    if (!r.ok) {
      throw new Error(r.message);
    }
  }

  /** 对方的屏幕使用（安卓上报/本机上鸿蒙上报，按天聚合） */
  static async usageDaily(userId: string, start: string, end: string): Promise<UsageDay[]> {
    const url: string = `/api/usage/daily?userId=${encodeURIComponent(userId)}&start=${start}&end=${end}`;
    const text: string = await Http.get(url);
    const r: UsageResp = JSON.parse(text) as UsageResp;
    return r.days !== undefined ? r.days : [];
  }

  /** 对方的通话统计（安卓端上报） */
  static async callsDaily(userId: string, start: string, end: string): Promise<CallDay[]> {
    const url: string = `/api/calls/daily?userId=${encodeURIComponent(userId)}&start=${start}&end=${end}`;
    const text: string = await Http.get(url);
    const r: CallsResp = JSON.parse(text) as CallsResp;
    return r.days !== undefined ? r.days : [];
  }

  static async deviceStatus(userId: string): Promise<DeviceResp> {
    const text: string = await Http.get(`/api/device/status?userId=${encodeURIComponent(userId)}`);
    return JSON.parse(text) as DeviceResp;
  }

  /** 心跳：服务端按会话绑定的设备记在线，不需要参数 */
  static async postPresence(): Promise<void> {
    await Http.post('/api/presence', '{}');
  }

  /** 对方主设备是否在线 */
  static async presenceOf(userId: string): Promise<PresenceResp> {
    const url: string = `/api/presence?userId=${encodeURIComponent(userId)}`;
    const text: string = await Http.get(url);
    return JSON.parse(text) as PresenceResp;
  }

  static async postDeviceStatus(payload: DeviceStatusPayload): Promise<void> {
    const text: string = await Http.post('/api/device/status', JSON.stringify(payload));
    const r: OkResp = JSON.parse(text) as OkResp;
    if (!r.ok) {
      throw new Error(r.message);
    }
  }

  /** 到达/离开报备。服务端按 id 幂等，重传不会刷屏，还会顺手生成一条聊天消息 */
  static async postStayEvents(events: StayEventRow[]): Promise<number> {
    const payload: StayEventsBody = { events: events };
    const text: string = await Http.post('/api/stay-events', JSON.stringify(payload));
    const r: StayEventsResp = JSON.parse(text) as StayEventsResp;
    if (!r.ok) {
      throw new Error(r.message);
    }
    return r.accepted;
  }

  // ---------------- 个人资料 ----------------

  static async profile(): Promise<ProfileUser> {
    const text: string = await Http.get('/api/profile');
    const r: ProfileResp = JSON.parse(text) as ProfileResp;
    if (!r.ok) {
      throw new Error(r.message);
    }
    return r.user;
  }

  /** 对方公开资料（名字、头像），聊天页气泡用 */
  static async partnerProfile(): Promise<ProfileUser> {
    const text: string = await Http.get('/api/partner/profile');
    const r: ProfileResp = JSON.parse(text) as ProfileResp;
    if (!r.ok) {
      throw new Error(r.message);
    }
    return r.user;
  }

  static async updateProfile(body: ProfileBody): Promise<ProfileUser> {
    const text: string = await Http.put('/api/profile', JSON.stringify(body));
    const r: ProfileResp = JSON.parse(text) as ProfileResp;
    if (!r.ok) {
      throw new Error(r.message.length > 0 ? r.message : '保存失败');
    }
    return r.user;
  }

  static async updateStatus(body: StatusBody): Promise<void> {
    const text: string = await Http.put('/api/profile/status', JSON.stringify(body));
    const r: OkResp = JSON.parse(text) as OkResp;
    if (!r.ok) {
      throw new Error(r.message);
    }
  }

  /** 头像：传 data:image/jpeg;base64,... 的字符串，服务端限制 400000 字符 */
  static async updateAvatar(dataUrl: string): Promise<string> {
    const body: AvatarBody = { avatar: dataUrl };
    const text: string = await Http.put('/api/profile/avatar', JSON.stringify(body));
    const r: AvatarResp = JSON.parse(text) as AvatarResp;
    if (!r.ok) {
      throw new Error(r.message.length > 0 ? r.message : '头像上传失败');
    }
    return r.avatar;
  }

  static async setChatRetention(enabled: boolean): Promise<boolean> {
    const body: ChatRetentionBody = { enabled: enabled };
    const text: string = await Http.put('/api/profile/chat-retention', JSON.stringify(body));
    const r: ChatRetentionResp = JSON.parse(text) as ChatRetentionResp;
    if (!r.ok) {
      throw new Error(r.message);
    }
    return r.chatRetention;
  }

  // ---------------- 多设备 ----------------

  /**
   * 把当前设备登记成会话。
   * 返回新 token（带 sid，后续撤销会话才生效）；`token` 为空表示服务端复用了当前会话。
   * 已有一台主设备在用时服务端会 409（DEVICE_APPROVAL_REQUIRED），调用方按需处理。
   */
  /** 共享设备的展示定位（companion 角色不能走 locations/batch） */
  static async displayLocation(lat: number, lon: number, ts: number, accuracy: number): Promise<void> {
    const body: DisplayLocationBody = { lat: lat, lon: lon, ts: ts, accuracy: accuracy };
    const text: string = await Http.post('/api/devices/display-location', JSON.stringify(body));
    const r: OkResp = JSON.parse(text) as OkResp;
    if (!r.ok) {
      throw new Error(r.message);
    }
  }

  static async registerDevice(deviceId: string, deviceName: string): Promise<RegisterResp> {
    const body: RegisterBody = { deviceId: deviceId, deviceName: deviceName, platform: 'harmony' };
    const text: string = await Http.post('/api/devices/register', JSON.stringify(body));
    const r: RegisterResp = JSON.parse(text) as RegisterResp;
    if (!r.ok) {
      throw new Error(r.message.length > 0 ? r.message : '设备登记失败');
    }
    if (r.token.length > 0) {
      Http.token = r.token;
      await TokenStore.save('token', r.token);
    }
    return r;
  }

  /** 切换主设备：把某台共享设备升为主设备（仅主设备可调用） */
  static async switchPrimary(sessionId: string): Promise<DeviceSession[]> {
    const text: string = await Http.post(
      `/api/devices/${encodeURIComponent(sessionId)}/primary`, '{}');
    const r: SwitchPrimaryResp = JSON.parse(text) as SwitchPrimaryResp;
    if (!r.ok) {
      throw new Error(r.message !== undefined && r.message.length > 0 ? r.message : '切换失败');
    }
    return r.devices;
  }

  static async devices(): Promise<DevicesResp> {
    const text: string = await Http.get('/api/devices');
    return JSON.parse(text) as DevicesResp;
  }

  /**
   * 改本机设备名（服务端 `POST /api/devices/:id/name`，body `{"name":"..."}`）。
   *
   * 该接口在旧服务端上还不存在（会返回 404 接口不存在）。改名是「本地必须先生效」
   * 的操作，所以这里不往外抛错，只返回是否同步成功，由调用方决定要不要走别的通道兜底。
   */
  static async tryRenameDevice(sessionId: string, name: string): Promise<boolean> {
    try {
      const text: string = await Http.post(
        `/api/devices/${encodeURIComponent(sessionId)}/name`, JSON.stringify({ name: name }));
      const r: OkResp = JSON.parse(text) as OkResp;
      return r.ok === true;
    } catch (e) {
      return false;
    }
  }

  static async approveDevice(requestId: string): Promise<void> {
    const text: string = await Http.post(`/api/devices/requests/${requestId}/approve`, '{}');
    const r: OkResp = JSON.parse(text) as OkResp;
    if (!r.ok) {
      throw new Error(r.message);
    }
  }

  static async rejectDevice(requestId: string): Promise<void> {
    const text: string = await Http.post(`/api/devices/requests/${requestId}/reject`, '{}');
    const r: OkResp = JSON.parse(text) as OkResp;
    if (!r.ok) {
      throw new Error(r.message);
    }
  }

  static async revokeDevice(sessionId: string): Promise<void> {
    const text: string = await Http.del(`/api/devices/${sessionId}`);
    const r: OkResp = JSON.parse(text) as OkResp;
    if (!r.ok) {
      throw new Error(r.message);
    }
  }

  static async uploadPoints(points: UploadPoint[], trips: UploadTrip[], stays: UploadStay[]): Promise<UploadResp> {
    const payload: UploadBody = { points: points, trips: trips, stays: stays };
    const text: string = await Http.post('/api/locations/batch', JSON.stringify(payload));
    const r: UploadResp = JSON.parse(text) as UploadResp;
    if (!r.ok) {
      throw new Error(r.message);
    }
    return r;
  }

  // ---------------- 配对与授权 ----------------

  static async pairs(): Promise<Pair[]> {
    const text: string = await Http.get('/api/pairs');
    const r: PairsResp = JSON.parse(text) as PairsResp;
    if (!r.ok) {
      throw new Error(r.message);
    }
    return r.pairs;
  }

  /** 生成 6 位配对码，10 分钟有效；同一人只会保留最新一个 */
  static async createCode(): Promise<CodeResp> {
    const text: string = await Http.post('/api/pairs/code', '{}');
    const r: CodeResp = JSON.parse(text) as CodeResp;
    if (!r.ok) {
      throw new Error(r.message.length > 0 ? r.message : '生成失败');
    }
    return r;
  }

  /** 兑换对方的配对码。失败时服务端会带 404/409/410/400，Http 已把 message 抛出来 */
  static async redeem(code: string): Promise<RedeemPair> {
    const payload: RedeemBody = { code: code };
    const text: string = await Http.post('/api/pairs/redeem', JSON.stringify(payload));
    const r: RedeemResp = JSON.parse(text) as RedeemResp;
    if (!r.ok) {
      throw new Error(r.message.length > 0 ? r.message : '配对失败');
    }
    return r.pair;
  }

  /** 四项授权是「我授权给对方看什么」 */
  static async setConsent(pairId: string, scopes: Consent): Promise<void> {
    const payload: ConsentBody = { scopes: scopes };
    const text: string = await Http.post(`/api/pairs/${pairId}/consent`, JSON.stringify(payload));
    const r: SimpleResp = JSON.parse(text) as SimpleResp;
    if (!r.ok) {
      throw new Error(r.message);
    }
  }

  static async unpair(pairId: string): Promise<void> {
    const text: string = await Http.del(`/api/pairs/${pairId}`);
    const r: SimpleResp = JSON.parse(text) as SimpleResp;
    if (!r.ok) {
      throw new Error(r.message);
    }
  }

  // ---------------- 聊天 ----------------

  /** since > 0 时只拉增量（服务端按 ts 过滤，最多 100 条） */
  static async messages(since: number): Promise<Message[]> {
    const url: string = since > 0 ? `/api/messages?since=${since}` : '/api/messages';
    const text: string = await Http.get(url);
    const r: MessagesResp = JSON.parse(text) as MessagesResp;
    if (!r.ok) {
      throw new Error(r.message);
    }
    return r.messages;
  }

  /** 发消息。id 由客户端生成，保证重发同一条不会变成两条 */
  /** 上传图片/语音：data URI → 服务端返回相对地址 /uploads/xxx.jpg */
  static async uploadFile(dataUri: string): Promise<FileUploadResp> {
    Api.assertUploadable(dataUri);
    const body: FileUploadBody = { data: dataUri };
    const text: string = await Http.post('/api/upload', JSON.stringify(body));
    const r: FileUploadResp = JSON.parse(text) as FileUploadResp;
    if (!r.ok) {
      throw new Error(r.message !== undefined && r.message.length > 0 ? r.message : '上传失败');
    }
    return r;
  }

  /**
   * 上传格式白名单（服务端 1.5.1 不符就 415）。
   *
   * 图片：jpeg/jpg/png/webp/gif（华为相机的 HEIC 在选图时已经转成 JPEG）
   * 语音：wav/x-wav/wave/mp4/m4a/aac（录音固定 AAC-LC in m4a，不会出 opus/amr）
   * 本地先挡一次，错误提示比 415 的返回更直白。
   */
  private static assertUploadable(dataUri: string): void {
    const allowed: string[] = [
      'data:image/jpeg;base64,', 'data:image/jpg;base64,',
      'data:image/png;base64,', 'data:image/webp;base64,', 'data:image/gif;base64,',
      'data:audio/wav;base64,', 'data:audio/x-wav;base64,', 'data:audio/wave;base64,',
      'data:audio/mp4;base64,', 'data:audio/m4a;base64,', 'data:audio/aac;base64,'
    ];
    for (const p of allowed) {
      if (dataUri.startsWith(p)) {
        return;
      }
    }
    throw new Error('不支持的格式：图片用 JPG/PNG/WebP/GIF，语音用 WAV/M4A/AAC');
  }

  static async sendMessage(body: string, kind: string = '', quote?: QuoteRef): Promise<SendResp> {
    const payload: SendBody = { body: body, id: Api.newMessageId() };
    if (kind.length > 0) {
      payload.kind = kind;
    }
    if (quote !== undefined) {
      // 原文冗余一份（服务端也是这么存的）：原消息撤回后引用块仍然读得通
      payload.quoteId = quote.id;
      payload.quoteBody = quote.body.length > 300 ? quote.body.substring(0, 300) : quote.body;
      payload.quoteFrom = quote.from;
    }
    const text: string = await Http.post('/api/messages', JSON.stringify(payload));
    const r: SendResp = JSON.parse(text) as SendResp;
    if (!r.ok) {
      throw new Error(r.message.length > 0 ? r.message : '发送失败');
    }
    return r;
  }

  /**
   * 发一条相册引用（kind='album_ref'）。
   * body 是 JSON，服务端只认 photoIds 非空；封面一起带上，对方气泡不用再请求。
   */
  static async sendAlbumRef(photoIds: string[], cover: string, quote?: QuoteRef): Promise<SendResp> {
    const ref: AlbumRefBody = {
      photoIds: photoIds,
      cover: cover,
      count: photoIds.length
    };
    return await Api.sendMessage(JSON.stringify(ref), 'album_ref', quote);
  }

  /** 轻提示，不落库；服务端 2 秒内只放行一条 */
  static async typing(): Promise<void> {
    try {
      await Http.post('/api/messages/typing', '{}');
    } catch (e) {
      // 输入提示失败不打扰用户
    }
  }

  private static newMessageId(): string {
    const rnd: number = Math.floor(Math.random() * 1e9);
    return `m_${Date.now()}_${rnd}`;
  }

  // ---------------- 共享照片库（/api/album） ----------------

  /** 列表：cursor 翻页（缺省 40 张/页） */
  static async albumList(cursor: string = '', limit: number = 40): Promise<AlbumListResp> {
    let path: string = `/api/album/photos?limit=${limit}`;
    if (cursor.length > 0) {
      path += `&cursor=${encodeURIComponent(cursor)}`;
    }
    const text: string = await Http.get(path);
    return JSON.parse(text) as AlbumListResp;
  }

  /** 详情：照片 + 背面记录 + 浏览次数 */
  static async albumDetail(id: string): Promise<AlbumDetailResp> {
    const text: string = await Http.get(`/api/album/photos/${encodeURIComponent(id)}`);
    return JSON.parse(text) as AlbumDetailResp;
  }

  /**
   * 上传：data URL 直接进相册（不二次压缩，原图 ≤16MB）。
   * 409 不当异常抛：服务端会把「已有那张照片」一起返回，调用方据此提示并跳过去。
   */
  static async albumUpload(dataUri: string, width: number, height: number): Promise<AlbumUploadResp> {
    Api.assertUploadable(dataUri);
    const body: AlbumUploadBody = { data: dataUri, width: width, height: height };
    const text: string = await Http.post('/api/album/photos', JSON.stringify(body), [409]);
    return JSON.parse(text) as AlbumUploadResp;
  }

  /** 背面写一条记录 */
  static async albumAddRecord(photoId: string, body: string): Promise<AlbumRecordResp> {
    const text: string = await Http.post(
      `/api/album/photos/${encodeURIComponent(photoId)}/records`,
      JSON.stringify({ body: body })
    );
    return JSON.parse(text) as AlbumRecordResp;
  }

  /** 删自己的记录 */
  static async albumDelRecord(photoId: string, recordId: string): Promise<OkResp> {
    const text: string = await Http.del(
      `/api/album/photos/${encodeURIComponent(photoId)}/records/${encodeURIComponent(recordId)}`
    );
    return JSON.parse(text) as OkResp;
  }

  /** 上报「我看了一次」 */
  static async albumView(photoId: string): Promise<AlbumViewResp> {
    const text: string = await Http.post(`/api/album/photos/${encodeURIComponent(photoId)}/view`, '{}');
    return JSON.parse(text) as AlbumViewResp;
  }

  /** 发起删除（等对方确认） */
  static async albumRequestDelete(photoId: string): Promise<AlbumDeleteResp> {
    const text: string = await Http.post(
      `/api/album/photos/${encodeURIComponent(photoId)}/delete-request`, '{}'
    );
    return JSON.parse(text) as AlbumDeleteResp;
  }

  /** 同意 / 拒绝删除请求 */
  static async albumRespondDelete(requestId: string, approve: boolean): Promise<AlbumDeleteResp> {
    const text: string = await Http.post(
      `/api/album/delete-requests/${encodeURIComponent(requestId)}/respond`,
      JSON.stringify({ approve: approve })
    );
    return JSON.parse(text) as AlbumDeleteResp;
  }

  /** 撤销我发起的删除请求 */
  static async albumCancelDelete(requestId: string): Promise<AlbumDeleteResp> {
    const text: string = await Http.post(
      `/api/album/delete-requests/${encodeURIComponent(requestId)}/cancel`, '{}'
    );
    return JSON.parse(text) as AlbumDeleteResp;
  }

  /** 待我处理的删除请求（启动/进入相册时拉一次，弥补离线漏掉的推送） */
  static async albumPendingDeletes(): Promise<AlbumPendingResp> {
    const text: string = await Http.get('/api/album/delete-requests/pending');
    return JSON.parse(text) as AlbumPendingResp;
  }
}
