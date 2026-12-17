package com.todaylink.app.ui

import android.graphics.Color
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.amap.api.maps.AMap
import com.amap.api.maps.CameraUpdateFactory
import com.amap.api.maps.MapView
import com.amap.api.maps.model.BitmapDescriptorFactory
import com.amap.api.maps.model.LatLngBounds
import com.amap.api.maps.model.LatLng
import com.amap.api.maps.model.Marker
import com.amap.api.maps.model.MarkerOptions
import com.todaylink.app.R
import com.todaylink.app.core.AppPrefs
import com.todaylink.app.core.TimeUtils
import com.todaylink.app.net.ApiClient
import com.todaylink.app.net.PointDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.TlType
import com.todaylink.app.ui.theme.TodayShapes

private val DAY_FMT = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)

private fun dayRange(date: String): Pair<Long, Long> = try {
    val start = DAY_FMT.parse(date)?.time ?: 0L
    start to (start + 24 * 3600_000L)
} catch (e: Exception) {
    0L to System.currentTimeMillis()
}

/**
 * 全屏地图：双方实时位置 + 当日轨迹 + 轨迹回放 + 标准/卫星切换。
 *
 * 从首页地图右上角的放大按钮进入，盖住整个页面（底部标签栏也不显示）。
 */
@Composable
fun MapScreen(
    partnerName: String,
    partnerLat: Double?,
    partnerLon: Double?,
    partnerAccuracy: Float,
    ownLat: Double?,
    ownLon: Double?,
    ownAccuracy: Float,
    date: String,
    onBack: () -> Unit,
    ownAvatar: String? = null,
    ownInitial: String = "",
    partnerAvatar: String? = null,
) {
    val context = LocalContext.current
    val prefs = remember { AppPrefs(context) }
    val api = remember { ApiClient(context) }
    val scope = rememberCoroutineScope()

    val mapView = remember { MapView(context) }
    // 转场期间先不初始化高德：MapView.onCreate 会做 SDK 初始化 + 瓦片首帧，
    // 和 300ms 的推入动画抢主线程，实测 p95 会掉到 65ms。等动画走完再加载。
    var mapReady by remember { mutableStateOf(false) }
    var satellite by remember { mutableStateOf(false) }
    // 底部控制条的选中态（规范 .tl-map-ctl.on）
    var focusSel by remember { mutableStateOf("both") }

    LaunchedEffect(Unit) {
        satellite = prefs.current().mapSatellite
        delay(260)
        mapReady = true
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { mapView.onPause() }
            runCatching { mapView.onDestroy() }
        }
    }

    // 地图类型
    LaunchedEffect(satellite, mapReady) {
        if (!mapReady) return@LaunchedEffect
        mapView.map?.mapType = if (satellite) AMap.MAP_TYPE_SATELLITE else AMap.MAP_TYPE_NORMAL
    }

    // 只画双方实时位置，不画历史轨迹（轨迹去「轨迹停留 → 详情」看）
    LaunchedEffect(partnerLat, partnerLon, ownLat, ownLon, mapReady, ownAvatar, partnerAvatar) {
        if (!mapReady) return@LaunchedEffect
        val aMap = mapView.map ?: return@LaunchedEffect
        aMap.renderPositions(
            ctx = context,
            ownLat = ownLat,
            ownLon = ownLon,
            ownAccuracy = ownAccuracy,
            partnerLat = partnerLat,
            partnerLon = partnerLon,
            partnerName = partnerName,
            partnerAccuracy = partnerAccuracy,
            ownAvatar = ownAvatar,
            ownInitial = ownInitial,
            partnerAvatar = partnerAvatar,
        )
    }

    Box(Modifier.fillMaxSize()) {
        if (mapReady) {
            AndroidView(
                factory = {
                    mapView.apply {
                        onCreate(null)
                        onResume()
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            // 占位底色与地图加载后的观感一致，避免白闪
            Box(
                Modifier
                    .fillMaxSize()
                    .background(ComposeColor(0xFFF1F5F9)),
            )
        }

        /* ── 顶部（规范 .tl-mapfull-top）：返回 + 实时位置胶囊 + 标准/卫星分段 ── */
        Row(
            Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MapFab(onClick = onBack, contentDescription = "返回") {
                Icon(
                    TlIcons.Back,
                    contentDescription = null,
                    tint = Ink,
                    modifier = Modifier.size(18.dp),
                )
            }
            // 「实时位置 · 名字」玻璃胶囊，带在线点
            Surface(
                color = ComposeColor(0xCCFFFFFF),
                shape = PillShape,
                shadowElevation = 2.dp,
            ) {
                Row(
                    Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(
                                if (partnerLat != null) ComposeColor(0xFF10B981)
                                else ComposeColor(0xFF94A3B8),
                            ),
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        "实时位置 · $partnerName",
                        style = TlType.pill,
                        color = Ink,
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            // 标准/卫星分段控制（规范 .tl-layer-seg）
            Surface(
                color = ComposeColor(0xC0FFFFFF),
                shape = PillShape,
                border = BorderStroke(1.dp, ComposeColor(0xF2FFFFFF)),
                shadowElevation = 3.dp,
            ) {
                Row(Modifier.padding(3.dp)) {
                    listOf(false to "标准", true to "卫星").forEach { (sat, label) ->
                        val on = satellite == sat
                        Text(
                            label,
                            style = TlType.pill,
                            color = if (on) ComposeColor.White else ComposeColor(0xFF64748B),
                            modifier = Modifier
                                .clip(PillShape)
                                .background(
                                    if (on) Brush.linearGradient(listOf(ComposeColor(0xFF2563EB), ComposeColor(0xFF0EA5E9)))
                                    else Brush.horizontalGradient(listOf(ComposeColor(0x00000000), ComposeColor(0x00000000))),
                                )
                                .clickable {
                                    if (satellite != sat) {
                                        satellite = sat
                                        val value = sat
                                        scope.launch { prefs.setMapSatellite(value) }
                                    }
                                }
                                .padding(horizontal = 14.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }

        /* ── 底部（规范 .tl-map-controls）：玻璃胶囊条，四个带字控制钮 ── */
        Surface(
            color = ComposeColor(0xD9FFFFFF),
            shape = PillShape,
            border = BorderStroke(1.dp, ComposeColor(0xFAFFFFFF)),
            shadowElevation = 8.dp,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 26.dp)
                .navigationBarsPadding(),
        ) {
            Row(Modifier.padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                MapControl("全览双方", TlIcons.Users, focusSel == "both") {
                    focusSel = "both"
                    val aMap = mapView.map ?: return@MapControl
                    val pts = buildList {
                        if (ownLat != null && ownLon != null) add(amapLatLng(ownLat, ownLon))
                        if (partnerLat != null && partnerLon != null) add(amapLatLng(partnerLat, partnerLon))
                    }
                    when (pts.size) {
                        1 -> aMap.animateCamera(CameraUpdateFactory.newLatLngZoom(pts.first(), 17f), 450, null)
                        else -> runCatching {
                            LatLngBounds.Builder().apply { pts.forEach { include(it) } }.build()
                        }.getOrNull()?.let { aMap.animateCamera(CameraUpdateFactory.newLatLngBounds(it, 140), 450, null) }
                    }
                }
                MapControl("只看对方", TlIcons.User, focusSel == "partner") {
                    focusSel = "partner"
                    val aMap = mapView.map ?: return@MapControl
                    partnerLat?.let { lat ->
                        aMap.animateCamera(
                            CameraUpdateFactory.newLatLngZoom(amapLatLng(lat, partnerLon ?: 0.0), 16.5f),
                            450,
                            null,
                        )
                    }
                }
                MapControl("只看自己", TlIcons.Target, focusSel == "me") {
                    focusSel = "me"
                    val aMap = mapView.map ?: return@MapControl
                    ownLat?.let { lat ->
                        aMap.animateCamera(
                            CameraUpdateFactory.newLatLngZoom(amapLatLng(lat, ownLon ?: 0.0), 16.5f),
                            450,
                            null,
                        )
                    }
                }
                MapControl("定位", TlIcons.Locate, focusSel == "locate") {
                    focusSel = "locate"
                    val aMap = mapView.map ?: return@MapControl
                    val target = ownLat?.let { it to (ownLon ?: 0.0) } ?: partnerLat?.let { it to (partnerLon ?: 0.0) }
                    if (target != null && target.second != 0.0) {
                        aMap.animateCamera(
                            CameraUpdateFactory.newLatLngZoom(amapLatLng(target.first, target.second), 17f),
                            450,
                            null,
                        )
                    }
                }
            }
        }
    }
}

/** 规范 `.tl-map-ctl`：竖排图标 + 9px 小字，选中淡蓝底 */
@Composable
private fun MapControl(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Column(
        Modifier
            .clip(PillShape)
            .background(if (selected) ComposeColor(0xE6EFF6FF) else ComposeColor(0x00000000))
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (selected) ComposeColor(0xFF2563EB) else ComposeColor(0xFF64748B),
            modifier = Modifier.size(19.dp),
        )
        Spacer(Modifier.height(2.dp))
        Text(
            label,
            style = TlType.secDesc.copy(fontSize = 9.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.3.sp),
            color = if (selected) ComposeColor(0xFF2563EB) else ComposeColor(0xFF64748B),
        )
    }
}
