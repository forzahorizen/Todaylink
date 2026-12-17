package com.todaylink.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.todaylink.app.core.GeoUtils
import com.todaylink.app.core.TimeUtils
import com.todaylink.app.ui.glass.GlassNavBarBottomSpace
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.glass.glassSurface
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandBlueInk
import com.todaylink.app.ui.theme.BrandGreen
import com.todaylink.app.ui.theme.BrandGreenInk
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.BrandRedInk
import com.todaylink.app.ui.theme.BrandSky
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.Radius
import com.todaylink.app.ui.theme.TlType
import com.todaylink.app.vm.ReportUiState

/**
 * 报告页（设计规范 ReportScreen）。
 *
 * 版面：页头（标题 + 右上刷新圆钮）→ 日期切换（← 日期 →）→ 设备状态（信息行）→
 * 屏幕使用（大数字 + 分应用横条）→ 通话统计（三宫格）→ 页脚。
 *
 * 和上一版的差别：
 * - 日期从卡片里的 IconButton 换成设计规范的 32dp 圆形玻璃钮，不再占一整张卡；
 * - 设备状态从三格统计块改回信息行 —— 这几项是「读数」，不是「指标」，
 *   横排三格会把「剩余存储 187 GB」挤成两行；
 * - 分应用从「文字 + 进度条」改成设计规范的「字母色块 + 名称 + 条 + 时长」，
 *   一屏能看 6 个应用而不是 4 个。
 */
@Composable
fun ReportScreen(state: ReportUiState, onShiftDate: (Long) -> Unit, onRefresh: () -> Unit) {
    LaunchedEffect(Unit) { onRefresh() }

    val overview = state.overview
    /** 设备状态是实时读数，没有历史版本，所以只在今天展示 */
    val isToday = state.date == TimeUtils.today()
    var spinKey by remember { mutableStateOf(0) }
    // 「全部应用」浮层：报告卡片只列前 6 个，剩下的在这里看全
    var allApps by remember { mutableStateOf<List<com.todaylink.app.net.AppUsageDto>>(emptyList()) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = 12.dp,
            bottom = 16.dp + GlassNavBarBottomSpace(),
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        /* ── 页头 ── */
        item {
            Row(verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f)) {
                    Text("报告", style = TlType.head, color = Ink)
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            TlIcons.Report,
                            contentDescription = null,
                            tint = InkSoft,
                            modifier = Modifier.size(13.dp),
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            "对方手机 · 每 15 分钟统计",
                            style = TlType.headSub,
                            color = InkSoft,
                        )
                    }
                }
                Box(
                    Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .glassSurface(shape = CircleShape, shadowElevation = 4.dp, fillTop = 0.72f, fillBottom = 0.46f)
                        .tapable {
                            spinKey++
                            onRefresh()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(TlIcons.Refresh, contentDescription = "刷新", tint = InkSoft, modifier = Modifier.size(16.dp))
                }
            }
        }

        /* ── 日期切换（规范 .tl-datebar） ── */
        item {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                DateStepButton(TlIcons.ArrowLeft, enabled = true) { onShiftDate(-1) }
                Text(
                    if (state.date == TimeUtils.today()) "今天" else TimeUtils.prettyDate(state.date),
                    style = TlType.info.copy(fontWeight = FontWeight.Bold, fontSize = 15.sp),
                    color = Ink,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.width(112.dp),
                )
                DateStepButton(TlIcons.Chevron, enabled = state.date < TimeUtils.today()) { onShiftDate(1) }
            }
        }

        state.error?.let { error ->
            item { Text(error, style = TlType.secDesc, color = BrandRed) }
        }

        /* ── 设备状态（仅今日） ── */
        /*
         * 1.4.0：设备状态只在「今天」出现。
         *
         * 电量、网络、流量是**此刻读数**，没有历史版本 —— 翻到昨天还显示一张
         * 「今日流量」卡片，会让人以为那是昨天的数据，其实它是刚采的实时值。
         * 往日的报告只留真正按天聚合的内容：屏幕使用、通话统计。
         */
        if (isToday) {
            item {
                TodayCard {
                    SectionTitle("设备状态", "每分钟刷新")
                    val device = overview?.device
                    if (overview == null || !overview.permissions.device || device == null) {
                        EmptyState("对方未授权设备状态", "未授权的一类不会出现在这里", TlIcons.Phone)
                    } else {
                        InfoRow("电量", if (device.battery >= 0) "${device.battery}%" else "—")
                        InfoRow("网络", GeoUtils.networkLabel(device.network), textual = true)
                        InfoRow(
                            "剩余存储",
                            buildString {
                                append(GeoUtils.formatBytes(device.storageFreeBytes))
                                if (device.storageTotalBytes > 0) {
                                    append(" / ")
                                    append(GeoUtils.formatBytes(device.storageTotalBytes))
                                }
                            },
                        )
                        InfoRow("今日流量", GeoUtils.formatBytes(device.dataTodayBytes))
                        InfoRow("本月流量", GeoUtils.formatBytes(device.dataMonthBytes), last = true)
                        if (device.charging) {
                            Spacer(Modifier.height(8.dp))
                            Pill("充电中", tone = PillTone.Green, dot = true)
                        }
                    }
                }
            }
        }

        /* ── 今日活动（无定位构建：对方本地计步计算后上报的移动汇总） ── */
        if (isToday) {
            val mv = overview?.movement
            if (overview != null && overview.permissions.usage && mv != null && mv.steps > 0) {
                item {
                    TodayCard {
                        SectionTitle("今日活动", "对方本机计步计算 · 不含定位")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            StatTile(
                                "今日移动",
                                "%.1f".format(mv.distanceM / 1000.0),
                                unit = "km",
                                accent = BrandBlue,
                                modifier = Modifier.weight(1f),
                            )
                            StatTile(
                                "步数",
                                "${mv.steps}",
                                unit = "步",
                                accent = BrandGreen,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }

        /* ── 屏幕使用 ── */
        item {
            TodayCard {
                val usage = overview?.usage
                SectionTitle(
                    title = "屏幕使用",
                    subtitle = "使用情况访问权限",
                    trailing = if ((usage?.apps?.size ?: 0) > 6) {
                        {
                            SectionAction("全部 ${usage!!.apps.size} 个") {
                                allApps = usage.apps
                            }
                        }
                    } else {
                        null
                    },
                )
                /*
                 * 鸿蒙单独说清楚。
                 *
                 * 对方是鸿蒙设备时，分应用使用情况是「系统不给」，不是「对方没授权」。
                 * 两个原因混在一句「未授权」里，用户会一直让对方去开权限，永远开不出来。
                 */
                /*
                 * 1.4.0：平台判定多取一处来源。
                 *
                 * 原来只看 overview.device —— 那台设备没授权「设备状态」时它是 null，
                 * 于是鸿蒙设备会被当成普通安卓，落到「这天还没有分应用数据」，
                 * 用户会一直让对方去开权限，永远开不出来。
                 * devices 列表在部分授权组合下仍有值，两处都看。
                 */
                val harmony = sequenceOf(overview?.device, overview?.devices?.firstOrNull())
                    .any { it?.platform.equals("harmony", ignoreCase = true) }
                if (harmony) {
                    EmptyState(
                        "对方为鸿蒙系统无法抓取数据",
                        "鸿蒙不向第三方开放分应用使用情况，换安卓设备才能看到明细",
                        TlIcons.Screen,
                    )
                } else if (overview == null || !overview.permissions.usage || usage == null) {
                    EmptyState("对方未授权屏幕使用", "需要「使用情况访问」权限", TlIcons.Screen)
                } else {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Column {
                            Row(verticalAlignment = Alignment.Bottom) {
                                Text(
                                    "${usage.screenOnMs / 3600_000}",
                                    style = TlType.head.copy(fontSize = 34.sp),
                                    color = Ink,
                                )
                                Text("小时", style = TlType.statUnit, color = InkSoft, modifier = Modifier.padding(start = 4.dp, bottom = 5.dp))
                                Text(
                                    "%02d".format((usage.screenOnMs % 3600_000) / 60_000),
                                    style = TlType.head.copy(fontSize = 26.sp),
                                    color = Ink,
                                    modifier = Modifier.padding(start = 6.dp),
                                )
                                Text("分", style = TlType.statUnit, color = InkSoft, modifier = Modifier.padding(start = 2.dp, bottom = 5.dp))
                            }
                            Text("屏幕时长", style = TlType.statLabel, color = InkSoft)
                        }
                        Spacer(Modifier.weight(1f))
                        Column(horizontalAlignment = Alignment.End) {
                            Row(verticalAlignment = Alignment.Bottom) {
                                Text("${usage.unlockCount}", style = TlType.head.copy(fontSize = 26.sp), color = Ink)
                                Text("次", style = TlType.statUnit, color = InkSoft, modifier = Modifier.padding(start = 2.dp, bottom = 5.dp))
                            }
                            Text("解锁次数", style = TlType.statLabel, color = InkSoft)
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    if (usage.apps.isEmpty()) {
                        /*
                         * 屏幕时长有数、分应用为空，安卓多半是当天没怎么用手机；
                         * 鸿蒙则是系统根本不给这份数据 —— 两种要分开说，
                         * 否则用户会一直去翻「使用情况访问」权限。
                         */
                        if (harmony) {
                            EmptyState(
                                "对方为鸿蒙系统无法抓取数据",
                                "屏幕时长来自系统汇总，分应用明细鸿蒙不对外开放",
                            )
                        } else {
                            EmptyState("这天还没有分应用数据")
                        }
                    } else {
                        val max = (usage.apps.maxOfOrNull { it.totalMs } ?: 1L).coerceAtLeast(1L)
                        usage.apps.take(6).forEach { app ->
                            AppUsageRow(
                                name = app.appName.ifBlank { app.packageName.substringAfterLast('.') },
                                totalMs = app.totalMs,
                                maxMs = max,
                            )
                        }
                        // 设计规范要求：列表下面再给一个「全部使用软件详情」的入口
                        if (usage.apps.size > 6) {
                            Spacer(Modifier.height(6.dp))
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(com.todaylink.app.ui.theme.PillShape)
                                    .background(com.todaylink.app.ui.theme.BrandBlueSoft)
                                    .tapable { allApps = usage.apps }
                                    .padding(vertical = 9.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "查看全部 ${usage.apps.size} 个应用",
                                    style = TlType.secAction,
                                    color = com.todaylink.app.ui.theme.BrandBlue,
                                )
                                Spacer(Modifier.width(4.dp))
                                Icon(
                                    TlIcons.Chevron,
                                    contentDescription = null,
                                    tint = com.todaylink.app.ui.theme.BrandBlue,
                                    modifier = Modifier.size(13.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        /* ── 通话统计 ── */
        item {
            TodayCard {
                SectionTitle("通话统计", "不含号码与内容")
                val calls = overview?.calls
                if (overview == null || !overview.permissions.calls || calls == null) {
                    EmptyState("对方未授权通话统计", "需要通话记录权限；部分 ROM 可能限制读取", TlIcons.Phone)
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CallTile("来电", calls.incoming, BrandGreenInk, Modifier.weight(1f))
                        CallTile("去电", calls.outgoing, BrandBlueInk, Modifier.weight(1f))
                        CallTile("未接", calls.missed, BrandRedInk, Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(10.dp))
                    InfoRow("总通话时长", TimeUtils.humanDuration(calls.totalDurationMs), last = true)
                }
            }
        }

        item {
            Text(
                "数据均由对方手机上报，未授权的一类不会出现\n状态每分钟刷新 · 使用 / 通话统计每 15 分钟一次",
                style = TlType.foot,
                color = InkFaint,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            )
        }
    }

    // 「全部使用软件详情」：报告卡只列前 6 个，这里把当天所有应用一次列全
    if (allApps.isNotEmpty()) {
        UsageAllDialog(apps = allApps, onDismiss = { allApps = emptyList() })
    }
}

/**
 * 全部应用使用时长（按当天时长倒序）。
 *
 * 卡片里只放前 6 个是为了「一屏读完」，但用户要能查「那个 App 到底用了多久」，
 * 所以给一个全量列表 —— 条宽按当天最长的那条归一化，能一眼看出占比。
 */
@Composable
private fun UsageAllDialog(
    apps: List<com.todaylink.app.net.AppUsageDto>,
    onDismiss: () -> Unit,
) {
    val sorted = remember(apps) { apps.sortedByDescending { it.totalMs } }
    val maxMs = (sorted.firstOrNull()?.totalMs ?: 1L).coerceAtLeast(1L)
    val totalMs = sorted.sumOf { it.totalMs }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                // 下边留出导航栏的高度：浮层是悬浮卡片，四个角都要圆，不能贴着屏幕底边被切掉
                .padding(top = 60.dp, bottom = 104.dp)
                .clip(com.todaylink.app.ui.theme.Radius.cardShape)
                .glassSurface(
                    shape = com.todaylink.app.ui.theme.Radius.cardShape,
                    shadowElevation = 20.dp,
                    fillTop = 0.98f,
                    fillBottom = 0.94f,
                )
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("使用软件详情", style = TlType.panelTitle, color = Ink)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "${sorted.size} 个应用 · 合计 ${TimeUtils.humanDuration(totalMs)}",
                        style = TlType.panelSub,
                        color = InkSoft,
                    )
                }
                TlIconButton(TlIcons.Close, contentDescription = "关闭", onClick = onDismiss)
            }
            Spacer(Modifier.height(10.dp))
            LazyColumn(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(sorted.size) { index ->
                    val app = sorted[index]
                    AppUsageRow(
                        name = app.appName.ifBlank { app.packageName.substringAfterLast('.') },
                        totalMs = app.totalMs,
                        maxMs = maxMs,
                    )
                }
            }
        }
    }
}

/** 日期切换的圆形玻璃钮（规范 .dbtn：32dp，禁用时 30% 透明） */
@Composable
private fun DateStepButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(32.dp)
            .clip(CircleShape)
            .glassSurface(shape = CircleShape, shadowElevation = 3.dp, fillTop = 0.70f, fillBottom = 0.44f)
            .then(if (enabled) Modifier.tapable(onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (enabled) InkSoft else InkFaint.copy(alpha = 0.30f),
            modifier = Modifier.size(16.dp),
        )
    }
}

/** 分应用一行（规范 .tl-approw）：字母色块 + 名称 + 占比条 + 时长 */
@Composable
private fun AppUsageRow(name: String, totalMs: Long, maxMs: Long) {
    // 颜色由应用名散列决定：同一个应用每天颜色一致，不额外存字段
    val palette = listOf(
        Color(0xFF2563EB), Color(0xFF0EA5E9), Color(0xFF8B5CF6),
        Color(0xFF10B981), Color(0xFFF59E0B), Color(0xFFEC4899),
    )
    val color = palette[(name.hashCode() and 0x7FFFFFFF) % palette.size]
    val ratio = (totalMs.toFloat() / maxMs).coerceIn(0.02f, 1f)

    Row(
        Modifier.fillMaxWidth().padding(vertical = 7.5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(26.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Brush.linearGradient(listOf(color, color.copy(alpha = 0.8f)))),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                name.take(1),
                style = TlType.pill.copy(fontSize = 11.sp),
                color = Color.White,
            )
        }
        Spacer(Modifier.width(9.dp))
        Text(
            name,
            style = TlType.bodySm,
            color = Ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.width(66.dp),
        )
        Box(
            Modifier
                .weight(1f)
                .height(6.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Color(0x0F0F172A)),
        ) {
            Box(
                Modifier
                    .fillMaxWidth(ratio)
                    .height(6.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Brush.horizontalGradient(listOf(color.copy(alpha = 0.6f), color))),
            )
        }
        Spacer(Modifier.width(9.dp))
        Text(
            TimeUtils.compactDuration(totalMs),
            style = TlType.statUnit.copy(fontSize = 11.sp),
            color = InkSoft,
            textAlign = TextAlign.End,
            modifier = Modifier.width(58.dp),
        )
    }
}

/** 通话三宫格（规范 .tl-calltile） */
@Composable
private fun CallTile(label: String, value: Int, tint: Color, modifier: Modifier = Modifier) {
    Column(
        modifier
            .clip(Radius.tileShape)
            .background(Color(0x80FFFFFF))
            .padding(vertical = 12.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            TlIcons.Phone,
            contentDescription = null,
            tint = tint.copy(alpha = 0.9f),
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.height(6.dp))
        Text(value.toString(), style = TlType.statValue.copy(fontSize = 22.sp), color = Ink)
        Spacer(Modifier.height(2.dp))
        Text(label, style = TlType.statLabel, color = InkSoft)
    }
}
