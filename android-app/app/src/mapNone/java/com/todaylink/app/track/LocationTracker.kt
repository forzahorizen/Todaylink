package com.todaylink.app.track

import android.content.Context
import android.location.Location

/**
 * 无地图 Key 的轻量构建使用的定位器空实现：
 * 不检查、不申请、不注册任何系统定位能力（清单里也没有定位权限）。
 * 与完整版保持相同 API，共享代码无需感知差异。
 */
class LocationTracker(@Suppress("UNUSED_PARAMETER") context: Context) {

    @Suppress("UNUSED_PARAMETER")
    var onRejected: ((Location, String) -> Unit)? = null

    data class SourceSnapshot(
        val provider: String,
        val sourceKind: String,
        val satellites: Int,
    )

    fun sourceSnapshot(): SourceSnapshot = SourceSnapshot("", "none", -1)

    fun hasFinePermission(): Boolean = false

    fun hasCoarsePermission(): Boolean = false

    fun hasBackgroundPermission(): Boolean = false

    fun isLocationEnabled(): Boolean = false

    @Suppress("UNUSED_PARAMETER", "SameParameterValue")
    fun start(
        intervalMs: Long,
        minDistanceM: Float,
        useGps: Boolean,
        useNetwork: Boolean,
        onLocation: (Location) -> Unit,
    ): Boolean = false

    @Suppress("UNUSED_PARAMETER")
    fun updateInterval(intervalMs: Long): Boolean = false

    fun stop() = Unit

    @Suppress("UNUSED_PARAMETER")
    fun requestFresh(onLocation: (Location) -> Unit) = Unit

    fun lastKnown(): Location? = null
}
