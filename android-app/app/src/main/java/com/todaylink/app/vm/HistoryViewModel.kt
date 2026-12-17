package com.todaylink.app.vm

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.todaylink.app.core.AppPrefs
import com.todaylink.app.core.TimeUtils
import com.todaylink.app.data.LocationPoint
import com.todaylink.app.net.ApiClient
import com.todaylink.app.net.StayDto
import com.todaylink.app.net.TripDto
import com.todaylink.app.track.TripDetector
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class HistoryUiState(
    val dates: List<String> = TimeUtils.lastNDates(15),
    val selectedDate: String = TimeUtils.today(),
    val trips: List<TripDto> = emptyList(),
    val stays: List<StayDto> = emptyList(),
    /** 当日原始定位点（只用于详情页小地图画轨迹，不展示自己的位置） */
    val points: List<com.todaylink.app.net.PointDto> = emptyList(),
    val partnerName: String = "",
    val loading: Boolean = false,
    val error: String? = null,
    val selectedTrip: TripDto? = null,
    /** 对方当天 App 使用汇总：个数 / 总时长 / 用得最多的 App / 解锁次数 */
    val usageAppCount: Int = 0,
    val usageTotalMs: Long = 0L,
    val usageTopApp: String = "",
    val usageUnlocks: Int = 0,
)

class HistoryViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = AppPrefs(app)
    private val api = ApiClient(app)

    val state = MutableStateFlow(HistoryUiState())
    private var loadedOnce = false
    /** 切日期时取消在途加载，避免旧日期的慢请求覆盖新日期 */
    private var loadJob: Job? = null

    init {
        viewModelScope.launch {
            val settings = prefs.current()
            state.update { it.copy(partnerName = settings.partnerName) }
            load()
            loadedOnce = true
        }
    }

    fun selectDate(date: String) {
        state.update { it.copy(selectedDate = date) }
        load()
    }

    fun shiftDate(days: Long) {
        val dates = state.value.dates
        val index = dates.indexOf(state.value.selectedDate)
        if (index < 0) return
        val next = index + days.toInt()
        if (next !in dates.indices) return
        selectDate(dates[next])
    }

    fun selectTrip(trip: TripDto?) = state.update { it.copy(selectedTrip = trip) }

    fun load() {
        val date = state.value.selectedDate
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            state.update { it.copy(loading = true, error = null) }
            val settings = prefs.current()
            val partnerId = settings.partnerId
            if (partnerId.isBlank()) {
                state.update {
                    it.copy(
                        loading = false,
                        trips = emptyList(),
                        stays = emptyList(),
                        points = emptyList(),
                        usageAppCount = 0,
                        usageTotalMs = 0L,
                        usageTopApp = "",
                        usageUnlocks = 0,
                    )
                }
                return@launch
            }

            val start = TimeUtils.startOfDay(date)
            val end = TimeUtils.endOfDay(date)

            // 原始点单独拉一次：详情页小地图要画「只有对方」的轨迹。
            // 当天的点存成局部变量，兜底算行程时不再回读 state，避免串到另一天。
            val dayPoints = api.history(partnerId, start, end)
                .getOrNull()?.points?.sortedBy { p -> p.ts } ?: emptyList()
            if (state.value.selectedDate != date) return@launch
            state.update { it.copy(points = dayPoints) }

            // App 使用汇总：首页轨迹里要显示「用了几个 App、用了多久」
            api.overview(partnerId, date).onSuccess { overview ->
                if (state.value.selectedDate != date) return@onSuccess
                val apps = overview.usage?.apps.orEmpty()
                state.update {
                    it.copy(
                        usageAppCount = apps.size,
                        usageTotalMs = apps.sumOf { app -> app.totalMs },
                        usageTopApp = apps.maxByOrNull { app -> app.totalMs }?.appName.orEmpty(),
                        usageUnlocks = overview.usage?.unlockCount ?: 0,
                    )
                }
            }

            api.trips(partnerId, start, end).onSuccess { result ->
                if (state.value.selectedDate != date) return@onSuccess
                if (result.trips.isNotEmpty() || result.stays.isNotEmpty()) {
                    state.update {
                        it.copy(
                            loading = false,
                            trips = result.trips.sortedBy { t -> t.startTs },
                            stays = result.stays.sortedBy { s -> s.arrivalTs },
                            partnerName = settings.partnerName,
                        )
                    }
                } else {
                    // 对方还没上传行程时，用当天原始点在本机兜底计算一次
                    val points = dayPoints.map { it.toLocationPoint(date) }
                    val detected = TripDetector.detect(date, points)
                    state.update {
                        it.copy(
                            loading = false,
                            trips = detected.trips.map { t -> t.toDto() },
                            stays = detected.stays.map { s -> s.toDto() },
                            partnerName = settings.partnerName,
                        )
                    }
                }
            }.onFailure { e ->
                if (state.value.selectedDate != date) return@onFailure
                state.update { it.copy(loading = false, error = e.message ?: "读取足迹失败") }
            }
        }
    }

    fun refresh() {
        if (!loadedOnce) return
        load()
    }

    private fun com.todaylink.app.net.PointDto.toLocationPoint(date: String): LocationPoint =
        LocationPoint(
            id = id,
            ts = ts,
            timestamp = TimeUtils.isoOf(ts),
            localDate = date,
            lat = lat,
            lon = lon,
            accuracy = accuracy,
            speed = speed,
            bearing = bearing,
            provider = provider,
        )

    private fun com.todaylink.app.data.TripEntity.toDto(): TripDto = TripDto(
        id = id,
        startTs = startTs,
        endTs = endTs,
        distanceM = distanceM,
        durationMs = durationMs,
        mode = mode,
        polyline = polyline,
    )

    private fun com.todaylink.app.data.StayEntity.toDto(): StayDto = StayDto(
        id = id,
        arrivalTs = arrivalTs,
        departureTs = departureTs,
        lat = lat,
        lon = lon,
        radiusM = radiusM,
        address = address,
    )
}
