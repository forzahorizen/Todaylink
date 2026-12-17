package com.todaylink.app.track

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.todaylink.app.core.AppPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 解锁复活点。
 *
 * 系统闹钟是保活链的发动机，但发动机自己不会修。一旦被 ROM 悄悄清掉
 * （厂商「省电优化」、闹钟配额回收、Doze 深度休眠里的清理），进程里没有任何东西
 * 知道自己已经失去了复活能力——直到用户下次手动打开 App。
 *
 * 用户解锁屏幕是这台手机上最廉价、最不耗电的唤醒时机：
 * 不持锁、不轮询，只在「人刚解锁」这一下顺手做两件事——
 * 1. 把 3 分钟心跳闹钟重新排上（幂等，重复排只是覆盖同一个 PendingIntent）；
 * 2. 如果采集服务已经不在了，立刻补起来。
 *
 * 注意：ACTION_USER_PRESENT 不在 Android 8 起的隐式广播白名单里，
 * 不能写进清单，只能在进程存活时动态注册（见 TodayLinkApp）。
 * 也就是说它覆盖的是「进程还活着、但服务/闹钟没了」这一类；
 * 进程整个没了的情况由系统闹钟 + START_STICKY 负责。
 */
class ScreenUnlockReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        /*
         * USER_PRESENT：解锁（有锁屏密码/指纹的机器才会发）
         * SCREEN_ON：亮屏（没设锁屏的机器不会发 USER_PRESENT，只能靠这条）
         *
         * 两条都收：亮屏和解锁都是一天几十次的廉价时机，
         * 而这里要做的只是「读一次登录态 + 排一次闹钟」，几十毫秒的事。
         */
        if (action != Intent.ACTION_USER_PRESENT &&
            action != Intent.ACTION_SCREEN_ON &&
            action != Intent.ACTION_POWER_CONNECTED &&
            action != Intent.ACTION_POWER_DISCONNECTED
        ) return

        val app = context.applicationContext
        // AppPrefs 只能 suspend 读，用 goAsync 把接收器的存活期延长到读完之后
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val settings = runCatching { AppPrefs(app).current() }.getOrNull() ?: return@launch
                // 没登录就什么都不做，别给未登录的机器排无意义的闹钟
                if (settings.token.isBlank()) return@launch

                runCatching { HeartbeatReceiver.scheduleNext(app) }

                if (settings.backgroundCollectionEnabled && !TrackingService.running) {
                    val ok = runCatching { TrackingService.start(app) }.isSuccess
                    Log.i(TAG, "screen on/unlock: re-armed heartbeat, service restart=$ok")
                }
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val TAG = "TodayLinkKeepAlive"
    }
}
