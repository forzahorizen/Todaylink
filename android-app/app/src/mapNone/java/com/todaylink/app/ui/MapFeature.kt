package com.todaylink.app.ui

import android.content.Context
import androidx.compose.runtime.Composable
import com.todaylink.app.vm.HistoryUiState

/**
 * 未填写地图 Key 的轻量构建：地图与定位板块整体不参与构建，
 * 这里只保留共享代码需要的同名空实现，不会引入 AMap SDK 或任何定位界面。
 */
object MapFeature {
    fun initPrivacy(@Suppress("UNUSED_PARAMETER") context: Context) = Unit
}

@Suppress("UNUSED_PARAMETER")
@Composable
fun FeatureHomeMapSection(
    partnerName: String,
    partnerLat: Double?,
    partnerLon: Double?,
    partnerAccuracy: Float,
    ownLat: Double?,
    ownLon: Double?,
    ownAccuracy: Float,
    ownAvatar: String,
    ownInitial: String,
    partnerAvatar: String,
    distanceM: Double?,
    onExpand: () -> Unit,
) = Unit

@Suppress("UNUSED_PARAMETER")
@Composable
fun FeatureMapScreen(
    partnerName: String,
    partnerLat: Double?,
    partnerLon: Double?,
    partnerAccuracy: Float,
    ownLat: Double?,
    ownLon: Double?,
    ownAccuracy: Float,
    date: String,
    onBack: () -> Unit,
    ownAvatar: String,
    ownInitial: String,
    partnerAvatar: String,
) = Unit

@Suppress("UNUSED_PARAMETER")
@Composable
fun FeatureTimelineScreen(
    state: HistoryUiState,
    offline: Boolean,
    lastSeenLabel: String,
    onSelectDate: (String) -> Unit,
    onBack: () -> Unit,
) = Unit
