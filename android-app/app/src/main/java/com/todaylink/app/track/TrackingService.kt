package com.todaylink.app.track

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.todaylink.app.BuildConfig
import com.todaylink.app.MainActivity
import com.todaylink.app.R
import com.todaylink.app.TodayLinkApp
import com.todaylink.app.core.AppPrefs
import com.todaylink.app.core.ChatPresence
import com.todaylink.app.core.GeoUtils
import com.todaylink.app.core.ScreenTimeline
import com.todaylink.app.core.RuntimeHealthRecorder
import com.todaylink.app.core.TimeUtils
import com.todaylink.app.data.AppDatabase
import com.todaylink.app.data.LocationPoint
import com.todaylink.app.data.LocationRepository
import com.todaylink.app.data.StayEventEntity
import com.todaylink.app.net.ApiClient
import com.todaylink.app.net.RealtimeEvent
import com.todaylink.app.notify.ChatNotifier
import com.todaylink.app.net.preview
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger

/**
 * 位置守护前台服务：
 * - 持续记录 GPS / 网络定位
 * - 每 30 秒或每 10 个点批量上传
 * - 每 5 分钟刷新设备状态、屏幕使用、通话统计与行程
 */
class TrackingService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var maintenanceJob: Job? = null

    private lateinit var prefs: AppPrefs
    private lateinit var repo: LocationRepository
    private lateinit var uploader: Uploader
    private lateinit var api: com.todaylink.app.net.ApiClient
    // 注意：不能在这里直接用 applicationContext，Service 构造时 base context 还没附着
    private val stepCounter by lazy { StepCounter(applicationContext) }

    /**
     * 1.0.17 两级运动门禁：先传感器、后定位。复用 [stepCounter] 的步数源，
     * 不额外注册 TYPE_STEP_COUNTER，也不新增任何定位注册（铁律：两套注册不合并）。
     */
    private val motionGate by lazy { MotionGate(applicationContext) }

    private var tracker: LocationTracker? = null

    /**
     * 当前档位的精度门槛。心跳兜底取点要用它 —— 心跳作用域里拿不到 startPrimaryTracker
     * 的局部 mode，存一份字段比把 mode 提升成全局更不容易被后续改动带偏。
     */
    private var currentAccuracyFilterM = 60f

    /** 上一次「定位兜底」请求的时刻，防止心跳周期内重复请求 */
    private var lastFallbackFixAt = 0L

    /* ────────────────── 自适应采样 ──────────────────
     *
     * 档位决定策略，见 SamplingPolicy。这里只负责三件事：
     *   1) 喂输入：最近一次位置 / 速度 / 连续静止时长 / 城区（缓存，绝不在这里等网络）
     *   2) 15 秒定时评估一次——不能只靠定位回调，静止降到 600 s 后回调很稀，
     *      光等回调会导致「走起来了还要等到下一个点才升档」
     *   3) 间隔变化时调 tracker.updateInterval() 重注册，不动 minDistance
     */
    private val samplingPolicy = SamplingPolicy()
    private var policyTier = SamplingTier.BALANCED
    private var stillAnchor: Location? = null
    private var lastMoveAt = 0L
    private var lastSampledLocation: Location? = null
    private var lastPolicyEvalAt = 0L
    private var adaptiveJob: Job? = null

    /**
     * 主设备切换后的定位占用开关。
     *
     * 原主设备降为共享设备时只摘掉**主定位注册**，服务本身继续跑：
     * 状态上报、消息推送、以及（若用户主动开启）低精度展示点都还要用。
     * 绝不把两套既有注册（服务 tracker + MainViewModel.fgTracker）合并。
     */
    @Volatile private var locationReleased = false

    /**
     * 共享设备「自身定位展示」的独立低精度注册。
     * 只用 NETWORK_PROVIDER（最低精度档），点直接 POST 到展示接口，
     * 不写 Room、不进 location_points / trips / stays，因此不计入手机定位与轨迹。
     */
    private var displayListener: android.location.LocationListener? = null

    /**
     * 在线到达 / 离开判定。**常驻内存**，服务重启会丢状态 ——
     * 丢了只是这一段的「到达」要重新攒证据，不会产生错误事件，所以不做持久化。
     */
    private val stayEngine = StayDepartureEngine()

    /* ── 精准寻找：开启方 3 分钟没移动就自动关 ── */
    private var seekAnchorSteps = -1f
    private var seekAnchorLat = 0.0
    private var seekAnchorLon = 0.0
    private var seekLastMoveAt = 0L
    @Volatile private var stayConfigLoadedAt = 0L

    private val eventCollector by lazy { DeviceEventCollector(applicationContext) }
    private val pushClient by lazy { com.todaylink.app.net.RealtimeClient(applicationContext) }
    private val pushScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var pushStarted = false

    /**
     * 熄屏 / 亮屏瞬间落到时间轴。
     * 靠 3 分钟采样只能做到「±9 分钟」，动态广播能拿到精确时刻，
     * 使用时长对账才对得上系统。
     */
    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            ScreenTimeline.record(applicationContext)
            // 亮屏/熄屏也会改变亮度、前台应用等状态，顺手同步一次设备状态
            requestStatusUpload(intent?.action ?: "screen")
            /*
             * 熄屏 = 一段使用行为的自然终点：
             * 屏幕关闭时立即上传这段时间的操作记录。
             *
             * 这里先把这段时间攒下的应用切换收口，再立刻上传一次：
             * 不攒到 15 分钟的统计周期，对方看到的是「刚才这一小时干了什么」，
             * 而不是要等到下一次批量。
             */
            if (intent?.action == android.content.Intent.ACTION_SCREEN_OFF) {
                scope.launch {
                    val n = runCatching { eventCollector.collectAppEvents() }.getOrDefault(0)
                    Log.i(TAG, "[熄屏] 收口应用事件 +$n 条，立即上传这一段")
                    runCatching { safeUpload(force = true) }
                }
            }
        }
    }
    private var screenReceiverRegistered = false

    /**
     * 设备状态「变更即传」：电量/充电/网络变化不再等 3 分钟心跳。
     * 3 秒合并 + 30 秒节流，避免广播风暴把上传打满。
     */
    private val statusReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            requestStatusUpload(intent?.action ?: "status")
        }
    }
    private var statusReceiverRegistered = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var statusSyncJob: Job? = null
    @Volatile private var lastStatusUploadAt = 0L
    /**
     * 网络变化（urgent）专用的短节流打点。
     * 必须和常规打点分开：onCapabilitiesChanged 会被系统频繁回调，
     * 若共用 lastStatusUploadAt，每次 urgent 都会把常规打点顶到「刚刚」，
     * 于是 60 秒维护兜底的 30 秒门被挤掉，反而出现状态长时间不刷新。
     */
    @Volatile private var lastUrgentStatusUploadAt = 0L

    /**
     * 上一次「维护循环兜底刷新」的打点。
     *
     * 不能拿 [lastStatusUploadAt] 当判据：它是在 launch 出去的协程里赋值的，
     * 比这一跳的 now 晚几毫秒，于是下一跳算出来的间隔是 60000-几毫秒，
     * 正好卡在 `>= 60_000` 门外，跳过一次变成两跳一次。
     * 这个打点在调度处同步写入，间隔才是真的 60 秒。
     */
    @Volatile private var lastStatusTickAt = 0L

    @Volatile private var lastPointTs = 0L
    @Volatile private var lastLat = 0.0
    @Volatile private var lastLon = 0.0

    /** 上一个被采纳的点的精度，用来挡住「差的点盖掉好的点」 */
    @Volatile private var lastAccuracy = Float.MAX_VALUE

    /** 上传互斥：定位回调和维护循环可能同时触发上传，串起来避免重复提交 */
    private val uploadLock = Mutex()
    private val pendingPoints = AtomicInteger(0)
    @Volatile private var lastUploadAt = 0L
    @Volatile private var lastMaintainAt = 0L
    @Volatile private var lastHeartbeatAt = 0L
    // 步数水位由 MotionGate 内部维护（两级判定需要它自己的采样窗口），不再在这里存一份

    override fun onCreate() {
        super.onCreate()
        // running 只由 onStartCommand 在 startForeground 成功后置位（见 ensureForeground）。
        // 这里提前置 true 会让「后台拉起被拒、服务崩了」被 watchdog 误判成还活着，
        // 保活链就此断掉（E-A03）。
        prefs = AppPrefs(applicationContext)
        repo = LocationRepository(AppDatabase.get(applicationContext))
        uploader = Uploader(applicationContext)
        api = com.todaylink.app.net.ApiClient(applicationContext)
        // 先用本地缓存的阈值把引擎跑起来（离线也能判定），再去拉服务端最新的
        scope.launch {
            applyCachedStayConfig()
            refreshStayConfig()
        }
        createChannel()
        runCatching {
            ContextCompat.registerReceiver(
                this,
                screenReceiver,
                android.content.IntentFilter().apply {
                    addAction(android.content.Intent.ACTION_SCREEN_ON)
                    addAction(android.content.Intent.ACTION_SCREEN_OFF)
                    addAction(android.content.Intent.ACTION_USER_PRESENT)
                },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            screenReceiverRegistered = true
            // 服务刚起来先记一次当前状态，避免第一段没有起点
            ScreenTimeline.record(applicationContext)
        }

        // 设备状态「变更即传」：电池广播是粘性的，注册时会立刻回调一次，服务启动即同步
        runCatching {
            ContextCompat.registerReceiver(
                this,
                statusReceiver,
                android.content.IntentFilter().apply {
                    addAction(android.content.Intent.ACTION_BATTERY_CHANGED)
                    addAction(android.content.Intent.ACTION_POWER_CONNECTED)
                    addAction(android.content.Intent.ACTION_POWER_DISCONNECTED)
                },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            statusReceiverRegistered = true
        }
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java)
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) =
                    requestStatusUpload("network-up", coalesce = false, urgent = true)

                override fun onLost(network: Network) =
                    requestStatusUpload("network-lost", coalesce = false, urgent = true)

                // WiFi ⇄ 蜂窝切换、运营商/制式变化时网络对象不变，只有 caps 变；
                // 原来不监听这个回调，切换后要等下一次 60 秒兜底才上报，看起来就是「推送不及时」
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                    requestStatusUpload("network-caps", coalesce = false, urgent = true)
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        }
    }

    /**
     * 采集一次设备状态并立即上传；短时间内多次触发会合并，30 秒内只发一次。
     *
     * [coalesce] 只对广播有意义：电池/网络广播经常连发，等 3 秒合并成一次。
     * 维护循环的每分钟兜底本来就不会连发，等这 3 秒只会让 [lastStatusUploadAt]
     * 往后漂，把节奏从 60 秒拖成 120 秒，所以它传 false。
     */
    private fun requestStatusUpload(
        reason: String,
        coalesce: Boolean = true,
        /** 网络类变化：必须让对方马上看到，用短节流，不被 30 秒硬节流挡掉 */
        urgent: Boolean = false,
    ) {
        if (!scope.isActive) return
        val now = System.currentTimeMillis()
        // 省电：网络类变化仍 3 秒内送达；电池/屏幕广播前台 30 秒合并，后台放宽到 120 秒
        val minGap = when {
            urgent -> 3_000L
            TodayLinkApp.appInForeground -> 30_000L
            else -> 120_000L
        }
        // 两条通道各自计时，互不挤占
        if (urgent) {
            if (now - lastUrgentStatusUploadAt < minGap) return
            lastUrgentStatusUploadAt = now
        } else {
            if (now - lastStatusUploadAt < minGap) return
            lastStatusUploadAt = now
        }
        /*
         * 打点必须放在调度处同步写：原来写在 launch 里面，多个广播排队时
         * 每个 job 都还没到赋值那一步，节流判据形同虚设；而且后来的广播会
         * cancel 掉前一个 job（包括已经排到队首、马上要执行的那个），
         * 结果一次状态都没传出去。现在只有「需要合并」的广播才互相顶掉。
         */
        val work: suspend () -> Unit = {
            runCatching {
                repo.insertDeviceStatus(DeviceStatusCollector(applicationContext).collect())
                safeUpload()
            }.onFailure { Log.w(TAG, "status sync failed ($reason)", it) }
            Log.i(TAG, "device status synced ($reason)")
        }
        if (coalesce || urgent) {
            // 电池/屏幕广播连发、onCapabilitiesChanged 抖动都会反复回调。
            // 全部合并成最后一次再采集一次，否则每 3 秒就插一条 device_status
            // + 一次 fat push，库和对端状态都会被刷爆。urgent 窗口短一些，
            // 兼顾「网络切换要马上让对方看到」。
            val wait = if (urgent) 800L else 3_000L
            statusSyncJob?.cancel()
            statusSyncJob = scope.launch {
                delay(wait)
                work()
            }
        } else {
            // 60 秒维护 tick：立即执行，不与广播/网络变化抢同一个 job
            scope.launch { work() }
        }
    }

    /**
     * startForegroundService 拉起的服务必须在 5 秒内进前台，否则系统会抛
     * ForegroundServiceDidNotStartInTimeException；Android 12+ 从后台拉起前台服务
     * 还会抛 ForegroundServiceStartNotAllowedException。两种情况都不能让 running
     * 停在 true，否则 watchdog（心跳）以为服务还活着，永远不再补拉（E-A03 / E-A26）。
     */
    private fun ensureForeground(reason: String): Boolean = try {
        startForegroundNotification()
        running = true
        true
    } catch (e: Exception) {
        running = false
        Log.e(TAG, "startForeground failed ($reason), stopping service", e)
        stopSelf()
        false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELEASE_LOCATION -> {
                // 无地图 Key 轻量包没有定位占用
                if (!BuildConfig.HAS_MAP) return START_STICKY
                // 主设备被切走：只摘主定位注册，服务其余能力保留。
                // 这条指令可能把服务从后台重新拉起，所以同样要先确保进前台。
                if (!ensureForeground("release")) return START_NOT_STICKY
                locationReleased = true
                runCatching { tracker?.stop() }
                tracker = null
                Log.i(TAG, "primary location released (device is companion now)")
                refreshDisplayTracker()
                return START_STICKY
            }
            ACTION_RESUME_LOCATION -> {
                if (!BuildConfig.HAS_MAP) return START_STICKY
                // 成为新主设备：按当前（切换后已置为最低档）档位重新注册，立即取点
                if (!ensureForeground("resume")) return START_NOT_STICKY
                locationReleased = false
                scope.launch {
                    runCatching { startPrimaryTracker(prefs.current()) }
                        .onFailure { e -> Log.e(TAG, "tracker resume failed", e) }
                    // start() 里的 requestFresh 会在 1~2 秒内给一个点；等它落库再补传，
                    // 否则这一轮上传的是空队列，新主设备的定位要等下个节拍才出去
                    delay(3_000L)
                    runCatching { safeUpload(force = true) }
                    refreshDisplayTracker()
                }
                return START_STICKY
            }
        }
        // running 只在 startForeground 成功之后才置位，失败时复位并安全停止
        if (!ensureForeground("start")) return START_NOT_STICKY
        Log.i(TAG, "onStartCommand action=${intent?.action}")
        // 后台保活：系统闹钟每 3 分钟唤醒一次发心跳 / 补传位置
        HeartbeatReceiver.scheduleNext(this)

        if (maintenanceJob?.isActive != true) {
            scope.launch {
                val settings = prefs.current()
                if (!settings.backgroundCollectionEnabled || settings.token.isBlank()) {
                    stopSelf()
                    return@launch
                }

                // 定位器启动失败不能让整个维护协程死掉，
                // 否则心跳/上传会跟着一起停，对方会误判「已断开连接」
                runCatching { stepCounter.start() }
                if (BuildConfig.HAS_MAP) {
                    // 运动门禁与采集一起启停；传感器不可用时它会输出 UNKNOWN 证据，不会挡住定位
                    runCatching {
                        motionGate.attachStepSource(stepCounter)
                        motionGate.start()
                    }.onFailure { e -> Log.w(TAG, "motion gate start failed", e) }
                    runCatching { startPrimaryTracker(settings) }
                        .onFailure { e -> Log.e(TAG, "tracker start failed", e) }
                    // 共享设备是否开启「自身定位展示」：这里对一次账，推送里也会再对一次
                    refreshDisplayTracker()
                }

                // 操作记录（开关机 / 应用切换）：开机补一条，再把积压的应用事件收一遍
                runCatching {
                    eventCollector.recordBootIfNeeded()
                    eventCollector.collectAppEvents()
                }

                // 消息推送通道：只要采集服务活着就保持一条 WebSocket，
                // 对方发消息时能第一时间发通知（界面自己的连接挂了也不影响推送）
                startPushClient(settings)

                // 服务被系统重启后先把积压的数据补传一次
                safeUpload(force = true)
                Log.i(TAG, "maintenance loop start")
                maintenanceLoop()
            }.also { maintenanceJob = it }
        }

        return START_STICKY
    }

    /**
     * 主设备定位注册：切换主设备时会被单独摘掉 / 重开。
     *
     * 进程里同时存在两套注册是设计如此 —— 服务这套负责后台按档位采集，
     * MainViewModel.fgTracker 那套负责前台快速刷新，不要为了「只剩一套」去动它们。
     * 换实例前显式摘掉旧监听（start() 里的 stop() 摘不掉上一个实例）。
     */
    private fun startPrimaryTracker(settings: com.todaylink.app.core.AppSettings) {
        if (!BuildConfig.HAS_MAP) return
        // 共享设备不占用主定位：这个判据落在 AppPrefs 里，服务被系统重启后依然有效
        if (locationReleased || settings.deviceRole == "companion") {
            Log.i(TAG, "skip primary tracker: this device is not the primary")
            return
        }
        runCatching { tracker?.stop() }
        tracker = null
        // 精准寻找：临时把挡位拉到最高；正常情况按用户档位（切换后已被置为 saver）
        val mode = if (settings.seekPrecision) SEEK_MODE else resolveMode(settings.locationMode)
        currentAccuracyFilterM = mode.accuracyFilterM
        val t = LocationTracker(applicationContext)
        // 采集侧被拒的点全部留痕（去重 / 精度回退 / 陈旧 / 网络盖 GNSS），便于事后回溯
        t.onRejected = { loc, reason ->
            Log.i(
                TAG,
                "loc rejected reason=$reason provider=${loc.provider} " +
                    "acc=${if (loc.hasAccuracy()) loc.accuracy else -1f} ts=${loc.time}",
            )
        }
        t.start(
            intervalMs = mode.intervalMs,
            minDistanceM = mode.minDistanceM,
            useGps = mode.useGps,
            useNetwork = mode.useNetwork,
        ) { location ->
            onLocation(location, mode.accuracyFilterM)
            noteForSampling(location)
        }
        tracker = t

        // 自适应采样只作用于三个普通档位；精确采集固定 5 秒，不受策略影响
        policyTier = SamplingTier.from(settings.locationMode)
        samplingPolicy.reset()
        stillAnchor = null
        lastSampledLocation = null
        lastPolicyEvalAt = 0L
        lastMoveAt = System.currentTimeMillis()
        startAdaptiveLoop(enabled = !settings.seekPrecision)

        Log.i(
            TAG,
            "primary tracker started mode=${settings.locationMode} tier=${policyTier.wire} " +
                "interval=${mode.intervalMs}ms adaptive=${!settings.seekPrecision}",
        )
    }

    /** 每收到一个点：更新移动锚点与最近位置，然后立即评估一次（定时器之外的第二条触发） */
    private fun noteForSampling(location: Location) {
        val now = System.currentTimeMillis()
        val anchor = stillAnchor
        val moved = anchor == null ||
            anchor.distanceTo(location) >= 30f ||
            (location.hasSpeed() && location.speed >= 1.0f)
        if (moved) {
            stillAnchor = location
            lastMoveAt = now
        }
        lastSampledLocation = location
        evaluateSampling()
    }

    /** 15 秒一次（前台）/ 60 秒一次（后台）：静止到点时能自动降频，走起来时不必等下一个稀疏点 */
    private fun startAdaptiveLoop(enabled: Boolean) {
        if (!BuildConfig.HAS_MAP) return
        adaptiveJob?.cancel()
        adaptiveJob = null
        if (!enabled) return
        adaptiveJob = scope.launch {
            while (isActive) {
                // 省电：后台不需要 15 秒级响应，降到 60 秒；前台保持 15 秒让升档更跟手
                delay(if (TodayLinkApp.appInForeground) 15_000L else 60_000L)
                runCatching { evaluateSampling() }
            }
        }
    }

    /**
     * 评估并应用采样间隔。
     * 任何异常都退回「保持现有注册」，绝不让策略把追踪搞停。
     */
    private fun evaluateSampling() {
        val loc = lastSampledLocation ?: return
        if (locationReleased) return
        val now = System.currentTimeMillis()
        // 节流必须放在「起 regeo 协程」之前：原来放在后面，缓存没命中时每个唤醒
        // 都会 launch 一条 resolve，5 秒节流根本挡不住，后台无限并发刷高德配额（E-A19）。
        if (now - lastPolicyEvalAt < 5_000L) return
        lastPolicyEvalAt = now
        val urbanKnown = UrbanDetector.cached(loc.latitude, loc.longitude)
        if (urbanKnown == null) {
            // 后台补判定，不阻塞；下一个 15 秒周期就能用上。
            // resolve 内部有 in-flight 去重且失败也写短 TTL 缓存，不会堆请求。
            val lat = loc.latitude
            val lon = loc.longitude
            scope.launch {
                runCatching {
                    val gcj = GeoUtils.wgs84ToGcj02(lat, lon)
                    UrbanDetector.resolve(applicationContext, gcj.first, gcj.second)
                }
            }
        }

        val speed = when {
            loc.hasSpeed() -> loc.speed.toDouble()
            stillAnchor != null && loc.time > stillAnchor!!.time -> {
                stillAnchor!!.distanceTo(loc) / ((loc.time - stillAnchor!!.time) / 1000.0)
            }
            else -> 0.0
        }
        val decision = runCatching {
            samplingPolicy.evaluate(
                SamplingInput(
                    tier = policyTier,
                    speedMps = speed.coerceAtLeast(0.0),
                    stillMs = now - lastMoveAt,
                    urban = urbanKnown ?: false,
                    nowMs = now,
                ),
            )
        }.getOrNull() ?: return

        if (decision.holding) return
        val ok = runCatching { tracker?.updateInterval(decision.intervalMs) == true }.getOrDefault(false)
        if (ok) {
            Log.i(
                TAG,
                "sampling interval=${decision.intervalMs}ms reason=${decision.reason} " +
                    "speed=${String.format("%.1f", speed)} still=${(now - lastMoveAt) / 1000}s " +
                    "urban=${urbanKnown}",
            )
        }
    }

    /** 按服务端会话状态决定要不要开低精度展示点；开关默认关闭，主设备恒不开 */
    private fun refreshDisplayTracker() {
        if (!BuildConfig.HAS_MAP) return
        scope.launch {
            val settings = prefs.current()
            val mine = runCatching { api.devices() }.getOrNull()?.getOrNull()
                ?.devices?.firstOrNull { it.deviceId == settings.deviceId }
            val enabled = mine?.role == "companion" && mine.shareLocation
            if (enabled) startDisplayTracker() else stopDisplayTracker()
        }
    }

    /** 最低精度档：只注册 NETWORK_PROVIDER（2 分钟 / 100 米），不开 GPS */
    @Suppress("MissingPermission")
    private fun startDisplayTracker() {
        if (displayListener != null) return
        val granted =
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager ?: return
        val provider = android.location.LocationManager.NETWORK_PROVIDER
        if (!runCatching { lm.isProviderEnabled(provider) }.getOrDefault(false)) return
        val cb = object : android.location.LocationListener {
            override fun onLocationChanged(location: Location) = postDisplayPoint(location)
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) = Unit
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
        }
        runCatching {
            lm.requestLocationUpdates(provider, 120_000L, 100f, cb, android.os.Looper.getMainLooper())
            displayListener = cb
            // 冷启动先用缓存点顶一下，别让用户等两分钟才看到这一栏
            runCatching { lm.getLastKnownLocation(provider) }.getOrNull()?.let { postDisplayPoint(it) }
        }.onFailure { displayListener = null }
    }

    private fun stopDisplayTracker() {
        displayListener?.let { cb ->
            runCatching {
                (getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager)
                    ?.removeUpdates(cb)
            }
        }
        displayListener = null
    }

    /** 展示点只发独立接口，服务端写独立表；绝不写本地定位库、不进轨迹 */
    private fun postDisplayPoint(location: Location) {
        val lat = location.latitude
        val lon = location.longitude
        if (!GeoUtils.isCoordValid(lat, lon)) return
        val now = System.currentTimeMillis()
        if (location.time > 0 && now - location.time > 5 * 60_000L) return
        scope.launch {
            runCatching {
                api.postDisplayLocation(
                    lat = lat,
                    lon = lon,
                    ts = if (location.time > 0) location.time else now,
                    accuracy = if (location.hasAccuracy()) location.accuracy else 0f,
                    provider = location.provider.orEmpty().ifBlank { "network" },
                )
            }
        }
    }

    /** 所有被丢弃的点都带原因码落日志：不静默清洗，日志就是本机可回溯证据 */
    private fun reject(location: Location, reason: String, extra: String = "") {
        Log.i(
            TAG,
            "loc rejected reason=$reason provider=${location.provider} " +
                "acc=${if (location.hasAccuracy()) location.accuracy else -1f} " +
                "ts=${location.time} src=${tracker?.sourceSnapshot()} $extra",
        )
    }

    private fun onLocation(location: Location, accuracyFilterM: Float) {
        // 主设备被切走后可能还有在途回调：绝不写成本机的定位点/轨迹点。
        // 展示点走 postDisplayPoint 那条独立通道，不经过这里。
        if (locationReleased) { reject(location, "NOT_PRIMARY"); return }
        /*
         * 1.3.0：精度过滤只保留一个硬上限，剩下的交给服务端。
         *
         * 原来是按档位丢（balanced 60m / saver 180m），后果是「人在室内」时
         * 网络定位 80~150m 的点全被本地扔掉 —— 对方看到的就是定位停更。
         * 而这些点对「人在哪栋楼、有没有换地方」仍然有效，不该由客户端单方面判死。
         *
         * 现在只挡 200m 以上这种明显不能用粗定位，其余全部上传；
         * 服务端用全量上下文清洗（跳飞点已在 /locations/batch 里挡掉）。
         * accuracyFilterM 保留在签名里，是为了不动 track 层的调用契约。
         */
        val accuracy = if (location.hasAccuracy()) location.accuracy else Float.MAX_VALUE
        if (accuracy > HARD_ACCURACY_LIMIT_M) { reject(location, "ACCURACY_TOO_COARSE"); return }

        // 系统在服务重启后可能补发旧点，超过 90 秒的一律不要，
        // 否则对方看到的是几分钟前的位置，看起来就像"定位不准"。
        val now = System.currentTimeMillis()
        if (location.time > 0 && (now - location.time > 90_000L || location.time - now > 60_000L)) {
            reject(location, "STALE_OR_FUTURE")
            return
        }

        val lat = location.latitude
        val lon = location.longitude
        if (!GeoUtils.isCoordValid(lat, lon)) { reject(location, "INVALID_COORD"); return }

        val movedM = if (lastLat == 0.0 && lastLon == 0.0) {
            Double.MAX_VALUE
        } else {
            GeoUtils.distanceMeters(lastLat, lastLon, lat, lon)
        }
        val ts = if (location.time > 0) location.time else now

        /*
         * 1.0.17 两级运动判定：Stage 1 传感器门禁（陀螺仪 / 线性加速度 / 步数），
         * 只有它放行才进入 Stage 2 侦测「定位是否开始移动」。
         *
         * 旧实现是 `movedM >= 30 || stepDelta >= 3` 的「或」：步数传感器不可用
         * （deltaSince 返回 -1）时完全退化成只看 GPS 位移，定位漂移直接被写成
         * moving=true 上传 —— 这就是「定位乱跳 + 数据乱传」的链路。
         * 现在传感器证据为 UNKNOWN 时明确标未知（reason=S1_UNKNOWN_NO_FALLBACK），
         * 不会静默把漂移当移动，也不会静默把「没有传感器」当成「0 步」。
         */
        val motion = motionGate.decide(
            lastLat, lastLon, lastPointTs, lat, lon, ts,
            prevAccuracy = lastAccuracy, accuracy = accuracy,
        )
        val steps = motion.stepsDelta
        val moving = motion.moving
        Log.i(
            TAG,
            "motion ${motion.reason} moving=$moving conf=${motion.confidence} " +
                "src=${tracker?.sourceSnapshot()} | ${motion.evidence}",
        )

        if (ts - lastPointTs < 5_000L &&
            GeoUtils.distanceMeters(lastLat, lastLon, lat, lon) < 5.0
        ) {
            reject(location, "NEAR_DUPLICATE")
            return
        }

        /*
         * 1.3.0：不再因为「新点精度比上一个差 2 倍」就丢弃。
         *
         * 那条规则本意是压住 8m ↔ 47m 的来回跳，但它同时把「走出室内后第一个
         * 网络点」这类有效信息也丢了；而且判断依赖上一个*已采纳*点，
         * 一旦某个好点进来，后面一串 40~60m 的点全被判回退。
         * 展示端已经按精度画圈、服务端也有清洗视图，重复过滤只会让数据变少。
         */

        lastPointTs = ts
        lastLat = lat
        lastLon = lon
        lastAccuracy = accuracy

        val point = LocationPoint(
            id = "${ts}_${lat}_${lon}",
            ts = ts,
            timestamp = TimeUtils.isoOf(ts),
            localDate = TimeUtils.dateOf(ts),
            lat = lat,
            lon = lon,
            accuracy = accuracy,
            speed = if (location.hasSpeed()) location.speed else 0f,
            bearing = if (location.hasBearing()) location.bearing else 0f,
            provider = location.provider.orEmpty(),
            steps = steps,
            moving = moving,
        )

        scope.launch {
            runCatching { repo.insertPoint(point) }
            // 在线判定：吃同一个点，产出「到达 / 离开」事件（不额外注册定位，不加耗电）
            runCatching {
                judgeStay(point)
            }
            runCatching { noteSeekMovement(point) }
            val pending = pendingPoints.incrementAndGet()
            val uploadNow = System.currentTimeMillis()
            // 位置是强实时数据，不能和统计类共用「攒 20 点 / 3 分钟」的批量策略：
            // 前台 10 秒、后台 30 秒最多一次；未上传的点仍在库里，由 uploadPending 兜底补传。
            // 后台原来是 60 秒，和 60 秒的采样间隔叠加后，最坏情况对方要等 2 分钟才看到新位置；
            // 采样已经调到 30 秒，这里跟着降到 30 秒，最坏延迟约 1 分钟。
            val minGapMs = if (TodayLinkApp.appInForeground) 10_000L else 30_000L
            if (pending >= 5 || uploadNow - lastUploadAt > minGapMs) {
                val sinceLast = uploadNow - lastUploadAt
                // 和 TodayLinkLoc（采集侧）分开记：定位「慢」到底是没采到点，还是采到了没上传，
                // 看这两条日志的时间差就能定位到具体是哪一段。
                Log.i(
                    TAG,
                    "upload trigger pending=$pending sinceLast=${sinceLast}ms " +
                        "fg=${TodayLinkApp.appInForeground}",
                )
                // 成功后才推进窗口：safeUpload 里 tryLock 失败 / 无网 / 异常 /
                // 服务端 ok:false 都会返回 false，点还没传出去，计数和窗口必须保留，
                // 否则下一轮会误以为已经传过（E-A21）。
                if (safeUpload()) {
                    lastUploadAt = System.currentTimeMillis()
                    pendingPoints.set(0)
                }
            }
        }
    }

    /**
     * 统一上传入口：
     * - 没网直接跳过，避免每次超时 15 秒白耗电
     * - 已有上传在跑就跳过本轮，下一轮会补上（未上传标记还在库里）
     */
    /* ────────────────────────── 精准寻找对方 ──────────────────────────
     *
     * 场景：两个人要碰面，普通挡位（30 秒 / 15 米）不够细，凑到 50 米内还在互相找。
     * 打开这个开关后定位提到 5 秒 / 3 米，双方地图上的点几乎实时。
     *
     * 但它是个**临时**状态：开启方站着不动 3 分钟，说明人已经到了（或者放弃找了），
     * 这时候继续 5 秒一次纯属浪费电 —— 所以自动关掉，挡位切回用户原来选的那一档，
     * 位置停在最后一次采到的点上（不额外做什么，点本来就停在原地）。
     */

    private fun noteSeekMovement(point: LocationPoint) {
        val now = System.currentTimeMillis()
        val snap = stepCounter.snapshot()
        if (seekAnchorSteps < 0f) {
            seekAnchorSteps = snap
            seekAnchorLat = point.lat
            seekAnchorLon = point.lon
            seekLastMoveAt = now
            return
        }
        val stepsDelta = if (snap >= 0f) (snap - seekAnchorSteps) else 0f
        val far = GeoUtils.distanceMeters(seekAnchorLat, seekAnchorLon, point.lat, point.lon)
        if (stepsDelta >= 20f || far >= 30.0) {
            seekAnchorSteps = snap
            seekAnchorLat = point.lat
            seekAnchorLon = point.lon
            seekLastMoveAt = now
        }
    }

    /**
     * 每分钟跑一次：开着精准寻找、又连续 3 分钟没有移动 → 自动关闭并重启服务切回原挡位。
     * 步数在这里也兜一层：没有定位点时（静止不动，GPS 不出点）也要能判断「有没有动」。
     */
    private suspend fun checkSeekWatchdog() {
        val settings = runCatching { prefs.current() }.getOrNull() ?: return
        if (!settings.seekPrecision) {
            seekAnchorSteps = -1f
            return
        }
        val now = System.currentTimeMillis()
        if (seekLastMoveAt == 0L) {
            seekLastMoveAt = now
            return
        }
        val snap = stepCounter.snapshot()
        if (seekAnchorSteps >= 0f && snap >= 0f && snap - seekAnchorSteps >= 20f) {
            seekAnchorSteps = snap
            seekLastMoveAt = now
            return
        }
        if (now - seekLastMoveAt >= 3 * 60_000L) {
            Log.i(TAG, "[精准寻找] 3 分钟未移动，自动关闭（位置停在原地）")
            runCatching { prefs.setSeekPrecision(false) }
            seekAnchorSteps = -1f
            seekLastMoveAt = 0L
            // 重启服务，让 tracker 按用户原来的挡位重新起（和切换挡位走同一条路）
            stopSelf()
            runCatching { start(applicationContext) }
        }
    }

    /* ────────────────────────── 在线到达 / 离开判定 ──────────────────────────
     *
     * 数据流：onLocation 采纳一个点 → 点位入库 → 同一个点喂给 StayDepartureEngine
     *        → 吐出 arrived / departed → 落本地 stay_events → 立刻上报（不攒批量）
     *        → 服务端入表并给对方发一条 kind=stay 的消息。
     *
     * 为什么上报不等批量：报备的价值就在「马上知道」。攒到下一次 15 分钟的批量上传，
     * 对方看到的「你到学校了」已经晚了十几分钟，等于没报。
     */

    private val cfgJson = kotlinx.serialization.json.Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** 启动时先用本地缓存把引擎跑起来：没网也能判定，只是阈值可能是旧版本下发的 */
    private suspend fun applyCachedStayConfig() {
        val raw = runCatching { prefs.current().stayConfigJson }.getOrDefault("")
        if (raw.isBlank()) return
        runCatching {
            val dto = cfgJson.decodeFromString(com.todaylink.app.net.AppConfigDto.serializer(), raw)
            stayEngine.updateConfig(dto.toStayConfig())
            val c = stayEngine.currentConfig()
            Log.i(TAG, "[判定] 阈值(缓存) stay=${c.stayRadiusM}m leave=${c.leaveRadiusM}m grace=${c.graceMs}ms")
        }
    }

    /** 拉服务端阈值。30 分钟一次，失败也照记节拍，避免离线时每一分钟都去撞墙 */
    private suspend fun refreshStayConfig() {
        val now = System.currentTimeMillis()
        if (now - stayConfigLoadedAt < 30 * 60_000L) return
        stayConfigLoadedAt = now
        api.config().onSuccess { resp ->
            if (!resp.ok) return@onSuccess
            val dto = resp.config
            stayEngine.updateConfig(dto.toStayConfig())
            runCatching {
                prefs.setStayConfigJson(
                    cfgJson.encodeToString(com.todaylink.app.net.AppConfigDto.serializer(), dto),
                )
            }
            val c = stayEngine.currentConfig()
            Log.i(
                TAG,
                "[判定] 阈值(服务端) stay=${c.stayRadiusM}m leave=${c.leaveRadiusM}m " +
                    "minStay=${c.minStayMs}ms grace=${c.graceMs}ms report@${c.autoReportStayMs}ms " +
                    "move=${c.minMoveSteps}steps/${c.moveDistanceM}m idle=${c.idleMs}ms",
            )
        }.onFailure {
            Log.w(TAG, "[判定] 拉配置失败，沿用缓存的阈值: ${it.message}")
        }
    }

    /** 事件落库 + 立即上报。地址解析失败不影响事件本身，只是文案退化成坐标 */
    private suspend fun judgeStay(point: LocationPoint) {
        // 引擎不是线程安全的：定位回调和维护循环都可能进来，状态推进必须在锁内完成。
        // 锁只包住 onPoint（纯内存计算，微秒级），后面的地址解析和网络请求都在锁外。
        val events = synchronized(stayEngine) {
            // 步数是「静止」的主判据：point.steps 是距上一个采纳点的增量，没有计步器时是 -1
            stayEngine.onPoint(
                lat = point.lat,
                lon = point.lon,
                accuracy = point.accuracy,
                speed = point.speed,
                ts = point.ts,
                stepsDelta = point.steps,
            )
        }
        // 被闸门拒掉时留一条低噪日志：一天最多几十条，排查「为什么没报」时全靠它
        stayEngine.lastRejectReason?.let { reason ->
            if (reason == StayReason.NotMoved || reason == StayReason.StillMoving) {
                Log.i(TAG, "[判定] 暂不报到达：$reason steps=${point.steps}")
            }
        }
        if (events.isEmpty()) return

        var inserted = false
        for (event in events) {
            val arrived = event is StayEvent.Arrived
            val kind = if (arrived) "arrived" else "departed"
            val address = resolveAddress(event.lat, event.lon)
            val entity = StayEventEntity(
                id = "${event.key}_$kind",
                ts = event.at,
                localDate = TimeUtils.dateOf(event.at),
                kind = kind,
                stayKey = event.key,
                lat = event.lat,
                lon = event.lon,
                radiusM = if (arrived) {
                    (event as StayEvent.Arrived).radiusM
                } else {
                    stayEngine.currentConfig().stayRadiusM
                },
                address = address,
                durationMs = if (event is StayEvent.Departed) event.durationMs else 0L,
                reason = event.reason.wire,
            )
            runCatching { repo.insertStayEvent(entity) }
                .onSuccess { inserted = true }
                .onFailure { Log.w(TAG, "[判定] 事件落库失败: ${it.message}") }

            Log.i(
                TAG,
                "[判定] $kind key=${event.key} at=${TimeUtils.isoOf(event.at)} " +
                    "reason=${event.reason.wire} addr=$address dur=${entity.durationMs}",
            )
        }
        if (inserted) uploadStayEventsNow()
    }

    private suspend fun resolveAddress(lat: Double, lon: Double): String = runCatching {
        // 库里存的是 WGS-84，逆地理编码要 GCJ-02
        val g = GeoUtils.wgs84ToGcj02(lat, lon)
        com.todaylink.app.ui.AddressResolver.reverse(applicationContext, g.first, g.second)
    }.getOrDefault("")

    private suspend fun uploadStayEventsNow() {
        val pending = runCatching { repo.unuploadedStayEvents(20) }.getOrDefault(emptyList())
        if (pending.isEmpty()) return
        val request = com.todaylink.app.net.StayEventsRequest(
            pending.map {
                com.todaylink.app.net.StayEventDto(
                    id = it.id,
                    ts = it.ts,
                    kind = it.kind,
                    stayKey = it.stayKey,
                    lat = it.lat,
                    lon = it.lon,
                    radiusM = it.radiusM,
                    address = it.address,
                    durationMs = it.durationMs,
                    reason = it.reason,
                )
            },
        )
        api.uploadStayEvents(request)
            .onSuccess { resp ->
                // 服务端 ok:false 时不能标记已上传，否则这批事件再不补传（E-A01 同一路径）
                if (resp.ok) {
                    runCatching { repo.markStayEventsUploaded(pending.map { e -> e.id }) }
                    Log.i(TAG, "[判定] 上报 ${pending.size} 条事件")
                } else {
                    Log.w(TAG, "[判定] 事件被服务端拒绝(ok=false): ${resp.message}")
                }
            }
            .onFailure { Log.w(TAG, "[判定] 事件上报失败，等下一轮补传: ${it.message}") }
    }

    /**
     * @return 是否真的把待上传队列跑完了。false = 没网 / 锁没拿到 / 抛异常 /
     *         服务端有 ok:false 的失败；这时点位仍留在库里（未标记已上传），
     *         调用方不能推进上传窗口，下一轮必须重传（E-A21）。
     */
    private suspend fun safeUpload(force: Boolean = false): Boolean {
        if (!isNetworkAvailable()) return false
        if (!uploadLock.tryLock()) {
            Log.w(TAG, "upload skipped: another upload in flight")
            return false
        }
        return try {
            val ok = uploader.uploadPending()
            if (!ok) Log.w(TAG, "upload finished with failures, will retry next round")
            if (force && ok) lastUploadAt = System.currentTimeMillis()
            ok
        } catch (e: Exception) {
            Log.w(TAG, "upload failed", e)
            false
        } finally {
            uploadLock.unlock()
        }
    }

    private fun isNetworkAvailable(): Boolean {
        return runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return@runCatching false
            val caps = cm.getNetworkCapabilities(network) ?: return@runCatching false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(true)
    }

    private suspend fun maintenanceLoop() {
        // 1 分钟一跳：用户关掉共享能立刻停；重活（统计/行程/清理）仍按 15 分钟做
        var ticks = 0
        while (currentCoroutineContext().isActive) {
            // 单轮异常不能把整个循环带走，否则服务活着但什么都不干
            try {
                runMaintenanceTick()
                if (BuildConfig.HAS_MAP) runCatching { checkSeekWatchdog() }
                runCatching { refreshStayConfig() }
                /*
                 * 计步器兜底重试。
                 *
                 * 华为端实测：服务启动时没给「计步」权限，registerListener 返回 false 而不是抛异常，
                 * 于是整个进程生命周期里一条步数都收不到，上报的 steps 恒为 0。
                 * 用户之后在权限页授权了也不会自愈 —— 这里每分钟补一次，成本跟一次传感器注册。
                 */
                runCatching { if (!stepCounter.isRegistered) stepCounter.start() }
                ticks += 1
                if (ticks % 5 == 0) Log.i(TAG, "alive @${TimeUtils.isoOf(System.currentTimeMillis())}")
                /*
                 * 每 5 分钟确认一次心跳闹钟还在。
                 *
                 * scheduleNext 现在自己保证「已排期且未触发就不重排」，重复调没有副作用；
                 * 但如果 ROM 在某个时刻把闹钟清掉了，服务自己是察觉不到的——
                 * 等到进程被回收那一刻才发现「没人叫我了」，就来不及了。
                 * 服务活着的时候顺手把发动机保养一遍，成本是一次 AlarmManager 调用。
                 */
                if (ticks % 5 == 0) {
                    runCatching { HeartbeatReceiver.scheduleNext(this@TrackingService) }
                    // 展示开关的对账兜底：推送丢了也能在 5 分钟内跟上
                    runCatching { refreshDisplayTracker() }
                }
            } catch (e: Exception) {
                Log.e(TAG, "maintenance tick failed", e)
            }
            // 省电：前台 60 秒一跳（用户能看到状态变化）；退到后台降到 3 分钟，
            // 和心跳闹钟同频，避免熄屏/切后台后每分钟醒来采集状态并上传一次
            delay(if (TodayLinkApp.appInForeground) 60_000L else 180_000L)
        }
    }

    private suspend fun runMaintenanceTick() {
        val settings = prefs.current()
        if (!settings.backgroundCollectionEnabled) {
            stopSelf()
            return
        }
        val now = System.currentTimeMillis()
        // 在线心跳：静止时没有位置点，靠它告诉服务端「人还在」，
        // 否则对方首页会把「没动」误判成「已断开连接」
        if (now - lastHeartbeatAt >= 3 * 60_000L) {
            lastHeartbeatAt = now
            // 让 3 分钟系统闹钟（HeartbeatReceiver）知道「服务刚心跳过」，
            // 进程没被冻结时闹钟就只做兜底检查，不再重复发一遍 presence/上传/快照
            lastServiceHeartbeatAt = now
            // 屏幕状态采样：UsageStatsCollector 靠它剔除熄屏区间，校正使用时长
            ScreenTimeline.record(applicationContext, now)
            val ok = runCatching { api.presence() }.isSuccess
            Log.i(TAG, "heartbeat ${if (ok) "ok" else "failed"} @${TimeUtils.isoOf(now)}")
            updateNotification(now)
            // 操作记录与心跳同频：3 分钟收一次并补传，
            // 否则对方首页要等 15 分钟的统计循环，看起来像「更新不及时」
            runCatching { eventCollector.collectAppEvents() }
            val uploadOk = safeUpload()
            /*
             * 后台运行稳定性必须同时吃服务内的心跳/上传信号。
             *
             * 之前只有 HeartbeatReceiver（系统闹钟）会记 onAlive 并上报小时桶；
             * 前台服务本身每 3 分钟也在 presence + 上传，却没有告诉稳定性记录器。
             * 结果：服务活着、数据也在传，页面却显示长时间未响应、稳定率接近 0。
             * 现在两条保活通道谁成功都算「有响应」，并顺手把当前小时桶同步给服务端。
             */
            if (ok || uploadOk) {
                RuntimeHealthRecorder.onAlive(applicationContext, now)
            }
            runCatching { RuntimeHealthRecorder.reportSnapshot(applicationContext, api) }

            /*
             * 定位兜底（1.1.10）。
             *
             * 线上实测：设备状态每 30~60 秒一条、心跳在线、聊天正常，
             * 但定位点数量骤降。持续注册的 requestLocationUpdates
             * 在部分 ROM 上会被单独冻结（前台服务还在，定位回调却不再来）——
             * 这是「进程活着、数据停了」的典型形态，光看在线状态发现不了。
             *
             * 心跳由系统闹钟唤醒，不受这条冻结影响，所以在这里主动要一次单次定位：
             * 只在超过 10 分钟没有新点时做，静态下与 600s 采样同一量级，不会额外耗电。
             */
            if (BuildConfig.HAS_MAP &&
                now - (lastSampledLocation?.time ?: 0L) >= FALLBACK_FIX_GAP_MS &&
                now - lastFallbackFixAt >= FALLBACK_FIX_GAP_MS
            ) {
                lastFallbackFixAt = now
                val filter = currentAccuracyFilterM
                runCatching {
                    tracker?.requestFresh { loc -> onLocation(loc, filter) }
                }
                Log.i(TAG, "fallback fix requested (no point for ${(now - (lastSampledLocation?.time ?: 0L)) / 60000}min)")
            }
        }
        /*
         * 设备状态兜底刷新（1 分钟）。
         *
         * 原来只有两条触发路径：电池广播（「变更即传」）和 15 分钟的维护循环。
         * 问题在于电池广播只在**电量数字变化**时才来 —— 插着电充到 100% 之后
         * 电量一直不动，广播就再也不响了；插拔电源同理，只要不动就不响。
         * 实测部分机型的状态记录间隔可达 7~11 分钟，
         * 对方看到的就是「更新于 10 分钟前」，而屏幕亮度 / 音量 / 蓝牙 / 省电模式
         * 这些根本没有广播可听，只能靠轮询。
         *
         * 采集本身很便宜（BatteryManager + StatFs + 几次 Settings 读），
         * 耗电的大头是流量统计，已经在 DeviceStatusCollector 里做了 5 分钟缓存。
         */
        // 省电：设备状态不需要 1 分钟一条；前台 55 秒兜底，后台放宽到约 3 分钟
        val statusGapMs = if (TodayLinkApp.appInForeground) 55_000L else 170_000L
        if (now - lastStatusTickAt >= statusGapMs) {
            lastStatusTickAt = now
            requestStatusUpload("tick", coalesce = false)
        }

        if (lastMaintainAt == 0L || now - lastMaintainAt >= 15 * 60_000L) {
            lastMaintainAt = now
            runCatching { maintain() }
        }
    }

    private suspend fun maintain() {
        val settings = prefs.current()
        if (!settings.backgroundCollectionEnabled) {
            stopSelf()
            return
        }
        val today = TimeUtils.today()
        runCatching { repo.rebuildDay(today) }
        // 操作记录增量采集：和 15 分钟的统计循环同频，攒一批由 Uploader 一起传
        runCatching { eventCollector.collectAppEvents() }
        runCatching { uploader.refreshDailyReports(today) }
        safeUpload(force = true)
    }

    /**
     * 推送通道：只认 chat:message，收到就发通知。
     * 走服务而不是界面，是为了「人在别的 tab / App 退到后台」时也能收到。
     */
    private fun startPushClient(settings: com.todaylink.app.core.AppSettings) {
        if (pushStarted) return
        if (settings.token.isBlank()) return
        pushStarted = true
        val label = settings.partnerAlias.ifBlank { settings.partnerName.ifBlank { "对方" } }
        pushScope.launch {
            pushClient.events.collect { event ->
                // 另一台手机申请共享账号：后台也要能收到，点通知回 App 直接弹审批窗
                if (event is com.todaylink.app.net.RealtimeEvent.DeviceRequest) {
                    runCatching {
                        com.todaylink.app.notify.DeviceNotifier.notifyRequest(
                            this@TrackingService,
                            event.deviceName,
                        )
                    }
                    return@collect
                }
                // 主设备切换 / 共享设备展示开关变化：立刻重新对一次定位占用，
                // 不用等 5 分钟的维护循环
                if (event is com.todaylink.app.net.RealtimeEvent.PrimaryChanged ||
                    event is com.todaylink.app.net.RealtimeEvent.LocationShareChanged
                ) {
                    refreshDisplayTracker()
                    return@collect
                }
                if (event !is com.todaylink.app.net.RealtimeEvent.Chat) {
                    // 服务端判定对方失联 / 恢复：前台服务在跑的时候也要能弹通知
                    if (event is com.todaylink.app.net.RealtimeEvent.PartnerAlive) {
                        runCatching {
                            if (event.online) {
                                com.todaylink.app.notify.DeviceNotifier
                                    .clearPartnerOffline(this@TrackingService)
                            } else {
                                com.todaylink.app.notify.DeviceNotifier.notifyPartnerOffline(
                                    this@TrackingService,
                                    label,
                                    event.silentMinutes,
                                )
                            }
                        }
                        Log.i(TAG, "partner alive=${event.online} silent=${event.silentMinutes}min")
                    }
                    return@collect
                }
                val msg = event.message
                if (msg.body.isBlank()) return@collect
                // 记下推送进度：心跳轮询看到这条已经处理过，不会再弹第二次
                com.todaylink.app.core.ChatSync.markSeen(this@TrackingService, msg.ts)
                if (ChatPresence.open) {
                    Log.d(TAG, "chat push suppressed: chat screen visible")
                    return@collect
                }
                ChatNotifier.notify(this@TrackingService, "$label 发来消息", msg.preview())
                Log.i(TAG, "chat push posted @${TimeUtils.timeLabel(msg.ts)}")
            }
        }
        pushClient.connect(settings.serverUrl, settings.token)
        Log.i(TAG, "push client started")
    }

    // 无地图 Key 轻量包不再宣称「共享位置」，通知文案按构建能力区分
    private fun notifTitle(): String =
        if (BuildConfig.HAS_MAP) getString(R.string.notif_tracking_title) else "TodayLink · 后台服务运行中"

    private fun notifText(): String =
        if (BuildConfig.HAS_MAP) getString(R.string.notif_tracking_text) else "设备状态与消息提醒保持连接，可在应用内随时停止"

    private fun notifChannelName(): String =
        if (BuildConfig.HAS_MAP) getString(R.string.notif_channel_tracking) else "后台服务"

    private fun startForegroundNotification() {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(com.todaylink.app.notify.NotifyIcon.BRAND)
            .setLargeIcon(com.todaylink.app.notify.NotifyIcon.large(this))
            .setContentTitle(notifTitle())
            .setContentText(notifText())
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // 完整地图包用 location 前台类型；无地图 Key 轻量包没有定位权限，改用 dataSync
            val fgType = if (BuildConfig.HAS_MAP) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            startForeground(NOTIF_ID, notification, fgType)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    /**
     * 常驻通知里显示最近一次心跳时间。
     * 用户可以直接在通知栏看到「共享还在跑」，也方便我们判断后台是否被系统冻住。
     */
    private fun updateNotification(ts: Long) {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(com.todaylink.app.notify.NotifyIcon.BRAND)
            .setLargeIcon(com.todaylink.app.notify.NotifyIcon.large(this))
            .setContentTitle(notifTitle())
            .setContentText("更新于 ${TimeUtils.timeLabel(ts)} · 每 3 分钟同步一次")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.notify(NOTIF_ID, notification) }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    notifChannelName(),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { setShowBadge(false) },
            )
        }
    }

    override fun onDestroy() {
        adaptiveJob?.cancel()
        adaptiveJob = null
        tracker?.stop()
        stopDisplayTracker()
        stepCounter.stop()
        runCatching { motionGate.stop() }
        tracker = null
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            screenReceiverRegistered = false
        }
        if (statusReceiverRegistered) {
            runCatching { unregisterReceiver(statusReceiver) }
            statusReceiverRegistered = false
        }
        networkCallback?.let { cb ->
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) }
            networkCallback = null
        }
        statusSyncJob?.cancel()
        runCatching { pushClient.disconnect() }
        pushScope.cancel()
        scope.cancel()
        running = false
        /*
         * 关键：这里**不碰**心跳闹钟。
         *
         * 服务被系统回收（低内存、厂商调度、stopService）走的就是 onDestroy，
         * 而那条 3 分钟闹钟是唯一能把服务重新拉起来的东西。
         * 之前在这里 cancel 掉，等于「服务一死，抢救通道一起断」——
         * 只有被 kill -9 那种不走 onDestroy 的死法才能靠闹钟救回来。
         *
         * 现在保持原样：闹钟在 App 启动 / 每次心跳里已经排好了，
         * 服务死了它照样会在 3 分钟后醒来把服务补上。
         * 唯一该取消的时机是用户退出登录，那里会显式 cancel，
         * 所以这里也不做「登录着就重排」——那会和 logout 的 cancel 抢时序。
         */
        Log.i(TAG, "onDestroy")
        super.onDestroy()
    }

    /**
     * 从最近任务里划掉 App 时不要停服务：
     * 守护场景下用户划掉界面不等于停止共享，前台服务继续跑，START_STICKY 兜底系统回收。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // 从最近任务划掉界面后，服务要继续跑；顺手把心跳链续上，
        // 万一进程随后被回收，闹钟还能把它拉起来；JobScheduler 也重新登记一次。
        runCatching { HeartbeatReceiver.scheduleNext(this) }
        runCatching { KeepAliveJobService.schedule(this) }
        Log.i(TAG, "onTaskRemoved, heartbeat/job re-armed")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private data class TrackMode(
        val intervalMs: Long,
        val minDistanceM: Float,
        val accuracyFilterM: Float,
        val useGps: Boolean,
        val useNetwork: Boolean,
    )

    /**
     * 定位档位。精度门槛比之前收紧：
     * 原来 balanced 允许 120 米的点，室内网络定位漂一下就会画到隔壁楼，
     * 现在 balanced 只收 60 米以内的点，宁可少一个点也不要一个错点。
     *
     * 采样节奏（与界面文案、SamplingPolicy 保持一致）：
     * - saver：仅网络定位，60 秒 / 100 米
     * - balanced（默认）：GPS+网络，30 秒 / 15 米
     * - high：GPS+网络，15 秒 / 5 米
     */
    /**
     * 精准寻找用的挡位：5 秒一次、精度门槛 3 米、GPS + 网络一起开。
     * 只在「双方要见面、需要把人找到」的短时间窗里开，靠看门狗自动收。
     */
    private val SEEK_MODE = TrackMode(5_000L, 3f, 0f, useGps = true, useNetwork = true)

    private fun resolveMode(mode: String): TrackMode = when (mode) {
        "saver" -> TrackMode(
            LocationTiers.SAVER.intervalMs,
            LocationTiers.SAVER.minDistanceM,
            180f,
            useGps = false,
            useNetwork = true,
        )
        "high" -> TrackMode(
            LocationTiers.HIGH.intervalMs,
            LocationTiers.HIGH.minDistanceM,
            40f,
            useGps = true,
            useNetwork = true,
        )
        else -> TrackMode(
            LocationTiers.BALANCED.intervalMs,
            LocationTiers.BALANCED.minDistanceM,
            60f,
            useGps = true,
            useNetwork = true,
        )
    }

    companion object {
        private const val TAG = "TodayLinkSvc"
        private const val CHANNEL_ID = "todaylink_tracking"
        private const val NOTIF_ID = 2001
        private const val ACTION_STOP = "com.todaylink.app.STOP_TRACKING"

        /** 心跳兜底取点的最小间隔：超过这么久没有新点才主动要一次 */
        private const val FALLBACK_FIX_GAP_MS = 10 * 60_000L

        /**
         * 1.3.0：客户端只挡这个精度以上的点（200m）。
         * 再粗的定位连「在哪栋楼」都保证不了，传上去只会污染轨迹。
         */
        private const val HARD_ACCURACY_LIMIT_M = 200f
        /** 不再是主设备：释放主定位注册，保留服务其余能力 */
        private const val ACTION_RELEASE_LOCATION = "com.todaylink.app.RELEASE_LOCATION"
        /** 成为主设备：按当前（最低）档位重新注册定位，并立即取一次点 */
        private const val ACTION_RESUME_LOCATION = "com.todaylink.app.RESUME_LOCATION"

        @Volatile
        var running: Boolean = false
            private set

        /** 服务内最近一次 3 分钟心跳的时刻；HeartbeatReceiver 据此避免重复发请求 */
        @Volatile
        var lastServiceHeartbeatAt: Long = 0L
            internal set

        fun start(context: Context) {
            // running 只由服务在 startForeground 成功后置位（见 ensureForeground）。
            // 这里提前置 true 会让「后台拉起被拒 / 服务没起来」被 watchdog 误判成还活着。
            ContextCompat.startForegroundService(
                context,
                Intent(context, TrackingService::class.java),
            )
        }

        fun stop(context: Context) {
            running = false
            context.stopService(Intent(context, TrackingService::class.java))
        }

        /**
         * 主设备被切走：只释放定位注册，不停服务（还有状态 / 推送 / 展示点要跑）。
         * 统一走前台启动：服务可能已经不在运行，普通 startService 在 Android 8+ 会抛
         * IllegalStateException 被 runCatching 吞掉，主设备切换指令就丢了（E-A26）。
         */
        fun releaseLocation(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, TrackingService::class.java).setAction(ACTION_RELEASE_LOCATION),
                )
            }.onFailure { Log.w(TAG, "release location command failed", it) }
        }

        /** 本机成为主设备：以当前档位重新注册定位，立即取点并补传 */
        fun resumeLocation(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, TrackingService::class.java).setAction(ACTION_RESUME_LOCATION),
                )
            }.onFailure { Log.w(TAG, "resume location command failed", it) }
        }
    }
}
