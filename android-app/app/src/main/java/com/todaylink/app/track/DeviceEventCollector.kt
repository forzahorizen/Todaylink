package com.todaylink.app.track

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import com.todaylink.app.core.DeviceEventStore
import com.todaylink.app.core.bootTimestamp
import java.util.concurrent.ConcurrentHashMap

/**
 * 采集「手机开关时间 + 应用开关记录」。
 *
 * 数据来源：
 * - 开机：SystemClock.elapsedRealtime() 倒推，开机 30 秒内由 BootReceiver / 服务启动时写入；
 * - 关机：ACTION_SHUTDOWN 广播（部分 ROM 不发，拿不到就是拿不到，不编）；
 * - 应用切换：UsageStatsManager 的 UsageEvents（需要「使用情况访问」权限），
 *   和屏幕使用统计同一套过滤，桌面/输入法/权限弹窗这些噪声不进列表。
 */
class DeviceEventCollector(private val context: Context) {

    private val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
    private val pm = context.packageManager
    private val labelCache = ConcurrentHashMap<String, String>()

    private val store = DeviceEventStore(context)
    private val ownPackage = context.packageName

    fun hasUsagePermission(): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                ownPackage,
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ownPackage)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /** 开机记录：只在「开机时间发生变化」时写，重启 App 不会重复写 */
    fun recordBootIfNeeded() {
        val boot = bootTimestamp()
        val stored = store.lastBootTs()
        // 误差 60 秒内视为同一次开机
        if (stored > 0 && kotlin.math.abs(stored - boot) < 60_000L) return
        store.setLastBootTs(boot)
        store.add(
            listOf(
                DeviceEventStore.Record(
                    id = DeviceEventStore.recordId(boot, "boot", ""),
                    ts = boot,
                    type = "boot",
                    label = "开机",
                    pkg = "",
                    uploaded = false,
                ),
            ),
        )
    }

    /**
     * 应用切换事件。游标推进到现在，重复调用只会拿增量，
     * 所以服务每 15 分钟调一次、用户每次打开 App 调一次都不会重复。
     */
    fun collectAppEvents(maxRecords: Int = 400): Int {
        val manager = usm ?: return 0
        if (!hasUsagePermission()) return 0
        val from = store.eventsCursor()
        val now = System.currentTimeMillis()
        if (now - from < 1_000L) return 0

        val pending = ArrayList<DeviceEventStore.Record>()

        /*
         * 前台状态机。
         *
         * 原来是把每个 MOVE_TO_FOREGROUND / MOVE_TO_BACKGROUND 都记一条，结果就是
         * 「打开淘宝 → 关闭 → 又打开 → 又关闭」刷一屏：Android 在同一应用内部换 Activity、
         * 弹权限框、旋屏、从后台恢复，都会再发一次 FOREGROUND/BACKGROUND。
         * 这些不是用户行为，是系统的生命周期噪声。
         *
         * 现在的规则只有两条：
         * 1. 只有「前台包真的变了」才算一次打开；同一个包重复的 FOREGROUND 直接忽略。
         * 2. 只有「当前前台包」发来的 BACKGROUND 才算关闭；别的包的关闭事件一律忽略
         *    （它们本来就是迟到/重复的）。
         * 顺带把「有 open 没 close」的漏关补上，保证成对。
         */
        var foreground = store.lastForeground()
        runCatching {
            val events: UsageEvents = manager.queryEvents(from, now) ?: return@runCatching
            val e = UsageEvents.Event()
            while (events.hasNextEvent() && pending.size < maxRecords) {
                events.getNextEvent(e)
                val pkg = e.packageName.orEmpty()
                if (pkg.isBlank() || pkg == ownPackage || isNoise(pkg)) continue
                when (e.eventType) {
                    UsageEvents.Event.MOVE_TO_FOREGROUND -> {
                        if (pkg == foreground) continue // 同一应用的生命周期噪声
                        val ts = e.timeStamp
                        // 上一个应用还没有关：补一条关闭，保证「开-关」成对
                        if (foreground.isNotBlank()) {
                            pending.add(closeRecord(foreground, ts))
                        }
                        pending.add(
                            DeviceEventStore.Record(
                                id = DeviceEventStore.recordId(ts, "app_open", pkg),
                                ts = ts,
                                type = "app_open",
                                label = label(pkg),
                                pkg = pkg,
                                uploaded = false,
                            ),
                        )
                        foreground = pkg
                    }

                    UsageEvents.Event.MOVE_TO_BACKGROUND -> {
                        if (pkg != foreground) continue // 不是当前前台，忽略
                        val ts = e.timeStamp
                        pending.add(closeRecord(pkg, ts))
                        foreground = ""
                    }
                }
            }
        }
        store.setEventsCursor(now)
        store.setLastForeground(foreground)
        val merged = mergeFlaps(pending)
        if (merged.isEmpty()) return 0
        return store.add(merged)
    }

    fun pendingCount(): Int = store.pending().size

    /**
     * 合并「关了又立刻开」的抖动。
     *
     * 实测部分浏览器一次打开就产生多对 open/close（相隔几十毫秒到几秒）：
     * 系统在换 Activity、弹「用哪个应用打开」、返回栈重建时都会发一遍前后台事件。
     * 宏观上用户只是打开了一个应用，微观上是五六条记录 —— 这就是用户说的
     * 「打开淘宝一分钟，打开又关闭」的来源。
     *
     * 规则：同一包名在 [windowMs] 内「close 紧跟 open」，两条一起丢掉，
     * 相当于这段会话一直在继续。丢掉之后，后面那次真正的 close 会跟最开始的 open 配对。
     */
    private fun mergeFlaps(
        records: List<DeviceEventStore.Record>,
        windowMs: Long = 60_000L,
    ): List<DeviceEventStore.Record> {
        if (records.size < 2) return records
        val out = ArrayList<DeviceEventStore.Record>(records.size)
        var i = 0
        while (i < records.size) {
            val cur = records[i]
            val next = records.getOrNull(i + 1)
            if (cur.type == "app_close" && next != null &&
                next.type == "app_open" && next.pkg == cur.pkg &&
                next.ts - cur.ts <= windowMs
            ) {
                i += 2
                continue
            }
            out.add(cur)
            i += 1
        }
        return out
    }

    private fun closeRecord(pkg: String, ts: Long) = DeviceEventStore.Record(
        id = DeviceEventStore.recordId(ts, "app_close", pkg),
        ts = ts,
        type = "app_close",
        label = label(pkg),
        pkg = pkg,
        uploaded = false,
    )

    private fun label(packageName: String): String {
        labelCache[packageName]?.let { return it }
        val name = runCatching {
            val info = if (Build.VERSION.SDK_INT >= 33) {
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
        return pkg == "android" ||
            pkg == "com.android.systemui" ||
            pkg.contains("launcher") ||
            pkg.endsWith(".inputmethod") ||
            pkg == "com.android.permissioncontroller" ||
            pkg == "com.google.android.permissioncontroller" ||
            // 系统弹窗：「用哪个应用打开」「安装包解析」，这些一闪而过的焦点切换不是用户行为
            pkg == "com.android.packageinstaller" ||
            pkg == "com.google.android.packageinstaller" ||
            pkg == "com.android.intentresolver" ||
            pkg == "com.android.internal.app"
    }
}
