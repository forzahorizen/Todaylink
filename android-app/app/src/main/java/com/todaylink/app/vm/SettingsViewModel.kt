package com.todaylink.app.vm

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.todaylink.app.core.AppPrefs
import com.todaylink.app.core.AppSettings
import com.todaylink.app.core.ChatStore
import com.todaylink.app.core.RuntimeHealthRecorder
import com.todaylink.app.core.UpdateChecker
import com.todaylink.app.data.AppDatabase
import com.todaylink.app.data.LocationRepository
import com.todaylink.app.net.ApiClient
import com.todaylink.app.track.TrackingService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SettingsUiState(
    val busy: Boolean = false,
    val message: String? = null,
    val error: Boolean = false,
    /** 服务端 /api/health 返回的版本；null = 还没查到或不可达 */
    val serverVersion: String? = null,
    /** 服务端协议版本；0 = 老服务端没有这个字段 */
    val serverProto: Int = 0,
    val serverReachable: Boolean? = null,
    /** 应用内更新状态（分发地址由服务端下发，安装包里不含任何域名） */
    val update: UpdateState = UpdateState(),
)

/**
 * 更新流程状态。
 *
 * 分成 checking / available / downloading / ready 四段，而不是一个布尔：
 * 界面上这四种状态给的提示完全不同（「检查中」不能点、「有新版本」给按钮、
 * 「下载中」给进度、「已下载」给安装），混成一个开关就得靠猜。
 */
data class UpdateState(
    val checking: Boolean = false,
    val info: UpdateChecker.UpdateInfo? = null,
    val downloading: Boolean = false,
    val progress: Int = 0,
    /** 已下载好的安装包；非 null 表示可以装 */
    val ready: java.io.File? = null,
    /** 用户主动检查查出新版 → 自动弹一次窗；静默检查不弹 */
    val prompt: Boolean = false,
    val hint: String? = null,
    val failed: Boolean = false,
) {
    val idle: Boolean get() = !checking && !downloading && info == null && hint == null
}

class SettingsViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = AppPrefs(app)
    private val repo = LocationRepository(AppDatabase.get(app))
    private val api = ApiClient(app)

    val settings: StateFlow<AppSettings> = prefs.settings.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        AppSettings(),
    )

    val state = MutableStateFlow(SettingsUiState())

    init {
        refreshServerVersion()
    }

    /** 拉服务端版本，和客户端版本对比，判断两侧是否同版本 */
    fun refreshServerVersion() {
        viewModelScope.launch {
            api.health()
                .onSuccess { health ->
                    state.update {
                        it.copy(
                            serverVersion = health.version.ifBlank { "未知" },
                            serverProto = health.proto,
                            serverReachable = health.ok,
                        )
                    }
                }
                .onFailure {
                    state.update { it.copy(serverVersion = null, serverReachable = false) }
                }
        }
    }

    fun setLocationMode(mode: String) {
        viewModelScope.launch {
            prefs.setLocationMode(mode)
            val context = getApplication<Application>()
            if (prefs.current().trackingEnabled) {
                // 重启服务让新档位生效
                TrackingService.stop(context)
                runCatching { TrackingService.start(context) }
            }
            state.update { it.copy(message = "定位档位已更新", error = false) }
        }
    }

    fun setRetentionDays(days: Int) {
        viewModelScope.launch {
            prefs.setRetentionDays(days)
            repo.cleanup(days)
            state.update { it.copy(message = "留存天数已更新", error = false) }
        }
    }

    /**
     * 聊天记录是否允许留存服务器。
     * 服务端落库 + 本机开关一起改：关闭后新消息只走实时转发，服务端不留。
     * （1.0.6 从「我的 → 数据与隐私」搬到设置 → 数据卡片）
     */
    /**
     * 精准寻找对方：改完要重启服务，tracker 才会按新挡位（5 秒 / 3 米）重开。
     * 和 setLocationMode 走同一条路，避免出现「开关打开了但采样还是 30 秒」。
     */
    fun setSeekPrecision(enabled: Boolean) {
        viewModelScope.launch {
            prefs.setSeekPrecision(enabled)
            val context = getApplication<Application>()
            if (prefs.current().trackingEnabled) {
                TrackingService.stop(context)
                runCatching { TrackingService.start(context) }
            }
            state.update {
                it.copy(
                    message = if (enabled) "精准寻找已开启，3 分钟未移动会自动关闭" else "已退出精准寻找",
                    error = false,
                )
            }
        }
    }

    /** 聊天自动同步是纯本地开关，不经过服务端 */
    fun setChatAutoSync(enabled: Boolean) {
        viewModelScope.launch { prefs.setChatAutoSync(enabled) }
    }

    fun setChatRetention(enabled: Boolean) {
        viewModelScope.launch {
            api.setChatRetention(enabled)
                .onSuccess {
                    prefs.setChatRetention(enabled)
                    state.update {
                        it.copy(
                            message = if (enabled) "聊天记录会留存服务器" else "新消息只实时转发，不再存服务端",
                            error = false,
                        )
                    }
                }
                .onFailure { e ->
                    state.update { it.copy(message = e.message ?: "设置失败", error = true) }
                }
        }
    }

    fun clearLocalData() {
        viewModelScope.launch {
            state.update { it.copy(busy = true) }
            // 先设水位（同时推进心跳补拉进度）再清表：
            // 在途的后台增量 / 下一轮心跳都会先被 ChatStore.persist 的水位过滤掉，
            // 否则刚清掉的记录几分钟内又被灌回来。
            ChatStore.markCleared(getApplication<Application>(), ChatStore.pairId(settings.value))
            repo.clearAll()
            state.update { it.copy(busy = false, message = "本机数据已清空", error = false) }
        }
    }

    fun logout() {
        viewModelScope.launch {
            val context = getApplication<Application>()
            prefs.clearAuth()
            RuntimeHealthRecorder.onMonitoringInactive(context)
            TrackingService.stop(context)
            state.update { it.copy(message = "已退出登录", error = false) }
        }
    }

    fun clearMessage() = state.update { it.copy(message = null) }

    // ---------------- 应用内更新 ----------------

    /**
     * 检查更新。
     *
     * @param silent true = 进设置页自动查一次，失败不报错只留一行灰字；
     *               false = 用户主动点「检查更新」，任何结果都要有反馈。
     */
    fun checkUpdate(silent: Boolean = false) {
        if (state.value.update.checking || state.value.update.downloading) return
        viewModelScope.launch {
            state.update {
                it.copy(update = it.update.copy(checking = true, info = null, hint = null, failed = false, ready = null, prompt = false))
            }
            when (val r = UpdateChecker.check(getApplication())) {
                is UpdateChecker.CheckResult.Available -> {
                    // 之前下过同一个包（用户切走导致状态丢了）就认回来，别让用户再等一遍
                    val cached = UpdateChecker.cachedApk(getApplication(), r.info)
                    state.update {
                        it.copy(
                            update = it.update.copy(
                                checking = false,
                                info = r.info,
                                ready = cached,
                                // 只有用户主动点的那次才自动弹窗；进页面静默检查不打扰
                                prompt = !silent,
                            )
                        )
                    }
                }

                is UpdateChecker.CheckResult.UpToDate ->
                    state.update {
                        it.copy(
                            update = it.update.copy(
                                checking = false,
                                info = null,
                                ready = null,
                                hint = if (silent) null else "已是最新版本 · ${r.latestName}",
                                failed = false,
                            )
                        )
                    }

                is UpdateChecker.CheckResult.Failed ->
                    state.update {
                        it.copy(
                            update = it.update.copy(
                                checking = false,
                                hint = if (silent) null else r.message,
                                failed = !silent,
                            )
                        )
                    }
            }
        }
    }

    /** 用户点了「稍后」：收起弹窗；已下载的文件保留，行里还能接着装 */
    fun dismissUpdate() = state.update {
        it.copy(update = it.update.copy(info = null, prompt = false))
    }

    /** 弹窗已经弹出来了，清掉自动弹窗标记，避免返回设置页又弹一次 */
    fun consumeUpdatePrompt() = state.update {
        it.copy(update = it.update.copy(prompt = false))
    }

    fun startDownload() {
        val info = state.value.update.info ?: return
        if (state.value.update.downloading) return
        viewModelScope.launch {
            state.update {
                it.copy(update = it.update.copy(downloading = true, progress = 0, failed = false))
            }
            runCatching {
                UpdateChecker.download(getApplication(), info) { p, _, _ ->
                    state.update { it.copy(update = it.update.copy(progress = p)) }
                }
            }.onSuccess { file ->
                state.update {
                    it.copy(update = it.update.copy(downloading = false, progress = 100, ready = file))
                }
            }.onFailure { e ->
                state.update {
                    it.copy(
                        update = it.update.copy(
                            downloading = false,
                            hint = e.message ?: "下载失败",
                            failed = true,
                        )
                    )
                }
            }
        }
    }

    fun installDownloaded(): String? {
        val file = state.value.update.ready ?: return "安装包不存在，请重新下载"
        val context = getApplication<Application>()
        if (!UpdateChecker.canInstall(context)) {
            // 没授权时直接跳系统页，别只弹一句「请先授权」让用户自己找
            return if (UpdateChecker.openInstallPermission(context)) {
                "已打开「安装未知应用」授权页，允许后回来再点安装"
            } else {
                "系统未开放安装权限，请到设置里允许安装未知应用"
            }
        }
        return if (UpdateChecker.install(context, file)) null else "调不起系统安装器"
    }

    fun clearUpdateHint() = state.update { it.copy(update = it.update.copy(hint = null, failed = false)) }
}
