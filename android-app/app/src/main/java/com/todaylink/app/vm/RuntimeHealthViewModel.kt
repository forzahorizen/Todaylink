package com.todaylink.app.vm

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.todaylink.app.core.AppPrefs
import com.todaylink.app.core.RuntimeHealthRecorder
import com.todaylink.app.core.TimeUtils
import com.todaylink.app.net.ApiClient
import com.todaylink.app.net.RuntimeHealthDataDto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.util.TimeZone

data class RuntimeHealthUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val data: RuntimeHealthDataDto? = null,
    val error: String? = null,
    /** 当前展示的是上次成功缓存的数据（网络不可用时兜底） */
    val fromCache: Boolean = false,
    /** 当前查看的日期（近 7 天内） */
    val selectedDate: String = "",
    val today: String = "",
    val minDate: String = "",
) {
    val canPrev: Boolean get() = selectedDate.isNotBlank() && selectedDate > minDate
    val canNext: Boolean get() = selectedDate.isNotBlank() && selectedDate < today
}

/**
 * 手机端「后台运行排查」精简页的数据：
 * 先把本机聚合快照补报一次（让刚打开页面的「我」是最新的），再读服务端汇总的「我 / 对方」。
 * 支持最近 7 个自然日切换；无网络时回退到对应日期的缓存，不把空数据伪装成稳定。
 */
class RuntimeHealthViewModel(app: Application) : AndroidViewModel(app) {
    private val api = ApiClient(app)
    private val appPrefs = AppPrefs(app)
    private val prefs = app.getSharedPreferences("todaylink_runtime_health_cache", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val todayDate: String = TimeUtils.today()
    private val minDateStr: String = LocalDate.parse(todayDate).minusDays(6).toString()

    private val _state = MutableStateFlow(
        RuntimeHealthUiState(
            selectedDate = todayDate,
            today = todayDate,
            minDate = minDateStr,
        ),
    )
    val state: StateFlow<RuntimeHealthUiState> = _state

    fun load(date: String = _state.value.selectedDate.ifBlank { todayDate }) {
        if (_state.value.refreshing) return
        val safeDate = if (date in minDateStr..todayDate) date else todayDate
        viewModelScope.launch {
            val changingDate = safeDate != _state.value.selectedDate
            _state.update {
                it.copy(
                    selectedDate = safeDate,
                    loading = true,
                    refreshing = true,
                    data = if (changingDate) null else it.data,
                    error = null,
                    fromCache = false,
                )
            }
            val context = getApplication<Application>()
            val currentSettings = appPrefs.current()
            val userId = currentSettings.userId
            val isToday = safeDate == todayDate
            // 打开页面/刷新今天时证明本机正在运行：若后台守护开启，先把上次心跳到现在的间隔入账，
            // 再上报，避免刚打开页面时「我」还停留在一个旧快照上。
            if (isToday) {
                if (currentSettings.backgroundCollectionEnabled) {
                    RuntimeHealthRecorder.onAlive(context)
                }
                runCatching { RuntimeHealthRecorder.reportSnapshot(context) }
            }

            val now = System.currentTimeMillis()
            val tzOffset = TimeZone.getDefault().getOffset(now) / 60_000
            api.runtimeHealth(safeDate, tzOffset)
                .onSuccess { resp ->
                    val data = resp.data
                    if (data != null) {
                        runCatching {
                            prefs.edit().putString(cacheKey(userId, safeDate), json.encodeToString(data)).apply()
                        }
                        _state.update {
                            it.copy(
                                selectedDate = safeDate,
                                loading = false,
                                refreshing = false,
                                data = data,
                                error = null,
                                fromCache = false,
                            )
                        }
                    } else {
                        fallback(resp.message.ifBlank { "服务端未返回数据" }, userId, safeDate)
                    }
                }
                .onFailure { e -> fallback(friendlyError(e.message), userId, safeDate) }
        }
    }

    fun refresh() = load(_state.value.selectedDate.ifBlank { todayDate })

    fun previousDay() {
        val current = _state.value.selectedDate.ifBlank { todayDate }
        val min = LocalDate.parse(minDateStr)
        val cur = runCatching { LocalDate.parse(current) }.getOrNull() ?: return
        if (cur > min) load(cur.minusDays(1).toString())
    }

    fun nextDay() {
        val current = _state.value.selectedDate.ifBlank { todayDate }
        val max = LocalDate.parse(todayDate)
        val cur = runCatching { LocalDate.parse(current) }.getOrNull() ?: return
        if (cur < max) load(cur.plusDays(1).toString())
    }

    private fun fallback(message: String, userId: String, date: String) {
        val cached = readCache(userId, date)
        if (cached != null) {
            _state.update {
                it.copy(
                    selectedDate = date,
                    loading = false,
                    refreshing = false,
                    data = cached,
                    error = "当前网络不可用，显示该日期的上次数据",
                    fromCache = true,
                )
            }
        } else {
            _state.update {
                it.copy(
                    selectedDate = date,
                    loading = false,
                    refreshing = false,
                    data = null,
                    error = message,
                    fromCache = false,
                )
            }
        }
    }

    private fun readCache(userId: String, date: String): RuntimeHealthDataDto? {
        val raw = prefs.getString(cacheKey(userId, date), "").orEmpty()
        if (raw.isBlank()) return null
        return runCatching { json.decodeFromString<RuntimeHealthDataDto>(raw) }.getOrNull()
    }

    /** 缓存按账号 + 日期隔离，换号 / 换日期不会串数据。 */
    private fun cacheKey(userId: String, date: String): String = "$KEY_CACHE:$userId:$date"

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
        private const val KEY_CACHE = "overview_json_v2"
    }
}
