package com.todaylink.app.ui

import android.graphics.Color as AndroidColor
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.amap.api.maps.AMap
import com.amap.api.maps.CameraUpdateFactory
import com.amap.api.maps.MapView
import com.amap.api.maps.model.Circle
import com.amap.api.maps.model.CircleOptions
import com.amap.api.maps.model.LatLngBounds
import com.amap.api.maps.model.Marker
import com.amap.api.maps.model.MarkerOptions
import com.amap.api.maps.model.Polyline
import com.amap.api.maps.model.PolylineOptions
import com.todaylink.app.core.GeoUtils
import com.todaylink.app.net.PointDto
import com.todaylink.app.net.StayDto
import com.todaylink.app.ui.glass.glassSurface
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.TlType

/** 点击停留点回传给页面的标记 */
internal data class StayTag(val stay: StayDto)

/**
 * 轨迹页的地图控制器：页面上的「全览」「回放跟随」都通过它调地图，
 * 不用把 AMap 实例往上提。
 */
internal class TrailMapController {
    internal var map: AMap? = null
    private var bounds: LatLngBounds? = null

    internal fun updateBounds(value: LatLngBounds?) {
        bounds = value
    }

    fun fitAll(animate: Boolean = true) {
        val aMap = map ?: return
        val b = bounds ?: return
        fitToBounds(aMap, b)
    }

    fun centerOn(lat: Double, lon: Double, zoom: Float = 17f) {
        val aMap = map ?: return
        runCatching {
            aMap.animateCamera(CameraUpdateFactory.newLatLngZoom(amapLatLng(lat, lon), zoom), 320, null)
        }
    }
}

private class OverlayBucket {
    val polylines = mutableListOf<Polyline>()
    val circles = mutableListOf<Circle>()
    val markers = mutableListOf<Marker>()

    fun clear() {
        polylines.forEach { runCatching { it.remove() } }
        circles.forEach { runCatching { it.remove() } }
        markers.forEach { runCatching { it.remove() } }
        polylines.clear()
        circles.clear()
        markers.clear()
    }
}

/**
 * 全屏轨迹地图（可拖动缩放）。
 *
 * - 线：白色描边 + 由浅到深的蓝色渐变，方向一眼能看出来
 * - 断联超过 15 分钟的缺口用灰色虚线连接，不假装有轨迹
 * - 起 / 终 水滴，停留点画范围圈 + 「编号 · 时长」胶囊
 * - 回放时一个蓝点按时间顺序走，镜头跟随
 */
@Composable
internal fun TrailMapView(
    points: List<PointDto>,
    stays: List<StayDto>,
    selectedStayTs: Long?,
    playPoint: PointDto?,
    satellite: Boolean,
    controller: TrailMapController,
    onStayTap: (StayDto) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val mapView = remember { MapView(ctx) }
    val bucket = remember { OverlayBucket() }
    val playMarker = remember { mutableStateOf<Marker?>(null) }
    val currentOnStayTap by rememberUpdatedState(onStayTap)

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> runCatching { mapView.onResume() }
                Lifecycle.Event.ON_PAUSE -> runCatching { mapView.onPause() }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(Unit) {
        onDispose {
            bucket.clear()
            runCatching { playMarker.value?.remove() }
            playMarker.value = null
            runCatching { mapView.onPause() }
            runCatching { mapView.onDestroy() }
            controller.map = null
        }
    }

    Box(modifier) {
        AndroidView(
            factory = {
            mapView.apply {
                onCreate(null)
                map?.applyCleanUi(interactive = true)
                map?.setOnMarkerClickListener { marker ->
                    val tag = marker.`object` as? StayTag
                    if (tag != null) {
                        currentOnStayTap(tag.stay)
                        true
                    } else {
                        false
                    }
                }
                controller.map = map
            }
        },
        update = { view ->
            val aMap = view.map ?: return@AndroidView
            aMap.mapType = if (satellite) AMap.MAP_TYPE_SATELLITE else AMap.MAP_TYPE_NORMAL

            val key = buildKey(points, stays, selectedStayTs, satellite)
            if (view.tag != key) {
                view.tag = key
                drawTrack(aMap, ctx, points, stays, selectedStayTs, bucket, controller)
            }

            val p = playPoint
            val marker = playMarker.value
            if (p == null) {
                runCatching { marker?.remove() }
                playMarker.value = null
            } else {
                val pos = amapLatLng(p.lat, p.lon)
                if (marker == null) {
                    playMarker.value = aMap.addMarker(
                        MarkerOptions()
                            .position(pos)
                            .icon(TrailMarkers.playDot(ctx))
                            .anchor(0.5f, 0.5f)
                            .zIndex(40f),
                    )
                } else {
                    marker.position = pos
                }
                // 跟随回放点时保持用户当前缩放，不再每次跳回 17 级
                aMap.moveCamera(CameraUpdateFactory.newLatLng(pos))
            }
        },
            modifier = Modifier.fillMaxSize(),
        )

        if (points.isEmpty() && stays.isEmpty()) {
            Box(
                Modifier
                    .align(Alignment.Center)
                    .glassSurface(PillShape, soft = true)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text(
                    "这天没有轨迹",
                    style = TlType.secDesc,
                    color = InkSoft,
                )
            }
        }
    }
}

private fun buildKey(
    points: List<PointDto>,
    stays: List<StayDto>,
    selectedStayTs: Long?,
    satellite: Boolean,
): String = buildString {
    append(points.size).append(':')
    append(points.firstOrNull()?.ts).append(':')
    append(points.lastOrNull()?.ts).append(':')
    append(stays.size).append(':')
    append(stays.joinToString(",") { it.arrivalTs.toString() }).append(':')
    append(selectedStayTs).append(':')
    append(satellite)
}

private fun drawTrack(
    aMap: AMap,
    ctx: android.content.Context,
    points: List<PointDto>,
    stays: List<StayDto>,
    selectedStayTs: Long?,
    bucket: OverlayBucket,
    controller: TrailMapController,
) {
    bucket.clear()

    val cleaned = TrailGeometry.clean(points)
    val segments = TrailGeometry.segments(cleaned)
        .map { TrailGeometry.simplify(it) }
        .filter { it.size >= 2 }
        // 抽稀后的折线再做倒角平滑，画出来是连续曲线而不是一段段直线
        .map { TrailGeometry.smooth(it) }

    // ---- 轨迹线：白色描边打底 + 渐变主色 ----
    segments.forEach { segment ->
        val latLngs = segment.map { amapLatLng(it.lat, it.lon) }
        if (latLngs.size < 2) return@forEach
        bucket.polylines += aMap.addPolyline(
            PolylineOptions()
                .addAll(latLngs)
                .width(17f)
                .color(0xD9FFFFFF.toInt())
                .zIndex(1f),
        )
        val colors = latLngs.indices.map { i ->
            lerpColor(
                0xFF93C5FD.toInt(),
                0xFF2563EB.toInt(),
                i.toFloat() / (latLngs.size - 1).coerceAtLeast(1),
            )
        }
        bucket.polylines += aMap.addPolyline(
            PolylineOptions()
                .addAll(latLngs)
                .width(9f)
                .useGradient(true)
                .colorValues(colors)
                .zIndex(2f),
        )
    }

    // ---- 信号中断：段与段之间用灰虚线连，明确「这里没数据」 ----
    for (i in 1 until segments.size) {
        val from = segments[i - 1].last()
        val to = segments[i].first()
        bucket.polylines += aMap.addPolyline(
            PolylineOptions()
                .add(amapLatLng(from.lat, from.lon), amapLatLng(to.lat, to.lon))
                .width(6f)
                .color(0xFF94A3B8.toInt())
                .setDottedLine(true)
                .zIndex(1f),
        )
    }

    // ---- 停留点：范围圈 + 「编号 · 时长」胶囊 ----
    val sortedStays = stays.sortedBy { it.arrivalTs }
    val lonMin = sortedStays.minOfOrNull { it.lon } ?: 0.0
    val lonMax = sortedStays.maxOfOrNull { it.lon } ?: 0.0
    val lonSpan = (lonMax - lonMin).coerceAtLeast(1e-6)

    sortedStays.forEachIndexed { index, stay ->
        val selected = selectedStayTs != null && selectedStayTs == stay.arrivalTs
        val center = amapLatLng(stay.lat, stay.lon)
        bucket.circles += aMap.addCircle(
            CircleOptions()
                .center(center)
                .radius(kotlin.math.max(15.0, stay.radiusM))
                .strokeColor(if (selected) 0xCCF59E0B.toInt() else 0x552F6BFF)
                .fillColor(if (selected) 0x2EF59E0B else 0x142F6BFF)
                .strokeWidth(if (selected) 3f else 2f)
                .zIndex(3f),
        )
    }

    // 同一个小范围内多次停留，只标时长最长的那条，否则胶囊会叠成一坨
    val drawnPills = mutableListOf<Pair<Double, Double>>()
    val pillOrder = sortedStays
        .mapIndexed { index, stay -> stay to (index + 1) }
        .sortedByDescending { (stay, _) -> stay.departureTs - stay.arrivalTs }
    pillOrder.forEach { (stay, number) ->
        val selected = selectedStayTs != null && selectedStayTs == stay.arrivalTs
        val near = drawnPills.any {
            GeoUtils.distanceMeters(it.first, it.second, stay.lat, stay.lon) < 45.0
        }
        if (near && !selected) return@forEach
        drawnPills += stay.lat to stay.lon

        val minutes = ((stay.departureTs - stay.arrivalTs) / 60_000L).coerceAtLeast(0)
        // 靠右的停留点把胶囊放左边，避免被屏幕边缘切掉
        val onRight = (stay.lon - lonMin) / lonSpan > 0.65
        val marker = aMap.addMarker(
            MarkerOptions()
                .position(amapLatLng(stay.lat, stay.lon))
                .icon(TrailMarkers.stayPill(ctx, number, compactMinutes(minutes), selected))
                .anchor(if (onRight) 1f else 0f, 0.5f)
                .zIndex(if (selected) 22f else 20f),
        )
        marker.`object` = StayTag(stay)
        bucket.markers += marker
    }

    // ---- 起 / 终 ----
    val first = segments.firstOrNull()?.first() ?: cleaned.firstOrNull()
    val last = segments.lastOrNull()?.last() ?: cleaned.lastOrNull()
    if (first != null && last != null) {
        val span = GeoUtils.distanceMeters(first.lat, first.lon, last.lat, last.lon)
        if (span > 60.0) {
            bucket.markers += aMap.addMarker(
                MarkerOptions()
                    .position(amapLatLng(first.lat, first.lon))
                    .icon(TrailMarkers.pin(ctx, "起", 0xFF10B981.toInt()))
                    .anchor(0.5f, 1f)
                    .zIndex(30f),
            )
        }
        bucket.markers += aMap.addMarker(
            MarkerOptions()
                .position(amapLatLng(last.lat, last.lon))
                .icon(TrailMarkers.pin(ctx, "终", 0xFFEF4444.toInt()))
                .anchor(0.5f, 1f)
                .zIndex(31f),
        )
    }

    // ---- 镜头：全览轨迹 + 停留点 ----
    val all = buildList {
        segments.forEach { seg -> seg.forEach { add(amapLatLng(it.lat, it.lon)) } }
        sortedStays.forEach { add(amapLatLng(it.lat, it.lon)) }
    }
    if (all.size >= 2) {
        val bounds = runCatching {
            LatLngBounds.Builder().apply { all.forEach { include(it) } }.build()
        }.getOrNull()
        controller.updateBounds(bounds)
        if (bounds != null) fitToBounds(aMap, bounds)
    } else if (all.size == 1) {
        controller.updateBounds(null)
        runCatching { aMap.moveCamera(CameraUpdateFactory.newLatLngZoom(all.first(), 17f)) }
    } else {
        controller.updateBounds(null)
    }
}

internal fun compactMinutes(minutes: Long): String = when {
    minutes <= 0L -> "<1分"
    minutes < 60 -> "${minutes}分"
    minutes % 60 == 0L -> "${minutes / 60}小时"
    else -> "${minutes / 60}小时${minutes % 60}分"
}

/** 全览：至少给 140m 视野，短轨迹不会被顶到 19 级、也不会缩成一个点 */
internal fun fitToBounds(aMap: AMap, bounds: LatLngBounds) {
    runCatching {
        aMap.moveCamera(CameraUpdateFactory.newLatLngBounds(expandBounds(bounds, MIN_FIT_SPAN_M), 200))
    }
}

private const val MIN_FIT_SPAN_M = 140.0

/** 把包围盒扩到至少 minSpanMeters 见方 */
private fun expandBounds(bounds: LatLngBounds, minSpanMeters: Double): LatLngBounds {
    val sw = bounds.southwest
    val ne = bounds.northeast
    val latSpan = ne.latitude - sw.latitude
    val lonSpan = ne.longitude - sw.longitude
    val centerLat = (ne.latitude + sw.latitude) / 2.0
    val minLat = minSpanMeters / 111_320.0
    val minLon = minSpanMeters / (111_320.0 * kotlin.math.cos(Math.toRadians(centerLat)).coerceAtLeast(0.2))
    val dLat = ((minLat - latSpan) / 2.0).coerceAtLeast(0.0)
    val dLon = ((minLon - lonSpan) / 2.0).coerceAtLeast(0.0)
    return LatLngBounds(
        com.amap.api.maps.model.LatLng(sw.latitude - dLat, sw.longitude - dLon),
        com.amap.api.maps.model.LatLng(ne.latitude + dLat, ne.longitude + dLon),
    )
}

private fun lerpColor(from: Int, to: Int, fraction: Float): Int {
    val f = fraction.coerceIn(0f, 1f)
    fun channel(shift: Int): Int {
        val a = (from shr shift) and 0xFF
        val b = (to shr shift) and 0xFF
        return (a + (b - a) * f).toInt().coerceIn(0, 255)
    }
    return AndroidColor.argb(channel(24), channel(16), channel(8), channel(0))
}
