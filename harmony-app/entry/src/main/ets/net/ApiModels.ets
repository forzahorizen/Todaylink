/**
 * 与服务端 DTO 一一对应的类型。
 *
 * 字段名以服务端 toDto 映射为准（server/src/routes.ts），不要凭客户端命名习惯改。
 * ArkTS 里 JSON.parse 不会自动套类型，所以每个响应都必须显式断言。
 */

export interface User {
  id: string;
  account: string;
  name: string;
}

export interface LoginBody {
  account: string;
  password: string;
  /** 带上设备标识，服务端才能判断是不是换设备登录（1.5.7 起换设备要过人机验证） */
  deviceId: string;
  deviceName: string;
  platform: string;
}

/**
 * 换设备登录的第二枪：POST /api/auth/login/verify。
 * 服务端用 `Number(body.answer) !== challenge.answer` 严格比对，answer 必须是数字。
 */
export interface LoginVerifyBody {
  account: string;
  password: string;
  deviceId: string;
  deviceName: string;
  platform: string;
  challengeId: string;
  answer: number;
}

/** 服务端 1.5.7 的「换设备人机验证」：登录返回一道算术题，答对才给 token */
export interface LoginChallenge {
  id: string;
  question: string;
  expiresAt: number;
}

export interface OnlineDevice {
  name: string;
  platform: string;
  lastSeenAt: number;
}

export interface AuthResp {
  ok: boolean;
  token: string;
  user: User;
  message: string;
  /** 第二台设备登录时服务端不直接给 token，而是返回待审批 */
  pending: boolean;
  requestId: string;
  requestSecret: string;
  ownerDeviceName: string;
  expiresAt: number;
  /** 1.5.7 起：需要先答对 challenge 才能登录 */
  needVerify?: boolean;
  challenge?: LoginChallenge;
  onlineDevice?: OnlineDevice;
}

export interface LoginResult {
  pending: boolean;
  message: string;
  requestId: string;
  requestSecret: string;
  ownerDeviceName: string;
  /** needVerify=true 时带题目，答完带 challengeId + answer 重发登录 */
  needVerify: boolean;
  challengeId: string;
  question: string;
  challengeExpiresAt: number;
  onlineName: string;
}

export interface RequestStatusResp {
  ok: boolean;
  status: string;
  token: string;
  message: string;
}

export interface MeResp {
  ok: boolean;
  user: User;
  message: string;
}

/** 定位点，对应服务端 pointDto */
export interface Point {
  id: string;
  ts: number;
  lat: number;
  lon: number;
  accuracy: number;
  speed: number;
  bearing: number;
  provider: string;
  steps: number;
  moving: boolean;
}

export interface LatestResp {
  ok: boolean;
  point: Point | null;
  message: string;
}

export interface HistoryResp {
  ok: boolean;
  points: Point[];
  message: string;
}

/** 行程，对应 tripDto */
export interface Trip {
  id: string;
  startTs: number;
  endTs: number;
  distanceM: number;
  durationMs: number;
  mode: string;
  polyline: string;
}

/** 停留点，对应 stayDto */
export interface Stay {
  id: string;
  arrivalTs: number;
  departureTs: number;
  lat: number;
  lon: number;
  radiusM: number;
  address: string;
}

export interface TripsResp {
  ok: boolean;
  trips: Trip[];
  stays: Stay[];
  message: string;
}

/** 设备状态，对应 deviceDto（部分字段可选） */
export interface DeviceStatus {
  ts: number;
  deviceId: string;
  deviceName: string;
  battery: number;
  charging: boolean;
  network: string;
  dataTodayBytes: number;
  dataMonthBytes: number;
  storageFreeBytes: number;
  storageTotalBytes: number;
  brand: string;
  model: string;
  soc: string;
  uptimeMs: number;
  screenW: number;
  screenH: number;
  batteryTemp: number;
  // 蜂窝详情（服务端 1.0.15 起）
  cellularActive?: boolean;
  cellularOperator?: string;
  cellularPlmn?: string;
  cellularNetworkType?: string;
  cellularSignalDbm?: number;
  cellularSignalLevel?: number;
  cellularRoaming?: boolean;
  cellularSimState?: string;
  cellularSimOperator?: string;
  /** 正在用哪张卡（0/1），未知 -1 */
  cellularSimSlot?: number;
}

export interface DeviceResp {
  ok: boolean;
  status: DeviceStatus | null;
  devices: DeviceStatus[];
  message: string;
}

/** 停留/离开判定阈值，服务端下发，客户端不许写死 */
export interface StayConfig {
  maxAccuracyM: number;
  stayRadiusM: number;
  leaveRadiusM: number;
  minStayMs: number;
  graceMs: number;
  maxGapMs: number;
  autoReportStayMs: number;
  minMoveSteps: number;
  moveDistanceM: number;
  idleMs: number;
  moveSpeedMs: number;
  moveStepsPerSample: number;
}

export interface ConfigResp {
  ok: boolean;
  config: StayConfig;
  message: string;
}

/** /api/health 的 features：服务端 1.5.0 起下发 */
export interface HealthFeatures {
  smsLogin?: boolean;
}

export interface HealthResp {
  ok: boolean;
  service: string;
  version: string;
  proto: number;
  /** 能力位（旧服务端没有这个字段） */
  features?: HealthFeatures;
  /** 分发站前缀，形如 https://dfwce.cn/dl/android；旧服务端没有 */
  updateBase?: string;
}

/** 批量上传的请求体，字段名对齐 /api/locations/batch 的入参 */
export interface UploadPoint {
  /**
   * 稳定 id：服务端用 `INSERT OR IGNORE`，没 id 时兜底生成 uuid，
   * 同一坐标重复上传会变成两条不同记录。带上由 ts+坐标 拼出的 id 才能真正去重。
   */
  id: string;
  ts: number;
  lat: number;
  lon: number;
  accuracy: number;
  speed: number;
  bearing: number;
  provider: string;
  steps: number;
  moving: boolean;
}

export interface UploadBody {
  points: UploadPoint[];
  trips: UploadTrip[];
  stays: UploadStay[];
}

export interface UploadResp {
  ok: boolean;
  accepted: number;
  /** 服务端判为跳飞（位移速度 > 70 m/s）而丢弃的条数；只用于展示/排障，不要重传 */
  dropped?: number;
  message: string;
}

// ---------------- 配对 ----------------

export interface Consent {
  location: boolean;
  device: boolean;
  usage: boolean;
  calls: boolean;
}

export interface Pair {
  id: string;
  /** 'guardian' = 我是守护方；'ward' = 我是被守护方 */
  role: string;
  createdAt: number;
  partner: User;
  myConsent: Consent;
  partnerConsent: Consent;
}

export interface PairsResp {
  ok: boolean;
  pairs: Pair[];
  message: string;
}

export interface CodeResp {
  ok: boolean;
  code: string;
  expiresAt: number;
  message: string;
}

export interface RedeemBody {
  code: string;
}

export interface RedeemPair {
  id: string;
  partnerId: string;
  role: string;
}

export interface RedeemResp {
  ok: boolean;
  pair: RedeemPair;
  message: string;
}

export interface ConsentBody {
  scopes: Consent;
}

export interface SimpleResp {
  ok: boolean;
  message: string;
}

// ---------------- 聊天 ----------------

export interface Message {
  id: string;
  from: string;
  to: string;
  body: string;
  ts: number;
  /** 服务端算好的「这条是不是我发的」 */
  mine: boolean;
  kind: string;
  /** 引用回复：被引用消息的 id / 原文摘要 / 原发送者 userId */
  quoteId?: string;
  quoteBody?: string;
  quoteFrom?: string;
  /** 语音时长（毫秒），0 = 未知（老数据 / 解析失败） */
  durationMs?: number;
  /** 撤回时间戳（毫秒），0 = 未撤回 */
  recalledAt?: number;
}

export interface MessagesResp {
  ok: boolean;
  messages: Message[];
  message: string;
}

/** 引用回复要带的三样东西，服务端存 quote_id / quote_body / quote_from */
export interface QuoteRef {
  /** 被引用消息 id */
  id: string;
  /** 原文摘要（服务端上限 300 字，超长自己先截） */
  body: string;
  /** 原发送者 userId */
  from: string;
}

export interface SendBody {
  /** '' = 文字；image / sticker / voice / album_ref = 媒体与引用 */
  kind?: string;
  body: string;
  /** 客户端自带 id：离线补发要用同一个 id，否则会变成两条 */
  id: string;
  quoteId?: string;
  quoteBody?: string;
  quoteFrom?: string;
}

/**
 * kind='album_ref'（相册库引用）的 body 解析结果。
 *
 * 服务端只硬性校验 photoIds 是非空数组，封面和数量是客户端约定：
 * 带上封面能在不请求接口的情况下直接把缩略图铺出来，数量用来显示「共 N 张」。
 */
export interface AlbumRefBody {
  photoIds: string[];
  /** 首图相对地址（/uploads/xxx.jpg），用于气泡里的封面 */
  cover?: string;
  /**
   * 旧版本客户端写封面用的字段（对应消息 id 以 local_ 开头的老消息）。
   * 只读不写：解析时并进 cover，统一后面的判断，别让老消息丢封面。
   */
  coverUrl?: string;
  /** 总张数，缺失时按 photoIds.length */
  count?: number;
}

export interface SendResp {
  ok: boolean;
  id: string;
  ts: number;
  ephemeral: boolean;
  message: string;
}

export interface OkResp {
  ok: boolean;
  message: string;
}

// 批量上传里的行程 / 停留（服务端按 id INSERT OR REPLACE，重传幂等）
export interface UploadTrip {
  id: string;
  startTs: number;
  endTs: number;
  distanceM: number;
  durationMs: number;
  mode: string;
  polyline: string;
}

export interface UploadStay {
  id: string;
  arrivalTs: number;
  departureTs: number;
  lat: number;
  lon: number;
  radiusM: number;
  address: string;
}

// 设备状态上报（服务端字段名以 device/status 的入参为准）
export interface DeviceStatusPayload {
  deviceId: string;
  deviceName: string;
  battery: number;
  charging: boolean;
  network: string;
  storageFreeBytes: number;
  storageTotalBytes: number;
  brand: string;
  model: string;
  soc: string;
  uptimeMs: number;
  batteryTemp: number;
  screenW: number;
  screenH: number;
  // 蜂窝详情：服务端 1.0.15 起独立成列，wifi 侧不受影响
  cellularActive?: boolean;
  cellularOperator?: string;
  cellularPlmn?: string;
  cellularNetworkType?: string;
  cellularSignalDbm?: number;
  cellularSignalLevel?: number;
  cellularRoaming?: boolean;
  cellularSimState?: string;
  cellularSimOperator?: string;
  /** 正在用哪张卡（0/1），未知 -1 */
  cellularSimSlot?: number;
}

// 停留/离开报备事件（服务端会据此生成一条聊天消息）
export interface StayEventRow {
  id: string;
  kind: string;
  ts: number;
  stayKey: string;
  lat: number;
  lon: number;
  radiusM: number;
  address: string;
  durationMs: number;
  reason: string;
}

export interface StayEventsBody {
  events: StayEventRow[];
}

export interface StayEventsResp {
  ok: boolean;
  accepted: number;
  notified: number;
  message: string;
}

export interface ProfileUser {
  id: string;
  name: string;
  account: string;
  handle: string;
  avatar: string;
  gender: string;
  region: string;
  bio: string;
  statusText: string;
  statusBg: string;
  statusExpiresAt: number;
  chatRetention: boolean;
}

export interface ProfileResp {
  ok: boolean;
  user: ProfileUser;
  message: string;
}

export interface ProfileBody {
  name: string;
  gender: string;
  region: string;
  bio: string;
}

export interface StatusBody {
  text: string;
  bg: string;
  expiresAt: number;
}

export interface ChatRetentionBody {
  enabled: boolean;
}

export interface ChatRetentionResp {
  ok: boolean;
  chatRetention: boolean;
  message: string;
}

// ---------------- 多设备 ----------------

export interface DeviceSession {
  id: string;
  deviceId: string;
  deviceName: string;
  platform: string;
  /** owner = 主设备；guest = 申请共享的设备 */
  role: string;
  createdAt: number;
  lastSeenAt: number;
  /** 本机自定义备注名（存在 preferences，不上传） */
  alias?: string;
  /** 服务端返回的设备自定义名（设备自己改的名字，全账号可见）。老服务端不返回该字段 */
  customName?: string;
}

export interface DeviceRequest {
  id: string;
  deviceId: string;
  deviceName: string;
  platform: string;
  createdAt: number;
  expiresAt: number;
}

export interface DevicesResp {
  ok: boolean;
  devices: DeviceSession[];
  requests: DeviceRequest[];
  message: string;
}

export interface RegisterBody {
  deviceId: string;
  deviceName: string;
  platform: string;
}

export interface RegisterResp {
  ok: boolean;
  token: string;
  deviceRole: string;
  message: string;
}

export interface AvatarBody {
  avatar: string;
}

export interface AvatarResp {
  ok: boolean;
  avatar: string;
  message: string;
}


/** 对方上报的单日屏幕使用（服务端 /usage/daily） */
export interface UsageApp {
  package: string;
  appName: string;
  totalMs: number;
}

export interface UsageDay {
  date: string;
  unlockCount: number;
  screenOnMs: number;
  apps: UsageApp[];
}

export interface UsageResp {
  ok: boolean;
  days: UsageDay[];
}

/** 对方上报的单日通话统计（服务端 /calls/daily） */
export interface CallDay {
  date: string;
  incoming: number;
  outgoing: number;
  missed: number;
  totalDurationMs: number;
}

export interface CallsResp {
  ok: boolean;
  days: CallDay[];
}


/** 上报给 /api/usage/daily 的请求体 */
export interface UsageUploadBody {
  date: string;
  deviceId: string;
  deviceName: string;
  unlockCount: number;
  screenOnMs: number;
  apps: UsageApp[];
}


/** 共享设备展示定位 */
export interface DisplayLocationBody {
  lat: number;
  lon: number;
  ts: number;
  accuracy: number;
}


/** GET /api/presence 返回（对方主设备是否在线） */
export interface PresenceResp {
  ok: boolean;
  lastSeen: number;
  online: boolean;
  /** -1 表示从未上报 */
  silentMinutes: number;
}


/** POST /api/devices/:id/primary 的返回 */
export interface SwitchPrimaryResp {
  ok: boolean;
  message: string;
  devices: DeviceSession[];
}


/** 发送图片消息 */
export interface SendImageBody {
  data: string;
  ts: number;
}

export interface SendImageResp {
  ok: boolean;
  message: string;
  id: string;
  ts: number;
  /** 服务端把图片存成文件后返回的可访问地址；为空表示只存了 base64 */
  url: string;
}


// ---------------- 文件上传（图片/语音） ----------------

export interface FileUploadBody {
  data: string;
}

export interface FileUploadResp {
  ok: boolean;
  message: string;
  /** 相对地址，如 /uploads/xxx.jpg */
  url: string;
  bytes: number;
}

// ---------------- 共享照片库（服务端 /api/album，契约见 dist/album.js） ----------------

/** 待确认的删除请求（照片列表里内嵌的那份精简形态） */
export interface AlbumPendingDelete {
  requestId: string;
  requesterId: string;
  requestedAt: number;
}

export interface AlbumPhoto {
  id: string;
  /** 相对地址 /uploads/album/xxx.jpg；已删除时为空串 */
  url: string;
  mime: string;
  width: number;
  height: number;
  sizeBytes: number;
  uploaderId: string;
  createdAt: number;
  /** active | pending_delete | deleted */
  state: string;
  recordCount: number;
  pendingDelete: AlbumPendingDelete | null;
}

export interface AlbumRecord {
  id: string;
  authorId: string;
  body: string;
  createdAt: number;
}

export interface AlbumViewEvent {
  viewerId: string;
  at: number;
  ordinal: number;
  mine: boolean;
}

export interface AlbumViewSummary {
  mine: number;
  partner: number;
  recent: AlbumViewEvent[];
}

export interface AlbumListResp {
  ok: boolean;
  photos: AlbumPhoto[];
  nextCursor: string | null;
}

export interface AlbumDetailResp {
  ok: boolean;
  photo: AlbumPhoto;
  records: AlbumRecord[];
  views: AlbumViewSummary;
}

export interface AlbumUploadBody {
  data: string;
  width: number;
  height: number;
}

export interface AlbumUploadResp {
  ok: boolean;
  /** 仅失败时返回：ALBUM_DUPLICATE = 同内容已在相册 */
  code?: string;
  message?: string;
  /** 成功时是新照片；重复时是已有那张（并发兜底分支下可能为 null） */
  photo: AlbumPhoto | null;
}

export interface AlbumRecordResp {
  ok: boolean;
  record: AlbumRecord;
}

export interface AlbumViewResp {
  ok: boolean;
  views: AlbumViewSummary;
}

/** 删除请求 DTO（发起/同意/拒绝/撤销响应里都带） */
export interface AlbumDeleteRequest {
  id: string;
  photoId: string;
  requesterId: string;
  responderId: string;
  status: string;
  createdAt: number;
  respondedAt: number;
}

export interface AlbumDeleteResp {
  ok: boolean;
  code: string;
  request: AlbumDeleteRequest;
  photo: AlbumPhoto;
}

export interface AlbumPendingItem extends AlbumDeleteRequest {
  /** 这条是不是我发起的（我发起的只能撤销，对方发起的能同意/拒绝） */
  mine: boolean;
}

export interface AlbumPendingResp {
  ok: boolean;
  requests: AlbumPendingItem[];
}
