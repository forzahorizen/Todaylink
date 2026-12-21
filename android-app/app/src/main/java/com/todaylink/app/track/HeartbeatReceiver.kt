package com.todaylink.app.track

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.todaylink.app.core.AppPrefs
import com.todaylink.app.core.AppSettings
import com.todaylink.app.core.ChatPresence
import com.todaylink.app.core.ChatSync
import com.todaylink.app.core.ChatStore
import com.todaylink.app.core.ScreenTimeline
import com.todaylink.app.core.RuntimeHealthRecorder
import com.todaylink.app.net.ApiClient
import com.todaylink.app.notify.ChatNotifier
import com.todaylink.app.net.preview
import com.todaylink.app.notify.DeviceNotifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * 后台保活心跳。
 *
 * 为什么不用 TrackingService 里的协程 delay 就够：
 * 手机一熄屏，vivo / 华为会把后台应用的进程冻住，协程的 delay 根本不会走，
 * 位置和心跳一起停掉，对方首页就开始显示「已断开连接」。
 * 系统闹钟会把进程唤醒一会儿（goAsync + 协程干活，几秒内结束），
 * 比任何进程内定时器都可靠。
 *
 * 保活加固：
 * - 有精确闹钟权限时用 setExactAndAllowWhileIdle，避免 Doze 把 3 分钟拖成 9~15 分钟；
 * - 唤醒期间持一把 PARTIAL_WAKE_LOCK，防止干到一半被冻住；
 * - 每次唤醒顺手采样一次屏幕状态，喂给 ScreenTimeline 校正使用时长。
 */
class HeartbeatReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext

        /*
         * 自检闹钟：只证明「系统愿意把闹钟送到这个应用」，不跑心跳。
         * 用户点「自检」后 30 秒内没有回执，就说明这台机器的 ROM 把闹钟拦了
         * （华为/荣耀的启动管理、省电策略都可能拦），需要去加白名单。
         */
        if (intent.action == ACTION_TEST) {
            val now = System.currentTimeMillis()
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(K_LAST_CHECK, now)
                .apply()
            Log.i(TAG, "self-check alarm fired @$now")
            return
        }

        // 每次真正唤醒都记一笔，设置页据此显示「最近心跳」；超过 10 分钟没动静就是链断了。
        // 本次闹钟已触发，清掉「已排期」标记，下面 scheduleNext 才能排下一棒。
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(K_LAST_TICK, System.currentTimeMillis())
            .putLong(K_NEXT_FIRE_AT, 0L)
            .apply()

        /*
         * 先把下一棒交出去，再干活。
         *
         * 原来的顺序是「干完活 → 排下一次」，看起来更自然，但有个致命后果：
         * BroadcastReceiver 的执行窗口只有几十秒，网络一差、四个请求串起来超时，
         * 系统直接掐掉进程 —— 此时 scheduleNext 还没执行，闹钟链就永久断了，
         * 之后再也没有任何东西叫醒这台手机。这正是「停摆 9 天没人发现」的形态。
         *
         * 现在改成先排下一次再干活：本次哪怕被掐断，3 分钟后照样会有人来。
         */
        runCatching { scheduleNext(app) }

        val pending = goAsync()

        // 闹钟只保证「CPU 醒了很短一会儿」，不持锁的话上传很可能干到一半被冻住
        val wakeLock = runCatching {
            val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TodayLink:heartbeat").apply {
                setReferenceCounted(false)
                acquire(WAKE_TIMEOUT_MS)
            }
        }.getOrNull()

        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                // 给整轮活设上限：宁可这一轮少传一个点，也不能因为超时把进程拖死
                withTimeout(WORK_TIMEOUT_MS) { runHeartbeat(app) }
            } catch (e: TimeoutCancellationException) {
                // 网络太差就先跳过这一轮；下一次闹钟已经在 onReceive 开头排好了
                Log.w(TAG, "heartbeat timed out after ${WORK_TIMEOUT_MS}ms, skipped this round")
            } catch (e: Exception) {
                Log.w(TAG, "heartbeat failed", e)
            } finally {
                // 下一棒已经在 onReceive 开头交出去了，这里只负责收尾
                runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
                pending.finish()
            }
        }
    }

    /** 一轮心跳要干的活；被 withTimeout 包住，超时整体取消 */
    private suspend fun runHeartbeat(app: Context) {
        ScreenTimeline.record(app)
        val settings = AppPrefs(app).current()
        val now = System.currentTimeMillis()
        /*
         * 省电去重：服务刚在 4 分钟内完成过 3 分钟心跳（presence + 上传 + 小时桶上报），
         * 说明进程没被冻结、服务通道正常。这时闹钟这一轮只做看门狗和消息/对方兜底，
         * 不再把 presence / uploadPending / reportSnapshot 重复发一遍。
         * 进程被冻结或服务被杀时 lastServiceHeartbeatAt 会过期，闹钟照旧走完整流程。
         */
        val serviceFresh = TrackingService.running &&
            now - TrackingService.lastServiceHeartbeatAt in 0..SERVICE_FRESH_MS
        if (settings.backgroundCollectionEnabled && settings.token.isNotBlank()) {
            /*
             * 看门狗：采集服务被系统杀掉之后，没有任何人会再把它拉起来。
             * 华为的「清理」是 force-stop，连闹钟一起取消；但如果这条闹钟还醒着，
             * 说明链路还在，顺手把服务补上——这是「停摆 9 天没人发现」的止血点。
             */
            if (!TrackingService.running) {
                /*
                 * Android 12 起，后台启动前台服务默认是被禁止的，
                 * 会抛 ForegroundServiceStartNotAllowedException。
                 * 豁免条件之一是「应用在电池优化白名单里」——我们引导用户开的那个开关
                 * 就是为这一刻准备的。所以这里必须把异常打出来，
                 * 否则「拉不起来」会表现成静默失败，和当初停摆 9 天一模一样。
                 */
                runCatching { TrackingService.start(app) }
                    .onSuccess { Log.w(TAG, "watchdog: tracking service was dead, restart=true") }
                    .onFailure { e ->
                        Log.e(TAG, "watchdog: restart failed (${e.javaClass.simpleName})", e)
                    }
            }
            if (!serviceFresh) {
                val presenceOk = runCatching { ApiClient(app).presence() }.isSuccess
                /*
                 * 攒批推送不及时的止血点：服务被系统杀掉 / 进程被 Doze 冻结时，
                 * TrackingService 里的 collectAppEvents() 根本不会跑，新产生的操作记录
                 * 压根没进上传队列 —— 这时候只调 uploadPending() 等于补传了个空队列，
                 * 对方要等下一次服务重启（可能十几分钟甚至更久）才看得到。
                 * 醒来先收一次口把这段时间的事件装进队列，再补传。
                 */
                runCatching { DeviceEventCollector(app).collectAppEvents() }
                val uploadOk = runCatching { Uploader(app).uploadPending() }.getOrDefault(false)
                // 后台稳定性：只有至少一条网络链路成功才算「有响应」；都失败则不更新存活点，
                // 让未响应继续按宽限期累计，下一次成功心跳会一次性补记这段间隔。
                if (presenceOk || uploadOk) {
                    RuntimeHealthRecorder.onAlive(app)
                }
                Log.i(
                    TAG,
                    "heartbeat presence=$presenceOk upload=$uploadOk @$now",
                )
            } else {
                Log.i(TAG, "heartbeat skipped (service heartbeat fresh) @$now")
            }
        } else {
            // 主动关闭后台守护 / 退出登录：停止观测，不把暂停时间算成未响应
            RuntimeHealthRecorder.onMonitoringInactive(app)
        }
        /*
         * 对方存活检查不跟着 trackingEnabled 走：
         * 看护方通常不共享自己的位置（关掉那个开关），但恰恰是它最需要收到失联提醒。
         * 只要还登录着就查——查对方存活需要 partnerId，消息增量只认 token。
         */
        if (settings.token.isNotBlank()) {
            if (settings.partnerId.isNotBlank()) {
                checkPartnerAlive(app, settings)
            }
            /*
             * 消息推送兜底。
             *
             * 主通道是采集服务里那条 WebSocket，但它有两个天生弱点：
             * 熄屏进 Doze 会被系统掐断，进程被杀更是直接没有。
             * 没有 GMS 就没有 FCM 那种「服务端唤醒」，所以只能靠这条 3 分钟闹钟
             * 主动拉一次增量，把「发了不推送」兜住。
             */
            checkNewMessages(app, settings)
            // 把本机小时桶（含当前小时的暂定数据）汇总上报；失败不打扰用户，下一次心跳重试
            // 服务刚上报过就跳过，避免同一分钟里重复 POST
            if (!serviceFresh) {
                runCatching { RuntimeHealthRecorder.reportSnapshot(app) }
            }
        }
    }

    /**
     * 对方存活轮询。
     *
     * 没有 GMS / 厂商推送通道，服务端叫不醒一个已经退出的 App；
     * 所以由本机这条 3 分钟的闹钟顺带问一次服务端，失联就地弹通知。
     * 前台时另有一条 WS 推送（device:offline），两条路互为兜底。
     */
    private suspend fun checkPartnerAlive(app: Context, settings: AppSettings) {
        if (settings.partnerId.isBlank()) return
        val res = runCatching { ApiClient(app).partnerPresence(settings.partnerId) }
            .getOrNull()
            ?.getOrNull()
            ?: return
        if (!res.ok) return
        val label = settings.partnerAlias.ifBlank { settings.partnerName.ifBlank { "对方" } }
        // 服务端 1.0.7 会直接给 online；1.0.6 没有这个字段，用 lastSeen 本地兜底，
        // 这样服务端补丁还没部署的那段时间里，失联提醒也是能用的。
        val online = res.resolvedOnline()
        val silent = res.resolvedSilentMinutes()
        runCatching {
            if (online) {
                DeviceNotifier.clearPartnerOffline(app)
            } else {
                DeviceNotifier.notifyPartnerOffline(app, label, silent)
                Log.w(TAG, "partner offline for ${silent}min -> notified")
            }
        }
    }

    /**
     * 增量拉取新消息并本地通知（WebSocket 的兜底通道）。
     *
     * 进度存在独立 SharedPreferences 里，不跟 Room 的聊天记录耦合：
     * 这里只需要知道「上次检查到哪个时间点」，与用户是否清空过记录无关。
     * 首次运行只记基线、不补发历史，避免装完就弹一屏旧消息。
     */
    private suspend fun checkNewMessages(app: Context, settings: AppSettings) {
        val lastTs = ChatSync.lastTs(app)
        val res = runCatching { ApiClient(app).messages(lastTs, 500) }.getOrNull()?.getOrNull() ?: return
        if (!res.ok || res.messages.isEmpty()) return
        // 连到未升级的服务端时 limit 会被忽略，只回最近 100 条。满 100 说明
        // 窗口可能被截断：再拉一次全量合并，否则 markSeen 一推进就把中间那批漏掉。
        val messages = if (res.messages.size >= 100) {
            runCatching { ApiClient(app).allMessages().getOrNull()?.messages }
                .getOrNull()?.takeIf { it.isNotEmpty() } ?: res.messages
        } else {
            res.messages
        }

        /*
         * 增量拉到的消息必须落本地存档，否则聊天页改成「只读本地」之后，
         * 会出现「通知提示有新消息、进聊天页却看不到」—— WS 断线时这条兜底通道
         * 是唯一的消息来源，以前它只弹通知、从不写库，全靠进页面的全量 GET 补回来。
         * ChatStore.persist 内部会按清空水位过滤，清空后旧档不会被这里灌回来。
         */
        val maxTs = messages.maxOfOrNull { it.ts } ?: lastTs
        if (lastTs <= 0L) {
            // 首次运行：只记基线、不把历史消息补弹一遍，但历史本身要进本地存档
            runCatching {
                ChatStore.persist(app, AppPrefs(app).current(), messages, uploaded = true)
            }
            ChatSync.markSeen(app, maxTs)
            return
        }

        // 先推进进度，再判断「有没有对方的消息」。
        // 窗口里只有自己发的消息时，旧写法直接 return，lastTs 永远不动，
        // 每轮心跳都会重复拉同一批并重复写库（也是清空后旧档灌回的放大器）。
        ChatSync.markSeen(app, maxTs)
        runCatching {
            ChatStore.persist(
                app, AppPrefs(app).current(),
                messages.filter { it.ts > lastTs }, uploaded = true,
            )
        }

        val incoming = messages.filter { !it.mine && it.ts > lastTs }
        if (incoming.isEmpty()) return

        val latest = incoming.last()
        if (latest.body.isNotBlank() && !ChatPresence.open) {
            val label = settings.partnerAlias.ifBlank { settings.partnerName.ifBlank { "对方" } }
            runCatching { ChatNotifier.notify(app, "$label 发来消息", latest.preview()) }
            Log.i(TAG, "polled ${incoming.size} new message(s) -> notified")
        } else if (ChatPresence.open) {
            Log.d(TAG, "polled ${incoming.size} new message(s), chat screen visible -> suppressed")
        }
    }

    companion object {
        private const val TAG = "TodayLinkBeat"
        private const val ACTION = "com.todaylink.app.action.HEARTBEAT"
        private const val ACTION_TEST = "com.todaylink.app.action.HEARTBEAT_SELFCHECK"
        private const val REQ_CODE = 1001
        private const val REQ_CODE_TEST = 1002
        private const val INTERVAL_MS = 3 * 60_000L
        /** 单轮活的硬上限：BroadcastReceiver 的执行窗口撑不住长时间网络等待 */
        private const val WORK_TIMEOUT_MS = 45_000L
        /** 只作为兜底：正常情况下 finally 里会立刻释放，这个值不该被用满 */
        private const val WAKE_TIMEOUT_MS = 60_000L
        /** 服务内心跳超过这么久没发生，才认为服务通道不可用、闹钟需要做完整心跳 */
        private const val SERVICE_FRESH_MS = 4 * 60_000L

        /** 心跳健康度落盘（独立 sp，不跟业务配置混在一起） */
        private const val PREFS = "todaylink_heartbeat_health"
        private const val K_LAST_TICK = "last_tick_at"
        private const val K_LAST_CHECK = "last_check_at"
        private const val K_CHECK_ARMED = "check_armed_at"
        /** 已排期的心跳下一次触发时刻；0 = 当前没有未触发的排期 */
        private const val K_NEXT_FIRE_AT = "next_fire_at"
        /** 超过「周期 + 这个宽限」还没触发，认为闹钟被 ROM 清掉了，允许重新补排 */
        private const val REARM_GRACE_MS = 60_000L

        private fun pendingIntent(context: Context, selfCheck: Boolean = false): PendingIntent {
            val action = if (selfCheck) ACTION_TEST else ACTION
            val intent = Intent(context, HeartbeatReceiver::class.java).setAction(action)
            return PendingIntent.getBroadcast(
                context,
                if (selfCheck) REQ_CODE_TEST else REQ_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /** 最近一次心跳被系统唤醒的时间（0 = 从未触发过） */
        fun lastTickAt(context: Context): Long =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(K_LAST_TICK, 0L)

        /** 最近一次自检闹钟被触发的时间（0 = 没测过或没触发） */
        fun lastSelfCheckAt(context: Context): Long =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(K_LAST_CHECK, 0L)

        /** 自检闹钟是哪一刻排的，用来区分「还没到点」和「到点了没来」 */
        fun selfCheckArmedAt(context: Context): Long =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(K_CHECK_ARMED, 0L)

        /**
         * 手动自检：排一条 30 秒后的闹钟，看系统会不会把它送到。
         *
         * 这不是诊断花活 —— 华为/荣耀把应用「清理」掉之后，闹钟会被一起取消，
         * 用户只会看到「对方说我不在线」，没有任何可自查的信号。有了这一条，
         * 点一下等 30 秒就知道是「闹钟被拦」还是「网络/服务的问题」。
         */
        fun scheduleSelfCheck(context: Context) {
            val now = System.currentTimeMillis()
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(K_CHECK_ARMED, now)
                .putLong(K_LAST_CHECK, 0L)
                .apply()
            arm(context, now + 30_000L, selfCheck = true)
        }

        /**
         * 排下一次心跳；进程被冻住时由系统闹钟唤醒执行。
         *
         * setAndAllowWhileIdle 在 Doze 下被系统限流成「每 9 分钟最多一次」，
         * 3 分钟的约定根本达不到，所以能拿精确闹钟权限时优先用精确的。
         */
        fun scheduleNext(context: Context) {
            val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val next = sp.getLong(K_NEXT_FIRE_AT, 0L)
            /*
             * 已排期且还没触发（也没过期）：不要用 now+3min 重排（那会把心跳不断往后推），
             * 但可以用「原来那个触发时刻」再 arm 一次。ROM 静默清掉闹钟时，
             * 服务/解锁/JobScheduler 任意一次调用都能把同一条链补回来，且不改变节奏。
             */
            if (next > now && next - now <= INTERVAL_MS + REARM_GRACE_MS) {
                arm(context, next, selfCheck = false)
                return
            }
            val triggerAt = now + INTERVAL_MS
            sp.edit().putLong(K_NEXT_FIRE_AT, triggerAt).apply()
            arm(context, triggerAt, selfCheck = false)
        }

        private fun arm(context: Context, triggerAt: Long, selfCheck: Boolean) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = pendingIntent(context, selfCheck)
            runCatching {
                val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    am.canScheduleExactAlarms()
                if (canExact) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                }
            }.onFailure {
                // 权限被收回 / 厂商改实现时不要让心跳链断掉
                runCatching {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                }
            }
        }

        fun cancel(context: Context) {
            // 取消闹钟后也要清掉排期标记，否则下次 scheduleNext 会被旧标记挡住
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(K_NEXT_FIRE_AT, 0L).apply()
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            runCatching { am.cancel(pendingIntent(context)) }
            runCatching { am.cancel(pendingIntent(context, selfCheck = true)) }
        }
    }
}
