package com.todaylink.app.vm

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.todaylink.app.BuildConfig
import com.todaylink.app.core.AppPrefs
import com.todaylink.app.core.AppSettings
import com.todaylink.app.core.ChatPresence
import com.todaylink.app.core.ChatStore
import com.todaylink.app.core.GeoUtils
import com.todaylink.app.core.TimeUtils
import com.todaylink.app.core.VivoHelper
import com.todaylink.app.data.AppDatabase
import com.todaylink.app.data.DaySummary
import com.todaylink.app.data.LocationPoint
import com.todaylink.app.data.LocationRepository
import com.todaylink.app.net.ApiClient
import com.todaylink.app.net.ApiException
import com.todaylink.app.net.DeviceEventDto
import com.todaylink.app.net.DeviceStatusDto
import com.todaylink.app.net.OverviewResponse
import com.todaylink.app.net.PartnerProfileDto
import com.todaylink.app.net.PermissionsDto
import com.todaylink.app.net.PointDto
import com.todaylink.app.net.PresenceResponse
import com.todaylink.app.net.RealtimeClient
import com.todaylink.app.net.RealtimeEvent
import com.todaylink.app.net.RealtimeStatus
import com.todaylink.app.track.CallStatsCollector
import com.todaylink.app.track.DailySteps
import com.todaylink.app.track.HealthConnectBackfill
import com.todaylink.app.track.LocationTracker
import com.todaylink.app.track.TrackingService
import com.todaylink.app.track.UsageStatsCollector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class RuntimePermissions(
    val fineLocation: Boolean = false,
    val backgroundLocation: Boolean = false,
    val notifications: Boolean = false,
    val usageAccess: Boolean = false,
    val callLog: Boolean = false,
    val locationEnabled: Boolean = false,
    val batteryOk: Boolean = false,
)

/** 一条连接记录：断开标红，连上标绿 */
data class LinkRecord(val ts: Long, val online: Boolean)

/** 聊天界面状态 */
data class ChatUiState(
    val messages: List<com.todaylink.app.net.ChatMessageDto> = emptyList(),
    val draft: String = "",
    val sending: Boolean = false,
    val error: String? = null,
    /** 正在引用的那条；输入框上方显示一条可取消的引用条 */
    val quoting: com.todaylink.app.net.ChatMessageDto? = null,
    /** 图片 / 语音上传中 */
    val attaching: Boolean = false,
    /** 已转写的语音文字，key = 消息 id */
    val transcripts: Map<String, String> = emptyMap(),
    /** 正在转写的那条消息 id，空串表示没有 */
    val transcribingId: String = "",
)

/** 页面级消息：对方掉线 / 恢复，只在状态发生翻转时发一次 */
sealed interface LinkNotice {
    data class PartnerOffline(val lastSeenLabel: String) : LinkNotice
    data object PartnerOnline : LinkNotice
}

/**
 * 对方状态，只有四种。
 *
 * 之前界面上同时存在两套词：`GeoUtils.motionLabel()` 给的「静止 / 步行 / 骑行 / 驾车」，
 * 和 `partnerStale` / `partnerDisconnected` 给的「可能已离线 / 已断开连接」。
 * 前者描述的是**这一刻在干什么**，后者描述的是**链路通不通**，混在同一个徽标里，
 * 用户看到「步行」根本不知道对方到底在线没有。
 *
 * 现在统一成一条状态轴，按「能不能看到人」从强到弱排：
 * 在线 → 移动中（在线且在动）→ 可能离线（5 分钟没动静）→ 已断开（超过阈值）。
 * 步行/骑行/驾车仍然保留，但只用在轨迹详情里描述某一段行程，不再当状态用。
 */
enum class PartnerState(val label: String) {
    Online("在线"),
    Moving("移动中"),
    Stale("可能离线"),
    Offline("已断开"),
}

/** 超过这个速度就算「移动中」，和 GeoUtils.motionLabel 的步行阈值对齐 */
private const val MOVING_SPEED_MS = 0.6f

/** 聊天增量同步的重叠窗口：抵消两端时钟偏差，靠 id 去重 */
private const val CHAT_SYNC_OVERLAP_MS = 5 * 60_000L

/** 后台增量的最小间隔：反复进出聊天页不应该每次都打一次网络 */
private const val CHAT_SYNC_MIN_INTERVAL_MS = 60_000L

data class MainUiState(
    val trackingEnabled: Boolean = false,
    val partnerName: String = "",
    val partnerPoint: PointDto? = null,
    val ownPoint: LocationPoint? = null,
    val distanceM: Double? = null,
    val motion: String = "未知",
    val lastUpdateLabel: String = "--",
    val device: DeviceStatusDto? = null,
    val summary: DaySummary? = null,
    /**
     * 本机「今日移动」= max(GPS 行程距离, 系统今日步数 × 步幅)。
     * 室内走动生成不了行程段，只累加 trips 会一直显示 0，而系统健康 App 明明记着步数。
     * 对方页面仍按服务端 trips 展示 —— 步数只在本机读得到，口径不同是有意的。
     */
    val myDistanceM: Double = 0.0,
    /** 服务端 /api/trips 累加出来的行程距离，单独留着做上面那个 max */
    val myGpsDistanceM: Double = 0.0,
    /** 系统计步器今日步数，副标题给用户和系统健康 App 对照 */
    val myStepsToday: Int = 0,
    /**
     * Health Connect 是否可用 / 已授权 / 今天是否已回灌过。
     * 首页据此决定是否显示「用系统健康 App 补全今日步数」入口；不可用则整条链路不出现。
     */
    val hcAvailable: Boolean = false,
    val hcGranted: Boolean = false,
    val hcSeededToday: Boolean = false,
    /** 回灌失败/无数据时给用户一句实话；null 表示正常或无需提示 */
    val hcSyncNote: String? = null,
    /**
     * 已授权但系统健康里今天一条步数记录都没有（实测 vivo 没把健康数据同步给 HC）。
     * 这种情况下再让用户点「补全」只会反复戳同一个坑，界面改成静态说明。
     */
    val hcNoData: Boolean = false,
    val myTripCount: Int = 0,
    val myStayCount: Int = 0,
    val partnerPermissions: PermissionsDto = PermissionsDto(),
    val permissions: RuntimePermissions = RuntimePermissions(),
    val realtime: RealtimeStatus = RealtimeStatus.Idle,
    /** 对方最后一次心跳/上报时间（ms），0 = 从未上报 */
    val partnerLastSeen: Long = 0L,
    /**
     * 对方「主设备」最后一次上报手机状态的时间。
     * 账号级心跳（partnerLastSeen）会被共享设备的活动刷新，不能用来判断人在不在，
     * 所以只要认得出对方主设备是哪台，就以它为准。
     */
    val partnerPrimarySeen: Long = 0L,
    /** 是否已经认得出对方主设备（overview.devices 里 role=owner 的那台） */
    val partnerPrimaryKnown: Boolean = false,
    /** 对方在线状态（聊天页顶部透出） */
    val partnerStatus: String = "",
    /** 「最后活跃」的人话版本：刚刚活跃 / 12 分钟前活跃 —— 和「没变化」区分开 */
    val partnerActiveLabel: String = "",
    /** 对方 5 分钟没动静：软提示（可能进后台/弱网） */
    val partnerStale: Boolean = false,
    /** 对方超过阈值没有动静 → 首页红色提示 */
    val partnerDisconnected: Boolean = false,
    /** 当前时间（20 秒一跳），驱动「已断开 N 分钟」与「更新于」刷新 */
    val now: Long = 0L,
    /** 我自己的资料（头像 / 自定义 ID 都用它） */
    val myProfile: com.todaylink.app.net.ProfileDto? = null,
    /** 本地缓存的头像，接口还没回来时先顶上（已按账号隔离，见 AppPrefs） */
    val myAvatarCache: String = "",
    /** 当前登录账号。换号时用它判断要不要把上一个账号的状态全清掉 */
    val accountId: String = "",
    /** 对方资料：聊天页点头像看详情、头像气泡用 */
    val partnerProfile: PartnerProfileDto? = null,
    /** 给对方打的备注（只在本机生效），有备注时首页/聊天显示它 */
    val partnerAlias: String = "",
    /** 对方的连接/断开记录，新的在前，详情页用红色标出断开 */
    val linkRecords: List<LinkRecord> = emptyList(),
    /** 对方的手机操作记录（开机 / 关机 / 应用切换），新的在前 */
    val partnerEvents: List<DeviceEventDto> = emptyList(),
    /**
     * 对方今日的系统汇总使用数据（屏幕时长 / 解锁次数 / 分应用），来自 /api/reports/overview。
     *
     * 为什么单独存一份而不是让「操作记录」页自己算：那一页原来把应用会话时长直接相加，
     * 好几个应用同时挂着 open（熄屏后没有 close）时会各算到「现在」，
     * 于是「屏幕时长 11.2 小时」和报告页的 7 小时 42 分对不上。
     * 屏幕时长只有一个权威来源：系统汇总。
     */
    val partnerUsage: com.todaylink.app.net.UsageDayDto? = null,
    /** 聊天消息（含自己发的） */
    val chatMessages: List<com.todaylink.app.net.ChatMessageDto> = emptyList(),
    /** 聊天同步进行中（同步页的按钮转圈 / 禁用） */
    val chatSyncRunning: Boolean = false,
    /** 上一次同步的结果文案，直接显示给用户 */
    val chatSyncResult: String = "",
    val chatDraft: String = "",
    val chatSending: Boolean = false,
    /** 正在引用的那条消息（null = 没在引用）。只用于输入框上方那条引用条。 */
    val chatQuoting: com.todaylink.app.net.ChatMessageDto? = null,
    /** 图片 / 语音上传中：按钮转圈，避免连点发出两张一样的 */
    val chatAttaching: Boolean = false,
    /** 正在把语音转成文字 */
    val chatTranscribing: Boolean = false,
    /** 已经转出来的文字，key = 消息 id。只放内存：重启后想再看再转一次即可 */
    val chatTranscripts: Map<String, String> = emptyMap(),
    /** 当前正在转写哪一条（气泡上转圈用） */
    val chatTranscribingId: String = "",
    /** 自定义表情（本地收藏） */
    val stickerFavs: List<com.todaylink.app.data.StickerFavEntity> = emptyList(),
    /** 备忘录：全部未删除的，置顶在前 */
    val memos: List<com.todaylink.app.data.MemoEntity> = emptyList(),
    /** 今天在这个 App 里待了多久（含当前这一段还没落库的） */
    val selfUsageMs: Long = 0L,
    /** 对方正在输入（5 秒无新信号自动熄灭） */
    val partnerTyping: Boolean = false,
    /** 聊天未读数：收到对方消息且人不在聊天页时 +1，进聊天页清零 */
    val chatUnread: Int = 0,
    /** owner = 主设备（全部权限）；companion = 共享查看设备（只读 + 发消息） */
    val deviceRole: String = "owner",
    /** 本账号登录过的手机（含共享进来的） */
    val devices: List<com.todaylink.app.net.DeviceSessionDto> = emptyList(),
    /** 等待本机审批的绑定申请 */
    val pendingDevices: List<com.todaylink.app.net.DeviceRequestDto> = emptyList(),
    /** 对方的手机列表：两台手机各传各的，详情页可切换 */
    val partnerDevices: List<DeviceStatusDto> = emptyList(),
    /** 首页固定看哪台：避免两台手机轮流上报时卡片来回跳 */
    val selectedPartnerDeviceId: String = "",
    /** 本账号各台手机上报的手机状态（共享设备用它看原手机的机型/电量/网络） */
    val myDeviceStatus: List<DeviceStatusDto> = emptyList(),
    /** 本机共享权限被原手机撤销 / 登录失效：界面据此退回登录页 */
    val sessionRevoked: Boolean = false,
    /** 设备列表是否已经拿到过结果（区分「还没加载」和「加载了但是空的」） */
    val devicesLoaded: Boolean = false,
    /** 设备卡片要显示的提示（空列表 / 本机未登记 / 服务端太旧） */
    val devicesHint: String? = null,
    val loading: Boolean = false,
    val error: String? = null,
) {
    /** 首页 / 聊天里显示的名字：优先备注，其次对方昵称，最后「对方」 */
    val partnerLabel: String
        get() = partnerAlias.ifBlank { partnerName.ifBlank { "对方" } }

    /**
     * 对方的四态状态。判定顺序不能反：先看链路（断开 > 可能离线），再看运动。
     * 一个已经断开 20 分钟的人，他最后一条位置点的 speed 可能还是 1.2，不能报「移动中」。
     */
    val partnerState: PartnerState
        get() = when {
            partnerDisconnected -> PartnerState.Offline
            partnerStale -> PartnerState.Stale
            (partnerPoint?.speed ?: 0f) >= MOVING_SPEED_MS -> PartnerState.Moving
            else -> PartnerState.Online
        }

    /** 对方头像：资料接口没有就退回首字 */
    val partnerAvatar: String
        get() = partnerProfile?.avatar.orEmpty()

    /** 我的头像：接口优先，本地缓存兜底（启动时不必等接口） */
    /** 服务端已返回资料时以它为准：它说没头像就是没头像，别拿本地缓存顶上去 */
    val myAvatar: String
        get() = myProfile?.let { it.avatar } ?: myAvatarCache

    /** 共享查看设备：账号级设置一律只读 */
    val readOnly: Boolean
        get() = deviceRole == "companion"
}

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = AppPrefs(app)
    private val db = AppDatabase.get(app)
    private val repo = LocationRepository(db)
    /** 本地聊天存档：本地⇄服务器双向同步的载体，也是聊天页的唯一数据源 */
    private val chatDao = db.chatMessageDao()
    private val memoDao = db.memoDao()
    private val stickerDao = db.stickerDao()
    private val selfUsageDao = db.selfUsageDao()
    private val api = ApiClient(app)
    private val realtime = RealtimeClient(app)
    private val tracker = LocationTracker(app)
    private val usageCollector = UsageStatsCollector(app)
    private val callCollector = CallStatsCollector(app)
    /** 系统计步器：首页「今日移动」不再只看 GPS 行程段（单例，与服务端共享同一份内存） */
    private val dailySteps = DailySteps.getInstance(app)

    /** 首页可见时的轻量定位刷新，让「我的位置」立刻是当前点而不是一分钟前的 */
    private val fgTracker = LocationTracker(app)
    private var fgActive = false

    @Volatile private var lastPresencePoll = 0L
    @Volatile private var lastDevicePoll = 0L
    @Volatile private var lastEventsPoll = 0L
    @Volatile private var lastOverviewPoll = 0L
    @Volatile private var lastOverviewFetchAt = 0L
    @Volatile private var notifiedOffline = false
    /** 服务端还没有 /api/events（旧版本）时置位，避免每次刷新都白撞一次 404 */
    @Volatile private var eventsUnsupported = false

    /** 「正在输入」上行节流的时间戳 */
    @Volatile private var lastTypingSentAt = 0L
    /** 「正在输入」下行失效用的 token，见 onPartnerTyping() */
    private var typingToken = 0

    /** 聊天页订阅 Room Flow 的协程；换配对时重启，避免串会话 */
    private var chatObserveJob: Job? = null
    private var chatObservePairId = ""
    /** 后台增量同步：不阻塞 UI，快速进出页面时只保留最后一次 */
    private var chatSyncJob: Job? = null
    /** 备忘录订阅（Room Flow，一次就够） */
    private var memoJob: Job? = null
    /** 备忘录上行：合并连点，600ms 内的改动只推最后一次 */
    private var memoPushJob: Job? = null
    @Volatile private var lastChatSyncAt = 0L

    private val _notices = MutableSharedFlow<LinkNotice>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val notices = _notices.asSharedFlow()

    /** 请求健康数据权限的信号：MainActivity 注册了 Health Connect 权限契约，收集到后拉起授权页 */
    val requestHealthPermission = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    val state = MutableStateFlow(MainUiState())

    init {
        viewModelScope.launch {
            // 先对齐设备身份，再让其它轮询跑起来：
            // 老版本装的是随机 UUID，重装/清数据会变成「另一台新手机」，
            // 主设备重登录被迫走审批、共享设备还会收到「同意登录」的窗口。
            runCatching { syncDeviceIdentity() }
        }

        viewModelScope.launch {
            prefs.settings.collect { settings ->
                state.update {
                    // 同一台手机换账号：旧账号的资料、对方资料、头像缓存都不能带到新账号首页
                    val switched = it.accountId.isNotBlank() && it.accountId != settings.userId
                    it.copy(
                        accountId = settings.userId,
                        trackingEnabled = settings.trackingEnabled,
                        partnerName = settings.partnerName.ifBlank { it.partnerName },
                        partnerAlias = settings.partnerAlias,
                        myAvatarCache = settings.myAvatar,
                        myProfile = if (switched) null else it.myProfile,
                        partnerProfile = if (switched) null else it.partnerProfile,
                        deviceRole = settings.deviceRole,
                    )
                }
            }
        }

        viewModelScope.launch {
            realtime.events.collect { event ->
                when (event) {
                    is RealtimeEvent.Chat -> {
                        val msg = event.message
                        // 消息到了就说明对方已经停了，别让「正在输入」和气泡同时出现
                        typingToken += 1
                        val settings = runCatching { prefs.current() }.getOrNull()
                        val myId = settings?.userId.orEmpty()
                        // RealtimeClient 把 mine 写死成 false。按发送者重算，
                        // 否则经账号级推送绕回来的自己消息会画成对方发的、还多算一次未读。
                        val normalized = if (myId.isNotBlank()) msg.copy(mine = msg.from == myId) else msg
                        val already = state.value.chatMessages.any {
                            it.id == normalized.id && normalized.id.isNotEmpty()
                        }
                        // 落本地存档（uploaded=true：它已经在服务端，别进补发队列）。
                        // IGNORE 语义下同 id 不会被整行覆盖，pending/失败态不会被误清成脏数据。
                        if (settings != null) {
                            runCatching {
                                ChatStore.persist(
                                    getApplication<Application>(), settings,
                                    listOf(normalized), uploaded = true,
                                )
                            }
                        }
                        // 消息列表由 Room Flow 负责上屏，这里只维护未读和「正在输入」
                        state.update { s ->
                            s.copy(
                                partnerTyping = false,
                                chatUnread = when {
                                    already || normalized.mine || ChatPresence.open -> s.chatUnread
                                    else -> s.chatUnread + 1
                                },
                            )
                        }
                    }
                    is RealtimeEvent.Typing -> onPartnerTyping()
                    is RealtimeEvent.ChatRecall -> {
                        /*
                         * 撤回只改本地标记，不重新拉一遍列表：
                         * 界面上那一行要变成「已撤回」，但它仍然占着位置 ——
                         * 直接删掉的话，对方会以为消息丢了或者被系统吞了。
                         */
                        runCatching { chatDao.markRecalled(event.id, event.ts) }
                    }
                    is RealtimeEvent.Location -> {
                        val point = event.point
                        val now = System.currentTimeMillis()
                        state.update {
                            // 补发的旧点不能盖掉当前点（seq 补发 + 重连刷新可能交错到达）
                            if ((it.partnerPoint?.ts ?: 0L) > point.ts) {
                                it
                            } else {
                                evaluateLink(
                                    it.copy(
                                        partnerPoint = point,
                                        distanceM = computeDistance(it.ownPoint, point),
                                        motion = GeoUtils.motionLabel(point.speed.toDouble()),
                                        lastUpdateLabel = updateLabel(point.ts),
                                        // 用点位自身的时间，不能用收到包的本机时间：
                                        // 对方补传的旧点会把「最后活跃」顶成现在，断线提示就永远不出现
                                        partnerLastSeen = maxOf(it.partnerLastSeen, point.ts),
                                    ),
                                    now,
                                )
                            }
                        }
                        refreshOverview()
                    }
                    // 对方刚产生操作记录：立刻拉一次，不用等首页整体刷新
                    is RealtimeEvent.EventsUpdated -> refreshEvents()
                    // 原手机收到「另一台手机申请共享」：立刻刷新待审批列表，弹窗不用等轮询。
                    // 共享设备收到同一条推送时直接忽略 —— 它没有审批权，不该接这个接口。
                    is RealtimeEvent.DeviceRequest ->
                        if (state.value.deviceRole == "owner") loadDevices()
                    // 主设备切换：所有设备立刻同步角色、定位占用与最低档
                    is RealtimeEvent.PrimaryChanged -> applyPrimaryChange(event.primaryDeviceId)
                    // 共享设备展示开关变化：刷新设备列表与状态页
                    is RealtimeEvent.LocationShareChanged -> {
                        loadDevices()
                        refreshOverview()
                    }
                    // 展示点只更新状态页那一栏，绝不落到 partnerPoint / 轨迹
                    is RealtimeEvent.DeviceDisplayLocation ->
                        applyDeviceDisplayLocation(event.deviceId, event.point)
                    // 对方手机状态：新服务端直接带快照，省一次 GET；老服务端再走一次 overview
                    is RealtimeEvent.DeviceUpdated -> {
                        if (event.device != null) applyPartnerDevice(event.device) else refreshOverview()
                    }
                    // 服务端判定对方失联 / 恢复：刷一次总览，让首页红条与通知保持一致
                    is RealtimeEvent.PartnerAlive -> {
                        Log.i(
                            "TodayLinkVM",
                            "partner alive=${event.online} silent=${event.silentMinutes}min",
                        )
                        refreshOverview()
                    }
                    // 断线重连成功：补齐断线期间的位置与设备状态，界面上看不出断过
                    RealtimeEvent.Resumed -> refresh()
                    else -> refreshOverview()
                }
            }
        }

        viewModelScope.launch {
            realtime.status.collect { status ->
                state.update { it.copy(realtime = status) }
            }
        }

        // 20 秒一跳：既刷新「更新于 xx:xx」，也判断对方是否已经断开
        viewModelScope.launch {
            while (true) {
                /*
                 * 省电：退到后台就挂起，等回前台再继续。
                 * 原来这条循环在 Activity 存活期间一直每 20 秒跑一次（读 Room、30 秒拉
                 * 对方在线、20 秒拉设备列表、60 秒拉总览），用户按 Home 后进程没死就
                 * 一直在耗电耗流量。后台的在线心跳、消息兜底、状态上报由
                 * TrackingService 与 3 分钟心跳闹钟负责，界面数据回前台会重新拉。
                 */
                com.todaylink.app.TodayLinkApp.foreground.first { it }
                val now = System.currentTimeMillis()
                state.update {
                    evaluateLink(
                        it.copy(now = now, partnerActiveLabel = activeLabel(partnerEffectiveSeen(it), now)),
                        now,
                    )
                }
                // 自己的位置由采集服务写进 Room，这里每 20 秒读一次：
                // 地图上的「我」不用等整页刷新 / 对方位置变化才动
                repo.latestOwnPoint()?.let { own ->
                    state.update { s ->
                        s.copy(
                            ownPoint = own,
                            distanceM = s.partnerPoint?.let { p -> computeDistance(own, p) } ?: s.distanceM,
                        )
                    }
                }
                syncNotice()
                // 每 30 秒拉一次对方的在线时间：掉线后能及时发现，恢复后也能及时撤掉红字
                if (now - lastPresencePoll >= 30_000L) {
                    lastPresencePoll = now
                    pollPartnerPresence()
                }
                // 绑定申请 / 设备列表：只让主设备轮询。
                // 共享设备没有审批权，不该常驻连接这套接口；它需要设备列表时
                // 由「设置 → 我的设备」进页面按需拉一次（见 SettingsScreen 的 LaunchedEffect）。
                if (now - lastDevicePoll >= 20_000L) {
                    lastDevicePoll = now
                    if (state.value.deviceRole == "owner") loadDevices()
                }
                // 操作记录：实时通道在线时靠 events:update 推送；掉线/重连时每分钟兜底拉一次，
                // 否则对方刚开的 App 要等下一次整页刷新才出现
                if (state.value.realtime != RealtimeStatus.Online && now - lastEventsPoll >= 60_000L) {
                    lastEventsPoll = now
                    refreshEvents()
                }
                // 设备状态/统计的对账轮询：WS 半开（TCP 连着但收不到包）时，
                // 光靠推送界面会长期停在旧值，这里强制定期拉一次
                val overviewGap = if (state.value.realtime == RealtimeStatus.Online) 60_000L else 20_000L
                if (now - lastOverviewPoll >= overviewGap) {
                    lastOverviewPoll = now
                    refreshOverview()
                }
                kotlinx.coroutines.delay(20_000L)
            }
        }

        refreshPermissions()
        refresh()
        loadDevices()
    }

    /**
     * 升包后从系统健康 App 精确回溯「今天 0 点以来」已走步数：读 Health Connect 的今日步数，
     * 回灌进 DailySteps 基线。无权限/不可用/出错都静默降级（readTodaySteps 返回 null），
     * 首页数字维持「App 启动后计步」的诚实结果，不会崩溃也不会虚报。
     * 非 suspend 包装：首页按钮 / MainActivity 权限回调里直接调。
     */
    fun backfillStepsFromHealthConnect() {
        viewModelScope.launch { backfillStepsFromHealthConnectInternal() }
    }

    private suspend fun backfillStepsFromHealthConnectInternal() {
        val app = getApplication<Application>()
        val hc = HealthConnectBackfill.readTodaySteps(app)
        if (hc == null) {
            state.update {
                it.copy(
                    hcNoData = false,
                    hcSyncNote = if (it.hcGranted) "读取健康数据失败，请稍后再试"
                    else "还没拿到健康数据授权",
                )
            }
            return
        }
        if (hc <= 0) {
            /*
             * 读得到、但一条记录都没有：这台手机的系统健康里没有步数
             * （vivo 健康不往 Health Connect 写，实测）。这不是授权问题，
             * 反复点入口也补不出来，直接说明并停止引导。
             */
            state.update {
                it.copy(
                    hcNoData = true,
                    hcSyncNote = "健康 App 没把步数同步到系统的「健康数据共享」，今日按本机计步器统计",
                )
            }
            return
        }
        val seeded = dailySteps.seedFromHealthConnect(hc)
        state.update {
            it.copy(
                myStepsToday = dailySteps.today(),
                myDistanceM = maxOf(it.myGpsDistanceM, dailySteps.today() * DailySteps.STEP_LENGTH_M),
                hcSeededToday = dailySteps.isSeededToday(),
                hcNoData = false,
                // 健康步数没超过本机已记的数 = 我们自己的计步器更全，不是错误，不打扰用户
                hcSyncNote = if (seeded || hc < it.myStepsToday) null
                else "健康 App 记的步数（$hc）少于本机记录，保留本机计数",
            )
        }
    }

    /**
     * 从系统 Health Connect 授权页返回时调用。
     *
     * 不能走 refresh()：它开头有 loading 防抖，上一次刷新没结束时直接 return，
     * 用户刚授权完回来这一次就被吞掉，看起来像「授权了也没用」。
     */
    fun onReturnFromHealthSettings() {
        viewModelScope.launch {
            val app = getApplication<Application>()
            if (!HealthConnectBackfill.isAvailable(app)) return@launch
            val granted = HealthConnectBackfill.isGranted(app)
            state.update { it.copy(hcGranted = granted) }
            if (granted) backfillStepsFromHealthConnectInternal()
        }
    }

    /** 首页点「补全今日步数」：已授权就直接回灌；未授权就发信号让 MainActivity 拉起授权页 */
    fun requestHealthPermissionBackfill() {
        if (HealthConnectBackfill.isAvailable(getApplication())) {
            requestHealthPermission.tryEmit(Unit)
        }
    }

    /** 首页「补全今日步数」入口的统一入口：按当前授权状态决定直接回灌还是先去授权 */
    fun onBackfillStepsClick() {
        if (state.value.hcGranted) backfillStepsFromHealthConnect()
        else requestHealthPermissionBackfill()
    }

    fun refreshPermissions() {
        val app = getApplication<Application>()
        val notifications = if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        state.update {
            it.copy(
                permissions = RuntimePermissions(
                    fineLocation = tracker.hasFinePermission(),
                    backgroundLocation = tracker.hasBackgroundPermission(),
                    notifications = notifications,
                    usageAccess = usageCollector.hasPermission(),
                    callLog = callCollector.hasPermission(),
                    locationEnabled = tracker.isLocationEnabled(),
                    batteryOk = VivoHelper.isIgnoringBatteryOptimizations(app),
                ),
            )
        }
    }

    fun refresh() {
        if (state.value.loading) return
        viewModelScope.launch {
            state.update { it.copy(loading = true, error = null) }
            try {
                val settings = prefs.current()
                val own = repo.latestOwnPoint()
                var partnerPoint = state.value.partnerPoint

                // 自己的资料（头像 / 自定义 ID / 状态）
                api.profile().onSuccess { resp ->
                    val user = resp.user
                    state.update { it.copy(myProfile = user) }
                    // 服务端是唯一权威。它说「没头像」也要把本地缓存清掉 ——
                    // 只在上头有值时写缓存，换到没头像的账号就会露出上一个人的脸。
                    runCatching { prefs.setMyAvatar(user?.avatar.orEmpty()) }
                }

                if (settings.partnerId.isNotBlank()) {
                    api.latestPoint(settings.partnerId).onSuccess { res ->
                        // HTTP 200 但 point 为空时保留缓存位置，别把当前点清空
                        res.point?.let { partnerPoint = it }
                    }
                    api.partnerProfile().onSuccess { res ->
                        state.update {
                            it.copy(
                                partnerProfile = res.user,
                                partnerStatus = res.user?.statusText.orEmpty(),
                            )
                        }
                    }
                    // 服务端还是旧版本时这个接口 404，标记下来别再每 20 秒撞一次
                    loadPartnerEvents(settings.partnerId)
                    api.overview(settings.partnerId, TimeUtils.today()).onSuccess { overview ->
                        state.update {
                            it.withOverviewDevice(overview).copy(
                                partnerPermissions = overview.permissions,
                                partnerLastSeen = maxOf(it.partnerLastSeen, overview.partnerLastSeen),
                                partnerUsage = overview.usage ?: it.partnerUsage,
                            )
                        }
                    }
                }

                val summary = repo.summaryForDate(TimeUtils.today())
                // Health Connect 可用性 + 授权：已授权就顺手用健康 App 的今日步数回灌基线
                val app = getApplication<Application>()
                val hcAvailable = HealthConnectBackfill.isAvailable(app)
                val hcGranted = hcAvailable && HealthConnectBackfill.isGranted(app)
                // 先按 sp 把今日步数拉进内存：服务常驻时早已写盘，这里不必等传感器 flush
                dailySteps.reloadFromPrefs()
                // 再主动读一次系统计步器：后台服务被杀掉时，打开首页也能立刻拿到今天的步数
                dailySteps.probeOnce { todaySteps ->
                    state.update {
                        it.copy(
                            myStepsToday = todaySteps,
                            myDistanceM = maxOf(it.myGpsDistanceM, todaySteps * DailySteps.STEP_LENGTH_M),
                        )
                    }
                    // 已授权：用系统健康 App 的「今天 0 点以来步数」立刻补齐启动前走过的路
                    if (hcGranted) backfillStepsFromHealthConnect()
                }
                if (settings.userId.isNotBlank()) {
                    api.trips(
                        settings.userId,
                        TimeUtils.startOfDay(TimeUtils.today()),
                        TimeUtils.endOfDay(TimeUtils.today()),
                    ).onSuccess { result ->
                        state.update {
                            val gpsM = result.trips.sumOf { trip -> trip.distanceM }
                            it.copy(
                                myGpsDistanceM = gpsM,
                                myDistanceM = maxOf(gpsM, it.myStepsToday * DailySteps.STEP_LENGTH_M),
                                myTripCount = result.trips.size,
                                myStayCount = result.stays.size,
                            )
                        }
                    }
                }
                val now = System.currentTimeMillis()
                state.update {
                    evaluateLink(
                        it.copy(
                            ownPoint = own,
                            partnerPoint = partnerPoint,
                            distanceM = computeDistance(own, partnerPoint),
                            motion = partnerPoint?.let { p -> GeoUtils.motionLabel(p.speed.toDouble()) } ?: "未知",
                            lastUpdateLabel = partnerPoint?.let { p -> updateLabel(p.ts) } ?: "--",
                            summary = summary,
                            now = now,
                            loading = false,
                            // Health Connect 状态：首页「补全今日步数」入口据此显示/隐藏
                            hcAvailable = hcAvailable,
                            hcGranted = hcGranted,
                            hcSeededToday = dailySteps.isSeededToday(),
                        ),
                        now,
                    )
                }
            } catch (e: Exception) {
                noteAuthError(e)
                state.update { it.copy(loading = false, error = e.message ?: "刷新失败") }
            }
        }
    }

    fun startRealtime() {
        viewModelScope.launch {
            val settings = prefs.current()
            if (settings.token.isNotBlank()) {
                realtime.connect(settings.serverUrl, settings.token)
            }
        }
    }

    /** 回到前台时如果后台服务该跑但被系统杀了，自动补拉一次 */
    fun ensureTrackingService() {
        viewModelScope.launch {
            val settings = prefs.current()
            if (settings.backgroundCollectionEnabled && settings.token.isNotBlank() && !TrackingService.running) {
                runCatching { TrackingService.start(getApplication<Application>()) }
            }
        }
    }

    fun stopRealtime() {
        realtime.disconnect()
    }

    /**
     * 首页可见时启动一次高精度定位刷新（20 秒 / 5 米）。
     * 采集服务本身是 1 分钟一个点且要排队上传，直接用服务的数据会有延迟；
     * 这里只为了首页显示，插本地库但不等上传。
     */
    fun startForegroundFix() {
        // 无地图 Key 的轻量包不包含定位功能
        if (!BuildConfig.HAS_MAP) return
        // 首页每次 ON_RESUME 都重刷一次运行时权限：授权完返回首页时红色告警要立刻消失
        refreshPermissions()
        if (fgActive) return
        // 手机定位以当前主设备为准：共享设备不额外获取定位。
        // 它要看自己位置时只走「自身定位展示」那条最低精度的独立通道。
        if (state.value.deviceRole == "companion") return
        if (!fgTracker.hasFinePermission() && !fgTracker.hasCoarsePermission()) return
        if (!fgTracker.isLocationEnabled()) return
        fgActive = true
        runCatching {
            fgTracker.start(20_000L, 5f, useGps = true, useNetwork = true) { onForegroundFix(it) }
        }
    }

    fun stopForegroundFix() {
        if (!fgActive) return
        fgActive = false
        runCatching { fgTracker.stop() }
    }

    private fun onForegroundFix(location: android.location.Location) {
        // 切换主设备的瞬间可能还有一两个在途回调，别把它写成本机定位点
        if (state.value.deviceRole == "companion") return
        val accuracy = if (location.hasAccuracy()) location.accuracy else Float.MAX_VALUE
        // 前台展示也不要劣质点，80 米以外看着就是「飘」
        if (accuracy > 80f) return
        val lat = location.latitude
        val lon = location.longitude
        if (!GeoUtils.isCoordValid(lat, lon)) return

        val ts = if (location.time > 0) location.time else System.currentTimeMillis()
        val point = LocationPoint(
            id = "${ts}_${lat}_$lon",
            ts = ts,
            timestamp = TimeUtils.isoOf(ts),
            localDate = TimeUtils.dateOf(ts),
            lat = lat,
            lon = lon,
            accuracy = accuracy,
            speed = if (location.hasSpeed()) location.speed else 0f,
            bearing = if (location.hasBearing()) location.bearing else 0f,
            provider = location.provider.orEmpty(),
        )
        viewModelScope.launch {
            runCatching { repo.insertPoint(point) }
            state.update {
                it.copy(
                    ownPoint = point,
                    distanceM = computeDistance(point, it.partnerPoint),
                )
            }
        }
    }

    fun setTracking(enabled: Boolean) {
        // 无地图 Key 的轻量包不含定位权限/定位采集，忽略位置共享开关调用
        if (!BuildConfig.HAS_MAP) return
        viewModelScope.launch {
            val app = getApplication<Application>()
            if (enabled) {
                if (!tracker.hasFinePermission() && !tracker.hasCoarsePermission()) {
                    state.update { it.copy(error = "请先授予位置权限") }
                    return@launch
                }
                if (!tracker.isLocationEnabled()) {
                    state.update { it.copy(error = "系统定位未开启，请先打开 GPS") }
                    return@launch
                }
                prefs.setTrackingEnabled(true)
                val started = runCatching { TrackingService.start(app) }.isSuccess
                if (!started) {
                    prefs.setTrackingEnabled(false)
                    state.update { it.copy(error = "启动定位服务失败，请检查通知/电池优化权限") }
                    return@launch
                }
                state.update { it.copy(trackingEnabled = true, error = null) }
                refresh()
            } else {
                prefs.setTrackingEnabled(false)
                TrackingService.stop(app)
                state.update { it.copy(trackingEnabled = false) }
            }
        }
    }

    fun clearError() = state.update { it.copy(error = null) }

    /** 给 TA 打备注：只写本机 DataStore，对方看不到，也不会上传 */
    fun setPartnerAlias(alias: String) {
        viewModelScope.launch {
            prefs.setPartnerAlias(alias)
        }
    }

    /** 上传头像后同步本机状态，立刻见效不用等下一次刷新 */
    fun updateMyAvatar(dataUrl: String) {
        if (state.value.readOnly) {
            state.update { it.copy(error = "这台手机是共享查看设备，不能修改头像") }
            return
        }
        viewModelScope.launch {
            runCatching { prefs.setMyAvatar(dataUrl) }
            state.update { s ->
                val current = s.myProfile
                s.copy(
                    myProfile = current?.copy(avatar = dataUrl)
                        ?: com.todaylink.app.net.ProfileDto(avatar = dataUrl),
                )
            }
        }
    }

    /** 上传资料后同步本机状态（名字 / 自定义 ID 等） */
    fun updateMyProfile(profile: com.todaylink.app.net.ProfileDto) {
        if (state.value.readOnly) {
            state.update { it.copy(error = "这台手机是共享查看设备，不能修改资料") }
            return
        }
        viewModelScope.launch {
            if (profile.avatar.isNotBlank()) runCatching { prefs.setMyAvatar(profile.avatar) }
            state.update { s -> s.copy(myProfile = profile) }
        }
    }

    /** 进聊天页清零未读 */
    fun markChatRead() = state.update { it.copy(chatUnread = 0) }

    /** 操作记录：只取今天（服务端也只保留 1 天） */
    private suspend fun loadPartnerEvents(partnerId: String) {
        if (partnerId.isBlank() || eventsUnsupported) return
        api.events(partnerId, TimeUtils.today())
            .onSuccess { res -> state.update { it.copy(partnerEvents = res.events) } }
            .onFailure { e ->
                if (e.message?.contains("接口不存在") == true) eventsUnsupported = true
            }
    }

    /** 对方刚上报了操作记录：立刻拉一次 */
    fun refreshEvents() {
        viewModelScope.launch {
            val settings = prefs.current()
            loadPartnerEvents(settings.partnerId)
        }
    }

    // ---------- 多设备共享账号 ----------

    /**
     * 服务端判定本机登录已失效（被撤销共享 / 令牌过期）时，
     * 界面要退回登录页，不能停在一个永远刷不出数据的页面上。
     */
    private fun noteAuthError(e: Throwable?) {
        // 用真实 HTTP code + 服务端 code 判定登录失效，不再靠 message 里的中文文案猜
        if ((e as? ApiException)?.authInvalid == true) {
            state.update { it.copy(sessionRevoked = true) }
        }
    }

    /**
     * 启动时把设备身份与服务端会话对齐。
     *
     * 1.0.18 起本机 deviceId 是硬件稳定 ID（ANDROID_ID 派生），重装/清数据不变。
     * 老版本存的是安装时随机 UUID，升级后第一次启动会在这里换掉，
     * 同时让服务端把「自己这条会话」的 device_id 改成新值 —— 只改自己这条，
     * 角色、配对、权限全部原样保留，不会被当成一台新手机要求审批。
     *
     * 顺带用服务端返回的角色纠正本地缓存：被切换 / 被撤销后不必等推送到达。
     */
    private suspend fun syncDeviceIdentity() {
        val settings = prefs.current()
        if (settings.token.isBlank()) return
        val current = prefs.ensureDeviceId()
        val stable = prefs.stableDeviceId()
        val fallbackName = (Build.MANUFACTURER.orEmpty() + " " + Build.MODEL.orEmpty()).trim()
            .ifBlank { "安卓手机" }
        val deviceName = prefs.ensureDeviceName(fallbackName)

        // 已经是稳定 ID：只需让服务端把角色同步回来
        if (stable == null || current == stable) {
            api.registerDevice(current, deviceName).onSuccess { res -> applyServerRole(res.deviceRole) }
            return
        }

        // 老随机 UUID → 稳定 ID：先让服务端改会话，确认改成功才在本地落新值。
        // 服务端还是 1.0.17 时会忽略这次迁移（device.deviceId 仍是旧值），
        // 本地就继续保持旧 ID，等下次启动再试 —— 绝不单方面换掉，否则重登录会被当成新设备。
        api.registerDevice(stable, deviceName).onSuccess { res ->
            if (res.device?.deviceId == stable) {
                prefs.setDeviceId(stable)
                Log.i("TodayLinkVM", "设备标识已迁移到硬件稳定 ID")
                applyServerRole(res.deviceRole)
            } else {
                Log.i("TodayLinkVM", "服务端暂不支持设备标识迁移，保持原 deviceId")
                applyServerRole(res.deviceRole)
            }
        }
    }

    private suspend fun applyServerRole(role: String) {
        if (role.isBlank() || role == state.value.deviceRole) return
        runCatching { prefs.setDeviceRole(role) }
        state.update { it.copy(deviceRole = role) }
    }

    /** 拉本账号的设备列表与待审批申请 */
    fun loadDevices() {
        viewModelScope.launch {
            val settings = prefs.current()
            if (settings.token.isBlank()) return@launch
            api.devices().onSuccess { res ->
                state.update {
                    it.copy(
                        // 同一台手机反复登录会攒下多条同名记录。按 device_id
                        // 只留 last_seen_at 最新的那条，列表里一台手机就是一行。
                        devices = res.devices
                            .sortedByDescending { it.lastSeenAt }
                            .distinctBy { it.deviceId.ifBlank { it.id } },
                        // 审批权只属于主设备。共享设备（companion）一个申请都不该拿到，
                        // 否则界面上会冒出「同意登录」的窗口 —— 这是设计上不允许的。
                        pendingDevices = if (it.deviceRole == "owner") res.requests else emptyList(),
                        // 成功也要置位：之前只在失败分支置 true，接口正常返回时
                        // 设置页「我的设备」永远停在「正在读取设备列表…」转圈
                        devicesLoaded = true,
                    )
                }
                // 同一账号下另一台手机的机型/电量/网络：共享设备也能看到
                if (settings.userId.isNotBlank()) {
                    api.deviceStatus(settings.userId).onSuccess { status ->
                        state.update { it.copy(myDeviceStatus = status.devices) }
                    }
                }
            }.onFailure { e ->
                noteAuthError(e)
                state.update {
                    it.copy(
                        devicesLoaded = true,
                        devicesHint = when {
                            e.message?.contains("接口不存在") == true ->
                                "服务端还是 1.0.5：升到 1.0.6 后才能管理多设备"
                            it.devices.isEmpty() -> e.message ?: "设备列表读取失败"
                            else -> it.devicesHint
                        },
                    )
                }
            }
        }
    }

    /** 主设备同意某台手机共享账号（共享设备没有这个权力，直接不接） */
    fun approveDevice(requestId: String) {
        if (state.value.deviceRole != "owner") return
        viewModelScope.launch {
            api.approveDevice(requestId)
                .onSuccess {
                    state.update { s ->
                        s.copy(pendingDevices = s.pendingDevices.filterNot { r -> r.id == requestId })
                    }
                    loadDevices()
                }
                .onFailure { e -> state.update { it.copy(error = e.message ?: "同意失败") } }
        }
    }

    fun rejectDevice(requestId: String) {
        if (state.value.deviceRole != "owner") return
        viewModelScope.launch {
            api.rejectDevice(requestId)
                .onSuccess {
                    state.update { s ->
                        s.copy(pendingDevices = s.pendingDevices.filterNot { r -> r.id == requestId })
                    }
                }
                .onFailure { e -> state.update { it.copy(error = e.message ?: "操作失败") } }
        }
    }

    /** 主设备撤销某台共享手机：对方令牌立即失效 */
    fun revokeDevice(sessionId: String) {
        viewModelScope.launch {
            api.revokeDevice(sessionId)
                .onSuccess { loadDevices() }
                .onFailure { e -> state.update { it.copy(error = e.message ?: "撤销失败") } }
        }
    }

    /**
     * 切换主设备（设置-我的设备）。切换成功后立刻执行联动：
     * 停掉原主设备的定位占用、按最低档重新采集新主设备定位、立即拉一次最新点。
     * 角色与档位的最终落地统一走 applyPrimaryChange，实时推送到达时也会走同一条路径。
     */
    fun switchPrimary(sessionId: String) {
        viewModelScope.launch {
            api.switchPrimary(sessionId)
                .onSuccess { res -> applyPrimaryChange(res.primary?.deviceId.orEmpty()) }
                .onFailure { e -> state.update { it.copy(error = e.message ?: "切换主设备失败") } }
        }
    }

    /** 主设备开关某台共享设备的「自身定位展示」（默认关闭） */
    fun setLocationShare(sessionId: String, enabled: Boolean) {
        viewModelScope.launch {
            api.setLocationShare(sessionId, enabled)
                .onSuccess {
                    loadDevices()
                    refreshOverview()
                }
                .onFailure { e -> state.update { it.copy(error = e.message ?: "设置失败") } }
        }
    }

    /**
     * 主设备切换后的统一落地：所有在线设备都会收到（发起方走 switchPrimary 的成功回调，
     * 其余设备走 WebSocket 的 device:primary-changed）。
     *
     * - 档位一律切到最低档 saver，并关掉「精准寻找」临时高档位；
     * - 角色以服务端会话表为准（JWT 里的旧 role 不作依据）；
     * - 新主设备：重新注册定位并立即取点补传；原主设备：停止并释放定位占用。
     *   两套注册（服务这套 + fgTracker 那套）各自停自己的，不合并、不互相摘除；
     * - 立即拉一次服务端最新点：/locations/latest 已按主设备过滤，取到的就是新主设备的位置。
     */
    private fun applyPrimaryChange(primaryDeviceId: String) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            // 切换后定位精度回到最低档，且不允许「精准寻找」把档位临时拉高
            runCatching { prefs.setLocationMode("saver") }
            runCatching { prefs.setSeekPrecision(false) }

            // 以服务端为准刷新角色；/auth/me 每次从库读 session.role，切换即时生效
            val role = runCatching { api.me().getOrNull()?.deviceRole.orEmpty() }.getOrDefault("")
            val iAmPrimary = if (role.isNotBlank()) {
                role == "owner"
            } else {
                // 老服务端没有 /auth/me 的角色字段时，用推送里的主设备 id 兜底
                primaryDeviceId.isNotBlank() && primaryDeviceId == prefs.current().deviceId
            }
            if (role.isNotBlank()) {
                runCatching { prefs.setDeviceRole(role) }
                state.update { it.copy(deviceRole = role) }
            }

            if (BuildConfig.HAS_MAP) {
                if (iAmPrimary) {
                    // 新主设备：按最低档重新注册，服务内部会立即取点并补传
                    runCatching { TrackingService.resumeLocation(app) }
                    runCatching { startForegroundFix() }
                } else {
                    // 原主设备：停止并释放定位占用。前台那套与后台服务那套是两套独立注册，
                    // 必须各自 stop，不能合并（历史踩坑：合并会让定位直接停摆）
                    runCatching { stopForegroundFix() }
                    runCatching { TrackingService.releaseLocation(app) }
                }
            }

            loadDevices()
            refresh()
        }
    }

    /**
     * 共享设备的展示点只更新手机状态页「当前定位」一栏。
     * 绝不写 partnerPoint / ownPoint / 轨迹 / 在线判定 —— 展示点与定位点物理隔离。
     */
    private fun applyDeviceDisplayLocation(
        deviceId: String,
        point: com.todaylink.app.net.DisplayLocationDto?,
    ) {
        if (deviceId.isBlank()) return
        state.update { s ->
            s.copy(
                device = if (s.device?.deviceId == deviceId) s.device.copy(displayLocation = point) else s.device,
                partnerDevices = s.partnerDevices.map {
                    if (it.deviceId == deviceId) it.copy(displayLocation = point) else it
                },
                myDeviceStatus = s.myDeviceStatus.map {
                    if (it.deviceId == deviceId) it.copy(displayLocation = point) else it
                },
            )
        }
    }

    private suspend fun refreshOverview() {
        val settings = prefs.current()
        if (settings.partnerId.isBlank()) return
        // 重连补发可能一次回放几十条位置，逐条触发 overview 会打爆网络；
        // 1.5 秒内的多次刷新合并成一次
        val requestedAt = System.currentTimeMillis()
        if (requestedAt - lastOverviewFetchAt < 1_500L) return
        lastOverviewFetchAt = requestedAt
        api.overview(settings.partnerId, TimeUtils.today()).onSuccess { overview ->
            val now = System.currentTimeMillis()
            state.update {
                evaluateLink(
                    it.withOverviewDevice(overview).copy(
                        partnerPermissions = overview.permissions,
                        partnerLastSeen = maxOf(it.partnerLastSeen, overview.partnerLastSeen),
                        // 屏幕时长/解锁次数以系统汇总为准，操作记录页和报告页共用这一份
                        partnerUsage = overview.usage ?: it.partnerUsage,
                    ),
                    now,
                )
            }
        }
    }

    /**
     * 两台手机同时上报时，首页固定显示同一台（selectedPartnerDeviceId），
     * 不再谁后传就跳成谁；用户没选过时取最近有动静的那台。
     */
    private fun MainUiState.withOverviewDevice(overview: OverviewResponse): MainUiState {
        val devices = overview.devices.ifEmpty { listOfNotNull(overview.device) }
        val chosen = devices.firstOrNull { it.deviceId == selectedPartnerDeviceId }
            ?: devices.firstOrNull()
            ?: overview.device
        val ownerDevice = devices.firstOrNull { it.role == "owner" }
        return copy(
            device = chosen,
            partnerDevices = devices,
            selectedPartnerDeviceId = chosen?.deviceId ?: selectedPartnerDeviceId,
            // 在线判定只认主设备：共享设备那台的 ts 再新也不算「人在」
            partnerPrimaryKnown = ownerDevice != null,
            partnerPrimarySeen = ownerDevice?.ts ?: 0L,
        )
    }

    /** fat push：直接用推送里的快照更新，不发 GET；旧数据不覆盖新数据 */
    private fun applyPartnerDevice(d: DeviceStatusDto) {
        state.update { s ->
            if (s.device != null && d.deviceId == s.device.deviceId && d.ts < s.device.ts) {
                s
            } else {
                val list = if (s.partnerDevices.isEmpty()) {
                    listOf(d)
                } else {
                    s.partnerDevices.map { if (it.deviceId == d.deviceId) d else it }
                }
                val chosenId = s.selectedPartnerDeviceId.ifBlank { d.deviceId }
                val chosen = list.firstOrNull { it.deviceId == chosenId } ?: list.firstOrNull() ?: d
                val ownerDevice = list.firstOrNull { it.role == "owner" }
                s.copy(
                    device = chosen,
                    partnerDevices = list,
                    selectedPartnerDeviceId = chosen.deviceId,
                    partnerPrimaryKnown = ownerDevice != null,
                    partnerPrimarySeen = ownerDevice?.ts ?: 0L,
                )
            }
        }
    }

    // ---------- 聊天 ----------

    /**
     * 进聊天页：**本地优先**。
     *
     * 1.0.16 之前每次进入都先 `GET /api/messages`，网络回来才从 Room 读一次并上屏，
     * 弱网时就是一屏空白（超时上限 30 秒）。现在：
     *   ① 立刻从 Room 读一次上屏，毫秒级，不发起任何网络请求；
     *   ② 订阅 Room Flow，之后任何写入（实时消息 / 心跳补拉 / 发送回执 / 云同步）自动刷新；
     *   ③ 云端增量同步放后台协程，成功与否都不影响界面。
     * 只有首次使用、或清过本机记录导致本地一条都没有时才需要回源拉全量。
     */
    fun loadChat() {
        viewModelScope.launch {
            val settings = runCatching { prefs.current() }.getOrNull() ?: return@launch
            val pid = ChatStore.pairId(settings)

            // 进程在回执前被杀会留下 status=1（发送中）：既不会被补发、也不会自己收敛。
            // 只收敛当前会话，别把旧账号其它会话的在途消息一并判成失败（E-A30）
            runCatching { chatDao.recoverPending(pid) }

            val needObserve = chatObservePairId != pid || chatObserveJob?.isActive != true
            val localEmpty: Boolean
            if (needObserve) {
                // ① 只在「新起订阅」时手动读一次本地快照立即上屏。
                // 已有活跃 Flow 时再读旧快照，反而可能把刚写入的新消息覆盖回去。
                val local = runCatching {
                    chatDao.listAll(pid).map { ChatStore.dtoOf(it, settings.userId) }
                }.getOrDefault(emptyList())
                state.update { it.copy(chatMessages = local) }
                localEmpty = local.isEmpty()

                // ② 换账号 / 重新配对时重启订阅，避免把别的会话消息读进来
                chatObserveJob?.cancel()
                chatObservePairId = pid
                chatObserveJob = viewModelScope.launch {
                    chatDao.observeAll(pid).collect { rows ->
                        val myId = runCatching { prefs.current().userId }.getOrDefault(settings.userId)
                        state.update { s -> s.copy(chatMessages = rows.map { ChatStore.dtoOf(it, myId) }) }
                    }
                }
            } else {
                localEmpty = state.value.chatMessages.isEmpty()
            }

            // ③ 后台增量，不 await；本地已有记录时短期内反复进出不再上云
            syncChatInBackground(settings, pid, localEmpty)
        }
    }

    /**
     * 云端增量同步。水位取「本地最新消息时间」与「清空时刻」的较大者：
     * - 正常情况往前回溯 5 分钟重叠，靠 id 去重，抵消两端时钟偏差；
     * - 清空过记录时**不回溯**，否则刚清掉的服务端旧档会立刻被灌回来；
     * - 本地一条都没有（首次 / 清空后）才拉全量 /messages/sync。
     */
    private fun syncChatInBackground(settings: AppSettings, pid: String, localEmpty: Boolean) {
        val now = System.currentTimeMillis()
        // 本地一条都没有（首装 / 刚清空 / 换手机）必须立刻回源；
        // 其余情况至多每分钟一次增量 —— 用户反复进出聊天页不该每次都打网络。
        if (!localEmpty && now - lastChatSyncAt < CHAT_SYNC_MIN_INTERVAL_MS) return
        chatSyncJob?.cancel()
        chatSyncJob = viewModelScope.launch {
            val latest = runCatching { chatDao.latestTs(pid) }.getOrNull() ?: 0L
            val cleared = ChatStore.clearedAt(getApplication<Application>(), pid)
            val overlap = maxOf(0L, latest - CHAT_SYNC_OVERLAP_MS)
            val since = when {
                // 清空后仍保留 5 分钟回溯（但绝不越过清空水位），
                // 否则客户端时钟略快时 since 会顶到服务端最新 ts 之后，永久漏消息
                cleared > 0L -> maxOf(cleared, overlap)
                latest > 0L -> overlap
                else -> 0L
            }
            // 增量要 500 条：/api/messages 默认只回最近 100 条，
            // 离线积压时最老那批会被截断，而水位已前进，再也拉不回来
            val resp = if (since > 0L) api.messages(since, 500) else api.allMessages()
            resp.onSuccess { r ->
                // 连到还没升级的服务端时 limit 会被忽略，只回最近 100 条。
                // 满 100 就说明窗口可能被截断：再拉一次全量合并（同 id 幂等）。
                // 全量失败就整次放弃：不落库、不推进水位，下次进页面再重试，
                // 否则截断的 100 条会被当成完整数据写进去并前进水位，中间那批永远丢。
                val messages = if (since > 0L && r.messages.size >= 100) {
                    val full = api.allMessages().getOrNull() ?: return@onSuccess
                    full.messages.takeIf { it.isNotEmpty() } ?: r.messages
                } else {
                    r.messages
                }
                val saved = runCatching {
                    ChatStore.persist(
                        getApplication<Application>(), settings, messages, uploaded = true,
                    )
                }.isSuccess
                // 只在真正成功后推进水位，失败不推进，允许下次立即重试
                if (saved) lastChatSyncAt = System.currentTimeMillis()
            }
            if (settings.chatAutoSync) runCatching { pushChatToServer() }
        }
    }

    // ---------- 聊天同步 ----------

    /** 用户主动点「服务器同步至本地」：拉全量（同 id 忽略，不会覆盖本地较新的状态） */
    suspend fun pullChatFromServer(): Int {
        val settings = runCatching { prefs.current() }.getOrNull() ?: return 0
        val resp = api.allMessages().getOrElse { throw it }
        // 用户主动下载全量：放行清空水位，允许把旧档拉回来
        ChatStore.persist(
            getApplication<Application>(), settings, resp.messages,
            uploaded = true, respectClear = false,
        )
        return resp.messages.size
    }

    /** 本地 → 服务器：只推**当前会话**里 uploaded=false 的（换配对了不会把旧私聊推给新对象） */
    suspend fun pushChatToServer(): Int {
        val settings = runCatching { prefs.current() }.getOrNull() ?: return 0
        val pid = ChatStore.pairId(settings)
        val pending = runCatching { chatDao.unuploaded(pid, 500) }.getOrDefault(emptyList())
        if (pending.isEmpty()) return 0
        val ephemeral = !settings.chatRetention
        val uploaded = mutableListOf<String>()
        val normal = pending.filter { !ephemeral }
        if (normal.isNotEmpty()) {
            val req = com.todaylink.app.net.SyncMessagesRequest(
                normal.map {
                    com.todaylink.app.net.SyncMessageDto(
                        id = it.id,
                        body = it.body,
                        ts = it.ts,
                        kind = it.kind,
                        ephemeral = false,
                        quoteId = it.quoteId,
                        quoteBody = it.quoteBody,
                        quoteFrom = it.quoteFrom,
                    )
                },
            )
            api.syncMessages(req).getOrElse { throw it }
            uploaded += normal.map { it.id }
        }
        if (ephemeral) {
            // 阅后即焚一律走 POST /messages：1.0.14 起服务端就认 ephemeral 只推不存。
            // 不能塞进 /messages/sync —— 未升级的服务端不认识批量里的 ephemeral，
            // 会把本该焚掉的消息写进 messages 表，隐私语义直接破掉。
            pending.forEach { msg ->
                api.sendMessage(msg.body, ephemeral = true, id = msg.id).getOrElse { throw it }
                uploaded += msg.id
            }
        }
        if (uploaded.isEmpty()) return 0
        runCatching {
            chatDao.markUploaded(uploaded)
            // 补发成功的「未同步」气泡要收口成正常，否则标记会一直留着
            chatDao.markStatus(uploaded, ChatStore.STATUS_OK)
        }
        return uploaded.size
    }

    /** 只清本机当前会话的聊天记录，服务端不动；清完增量水位会跳过旧档 */
    fun clearLocalChat() {
        viewModelScope.launch {
            val settings = runCatching { prefs.current() }.getOrNull() ?: return@launch
            val pid = ChatStore.pairId(settings)
            // 在途的后台增量可能已算好旧水位，先取消，免得刚清完又灌回来
            chatSyncJob?.cancel()
            // 先设水位（含推进心跳进度）再删表：其它写入口会先被水位过滤掉
            ChatStore.markCleared(getApplication<Application>(), pid)
            runCatching { chatDao.deleteAll(pid) }
            state.update { it.copy(chatSyncResult = "本机聊天记录已清空") }
        }
    }

    /** 同步页的两个按钮 */
    fun syncChatToServer() {
        viewModelScope.launch {
            state.update { it.copy(chatSyncRunning = true, chatSyncResult = "正在上传…") }
            val result = runCatching { pushChatToServer() }
            state.update {
                it.copy(
                    chatSyncRunning = false,
                    chatSyncResult = result.fold(
                        onSuccess = { n -> if (n == 0) "本地没有待同步的消息" else "已上传 $n 条" },
                        onFailure = { e -> "上传失败：${e.message ?: "网络错误"}" },
                    ),
                )
            }
        }
    }

    fun syncChatFromServer() {
        viewModelScope.launch {
            state.update { it.copy(chatSyncRunning = true, chatSyncResult = "正在下载…") }
            val result = runCatching { pullChatFromServer() }
            state.update {
                it.copy(
                    chatSyncRunning = false,
                    chatSyncResult = result.fold(
                        onSuccess = { n -> "已从服务器同步 $n 条" },
                        onFailure = { e -> "下载失败：${e.message ?: "网络错误"}" },
                    ),
                )
            }
        }
    }

    fun onChatDraft(value: String) {
        state.update { it.copy(chatDraft = value.take(2000)) }
        // 「正在输入」信号节流：3 秒最多一次，且只在真的敲了字的时候发。
        // 对方那边收到后 5 秒自动熄灭，所以连续打字不需要每次都发。
        val now = System.currentTimeMillis()
        if (value.isNotBlank() && now - lastTypingSentAt > TYPING_SEND_INTERVAL_MS) {
            lastTypingSentAt = now
            viewModelScope.launch { api.sendTyping() }
        }
    }

    /**
     * 收到对方的「正在输入」。
     *
     * 用一个自增 token 做失效：连续几个信号会重开 5 秒倒计时，
     * 只有最后一个 token 的 delay 能真正把状态关掉，不会出现「先到的把后到的关了」。
     */
    private fun onPartnerTyping() {
        val token = ++typingToken
        state.update { it.copy(partnerTyping = true) }
        viewModelScope.launch {
            delay(TYPING_TIMEOUT_MS)
            if (token == typingToken) {
                state.update { it.copy(partnerTyping = false) }
            }
        }
    }

    fun sendChat() {
        val snapshot = state.value
        val body = snapshot.chatDraft.trim()
        if (body.isEmpty() || snapshot.chatSending) return

        /*
         * 引用在「按下发送」这一刻定下来。
         * 发送成功后输入框和引用条都会清空，但这一条消息必须继续带着它 ——
         * 所以先拷到局部变量，不要在执行过程中再去读 state。
         */
        val quote = snapshot.chatQuoting
        val quoteBody = quote?.let { quotePreviewOf(it) }.orEmpty()

        // 同一毫秒连点也不会撞 id（旧写法只用 currentTimeMillis）
        val tempId = "local_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(8)}"
        val temp = com.todaylink.app.net.ChatMessageDto(
            id = tempId,
            body = body,
            ts = System.currentTimeMillis(),
            mine = true,
            pending = true,
            quoteId = quote?.id.orEmpty(),
            quoteBody = quoteBody,
            quoteFrom = quote?.from.orEmpty(),
        )
        viewModelScope.launch {
            val settings = runCatching { prefs.current() }.getOrNull() ?: return@launch
            /*
             * 全部收进同一个协程，按「落本地 → 发网络 → 改状态」顺序走。
             * 旧写法把落库和发送拆成两个并发 launch，Room 的 REPLACE 谁后落地谁整行覆盖，
             * 会把已确认上传的记录改回 uploaded=false，于是每次进页面都重推一遍。
             */
            runCatching {
                ChatStore.persist(
                    getApplication<Application>(), settings, listOf(temp),
                    uploaded = false,
                    status = ChatStore.STATUS_PENDING,
                )
            }
            // 乐观上屏交给 Room Flow（上面刚写库），这里只清输入框和发送锁
            state.update { it.copy(chatDraft = "", chatSending = true, chatQuoting = null) }

            // 关闭「允许留存服务器」后，消息只走实时推送，不落服务端库
            val ephemeral = !settings.chatRetention
            api.sendMessage(
                body,
                ephemeral,
                id = tempId,
                quoteId = temp.quoteId,
                quoteBody = temp.quoteBody,
                quoteFrom = temp.quoteFrom,
            )
                .onSuccess {
                    // 服务端原样保存客户端 id，本地不用换 key；
                    // 也不把 resp.ts 写回来，否则两端时钟差会让消息在列表里跳位。
                    runCatching {
                        chatDao.markUploaded(listOf(tempId))
                        chatDao.markStatus(listOf(tempId), ChatStore.STATUS_OK)
                    }
                    state.update { it.copy(chatSending = false) }
                }
                .onFailure { e ->
                    /*
                     * 发送失败不撤气泡：状态写进 Room，重进页面仍显示「未同步」，
                     * 连上网后点右上角「本地同步至服务器」就能补发。
                     * 但「回执丢了、服务端其实已存」是另一回事：心跳/WS 可能已经把
                     * 同 id 消息写回来并标成 uploaded=true，这时不能谎报未同步。
                     */
                    val alreadyOnServer = runCatching { chatDao.uploadedOf(tempId) }.getOrNull() == true
                    runCatching {
                        chatDao.markStatus(
                            listOf(tempId),
                            if (alreadyOnServer) ChatStore.STATUS_OK else ChatStore.STATUS_FAILED,
                        )
                    }
                    state.update {
                        it.copy(
                            chatSending = false,
                            error = if (alreadyOnServer) null else (e.message ?: "发送失败，可在右上角同步"),
                        )
                    }
                }
        }
    }

    // ---------- 1.1.0 引用 / 撤回 / 图片 ----------

    /** 长按消息 → 「引用」：只记一条，输入框上方出现引用条 */
    fun quoteChat(message: com.todaylink.app.net.ChatMessageDto) {
        state.update { it.copy(chatQuoting = message) }
    }

    fun clearChatQuote() {
        state.update { it.copy(chatQuoting = null) }
    }

    /** 引用条和引用块里那行摘要：图片和表情没有正文，给个占位词 */
    private fun quotePreviewOf(message: com.todaylink.app.net.ChatMessageDto): String = when (message.kind) {
        "image" -> "[图片]"
        "sticker" -> "[表情]"
        "voice" -> "[语音]"
        "stay" -> "[位置报备]"
        else -> message.body.replace("\n", " ").take(60)
    }

    /**
     * 撤回。
     *
     * 先本地打标记再请求：用户点完立刻看到「已撤回」，不用等网络。
     * 服务端拒绝（超过 2 分钟）时要把标记撤回来，否则界面在说谎。
     */
    fun recallChat(message: com.todaylink.app.net.ChatMessageDto) {
        if (!message.mine || message.id.isBlank() || message.recalledAt > 0L) return

        val now = System.currentTimeMillis()
        // 本地先判一次 2 分钟：省掉一次必然失败的请求，提示也更即时
        if (message.ts > 0L && now - message.ts > 120_000L) {
            state.update { it.copy(error = "超过 2 分钟，撤不回了") }
            return
        }

        viewModelScope.launch {
            val optimistic = now
            runCatching { chatDao.markRecalled(message.id, optimistic) }

            api.recallMessage(message.id)
                .onSuccess { resp ->
                    if (resp.recalledAt > 0L && resp.recalledAt != optimistic) {
                        runCatching { chatDao.markRecalled(message.id, resp.recalledAt) }
                    }
                }
                .onFailure { e ->
                    runCatching { chatDao.markRecalled(message.id, 0L) }
                    state.update { it.copy(error = e.message ?: "撤回失败") }
                }
        }
    }

    /**
     * 发图片。
     *
     * 走「先上传拿地址，再发一条 kind=image 的消息」两步：
     * 图片体积和消息体积分开，聊天记录同步时只搬几百字节的地址，
     * 不会因为聊天记录里夹着 base64 把 /messages/sync 撑爆。
     */
    fun sendChatImage(uri: android.net.Uri, original: Boolean = false) {
        if (state.value.chatAttaching) return
        val quote = state.value.chatQuoting

        viewModelScope.launch {
            state.update { it.copy(chatAttaching = true, error = null) }
            try {
                val settings = runCatching { prefs.current() }.getOrNull()
                    ?: throw IllegalStateException("未登录")

                val dataUrl = withContext(Dispatchers.IO) {
                    com.todaylink.app.core.ImagePrep.toDataUrl(getApplication(), uri, original)
                } ?: throw IllegalStateException("这张图读不出来")

                val uploaded = api.uploadImage(dataUrl).getOrElse { throw it }
                if (!uploaded.ok || uploaded.url.isBlank()) {
                    throw IllegalStateException("上传失败，稍后再试")
                }

                val tempId = "local_${System.currentTimeMillis()}_${
                    java.util.UUID.randomUUID().toString().take(8)
                }"
                val quoteBody = quote?.let { quotePreviewOf(it) }.orEmpty()
                val temp = com.todaylink.app.net.ChatMessageDto(
                    id = tempId,
                    body = uploaded.url,
                    ts = System.currentTimeMillis(),
                    mine = true,
                    pending = true,
                    kind = "image",
                    quoteId = quote?.id.orEmpty(),
                    quoteBody = quoteBody,
                    quoteFrom = quote?.from.orEmpty(),
                )

                ChatStore.persist(
                    getApplication(), settings, listOf(temp),
                    uploaded = false, status = ChatStore.STATUS_PENDING,
                )
                state.update { it.copy(chatQuoting = null) }

                val ephemeral = !settings.chatRetention
                api.sendMessage(
                    uploaded.url,
                    ephemeral,
                    id = tempId,
                    kind = "image",
                    quoteId = temp.quoteId,
                    quoteBody = temp.quoteBody,
                    quoteFrom = temp.quoteFrom,
                ).onSuccess {
                    runCatching {
                        chatDao.markUploaded(listOf(tempId))
                        chatDao.markStatus(listOf(tempId), ChatStore.STATUS_OK)
                    }
                }.onFailure {
                    runCatching { chatDao.markStatus(listOf(tempId), ChatStore.STATUS_FAILED) }
                }
            } catch (e: Exception) {
                state.update { it.copy(error = e.message ?: "图片发送失败") }
            } finally {
                state.update { it.copy(chatAttaching = false) }
            }
        }
    }

    /**
     * 发一条「相册库引用」（设计规范第 5 条）。
     *
     * body 是一小段 JSON：photoIds + 封面 + 数量。服务端按 kind=album_ref 原样保存
     * （会校验 photoIds 非空），客户端点气泡时按这些 id 去相册里找图，找不到就是「已删除」。
     *
     * 走和发图一样的两步：先落本地存档（有一条 pending 气泡立刻上屏），
     * 推送成功后标成已上传；失败留在本地等「同步到服务器」重推。
     */
    fun sendAlbumRef(photoIds: List<String>, coverUrl: String) {
        if (photoIds.isEmpty()) return

        viewModelScope.launch {
            val settings = runCatching { prefs.current() }.getOrNull() ?: return@launch
            val body = runCatching {
                org.json.JSONObject()
                    .put("photoIds", org.json.JSONArray(photoIds))
                    .put("coverUrl", coverUrl)
                    .put("count", photoIds.size)
                    .put("title", "相册库引用")
                    .toString()
            }.getOrNull() ?: return@launch

            val tempId = "local_${System.currentTimeMillis()}_${
                java.util.UUID.randomUUID().toString().take(8)
            }"
            val temp = com.todaylink.app.net.ChatMessageDto(
                id = tempId,
                body = body,
                ts = System.currentTimeMillis(),
                mine = true,
                pending = true,
                kind = "album_ref",
            )
            ChatStore.persist(
                getApplication(), settings, listOf(temp),
                uploaded = false, status = ChatStore.STATUS_PENDING,
            )

            api.sendMessage(
                body,
                ephemeral = !settings.chatRetention,
                id = tempId,
                kind = "album_ref",
            ).onSuccess {
                runCatching {
                    chatDao.markUploaded(listOf(tempId))
                    chatDao.markStatus(listOf(tempId), ChatStore.STATUS_OK)
                }
            }.onFailure {
                runCatching { chatDao.markStatus(listOf(tempId), ChatStore.STATUS_FAILED) }
            }
        }
    }

    /** 发收藏的表情：和图片同一条通道，只是 kind=sticker，界面画小一点 */    fun sendSticker(url: String) {
        if (url.isBlank() || state.value.chatSending) return
        val quote = state.value.chatQuoting

        viewModelScope.launch {
            val settings = runCatching { prefs.current() }.getOrNull() ?: return@launch
            val tempId = "local_${System.currentTimeMillis()}_${
                java.util.UUID.randomUUID().toString().take(8)
            }"
            val quoteBody = quote?.let { quotePreviewOf(it) }.orEmpty()
            val temp = com.todaylink.app.net.ChatMessageDto(
                id = tempId,
                body = url,
                ts = System.currentTimeMillis(),
                mine = true,
                pending = true,
                kind = "sticker",
                quoteId = quote?.id.orEmpty(),
                quoteBody = quoteBody,
                quoteFrom = quote?.from.orEmpty(),
            )

            runCatching {
                ChatStore.persist(
                    getApplication(), settings, listOf(temp),
                    uploaded = false, status = ChatStore.STATUS_PENDING,
                )
            }
            state.update { it.copy(chatQuoting = null) }

            val ephemeral = !settings.chatRetention
            api.sendMessage(
                url,
                ephemeral,
                id = tempId,
                kind = "sticker",
                quoteId = temp.quoteId,
                quoteBody = temp.quoteBody,
                quoteFrom = temp.quoteFrom,
            ).onSuccess {
                runCatching {
                    chatDao.markUploaded(listOf(tempId))
                    chatDao.markStatus(listOf(tempId), ChatStore.STATUS_OK)
                }
            }.onFailure {
                runCatching { chatDao.markStatus(listOf(tempId), ChatStore.STATUS_FAILED) }
            }
        }
    }

    /** 语音识别结果回填草规范：不清空已有内容，接在后面 */
    fun appendChatText(text: String) {
        val piece = text.trim()
        if (piece.isEmpty()) return
        state.update {
            val merged = if (it.chatDraft.isBlank()) piece else it.chatDraft + piece
            it.copy(chatDraft = merged.take(2000))
        }
    }

    // ---------- 1.1.0 自定义表情 ----------

    fun loadStickers() {
        viewModelScope.launch {
            runCatching { stickerDao.listAll() }.getOrDefault(emptyList()).let { list ->
                state.update { it.copy(stickerFavs = list) }
            }
        }
    }

    /**
     * 收藏一张表情。
     *
     * 同时留两份：本机文件（下次点开面板立刻能画）和服务端地址（换手机后还在）。
     * 上传失败就只存本地 —— 至少本机能用，不至于整个操作白做。
     */
    fun addSticker(uri: android.net.Uri) {
        viewModelScope.launch {
            try {
                val dataUrl = withContext(Dispatchers.IO) {
                    com.todaylink.app.core.ImagePrep.toDataUrl(getApplication(), uri)
                } ?: throw IllegalStateException("这张图读不出来")

                val localPath = withContext(Dispatchers.IO) {
                    saveStickerLocally(dataUrl)
                }

                val remote = api.uploadImage(dataUrl).getOrNull()?.takeIf { it.ok }?.url.orEmpty()

                val entity = com.todaylink.app.data.StickerFavEntity(
                    id = "st_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(6)}",
                    localPath = localPath,
                    url = remote,
                    createdAt = System.currentTimeMillis(),
                )
                stickerDao.upsert(entity)
                loadStickers()
                state.update { it.copy(error = if (remote.isBlank()) "表情已存本机，但没能上传" else null) }
            } catch (e: Exception) {
                state.update { it.copy(error = e.message ?: "添加表情失败") }
            }
        }
    }

    /**
     * 把聊天里的表情保存到「表情包」栏目（不是系统相册）。
     * 图片消息不走这里；图片的“保存”仍然是保存到相册。
     */
    fun saveStickerFromMessage(url: String) {
        if (url.isBlank()) return
        viewModelScope.launch {
            try {
                if (stickerDao.listAll().any { it.url == url }) {
                    android.widget.Toast.makeText(
                        getApplication(), "这个表情已经在表情包里了", android.widget.Toast.LENGTH_SHORT,
                    ).show()
                    return@launch
                }
                val localPath = withContext(Dispatchers.IO) {
                    val dir = java.io.File(getApplication<Application>().filesDir, "stickers").apply { mkdirs() }
                    val file = java.io.File(dir, "st_${System.currentTimeMillis()}.jpg")
                    when {
                        url.startsWith("http", ignoreCase = true) -> {
                            java.net.URL(url).openStream().use { input ->
                                file.outputStream().use { out -> input.copyTo(out) }
                            }
                        }
                        url.startsWith("data:", ignoreCase = true) -> {
                            val b64 = url.substringAfter("base64,", "")
                            if (b64.isBlank()) return@withContext ""
                            file.writeBytes(android.util.Base64.decode(b64, android.util.Base64.DEFAULT))
                        }
                        else -> return@withContext ""
                    }
                    file.absolutePath
                }
                if (localPath.isBlank()) throw IllegalStateException("表情下载失败")

                stickerDao.upsert(
                    com.todaylink.app.data.StickerFavEntity(
                        id = "st_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(6)}",
                        localPath = localPath,
                        url = url,
                        createdAt = System.currentTimeMillis(),
                    ),
                )
                loadStickers()
                android.widget.Toast.makeText(
                    getApplication(), "已保存到表情包", android.widget.Toast.LENGTH_SHORT,
                ).show()
            } catch (e: Exception) {
                state.update { it.copy(error = e.message ?: "保存表情失败") }
            }
        }
    }

    /**
     * 把上传用的 dataUrl 落成本机文件。
     *
     * 不直接把 dataUrl 字符串存进 Room：每张表情会被撑成几百 KB 的 base64 文本，
     * 列表一读就要解一次码，滚起来会卡。
     */
    private fun saveStickerLocally(dataUrl: String): String {
        return runCatching {
            val base64 = dataUrl.substringAfter("base64,", "")
            if (base64.isEmpty()) return ""
            val bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
            val dir = java.io.File(getApplication<Application>().filesDir, "stickers")
            dir.mkdirs()
            val file = java.io.File(dir, "st_${System.currentTimeMillis()}.jpg")
            file.writeBytes(bytes)
            file.absolutePath
        }.getOrDefault("")
    }

    fun removeSticker(id: String) {
        viewModelScope.launch {
            runCatching { stickerDao.delete(id) }
            loadStickers()
        }
    }

    // ---------- 1.1.0 备忘录 ----------

    /** 订阅本地表：UI 直接跟 Room 走，增删改都不用再手动刷新一次 */
    fun observeMemos() {
        if (memoJob?.isActive == true) return
        memoJob = viewModelScope.launch {
            memoDao.observeAll().collect { list ->
                state.update { it.copy(memos = list) }
            }
        }
    }

    /**
     * 保存一条备忘录（新建或改已有）。
     *
     * 先写本地再推服务端：备忘录是私人草稿，本地写成功就该算「保存好了」，
     * 网络那一步失败只会上云失败，不影响用户继续用。
     */
    fun saveMemo(
        id: String,
        title: String,
        content: String,
        kind: String,
        planDate: String,
        done: Boolean,
        pinned: Boolean,
    ) {
        val realId = id.ifBlank {
            "memo_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(6)}"
        }
        val entity = com.todaylink.app.data.MemoEntity(
            id = realId,
            title = title.trim().take(120),
            content = content.trim().take(4000),
            kind = if (kind == "plan") "plan" else "note",
            planDate = if (kind == "plan") planDate.take(10) else "",
            done = done,
            pinned = pinned,
            updatedAt = System.currentTimeMillis(),
            deleted = false,
        )
        viewModelScope.launch {
            runCatching { memoDao.upsert(entity) }
            pushMemosInBackground()
        }
    }

    fun toggleMemoDone(id: String) {
        viewModelScope.launch {
            val current = memoDao.byId(id) ?: return@launch
            val next = current.copy(done = !current.done, updatedAt = System.currentTimeMillis())
            runCatching { memoDao.upsert(next) }
            pushMemosInBackground()
        }
    }

    /** 删除写墓碑：换机拉全量时，这条「删掉」也要同步得过去 */
    fun deleteMemo(id: String) {
        viewModelScope.launch {
            runCatching { memoDao.softDelete(id, System.currentTimeMillis()) }
            pushMemosInBackground()
        }
    }

    fun clearMemos() {
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            runCatching {
                memoDao.listAll().forEach { memoDao.upsert(it.copy(deleted = true, updatedAt = now)) }
            }
            pushMemosInBackground()
        }
    }

    private fun pushMemosInBackground() {
        memoPushJob?.cancel()
        memoPushJob = viewModelScope.launch {
            // 连点保存时不要一条一条推，等手停了再整批镜像
            delay(600)
            runCatching {
                val rows = memoDao.listAllWithDeleted()
                api.syncMemos(
                    com.todaylink.app.net.SyncMemosRequest(
                        rows.map {
                            com.todaylink.app.net.MemoDto(
                                id = it.id,
                                title = it.title,
                                content = it.content,
                                kind = it.kind,
                                planDate = it.planDate,
                                done = it.done,
                                pinned = it.pinned,
                                updatedAt = it.updatedAt,
                                deleted = it.deleted,
                            )
                        },
                    ),
                )
            }
        }
    }

    /** 刷新「今天在这个 App 里待了多久」：已落库的部分 + 当前这一段 */
    fun refreshSelfUsage() {
        viewModelScope.launch {
            val key = com.todaylink.app.core.SelfUsageRecorder.dayKey()
            val stored = runCatching { selfUsageDao.byDate(key)?.foregroundMs }.getOrNull() ?: 0L
            val live = com.todaylink.app.core.SelfUsageRecorder.currentSessionMs()
            state.update { it.copy(selfUsageMs = stored + live) }
        }
    }

    /** 换机后把服务端那份拉回来；同 id 以「更新时间更新的」为准 */
    fun pullMemos() {
        viewModelScope.launch {
            runCatching {
                val resp = api.memos().getOrElse { throw it }
                val incoming = resp.memos.map {
                    com.todaylink.app.data.MemoEntity(
                        id = it.id,
                        title = it.title,
                        content = it.content,
                        kind = it.kind,
                        planDate = it.planDate,
                        done = it.done,
                        pinned = it.pinned,
                        updatedAt = it.updatedAt,
                        deleted = it.deleted,
                    )
                }
                // 本地更新的不能被旧副本盖回去
                val merged = incoming.filter { remote ->
                    val local = runCatching { memoDao.byId(remote.id) }.getOrNull()
                    local == null || remote.updatedAt >= local.updatedAt
                }
                if (merged.isNotEmpty()) memoDao.upsertAll(merged)
            }
        }
    }

    // ---------- 1.1.0 语音 ----------

    /**
     * 发语音消息。
     *
     * 音频先上传拿地址，消息体只存地址 + 时长 ——
     * 和图片同一个理由：聊天记录同步时搬的是几百字节，不是几百 KB。
     */
    fun sendChatVoice(localPath: String, durationMs: Long) {
        if (state.value.chatAttaching) return
        val quote = state.value.chatQuoting

        viewModelScope.launch {
            state.update { it.copy(chatAttaching = true, error = null) }
            try {
                val settings = runCatching { prefs.current() }.getOrNull()
                    ?: throw IllegalStateException("未登录")

                val dataUrl = withContext(Dispatchers.IO) { fileToDataUrl(localPath, "audio/wav") }
                    ?: throw IllegalStateException("录音文件读不出来")

                val uploaded = api.uploadImage(dataUrl).getOrElse { throw it }
                if (!uploaded.ok || uploaded.url.isBlank()) {
                    throw IllegalStateException(uploaded.message.ifBlank { "语音上传失败" })
                }

                val tempId = "local_${System.currentTimeMillis()}_${
                    java.util.UUID.randomUUID().toString().take(8)
                }"
                val quoteBody = quote?.let { quotePreviewOf(it) }.orEmpty()
                val temp = com.todaylink.app.net.ChatMessageDto(
                    id = tempId,
                    body = uploaded.url,
                    ts = System.currentTimeMillis(),
                    mine = true,
                    pending = true,
                    kind = "voice",
                    quoteId = quote?.id.orEmpty(),
                    quoteBody = quoteBody,
                    quoteFrom = quote?.from.orEmpty(),
                    durationMs = durationMs,
                )

                ChatStore.persist(
                    getApplication(), settings, listOf(temp),
                    uploaded = false, status = ChatStore.STATUS_PENDING,
                )
                state.update { it.copy(chatQuoting = null) }

                val ephemeral = !settings.chatRetention
                api.sendMessage(
                    uploaded.url,
                    ephemeral,
                    id = tempId,
                    kind = "voice",
                    quoteId = temp.quoteId,
                    quoteBody = temp.quoteBody,
                    quoteFrom = temp.quoteFrom,
                    durationMs = durationMs,
                ).onSuccess {
                    runCatching {
                        chatDao.markUploaded(listOf(tempId))
                        chatDao.markStatus(listOf(tempId), ChatStore.STATUS_OK)
                    }
                }.onFailure {
                    runCatching { chatDao.markStatus(listOf(tempId), ChatStore.STATUS_FAILED) }
                }
            } catch (e: Exception) {
                state.update { it.copy(error = e.message ?: "语音发送失败") }
            } finally {
                state.update { it.copy(chatAttaching = false) }
                runCatching { java.io.File(localPath).delete() }
            }
        }
    }

    /**
     * 长按语音消息 → 转文字。
     *
     * 和录音无关：语音已经发出去了，这里只是把那条消息的音频再送去识别一次。
     * 服务端 /api/asr 只接受本站 /uploads/ 下的文件，所以直接传消息里的相对地址，
     * 不需要客户端再上传一遍。
     *
     * 结果只放内存（chatTranscripts）：
     * 转写是「我现在想看看他说了什么」的临时需求，不值得为它加一张表。
     * 退出聊天页再进来就没了，再转一次也就几秒。
     */
    fun transcribeMessage(message: com.todaylink.app.net.ChatMessageDto) {
        val id = message.id
        if (id.isBlank() || message.kind != "voice") return
        if (state.value.chatTranscripts.containsKey(id)) return
        if (state.value.chatTranscribingId == id) return

        val url = message.body
        if (!url.startsWith("/uploads/")) {
            state.update { it.copy(error = "这条语音在本机没有可识别的副本") }
            return
        }

        viewModelScope.launch {
            state.update { it.copy(chatTranscribingId = id, error = null) }
            try {
                val result = api.transcribe(url).getOrElse { throw it }
                if (!result.ok || result.text.isBlank()) {
                    throw IllegalStateException(result.message.ifBlank { "没听清，换一段试试" })
                }
                state.update {
                    it.copy(chatTranscripts = it.chatTranscripts + (id to result.text.trim()))
                }
            } catch (e: Exception) {
                state.update { it.copy(error = e.message ?: "转文字失败") }
            } finally {
                state.update { it.copy(chatTranscribingId = "") }
            }
        }
    }

    /** 本地文件 → data URL（base64）。上传接口统一走 JSON，不另开 multipart */
    private fun fileToDataUrl(path: String, mime: String): String? = runCatching {
        val file = java.io.File(path)
        if (!file.exists() || file.length() <= 0L) return null
        val bytes = file.readBytes()
        val base64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        "data:$mime;base64,$base64"
    }.getOrNull()

    /** 「最后活跃」的人话版本；和「没有新数据」区分开，避免用户误以为对方在线 */
    private fun activeLabel(lastSeen: Long, now: Long): String {
        if (lastSeen <= 0L) return "暂无活跃记录"
        val d = (now - lastSeen).coerceAtLeast(0L)
        return when {
            d < 60_000L -> "刚刚活跃"
            d < 3_600_000L -> "${d / 60_000L} 分钟前活跃"
            d < 86_400_000L -> "${d / 3_600_000L} 小时前活跃"
            else -> "${d / 86_400_000L} 天前活跃"
        }
    }

    private suspend fun pollPartnerPresence() {
        val settings = prefs.current()
        if (settings.partnerId.isBlank() || settings.token.isBlank()) return
        api.partnerPresence(settings.partnerId).onSuccess { presence ->
            val now = System.currentTimeMillis()
            state.update {
                evaluateLink(
                    it.copy(partnerLastSeen = maxOf(it.partnerLastSeen, presence.lastSeen)),
                    now,
                )
            }
            syncNotice()
        }
    }

    /** 状态翻转时才弹页面消息：掉线弹红、恢复弹绿，不会每 20 秒重复打扰 */
    private fun syncNotice() {
        val s = state.value
        if (s.partnerDisconnected && !notifiedOffline) {
            notifiedOffline = true
            _notices.tryEmit(LinkNotice.PartnerOffline(s.lastUpdateLabel))
            appendLinkRecord(online = false)
        } else if (!s.partnerDisconnected && notifiedOffline) {
            notifiedOffline = false
            _notices.tryEmit(LinkNotice.PartnerOnline)
            appendLinkRecord(online = true)
        }
    }

    /** 连接记录落盘（SharedPreferences + JSON），重启不丢 */
    private fun appendLinkRecord(online: Boolean) {
        val now = System.currentTimeMillis()
        val list = (loadLinkRecords() + LinkRecord(now, online)).takeLast(100)
        saveLinkRecords(list)
        state.update { it.copy(linkRecords = list.reversed()) }
    }

    private fun loadLinkRecords(): List<LinkRecord> {
        val raw = prefs.kvGet("link_records") ?: return emptyList()
        return runCatching {
            org.json.JSONArray(raw).let { arr ->
                (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    LinkRecord(o.getLong("ts"), o.getBoolean("online"))
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun saveLinkRecords(list: List<LinkRecord>) {
        val arr = org.json.JSONArray()
        list.forEach { r ->
            arr.put(org.json.JSONObject().put("ts", r.ts).put("online", r.online))
        }
        prefs.kvPut("link_records", arr.toString())
    }

    /**
     * 判断对方是否「已断开连接」。
     *
     * 依据是对方**主设备**最后一次有动静的时间：主设备的心跳、主设备的位置点。
     * 账号级心跳不能用 —— 同一个账号的第二台手机（共享设备）只要开着，
     * 就会把账号刷成「在线」，即使人真正带着的主设备已经关机。
     *
     * 只有认不出主设备是哪台时（老服务端 / 对方刚配对还没上报过状态），
     * 才回落到账号级时间，行为和以前一致。
     */
    private fun evaluateLink(s: MainUiState, now: Long): MainUiState {
        val lastSeen = partnerEffectiveSeen(s)
        // 自己的通道都不在线时，无法判断对方状态，交给顶部的「重连中/离线」徽标表达
        val canJudge = s.realtime == RealtimeStatus.Online
        val silent = if (canJudge && lastSeen > 0) now - lastSeen else 0L
        val disconnected = canJudge && lastSeen > 0 && silent > PARTNER_OFFLINE_MS
        // 5 分钟没动静先给软提示，避免「一直不提示」或「稍微卡一下就报断开」
        val stale = canJudge && lastSeen > 0 && silent > PARTNER_STALE_MS && !disconnected
        return s.copy(
            partnerDisconnected = disconnected,
            partnerStale = stale,
            // 「更新于」取心跳和位置点里较新的那个：人坐着不动时位置点不再刷新，
            // 但心跳还在，不能因此显示成「几分钟前更新」
            lastUpdateLabel = updateLabel(lastSeen),
        )
    }

    /** 对方最后活动时间：认得出主设备就用主设备，否则用账号级心跳兜底 */
    private fun partnerEffectiveSeen(s: MainUiState): Long {
        val pointTs = s.partnerPoint?.ts ?: 0L
        return if (s.partnerPrimaryKnown) {
            maxOf(s.partnerPrimarySeen, pointTs)
        } else {
            maxOf(s.partnerLastSeen, pointTs)
        }
    }

    private fun computeDistance(own: LocationPoint?, partner: PointDto?): Double? {
        if (own == null || partner == null) return null
        return GeoUtils.distanceMeters(own.lat, own.lon, partner.lat, partner.lon)
    }

    private fun updateLabel(ts: Long): String {
        if (ts <= 0L) return "--"
        val diff = System.currentTimeMillis() - ts
        return if (diff < 60_000L) "刚刚" else TimeUtils.dateTimeLabel(ts)
    }

    override fun onCleared() {
        realtime.disconnect()
        stopForegroundFix()
        super.onCleared()
    }

    companion object {
        /**
         * 对方多久没有任何心跳/上报才算「已断开连接」。
         *
         * 直接用服务端 alive.ts 的同一个常量，不在这里另立一个数：
         * 之前界面是 15 分钟、后台失联通知是 12 分钟，结果通知先响、界面还停在黄色
         * 「可能已离线」，用户会以为通知发错了。判定阈值只能有一个来源。
         */
        private const val PARTNER_OFFLINE_MS = PresenceResponse.OFFLINE_AFTER_MS
        /** 5 分钟没有心跳/位置 → 黄色「可能已离线」，比红字更早提醒，但不发通知 */
        private const val PARTNER_STALE_MS = 5 * 60_000L
        /** 「正在输入」上行节流：3 秒一次。对方侧 5 秒自动熄灭，所以不会出现闪烁 */
        private const val TYPING_SEND_INTERVAL_MS = 3_000L
        /** 「正在输入」下行失效：5 秒没有新信号就当对方停了 */
        private const val TYPING_TIMEOUT_MS = 5_000L
    }
}
