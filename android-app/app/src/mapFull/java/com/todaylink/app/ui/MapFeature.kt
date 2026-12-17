package com.todaylink.app.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.amap.api.maps.MapsInitializer
import com.todaylink.app.core.AppPrefs
import com.todaylink.app.vm.HistoryUiState
import kotlinx.coroutines.launch

/**
 * 地图 / 定位界面的编译期入口（仅「填写了 AMAP_KEY」的完整包会带上本目录源码）。
 * 无 Key 构建由 src/mapNone 下同名文件提供空实现，AMap SDK 依赖也不会打进 APK。
 */
object MapFeature {
    /** 高德合规要求：必须在任何地图调用之前声明隐私政策同意 */
    fun initPrivacy(context: Context) {
        MapsInitializer.updatePrivacyShow(context, true, true)
        MapsInitializer.updatePrivacyAgree(context, true)
    }
}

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
) {
    val context = LocalContext.current
    val prefs = remember { AppPrefs(context) }
    val scope = rememberCoroutineScope()
    var satellite by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { satellite = prefs.current().mapSatellite }
    var mapFocus by remember { mutableStateOf(MapFocus.All) }
    HomeMapCard(
        partnerName = partnerName,
        partnerLat = partnerLat,
        partnerLon = partnerLon,
        partnerAccuracy = partnerAccuracy,
        ownLat = ownLat,
        ownLon = ownLon,
        ownAccuracy = ownAccuracy,
        ownAvatar = ownAvatar,
        ownInitial = ownInitial,
        partnerAvatar = partnerAvatar,
        distanceM = distanceM,
        focus = mapFocus,
        satellite = satellite,
        onToggleLayer = {
            satellite = !satellite
            val value = satellite
            scope.launch { prefs.setMapSatellite(value) }
        },
        onCycleFocus = {
            mapFocus = when (mapFocus) {
                MapFocus.All -> MapFocus.Partner
                MapFocus.Partner -> MapFocus.Me
                MapFocus.Me -> MapFocus.All
            }
        },
        onExpand = onExpand,
    )
}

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
) {
    MapScreen(
        partnerName = partnerName,
        partnerLat = partnerLat,
        partnerLon = partnerLon,
        partnerAccuracy = partnerAccuracy,
        ownLat = ownLat,
        ownLon = ownLon,
        ownAccuracy = ownAccuracy,
        date = date,
        onBack = onBack,
        ownAvatar = ownAvatar,
        ownInitial = ownInitial,
        partnerAvatar = partnerAvatar,
    )
}

@Composable
fun FeatureTimelineScreen(
    state: HistoryUiState,
    offline: Boolean,
    lastSeenLabel: String,
    onSelectDate: (String) -> Unit,
    onBack: () -> Unit,
) {
    TimelineDetailScreen(
        state = state,
        offline = offline,
        lastSeenLabel = lastSeenLabel,
        onSelectDate = onSelectDate,
        onBack = onBack,
    )
}
