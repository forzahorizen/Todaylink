package com.todaylink.app.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.todaylink.app.R
import com.todaylink.app.core.AppPrefs
import com.todaylink.app.core.GeoUtils
import com.todaylink.app.core.TimeUtils
import com.todaylink.app.net.PointDto
import com.todaylink.app.net.StayDto
import com.todaylink.app.net.TripDto
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.glass.glassSurface
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandGreen
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.BrandSky
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.PageBg
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.SheetShape
import com.todaylink.app.ui.theme.TlType
import com.todaylink.app.vm.HistoryUiState
import kotlin.math.floor
import kotlinx.coroutines.launch

/** 时间线上的一行：停留或行程 */
private sealed interface TrailRow {
    val ts: Long

    data class Stay(val stay: StayDto, val index: Int) : TrailRow {
        override val ts: Long get() = stay.departureTs
    }

    data class Trip(val trip: TripDto) : TrailRow {
        override val ts: Long get() = trip.startTs
    }
}

private fun buildRows(state: HistoryUiState): List<TrailRow> {
    val stays = state.stays.sortedBy { it.arrivalTs }
        .mapIndexed { index, stay -> TrailRow.Stay(stay, index + 1) }
    val trips = state.trips.map { TrailRow.Trip(it) }
    return (stays + trips).sortedByDescending { it.ts }
}

/** 规范 `dayLabel`：今天 / 昨天 / MM-DD */
private fun chipDayLabel(date: String): String {
    val today = TimeUtils.today()
    if (date == today) return "今天"
    val yesterday = runCatching {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        val d = fmt.parse(today)
        fmt.format(java.util.Date((d?.time ?: 0L) - 86_400_000L))
    }.getOrDefault("")
    if (date == yesterday) return "昨天"
    return runCatching {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        val out = java.text.SimpleDateFormat("MM-dd", java.util.Locale.US)
        fmt.parse(date)?.let { out.format(it) } ?: date
    }.getOrDefault(date)
}

/**
 * 轨迹详情（规范 `TimelinePanel` + `MapPanel` 的组合）。
 *
 * 上半屏是真地图（可拖动缩放、点停留点），下半屏是可拖拽的玻璃抽屉：
 * 轨迹详情页头 → 日期 chips → 数据格 → 轨迹回放（规范 .tl-replay-bar）
 * → 图例 → 流光时间线。抽屉可上下拖（46% ↔ 82%），看时间线时地图让位。
 */
@Composable
fun TimelineDetailScreen(
    state: HistoryUiState,
    offline: Boolean,
    lastSeenLabel: String,
    onSelectDate: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember { AppPrefs(context) }
    val scope = rememberCoroutineScope()
    val controller = remember { TrailMapController() }

    var satellite by remember { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var selectedStayTs by remember { mutableStateOf<Long?>(null) }
    var playing by remember { mutableStateOf(false) }
    var playPos by remember { mutableFloatStateOf(0f) }
    var speedIdx by remember { mutableIntStateOf(0) }
    var dataDays by rememberSaveable { mutableStateOf(setOf<String>()) }

    LaunchedEffect(Unit) { satellite = prefs.current().mapSatellite }

    LaunchedEffect(state.selectedDate) {
        playing = false
        playPos = 0f
        selectedStayTs = null
    }

    LaunchedEffect(state.selectedDate, state.loading, state.points.isEmpty()) {
        // 切日期时 points 还是上一天的，必须等加载完成再记「这天有数据」
        if (!state.loading && state.points.isNotEmpty()) dataDays = dataDays + state.selectedDate
    }

    val points = state.points
    val playbackActive = playing || playPos > 0.01f
    val playPoint = if (playbackActive && points.size >= 2) {
        interpolatePoint(points, playPos)
    } else {
        null
    }

    // 回放：按帧推进一个浮点位置，再在相邻两点之间插值，蓝点是滑过去的而不是一格一格跳
    LaunchedEffect(playing, speedIdx, points) {
        if (!playing) return@LaunchedEffect
        if (points.size < 2) {
            playing = false
            return@LaunchedEffect
        }
        if (playPos >= points.lastIndex) playPos = 0f
        val multiplier = listOf(1f, 2f, 4f)[speedIdx.coerceIn(0, 2)]
        // 1x 下约 22 秒走完全程；4x 约 5.5 秒
        val perSecond = (points.size - 1) / 22f
        var lastFrame = withFrameNanos { it }
        while (playing) {
            val now = withFrameNanos { it }
            val dt = ((now - lastFrame) / 1_000_000_000f).coerceIn(0f, 0.2f)
            lastFrame = now
            playPos = (playPos + dt * perSecond * multiplier)
                .coerceAtMost(points.lastIndex.toFloat())
            if (playPos >= points.lastIndex - 0.001f) playing = false
        }
    }

    val rows = remember(state.stays, state.trips) { buildRows(state) }
    val dates = remember(state.dates) { state.dates.sortedDescending() }
    val distance = state.trips.sumOf { it.distanceM }

    BoxWithConstraints(Modifier.fillMaxSize().background(PageBg)) {
        val collapsed = maxHeight * 0.46f
        val expandedHeight = maxHeight * 0.82f
        val sheetHeight by animateDpAsState(
            if (expanded) expandedHeight else collapsed,
            tween(240),
            label = "trailSheet",
        )

        TrailMapView(
            points = points,
            stays = state.stays,
            selectedStayTs = selectedStayTs,
            playPoint = playPoint,
            satellite = satellite,
            controller = controller,
            onStayTap = { stay ->
                selectedStayTs = stay.arrivalTs
                expanded = false
                controller.centerOn(stay.lat, stay.lon, 17f)
            },
            modifier = Modifier
                .fillMaxWidth()
                .height((maxHeight - collapsed).coerceAtLeast(220.dp) + 14.dp),
        )

        // ---- 顶部浮层（规范 .tl-mapfull-top）：返回 + 日期胶囊 + 图层 / 全览 ----
        Row(
            Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            MapFab(onClick = onBack, contentDescription = "返回") {
                Icon(
                    TlIcons.Back,
                    contentDescription = null,
                    tint = Ink,
                    modifier = Modifier.size(18.dp),
                )
            }
            Row(
                Modifier
                    .glassSurface(PillShape, soft = true, shadowElevation = 2.dp)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (offline) Color(0xFF94A3B8) else BrandGreen),
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    "${TimeUtils.prettyDate(state.selectedDate)} · 轨迹",
                    style = TlType.pill,
                    color = Ink,
                )
            }
            Spacer(Modifier.weight(1f))
            MapFab(
                onClick = {
                    satellite = !satellite
                    val value = satellite
                    scope.launch { prefs.setMapSatellite(value) }
                },
                contentDescription = if (satellite) "切换标准图" else "切换卫星图",
            ) {
                Icon(
                    painterResource(R.drawable.ic_layers),
                    contentDescription = null,
                    tint = if (satellite) BrandBlue else Ink,
                    modifier = Modifier.size(18.dp),
                )
            }
            MapFab(onClick = { controller.fitAll() }, contentDescription = "全览轨迹") {
                Icon(
                    painterResource(R.drawable.ic_fullscreen),
                    contentDescription = null,
                    tint = Ink,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        // ---- 底部抽屉（玻璃面板） ----
        Surface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(sheetHeight),
            shape = SheetShape,
            color = Color(0xF4F6F8FB),
            shadowElevation = 16.dp,
        ) {
            Column(Modifier.fillMaxSize().navigationBarsPadding()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .height(22.dp)
                        .pointerInput(Unit) {
                            detectVerticalDragGestures { _, dragAmount ->
                                if (dragAmount < -18f) expanded = true
                                if (dragAmount > 18f) expanded = false
                            }
                        }
                        .clickable { expanded = !expanded },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .width(40.dp)
                            .height(4.dp)
                            .clip(CircleShape)
                            .background(Color(0xFFD5DCE6)),
                    )
                }

                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                ) {
                    // ---- 页头（规范 PanelHead 形态） ----
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("轨迹详情", style = TlType.panelTitle, color = Ink)
                            Text(
                                "位置轨迹 · 本地留存 ${dates.size} 天",
                                style = TlType.panelSub,
                                color = InkSoft,
                            )
                        }
                        Pill(chipDayLabel(state.selectedDate), tone = PillTone.Blue)
                    }

                    Spacer(Modifier.height(12.dp))

                    // ---- 日期 chips（规范 .tl-chip） ----
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        dates.forEach { date ->
                            val selected = date == state.selectedDate
                            Row(
                                Modifier
                                    .clip(PillShape)
                                    .then(
                                        if (selected) Modifier
                                            .background(Brush.linearGradient(listOf(BrandBlue, BrandSky)))
                                        else Modifier.glassSurface(PillShape, soft = true, shadowElevation = 2.dp),
                                    )
                                    .tapable { onSelectDate(date) }
                                    .padding(horizontal = 14.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (dataDays.contains(date) && !selected) {
                                    Box(
                                        Modifier.size(5.dp).clip(CircleShape).background(BrandBlue),
                                    )
                                    Spacer(Modifier.width(5.dp))
                                }
                                Text(
                                    chipDayLabel(date),
                                    style = TlType.pill.copy(fontWeight = FontWeight.Medium),
                                    color = if (selected) Color.White else InkSoft,
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    // ---- 数据（规范 .tl-stats4） ----
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatTile(
                            "移动距离",
                            if (distance > 0) String.format(java.util.Locale.US, "%.1f", distance / 1000.0) else "0.0",
                            unit = "km",
                            accent = BrandBlue,
                            modifier = Modifier.weight(1f),
                        )
                        StatTile(
                            "行程段数",
                            "${state.trips.size}",
                            unit = "段",
                            accent = BrandSky,
                            modifier = Modifier.weight(1f),
                        )
                        StatTile(
                            "停留处数",
                            "${state.stays.size}",
                            unit = "处",
                            accent = BrandGreen,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    Spacer(Modifier.height(12.dp))

                    // ---- 轨迹回放（规范 轨迹回放卡 + .tl-replay-bar） ----
                    TodayCard {
                        SectionTitle("轨迹回放", "沿当日路线重走一遍")
                        PlaybackBar(
                            playing = playing,
                            progress = playPos,
                            total = points.size,
                            speedIdx = speedIdx,
                            timeLabel = TimeUtils.timeLabel(playPoint?.ts ?: points.firstOrNull()?.ts ?: 0L),
                            onToggle = {
                                if (points.size >= 2) {
                                    if (playing) {
                                        playing = false
                                    } else {
                                        if (playPos >= points.lastIndex) playPos = 0f
                                        playing = true
                                    }
                                }
                            },
                            onSeek = {
                                playing = false
                                playPos = it.coerceIn(0f, points.lastIndex.coerceAtLeast(1).toFloat())
                            },
                            onSpeed = { speedIdx = it },
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            if (points.size < 2) "这天没有足够的定位点，无法回放"
                            else "${points.size} 个定位点 · 拖动轨道可跳转，倍速 1×/2×/4×",
                            style = TlType.secDesc,
                            color = InkFaint,
                        )
                    }

                    Spacer(Modifier.height(12.dp))

                    // ---- 图例 ----
                    TrailLegend()

                    if (offline) {
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(TlIcons.Alert, contentDescription = null, tint = BrandRed, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "没有新的位置信息 · $lastSeenLabel",
                                style = TlType.secDesc,
                                color = BrandRed,
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    // ---- 时间线（规范 .tl-tl-item：竖线 + 圆点 + 玻璃卡） ----
                    if (rows.isEmpty()) {
                        TodayCard {
                            EmptyState(
                                if (offline) "对方暂无轨迹数据" else "这天还没有足迹",
                                "对方开启共享后，定位点会自动生成行程与停留",
                                TlIcons.Clock,
                            )
                        }
                    } else {
                        Column(Modifier.padding(start = 6.dp)) {
                            rows.forEachIndexed { index, row ->
                                TrailRowItem(
                                    row = row,
                                    isLast = index == rows.lastIndex,
                                    selected = row is TrailRow.Stay && selectedStayTs == row.stay.arrivalTs,
                                    onClick = {
                                        expanded = false
                                        when (row) {
                                            is TrailRow.Stay -> {
                                                selectedStayTs = row.stay.arrivalTs
                                                controller.centerOn(row.stay.lat, row.stay.lon, 17f)
                                            }
                                            is TrailRow.Trip -> {
                                                selectedStayTs = null
                                                TrailGeometry.tripMidpoint(row.trip.polyline)?.let { mid ->
                                                    controller.centerOn(mid.first, mid.second, 16.5f)
                                                }
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    Text(
                        "交通方式按平均速度推断：步行 < 8km/h、骑行 < 20km/h、其余按驾车。",
                        style = TlType.foot,
                        color = InkFaint,
                    )
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }
}

/** 图例（规范 .tl-map-legend 的横排版）：轨迹 / 信号中断 / 停留范围 */
@Composable
private fun TrailLegend() {
    Row(
        Modifier
            .fillMaxWidth()
            .glassSurface(RoundedCornerShape(14.dp), soft = true, shadowElevation = 2.dp)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(14.dp).height(3.dp).clip(CircleShape).background(BrandBlue))
            Spacer(Modifier.width(5.dp))
            Text("轨迹", style = TlType.foot, color = InkSoft)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("···", style = TlType.foot, color = Color(0xFF94A3B8))
            Spacer(Modifier.width(3.dp))
            Text("信号中断", style = TlType.foot, color = InkSoft)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(9.dp)
                    .clip(PillShape)
                    .background(BrandBlue.copy(alpha = 0.16f))
                    .border(1.dp, BrandBlue.copy(alpha = 0.35f), PillShape),
            )
            Spacer(Modifier.width(5.dp))
            Text("停留范围", style = TlType.foot, color = InkSoft)
        }
    }
}

/**
 * 时间线一行（规范 `.tl-tl-item`）：左侧圆点 + 玻璃卡。
 * 停留 = 天青点，行程 = 蓝点，选中时卡边更实。
 */
@Composable
private fun TrailRowItem(
    row: TrailRow,
    isLast: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().padding(bottom = if (isLast) 0.dp else 12.dp)) {
        // 圆点 + 竖线
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(24.dp)) {
            Box(
                Modifier
                    .padding(top = 13.dp)
                    .size(13.dp)
                    .clip(CircleShape)
                    .background(Color.White)
                    .border(
                        3.dp,
                        if (row is TrailRow.Stay) BrandSky else BrandBlue,
                        CircleShape,
                    ),
            )
            if (!isLast) {
                Box(
                    Modifier
                        .padding(top = 3.dp)
                        .width(2.5.dp)
                        .height(46.dp)
                        .clip(CircleShape)
                        .background(Color(0x6693C5FD)),
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(
            Modifier
                .weight(1f)
                .clip(RoundedCornerShape(16.dp))
                .glassSurface(
                    RoundedCornerShape(16.dp),
                    soft = true,
                    shadowElevation = if (selected) 6.dp else 2.dp,
                    fillTop = if (selected) 0.9f else 0.72f,
                    fillBottom = if (selected) 0.62f else 0.46f,
                )
                .tapable(onClick)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            when (row) {
                is TrailRow.Stay -> {
                    val stay = row.stay
                    val minutes = ((stay.departureTs - stay.arrivalTs) / 60_000L).coerceAtLeast(0L)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(TlIcons.Pin, contentDescription = null, tint = BrandSky, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "停留 ${compactMinutes(minutes)}",
                            style = TlType.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                            color = Ink,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                        )
                        Text(
                            "${TimeUtils.timeLabel(stay.arrivalTs)} – ${TimeUtils.timeLabel(stay.departureTs)}",
                            style = TlType.foot,
                            color = InkFaint,
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(
                        stay.address.ifBlank {
                            if (stay.radiusM > 0) "停留范围约 ${stay.radiusM.toInt()} m" else "位置已记录"
                        },
                        style = TlType.secDesc,
                        color = InkSoft,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                is TrailRow.Trip -> {
                    val trip = row.trip
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            when (trip.mode) {
                                "walking" -> TlIcons.Walk
                                "cycling" -> TlIcons.Activity
                                else -> TlIcons.Locate
                            },
                            contentDescription = null,
                            tint = BrandBlue,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            GeoUtils.modeLabel(trip.mode),
                            style = TlType.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                            color = Ink,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "${GeoUtils.formatDistance(trip.distanceM)} · ${compactMinutes(trip.durationMs / 60_000L)}",
                            style = TlType.secDesc,
                            color = InkSoft,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                        )
                        Text(
                            "${TimeUtils.timeLabel(trip.startTs)} – ${TimeUtils.timeLabel(trip.endTs)}",
                            style = TlType.foot,
                            color = InkFaint,
                        )
                    }
                }
            }
        }
    }
}

/** 在相邻两个定位点之间线性插值，回放时蓝点才是滑过去的，而不是一格一格跳 */
private fun interpolatePoint(points: List<PointDto>, pos: Float): PointDto {
    val clamped = pos.coerceIn(0f, points.lastIndex.toFloat())
    val index = floor(clamped).toInt().coerceIn(0, points.lastIndex - 1)
    val fraction = clamped - index
    val a = points[index]
    val b = points[index + 1]
    return PointDto(
        ts = (a.ts + (b.ts - a.ts) * fraction).toLong(),
        lat = a.lat + (b.lat - a.lat) * fraction,
        lon = a.lon + (b.lon - a.lon) * fraction,
        accuracy = a.accuracy,
        moving = true,
    )
}

/**
 * 回放控制条（规范 `.tl-replay-bar`）：白玻璃条 + 30dp 渐变圆钮 + 4dp 进度轨道 + 1×/2×/4× 胶囊。
 */
@Composable
private fun PlaybackBar(
    playing: Boolean,
    progress: Float,
    total: Int,
    speedIdx: Int,
    timeLabel: String,
    onToggle: () -> Unit,
    onSeek: (Float) -> Unit,
    onSpeed: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .fillMaxWidth()
            .glassSurface(RoundedCornerShape(14.dp), shadowElevation = 4.dp),
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // .tl-replay-btn：30dp 圆，蓝→天青渐变，白色图标
            Box(
                Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(Brush.linearGradient(listOf(BrandBlue, BrandSky)))
                    .clickable(onClick = onToggle),
                contentAlignment = Alignment.Center,
            ) {
                if (playing) {
                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        Box(Modifier.width(3.dp).height(11.dp).background(Color.White, CircleShape))
                        Box(Modifier.width(3.dp).height(11.dp).background(Color.White, CircleShape))
                    }
                } else {
                    Icon(
                        TlIcons.Play,
                        contentDescription = "播放",
                        tint = Color.White,
                        modifier = Modifier.size(13.dp),
                    )
                }
            }

            // .tl-replay-track：4dp 轨道，渐变已播段 + 白底蓝边圆点，点按/拖动都可 seek
            val range = (total - 1).coerceAtLeast(1).toFloat()
            BoxWithConstraints(
                Modifier
                    .weight(1f)
                    .height(20.dp)
                    .pointerInput(range) {
                        detectTapGestures { offset ->
                            onSeek(((offset.x / size.width.toFloat()) * range).coerceIn(0f, range))
                        }
                    }
                    // 两个手势不能写在同一个 pointerInput 里：detect* 各自死循环，
                    // 第二个永远不会注册。拖动 seek 单独开一个。
                    .pointerInput(range) {
                        detectHorizontalDragGestures { change, _ ->
                            change.consume()
                            onSeek(((change.position.x / size.width.toFloat()) * range).coerceIn(0f, range))
                        }
                    },
            ) {
                val frac = (progress / range).coerceIn(0f, 1f)
                val trackW = maxWidth
                Box(
                    Modifier
                        .align(Alignment.CenterStart)
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(Color(0x140F172A)),
                )
                Box(
                    Modifier
                        .align(Alignment.CenterStart)
                        .fillMaxWidth(frac)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(Brush.horizontalGradient(listOf(BrandBlue, BrandSky))),
                )
                Box(
                    Modifier
                        .align(Alignment.CenterStart)
                        .offset(x = trackW * frac - 5.dp)
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(Color.White)
                        .border(2.5.dp, BrandBlue, CircleShape),
                )
            }

            // .tl-speed：1×/2×/4×，选中蓝→天青渐变白字
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                listOf("1×", "2×", "4×").forEachIndexed { i, label ->
                    val selected = i == speedIdx
                    Text(
                        label,
                        style = TlType.secDesc.copy(
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = if (selected) Color.White else InkSoft,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(
                                if (selected) Brush.linearGradient(listOf(BrandBlue, BrandSky))
                                else Brush.horizontalGradient(listOf(Color(0x140F172A), Color(0x140F172A))),
                            )
                            .clickable { onSpeed(i) }
                            .padding(horizontal = 7.dp, vertical = 4.dp),
                    )
                }
            }
        }
    }
}
