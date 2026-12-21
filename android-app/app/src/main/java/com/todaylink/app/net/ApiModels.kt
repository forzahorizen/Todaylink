package com.todaylink.app.net

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ApiUser(
    val id: String = "",
    val account: String = "",
    val name: String = "",
)

@Serializable
data class ConsentDto(
    val location: Boolean = false,
    val device: Boolean = false,
    val usage: Boolean = false,
    val calls: Boolean = false,
)

@Serializable
data class PairInfo(
    val id: String = "",
    val role: String = "",
    val partner: ApiUser? = null,
    val myConsent: ConsentDto = ConsentDto(),
    val partnerConsent: ConsentDto = ConsentDto(),
    val createdAt: Long = 0L,
)

@Serializable
data class AuthResponse(
    val ok: Boolean = false,
    val token: String = "",
    val user: ApiUser? = null,
    val message: String = "",
    /** 账号已在别的手机上登录：本次不签令牌，而是生成一条绑定申请 */
    val pending: Boolean = false,
    val requestId: String = "",
    /** 只发给发起申请的手机，用来轮询审批结果 */
    val requestSecret: String = "",
    val expiresAt: Long = 0L,
    val ownerDeviceName: String = "",
    /** owner = 主设备；companion = 共享查看设备 */
    val deviceRole: String = "owner",
    val device: DeviceSessionDto? = null,
    /*
     * 1.1.0：单设备在线。
     * 账号正在另一台手机上用时返回 needVerify + 一道服务端生成的算术题，
     * 答对后才签令牌，签完立刻把原来那台踢下线。
     */
    val needVerify: Boolean = false,
    val challenge: LoginChallengeDto? = null,
    val onlineDevice: OnlineDeviceDto? = null,
    /** 本次接手踢掉了几台（成功时才有） */
    val kicked: List<String> = emptyList(),
)

@Serializable
data class LoginChallengeDto(
    val id: String = "",
    /** 形如「42 + 17 = ?」 */
    val question: String = "",
    val expiresAt: Long = 0L,
)

@Serializable
data class OnlineDeviceDto(
    val name: String = "",
    val platform: String = "android",
    val lastSeenAt: Long = 0L,
)

/** 一台登录过的手机 */
@Serializable
data class DeviceSessionDto(
    val id: String = "",
    val deviceId: String = "",
    val deviceName: String = "",
    val platform: String = "android",
    val role: String = "owner",
    val createdAt: Long = 0L,
    val lastSeenAt: Long = 0L,
    /** 1.1.0：active / revoked —— 历史登录设备列表靠它区分当前设备与已退出 */
    val status: String = "active",
    val revokedAt: Long = 0L,
    /** 仅共享设备可开启「自身定位展示」，主设备恒为 false */
    val shareLocation: Boolean = false,
)

/**
 * 共享设备「当前定位」栏的展示点。
 * 存在独立的 device_display_locations 表里，不进定位点与轨迹，仅作展示。
 */
@Serializable
data class DisplayLocationDto(
    val ts: Long = 0L,
    val lat: Double = 0.0,
    val lon: Double = 0.0,
    val accuracy: Double = 0.0,
    val provider: String = "",
)

/** GET /api/devices/:id/location */
@Serializable
data class DeviceLocationResponse(
    val ok: Boolean = false,
    val point: DisplayLocationDto? = null,
    val message: String = "",
)

/** POST /api/devices/:id/primary */
@Serializable
data class PrimarySwitchResponse(
    val ok: Boolean = false,
    val primary: DeviceSessionDto? = null,
    val devices: List<DeviceSessionDto> = emptyList(),
    val message: String = "",
)

/** 等待主设备审批的绑定申请 */
@Serializable
data class DeviceRequestDto(
    val id: String = "",
    val deviceId: String = "",
    val deviceName: String = "",
    val platform: String = "android",
    val createdAt: Long = 0L,
    val expiresAt: Long = 0L,
)

@Serializable
data class DevicesResponse(
    val ok: Boolean = false,
    val currentSessionId: String = "",
    val devices: List<DeviceSessionDto> = emptyList(),
    val requests: List<DeviceRequestDto> = emptyList(),
    val message: String = "",
)

/** 老令牌升级成会话令牌（1.0.5 升级到 1.0.6 时用，不需要重新输密码） */
@Serializable
data class RegisterDeviceResponse(
    val ok: Boolean = false,
    val token: String = "",
    val deviceRole: String = "owner",
    val device: DeviceSessionDto? = null,
    val message: String = "",
)

/** 申请方轮询：approved 时会带 token */
@Serializable
data class DeviceRequestStatusResponse(
    val ok: Boolean = false,
    val status: String = "pending",
    val token: String = "",
    val user: ApiUser? = null,
    val deviceRole: String = "companion",
    val device: DeviceSessionDto? = null,
    val message: String = "",
)

@Serializable
data class MeResponse(
    val ok: Boolean = false,
    val user: ApiUser? = null,
    val message: String = "",
    val deviceRole: String = "owner",
    val device: DeviceSessionDto? = null,
)

@Serializable
data class PairsResponse(
    val ok: Boolean = false,
    val pairs: List<PairInfo> = emptyList(),
    val message: String = "",
)

@Serializable
data class CodeResponse(
    val ok: Boolean = false,
    val code: String = "",
    val expiresAt: Long = 0L,
    val message: String = "",
)

@Serializable
data class PairRef(
    val id: String = "",
    val partnerId: String = "",
    val role: String = "",
)

@Serializable
data class RedeemResponse(
    val ok: Boolean = false,
    val pair: PairRef? = null,
    val message: String = "",
)

@Serializable
data class RegisterRequest(
    val account: String,
    val password: String,
    val name: String,
    /** 1.2.0：手机号注册的短信验证码。服务端 REGISTER_REQUIRE_SMS=0 时可留空 */
    val smsCode: String = "",
)

/** 1.2.0：请求发送短信验证码；purpose=login 时为登录发码（1.3.0） */
@Serializable
data class SmsCodeRequest(
    val phone: String,
    val purpose: String = "login",
)

/** 1.3.0：验证码登录（手机号 + 短信验证码，不需要密码） */
@Serializable
data class LoginSmsRequest(
    val phone: String,
    val code: String,
    val deviceId: String = "",
    val deviceName: String = "",
    val platform: String = "android",
)

@Serializable
data class SmsCodeResponse(
    val ok: Boolean = false,
    val cooldownSec: Int = 60,
    val expiresInSec: Int = 300,
    val message: String = "",
)

@Serializable
data class LoginRequest(
    val account: String,
    val password: String,
    /** 本机稳定 ID：服务端靠它判断「是不是同一台手机」，缺了会退化成老版单设备登录 */
    val deviceId: String = "",
    /** 机型名，原手机审批时用来认出是哪台设备 */
    val deviceName: String = "",
    val platform: String = "android",
)

@Serializable
data class RedeemRequest(
    val code: String,
)

@Serializable
data class ConsentRequest(
    val scopes: ConsentDto,
)

@Serializable
data class PointDto(
    val id: String = "",
    val ts: Long = 0L,
    val lat: Double = 0.0,
    val lon: Double = 0.0,
    val accuracy: Float = 0f,
    val speed: Float = 0f,
    val bearing: Float = 0f,
    val provider: String = "",
    val steps: Int = -1,
    val moving: Boolean = true,
)

@Serializable
data class TripDto(
    val id: String = "",
    val startTs: Long = 0L,
    val endTs: Long = 0L,
    val distanceM: Double = 0.0,
    val durationMs: Long = 0L,
    val mode: String = "unknown",
    val polyline: String = "",
)

@Serializable
data class StayDto(
    val id: String = "",
    val arrivalTs: Long = 0L,
    val departureTs: Long = 0L,
    val lat: Double = 0.0,
    val lon: Double = 0.0,
    val radiusM: Double = 0.0,
    val address: String = "",
)

@Serializable
data class BatchRequest(
    val points: List<PointDto> = emptyList(),
    val trips: List<TripDto> = emptyList(),
    val stays: List<StayDto> = emptyList(),
)

@Serializable
data class BasicResponse(
    val ok: Boolean = false,
    val accepted: Int = 0,
    val message: String = "",
)

/* ─────────────── 到达 / 离开事件（在线判定） ─────────────── */

/**
 * 一条判定事件。
 *
 * 服务端拿到 arrived 时会顺手给对方发一条 `kind=stay` 的系统消息，
 * 所以客户端只负责上报，不用自己拼消息 —— 谁发的、发给谁由服务端按配对关系算，
 * 避免客户端伪造「替别人发消息」。
 */
@Serializable
data class StayEventDto(
    val id: String = "",
    val ts: Long = 0L,
    /** arrived / departed */
    val kind: String = "",
    val stayKey: String = "",
    val lat: Double = 0.0,
    val lon: Double = 0.0,
    val radiusM: Double = 0.0,
    val address: String = "",
    val durationMs: Long = 0L,
    val reason: String = "",
)

@Serializable
data class StayEventsRequest(
    val events: List<StayEventDto> = emptyList(),
)

/**
 * 服务端下发的判定阈值。
 *
 * 全部字段都带默认值：老服务端不返回某个字段时，客户端用 `StayConfig` 的默认值，
 * 不会因为多一个/少一个字段就解析失败。
 */
@Serializable
data class AppConfigDto(
    val maxAccuracyM: Float = 0f,
    val stayRadiusM: Double = 0.0,
    val leaveRadiusM: Double = 0.0,
    val minStayMs: Long = 0L,
    val graceMs: Long = 0L,
    val maxGapMs: Long = 0L,
    val autoReportStayMs: Long = 0L,
    /** 到达前必须先「真的移动过」，阈值也走服务端下发 */
    val minMoveSteps: Int = 0,
    val moveDistanceM: Double = 0.0,
    val idleMs: Long = 0L,
    val moveSpeedMs: Float = 0f,
    val moveStepsPerSample: Int = 0,
)

@Serializable
data class AppConfigResponse(
    val ok: Boolean = false,
    val config: AppConfigDto = AppConfigDto(),
)

/** /api/health：服务端版本与运行时长，用于「两侧版本一致性」检查 */
@Serializable
data class HealthResponse(
    val ok: Boolean = false,
    val service: String = "",
    val version: String = "",
    val uptimeSec: Long = 0,
    /** 协议版本；老服务端（1.0.6 及以前）不返回，为 0 时退回主次版本号比较 */
    val proto: Int = 0,
    /**
     * 1.5.0：服务端能力位。老服务端不返回该字段 → null，
     * 客户端按「不支持」处理（比如不显示验证码登录）。
     */
    val features: HealthFeatures? = null,
    /**
     * 1.5.0：安装包分发基地址，由服务端下发。
     * 空串 = 该服务器不做应用内更新，客户端就不检查。
     */
    val updateBase: String = "",
)

@Serializable
data class HealthFeatures(
    /** 短信验证码登录是否可用（服务端没配模板 / 关掉通道时为 false） */
    val smsLogin: Boolean = false,
    /**
     * 相册库是否可用（服务端 M1 起为 true）。
     * 老服务端不返回该字段 → false，客户端据此把「相册」整块隐藏，
     * 而不是让用户点进去看到 404。
     */
    val album: Boolean = false,
    /** 1.6.7：设备主动上报的后台运行稳定性小时桶 */
    val runtimeHealth: Boolean = false,
)

/** 聊天消息 */
@Serializable
data class ChatMessageDto(
    val id: String = "",
    val from: String = "",
    val to: String = "",
    val body: String = "",
    val ts: Long = 0L,
    val mine: Boolean = false,
    /**
     * 消息种类。空串 = 普通文字（老服务端不返回该字段，反序列化成空串，行为不变）；
     * `stay` = 到达/离开的自动报备卡片，客户端渲染成居中的小条而不是聊天气泡。
     */
    val kind: String = "",
    /** 本地乐观消息：已上屏、还没收到服务端回执（只在本机有值，服务端不返回该字段） */
    val pending: Boolean = false,
    /** 发送失败、留在本地等同步（同样只在本机有值） */
    val failed: Boolean = false,
    /*
     * 1.1.0 引用 / 撤回。
     * quoteBody 是冗余存下来的原文 —— 原消息撤回后引用块还要读得通。
     */
    val quoteId: String = "",
    val quoteBody: String = "",
    val quoteFrom: String = "",
    /** >0 = 已撤回（值是撤回时间） */
    val recalledAt: Long = 0L,
    /** 语音消息时长（毫秒）；非语音恒为 0 */
    val durationMs: Long = 0L,
)

/**
 * 消息摘要：通知栏、引用条、会话预览共用。
 *
 * 语音的 body 是 `/uploads/xxx.wav`，直接拿去当通知正文会把一串路径推给用户；
 * 这里写成「语音6s」——一眼知道是语音、也知道多长。
 */
fun ChatMessageDto.preview(): String = when (kind) {
    "image" -> "[图片]"
    "sticker" -> "[表情]"
    "voice" -> "语音${(durationMs / 1000L).coerceAtLeast(1L)}s"
    "stay" -> "[位置报备]"
    else -> body.replace("\n", " ").take(60)
}

@Serializable
data class MessagesResponse(
    val ok: Boolean = false,
    val messages: List<ChatMessageDto> = emptyList(),
)

@Serializable
data class SendMessageResponse(
    val ok: Boolean = false,
    val id: String = "",
    val ts: Long = 0L,
)

/** /api/presence：对方最后一次心跳/位置时间 */
@Serializable
data class PresenceResponse(
    val ok: Boolean = false,
    val lastSeen: Long = 0L,
    /**
     * 服务端判定的在线状态。
     * null = 老服务端（1.0.6 及以前）没有这个字段，此时不能默认「在线」，
     * 否则服务端补丁没部署的那段时间里失联提醒永远不会触发。
     * 交给 [resolvedOnline] 用 lastSeen 本地兜底。
     */
    val online: Boolean? = null,
    /** 静默分钟数；-1 表示服务端没给（老版本）或对方从没有上报过 */
    val silentMinutes: Int = -1,
) {
    /**
     * 最终是否在线。
     * 服务端给了就用服务端的（阈值统一在服务端，避免两端算出不同结论）；
     * 没给就用和服务端一致的 12 分钟阈值自己算。
     * 对方从没上报过（lastSeen<=0）视为在线——新配对的两台手机不该互相报警。
     */
    fun resolvedOnline(now: Long = System.currentTimeMillis()): Boolean {
        online?.let { return it }
        if (lastSeen <= 0L) return true
        return now - lastSeen <= OFFLINE_AFTER_MS
    }

    /** 最终静默分钟数；-1 表示「从未上报」或无法判断 */
    fun resolvedSilentMinutes(now: Long = System.currentTimeMillis()): Int {
        if (silentMinutes >= 0) return silentMinutes
        if (lastSeen <= 0L) return -1
        return ((now - lastSeen).coerceAtLeast(0L) / 60_000L).toInt()
    }

    companion object {
        /** 与服务端 alive.ts 的 OFFLINE_AFTER_MS 保持一致 */
        const val OFFLINE_AFTER_MS = 12 * 60_000L
    }
}

@Serializable
data class LatestPointResponse(
    val ok: Boolean = false,
    val point: PointDto? = null,
    val message: String = "",
)

@Serializable
data class HistoryResponse(
    val ok: Boolean = false,
    val points: List<PointDto> = emptyList(),
    val message: String = "",
)

@Serializable
data class TripsResponse(
    val ok: Boolean = false,
    val trips: List<TripDto> = emptyList(),
    val stays: List<StayDto> = emptyList(),
    val message: String = "",
)

@Serializable
data class DeviceStatusDto(
    val ts: Long = 0L,
    val battery: Int = -1,
    val charging: Boolean = false,
    val network: String = "",
    val dataTodayBytes: Long = 0L,
    val dataMonthBytes: Long = 0L,
    val storageFreeBytes: Long = 0L,
    // 手机状态详情
    val screenBrightness: Int = -1,
    val volume: Int = -1,
    val bluetooth: Boolean = false,
    val powerSave: Boolean = false,
    val cpuName: String = "",
    val cpuCores: Int = 0,
    val storageTotalBytes: Long = 0L,
    val ipAddress: String = "",
    /**
     * 1.1.11：对方设备的公网出口 IP（服务端在鉴权请求里记录，密文落库，按 device 授权下发）。
     * 与 [ipAddress] 不是一回事：那个是网卡内网地址（10.x / 192.168.x），
     * 只能说明连着蜂窝还是 WiFi，反查不到城市。
     */
    val publicIp: String = "",
    // 1.0.6：机型 / 芯片 / 开机时长 / 分辨率 / 电池温度
    val deviceId: String = "",
    val deviceName: String = "",
    /** android / harmony：报告页据此判断对方是不是鸿蒙（鸿蒙拿不到分应用使用情况） */
    val platform: String = "",
    val brand: String = "",
    val model: String = "",
    val soc: String = "",
    val uptimeMs: Long = 0L,
    val screenW: Int = 0,
    val screenH: Int = 0,
    val batteryTemp: Float = 0f,
    // ---- 1.0.15：设备角色与共享设备「自身定位展示」 ----
    /** owner = 主设备；companion = 共享设备 */
    val role: String = "",
    /** 仅 companion 且用户主动开启时为 true；主设备恒 false */
    val shareLocation: Boolean = false,
    /** 仅作展示的定位点，不参与手机定位 / 轨迹 / 在线判定；主设备恒 null */
    val displayLocation: DisplayLocationDto? = null,
    // ---- 1.0.15：详细蜂窝网络信息（wifi 侧字段 network 逻辑不变） ----
    val cellularActive: Boolean = false,
    /** 精确运营商名称，如「中国移动」；由 PLMN 映射，拿不到时回退系统名 */
    val cellularOperator: String = "",
    /** MCC+MNC，如 46000 */
    val cellularPlmn: String = "",
    /** 网络制式：5G / LTE / HSPA 等 */
    val cellularNetworkType: String = "",
    /** 信号强度 dBm，-1 = 拿不到 */
    val cellularSignalDbm: Int = -1,
    /** 0~4 格；-1 = 拿不到 */
    val cellularSignalLevel: Int = -1,
    val cellularRoaming: Boolean = false,
    /** SIM 卡状态：READY / ABSENT / PIN_REQUIRED 等 */
    val cellularSimState: String = "",
    /** SIM 归属运营商（漫游时可能与 cellularOperator 不同） */
    val cellularSimOperator: String = "",
) {
    /** 机型展示：品牌 + 型号，两者都没有就退回设备别名 */
    val modelLabel: String
        get() = listOf(brand, model).filter { it.isNotBlank() }.joinToString(" ").ifBlank {
            deviceName.ifBlank { "未知机型" }
        }
}

@Serializable
data class DeviceStatusResponse(
    val ok: Boolean = false,
    val status: DeviceStatusDto? = null,
    /** 同一账号可能有多台手机在上报，按最近上报时间倒序 */
    val devices: List<DeviceStatusDto> = emptyList(),
    val message: String = "",
)

@Serializable
data class DeviceStatusRequest(
    val battery: Int,
    val charging: Boolean,
    val network: String,
    val dataTodayBytes: Long,
    val screenBrightness: Int = -1,
    val volume: Int = -1,
    val bluetooth: Boolean = false,
    val powerSave: Boolean = false,
    val cpuName: String = "",
    val cpuCores: Int = 0,
    val storageTotalBytes: Long = 0L,
    val ipAddress: String = "",
    val dataMonthBytes: Long,
    val storageFreeBytes: Long,
    val deviceId: String = "",
    val deviceName: String = "",
    val brand: String = "",
    val model: String = "",
    val soc: String = "",
    val uptimeMs: Long = 0L,
    val screenW: Int = 0,
    val screenH: Int = 0,
    val batteryTemp: Float = 0f,
    // 详细蜂窝网络信息：wifi 侧 network 字段与脱敏规则保持原样，互不影响
    val cellularActive: Boolean = false,
    val cellularOperator: String = "",
    val cellularPlmn: String = "",
    val cellularNetworkType: String = "",
    val cellularSignalDbm: Int = -1,
    val cellularSignalLevel: Int = -1,
    val cellularRoaming: Boolean = false,
    val cellularSimState: String = "",
    val cellularSimOperator: String = "",
    /**
     * 采集时刻（不是发出时刻）。离线攒下的旧状态补传时，服务端要用它落库，
     * 否则一律打「刚刚」，旧采集内容会被当成最新状态推给对方。
     * 老服务端不认识这个字段，多带一个字段无副作用。
     */
    val ts: Long = 0L,
)

@Serializable
data class AppUsageDto(
    @SerialName("package") val packageName: String = "",
    val appName: String = "",
    val totalMs: Long = 0L,
)

@Serializable
data class UsageDayDto(
    val date: String = "",
    val unlockCount: Int = 0,
    val screenOnMs: Long = 0L,
    val apps: List<AppUsageDto> = emptyList(),
)

@Serializable
data class UsageResponse(
    val ok: Boolean = false,
    val days: List<UsageDayDto> = emptyList(),
    val message: String = "",
)

@Serializable
data class UsageRequest(
    val date: String,
    val unlockCount: Int,
    val screenOnMs: Long,
    val apps: List<AppUsageDto>,
    // 多设备：服务端按 deviceId 分别存储，读取时按用户聚合
    val deviceId: String = "",
    val deviceName: String = "",
)

@Serializable
data class CallDayDto(
    val date: String = "",
    val incoming: Int = 0,
    val outgoing: Int = 0,
    val missed: Int = 0,
    val totalDurationMs: Long = 0L,
)

@Serializable
data class CallsResponse(
    val ok: Boolean = false,
    val days: List<CallDayDto> = emptyList(),
    val message: String = "",
)

@Serializable
data class CallsRequest(
    val date: String,
    val incoming: Int,
    val outgoing: Int,
    val missed: Int,
    val totalDurationMs: Long,
)

/** 日移动汇总：无定位构建只用系统计步在本地计算，再上报步数与估算距离 */
@Serializable
data class MovementRequest(
    val date: String,
    val steps: Int,
    val distanceM: Double,
    val deviceId: String = "",
)

@Serializable
data class MovementDto(
    val date: String = "",
    val steps: Int = 0,
    val distanceM: Double = 0.0,
)

@Serializable
data class PermissionsDto(
    val location: Boolean = false,
    val device: Boolean = false,
    val usage: Boolean = false,
    val calls: Boolean = false,
)

@Serializable
data class OverviewResponse(
    val ok: Boolean = false,
    val permissions: PermissionsDto = PermissionsDto(),
    val location: PointDto? = null,
    val device: DeviceStatusDto? = null,
    val devices: List<DeviceStatusDto> = emptyList(),
    val usage: UsageDayDto? = null,
    val calls: CallDayDto? = null,
    /** 无定位构建的日移动汇总（计步本地计算后上报，不含坐标） */
    val movement: MovementDto? = null,
    /** 对方最后一次心跳/上报的时间戳（ms），用于判断「已断开连接」 */
    val partnerLastSeen: Long = 0L,
    val message: String = "",
)

@Serializable
data class ProfileDto(
    val id: String = "",
    val name: String = "",
    val account: String = "",
    /** 自定义账号 ID，全站唯一；空串表示还没设置 */
    val handle: String = "",
    /** 头像 data URL（base64 JPEG），空串表示没设置 */
    val avatar: String = "",
    val gender: String = "",
    val region: String = "",
    val bio: String = "",
    val statusText: String = "",
    val statusBg: String = "",
    val statusExpiresAt: Long = 0L,
    val chatRetention: Boolean = true,
)

@Serializable
data class ProfileResponse(
    val ok: Boolean = false,
    val user: ProfileDto? = null,
    val message: String = "",
)

@Serializable
data class PartnerProfileDto(
    val id: String = "",
    val name: String = "",
    val handle: String = "",
    val avatar: String = "",
    val gender: String = "",
    val region: String = "",
    val bio: String = "",
    val statusText: String = "",
    val statusBg: String = "",
    val statusExpiresAt: Long = 0L,
)

@Serializable
data class PartnerProfileResponse(
    val ok: Boolean = false,
    val user: PartnerProfileDto? = null,
    val message: String = "",
)

@Serializable
data class UpdateProfileRequest(
    val name: String,
    val gender: String,
    val region: String,
    val bio: String,
    /** 传 null 表示不改；传空串表示清空 */
    val handle: String? = null,
)

/** 手机操作记录：开关机 / 应用切换 */
@Serializable
data class DeviceEventDto(
    /** boot / shutdown / app_open / app_close */
    val type: String = "",
    val ts: Long = 0L,
    val label: String = "",
    val pkg: String = "",
)

@Serializable
data class DeviceEventsResponse(
    val ok: Boolean = false,
    val events: List<DeviceEventDto> = emptyList(),
    val message: String = "",
)

@Serializable
data class DeviceEventsRequest(
    val events: List<DeviceEventDto>,
)

@Serializable
data class StatusRequest(
    val text: String,
    val bg: String = "",
    val expiresAt: Long = 0L,
)

@Serializable
data class ChatRetentionRequest(
    val enabled: Boolean,
)

/* ─────────────── 聊天双向同步 ─────────────── */

/** 推给服务端的一条消息：id 由客户端生成，服务端原样保存，这样本地和服务端的 id 一致 */
@Serializable
data class SyncMessageDto(
    val id: String = "",
    val body: String = "",
    val ts: Long = 0L,
    val kind: String = "",
    /** 关闭「允许留存服务器」时补发的消息也只走实时推送、不落服务端库 */
    val ephemeral: Boolean = false,
    val quoteId: String = "",
    val quoteBody: String = "",
    val quoteFrom: String = "",
    /** 语音消息时长（毫秒）；服务端 /messages/sync 会读它 */
    val durationMs: Long = 0L,
    /** >0 = 已撤回；双向同步时别把撤回状态丢掉 */
    val recalledAt: Long = 0L,
)

@Serializable
data class SyncMessagesRequest(
    val messages: List<SyncMessageDto> = emptyList(),
)

// ---------- 1.1.0 撤回 / 上传 / 备忘录 ----------

@Serializable
data class RecallResponse(
    val ok: Boolean = false,
    val recalledAt: Long = 0L,
    val message: String = "",
)

@Serializable
data class UploadResponse(
    val ok: Boolean = false,
    val url: String = "",
    val bytes: Long = 0L,
    val message: String = "",
)

@Serializable
data class MemoDto(
    val id: String = "",
    val title: String = "",
    val content: String = "",
    /** note 记录 / plan 计划 */
    val kind: String = "note",
    /** 计划日期 yyyy-MM-dd，记录为空 */
    val planDate: String = "",
    val done: Boolean = false,
    val pinned: Boolean = false,
    val updatedAt: Long = 0L,
    val deleted: Boolean = false,
)

@Serializable
data class MemosResponse(
    val ok: Boolean = false,
    val memos: List<MemoDto> = emptyList(),
)

@Serializable
data class SyncMemosRequest(
    val memos: List<MemoDto> = emptyList(),
)

/** 语音转文字（服务端 whisper 返回） */
@Serializable
data class AsrResponse(
    val ok: Boolean = false,
    val text: String = "",
    val elapsedMs: Long = 0L,
    val message: String = "",
)

/* ────────────────────────────────────────────────────────────────
 * 相册库（服务端 M1：上传 / 列表 / 详情）
 *
 * 照片只存在服务器：这里的 url 是相对地址（/uploads/album/xxx.jpg），
 * 显示时由页面自己拼 serverUrl —— 换域名/走内网穿透后老照片不会裂。
 * 客户端只缓存缩略图，**绝不写系统相册**（MediaStore）。
 * ──────────────────────────────────────────────────────────────── */

/** 待对方确认的删除请求（M3 起才会有值；M2 恒为 null） */
@Serializable
data class AlbumPendingDeleteDto(
    val requestId: String = "",
    val requesterId: String = "",
    val requestedAt: Long = 0L,
)

/** 一张相册照片。字段与服务端 photoDto 一一对应 */
@Serializable
data class AlbumPhotoDto(
    val id: String = "",
    /** 相对地址；已删除的照片为空串 */
    val url: String = "",
    val mime: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val sizeBytes: Long = 0L,
    val uploaderId: String = "",
    val createdAt: Long = 0L,
    /** active / pending_delete / deleted */
    val state: String = "active",
    val recordCount: Int = 0,
    val pendingDelete: AlbumPendingDeleteDto? = null,
) {
    val isDeleted: Boolean get() = state == "deleted"
    val pendingDeleteFromOther: Boolean get() = state == "pending_delete"
}

/** 照片记录（信封背面）。M5 起服务端正文加密存储，下发时已解密 */
@Serializable
data class AlbumRecordDto(
    val id: String = "",
    val authorId: String = "",
    val body: String = "",
    val createdAt: Long = 0L,
    val deleted: Boolean = false,
)

/** 一条浏览记录：「TA 看的第 3 次」 */
@Serializable
data class AlbumViewDto(
    val viewerId: String = "",
    val at: Long = 0L,
    /** 这个人看这张照片的第几次（服务端按 viewed_at 现算） */
    val ordinal: Int = 0,
    /** true = 我自己看的 */
    val mine: Boolean = false,
)

/** 浏览汇总：我看了几次、对方看了几次、最近若干条 */
@Serializable
data class AlbumViewsDto(
    val mine: Int = 0,
    val partner: Int = 0,
    val recent: List<AlbumViewDto> = emptyList(),
)

/** 删除请求：pending → approved / rejected / cancelled */
@Serializable
data class AlbumDeleteRequestDto(
    val id: String = "",
    val photoId: String = "",
    val requesterId: String = "",
    val responderId: String = "",
    val status: String = "pending",
    val createdAt: Long = 0L,
    val respondedAt: Long = 0L,
    /** 这条请求是不是我发起的（决定显示「等对方确认」还是「你来决定」） */
    val mine: Boolean = false,
)

@Serializable
data class AlbumPendingDeletesResponse(
    val ok: Boolean = false,
    val requests: List<AlbumDeleteRequestDto> = emptyList(),
)

@Serializable
data class AlbumDeleteResponse(
    val ok: Boolean = false,
    val request: AlbumDeleteRequestDto? = null,
    val photo: AlbumPhotoDto? = null,
    val alreadyDeleted: Boolean = false,
)

@Serializable
data class AlbumRecordResponse(
    val ok: Boolean = false,
    val record: AlbumRecordDto? = null,
)

@Serializable
data class AlbumViewResponse(
    val ok: Boolean = false,
    val views: AlbumViewsDto? = null,
)

@Serializable
data class AlbumPhotosResponse(
    val ok: Boolean = false,
    val photos: List<AlbumPhotoDto> = emptyList(),
    /** 游标分页：null = 没有下一页 */
    val nextCursor: String? = null,
)

@Serializable
data class AlbumPhotoResponse(
    val ok: Boolean = false,
    val photo: AlbumPhotoDto? = null,
    val records: List<AlbumRecordDto> = emptyList(),
    val views: AlbumViewsDto? = null,
)

@Serializable
data class AlbumUploadResponse(
    val ok: Boolean = false,
    val photo: AlbumPhotoDto? = null,
    /** 业务错误码，如 ALBUM_DUPLICATE（409 时走异常分支，这里留着给 200 兜底） */
    val code: String = "",
    val message: String = "",
)

/* ---------------- 后台运行稳定性（1.6.7） ---------------- */

@Serializable
data class RuntimeHealthReportRequest(
    val buckets: List<RuntimeHealthBucketDto> = emptyList(),
    val tzOffsetMinutes: Int = 480,
    val platform: String = "android",
    val appVersion: String = "",
    /** 后台守护是否开启；主动暂停期间服务端不会把间隔补成未响应 */
    val monitoringActive: Boolean = true,
)

@Serializable
data class RuntimeHealthBucketDto(
    val date: String = "",
    val hour: Int = 0,
    val observedSec: Int = 0,
    val disconnectCount: Int = 0,
    val uploadAttempts: Int = 0,
    val uploadFailed: Int = 0,
    val unresponsiveSec: Int = 0,
    val finalized: Boolean = false,
    val updatedAt: Long = 0L,
    val tzOffsetMinutes: Int = 480,
)

@Serializable
data class RuntimeHealthReportResponse(
    val ok: Boolean = false,
    val accepted: Int = 0,
    val rejected: Int = 0,
    val message: String = "",
)

@Serializable
data class RuntimeHealthResponse(
    val ok: Boolean = false,
    val data: RuntimeHealthDataDto? = null,
    val message: String = "",
)

@Serializable
data class RuntimeHealthDataDto(
    val date: String = "",
    val serverNow: Long = 0L,
    val currentHour: Int = 0,
    val tzOffsetMinutes: Int = 480,
    val self: RuntimeSideDto? = null,
    val peer: RuntimeSideDto? = null,
)

@Serializable
data class RuntimeSideDto(
    val available: Boolean = false,
    val deviceName: String = "",
    val platform: String = "",
    val appVersion: String = "",
    val greenHours: Int = 0,
    val amberHours: Int = 0,
    val redHours: Int = 0,
    val completedHours: Int = 0,
    val rate: Double? = null,
    val reviewedAt: Long = 0L,
    val updatedAt: Long = 0L,
    val hours: List<RuntimeHourDto> = emptyList(),
)

@Serializable
data class RuntimeHourDto(
    val hour: Int = 0,
    val label: String = "",
    val status: String = "gray",
    val observedSec: Int = 0,
    val disconnectCount: Int = 0,
    val uploadAttempts: Int = 0,
    val uploadFailed: Int = 0,
    val unresponsiveSec: Int = 0,
    val ratio: Double = 0.0,
    val finalized: Boolean = false,
    val isCurrent: Boolean = false,
    val updatedAt: Long = 0L,
)
