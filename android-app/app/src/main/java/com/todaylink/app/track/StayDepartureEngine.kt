package com.todaylink.app.track

import com.todaylink.app.core.GeoUtils

/**
 * 停留 / 离开判定的配置。
 *
 * **阈值一律从这里来，不要在别处写死数字。** 默认值只是「没拿到服务端配置时的兜底」，
 * 线上实际值由 `GET /api/config` 下发，改参数不用发版。
 *
 * 迟滞（hysteresis）是空间维度的防抖：进用 [stayRadiusM]、出用 [leaveRadiusM]，
 * 两个半径拉开距离，GPS 在边界上来回飘的时候状态才不会抖。
 * [minMoveSteps] / [idleMs] 是**行为维度**的防抖，见 [StayDepartureEngine] 的类注释。
 */
data class StayConfig(
    /** 超过这个精度的点直接不参与判定（室内靠网络定位常见 30~60 米，别卡太死） */
    val maxAccuracyM: Float = 120f,
    /** 判定「进入」的半径 */
    val stayRadiusM: Double = 120.0,
    /** 判定「离开」的半径，必须大于 [stayRadiusM] */
    val leaveRadiusM: Double = 200.0,
    /** 在半径内连续待够这么久才算「到达」 */
    val minStayMs: Long = 5 * 60_000L,
    /** 出了离开半径后还要再等这么久才落锤（宽限期内回来就取消） */
    val graceMs: Long = 90_000L,
    /** 两个点间隔超过这么久视为断档（手机关机 / 服务被杀），断档不参与离开判定 */
    val maxGapMs: Long = 30 * 60_000L,
    /** 停留超过这么久才值得自动报备对方 */
    val autoReportStayMs: Long = 30 * 60_000L,

    /* ───── 先「真的移动过」再「真的静下来」，才报到达 ───── */

    /** 累计走够这么多步，才算「这个人移动过」 */
    val minMoveSteps: Int = 40,
    /** 或者：距锚点（上一段停留中心）位移超过这么多米，也算移动过（骑车/开车/没计步器时兜底） */
    val moveDistanceM: Double = 150.0,
    /** 连续这么多毫秒没有任何运动信号，才算「静止」 */
    val idleMs: Long = 3 * 60_000L,
    /** 单点速度超过这个值算运动信号（米/秒，约 3.6km/h） */
    val moveSpeedMs: Float = 1.0f,
    /** 单次采样步数增量超过这个值算运动信号 */
    val moveStepsPerSample: Int = 8,
) {
    /** 服务端下发的值可能不合法（半径反了、宽限是负数），这里兜一层 */
    fun sanitized(): StayConfig = copy(
        maxAccuracyM = maxAccuracyM.coerceIn(30f, 500f),
        stayRadiusM = stayRadiusM.coerceIn(50.0, 1000.0),
        leaveRadiusM = leaveRadiusM.coerceAtLeast(stayRadiusM + 30.0),
        minStayMs = minStayMs.coerceIn(60_000L, 60 * 60_000L),
        graceMs = graceMs.coerceIn(0L, 15 * 60_000L),
        maxGapMs = maxGapMs.coerceIn(5 * 60_000L, 6 * 60 * 60_000L),
        autoReportStayMs = autoReportStayMs.coerceIn(0L, 24 * 60 * 60_000L),
        minMoveSteps = minMoveSteps.coerceIn(10, 500),
        moveDistanceM = moveDistanceM.coerceIn(50.0, 2000.0),
        idleMs = idleMs.coerceIn(60_000L, 30 * 60_000L),
        moveSpeedMs = moveSpeedMs.coerceIn(0.3f, 5f),
        moveStepsPerSample = moveStepsPerSample.coerceIn(2, 100),
    )
}

/**
 * 判定依据枚举：记录每次判定成立的原因，便于排查「这次判定靠什么成立」。
 */
enum class StayReason(val wire: String) {
    /** 在停留半径内，正常 */
    InsideStayRadius("inside_stay_radius"),
    /** 这点精度不够，不采信 */
    AccuracyTooLow("satellite_accuracy_too_low"),
    /** 位移 + 运动状态双重证据 */
    MotionAndPath("motion_and_satellite_path"),
    /** 轨迹连续一致 */
    CoherentPath("coherent_satellite_path"),
    /** 点间隔太大，按断档处理 */
    GapReset("gap_reset"),
    /** 到了新地方、也静止了，但之前根本没移动过（原地没动）—— 不报 */
    NotMoved("not_moved"),
    /** 还判定不到「静止」，继续等 */
    StillMoving("still_moving"),
}

/** 判定产出的事件。到达和离开都带 [key]，用来把两条事件配成同一段停留 */
sealed interface StayEvent {
    val key: String
    val lat: Double
    val lon: Double
    val at: Long
    val reason: StayReason

    data class Arrived(
        override val key: String,
        override val lat: Double,
        override val lon: Double,
        override val at: Long,
        val radiusM: Double,
        override val reason: StayReason = StayReason.InsideStayRadius,
    ) : StayEvent

    data class Departed(
        override val key: String,
        override val lat: Double,
        override val lon: Double,
        /** 离开时间 = 第一个落在离开半径外的点的时间（不是确认时间） */
        override val at: Long,
        val arrivedAt: Long,
        val confirmedAt: Long,
        val durationMs: Long,
        override val reason: StayReason,
    ) : StayEvent
}

/**
 * 在线「到达 / 离开」判定状态机。
 *
 * 和 [TripDetector] 的分工：TripDetector 是离线批量事后切分，这个是**在线**的，
 * 判定出来的当下就能报给对方。
 *
 * ## 什么情况下才报「到达」
 *
 * 原来只看「在半径内待够 [StayConfig.minStayMs]」，于是有大量误报：
 * - 人一直坐在这儿没动过，服务重启后重新攒 5 分钟 → 又报一次「到达」；
 * - 在同一个地方待着，GPS 飘出去又飘回来 → 也能凑出一次；
 * - 走路途中经过某处停了一小会儿 → 报「到达」。
 *
 * 现在到达必须同时满足四个条件（少一个都不报）：
 *
 * 1. **移动过**（累计 [StayConfig.minMoveSteps] 步 或 距锚点 [StayConfig.moveDistanceM] 米）——
 *    没动过就不存在「到达」这回事；
 * 2. **现在静止**（最近 [StayConfig.idleMs] 毫秒没有任何运动信号）—— 走路、骑车、坐车途中不报；
 * 3. 在半径内连续待够 [StayConfig.minStayMs]；
 * 4. 半径和精度都合格。
 *
 * 运动信号有两条：单次采样步数增量 ≥ [StayConfig.moveStepsPerSample]，或单点速度 ≥
 * [StayConfig.moveSpeedMs]。**步数是主判据**，
 * 速度是兜底 —— 没有计步权限的机型只能看速度。
 *
 * 移动量的锚点是**上一段停留的中心**（或本次服务启动后的第一个点），
 * 所以「在同一栋楼里挪 20 米」不算移动，真的换了地方才会报。
 *
 * 报过一次到达之后 `moved` 会被清掉：不重新走动，就不会再报第二次。
 *
 * 线程模型：**非线程安全**，调用方自己加锁（TrackingService 里用 synchronized）。
 */
class StayDepartureEngine(config: StayConfig = StayConfig()) {

    private var cfg: StayConfig = config.sanitized()

    private var lastTs: Long = 0L
    private var lastLat: Double = 0.0
    private var lastLon: Double = 0.0

    /** 还没确认的候选停留（最近一批「在半径内」的点的中心） */
    private var candidateLat: Double = 0.0
    private var candidateLon: Double = 0.0
    private var candidateSince: Long = 0L
    private var candidateHits: Int = 0

    /** 已确认的停留 */
    private var stayKey: String = ""
    private var stayLat: Double = 0.0
    private var stayLon: Double = 0.0
    private var stayArrivalAt: Long = 0L

    /** 离开候选的起点（第一次落在离开半径外的时间），0 = 没有候选 */
    private var departAt: Long = 0L

    /* ── 行为维度：移动过？静止了没？ ── */

    /** 移动量的锚点：上一段停留的中心，或服务启动后的第一个点 */
    private var anchorLat: Double = 0.0
    private var anchorLon: Double = 0.0
    private var anchorSet: Boolean = false

    /** 自锚点以来累计的步数 */
    private var stepsSinceAnchor: Int = 0

    /** 自锚点以来是否已经确认「移动过」 */
    private var moved: Boolean = false

    /** 最近一次运动信号的时刻；服务启动时初始化为第一个点的时间 */
    private var lastMoveAt: Long = 0L

    /** 上一次喂点没产出事件的原因（排查用，不进 UI） */
    var lastRejectReason: StayReason? = null
        private set

    fun updateConfig(config: StayConfig) {
        cfg = config.sanitized()
    }

    fun currentConfig(): StayConfig = cfg

    /** 有没有一段正在进行的停留 */
    fun insideStay(): Boolean = stayKey.isNotEmpty()

    /**
     * 喂一个点，返回这次判定产生的所有事件（通常是 0 个，偶尔 1 个）。
     *
     * @param accuracy 水平精度（米）；[Float.MAX_VALUE] 表示没有精度信息
     * @param speed 速度（米/秒），没有就传 0
     * @param stepsDelta 距上一个采纳点的步数增量；-1 表示这台机器没有计步数据
     */
    fun onPoint(
        lat: Double,
        lon: Double,
        accuracy: Float,
        speed: Float,
        ts: Long,
        stepsDelta: Int = -1,
    ): List<StayEvent> {
        lastRejectReason = null
        if (!GeoUtils.isCoordValid(lat, lon)) return emptyList()
        if (accuracy > cfg.maxAccuracyM) {
            lastRejectReason = StayReason.AccuracyTooLow
            return emptyList()
        }
        if (ts <= 0L) return emptyList()

        /*
         * 时间戳回退（服务重启 / 多 provider 补发旧点 / GPS 时钟超前）：
         * candidateSince、lastMoveAt、departAt、stayArrivalAt 这些状态全是从喂进来的
         * 点 ts 派生的，一旦混进一个比它们更早的点，后面正常点的「时间差」就是负数，
         * 到达 / 离开会长期判不出来。这里把参与判定的时间钳到单调不减
         * （lastTs 即已见过的最大 ts，所有历史状态都 <= 它），保证差值恒 >= 0。
         * 点位本身仍由 TrackingService 照常入库，不受影响。
         */
        val t = maxOf(ts, lastTs)

        // 第一个点：锚点、运动基准都从这里开始
        if (!anchorSet) {
            anchorLat = lat
            anchorLon = lon
            anchorSet = true
            lastMoveAt = t
        }

        // ---- 运动信号：步数为主，速度为辅 ----
        val steps = stepsDelta.coerceAtLeast(0)
        if (steps > 0) stepsSinceAnchor += steps
        val movingNow = steps >= cfg.moveStepsPerSample || speed >= cfg.moveSpeedMs
        if (movingNow) lastMoveAt = t

        // ---- 「移动过」：走够步数，或离锚点足够远 ----
        if (!moved) {
            val fromAnchor = GeoUtils.distanceMeters(anchorLat, anchorLon, lat, lon)
            if (stepsSinceAnchor >= cfg.minMoveSteps || fromAnchor >= cfg.moveDistanceM) {
                moved = true
            }
        }

        val out = ArrayList<StayEvent>(1)

        // ---- 断档：手机关机 / 服务被杀 / 长时间没信号 ----
        if (lastTs > 0L && t - lastTs > cfg.maxGapMs) {
            // 断档期间人可能已经走远了，但「离开」没被观测到。
            // 不清已确认的停留：等下一个真正落在离开半径外的点来确认，
            // 否则关机一夜会被记成「凌晨 3 点离开」。只清候选，防止跨断档攒证据。
            departAt = 0L
            candidateSince = 0L
            candidateHits = 0
            lastRejectReason = StayReason.GapReset
        }

        if (stayKey.isEmpty()) {
            // ---- 还没确认停留：攒候选 ----
            if (candidateSince == 0L) {
                startCandidate(lat, lon, t)
            } else {
                val d = GeoUtils.distanceMeters(candidateLat, candidateLon, lat, lon)
                if (d > cfg.stayRadiusM) {
                    startCandidate(lat, lon, t)
                } else {
                    candidateHits++
                    candidateLat = candidateLat * 0.8 + lat * 0.2
                    candidateLon = candidateLon * 0.8 + lon * 0.2
                    if (t - candidateSince >= cfg.minStayMs && candidateHits >= 3) {
                        // 三个闸门依次判，被拒的原因记下来方便排查
                        if (!moved) {
                            lastRejectReason = StayReason.NotMoved
                        } else if (t - lastMoveAt < cfg.idleMs) {
                            lastRejectReason = StayReason.StillMoving
                        } else {
                            stayKey = "stay_${candidateSince}"
                            stayLat = candidateLat
                            stayLon = candidateLon
                            stayArrivalAt = candidateSince
                            departAt = 0L
                            out += StayEvent.Arrived(
                                key = stayKey,
                                lat = stayLat,
                                lon = stayLon,
                                at = stayArrivalAt,
                                radiusM = cfg.stayRadiusM,
                                reason = StayReason.InsideStayRadius,
                            )
                            // 报过一次就清掉「移动过」：不重新走动，不会再报第二次
                            moved = false
                            stepsSinceAnchor = 0
                            anchorLat = stayLat
                            anchorLon = stayLon
                        }
                    }
                }
            }
        } else {
            // ---- 已确认停留：看是不是要走 ----
            val d = GeoUtils.distanceMeters(stayLat, stayLon, lat, lon)
            when {
                d <= cfg.stayRadiusM -> departAt = 0L
                d <= cfg.leaveRadiusM -> Unit // 迟滞区内，什么都不做
                else -> {
                    if (departAt == 0L) {
                        departAt = t
                        if (cfg.graceMs == 0L) {
                            out += confirmDeparture(t, StayReason.MotionAndPath)
                        }
                    } else if (t - departAt >= cfg.graceMs) {
                        out += confirmDeparture(t, StayReason.MotionAndPath)
                    }
                }
            }
        }

        lastTs = t
        lastLat = lat
        lastLon = lon
        return out
    }

    private fun startCandidate(lat: Double, lon: Double, ts: Long) {
        candidateLat = lat
        candidateLon = lon
        candidateSince = ts
        candidateHits = 1
    }

    private fun confirmDeparture(ts: Long, reason: StayReason): StayEvent.Departed {
        val event = StayEvent.Departed(
            key = stayKey,
            lat = stayLat,
            lon = stayLon,
            at = departAt,
            arrivedAt = stayArrivalAt,
            confirmedAt = ts,
            durationMs = (departAt - stayArrivalAt).coerceAtLeast(0L),
            reason = reason,
        )
        // 离开之后重新起算：锚点留在原地，走多少步、离多远从头累计
        anchorLat = stayLat
        anchorLon = stayLon
        stepsSinceAnchor = 0
        moved = false
        lastMoveAt = ts

        stayKey = ""
        stayLat = 0.0
        stayLon = 0.0
        stayArrivalAt = 0L
        departAt = 0L
        candidateSince = 0L
        candidateHits = 0
        return event
    }

    /** 服务重启 / 切换账号时复位，避免跨会话攒出错误的停留 */
    fun reset() {
        lastTs = 0L
        lastLat = 0.0
        lastLon = 0.0
        candidateLat = 0.0
        candidateLon = 0.0
        candidateSince = 0L
        candidateHits = 0
        stayKey = ""
        stayLat = 0.0
        stayLon = 0.0
        stayArrivalAt = 0L
        departAt = 0L
        anchorLat = 0.0
        anchorLon = 0.0
        anchorSet = false
        stepsSinceAnchor = 0
        moved = false
        lastMoveAt = 0L
        lastRejectReason = null
    }
}

/**
 * 服务端配置 → 本地配置。缺省的字段用 [StayConfig] 的默认值补，
 * 不做「全有或全无」——服务端加一个新字段、老客户端也不会整套失效。
 */
fun com.todaylink.app.net.AppConfigDto.toStayConfig(base: StayConfig = StayConfig()): StayConfig =
    StayConfig(
        maxAccuracyM = if (maxAccuracyM > 0f) maxAccuracyM else base.maxAccuracyM,
        stayRadiusM = if (stayRadiusM > 0) stayRadiusM else base.stayRadiusM,
        leaveRadiusM = if (leaveRadiusM > 0) leaveRadiusM else base.leaveRadiusM,
        minStayMs = if (minStayMs > 0) minStayMs else base.minStayMs,
        graceMs = if (graceMs > 0) graceMs else base.graceMs,
        maxGapMs = if (maxGapMs > 0) maxGapMs else base.maxGapMs,
        autoReportStayMs = if (autoReportStayMs > 0) autoReportStayMs else base.autoReportStayMs,
        minMoveSteps = if (minMoveSteps > 0) minMoveSteps else base.minMoveSteps,
        moveDistanceM = if (moveDistanceM > 0) moveDistanceM else base.moveDistanceM,
        idleMs = if (idleMs > 0) idleMs else base.idleMs,
        moveSpeedMs = if (moveSpeedMs > 0f) moveSpeedMs else base.moveSpeedMs,
        moveStepsPerSample = if (moveStepsPerSample > 0) moveStepsPerSample else base.moveStepsPerSample,
    )
