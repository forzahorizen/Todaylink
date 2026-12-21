package com.todaylink.app.core

import android.app.AlarmManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/** vivo / OriginOS 后台保活入口适配 */
object VivoHelper {

    /** 是否 vivo / iQOO 系（OriginOS / Funtouch OS） */
    val isVivoBrand: Boolean
        get() = Build.MANUFACTURER.orEmpty().lowercase() in setOf("vivo", "iqoo")

    fun isIgnoringBatteryOptimizations(context: Context): Boolean = try {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.isIgnoringBatteryOptimizations(context.packageName)
    } catch (_: Exception) {
        false
    }

    fun requestIgnoreBattery(context: Context): Boolean = try {
        context.startActivity(
            Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    } catch (_: Exception) {
        openAppDetails(context)
        false
    }

    /**
     * 打开「使用情况访问」列表页。
     * @return true 表示已打开系统列表页
     */
    fun openUsageAccess(context: Context): Boolean = runCatching {
        context.startActivity(
            Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.isSuccess

    fun openNotificationSettings(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    fun openLocationSettings(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    /**
     * 是否拿到「精确闹钟」权限（Android 12+）。
     *
     * 没有它，3 分钟心跳只能退化成 setAndAllowWhileIdle，
     * 在 Doze 里会被限流到 9~15 分钟一次——失联判定和消息兜底都会变慢。
     */
    fun hasExactAlarm(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
    }

    /** 打开「闹钟和提醒」授权页（精确闹钟） */
    fun openExactAlarmSettings(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                    .setData(Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { openAppDetails(context) }
    }

    /**
     * 系统当前是否处于勿扰（含「仅允许优先打扰」）。
     *
     * 只用来「告诉用户」，不用来绕过——是否打扰是用户的选择，应用不申请
     * ACCESS_NOTIFICATION_POLICY，也不调 setBypassDnd。
     * 读 zen_mode 而不是 getCurrentInterruptionFilter()：后者要勿扰权限，
     * 没权限时恰恰是最需要判断的时候，会抛 SecurityException。
     * zen_mode：0=关闭，1=仅优先，2=完全静音，3=仅闹钟。
     */
    fun isDndOn(context: Context): Boolean = runCatching {
        Settings.Global.getInt(context.contentResolver, "zen_mode", 0) != 0
    }.getOrDefault(false)

    /**
     * 直达某个通知频道的设置页。
     *
     * 勿扰开着的时候，通知只能静默进通知栏；想让它拉横幅得由用户自己在
     * 这个页面里打开「悬浮通知 / 允许打扰」，而不是应用替他决定。
     */
    fun openChannelSettings(context: Context, channelId: String) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, channelId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { openNotificationSettings(context) }
    }

    fun openAutoStart(context: Context): Boolean {
        val candidates = listOf(
            ComponentName(
                "com.vivo.permissionmanager",
                "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            ),
            ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
            ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
            ComponentName(
                "com.vivo.abe",
                "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity",
            ),
        )
        for (component in candidates) {
            val intent = Intent().setComponent(component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (context.packageManager.resolveActivity(intent, 0) != null) {
                if (runCatching { context.startActivity(intent) }.isSuccess) return true
            }
        }
        openAppDetails(context)
        return false
    }

    fun openAppDetails(context: Context): Boolean = runCatching {
        context.startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.isSuccess

    /**
     * 直达 vivo / iQOO 的「后台耗电管理（后台高耗电）」页面。
     *
     * 这是 OriginOS 上真正决定会不会被 fast_freezer 冻结的开关：即使已经
     * 忽略电池优化、进了 Doze 白名单、开着定位前台服务，vivo 仍会把
     * allowFreeze 置 true 并在退到后台十几秒后冻结整个进程。
     * 组件名随 OriginOS 版本变化，逐个尝试，最后回落到电池页 / 应用详情。
     *
     * @return true 表示已打开厂商的精确页面（或电池页）；false 表示回落到了应用详情
     */
    fun openBackgroundHighPower(context: Context): Boolean {
        val candidates = listOf(
            // OriginOS 5/6/7 实测：后台高耗电列表页
            ComponentName("com.iqoo.powersaving", "com.iqoo.powersaving.BackgroundHighUsageActivity"),
            // 旧版：超额耗电管理
            ComponentName("com.iqoo.powersaving", "com.iqoo.powersaving.activity.ExcessivePowerManagerActivity"),
            ComponentName("com.vivo.abe", "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity"),
            // 再退一步：电池设置主页（后台耗电管理就在这一页里）
            ComponentName("com.iqoo.powersaving", "com.iqoo.powersaving.PowerManagerSettingsActivity"),
        )
        for (component in candidates) {
            val intent = Intent().setComponent(component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // 直接启动组件，不依赖 resolveActivity（Android 11+ 包可见性会误报不存在）
            if (runCatching { context.startActivity(intent) }.isSuccess) return true
        }
        openAppDetails(context)
        return false
    }
}
