package com.todaylink.app.core

import android.content.Context
import android.os.PowerManager

/**
 * 熄屏时间轴。
 *
 * 为什么需要它：
 * UsageEvents 里的 ACTIVITY_PAUSED / SCREEN_NON_INTERACTIVE 在华为、vivo 上并不可靠
 * （熄屏不发 PAUSED、或者压根没有 SCREEN_* 事件）。原来的兜底是「前台区间并集」，
 * 熄屏后最后一个应用的前台区间会一直延续到下一次采集，
 * 于是出现「屏幕时长 12 小时」「TodayLink 用了 8 小时」这种离谱数字。
 *
 * 这里在每次心跳（3 分钟）时采样一次 PowerManager.isInteractive，
 * 只记录**状态变化**，得到当天已知的熄屏区间；统计时把这些区间从时长里剔除。
 *
 * 关键取舍：只剔除「确定熄屏」的时间。采样有缺口（服务被杀）时不做任何推断，
 * 宁可少扣一点也不凭空扣数据。
 */
object ScreenTimeline {

    private const val PREF = "screen_timeline"
    private const val KEEP_DAYS = 3
    private const val MAX_POINTS = 600

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun isInteractive(context: Context): Boolean = try {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.isInteractive
    } catch (_: Exception) {
        true
    }

    /** 采样一次；只有状态发生变化才落盘。 */
    fun record(context: Context, ts: Long = System.currentTimeMillis()) {
        runCatching {
            val on = isInteractive(context)
            val date = TimeUtils.dateOf(ts)
            val sp = prefs(context)
            val raw = sp.getString(date, "").orEmpty()
            val list = raw.split(',').filter { it.isNotBlank() }.toMutableList()

            val lastState = list.lastOrNull()
                ?.substringAfter(':')
                ?.toIntOrNull()

            if (list.isEmpty()) {
                // 当天第一条：不假设此前状态，只从此刻开始记账
                list.add("$ts:${if (on) 1 else 0}")
            } else if (lastState != (if (on) 1 else 0)) {
                list.add("$ts:${if (on) 1 else 0}")
            } else {
                return@runCatching
            }

            val trimmed = if (list.size > MAX_POINTS) list.takeLast(MAX_POINTS) else list
            sp.edit().putString(date, trimmed.joinToString(",")).apply()
            cleanup(context, sp, date)
        }
    }

    private fun cleanup(context: Context, sp: android.content.SharedPreferences, today: String) {
        val cutoff = TimeUtils.shiftDate(today, -KEEP_DAYS.toLong())
        val editor = sp.edit()
        var dirty = false
        for (key in sp.all.keys) {
            if (key < cutoff) {
                editor.remove(key)
                dirty = true
            }
        }
        if (dirty) editor.apply()
    }

    /**
     * 当天已知的熄屏区间 [[from, to], ...]。
     * 如果当前仍处于熄屏，最后一段会闭合到 now。
     */
    fun offWindows(context: Context, date: String, now: Long = System.currentTimeMillis()): List<LongArray> {
        val raw = runCatching { prefs(context).getString(date, "").orEmpty() }.getOrDefault("")
        if (raw.isBlank()) return emptyList()

        val points = raw.split(',')
            .mapNotNull { item ->
                val ts = item.substringBefore(':').toLongOrNull() ?: return@mapNotNull null
                val on = item.substringAfter(':').toIntOrNull() ?: return@mapNotNull null
                longArrayOf(ts, on.toLong())
            }
            .sortedBy { it[0] }

        val out = ArrayList<LongArray>()
        var offAt: Long? = null
        for (p in points) {
            if (p[1] == 0L) {
                if (offAt == null) offAt = p[0]
            } else if (offAt != null) {
                if (p[0] > offAt!!) out.add(longArrayOf(offAt!!, p[0]))
                offAt = null
            }
        }
        offAt?.let { start ->
            if (!isInteractive(context) && now > start) out.add(longArrayOf(start, now))
        }
        return out
    }
}
