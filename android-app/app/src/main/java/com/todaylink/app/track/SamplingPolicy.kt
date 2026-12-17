package com.todaylink.app.track

/**
 * 自适应采样策略。
 *
 * 纯逻辑、不碰 Android API，方便直接单测。输入是「档位 + 当前速度 + 静止时长 + 是否城区」，
 * 输出目标采样间隔。切换有迟滞：升档（间隔变小）条件持续 30 秒才生效，降档（间隔变大）
 * 持续 60 秒才生效，避免在阈值附近来回抖。
 *
 * 三档规则（与方案文档一一对应）：
 *  - 省电 120s：静止 3 分钟 → 600s；不做 10/20 秒提速
 *  - 平衡 30s：静止 3 分钟 → 600s；≥25 m/s → 20s；城区且 ≥1.5 m/s → 10s；其余 30s
 *  - 高精度 15s：≥2.5 m/s → 10s；其余 15s；不做静止降频
 *
 * 注意顺序：静止判定优先级最高（省电/平衡），因为「人在原地」比特斯拉跑高速更常见，
 * 先判静止能避免车停着还按 20 秒刷。
 */
enum class SamplingTier(val wire: String) {
    SAVER("saver"),
    BALANCED("balanced"),
    HIGH("high"),
    ;

    companion object {
        fun from(wire: String?): SamplingTier = when (wire) {
            "saver" -> SAVER
            "high" -> HIGH
            else -> BALANCED
        }
    }
}

data class SamplingInput(
    val tier: SamplingTier,
    /** 当前速度 m/s；无速度时调用方用「位移 ÷ 时间」推算 */
    val speedMps: Double,
    /** 连续静止时长 ms（无 30m 级位移） */
    val stillMs: Long,
    /** 是否城区；未知时传 false（等同「其余移动」，不会误提速） */
    val urban: Boolean,
    val nowMs: Long,
)

data class SamplingDecision(
    val intervalMs: Long,
    /** 命中原因，直接进日志，方便事后解释「为什么这个点稀了」 */
    val reason: String,
    /** 是否仍在迟滞等待中（intervalMs 仍是旧值） */
    val holding: Boolean = false,
)

class SamplingPolicy(
    private val upHoldMs: Long = 30_000L,
    private val downHoldMs: Long = 60_000L,
) {
    private var applied: Long = -1L
    private var candidate: Long = -1L
    private var candidateSince: Long = 0L

    fun evaluate(input: SamplingInput): SamplingDecision {
        val target = targetOf(input)
        if (applied < 0L) {
            applied = target.intervalMs
            return target
        }
        if (target.intervalMs == applied) {
            candidate = -1L
            return target.copy(intervalMs = applied)
        }
        if (target.intervalMs != candidate) {
            candidate = target.intervalMs
            candidateSince = input.nowMs
            return SamplingDecision(applied, "HOLD:${target.reason}", holding = true)
        }
        val hold = if (target.intervalMs < applied) upHoldMs else downHoldMs
        if (input.nowMs - candidateSince >= hold) {
            applied = target.intervalMs
            candidate = -1L
            return target
        }
        return SamplingDecision(applied, "HOLD:${target.reason}", holding = true)
    }

    fun reset() {
        applied = -1L
        candidate = -1L
        candidateSince = 0L
    }

    /** 当前已生效的间隔（-1 表示还没评估过） */
    fun currentIntervalMs(): Long = applied

    companion object {
        const val STILL_MS = 3 * 60_000L
        const val STILL_INTERVAL_MS = 600_000L
        /** 1.1.4：三档统一成 60 / 30 / 15 秒，省电档不再用 120 秒 */
        const val SAVER_INTERVAL_MS = 60_000L
        const val BALANCED_INTERVAL_MS = 30_000L
        const val HIGH_INTERVAL_MS = 15_000L
        const val HIGH_SPEED_INTERVAL_MS = 20_000L
        const val URBAN_INTERVAL_MS = 10_000L
        const val HIGH_SPEED_MPS = 25.0
        const val URBAN_SPEED_MPS = 1.5
        const val VEHICLE_SPEED_MPS = 2.5

        /** 不含迟滞的纯目标值，单测直接打这个 */
        fun targetOf(input: SamplingInput): SamplingDecision = when (input.tier) {
            SamplingTier.SAVER -> if (input.stillMs >= STILL_MS) {
                SamplingDecision(STILL_INTERVAL_MS, "STILL")
            } else {
                SamplingDecision(SAVER_INTERVAL_MS, "BASE")
            }

            SamplingTier.BALANCED -> when {
                input.stillMs >= STILL_MS -> SamplingDecision(STILL_INTERVAL_MS, "STILL")
                input.speedMps >= HIGH_SPEED_MPS -> SamplingDecision(HIGH_SPEED_INTERVAL_MS, "HIGH_SPEED")
                input.urban && input.speedMps >= URBAN_SPEED_MPS ->
                    SamplingDecision(URBAN_INTERVAL_MS, "URBAN_MOVE")

                else -> SamplingDecision(BALANCED_INTERVAL_MS, "BASE")
            }

            SamplingTier.HIGH -> if (input.speedMps >= VEHICLE_SPEED_MPS) {
                SamplingDecision(URBAN_INTERVAL_MS, "VEHICLE")
            } else {
                SamplingDecision(HIGH_INTERVAL_MS, "BASE")
            }
        }

        /**
         * 城区兜底判定（高德返回不可用时）：最近 5 分钟内平均速度 < 15 m/s，
         * 且相邻航向变化 > 60° 的次数 ≥ 3 —— 走走停停、频繁转弯，是城区路网的特征，
         * 而高速/铁路是长时间同向。点不足 3 个时返回 null（无法判断）。
         */
        fun urbanByTracks(
            points: List<TrackSample>,
            windowMs: Long = 5 * 60_000L,
            nowMs: Long = System.currentTimeMillis(),
        ): Boolean? {
            val recent = points.filter { nowMs - it.ts in 0..windowMs }
            if (recent.size < 3) return null
            val span = (recent.last().ts - recent.first().ts).coerceAtLeast(1L)
            val distance = recent.zipWithNext().sumOf { (a, b) -> a.distanceTo(b) }
            val avgSpeed = distance / (span / 1000.0)
            var turns = 0
            for (i in 1 until recent.size - 1) {
                if (recent[i].bearing < 0 || recent[i - 1].bearing < 0) continue
                val delta = angleDelta(recent[i].bearing, recent[i - 1].bearing)
                if (delta > 60.0) turns += 1
            }
            return avgSpeed < 15.0 && turns >= 3
        }

        private fun angleDelta(a: Double, b: Double): Double {
            val d = kotlin.math.abs(a - b) % 360.0
            return if (d > 180.0) 360.0 - d else d
        }
    }
}

/** 判断城区用的最简轨迹样本，避免把 Android Location 带进纯逻辑层 */
data class TrackSample(
    val ts: Long,
    val lat: Double,
    val lon: Double,
    val bearing: Double,
) {
    fun distanceTo(other: TrackSample): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(other.lat - lat)
        val dLon = Math.toRadians(other.lon - lon)
        val a = kotlin.math.sin(dLat / 2) * kotlin.math.sin(dLat / 2) +
            kotlin.math.cos(Math.toRadians(lat)) * kotlin.math.cos(Math.toRadians(other.lat)) *
            kotlin.math.sin(dLon / 2) * kotlin.math.sin(dLon / 2)
        return 2 * r * kotlin.math.asin(kotlin.math.sqrt(a))
    }
}
