package com.todaylink.app.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import com.todaylink.app.MainActivity
import com.todaylink.app.R

/**
 * 对方发消息时的前台推送。
 *
 * 为什么不用 FCM：项目本来就不接 Google 服务（国内机基本没有 GMS），
 * 而且 App 常驻前台服务时 WebSocket 一直是活的，服务里直接发通知最省事。
 */
object ChatNotifier {

    /** 频道 ID：权限页要拿它跳转到频道设置，不能是 private */
    const val CHANNEL_ID = "todaylink_chat"
    private const val NOTIFY_ID = 3101

    /** 通知点一下要去的页面，由 MainActivity 交给导航 */
    const val EXTRA_ROUTE = "todaylink.route"

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "新消息",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "对方给你发消息时提醒"
                enableVibration(true)
                setShowBadge(true)
            },
        )
    }

    fun notify(context: Context, title: String, body: String) {
        ensureChannel(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_ROUTE, "chat")
        }
        val pending = PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        /*
         * 攒最近几条消息，用 MessagingStyle 叠成一段对话。
         * 之前所有消息共用一个 NOTIFY_ID 且只放一条正文，连发三条时通知栏只剩最后一条，
         * 前两条被静默覆盖 —— 用户以为「只收到一条」，实际是通知把消息吃了。
         */
        val me = Person.Builder().setName("我").build()
        val partner = Person.Builder().setName(title.substringBefore(" 发来消息")).build()
        synchronized(recent) {
            recent.addLast(Triple(partner, body, System.currentTimeMillis()))
            while (recent.size > MAX_KEEP) recent.removeFirst()
            val style = NotificationCompat.MessagingStyle(me)
            for ((sender, text, ts) in recent) {
                style.addMessage(text, ts, sender)
            }
            val unread = recent.size
            val notification: Notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setColor(NotifyIcon.BRAND)
                /*
                 * 不挂 largeIcon：MessagingStyle 展开后消息气泡本身带头像位，
                 * 再塞一张大图进去，部分 ROM（vivo / 华为）会把图标压到正文上，
                 * 看起来就是「消息提示和图标挤在一起」。
                 */
                .setContentTitle(if (unread > 1) "$title（$unread 条）" else title)
                .setContentText(body)
                .setStyle(style)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setContentIntent(pending)
                .build()
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            runCatching { nm?.notify(NOTIFY_ID, notification) }
        }
    }

    /** 进聊天页时把旧通知收掉，避免通知栏一直挂着 */
    fun clear(context: Context) {
        synchronized(recent) { recent.clear() }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.cancel(NOTIFY_ID) }
    }

    /** 通知栏里保留的最近消息条数 */
    private const val MAX_KEEP = 6

    /** 进程内缓存，进程被杀就没了——退化成只显示最新一条，不影响可用性 */
    private val recent = ArrayDeque<Triple<Person, String, Long>>()
}
