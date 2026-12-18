package com.todaylink.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.todaylink.app.BuildConfig
import com.todaylink.app.core.AppPrefs
import com.todaylink.app.core.GeoUtils
import com.todaylink.app.core.TimeUtils
import com.todaylink.app.track.LocationTiers
import com.todaylink.app.ui.glass.GlassNavBarBottomSpace
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.theme.BrandAmber
import com.todaylink.app.ui.theme.BrandAmberInk
import com.todaylink.app.ui.theme.BrandAmberSoft
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandBlueInk
import com.todaylink.app.ui.theme.BrandBlueSoft
import com.todaylink.app.ui.theme.BrandGreen
import com.todaylink.app.ui.theme.BrandGreenInk
import com.todaylink.app.ui.theme.BrandGreenSoft
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.BrandRedSoft
import com.todaylink.app.ui.theme.BrandSky
import com.todaylink.app.ui.theme.BrandSkyInk
import com.todaylink.app.ui.theme.BrandSkySoft
import com.todaylink.app.ui.theme.BrandViolet
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.LineSoft
import com.todaylink.app.ui.theme.Motion
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.Radius
import com.todaylink.app.ui.theme.TlType
import com.todaylink.app.vm.HistoryUiState
import com.todaylink.app.vm.MainUiState
import com.todaylink.app.vm.PartnerState
import kotlinx.coroutines.launch

/**
 * 首页（设计规范 HomeScreen）。
 *
 * 版面顺序：页头 → 共享开关 → 权限告警 → 定位质量 → 地图 →
 * 对方设备（2×2）→ 备忘录 → 我的今日活动（4 格）→ 我的位置（3 行）→
 * 时间轴 → 操作记录 → 页脚。1.1.0 起不再显示「使用时长」圆环。
 *
 * 和上一版的区别都在「信息密度」上，不是在功能上：
 * - 原来「双方距离」独占一张卡（36sp 大数字 + 精度 + 状态徽标 + 图例），
 *   占了将近半屏，但它只是一个数。设计规范把距离收到地图右上角的小胶囊里，
 *   卡位让给「设备 / 活动 / 位置」三张真正有内容的卡。
 * - 原来操作记录只有一行摘要，设计规范是两行迷你列表（今日开关机 / 累计使用），
 *   一眼能看出有没有变化。
 */
@Composable
fun HomeScreen(
    state: MainUiState,
    historyState: HistoryUiState,
    myAvatar: String,
    /** 共享查看设备：顶部加一条只读提示 */
    readOnly: Boolean = false,
    myName: String,
    /** 当前定位档位与精准寻找开关：首页共享文案直接读同一份规格，避免与设置页漂移 */
    locationMode: String = "balanced",
    seekPrecision: Boolean = false,
    onToggleTracking: (Boolean) -> Unit,
    onOpenPermissions: () -> Unit,
    onOpenMap: () -> Unit,
    onOpenProfile: () -> Unit,
    onSelectDate: (String) -> Unit,
    onRefreshHistory: () -> Unit,
    onOpenTimeline: () -> Unit,
    onOpenDevice: () -> Unit,
    onOpenOperations: () -> Unit,
    onEnsureService: () -> Unit,
    onStartForegroundFix: () -> Unit,
    onStopForegroundFix: () -> Unit,
    /* ── 1.1.0：备忘录卡（紧贴「我的今日活动」上方） ── */
    memos: List<com.todaylink.app.data.MemoEntity> = emptyList(),
    onOpenMemo: () -> Unit = {},
    /** 用系统健康 App 补全今日步数（已授权→直接回灌；未授权→先去授权） */
    onBackfillSteps: () -> Unit = {},
) {
    val tierSpec = LocationTiers.of(locationMode)
    val sharingText = if (seekPrecision) "精准寻找 · 5 秒 / 3 米" else tierSpec.shortText
    // 首页可见时仍然拉一次数据：实时通道挂着但列表要重连后同步
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    onEnsureService()
                    onStartForegroundFix()
                }
                Lifecycle.Event.ON_PAUSE -> onStopForegroundFix()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            onStopForegroundFix()
        }
    }

    val context = LocalContext.current
    // 无地图 Key 的轻量包不包含任何定位 UI；完整包才会渲染共享开关/地图/定位卡片/时间轴
    val mapEnabled = BuildConfig.HAS_MAP
    val p = state.permissions
    val needsPermission = !p.fineLocation || !p.locationEnabled
    val backgroundMissing = p.fineLocation && !p.backgroundLocation
    val own = state.ownPoint
    val partner = state.partnerPoint

    // 不用 LazyColumn：高德 MapView 被回收重建会黑一下、重新加载瓦片
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(
                start = 16.dp,
                end = 16.dp,
                top = 12.dp,
                bottom = 16.dp + GlassNavBarBottomSpace(),
            ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        /* ── 页头 ── */
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f)) {
                Text(if (mapEnabled) "位置" else "首页", style = TlType.head, color = Ink)
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(6.dp)
                            .clip(PillShape)
                            .background(
                                if (state.partnerState == PartnerState.Online || state.partnerState == PartnerState.Moving) {
                                    BrandGreen
                                } else {
                                    InkFaint
                                },
                            ),
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        buildString {
                            append("与 ")
                            append(state.partnerLabel)
                            append(if (mapEnabled) " 实时共享" else " 保持连接")
                            when (state.partnerState) {
                                PartnerState.Stale -> append(" · 网络不稳")
                                PartnerState.Offline -> append(" · 对方离线")
                                else -> Unit
                            }
                        },
                        style = TlType.headSub,
                        color = InkSoft,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            HomeAvatarButton(
                avatarBase64 = myAvatar,
                name = myName,
                onClick = onOpenProfile,
            )
        }

        if (readOnly) ReadOnlyDeviceBanner()

        /* ── 共享开关（仅完整地图包） ── */
        if (mapEnabled) {
        TodayCard(contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            if (state.trackingEnabled) {
                                Brush.linearGradient(listOf(BrandBlue, BrandSky))
                            } else {
                                Brush.linearGradient(listOf(Color(0xFF94A3B8), Color(0xFFCBD5E1)))
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (state.trackingEnabled) TlIcons.Place else TlIcons.Clock,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(19.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        if (state.trackingEnabled) "正在共享位置" else "已暂停共享",
                        style = TlType.rowTitle.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                        color = Ink,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        if (state.trackingEnabled) "对方可以看到你的实时位置 · $sharingText" else "对方看不到你的实时位置",
                        style = TlType.secDesc,
                        color = InkSoft,
                        maxLines = 2,
                    )
                }
                Spacer(Modifier.width(10.dp))
                TlSwitch(checked = state.trackingEnabled, onCheckedChange = onToggleTracking)
            }
            if (state.error != null) {
                Spacer(Modifier.height(8.dp))
                Text(state.error, style = TlType.secDesc, color = BrandRed)
            }
        }
        }

        /* ── 权限告警（仅完整地图包） ── */
        if (mapEnabled) {
        AnimatedVisibility(
            visible = needsPermission || backgroundMissing,
            enter = fadeIn(tween(Motion.DurationFast)) +
                expandVertically(tween(Motion.DurationBase, easing = Motion.EnterEasing)),
            exit = fadeOut(tween(Motion.DurationFast)) +
                shrinkVertically(tween(Motion.DurationFast, easing = Motion.ExitEasing)),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(17.dp))
                    .background(
                        Brush.linearGradient(listOf(Color(0xE6FFFBEB), Color(0xA6FEF3C7))),
                    )
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    TlIcons.Alert,
                    contentDescription = null,
                    tint = BrandAmberInk,
                    modifier = Modifier.size(19.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        if (needsPermission) "缺少定位权限" else "缺少后台定位权限",
                        style = TlType.info.copy(fontWeight = FontWeight.SemiBold),
                        color = Color(0xFF92400E),
                    )
                    Text(
                        if (needsPermission) "不开定位就拿不到位置，对方也看不到你" else "息屏后轨迹会出现断点，建议授权「始终允许」",
                        style = TlType.secDesc,
                        color = BrandAmberInk,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Row(
                    Modifier
                        .clip(PillShape)
                        .background(Color(0xA6FFFFFF))
                        .tapable(onOpenPermissions)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("去设置", style = TlType.pill, color = BrandAmberInk)
                    Icon(
                        TodayChevron,
                        contentDescription = null,
                        tint = BrandAmberInk,
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
        }
        }

        /* ── 定位质量与地图（仅完整地图包） ── */
        if (mapEnabled) {
        QualityStrip(
            ownAccuracy = own?.accuracy,
            partnerAccuracy = partner?.accuracy,
            stale = state.partnerState,
            distanceM = state.distanceM,
        )

        if (!state.partnerPermissions.location) {
            TodayCard {
                EmptyState(
                    "对方未授权定位",
                    "${state.partnerLabel} 可在「配对」页开启定位共享",
                    TlIcons.Place,
                )
            }
        } else {
            FeatureHomeMapSection(
                partnerName = state.partnerLabel,
                partnerLat = partner?.lat,
                partnerLon = partner?.lon,
                partnerAccuracy = partner?.accuracy ?: 0f,
                ownLat = own?.lat,
                ownLon = own?.lon,
                ownAccuracy = own?.accuracy ?: 0f,
                ownAvatar = myAvatar,
                ownInitial = myName,
                partnerAvatar = state.partnerAvatar,
                distanceM = state.distanceM,
                onExpand = onOpenMap,
            )
        }
        }

        /* ── 对方设备（规范 .tl-devgrid 2×2） ── */
        TodayCard {
            SectionTitle(
                title = "对方设备",
                subtitle = state.device?.let { "${it.model.ifBlank { it.deviceName }} · ${TimeUtils.timeLabel(it.ts)}" }
                    ?: "等待对方上报",
                trailing = {
                    SectionAction("详情", onOpenDevice)
                },
            )
            val device = state.device
            if (device == null || !state.partnerPermissions.device) {
                EmptyState(
                    "对方未授权设备状态",
                    "${state.partnerLabel} 可在「配对」页开启共享",
                    TlIcons.Storage,
                )
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DeviceTile(
                        icon = if (device.charging) TlIcons.Bolt else TlIcons.Battery,
                        iconTint = BrandGreenInk,
                        iconBg = Color(0xE6D1FAE5),
                        label = if (device.charging) "电量 · 充电中" else "电量",
                        value = if (device.battery >= 0) "${device.battery}" else "—",
                        unit = if (device.battery >= 0) "%" else null,
                        modifier = Modifier.weight(1f),
                    )
                    DeviceTile(
                        icon = if (device.network == "wifi") TlIcons.Wifi else TlIcons.Cellular,
                        iconTint = BrandSkyInk,
                        iconBg = Color(0xE6E0F2FE),
                        label = "网络",
                        value = GeoUtils.networkLabel(device.network),
                        modifier = Modifier.weight(1f),
                        valueSize = 12.5.sp,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DeviceTile(
                        icon = TlIcons.Storage,
                        iconTint = BrandViolet,
                        iconBg = Color(0xE6EDE9FE),
                        label = "剩余存储",
                        value = GeoUtils.formatBytes(device.storageFreeBytes),
                        modifier = Modifier.weight(1f),
                    )
                    DeviceTile(
                        icon = TlIcons.Locate,
                        iconTint = BrandAmberInk,
                        iconBg = Color(0xD9FEF3C7),
                        label = "今日 / 本月流量",
                        value = GeoUtils.formatBytes(device.dataTodayBytes),
                        unit = "/ ${GeoUtils.formatBytes(device.dataMonthBytes)}",
                        modifier = Modifier.weight(1f),
                        valueSize = 11.5.sp,
                    )
                }
                val age = state.now - device.ts
                if (age > 120_000L) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "手机状态更新于 ${TimeUtils.timeLabel(device.ts)} · 数据可能滞后",
                        style = TlType.secDesc,
                        color = BrandRed,
                    )
                }
            }
        }

        /* ── 备忘录（1.1.0）：放在「我的今日活动」正上方 ── */
        MemoHomeCard(memos = memos, onClick = onOpenMemo)

        /* ── 我的今日活动（规范 .tl-stats4） ── */
        TodayCard {
            // 副标题把口径摊开：数字来自系统计步器，用户可以直接和自带健康 App 对一遍
            SectionTitle(
                "我的今日活动",
                when {
                    state.myStepsToday > 0 && !BuildConfig.HAS_MAP ->
                        "系统计步 ${state.myStepsToday} 步 · 0.75 m/步 · 本地计算同步"
                    state.myStepsToday > 0 -> "系统计步 ${state.myStepsToday} 步 · 0.75 m/步"
                    !BuildConfig.HAS_MAP -> "系统计步 · 本地计算移动距离 · 不记录定位"
                    else -> "仅统计主设备上报的点"
                },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatTile(
                    "今日移动",
                    "%.1f".format(state.myDistanceM / 1000.0),
                    unit = "km",
                    accent = BrandBlue,
                    modifier = Modifier.weight(1f),
                )
                if (BuildConfig.HAS_MAP) {
                    StatTile(
                        "行程",
                        "${state.myTripCount}",
                        unit = "段",
                        accent = BrandViolet,
                        modifier = Modifier.weight(1f),
                    )
                    StatTile(
                        "停留",
                        "${state.myStayCount}",
                        unit = "处",
                        accent = BrandGreen,
                        modifier = Modifier.weight(1f),
                    )
                    StatTile(
                        "我的精度",
                        if (own != null && own.accuracy > 0) "${own.accuracy.toInt()}" else "—",
                        unit = "m",
                        accent = BrandSky,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    // 无定位构建：不展示依赖坐标的行程 / 停留 / 精度，只展示本地计步结果
                    StatTile(
                        "今日步数",
                        "${state.myStepsToday}",
                        unit = "步",
                        accent = BrandGreen,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            // 升包后「今日移动」还停在 App 启动那刻：用系统健康 App 的今日步数一键补齐。
            // Health Connect 不可用（部分定制 ROM 没预置）时整条入口不出现。
            if (state.hcAvailable) {
                Spacer(Modifier.height(10.dp))
                // 已补齐 / 系统健康没数据：都不再给可点的入口，点进去只会看到「取消授权」或反复失败
                val settled = state.hcSeededToday || state.hcNoData
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(if (settled) Modifier else Modifier.clickable { onBackfillSteps() }),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        TlIcons.Activity,
                        contentDescription = null,
                        tint = if (settled) InkFaint else BrandGreen,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        when {
                            state.hcSeededToday -> "今日步数已按系统健康数据补齐"
                            state.hcNoData -> "系统健康未提供步数"
                            state.hcGranted -> "已连接健康数据，点击同步今日步数"
                            else -> "授权健康数据，补全今日步数"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (settled) InkFaint else BrandGreen,
                    )
                }
                state.hcSyncNote?.let { note ->
                    Spacer(Modifier.height(4.dp))
                    Text(
                        note,
                        style = MaterialTheme.typography.labelSmall,
                        color = InkFaint,
                    )
                }
            }
        }

        /* ── 我的位置（仅完整地图包） ── */
        if (mapEnabled) {
        TodayCard {
            SectionTitle("我的位置", "逆地理 · 主设备")
            if (own == null) {
                EmptyState("还没有定位数据", "开启共享并到室外/窗边等待定位", TlIcons.Locate)
            } else {
                val ctx = LocalContext.current
                var address by remember(own.lat, own.lon) { mutableStateOf("") }
                LaunchedEffect(own.lat, own.lon) {
                    address = runCatching {
                        val (gLat, gLon) = GeoUtils.wgs84ToGcj02(own.lat, own.lon)
                        AddressResolver.reverse(ctx, gLat, gLon)
                    }.getOrDefault("")
                }
                InfoRow(
                    "地址",
                    address.ifBlank { "坐标 ${GeoUtils.formatCoord(own.lat, own.lon)}" },
                    textual = true,
                )
                InfoRow("精度", "${own.accuracy.toInt()} 米")
                InfoRow("定位来源", GeoUtils.providerLabel(own.provider), textual = true)
                InfoRow("更新时间", TimeUtils.timeLabel(own.ts), textual = true, last = true)
            }
        }
        }

        /* ── 时间轴（仅完整地图包） ── */
        if (mapEnabled) {
        PressableCard(onClick = onOpenTimeline) {
            SectionTitle(
                title = "时间轴",
                subtitle = "今日行程与停留",
                trailing = { SectionAction("全部", onOpenTimeline) },
            )
            val entries = remember(historyState.trips, historyState.stays) {
                buildMiniEntries(historyState)
            }
            if (entries.isEmpty()) {
                Text(
                    if (historyState.loading) "正在读取今日行程…" else "今天还没有行程记录",
                    style = TlType.secDesc,
                    color = InkFaint,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            } else {
                entries.forEachIndexed { index, e ->
                    MiniRow(
                        time = e.time,
                        icon = e.icon,
                        text = e.title,
                        trailing = e.detail,
                        iconTint = e.tint,
                        last = index == entries.lastIndex,
                    )
                }
            }
        }
        }

        /* ── 操作记录（规范两行迷你列表） ── */
        PressableCard(onClick = onOpenOperations) {
            SectionTitle(
                title = "操作记录",
                subtitle = "对方手机上报",
                trailing = { SectionAction("全部", onOpenOperations) },
            )
            if (state.partnerState == PartnerState.Offline && state.partnerEvents.isEmpty()) {
                Text(
                    "对方已断开，暂时拿不到操作记录",
                    style = TlType.secDesc,
                    color = InkFaint,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            } else {
                val events = state.partnerEvents
                val boot = events.count { it.type == "boot" }
                val shutdown = events.count { it.type == "shutdown" }
                val switches = events.count { it.type == "app_open" || it.type == "app_close" }
                MiniRow(
                    time = "今日",
                    icon = TlIcons.Bolt,
                    text = "开机 $boot 次 · 关机 $shutdown 次",
                    trailing = "应用切换 $switches 段",
                    iconTint = BrandBlue,
                )
                MiniRow(
                    time = "累计",
                    icon = TlIcons.Clock,
                    text = if (events.isEmpty()) "还没有记录" else "共 ${events.size} 条事件",
                    trailing = "更新于 ${state.lastUpdateLabel}",
                    iconTint = BrandSky,
                    last = true,
                )
            }
        }

        Text(
            if (mapEnabled) "共享档位 $sharingText\n手机状态每分钟刷新 · 使用统计每 15 分钟刷新一次"
            else "手机状态每分钟刷新 · 使用统计每 15 分钟刷新一次",
            style = TlType.foot,
            color = InkFaint,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
        )
    }
}

/** 时间轴迷你行：三要素（时间 / 图标 / 文案 / 右侧摘要） */
private data class MiniEntry(
    val time: String,
    val title: String,
    val detail: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val tint: Color,
)

private fun buildMiniEntries(history: HistoryUiState): List<MiniEntry> {
    val items = mutableListOf<Pair<Long, MiniEntry>>()
    history.stays.forEach { stay ->
        items += stay.arrivalTs to MiniEntry(
            time = TimeUtils.timeLabel(stay.arrivalTs),
            title = stay.address.ifBlank { "停留" },
            detail = TimeUtils.durationCn((stay.departureTs - stay.arrivalTs).coerceAtLeast(0L)),
            icon = TlIcons.Place,
            tint = BrandSky,
        )
    }
    history.trips.forEach { trip ->
        items += trip.startTs to MiniEntry(
            time = TimeUtils.timeLabel(trip.startTs),
            title = "${GeoUtils.modeLabel(trip.mode)} ${GeoUtils.formatDistance(trip.distanceM)}",
            detail = TimeUtils.durationCn(trip.durationMs),
            icon = TlIcons.Walk,
            tint = BrandBlue,
        )
    }
    return items.sortedByDescending { it.first }.take(3).map { it.second }
}

/**
 * 定位质量条（规范 `.tl-q-strip`）。
 *
 * 只展示**实测到的**三个量：我方精度、对方精度、对方数据新鲜度。
 * 设计规范里那个覆盖率圆环需要服务端窗口覆盖率（/api/locations/quality），
 * Android 端还没接 —— 这里不拿别的东西冒充百分比，等接口接上再补圆环。
 */
@Composable
private fun QualityStrip(
    ownAccuracy: Float?,
    partnerAccuracy: Float?,
    stale: PartnerState,
    distanceM: Double? = null,
) {
    val (label, tint, bg) = when {
        stale == PartnerState.Offline -> Triple("对方失联 · 只有最后位置", BrandRed, BrandRedSoft)
        partnerAccuracy == null -> Triple("等待对方首个定位点", InkSoft, BrandSkySoft)
        partnerAccuracy > 100f -> Triple("对方定位精度较差", BrandAmberInk, BrandAmberSoft)
        else -> Triple("定位质量正常", BrandGreenInk, BrandGreenSoft)
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(
                Brush.linearGradient(listOf(Color(0xEBFFFFFF), Color(0xA6F1F5F9))),
            )
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(34.dp).clip(RoundedCornerShape(12.dp)).background(bg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(TlIcons.Locate, contentDescription = null, tint = tint, modifier = Modifier.size(17.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(label, style = TlType.info.copy(fontWeight = FontWeight.SemiBold), color = Ink)
            Spacer(Modifier.height(3.dp))
            Text(
                buildString {
                    // 距离：<1km 精确到米，≥1km 精确到百米级（distanceText 已按此规则取整）
                    if (distanceM != null && stale != PartnerState.Offline) {
                        append("相距 ")
                        append(distanceText(distanceM))
                        append(" · ")
                    }
                    append("我的精度 ")
                    append(ownAccuracy?.let { "${it.toInt()} m" } ?: "—")
                    append(" · 对方精度 ")
                    append(partnerAccuracy?.let { "${it.toInt()} m" } ?: "—")
                },
                style = TlType.secDesc,
                color = InkSoft,
            )
        }
    }
}

/**
 * 对方状态徽标：四种状态一套配色。
 * 用「浅底 + 深字」而不是纯色块，因为它是状态描述，不该比内容本身更抢眼。
 */
@Composable
fun PartnerStateBadge(state: PartnerState) {
    val tone = when (state) {
        PartnerState.Online -> PillTone.Green
        PartnerState.Moving -> PillTone.Blue
        PartnerState.Stale -> PillTone.Amber
        PartnerState.Offline -> PillTone.Red
    }
    Pill(state.label, tone = tone, dot = true)
}

/** 保留给旧调用点：共享状态胶囊 */
@Composable
fun ShareBadge(enabled: Boolean) {
    Pill(if (enabled) "共享中" else "已暂停", tone = if (enabled) PillTone.Green else PillTone.Amber)
}

/** 首页空态卡（对方未授权等） */
@Composable
private fun PlaceholderCard(title: String, hint: String) {
    TodayCard { EmptyState(title, hint) }
}

/** 分隔线，页面里需要更明显的分组时用 */
@Composable
fun HairLine(color: Color = LineSoft) {
    Box(Modifier.fillMaxWidth().height(1.dp).background(color).padding(vertical = 0.dp))
}

/** 顶部留白提示（加载中） */
@Composable
fun LoadingRow(text: String = "加载中…") {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 16.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = BrandBlue)
        Spacer(Modifier.width(8.dp))
        Text(text, style = TlType.secDesc, color = InkSoft)
    }
}
