package com.todaylink.app.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 后台稳定性：与服务端 runtimeRules.ts 保持同一套红线。 */
enum class RuntimeStabilityStatus(val wire: String) {
    Green("green"),
    Amber("amber"),
    Red("red"),
    Gray("gray"),
    Future("future"),
    ;

    companion object {
        fun fromWire(value: String?): RuntimeStabilityStatus = when (value) {
            "green" -> Green
            "amber" -> Amber
            "red" -> Red
            "future" -> Future
            else -> Gray
        }
    }
}

object RuntimeStabilityRules {
    const val DISCONNECT_LIMIT = 1
    const val UPLOAD_FAIL_LIMIT = 30
    const val UNRESPONSIVE_RATIO = 0.5
    const val SCHEMA_VERSION = 1

    /** 正常心跳约 3 分钟一次；超过 6 分钟没有任何成功信号才开始计未响应 */
    const val HEARTBEAT_GRACE_MS = 6 * 60_000L

    fun judge(observedSec: Int, disconnectCount: Int, uploadFailed: Int, unresponsiveSec: Int): RuntimeStabilityStatus {
        val observed = max(0, observedSec)
        val disconnect = max(0, disconnectCount) >= DISCONNECT_LIMIT
        val upload = max(0, uploadFailed) >= UPLOAD_FAIL_LIMIT
        // 整数比较，边界取等号：2 × 未响应 >= 已观测
        val unresponsive = observed > 0 && max(0, unresponsiveSec) * 2 >= observed
        if (disconnect || upload || unresponsive) return RuntimeStabilityStatus.Red
        if (max(0, uploadFailed) > 0 || max(0, unresponsiveSec) > 0) return RuntimeStabilityStatus.Amber
        return RuntimeStabilityStatus.Green
    }

    fun stableRate(greenCompleted: Int, completed: Int): Double? {
        if (completed <= 0) return null
        return (greenCompleted.coerceAtLeast(0) * 1000.0 / completed).roundToInt() / 10.0
    }

    /** 一次心跳间隔中，超过宽限期的那部分才算未响应 */
    fun unresponsiveMs(gapMs: Long, graceMs: Long = HEARTBEAT_GRACE_MS): Long {
        if (gapMs <= 0) return 0L
        return max(0L, gapMs - max(0L, graceMs))
    }
}

data class StabilityIntervalPart(
    val date: String,
    val hour: Int,
    val observedMs: Long,
    val unresponsiveMs: Long,
)

/**
 * 把一段「上次成功心跳 → 本次成功心跳」的连续观测按本地整点切桶。
 * 未响应属于间隔末尾（超过宽限期仍未收到信号的那段）；跨小时时按重叠部分分摊。
 * 用单调时钟得到 duration，再用当前墙钟反推起点，系统改时间不会把时长算错得离谱。
 */
fun splitStabilityInterval(
    startWallMs: Long,
    durationMs: Long,
    unresponsiveMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): List<StabilityIntervalPart> {
    if (durationMs <= 0L) return emptyList()
    val end = startWallMs + durationMs
    val safeUnresponsive = unresponsiveMs.coerceIn(0L, durationMs)
    val unresponsiveStart = end - safeUnresponsive
    val dateFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)
    val result = ArrayList<StabilityIntervalPart>(3)
    var cursor = startWallMs
    while (cursor < end) {
        val zdt = Instant.ofEpochMilli(cursor).atZone(zone)
        val nextHour = zdt.truncatedTo(ChronoUnit.HOURS).plusHours(1).toInstant().toEpochMilli()
        val segEnd = min(end, nextHour)
        val observed = segEnd - cursor
        val unres = max(0L, min(segEnd, end) - max(cursor, unresponsiveStart))
        val date = zdt.toLocalDate().format(dateFmt)
        val hour = zdt.hour
        val last = result.lastOrNull()
        if (last != null && last.date == date && last.hour == hour) {
            result[result.lastIndex] = last.copy(
                observedMs = last.observedMs + observed,
                unresponsiveMs = last.unresponsiveMs + unres,
            )
        } else {
            result.add(StabilityIntervalPart(date, hour, observed, unres))
        }
        cursor = segEnd
    }
    return result
}

fun formatStabilityDuration(seconds: Int): String {
    val total = seconds.coerceAtLeast(0)
    if (total == 0) return "0 分钟"
    if (total < 60) return "$total 秒"
    val minutes = total / 60
    val rest = total % 60
    return if (rest == 0) "$minutes 分钟" else "$minutes 分 $rest 秒"
}
