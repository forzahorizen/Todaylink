package com.todaylink.app.track

/**
 * 三个定位档位的展示规格，是界面（首页共享卡、设置页档位列表）的唯一来源。
 *
 * 实际采样节奏与距离阈值必须与 TrackingService.resolveMode / SamplingPolicy 保持一致：
 *  - saver：仅网络定位，60 秒 / 100 米
 *  - balanced：GPS + 网络，30 秒 / 15 米
 *  - high：GPS 持续，15 秒 / 5 米
 */
data class LocationTierSpec(
    val wire: String,
    val title: String,
    val detail: String,
    val shortText: String,
    val intervalMs: Long,
    val minDistanceM: Float,
)

object LocationTiers {
    val SAVER = LocationTierSpec(
        wire = "saver",
        title = "省电",
        detail = "仅网络定位 · 60 秒 / 100 米",
        shortText = "60 秒 / 100 米",
        intervalMs = 60_000L,
        minDistanceM = 100f,
    )
    val BALANCED = LocationTierSpec(
        wire = "balanced",
        title = "平衡",
        detail = "GPS + 网络 · 30 秒 / 15 米",
        shortText = "30 秒 / 15 米",
        intervalMs = 30_000L,
        minDistanceM = 15f,
    )
    val HIGH = LocationTierSpec(
        wire = "high",
        title = "高精度",
        detail = "GPS 持续 · 15 秒 / 5 米",
        shortText = "15 秒 / 5 米",
        intervalMs = 15_000L,
        minDistanceM = 5f,
    )
    val ALL = listOf(SAVER, BALANCED, HIGH)

    fun of(mode: String?): LocationTierSpec = when (mode) {
        "saver" -> SAVER
        "high" -> HIGH
        else -> BALANCED
    }
}
