package com.todaylink.app.track

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import com.todaylink.app.core.ScreenTimeline
import com.todaylink.app.core.TimeUtils
import com.todaylink.app.data.AppUsageEntity
import java.util.concurrent.ConcurrentHashMap

data class UsageSnapshot(
    val date: String,
    val unlockCount: Int,
    val screenOnMs: Long,
    val apps: List<AppUsageEntity>,
    /** false = 没拿到「使用情况访问」权限，这份是无效占位，调用方必须跳过落库 */
    val permitted: Boolean = true,
)

class UsageStatsCollector(private val context: Context) {

    private val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
    private val pm = context.packageManager
    private val labelCache = ConcurrentHashMap<String, String>()

    fun hasPermission(): Boolean = try {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName,
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName,
            )
        }
        mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) {
        false
    }

    /**
     * 采集某一天的使用数据。
     *
     * 这里不再用 `queryAndAggregateUsageStats().totalTimeInForeground`，
     * 那个值按系统内部的时间桶聚合，桶边界不对齐时会把区间外的时长也算进来，
     * 所以在部分机型上和系统「数字健康 / 应用使用时长」能差出几十分钟甚至几小时。
     *
     * 改成直接读 `UsageEvents` 自己配对：
     *   进入前台（MOVE_TO_FOREGROUND / ACTIVITY_RESUMED）记开始时间，
     *   离开前台（MOVE_TO_BACKGROUND / ACTIVITY_PAUSED）或熄屏时结算。
     * 这样得到的是精确到秒的真实前台时长，和系统口径一致。
     */
    @Suppress("DEPRECATION")
    fun collect(date: String = TimeUtils.today()): UsageSnapshot {
        /*
         * 没有「使用情况访问」权限时 queryEvents 返回空流，后面会算出
         * 0 解锁 / 0 亮屏 / 空 apps 的「全 0」快照。调用方拿它去 saveUsage，
         * 会先删掉已有的应用明细再写 0，把脱敏数据静默清空（E-A02）。
         * 这里直接返回带 permitted=false 的无效快照，且不跑 queryEvents；
         * 返回类型保持不变，由调用方按 permitted 决定是否落库。
         */
        if (!hasPermission()) {
            return UsageSnapshot(date, 0, 0L, emptyList(), permitted = false)
        }
        val start = TimeUtils.startOfDay(date)
        val end = minOf(System.currentTimeMillis(), TimeUtils.endOfDay(date))

        var unlockCount = 0
        var screenFromEvents = 0L
        var screenOnAt: Long? = null
        var lastEventTs = start

        val totals = HashMap<String, Long>()
        val active = HashMap<String, Long>()

        /**
         * 所有前台区间（包含桌面、系统界面这些「噪声」应用）。
         *
         * 用途：亮屏时长的兜底。华为 / 部分 ROM 的 UsageEvents 里**没有**
         * SCREEN_INTERACTIVE / SCREEN_NON_INTERACTIVE 事件，只靠它们算屏幕时长会得到 0，
         * 于是报告页出现「屏幕时长 不足1分钟」但下面 TodayLink 用了 6 分钟的矛盾。
         * 只要有应用在前台，屏幕必然是亮的，所以用前台区间的并集兜底。
         */
        val intervals = ArrayList<LongArray>()

        /**
         * 已知熄屏区间（由心跳每 3 分钟采样得到）。
         * 统计时把这些区间从任何前台会话里剔除 —— 这是「屏幕时长离谱」的根因修复：
         * 熄屏后 ROM 不发 PAUSED 时，最后一个应用会一路吃到下一次采集。
         */
        val offWindows = ScreenTimeline.offWindows(context, date, end)

        /** 把 [from,to] 里落在已知熄屏区间的部分剪掉 */
        fun clip(from: Long, to: Long): List<LongArray> {
            if (to <= from) return emptyList()
            if (offWindows.isEmpty()) return listOf(longArrayOf(from, to))
            var segs: List<LongArray> = listOf(longArrayOf(from, to))
            for (w in offWindows) {
                if (w[1] <= w[0]) continue
                val next = ArrayList<LongArray>(segs.size + 1)
                for (s in segs) {
                    if (w[1] <= s[0] || w[0] >= s[1]) {
                        next.add(s)
                        continue
                    }
                    if (w[0] > s[0]) next.add(longArrayOf(s[0], minOf(w[0], s[1])))
                    if (w[1] < s[1]) next.add(longArrayOf(maxOf(w[1], s[0]), s[1]))
                }
                segs = next
            }
            return segs.filter { it[1] > it[0] }
        }

        fun settlePkg(pkg: String, ts: Long) {
            val since = active.remove(pkg) ?: return
            val to = ts.coerceAtLeast(since)
            for (seg in clip(since, to)) {
                val len = seg[1] - seg[0]
                if (len > 0) {
                    totals[pkg] = (totals[pkg] ?: 0L) + len
                    intervals.add(seg)
                }
            }
        }

        /** 结算所有正在前台的 app 到 ts */
        fun settle(ts: Long) {
            for (pkg in active.keys.toList()) settlePkg(pkg, ts)
        }

        /**
         * 亮屏起始时刻。null 表示当前熄屏。
         *
         * 注意：部分机型（vivo 实测）会连续发两条 SCREEN_INTERACTIVE 而不发
         * SCREEN_NON_INTERACTIVE。如果第二次直接覆盖 screenOnAt，前一段亮屏
         * 时长就整段丢失（实测一天能丢 27 分钟）。所以必须先结算再重新起算。
         */
        fun screenOn(ts: Long) {
            screenOnAt?.let { screenFromEvents += (ts - it).coerceAtLeast(0L) }
            screenOnAt = ts
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) unlockCount += 1
        }

        fun screenOff(ts: Long) {
            screenOnAt?.let { screenFromEvents += (ts - it).coerceAtLeast(0L) }
            screenOnAt = null
        }

        runCatching {
            val events = usm.queryEvents(start, end)
            if (events != null) {
                val e = UsageEvents.Event()
                while (events.hasNextEvent()) {
                    events.getNextEvent(e)
                    val ts = e.timeStamp.coerceIn(start, end)
                    lastEventTs = ts
                    val pkg = e.packageName.orEmpty()
                    when (e.eventType) {
                        UsageEvents.Event.SCREEN_INTERACTIVE -> screenOn(ts)

                        UsageEvents.Event.SCREEN_NON_INTERACTIVE -> {
                            screenOff(ts)
                            // 熄屏后不应该继续累计前台时长（部分 ROM 不发 PAUSED）
                            settle(ts)
                        }

                        UsageEvents.Event.KEYGUARD_HIDDEN -> {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) unlockCount += 1
                        }

                        // ACTIVITY_RESUMED == MOVE_TO_FOREGROUND == 1
                        UsageEvents.Event.MOVE_TO_FOREGROUND -> {
                            // 桌面 / 系统界面 / 输入法也要记：它们同样占着亮屏时间，
                            // 只是最后不进应用明细（见下面的 isNoise 过滤）
                            if (pkg.isBlank()) continue
                            // 切换到新应用时，把其它应用在跑的会话结算掉
                            for (other in active.keys.filter { it != pkg }) settlePkg(other, ts)
                            // 同一个应用内 Activity 切换也会发 RESUMED。
                            // 先结算到当前时刻再重新起算 —— 即使 PAUSED 迟到或丢失，
                            // 时长也不会漏算，而且不会重复计数。
                            settlePkg(pkg, ts)
                            active[pkg] = ts
                        }

                        // ACTIVITY_PAUSED == MOVE_TO_BACKGROUND == 2
                        UsageEvents.Event.MOVE_TO_BACKGROUND -> {
                            if (pkg.isBlank()) continue
                            settlePkg(pkg, ts)
                        }
                    }
                }
            }
        }

        /**
         * 结尾结算：
         * 之前无条件 `screenOff(end)`，等于假设「此刻屏幕一定亮着」。
         * 实际熄屏后（尤其华为不发 NON_INTERACTIVE）会把整段熄屏时间
         * 全算成前台时长 —— 一次夜间熄屏就能凭空多出 8 小时。
         * 所以先看当前是否真的亮屏：亮屏才算到 end，熄屏只结算到最后一个事件。
         */
        val interactive = ScreenTimeline.isInteractive(context)
        val closeAt = if (interactive) end else lastEventTs.coerceIn(start, end)
        screenOff(closeAt)
        // 还在前台的应用（用户此刻正在用）算到 closeAt
        settle(closeAt)

        val span = (end - start).coerceAtLeast(0L)

        /**
         * 前台区间的并集（合并重叠，分屏时两个应用会同时在前台）。
         * 这是「屏幕至少亮了多久」的下界。
         */
        val unionMs = run {
            if (intervals.isEmpty()) return@run 0L
            val sorted = intervals.sortedBy { it[0] }
            var total = 0L
            var curStart = sorted[0][0]
            var curEnd = sorted[0][1]
            for (i in 1 until sorted.size) {
                val s = sorted[i][0]
                val e = sorted[i][1]
                if (s <= curEnd) {
                    if (e > curEnd) curEnd = e
                } else {
                    total += curEnd - curStart
                    curStart = s
                    curEnd = e
                }
            }
            total += curEnd - curStart
            total
        }.coerceIn(0L, span)

        // 系统有亮屏事件就用系统的；没有（或被 ROM 吞了）就用前台并集兜底。
        // 取两者较大值：应用在前台时屏幕一定亮着，不可能出现「应用时长 > 屏幕时长」。
        val screenOnMs = maxOf(screenFromEvents.coerceIn(0L, span), unionMs)

        val appList = totals.entries
            .filter { !isNoise(it.key) }
            .filter { it.value in 1..span }
            .sortedByDescending { it.value }

        // 亮屏时长里总有一部分不属于任何具体应用：桌面、锁屏、通知栏、系统界面。
        // 这些被 isNoise 过滤掉了，如果列表里不体现，加起来就对不上屏幕时长。
        // 这里补一条「系统与桌面」，让明细合计恒等于屏幕时长。
        val apps = ArrayList<AppUsageEntity>()
        for ((pkg, ms) in appList) {
            apps.add(
                AppUsageEntity(
                    date = date,
                    packageName = pkg,
                    appName = label(pkg),
                    totalMs = ms,
                ),
            )
        }
        val remainder = screenOnMs - totalOf(apps)
        if (remainder >= 60_000L) {
            apps.add(
                AppUsageEntity(
                    date = date,
                    packageName = "system.desktop",
                    appName = "系统与桌面",
                    totalMs = remainder,
                ),
            )
        }

        return UsageSnapshot(date, unlockCount, screenOnMs, apps)
    }

    private fun totalOf(apps: List<AppUsageEntity>): Long = apps.sumOf { it.totalMs }

    private fun label(packageName: String): String {
        labelCache[packageName]?.let { return it }
        val name = runCatching {
            val info: ApplicationInfo = if (Build.VERSION.SDK_INT >= 33) {
                pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(packageName, 0)
            }
            pm.getApplicationLabel(info).toString()
        }.getOrNull().orEmpty().ifBlank {
            packageName.split('.').lastOrNull().orEmpty().replaceFirstChar { it.uppercase() }
        }
        labelCache[packageName] = name
        return name
    }

    private fun isNoise(pkg: String): Boolean {
        if (pkg.isBlank()) return true
        if (pkg == "android") return true
        return pkg == "com.android.systemui" ||
            pkg.contains("launcher") ||
            pkg.endsWith(".inputmethod") ||
            pkg == "com.android.permissioncontroller" ||
            pkg == "com.google.android.permissioncontroller"
    }
}
