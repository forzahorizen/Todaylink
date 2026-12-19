package com.todaylink.app.vm

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.todaylink.app.core.RuntimeHealthRecorder
import com.todaylink.app.core.AppPrefs
import com.todaylink.app.core.TimeUtils
import com.todaylink.app.net.ApiClient
import com.todaylink.app.net.RuntimeHealthDataDto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.TimeZone

data class RuntimeHealthUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val data: RuntimeHealthDataDto? = null,
    val error: String? = null,
    /** 当前展示的是上次成功缓存的数据（网络不可用时兜底） */
    val fromCache: Boolean = false,
)

/**
 * 手机端「后台运行排查」精简页的数据：
 * 先把本机聚合快照补报一次（让刚打开页面的「我」是最新的），再读服务端汇总的「我 / 对方」。
 * 无网络时回退到上次缓存，不把 0 或空数据伪装成稳定。
 */
class RuntimeHealthViewModel(app: Application) : AndroidViewModel(app) {
    private val api = ApiClient(app)
    private val appPrefs = AppPrefs(app)
    private val prefs = app.getSharedPreferences("todaylink_runtime_health_cache", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _state = MutableStateFlow(RuntimeHealthUiState())
    val state: StateFlow<RuntimeHealthUiState> = _state

    fun load() {
        if (_state.value.refreshing) return
        viewModelScope.launch {
            val hadData = _state.value.data != null
            _state.update { it.copy(loading = !hadData, refreshing = true, error = null) }
            val context = getApplication<Application>()
            val currentSettings = appPrefs.current()
            val userId = currentSettings.userId
            // 打开页面本身证明本机正在运行：若后台守护开启，先把上次心跳到现在的间隔入账，
            // 再上报，避免刚打开页面时「我」还停留在一个旧快照上。
            if (currentSettings.backgroundCollectionEnabled) {
                RuntimeHealthRecorder.onAlive(context)
            }
            // 失败不阻断页面读取；下次心跳仍会重试上报
            runCatching { RuntimeHealthRecorder.reportSnapshot(context) }

            val now = System.currentTimeMillis()
            val tzOffset = TimeZone.getDefault().getOffset(now) / 60_000
            val date = TimeUtils.today()
            api.runtimeHealth(date, tzOffset)
                .onSuccess { resp ->
                    val data = resp.data
                    if (data != null) {
                        runCatching { prefs.edit().putString(cacheKey(userId), json.encodeToString(data)).apply() }
                        _state.value = RuntimeHealthUiState(
                            loading = false,
                            refreshing = false,
                            data = data,
                            error = null,
                            fromCache = false,
                        )
                    } else {
                        fallback(resp.message.ifBlank { "服务端未返回数据" }, userId)
                    }
                }
                .onFailure { e -> fallback(friendlyError(e.message), userId) }
        }
    }

    fun refresh() = load()

    private fun fallback(message: String, userId: String) {
        val cached = readCache(userId)
        if (cached != null) {
            _state.value = RuntimeHealthUiState(
                loading = false,
                refreshing = false,
                data = cached,
                error = "当前网络不可用，显示上次数据",
                fromCache = true,
            )
        } else {
            _state.value = RuntimeHealthUiState(
                loading = false,
                refreshing = false,
                data = null,
                error = message,
                fromCache = false,
            )
        }
    }

    private fun readCache(userId: String): RuntimeHealthDataDto? {
        val raw = prefs.getString(cacheKey(userId), "").orEmpty()
        if (raw.isBlank()) return null
        return runCatching { json.decodeFromString<RuntimeHealthDataDto>(raw) }.getOrNull()
    }

    /** 缓存按账号隔离，换号 / 退出后不会把上一个账号的「我 / 对方」缓存拿给下一个账号看。 */
    private fun cacheKey(userId: String): String = "$KEY_CACHE:$userId"

    private fun friendlyError(raw: String?): String {
        val msg = raw.orEmpty()
        return when {
            msg.contains("接口不存在") || msg.contains("404") -> "服务端暂不支持此功能，请先升级服务端"
            msg.contains("登录") || msg.contains("401") -> "登录已失效，请重新登录后再试"
            msg.isBlank() -> "加载失败，请稍后重试"
            else -> msg
        }
    }

    companion object {
        private const val KEY_CACHE = "overview_json_v1"
    }
}
