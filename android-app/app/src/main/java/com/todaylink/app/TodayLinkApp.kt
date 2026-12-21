package com.todaylink.app

import android.app.Application
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import com.todaylink.app.core.AlbumThumbStore
import com.todaylink.app.core.AppPrefs
import com.todaylink.app.core.LocalDataMigration
import com.todaylink.app.core.RemoteImageStore
import com.todaylink.app.notify.ChatNotifier
import com.todaylink.app.track.DeviceEventCollector
import com.todaylink.app.track.HeartbeatReceiver
import com.todaylink.app.track.KeepAliveJobService
import com.todaylink.app.track.ScreenUnlockReceiver
import com.todaylink.app.ui.MapFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class TodayLinkApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // 必须最先执行：在 DataStore / Room / SharedPreferences 初始化之前，
        // 把旧版本 linkup_* 本地数据迁移到 todaylink_*（否则升级后看起来像数据被清空）
        LocalDataMigration.migrateIfNeeded(this)
        // 表情本地路径白名单：只允许读 filesDir/stickers/
        RemoteImageStore.init(this)
        // 相册缩略图的独立磁盘缓存（cacheDir/album_thumbs，不写系统相册）
        AlbumThumbStore.init(this)
        // 地图合规初始化（仅完整地图包含 AMap SDK；无 Key 构建为空实现）
        MapFeature.initPrivacy(this)
        // 消息通知渠道提前建好，免得收到第一条消息时才创建导致通知样式丢失
        ChatNotifier.ensureChannel(this)

        /*
         * 解锁复活点：ACTION_USER_PRESENT 不在隐式广播白名单里，只能动态注册。
         * 进程活着的时候，每次解锁都顺手把心跳闹钟补一遍、服务缺了就补上——
         * 这条路径不耗电（只在用户主动解锁时触发），却能兜住「闹钟被 ROM 悄悄清掉」。
         */
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_USER_PRESENT)
                // 没设锁屏的机器不会发 USER_PRESENT，亮屏这条兜住
                addAction(Intent.ACTION_SCREEN_ON)
                // 充电/断电也是低频用户事件；顺手补一次闹钟和服务，
                // 给 ROM 清闹钟/冻结进程后再加一个复活点。
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            }
            ContextCompat.registerReceiver(
                this,
                ScreenUnlockReceiver(),
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }

        val prefs = AppPrefs(this)
        // 轻量化：应用启动只初始化设备标识，不主动拉起定位服务
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            prefs.ensureDeviceId()
            prefs.ensureDeviceName("${Build.MANUFACTURER} ${Build.MODEL}")
            prefs.migrateTokenEncryption()
            // 开机记录：不依赖开机广播，进程一起来就补（系统时钟倒推）
            runCatching { DeviceEventCollector(this@TodayLinkApp).recordBootIfNeeded() }
            /*
             * 只要还登录着，就把 3 分钟心跳排上。
             * 这条闹钟原本只由 TrackingService 排，可看护方一般不共享自己的位置、
             * 服务不会启动，于是「对方失联」这条提醒就永远等不到人来查。
             */
            runCatching {
                if (prefs.current().token.isNotBlank()) {
                    HeartbeatReceiver.scheduleNext(this@TodayLinkApp)
                    // 第二发动机：跨重启存活的周期任务，闹钟被清掉时靠它接上
                    KeepAliveJobService.schedule(this@TodayLinkApp)
                }
            }
        }
    }

    companion object {
        /** 界面是否在前台：位置上传按它自适应节流（前台 10s，后台 60s） */
        @Volatile var appInForeground: Boolean = false
            private set

        /**
         * 前台状态流（省电）：界面层的轮询协程在后台直接挂起，等回前台再继续，
         * 不再每 20 秒空转醒来读库 / 拉接口 —— 后台保活与消息兜底由
         * TrackingService + 3 分钟心跳闹钟负责。
         */
        private val _foreground = kotlinx.coroutines.flow.MutableStateFlow(false)
        val foreground: kotlinx.coroutines.flow.StateFlow<Boolean> = _foreground

        fun setAppForeground(value: Boolean) {
            appInForeground = value
            _foreground.value = value
        }
    }
}
