package com.todaylink.app.track

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.todaylink.app.core.recordShutdown

/**
 * 关机广播：能收到就记一条，收不到（部分 ROM 静默关机）就算了，
 * 首页的开关机记录会退化成只显示开机时间，不编数据。
 */
class ShutdownReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_SHUTDOWN && action != "android.intent.action.QUICKBOOT_POWEROFF") return
        runCatching { recordShutdown(context.applicationContext) }
    }
}
