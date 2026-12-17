package com.todaylink.app.core

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object TimeUtils {
    val ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

    private val ISO: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
    private val TIME: DateTimeFormatter =
        DateTimeFormatter.ofPattern("HH:mm", Locale.US)
    private val DATE_TIME: DateTimeFormatter =
        DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.US)

    fun nowIso(): String = Instant.now().atZone(ZONE).format(ISO)

    fun isoOf(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).atZone(ZONE).format(ISO)

    fun today(): String = LocalDate.now(ZONE).toString()

    fun dateOf(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).atZone(ZONE).toLocalDate().toString()

    fun startOfDay(date: String): Long =
        LocalDate.parse(date).atStartOfDay(ZONE).toInstant().toEpochMilli()

    fun endOfDay(date: String): Long =
        LocalDate.parse(date).plusDays(1).atStartOfDay(ZONE).toInstant().toEpochMilli() - 1

    fun shiftDate(date: String, days: Long): String =
        LocalDate.parse(date).plusDays(days).toString()

    fun lastNDates(n: Int, endDate: String = today()): List<String> =
        (n - 1 downTo 0).map { shiftDate(endDate, -it.toLong()) }

    fun timeLabel(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).atZone(ZONE).format(TIME)

    /**
     * 聊天日期分组用的 key（yyyy-MM-dd）。
     * 用日期而不是「今天/昨天」做 key：跨零点以后分组要跟着变，
     * 但历史消息本身没变 —— key 用绝对日期，文案才用相对日期。
     */
    fun chatDayKey(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).atZone(ZONE).toLocalDate().toString()

    /**
     * 聊天日期分隔条的文案。规则：
     * - 今天 → 「今天」
     * - 昨天 → 「昨天」
     * - 同一年 → 「M月D日」（不显示年份）
     * - 往年   → 「YYYY年M月D日」
     *
     * [now] 只是为了让跨零点后的「今天」跟着变，正常调用不用传。
     */
    fun chatDayLabel(epochMs: Long, now: Long = System.currentTimeMillis()): String {
        val d = Instant.ofEpochMilli(epochMs).atZone(ZONE).toLocalDate()
        val today = Instant.ofEpochMilli(now).atZone(ZONE).toLocalDate()
        return when {
            d == today -> "今天"
            d == today.minusDays(1) -> "昨天"
            d.year == today.year -> "${d.monthValue}月${d.dayOfMonth}日"
            else -> "${d.year}年${d.monthValue}月${d.dayOfMonth}日"
        }
    }

    fun dateTimeLabel(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).atZone(ZONE).format(DATE_TIME)

    fun prettyDate(date: String): String {
        val d = runCatching { LocalDate.parse(date) }.getOrNull() ?: return date
        return "${d.monthValue}月${d.dayOfMonth}日"
    }

    fun weekdayShort(date: String): String {
        val d = runCatching { LocalDate.parse(date) }.getOrNull() ?: return ""
        return when (d.dayOfWeek.value) {
            1 -> "周一"; 2 -> "周二"; 3 -> "周三"; 4 -> "周四"
            5 -> "周五"; 6 -> "周六"; else -> "周日"
        }
    }

    fun humanDuration(ms: Long): String {
        val totalMin = (ms / 60_000).coerceAtLeast(0)
        return when {
            totalMin >= 60 -> {
                val h = totalMin / 60
                val m = totalMin % 60
                if (m > 0) "${h}小时${m}分" else "${h}小时"
            }
            totalMin > 0 -> "${totalMin}分钟"
            else -> "不足1分钟"
        }
    }

    fun compactDuration(ms: Long): String {
        val totalMin = (ms / 60_000).coerceAtLeast(0)
        return if (totalMin >= 60) "${totalMin / 60}h${(totalMin % 60).toString().padStart(2, '0')}m"
        else "${totalMin}m"
    }

    /**
     * 时间轴 / 地图胶囊用的时长：8分、1小时5分、<1分。
     *
     * 刻意不用 "8m"：时间轴同一行里还有「步行 106 m」，两个 m 一个是分钟一个是米，
     * 容易造成误读。报告页那条很窄的横条仍用 [compactDuration]，
     * 那里不挨着距离，且宽度只够 "1h05m"。
     */
    fun compactMinutes(minutes: Long): String = when {
        minutes <= 0L -> "<1分"
        minutes < 60 -> "${minutes}分"
        minutes % 60 == 0L -> "${minutes / 60}小时"
        else -> "${minutes / 60}小时${minutes % 60}分"
    }

    /** 毫秒版 [compactMinutes] */
    fun durationCn(ms: Long): String = compactMinutes((ms / 60_000).coerceAtLeast(0))
}
