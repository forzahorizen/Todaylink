// SPDX-License-Identifier: AGPL-3.0-only
package com.todaylink.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.core.view.WindowCompat
import androidx.health.connect.client.HealthConnectClient
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.todaylink.app.track.HealthConnectBackfill
import com.todaylink.app.ui.AppNav
import com.todaylink.app.ui.theme.TodayLinkTheme
import com.todaylink.app.vm.AlbumViewModel
import com.todaylink.app.vm.AuthViewModel
import com.todaylink.app.vm.HistoryViewModel
import com.todaylink.app.vm.MainViewModel
import com.todaylink.app.vm.ReportViewModel
import com.todaylink.app.vm.RuntimeHealthViewModel
import com.todaylink.app.vm.SettingsViewModel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val authVm: AuthViewModel by viewModels()
    private val mainVm: MainViewModel by viewModels()
    private val historyVm: HistoryViewModel by viewModels()
    private val reportVm: ReportViewModel by viewModels()
    private val settingsVm: SettingsViewModel by viewModels()
    private val albumVm: AlbumViewModel by viewModels()
    private val runtimeHealthVm: RuntimeHealthViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // 手势条对比度强制描边会盖一层灰 scrim，关掉才能让玻璃背景真正透到最底边
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
        }
        // 从通知点进来的：直接跳到对应 tab
        intent?.getStringExtra(NavRequests.EXTRA_ROUTE)?.let { NavRequests.request(it) }

        /*
         * 授权入口：直接打开系统健康设置页。
         *
         * 三条路都试过的结论（vivo / Android16）：
         *   1. RequestMultiplePermissions 弹窗 —— health 权限不是普通运行时权限，
         *      系统直接返回空结果，连弹窗都不显示（点了没反应）；
         *   2. MANAGE_HEALTH_PERMISSIONS 直达本应用权限页 —— 落地组件
         *      PermissionControllerEntryPoint 要求 GRANT_RUNTIME_PERMISSIONS（系统签名权限），
         *      普通 App startActivity 直接 Permission Denial；
         *   3. HEALTH_HOME_SETTINGS 落到 TrampolineActivity —— 这个是给第三方留的入口，
         *      能进 Health Connect 主页，用户在那里开「步数」后返回，onResume 会自动回灌。
         */
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                mainVm.requestHealthPermission.collect {
                    openHealthSettingsPage()
                }
            }
        }

        applyTaskDescription()

        setContent {
            TodayLinkTheme {
                AppNav(
                    authVm = authVm,
                    mainVm = mainVm,
                    historyVm = historyVm,
                    reportVm = reportVm,
                    settingsVm = settingsVm,
                    albumVm = albumVm,
                    runtimeHealthVm = runtimeHealthVm,
                )
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        // singleTop：App 活着时再点通知走这里
        intent.getStringExtra(NavRequests.EXTRA_ROUTE)?.let { NavRequests.request(it) }
    }

    /**
     * 最近任务卡片上的图标和标题。
     *
     * 不指定时由系统从 applicationInfo 取图标，拿到的是 AdaptiveIconDrawable；
     * 部分 ROM（vivo / 华为）在任务卡片里渲染不出来，显示成纯色块或系统默认图，
     * 看起来就和桌面图标不是一个东西。这里显式给一张位图，形状与桌面一致。
     */
    private fun applyTaskDescription() {
        val bitmap = com.todaylink.app.notify.NotifyIcon.large(this) ?: return
        val label = applicationInfo.loadLabel(packageManager)?.toString().orEmpty()
        runCatching {
            // 用 (label, Bitmap, colorPrimary) 三参构造：Builder.setIcon 只收资源 ID，
            // 传进去仍会被当成 adaptive icon 解析，等于没修。
            @Suppress("DEPRECATION")
            setTaskDescription(android.app.ActivityManager.TaskDescription(label, bitmap, 0))
        }
    }

    override fun onStart() {
        super.onStart()
        TodayLinkApp.appInForeground = true
        // 自己用这个 App 的时长：首页圆环的数据源
        com.todaylink.app.core.SelfUsageRecorder.onForeground()
    }

    override fun onResume() {
        super.onResume()
        // 从系统设置页授权回来后重查运行时权限：以前只在 ViewModel init 查一次，
        // 授权完回首页红色「缺少定位权限」告警会常驻到杀进程（E-A14）
        mainVm.refreshPermissions()
        /*
         * 每次回到前台都重建一次保活链。
         *
         * 华为/荣耀的「清理」是 force-stop，会把 AlarmManager 里的闹钟和
         * JobScheduler 里的持久任务一起取消 —— 之后没有任何东西会叫醒这个进程，
         * 唯一能自愈的时机就是用户自己打开 App。这里不重建，链条就一直是断的，
         * 表现为「装好了、也看到了，过一会儿对方就说我不在线」。
         */
        lifecycleScope.launch {
            runCatching {
                val prefs = com.todaylink.app.core.AppPrefs(this@MainActivity)
                if (prefs.current().token.isNotBlank()) {
                    com.todaylink.app.track.HeartbeatReceiver.scheduleNext(this@MainActivity)
                    com.todaylink.app.track.KeepAliveJobService.schedule(this@MainActivity)
                }
            }
        }
        /*
         * 从 Health Connect 授权页回来时重新检查授权并回灌。
         * 这里单独走 onReturnFromHealthSettings()，不依赖 refresh()：
         * refresh 有 loading 防抖，上一次请求没结束时会直接 return，
         * 刚授权完的这一次就被吞掉，表现就是「授权了还是没补上」。
         */
        if (HealthConnectBackfill.isAvailable(this)) {
            mainVm.onReturnFromHealthSettings()
            mainVm.refresh()
        }
    }

    override fun onStop() {
        TodayLinkApp.appInForeground = false
        com.todaylink.app.core.SelfUsageRecorder.onBackground(this)
        super.onStop()
    }

    /**
     * 打开系统健康设置。按可用性依次尝试，失败留日志（真机上曾因为权限拒绝静默失败，
     * 用户看到的就是「点了没反应」）。
     */
    private fun openHealthSettingsPage() {
        val candidates = listOf(
            Intent("android.health.connect.action.HEALTH_HOME_SETTINGS"),
            Intent("android.health.connect.action.MANAGE_HEALTH_PERMISSIONS")
                .putExtra(Intent.EXTRA_PACKAGE_NAME, packageName),
            Intent(
                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:$packageName"),
            ),
        )
        for (intent in candidates) {
            var err: String? = null
            val ok = runCatching { startActivity(intent) }
                .onFailure { err = "${it.javaClass.simpleName}: ${it.message}" }
                .isSuccess
            android.util.Log.i("TodayLinkHC", "open ${intent.action} ok=$ok err=$err")
            if (ok) return
        }
    }
}
