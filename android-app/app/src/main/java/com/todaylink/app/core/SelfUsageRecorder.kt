package com.todaylink.app.core

import android.content.Context
import com.todaylink.app.data.AppDatabase
import com.todaylink.app.data.SelfUsageEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 记录「自己在这个 App 里待了多久」。
 *
 * 和 UsageStatsCollector 采的屏幕使用是两件事：那个是给对方看的手机整体使用，
 * 这个只服务首页那个圆环 —— 回答「我今天是不是又在这上面耗太久了」。
 * 数据只在本机，不上传。
 *
 * 用 Activity 的 onStart/onStop 而不是 onResume/onPause：弹个权限对话框、
 * 切到系统设置再回来，onPause 会被触发好几次，按它算会把时长切碎。
 */
object SelfUsageRecorder {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var enteredAt = 0L

    fun dayKey(time: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(time))

    fun onForeground() {
        if (enteredAt <= 0L) enteredAt = System.currentTimeMillis()
    }

    fun onBackground(context: Context) {
        val start = enteredAt
        enteredAt = 0L
        if (start <= 0L) return

        val now = System.currentTimeMillis()
        val delta = now - start
        // 小于 1 秒的停留忽略：切换页面、点通知进来又立刻退出的碎片不该计入
        if (delta < 1000L) return

        val appContext = context.applicationContext
        scope.launch {
            runCatching {
                val dao = AppDatabase.get(appContext).selfUsageDao()
                val key = dayKey(now)
                val existing = dao.byDate(key)
                dao.upsert(
                    SelfUsageEntity(
                        date = key,
                        foregroundMs = (existing?.foregroundMs ?: 0L) + delta,
                        updatedAt = now,
                    ),
                )
            }
        }
    }

    /** 当前这一刻正在进行的时长（还没落库的部分），首页圆环要算进去才不滞后 */
    fun currentSessionMs(): Long = if (enteredAt <= 0L) 0L else System.currentTimeMillis() - enteredAt
}
