package com.todaylink.app.net

import com.todaylink.app.core.AlbumEvents
import com.todaylink.app.core.AlbumRealtime
import com.todaylink.app.core.HttpClients
import com.todaylink.app.core.RuntimeHealthRecorder
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.todaylink.app.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import kotlin.math.pow
import kotlin.random.Random

/** 实时通道状态，直接驱动首页的「在线/重连中」提示 */
enum class RealtimeStatus {
    /** 未启动（未登录或未配对） */
    Idle,

    /** 首次连接中 */
    Connecting,

    /** 已连上，心跳正常 */
    Online,

    /** 掉线后正在退避重连 */
    Reconnecting,

    /** 认证失败等不可恢复错误，已停止重试 */
    Offline,
}

sealed interface RealtimeEvent {
    data class Location(val point: PointDto) : RealtimeEvent
    /** 对方手机状态变了；新服务端会直接把状态快照带过来，省掉一次 GET */
    data class DeviceUpdated(val device: DeviceStatusDto? = null) : RealtimeEvent
    data object UsageUpdated : RealtimeEvent
    data object CallsUpdated : RealtimeEvent

    /** 对方发来聊天消息 */
    data class Chat(val message: ChatMessageDto) : RealtimeEvent

    /**
     * 某条消息被撤回（对方撤他自己的，或自己另一台设备撤的）。
     * 只带 id 和撤回时间 —— 正文已经在服务端标记掉了，客户端只需把本地那行打上标记。
     */
    data class ChatRecall(val id: String = "", val ts: Long = 0L) : RealtimeEvent

    /**
     * 对方正在输入。
     *
     * 这是个「会过期的瞬时状态」，服务端不落库、不进 seq 补发，所以客户端必须自己收尾：
     * 收到后 5 秒内没有新信号就自动熄灭，否则对方中途退出输入法，气泡会一直挂着。
     */
    data class Typing(val ts: Long = 0L) : RealtimeEvent

    /** 对方有新的操作记录（开关机 / 应用切换） */
    data object EventsUpdated : RealtimeEvent

    /** 有另一台手机申请共享本账号，原手机要弹审批窗 */
    data class DeviceRequest(val deviceName: String = "") : RealtimeEvent

    /** 主设备已切换：各台手机要立刻刷新角色、定位占用与设备列表 */
    data class PrimaryChanged(
        val primaryDeviceId: String = "",
        val primarySessionId: String = "",
    ) : RealtimeEvent

    /** 某台共享设备的「自身定位展示」开关变了 */
    data class LocationShareChanged(
        val deviceId: String = "",
        val sessionId: String = "",
        val enabled: Boolean = false,
    ) : RealtimeEvent

    /**
     * 共享设备上报的展示点。
     * 只更新手机状态页「当前定位」一栏，绝不落到 partnerPoint / 轨迹上。
     */
    data class DeviceDisplayLocation(
        val deviceId: String = "",
        val point: DisplayLocationDto? = null,
    ) : RealtimeEvent

    /** 掉线后重新连上：调用方应该走一次 REST 把断线期间的数据补齐 */
    data object Resumed : RealtimeEvent

    /**
     * 服务端判定对方失联 / 恢复（见 server/src/alive.ts）。
     * 这是服务端算的，比客户端本地拿位置时间戳判断更准：静止时没有新点位，
     * 但心跳还在，不应该被当成失联。
     */
    data class PartnerAlive(
        val online: Boolean,
        val silentMinutes: Int = 0,
        val lastSeen: Long = 0L,
    ) : RealtimeEvent
}

/**
 * 实时通道：只负责接收对方的 location/device/usage/calls 更新。
 * 自己的数据通过 REST 上传，服务端再广播给对方。
 *
 * 稳定性约定：
 * 1. 同一时刻只允许一条连接，靠 generation 递增淘汰旧连接，杜绝「重连风暴」产生多条 socket；
 * 2. 断线用指数退避 + 20% 抖动，避免服务端重启时所有客户端同时砸上来；
 * 3. 401/403 直接停在线（不无限重试），由界面引导重新登录；
 * 4. 重连成功发 [RealtimeEvent.Resumed]，上层补一次 REST，视觉上不留空档；
 * 5. OkHttp 20 秒 ping 做保活，配合服务端 30 秒心跳，双向都能发现半开连接。
 */
class RealtimeClient(private val context: Context) {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val lock = Any()
    private var socket: WebSocket? = null
    /** 已发起握手但还没回调 onOpen/onFailure，用来挡住并发 connect 造成的双连接 */
    private var connecting = false
    private var active = false
    private var generation = 0
    private var attempt = 0
    private var hadConnection = false
    private var reconnectJob: Job? = null
    private var lastUrl = ""
    private var lastToken = ""
    /** 最近一次确认连接还活着的时间（onOpen / 收到服务端消息） */
    private var lastAliveAt = 0L

    /** 实时推送序号：断线重连时带 since 给服务端补发 */
    @Volatile private var lastSeq = 0L
    /** 服务端进程标识：变了说明服务端重启、seq 归零 */
    @Volatile private var serverEpoch = ""
    @Volatile private var pendingAck = 0L
    @Volatile private var ackedSeq = 0L
    @Volatile private var lastAckAt = 0L
    /** seq 落盘：App 被清后台重启后仍能从上次位置续传 */
    private val syncPrefs = context.getSharedPreferences("realtime_sync", Context.MODE_PRIVATE)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    /** 是否经历过真实断网；只有从断网恢复才清零退避立即重连 */
    @Volatile private var networkLost = false

    init {
        lastSeq = syncPrefs.getLong("seq", 0L)
        serverEpoch = syncPrefs.getString("epoch", "").orEmpty()
    }

    private fun persistSeq() {
        // 只允许单调递增（epoch 变化除外）：
        // 服务和界面各有一个 RealtimeClient，落后的那个不能把进度写回去，
        // 否则下次冷启动会从很旧的 seq 开始，把整个缓冲区重放一遍
        val storedSeq = syncPrefs.getLong("seq", 0L)
        val storedEpoch = syncPrefs.getString("epoch", "").orEmpty()
        if (storedEpoch == serverEpoch && lastSeq <= storedSeq) return
        syncPrefs.edit().putLong("seq", lastSeq).putString("epoch", serverEpoch).apply()
    }

    private val _status = MutableStateFlow(RealtimeStatus.Idle)
    val status = _status.asStateFlow()

    private val _events = MutableSharedFlow<RealtimeEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events = _events.asSharedFlow()

    /** 超过 90 秒没有收到任何服务端数据，就认为这条 socket 已经不可信 */
    private fun isStale(): Boolean {
        if (_status.value != RealtimeStatus.Online) return true
        return lastAliveAt > 0 && System.currentTimeMillis() - lastAliveAt > 90_000L
    }

    /** 抢占进程内唯一的活动连接；被取代的旧实例立即停掉，不再自动重连 */
    private fun claim() {
        val previous = synchronized(holderLock) {
            val prev = activeHolder
            activeHolder = this
            prev
        }
        if (previous != null && previous !== this) previous.onSuperseded()
    }

    private fun onSuperseded() {
        val ws: WebSocket?
        synchronized(lock) {
            active = false
            generation += 1
            reconnectJob?.cancel()
            reconnectJob = null
            ws = socket
            socket = null
            connecting = false
            _status.value = RealtimeStatus.Idle
        }
        ws?.close(1000, "superseded")
    }

    fun connect(serverUrl: String, token: String) {
        if (serverUrl.isBlank() || token.isBlank()) return
        claim()

        var shouldOpen = false
        var gen = 0
        synchronized(lock) {
            val changed = serverUrl != lastUrl || token != lastToken
            // 只有「已经连过一次、这次换了地址或令牌」才清进度；
            // 首次连接（lastToken 为空）必须保留落盘的 lastSeq，否则每次冷启动都会重放整个缓冲
            val switched = (lastUrl.isNotBlank() && serverUrl != lastUrl) ||
                (lastToken.isNotBlank() && token != lastToken)
            lastUrl = serverUrl
            lastToken = token
            active = true
            if (changed) {
                attempt = 0
                hadConnection = false
                if (switched) {
                    lastSeq = 0L
                    serverEpoch = ""
                    pendingAck = 0L
                    ackedSeq = 0L
                    persistSeq()
                }
                // 换了服务器/账号：旧连接直接作废
                generation += 1
                reconnectJob?.cancel()
                reconnectJob = null
                socket?.close(1000, "switch")
                socket = null
                connecting = false
            }
            if (socket == null && !connecting) {
                gen = generation
                shouldOpen = true
                connecting = true
            } else if (socket != null && isStale()) {
                // socket 对象还在但连接已经死了（后台被系统冻住、断网后回来）：
                // 这种情况下 status 还停留在 Online，connect() 会被当成"已在连接"直接返回，
                // 用户回前台看到的就是一条永远不更新的死连接，必须显式作废重连
                val dead = socket
                socket = null
                generation += 1
                reconnectJob?.cancel()
                reconnectJob = null
                attempt = 0
                hadConnection = true
                dead?.close(1000, "resync")
                gen = generation
                shouldOpen = true
                connecting = true
                Log.d(TAG, "stale socket detected -> resync")
            }
            if (shouldOpen) {
                _status.value = if (hadConnection) RealtimeStatus.Reconnecting else RealtimeStatus.Connecting
            }
        }
        registerNetworkWatch()
        if (shouldOpen) open(gen, serverUrl, token)
    }

    /**
     * 网络一恢复就立刻重连，不等指数退避。
     * 退避本来是为「服务端挂了」设计的；遇到「地铁里断网 30 秒」这种场景，
     * 用户回来看还停在「重连中」，观感极差。
     */
    private fun registerNetworkWatch() {
        if (networkCallback != null) return
        val cm = runCatching {
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull() ?: return

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (networkLost) {
                    networkLost = false
                    reconnectNow()
                }
            }

            override fun onLost(network: Network) {
                networkLost = true
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                // 弱网抖动时 capabilities 会频繁变化；只有真正断过网才清零退避立即重连，
                // 否则让指数退避继续走，避免抖动把 attempt 反复归零
                if (networkLost && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    networkLost = false
                    reconnectNow()
                }
            }
        }
        networkCallback = callback
        runCatching {
            cm.registerNetworkCallback(NetworkRequest.Builder().build(), callback)
        }.onFailure {
            networkCallback = null
        }
    }

    private fun reconnectNow() {
        val url: String
        val token: String
        synchronized(lock) {
            if (!active || lastUrl.isBlank() || lastToken.isBlank()) return
            if (socket != null && !isStale()) return
            if (socket == null && connecting) return
            url = lastUrl
            token = lastToken
            reconnectJob?.cancel()
            reconnectJob = null
            attempt = 0
            if (socket != null) {
                socket?.close(1000, "network back")
                socket = null
                generation += 1
                hadConnection = true
            }
            _status.value = if (hadConnection) RealtimeStatus.Reconnecting else RealtimeStatus.Connecting
            connecting = true
        }
        Log.d(TAG, "network back -> reconnect now")
        open(url, token)
    }

    fun disconnect() {
        val ws: WebSocket?
        synchronized(lock) {
            active = false
            generation += 1
            reconnectJob?.cancel()
            reconnectJob = null
            ws = socket
            socket = null
            connecting = false
            _status.value = RealtimeStatus.Idle
        }
        synchronized(holderLock) { if (activeHolder === this) activeHolder = null }
        Log.d(TAG, "disconnect (active=false)")
        ws?.close(1000, "bye")
    }

    private fun open(serverUrl: String, token: String) {
        val gen = synchronized(lock) { generation }
        open(gen, serverUrl, token)
    }

    private fun open(gen: Int, serverUrl: String, token: String) {
        synchronized(lock) {
            if (!active || gen != generation) {
                connecting = false
                return
            }
            if (socket != null) {
                connecting = false
                return
            }
            connecting = true
        }

        val request = runCatching {
            Request.Builder()
                .url(wsUrl(serverUrl))
                // 令牌走请求头，不再拼进 URL（URL 会进代理/访问日志）
                .addHeader("Authorization", "Bearer $token")
                .build()
        }.getOrElse {
            // 地址暂时不可用（如 release 下配了 http、或地址还没就绪）时不再永久停在线：
            // 按退避重试，等下一次 connect 换成合法地址就能立刻接上
            synchronized(lock) {
                if (gen == generation) {
                    socket = null
                    connecting = false
                }
            }
            scheduleReconnect(gen, serverUrl, token)
            return
        }

        val ws = try {
            http.newWebSocket(request, Listener(gen, serverUrl, token))
        } catch (e: Exception) {
            synchronized(lock) {
                if (gen == generation) {
                    socket = null
                    connecting = false
                }
            }
            scheduleReconnect(gen, serverUrl, token)
            return
        }

        synchronized(lock) {
            if (gen != generation || !active) {
                connecting = false
                ws.close(1000, "stale")
                return
            }
            socket = ws
        }
    }

    /**
     * WS 地址统一走 ServerEndpoint.normalize，和 REST 共用一套收敛规则，
     * 带子路径 / 尾斜杠的地址才不会两边落到不同路径。
     * https:// → wss://，http:// → ws://（支持明文自建服务端）。
     */
    private fun wsUrl(serverUrl: String): String {
        val trimmed = serverUrl.trim()
        return when (val r = com.todaylink.app.core.ServerEndpoint.normalize(trimmed)) {
            is com.todaylink.app.core.ServerEndpoint.Result.Ok -> {
                val schemeFixed = when {
                    r.url.startsWith("https://", ignoreCase = true) ->
                        "wss://" + r.url.substring("https://".length)
                    r.url.startsWith("http://", ignoreCase = true) ->
                        "ws://" + r.url.substring("http://".length)
                    else -> r.url
                }
                "$schemeFixed/ws"
            }
            is com.todaylink.app.core.ServerEndpoint.Result.Error ->
                throw IllegalArgumentException(r.message)
        }
    }

    private fun scheduleReconnect(gen: Int, serverUrl: String, token: String) {
        synchronized(lock) {
            if (!active || gen != generation) return
            if (reconnectJob?.isActive == true) return
            attempt += 1
            _status.value = RealtimeStatus.Reconnecting
            val base = (1_000.0 * 1.8.pow((attempt - 1).coerceIn(0, 4)))
                .toLong()
                .coerceAtMost(10_000L)
            val jitter = (base * 0.2 * (Random.nextDouble() * 2 - 1)).toLong()
            val delayMs = (base + jitter).coerceAtLeast(800L)
            Log.d(TAG, "reconnect in ${delayMs}ms (attempt=$attempt)")
            reconnectJob = scope.launch {
                delay(delayMs)
                open(gen, serverUrl, token)
            }
        }
    }

    private fun failPermanently(gen: Int) {
        synchronized(lock) {
            if (gen != generation) return
            active = false
            socket = null
            connecting = false
            reconnectJob?.cancel()
            reconnectJob = null
            _status.value = RealtimeStatus.Offline
        }
    }

    private fun handle(text: String, ws: WebSocket) {
        val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        when (root["type"]?.jsonPrimitive?.contentOrNull) {
            // 服务端握手：带 epoch（进程标识）与当前 seq
            "hello" -> {
                val epoch = root["epoch"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (epoch.isNotEmpty() && epoch != serverEpoch) {
                    // 服务端重启过，seq 已归零；本地进度必须跟着清零，否则新消息会被当成旧的丢掉
                    serverEpoch = epoch
                    lastSeq = 0L
                    persistSeq()
                }
                // 带着本地进度请求补发（重连时就是靠这一句补齐断线期间的消息）
                runCatching { ws.send("""{"type":"resume","since":$lastSeq}""") }
            }
            "sync:state" -> {
                val epoch = root["epoch"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (epoch.isNotEmpty() && epoch != serverEpoch) {
                    serverEpoch = epoch
                    lastSeq = 0L
                    persistSeq()
                }
                val seq = root["seq"]?.jsonPrimitive?.longOrNull ?: 0L
                if (seq < lastSeq) lastSeq = seq
                // 缓冲覆盖不到（断线太久）：让上层做一次全量刷新
                if (root["gap"]?.jsonPrimitive?.booleanOrNull == true) {
                    _events.tryEmit(RealtimeEvent.Resumed)
                }
            }
            "sync:replay" -> {
                val arr = root["events"]?.jsonArray ?: return
                var n = 0
                for (el in arr) {
                    runCatching { el.jsonObject }.getOrNull()?.let { dispatch(it); n += 1 }
                }
                Log.i(TAG, "replayed $n events, lastSeq=$lastSeq")
                maybeAck(ws)
            }
            "pong" -> return
            else -> {
                dispatch(root)
                maybeAck(ws)
            }
        }
    }

    /** 分发业务事件；带 seq 的先做去重与跳号检测 */
    private fun dispatch(root: kotlinx.serialization.json.JsonObject) {
        val seq = root["seq"]?.jsonPrimitive?.longOrNull ?: 0L
        if (seq > 0) {
            if (seq <= lastSeq) return // 重复或乱序的旧消息，直接丢
            if (lastSeq > 0 && seq > lastSeq + 1) {
                // 中间缺了一条：先让上层全量对齐，避免界面停在旧值
                _events.tryEmit(RealtimeEvent.Resumed)
            }
            lastSeq = seq
            pendingAck = seq
            persistSeq()
        }
        // P3：端到端延迟（服务端入队 → 本机收到），每分钟输出一次 P50/P95
        val serverTs = root["serverTs"]?.jsonPrimitive?.longOrNull ?: 0L
        if (serverTs > 0) LatencyStats.record(System.currentTimeMillis() - serverTs)
        when (root["type"]?.jsonPrimitive?.contentOrNull) {
            "location:update" -> {
                val obj = root["point"]?.jsonObject ?: return
                val point = PointDto(
                    id = obj["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    ts = obj["ts"]?.jsonPrimitive?.longOrNull ?: 0L,
                    lat = obj["lat"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                    lon = obj["lon"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                    accuracy = obj["accuracy"]?.jsonPrimitive?.floatOrNull ?: 0f,
                    speed = obj["speed"]?.jsonPrimitive?.floatOrNull ?: 0f,
                    bearing = obj["bearing"]?.jsonPrimitive?.floatOrNull ?: 0f,
                    provider = obj["provider"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    steps = obj["steps"]?.jsonPrimitive?.intOrNull ?: -1,
                    moving = obj["moving"]?.jsonPrimitive?.booleanOrNull ?: true,
                )
                if (point.ts > 0 && point.lat != 0.0) {
                    _events.tryEmit(RealtimeEvent.Location(point))
                }
            }
            "chat:message" -> {
                val obj = root["body"]?.jsonPrimitive?.contentOrNull
                val msg = ChatMessageDto(
                    id = root["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    from = root["from"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    to = root["to"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    body = obj.orEmpty(),
                    ts = root["ts"]?.jsonPrimitive?.longOrNull ?: 0L,
                    mine = false,
                    // 自动报备的消息带 kind=stay，客户端据此渲染成居中提示条而不是气泡
                    kind = root["kind"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    quoteId = root["quoteId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    quoteBody = root["quoteBody"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    quoteFrom = root["quoteFrom"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    durationMs = root["durationMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                )
                if (msg.body.isNotEmpty()) _events.tryEmit(RealtimeEvent.Chat(msg))
            }
            "chat:recall" -> {
                val id = root["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (id.isNotEmpty()) {
                    _events.tryEmit(
                        RealtimeEvent.ChatRecall(id = id, ts = root["ts"]?.jsonPrimitive?.longOrNull ?: 0L),
                    )
                }
            }
            /*
             * 相册事件：不进 RealtimeEvent，直接投到 AlbumEvents 信箱，
             * 由 AlbumViewModel 自己订阅（见 core/AlbumEvents.kt 的说明）。
             */
            "album_delete_request" -> AlbumEvents.publish(
                AlbumRealtime.DeleteRequested(
                    photoId = root["photoId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    requestId = root["requestId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    requesterId = root["requesterId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                ),
            )
            "album_delete_result" -> AlbumEvents.publish(
                AlbumRealtime.DeleteResolved(
                    photoId = root["photoId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    requestId = root["requestId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    result = root["result"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                ),
            )
            "album_record_added" -> {
                val record = root["record"]?.jsonObject?.let { obj ->
                    runCatching { json.decodeFromJsonElement(AlbumRecordDto.serializer(), obj) }.getOrNull()
                }
                if (record != null) {
                    AlbumEvents.publish(
                        AlbumRealtime.RecordAdded(
                            photoId = root["photoId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            record = record,
                        ),
                    )
                }
            }
            "album_view" -> AlbumEvents.publish(
                AlbumRealtime.Viewed(
                    photoId = root["photoId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    viewerId = root["viewerId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                ),
            )
            "device:update" -> {
                // fat event：服务端直接把设备状态带过来，界面立即更新，不用再等一次 GET
                val device = root["device"]?.jsonObject?.let { obj ->
                    runCatching { json.decodeFromJsonElement(DeviceStatusDto.serializer(), obj) }.getOrNull()
                }
                _events.tryEmit(RealtimeEvent.DeviceUpdated(device))
            }
            "events:update" -> _events.tryEmit(RealtimeEvent.EventsUpdated)
            // 对方在打字：不带 seq 的瞬时事件，纯提示用
            "chat:typing" -> _events.tryEmit(
                RealtimeEvent.Typing(root["ts"]?.jsonPrimitive?.longOrNull ?: 0L),
            )
            "device:request" -> {
                val name = root["request"]?.jsonObject?.get("deviceName")?.jsonPrimitive?.contentOrNull.orEmpty()
                _events.tryEmit(RealtimeEvent.DeviceRequest(name))
            }
            "device:primary-changed" -> _events.tryEmit(
                RealtimeEvent.PrimaryChanged(
                    primaryDeviceId = root["primaryDeviceId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    primarySessionId = root["primarySessionId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                ),
            )
            "device:location-share" -> _events.tryEmit(
                RealtimeEvent.LocationShareChanged(
                    deviceId = root["deviceId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    sessionId = root["sessionId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    enabled = root["enabled"]?.jsonPrimitive?.booleanOrNull ?: false,
                ),
            )
            "device:location" -> {
                val obj = root["point"]?.jsonObject
                val point = obj?.let {
                    runCatching { json.decodeFromJsonElement(DisplayLocationDto.serializer(), it) }.getOrNull()
                }
                _events.tryEmit(
                    RealtimeEvent.DeviceDisplayLocation(
                        deviceId = root["deviceId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        point = point,
                    ),
                )
            }
            "usage:update" -> _events.tryEmit(RealtimeEvent.UsageUpdated)
            "calls:update" -> _events.tryEmit(RealtimeEvent.CallsUpdated)
            // 服务端存活巡检的结论：只在状态翻转时下发一次
            "device:offline" -> _events.tryEmit(
                RealtimeEvent.PartnerAlive(
                    online = false,
                    silentMinutes = root["silentMinutes"]?.jsonPrimitive?.intOrNull ?: 0,
                    lastSeen = root["lastSeen"]?.jsonPrimitive?.longOrNull ?: 0L,
                ),
            )
            "device:online" -> _events.tryEmit(
                RealtimeEvent.PartnerAlive(
                    online = true,
                    silentMinutes = 0,
                    lastSeen = root["lastSeen"]?.jsonPrimitive?.longOrNull ?: 0L,
                ),
            )
        }
    }

    /** ACK 只用于观测与断线定位，限速 1 秒一次，避免刷爆上行 */
    private fun maybeAck(ws: WebSocket) {
        val seq = pendingAck
        if (seq <= 0 || seq <= ackedSeq) return
        val now = System.currentTimeMillis()
        if (now - lastAckAt < 1_000L) return
        lastAckAt = now
        ackedSeq = seq
        runCatching { ws.send("""{"type":"ack","seq":$seq}""") }
    }

    /** 只统计，不影响业务；日志用于验收和排障 */
    private object LatencyStats {
        private val samples = ArrayDeque<Long>()
        private var lastLogAt = 0L
        private var lastWarnAt = 0L

        @Synchronized
        fun record(ms: Long) {
            val v = ms.coerceAtLeast(0L)
            samples.addLast(v)
            while (samples.size > 200) samples.removeFirst()
            val now = System.currentTimeMillis()
            if (v > 2_000L && now - lastWarnAt > 10_000L) {
                lastWarnAt = now
                Log.w("TodayLinkWS", "slow push ${v}ms")
            }
            if (now - lastLogAt >= 60_000L && samples.size >= 5) {
                lastLogAt = now
                val sorted = samples.sorted()
                val p50 = sorted[sorted.size / 2]
                val p95 = sorted[(sorted.size * 95 / 100).coerceAtMost(sorted.size - 1)]
                Log.i("TodayLinkWS", "push latency p50=${p50}ms p95=${p95}ms n=${sorted.size}")
            }
        }
    }

    private inner class Listener(
        private val gen: Int,
        private val serverUrl: String,
        private val token: String,
    ) : WebSocketListener() {
        private var unexpectedDropNoted = false

        /** 只记「已连接后非预期断开」一次：握手失败、主动停止、401/403 与对端正常关闭都不算。 */
        private fun noteUnexpectedDrop(wasOnline: Boolean) {
            if (!wasOnline || unexpectedDropNoted) return
            unexpectedDropNoted = true
            runCatching { RuntimeHealthRecorder.onDisconnect(context) }
        }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            val resumed: Boolean
            synchronized(lock) {
                if (gen != generation) {
                    connecting = false
                    webSocket.close(1000, "stale")
                    return
                }
                connecting = false
                attempt = 0
                resumed = hadConnection
                hadConnection = true
                lastAliveAt = System.currentTimeMillis()
                _status.value = RealtimeStatus.Online
            }
            Log.d(TAG, "open gen=$gen resumed=$resumed")
            if (resumed) _events.tryEmit(RealtimeEvent.Resumed)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            synchronized(lock) { lastAliveAt = System.currentTimeMillis() }
            handle(text, webSocket)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val wasOnline = synchronized(lock) {
                if (gen != generation) return
                val online = _status.value == RealtimeStatus.Online
                socket = null
                connecting = false
                online
            }
            val code = response?.code
            Log.w(TAG, "failure gen=$gen code=$code ${t.javaClass.simpleName}: ${t.message}")
            if (code == 401 || code == 403) {
                failPermanently(gen)
                return
            }
            noteUnexpectedDrop(wasOnline)
            scheduleReconnect(gen, serverUrl, token)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            val wasOnline = synchronized(lock) {
                if (gen != generation) return
                val online = _status.value == RealtimeStatus.Online
                socket = null
                connecting = false
                online
            }
            Log.d(TAG, "closed gen=$gen code=$code reason=$reason")
            // 1000 = 正常关闭；4001~4003 = 会话被撤销 / 被别的设备接手踢下线。
            // 这些都不是意外断线，不该再自动重连去和别的连接抢，交给上层引导重新登录。
            if (code == 1000 || code in 4001..4003) {
                failPermanently(gen)
                return
            }
            noteUnexpectedDrop(wasOnline)
            scheduleReconnect(gen, serverUrl, token)
        }
    }

    companion object {
        private const val TAG = "TodayLinkWS"

        /**
         * 进程级互斥：界面与前台服务各 new 一个实例连同一账号时，只让最后一次
         * connect 的实例持有连接，旧实例被取代后不再自动重连，避免「单设备在线」
         * 把两条 socket 互相踢下线 + 重连风暴。
         */
        private val holderLock = Any()
        @Volatile private var activeHolder: RealtimeClient? = null

        /**
         * 全进程共用一个连接池，避免每个 ApiClient/RealtimeClient 各建一套线程与连接。
         * readTimeout=0：WebSocket 不设读超时，用 pingInterval 判断半开连接。
         */
        val http: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .dispatcher(HttpClients.dispatcher)
                .connectionPool(HttpClients.connectionPool)
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                // 省电：服务端每 30 秒会主动 ping（见 server/src/ws.ts），连接保活靠它即可；
                // 客户端自己从 20 秒放宽到 60 秒，减少一半以上的无谓无线唤醒。
                .pingInterval(60, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
    }
}
