package com.todaylink.app.track

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.util.Log
import com.todaylink.app.core.AppPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 保活的第二发动机（JobScheduler 周期任务）。
 *
 * 为什么闹钟之外还要这一条：
 * 3 分钟心跳闹钟是保活链的主力，但它有两个已知的死法——
 * 1. ROM 的「省电优化」会悄悄清掉第三方闹钟；
 * 2. Doze 深度休眠里 setAndAllowWhileIdle 会被限流到 9~15 分钟。
 *
 * JobScheduler 的周期任务走的是另一套调度器，和 AlarmManager 互不影响，
 * 而且 [JobInfo.Builder.setPersisted] 能把它持久化到**重启之后**——
 * 开机广播没送到、应用刚升级完还没被打开，这条任务依然会被系统拉起来。
 *
 * 它只做三件事：补闹钟、补服务、立刻结束。不持锁、不联网、不常驻，
 * 15 分钟一次的开销可以忽略。
 */
class KeepAliveJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        val app = applicationContext
        /*
         * AppPrefs 是 DataStore 实现，只能 suspend 读；JobService 又要求 onStartJob 同步返回。
         * 所以这里返回 true（表示「活还没干完」），读完再 jobFinished，不要在 onStartJob 里阻塞。
         */
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val settings = runCatching { AppPrefs(app).current() }.getOrNull()
                if (settings != null && settings.token.isNotBlank()) {
                    // 补闹钟：这是主要目的，闹钟链断了全靠这里接上
                    val armed = runCatching { HeartbeatReceiver.scheduleNext(app) }.isSuccess
                    var restarted = false
                    if (settings.backgroundCollectionEnabled && !TrackingService.running) {
                        restarted = runCatching { TrackingService.start(app) }.isSuccess
                    }
                    Log.i(TAG, "job tick: heartbeat re-armed=$armed service restart=$restarted")
                }
            } finally {
                // 第二参数 false = 不需要系统按退避策略重试，15 分钟后自然会再来一次
                jobFinished(params, false)
            }
        }
        return true
    }

    /** 系统要收回任务时才走到这里；下次周期到点会重新调 onStartJob */
    override fun onStopJob(params: JobParameters?): Boolean = true

    companion object {
        private const val TAG = "TodayLinkKeepAlive"
        private const val JOB_ID = 4801

        /** 系统允许的最小周期就是 15 分钟，再小会被抬到 15 分钟 */
        private const val PERIOD_MS = 15 * 60_000L

        fun schedule(context: Context) {
            val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val component = ComponentName(context, KeepAliveJobService::class.java)

            runCatching {
                val builder = JobInfo.Builder(JOB_ID, component)
                    // 不要求充电/联网：越少约束越容易被调度到
                    .setRequiresCharging(false)
                    .setRequiresDeviceIdle(false)
                    .setPersisted(true)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    // 带截止时间的版本：把截止时间放宽到半个周期，避免因为「必须准时」被系统拒掉
                    builder.setPeriodic(PERIOD_MS, PERIOD_MS / 2)
                } else {
                    builder.setPeriodic(PERIOD_MS)
                }

                val result = js.schedule(builder.build())
                Log.i(TAG, "keep-alive job scheduled result=$result")
            }.onFailure {
                Log.w(TAG, "keep-alive job schedule failed", it)
            }
        }

        fun cancel(context: Context) {
            val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            runCatching { js.cancel(JOB_ID) }
        }
    }
}
