package com.todaylink.app.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * 跳转到各厂商 ROM 的「自启动 / 后台管理」设置页。
 *
 * 国产 ROM 的自启动白名单没有公开 API，只能通过各厂商设置应用的页面组件名逐个尝试，
 * 由用户手动开启；组件名随 ROM 版本变化，跳转失败时回落到应用详情页。
 */
object AutoStartHelper {

    private enum class Vendor { HUAWEI, XIAOMI, VIVO, OPPO, ONEPLUS, MEIZU, OTHER }

    private val vendor: Vendor
        get() = when (Build.MANUFACTURER.orEmpty().lowercase()) {
            "huawei", "honor" -> Vendor.HUAWEI
            "xiaomi", "redmi" -> Vendor.XIAOMI
            "vivo", "iqoo" -> Vendor.VIVO
            "oppo", "realme" -> Vendor.OPPO
            "oneplus" -> Vendor.ONEPLUS
            "meizu" -> Vendor.MEIZU
            else -> Vendor.OTHER
        }

    /** 当前品牌在设置里的叫法，用于界面文案 */
    val brandLabel: String
        get() = when (vendor) {
            Vendor.HUAWEI -> "华为/荣耀"
            Vendor.XIAOMI -> "小米/红米"
            Vendor.VIVO -> "vivo/iQOO"
            Vendor.OPPO -> "OPPO/realme"
            Vendor.ONEPLUS -> "一加"
            Vendor.MEIZU -> "魅族"
            Vendor.OTHER -> Build.MANUFACTURER.ifBlank { "系统" }
        }

    /** 当前品牌设置路径提示 */
    val hint: String
        get() = when (vendor) {
            Vendor.HUAWEI -> "应用启动管理 → TodayLink → 改为「手动管理」，并打开自启动、关联启动、后台活动"
            Vendor.XIAOMI -> "自启动管理 → 允许 TodayLink 自启动，并把省电策略改为「无限制」"
            Vendor.VIVO -> "设置 → 应用与权限 → 权限管理 → 自启动 → 打开 TodayLink（还要在 设置 → 电池 → 后台耗电管理 选「允许后台高耗电」）"
            Vendor.OPPO -> "手机管家 → 权限隐私 → 自启动管理 → 允许 TodayLink"
            Vendor.ONEPLUS -> "手机管家 → 启动管理 → 允许 TodayLink 自启动"
            Vendor.MEIZU -> "手机管家 → 权限管理 → 后台管理 → 允许 TodayLink 后台运行"
            Vendor.OTHER -> "设置 → 应用 → TodayLink → 电池 → 允许后台活动"
        }

    /**
     * 精确引导步骤（打开对应页面后照着点即可），按品牌给出。
     * 与 [open] 打开的页面一一对应，避免用户进了设置页还要自己翻。
     */
    val steps: List<String>
        get() = when (vendor) {
            Vendor.HUAWEI -> listOf(
                "在「应用启动管理」列表里找到 TodayLink",
                "关闭「自动管理」，在弹出的窗口里改为「手动管理」",
                "把「自启动」「关联启动」「后台活动」三项全部打开",
                "返回本页，状态会自动刷新",
            )
            Vendor.XIAOMI -> listOf(
                "在「自启动管理」列表里找到 TodayLink 并打开开关",
                "回到应用详情，把省电策略改为「无限制」",
                "返回本页，状态会自动刷新",
            )
            Vendor.VIVO -> listOf(
                "在打开的「自启动」列表里找到 TodayLink，打开右侧开关",
                "再回到本页点「后台高耗电（防冻结）」那一行，选「允许后台高耗电」",
                "建议在多任务卡片里下拉锁定 TodayLink，避免被一键清理",
                "返回本页，状态会自动刷新",
            )
            Vendor.OPPO -> listOf(
                "在「自启动管理」列表里找到 TodayLink 并打开开关",
                "返回本页，状态会自动刷新",
            )
            Vendor.ONEPLUS -> listOf(
                "在「启动管理」列表里找到 TodayLink 并打开开关",
                "返回本页，状态会自动刷新",
            )
            Vendor.MEIZU -> listOf(
                "在「后台管理」列表里找到 TodayLink，允许后台运行",
                "返回本页，状态会自动刷新",
            )
            Vendor.OTHER -> listOf(
                "在应用详情里点「电池」",
                "选择「无限制」或「允许后台活动」",
                "返回本页，状态会自动刷新",
            )
        }

    /**
     * 打开自启动设置。
     * @return true 表示已跳转到厂商设置页；false 表示回落到应用详情页
     */
    fun open(context: Context): Boolean {
        for ((pkg, cls) in settingsPages()) {
            val intent = Intent().apply {
                component = ComponentName(pkg, cls)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            // 直接启动组件，不依赖 resolveActivity（Android 11+ 包可见性会误报不存在）
            if (runCatching { context.startActivity(intent) }.isSuccess) return true
        }
        openAppDetails(context)
        return false
    }

    private fun settingsPages(): List<Pair<String, String>> = when (vendor) {
        Vendor.HUAWEI -> listOf(
            "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            "com.huawei.systemmanager" to "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity",
            "com.huawei.systemmanager" to "com.huawei.systemmanager.optimize.process.ProtectActivity",
            "com.hihonor.systemmanager" to "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        )
        Vendor.XIAOMI -> listOf(
            "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",
        )
        Vendor.VIVO -> listOf(
            "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            "com.iqoo.secure" to "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
            "com.iqoo.secure" to "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
        )
        Vendor.OPPO -> listOf(
            "com.coloros.oppoguardelf" to "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity",
            "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
        )
        Vendor.ONEPLUS -> listOf(
            "com.oneplus.security" to "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity",
        )
        Vendor.MEIZU -> listOf(
            "com.meizu.safe" to "com.meizu.safe.permission.SmartBGActivity",
        )
        Vendor.OTHER -> emptyList()
    }

    private fun openAppDetails(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }
}
