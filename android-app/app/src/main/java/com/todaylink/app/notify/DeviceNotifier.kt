package com.todaylink.app.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.todaylink.app.MainActivity
import com.todaylink.app.R

/**
 * 「另一台手机申请共享账号」的通知。
 *
 * 场景：人在外面，另一台手机（比如家人拿着的旧手机）用同一账号登录，
 * 输对密码后需要原手机同意。App 在后台时靠采集服务里那条 WebSocket 收到推送，
 * 点通知回到 App 会直接弹出审批窗。
 */
object DeviceNotifier {

    private const val CHANNEL_ID = "todaylink_device"
    private const val NOTIFY_ID = 3201

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "设备共享申请",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "另一台手机申请使用你的账号时提醒"
                enableVibration(true)
                setShowBadge(true)
            },
        )
    }

    fun notifyRequest(context: Context, deviceName: String) {        ensureChannel(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(ChatNotifier.EXTRA_ROUTE, "settings")
        }
        val pending = PendingIntent.getActivity(
            context,
            1,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val body = "「${deviceName.ifBlank { "另一台手机" }}」用你的账号登录，等待你同意共享。"
        val notification: Notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(NotifyIcon.BRAND)
            .setLargeIcon(NotifyIcon.large(context))
            .setContentTitle("设备共享申请")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.notify(NOTIFY_ID, notification) }
    }

    /* ---------------- 对方失联 / 恢复 ---------------- */

    private const val ALIVE_CHANNEL_ID = "todaylink_alive"
    private const val ALIVE_NOTIFY_ID = 3202

    fun ensureAliveChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(ALIVE_CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                ALIVE_CHANNEL_ID,
                "守护中断提醒",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "对方手机长时间没有上报位置时提醒你"
                enableVibration(true)
                setShowBadge(true)
            },
        )
    }

    /**
     * 对方手机失联提醒。
     *
     * 用固定 NOTIFY_ID + setOnlyAlertOnce：心跳每 3 分钟跑一次，
     * 每次都 notify 只会原地刷新同一条通知，不会攒出一屏，也不会反复响铃。
     */
    fun notifyPartnerOffline(context: Context, label: String, silentMinutes: Int) {
        ensureAliveChannel(context)
        val who = label.ifBlank { "对方" }
        // 中文里人名和「已」之间要留空格，否则拼出来是「njm已 14 分钟」，读起来像错字
        val howLong = when {
            silentMinutes < 0 -> " 从未上报过位置"
            silentMinutes >= 60 ->
                " 已 ${silentMinutes / 60} 小时 ${silentMinutes % 60} 分钟没有上报位置"
            else -> " 已 $silentMinutes 分钟没有上报位置"
        }
        val body = "$who$howLong，可能已关机、断网或被系统清理。点开看看。"
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context,
            2,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = NotificationCompat.Builder(context, ALIVE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(NotifyIcon.BRAND)
            .setLargeIcon(NotifyIcon.large(context))
            .setContentTitle("守护中断")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            // 不绕过勿扰：是否打扰由用户决定，应用只保证「该弹的时候弹得出来」
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pending)
            .build()
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.notify(ALIVE_NOTIFY_ID, notification) }
    }

    /** 对方恢复上报：把那条「守护中断」收掉，别让它一直挂着 */
    fun clearPartnerOffline(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.cancel(ALIVE_NOTIFY_ID) }
    }
}
