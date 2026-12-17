package com.todaylink.app.track

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.todaylink.app.core.AppPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        /*
         * 开机类广播不止 BOOT_COMPLETED 一条：
         * - QUICKBOOT_POWERON 是华为/OPPO 的「快速开机」，走这条的机器收不到 BOOT_COMPLETED；
         * - TIME_SET / TIMEZONE_CHANGED 之后 RTC 闹钟的触发时刻会错位，必须重排；
         * - MY_PACKAGE_REPLACED 覆盖升级后系统会清空本应用的闹钟。
         * 少接一条，对应场景下闹钟链就永久断了 —— 表现就是「停摆但没人报错」。
         */
        if (action !in WATCHED_ACTIONS) return

        val appContext = context.applicationContext
        // 先把「这次开机」写进操作记录，再考虑要不要拉起采集服务
        runCatching { DeviceEventCollector(appContext).recordBootIfNeeded() }

        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val settings = AppPrefs(appContext).current()
                if (settings.token.isNotBlank()) {
                    /*
                     * 开机 / 应用升级之后，系统会把 AlarmManager 里排的闹钟全部清空。
                     * 这条 3 分钟闹钟是整个保活链的发动机，不补上就等于「活着但没人叫」。
                     *
                     * 注意不能只在 trackingEnabled 时才排：看护方通常不共享自己的位置，
                     * 服务不会启动、进程也不会被拉起，可它恰恰是最需要收到「对方失联」提醒的一方。
                     */
                    runCatching { HeartbeatReceiver.scheduleNext(appContext) }
                    // 周期任务也要重排：虽然 setPersisted 能跨重启，但升级后仍需重新登记
                    runCatching { KeepAliveJobService.schedule(appContext) }
                    if (settings.backgroundCollectionEnabled) {
                        runCatching { TrackingService.start(appContext) }
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        /** 这些广播之后系统的 AlarmManager 都可能不再持有我们的闹钟，一律重排 */
        private val WATCHED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
        )
    }
}
