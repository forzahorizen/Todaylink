package com.todaylink.app.vm

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.todaylink.app.core.AppPrefs
import com.todaylink.app.core.TimeUtils
import com.todaylink.app.net.ApiClient
import com.todaylink.app.net.OverviewResponse
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ReportUiState(
    val date: String = TimeUtils.today(),
    val overview: OverviewResponse? = null,
    val loading: Boolean = false,
    val error: String? = null,
)

class ReportViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = AppPrefs(app)
    private val api = ApiClient(app)

    val state = MutableStateFlow(ReportUiState())

    init {
        load()
    }

    fun shiftDate(days: Long) {
        val next = TimeUtils.shiftDate(state.value.date, days)
        if (next > TimeUtils.today()) return
        state.update { it.copy(date = next, overview = null, error = null) }
        load()
    }

    fun load() {
        val date = state.value.date
        viewModelScope.launch {
            // 换日期 / 重新加载都先清掉旧 overview，标题和数据不能串
            state.update { it.copy(loading = true, error = null, overview = null) }
            val settings = prefs.current()
            if (settings.partnerId.isBlank()) {
                state.update { it.copy(loading = false, error = "尚未配对") }
                return@launch
            }
            api.overview(settings.partnerId, date).onSuccess { overview ->
                // 旧日期的慢请求回来时别盖到新日期上
                if (state.value.date != date) return@onSuccess
                state.update { it.copy(loading = false, overview = overview) }
            }.onFailure { e ->
                if (state.value.date != date) return@onFailure
                state.update { it.copy(loading = false, error = e.message ?: "读取报告失败") }
            }
        }
    }
}
