package com.todaylink.app.ui

import android.content.Context
import android.graphics.Color
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color as ComposeColor
import com.todaylink.app.ui.glass.glassSurface
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.amap.api.maps.AMap
import com.amap.api.maps.CameraUpdateFactory
import com.amap.api.maps.MapView
import com.amap.api.maps.model.Circle
import com.amap.api.maps.model.CircleOptions
import com.amap.api.maps.model.LatLng
import com.amap.api.maps.model.LatLngBounds
import com.amap.api.maps.model.Marker
import com.amap.api.maps.model.MarkerOptions
import com.amap.api.maps.model.Polyline
import com.amap.api.maps.model.PolylineOptions
import com.todaylink.app.R
import com.todaylink.app.core.GeoUtils
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.TlType
import java.util.WeakHashMap
import com.todaylink.app.ui.theme.TodayShapes
import com.todaylink.app.ui.theme.PillShape

/**
 * 地图上的可复用图元。
 *
 * 原来每次位置更新都 `clear()` 再重建 marker/circle/polyline，
 * 高德会重新走一遍图元创建与纹理加载，位置一跳地图就抖一下。
 * 现在保留引用原地更新，只有首次渲染才创建。
 */
private class MapRenderState {
    var ownMarker: Marker? = null
    var partnerMarker: Marker? = null
    var ownCircle: Circle? = null
    var partnerCircle: Circle? = null
    var trailLine: Polyline? = null
    var lastCenter: LatLng? = null
    var lastSpan: Double = 0.0
    var lastZoom: Float = 0f
}

/** 一个 MapView 对应一份图元状态，MapView 销毁后自动释放 */
private val renderStates = WeakHashMap<AMap, MapRenderState>()

/**
 * WGS-84 → 高德底图坐标（GCJ-02）。
 * 系统 GPS 给的是 WGS-84，高德底图是 GCJ-02，不转就会整体偏移几百米。
 */
fun amapLatLng(lat: Double, lon: Double): LatLng {
    val (gLat, gLon) = GeoUtils.wgs84ToGcj02(lat, lon)
    return LatLng(gLat, gLon)
}

/**
 * 首页地图镜头模式：
 * - All：双方都在画面里，缩放随距离远近自动调整（默认）
 * - Partner：只看对方
 * - Me：只看自己
 * 点右下角定位按钮三态循环：对方 → 自己 → 全览。
 */
enum class MapFocus { All, Partner, Me }

/**
 * 按距离选缩放级别：走得近就往死里放大（看清在哪栋楼），
 * 离得远就自动缩小保证双方都在画面里，不用手捏。
 */
fun zoomForDistance(meters: Double?): Float = when {
    meters == null -> 16.5f
    meters < 60 -> 18.5f
    meters < 150 -> 18.0f
    meters < 400 -> 17.2f
    meters < 800 -> 16.6f
    meters < 1500 -> 16.0f
    meters < 3000 -> 15.0f
    meters < 6000 -> 14.0f
    meters < 12000 -> 12.8f
    meters < 25000 -> 11.6f
    else -> 10.4f
}

/** 关掉不需要的 UI，减少干扰 */
internal fun AMap.applyCleanUi(interactive: Boolean) {
    uiSettings.apply {
        isZoomControlsEnabled = false
        isScaleControlsEnabled = false
        isCompassEnabled = false
        isMyLocationButtonEnabled = false
        isScrollGesturesEnabled = interactive
        isZoomGesturesEnabled = interactive
        isRotateGesturesEnabled = interactive
        isTiltGesturesEnabled = interactive
    }
}

/**
 * 绘制双方位置、精度圈与轨迹线。
 * 所有坐标在进入这里之前都是 WGS-84，内部统一转 GCJ-02。
 */
internal fun AMap.renderPositions(
    ctx: Context,
    ownLat: Double?,
    ownLon: Double?,
    ownAccuracy: Float,
    partnerLat: Double?,
    partnerLon: Double?,
    partnerName: String,
    partnerAccuracy: Float,
    ownAvatar: String? = null,
    ownInitial: String = "",
    partnerAvatar: String? = null,
    trail: List<Pair<Double, Double>> = emptyList(),
    fitAll: Boolean = true,
    focus: MapFocus = MapFocus.All,
    distanceM: Double? = null,
) {
    val state = renderStates.getOrPut(this) { MapRenderState() }

    // ---- 轨迹：复用同一条 polyline，只换点 ----
    if (trail.size >= 2) {
        val pts = trail.map { amapLatLng(it.first, it.second) }
        val line = state.trailLine
        if (line == null) {
            state.trailLine = addPolyline(
                PolylineOptions()
                    .addAll(pts)
                    .width(12f)
                    .color(Color.parseColor("#2F6BFF")),
            )
        } else {
            line.setPoints(pts)
        }
    } else {
        state.trailLine?.remove()
        state.trailLine = null
    }

    val own = if (ownLat != null && ownLon != null) amapLatLng(ownLat, ownLon) else null
    val partner = if (partnerLat != null && partnerLon != null) amapLatLng(partnerLat, partnerLon) else null

    // ---- 我的位置 ----
    if (own == null) {
        state.ownMarker?.remove(); state.ownMarker = null
        state.ownCircle?.remove(); state.ownCircle = null
    } else {
        val marker = state.ownMarker
        if (marker == null) {
            state.ownMarker = addMarker(
                MarkerOptions()
                    .position(own)
                    .title("我")
                    .anchor(0.5f, 1f)
                    .icon(TrailMarkers.avatar(ctx, ownAvatar, ownInitial, ringColor = 0xFF2563EB.toInt())),
            )
        } else {
            marker.position = own
            marker.setIcon(TrailMarkers.avatar(ctx, ownAvatar, ownInitial, ringColor = 0xFF2563EB.toInt()))
        }
        // 精度圈：让用户直观看到「这个点大概是这个范围」
        if (ownAccuracy in 1f..300f) {
            val circle = state.ownCircle
            if (circle == null) {
                state.ownCircle = addCircle(
                    CircleOptions()
                        .center(own)
                        .radius(ownAccuracy.toDouble())
                        .strokeColor(Color.parseColor("#332563EB"))
                        .fillColor(Color.parseColor("#1A2563EB"))
                        .strokeWidth(2f),
                )
            } else {
                circle.center = own
                circle.radius = ownAccuracy.toDouble()
            }
        } else {
            state.ownCircle?.remove(); state.ownCircle = null
        }
    }

    // ---- 对方位置 ----
    if (partner == null) {
        state.partnerMarker?.remove(); state.partnerMarker = null
        state.partnerCircle?.remove(); state.partnerCircle = null
    } else {
        val marker = state.partnerMarker
        if (marker == null) {
            state.partnerMarker = addMarker(
                MarkerOptions()
                    .position(partner)
                    .title(partnerName.ifBlank { "对方" })
                    .anchor(0.5f, 1f)
                    .icon(TrailMarkers.avatar(ctx, partnerAvatar, partnerName.ifBlank { "对方" })),
            )
        } else {
            marker.position = partner
            marker.title = partnerName.ifBlank { "对方" }
            marker.setIcon(TrailMarkers.avatar(ctx, partnerAvatar, partnerName.ifBlank { "对方" }))
        }
        if (partnerAccuracy in 1f..300f) {
            val circle = state.partnerCircle
            if (circle == null) {
                state.partnerCircle = addCircle(
                    CircleOptions()
                        .center(partner)
                        .radius(partnerAccuracy.toDouble())
                        .strokeColor(Color.parseColor("#33DC2626"))
                        .fillColor(Color.parseColor("#1ADC2626"))
                        .strokeWidth(2f),
                )
            } else {
                circle.center = partner
                circle.radius = partnerAccuracy.toDouble()
            }
        } else {
            state.partnerCircle?.remove(); state.partnerCircle = null
        }
    }

    // ---- 镜头：定位按钮的三态优先于自动取景 ----
    val focusTarget = when (focus) {
        MapFocus.Partner -> partner
        MapFocus.Me -> own
        MapFocus.All -> null
    }
    if (focusTarget != null) {
        // 手动定位：450ms 平滑过去，只看一个点
        val moved = state.lastCenter?.let {
            GeoUtils.distanceMeters(it.latitude, it.longitude, focusTarget.latitude, focusTarget.longitude)
        } ?: Double.MAX_VALUE
        if (state.lastCenter == null || moved > 25.0) {
            animateCamera(
                CameraUpdateFactory.newLatLngZoom(focusTarget, if (state.lastCenter == null) 17.5f else state.lastZoom),
                450,
                null,
            )
        }
        state.lastCenter = focusTarget
        state.lastZoom = 17.5f
        return
    }

    if (!fitAll) return

    val all = buildList {
        own?.let { add(it) }
        partner?.let { add(it) }
        trail.forEach { add(amapLatLng(it.first, it.second)) }
    }
    when {
        all.size >= 2 -> {
            val bounds = runCatching {
                LatLngBounds.Builder().apply { all.forEach { include(it) } }.build()
            }.getOrNull()
            if (bounds == null) {
                moveCamera(CameraUpdateFactory.newLatLngZoom(all.last(), 16f))
                return
            }
            // 位置几乎没动就别动镜头，否则每分钟一次「缩放呼吸」很晃眼
            val center = LatLng(
                (bounds.northeast.latitude + bounds.southwest.latitude) / 2,
                (bounds.northeast.longitude + bounds.southwest.longitude) / 2,
            )
            val dist = distanceM
                ?: GeoUtils.distanceMeters(
                    all.first().latitude, all.first().longitude,
                    all.last().latitude, all.last().longitude,
                )
            val moved = state.lastCenter?.let {
                GeoUtils.distanceMeters(it.latitude, it.longitude, center.latitude, center.longitude)
            } ?: Double.MAX_VALUE

            if (dist in 0.0..2500.0) {
                // 近距离：按距离主动缩放，比 bounds 的「刚好装下」更符合直觉
                val zoom = zoomForDistance(dist)
                val zoomChanged = state.lastZoom <= 0f || kotlin.math.abs(zoom - state.lastZoom) > 0.3f
                if (state.lastCenter == null) {
                    moveCamera(CameraUpdateFactory.newLatLngZoom(center, zoom))
                } else if (moved > 25.0 || zoomChanged) {
                    animateCamera(CameraUpdateFactory.newLatLngZoom(center, zoom), 450, null)
                }
                state.lastCenter = center
                state.lastZoom = zoom
            } else {
                // 远距离：以双方都入镜为第一目标，让高德自己算缩放
                val span = bounds.northeast.latitude - bounds.southwest.latitude +
                    bounds.northeast.longitude - bounds.southwest.longitude
                val zoomChanged = state.lastSpan <= 0.0 || kotlin.math.abs(span - state.lastSpan) / state.lastSpan > 0.15
                if (state.lastCenter == null) {
                    moveCamera(CameraUpdateFactory.newLatLngBounds(bounds, 140))
                } else if (moved > 25.0 || zoomChanged) {
                    animateCamera(CameraUpdateFactory.newLatLngBounds(bounds, 140), 450, null)
                }
                state.lastCenter = center
                state.lastSpan = span
            }
        }
        all.size == 1 -> {
            val only = all.first()
            if (state.lastCenter == null) {
                moveCamera(CameraUpdateFactory.newLatLngZoom(only, 17f))
            } else {
                animateCamera(CameraUpdateFactory.newLatLng(only), 450, null)
            }
            state.lastCenter = only
            state.lastZoom = 17f
        }
    }
}

/**
 * 首页内嵌地图卡片：不可拖动（避免和列表滚动打架），
 * 点任意位置或右上角按钮进全屏；右下角定位按钮三态循环。
 */
@Composable
fun HomeMapCard(
    partnerName: String,
    partnerLat: Double?,
    partnerLon: Double?,
    partnerAccuracy: Float,
    ownLat: Double?,
    ownLon: Double?,
    ownAccuracy: Float,
    satellite: Boolean,
    onToggleLayer: () -> Unit,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
    distanceM: Double? = null,
    focus: MapFocus = MapFocus.All,
    onCycleFocus: () -> Unit = {},
    ownAvatar: String? = null,
    ownInitial: String = "",
    partnerAvatar: String? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    // 持有 MapView 引用，用于跟随宿主生命周期暂停/恢复（后台不空转瓦片与定位）
    val holder = remember { arrayOfNulls<MapView>(1) }
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> runCatching { holder[0]?.onResume() }
                Lifecycle.Event.ON_PAUSE -> runCatching { holder[0]?.onPause() }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Box(
        modifier
            .fillMaxWidth()
            .height(210.dp)
            .clip(TodayShapes.large)
            .background(ComposeColor(0xFFF1F5F9)),
    ) {
        AndroidView(
            factory = { ctx ->
                MapView(ctx).apply {
                    holder[0] = this
                    onCreate(null)
                    isClickable = false
                    isFocusable = false
                    map?.applyCleanUi(interactive = false)
                }
            },
            onRelease = { view ->
                runCatching { view.onPause() }
                runCatching { view.onDestroy() }
                if (holder[0] === view) holder[0] = null
            },
            update = { view ->
                val key = renderKey(
                    ownLat, ownLon, partnerLat, partnerLon, satellite, focus,
                    ownAvatar, partnerAvatar, ownInitial, partnerName,
                )
                if (view.tag != key) {
                    val aMap = view.map ?: return@AndroidView
                    aMap.mapType = if (satellite) AMap.MAP_TYPE_SATELLITE else AMap.MAP_TYPE_NORMAL
                    aMap.renderPositions(
                        ctx = view.context,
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
                        fitAll = true,
                        focus = focus,
                        distanceM = distanceM,
                    )
                    view.tag = key
                }
            },
            modifier = Modifier.fillMaxSize(),
        )

        // 空态提示：玻璃胶囊（规范里地图上的浮层都是玻璃，不用实心白块）
        if (ownLat == null || partnerLat == null) {
            Box(
                Modifier
                    .align(Alignment.Center)
                    .padding(12.dp)
                    .glassSurface(PillShape, soft = true)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text(
                    if (ownLat == null) "等待本机定位…" else "等待对方位置…",
                    style = TlType.secDesc,
                    color = InkSoft,
                )
            }
        }

        // 点整块地图 = 进全屏（不消费滑动，列表照样能滚）
        Box(
            Modifier
                .matchParentSize()
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = onExpand,
                ),
        )

        // 右上角：距离 chip（规范 .tl-map-chip.tr：swap 图标 + 相距 X）+ 图层/全屏
        Row(
            Modifier
                .align(Alignment.TopEnd)
                .padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (distanceM != null && ownLat != null && partnerLat != null) {
                MapChip {
                    Icon(
                        TlIcons.Swap,
                        contentDescription = null,
                        tint = ComposeColor(0xFF1D4ED8),
                        modifier = Modifier.size(12.dp),
                    )
                    Spacer(Modifier.width(2.dp))
                    Text(
                        "相距 " + distanceText(distanceM),
                        style = TlType.pill,
                        color = ComposeColor(0xFF1D4ED8),
                    )
                }
            }
            MapFab(onClick = onToggleLayer, contentDescription = if (satellite) "切换标准图" else "切换卫星图") {
                Icon(
                    painterResource(R.drawable.ic_layers),
                    contentDescription = null,
                    tint = if (satellite) ComposeColor(0xFF2563EB) else ComposeColor(0xFF1F2937),
                    modifier = Modifier.size(18.dp),
                )
            }
            MapFab(onClick = onExpand, contentDescription = "全屏地图") {
                Icon(
                    painterResource(R.drawable.ic_fullscreen),
                    contentDescription = null,
                    tint = ComposeColor(0xFF1F2937),
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        // 右下角：定位按钮，点一次看对方、再看自己、再点回全览
        val (locateDesc, locateIcon) = when (focus) {
            MapFocus.Partner -> "只看对方" to R.drawable.ic_locate_partner
            MapFocus.Me -> "只看自己" to R.drawable.ic_locate_me
            MapFocus.All -> "定位" to R.drawable.ic_locate_all
        }
        MapFab(
            onClick = onCycleFocus,
            contentDescription = locateDesc,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(10.dp),
        ) {
            Icon(
                painterResource(locateIcon),
                contentDescription = null,
                tint = if (focus == MapFocus.All) ComposeColor(0xFF1F2937) else ComposeColor(0xFF2563EB),
                modifier = Modifier.size(20.dp),
            )
        }

        // 左下角是高德自带的 logo 与图层入口，这里不再叠标签，避免遮挡
    }
}

/**
 * 规范 `.tl-map-chip`：白玻璃胶囊，10.5sp/600 字。
 * 地图卡上的一切小字信息（相距 X 等）都用它。
 */
@Composable
internal fun MapChip(content: @Composable RowScope.() -> Unit) {
    Surface(
        color = ComposeColor(0xCCFFFFFF),
        shape = PillShape,
        border = BorderStroke(1.dp, ComposeColor(0xF2FFFFFF)),
        shadowElevation = 2.dp,
    ) {
        Row(
            Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
    }
}

@Composable
internal fun MapFab(
    onClick: () -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(
        modifier
            .size(36.dp)
            .glassSurface(CircleShape, soft = true, shadowElevation = 4.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) { content() }
}

private fun renderKey(
    ownLat: Double?,
    ownLon: Double?,
    partnerLat: Double?,
    partnerLon: Double?,
    satellite: Boolean,
    focus: MapFocus = MapFocus.All,
    ownAvatar: String? = null,
    partnerAvatar: String? = null,
    ownInitial: String = "",
    partnerName: String = "",
): String = "$ownLat,$ownLon,$partnerLat,$partnerLon,$satellite,${focus.name}," +
    "${ownAvatar.hashCode()},${partnerAvatar.hashCode()},$ownInitial,$partnerName"
