package com.todaylink.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.todaylink.app.core.RuntimeStabilityStatus
import com.todaylink.app.core.formatStabilityDuration
import com.todaylink.app.net.RuntimeHourDto
import com.todaylink.app.net.RuntimeSideDto
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.theme.BrandAmber
import com.todaylink.app.ui.theme.BrandAmberInk
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandGreen
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.BrandSky
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.Line
import com.todaylink.app.ui.theme.TlType
import com.todaylink.app.vm.RuntimeHealthUiState
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 后台运行排查 · 手机端精简页。
 *
 * 这里只保留上线后用户需要看到的内容：我 / 对方、今日稳定率、24 小时色条、点按后的三项数值。
 * 完整判定规则、数据口径与账号级聚合留在管理后台，不在手机端堆说明文字。
 */
@Composable
fun RuntimeHealthScreen(
    state: RuntimeHealthUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onPrevDay: () -> Unit,
    onNextDay: () -> Unit,
) {
    LaunchedEffect(Unit) { onRefresh() }
    var selected by remember { mutableStateOf<SelectedRuntimeHour?>(null) }
    val data = state.data

    Column(Modifier.fillMaxSize()) {
        TlPanelHead(
            title = "后台运行排查",
            sub = "最近 7 天",
            onBack = onBack,
        ) {
            if (state.refreshing) {
                TlSpinner()
            } else {
                TlIconButton(TlIcons.Refresh, "刷新", onRefresh)
            }
        }

        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RuntimeDateNavigator(
                selectedDate = state.selectedDate.ifBlank { state.today },
                today = state.today,
                canPrev = state.canPrev,
                canNext = state.canNext,
                onPrev = onPrevDay,
                onNext = onNextDay,
            )
            when {
                state.loading && data == null -> TodayCard {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 22.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TlSpinner()
                        Spacer(Modifier.width(10.dp))
                        Text("正在读取", style = TlType.bodySm, color = InkSoft)
                    }
                }

                data == null -> TodayCard {
                    EmptyState(
                        title = "暂时无法获取",
                        hint = state.error ?: "请稍后重试",
                        icon = TlIcons.Alert,
                    )
                    GhostButton(
                        text = "重试",
                        onClick = onRefresh,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                else -> {
                    if (!state.error.isNullOrBlank()) {
                        Text(
                            state.error,
                            style = TlType.secDesc,
                            color = if (state.fromCache) BrandAmberInk else BrandRed,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                    }

                    StabilityCard(
                        label = "我",
                        role = "本机",
                        isSelf = true,
                        side = data.self,
                        emptyHint = if (data.self?.available == true) null else if (state.selectedDate == state.today) "今日暂无上报" else "当天暂无上报",
                        onOpenHour = { hour -> selected = SelectedRuntimeHour("self", hour) },
                    )
                    StabilityCard(
                        label = "对方",
                        role = "对方设备",
                        isSelf = false,
                        side = data.peer,
                        emptyHint = if (data.peer == null) "未配对" else if (data.peer.available) null else "等待对方上报",
                        onOpenHour = { hour -> selected = SelectedRuntimeHour("peer", hour) },
                    )
                    StabilityLegend()
                }
            }
        }
    }

    val sel = selected
    if (sel != null && data != null) {
        val side = if (sel.who == "self") data.self else data.peer
        val hour = side?.hours?.firstOrNull { it.hour == sel.hour }
        if (hour != null) {
            RuntimeHourDialog(
                whoLabel = if (sel.who == "self") "我" else "对方",
                hour = hour,
                onDismiss = { selected = null },
            )
        }
    }
}

private data class SelectedRuntimeHour(val who: String, val hour: Int)

@Composable
private fun RuntimeDateNavigator(
    selectedDate: String,
    today: String,
    canPrev: Boolean,
    canNext: Boolean,
    onPrev: () -> Unit,
    onNext: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DayArrowButton(back = true, enabled = canPrev, description = "前一天", onClick = onPrev)
        Text(
            runtimeDateLabel(selectedDate, today),
            style = TlType.infoValue,
            color = Ink,
            maxLines = 1,
            textAlign = TextAlign.Center,
            modifier = Modifier.weight(1f),
        )
        DayArrowButton(back = false, enabled = canNext, description = "后一天", onClick = onNext)
    }
}

@Composable
private fun DayArrowButton(back: Boolean, enabled: Boolean, description: String, onClick: () -> Unit) {
    Box(
        Modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = if (enabled) 0.72f else 0.34f))
            .border(1.dp, Line.copy(alpha = 0.85f), CircleShape)
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            TlIcons.Chevron,
            contentDescription = null,
            tint = if (enabled) InkSoft else InkFaint.copy(alpha = 0.35f),
            modifier = Modifier.size(16.dp).rotate(if (back) 180f else 0f),
        )
    }
}

private fun runtimeDateLabel(selectedDate: String, today: String): String {
    val date = runCatching { LocalDate.parse(selectedDate) }.getOrNull() ?: return selectedDate
    val todayDate = runCatching { LocalDate.parse(today) }.getOrNull()
    val label = DateTimeFormatter.ofPattern("M月d日 EEE", Locale.CHINA).format(date)
    return when {
        todayDate != null && date == todayDate -> "$label · 今天"
        todayDate != null && date == todayDate.minusDays(1) -> "$label · 昨天"
        else -> label
    }
}

@Composable
private fun StabilityCard(
    label: String,
    role: String,
    isSelf: Boolean,
    side: RuntimeSideDto?,
    emptyHint: String?,
    onOpenHour: (Int) -> Unit,
) {
    val available = side?.available == true
    val hours = side?.hours?.takeIf { it.isNotEmpty() } ?: List(24) { RuntimeHourDto(hour = it, status = "gray") }
    TodayCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(
                        Brush.linearGradient(
                            if (isSelf) listOf(BrandBlue, BrandSky) else listOf(BrandGreen, Color(0xFF0D9488)),
                        ),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(label, style = TlType.rowTitle.copy(fontWeight = FontWeight.Bold), color = Color.White)
            }
            Spacer(Modifier.width(11.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(label, style = TlType.secTitle, color = Ink, maxLines = 1)
                    Spacer(Modifier.width(7.dp))
                    Pill(role, tone = if (isSelf) PillTone.Blue else PillTone.Green)
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    when {
                        available && side != null -> "${side.greenHours} / ${side.completedHours} 小时稳定"
                        else -> emptyHint ?: "今日暂无上报"
                    },
                    style = TlType.secDesc,
                    color = InkSoft,
                    maxLines = 1,
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    if (available && side?.rate != null) String.format(Locale.ROOT, "%.1f%%", side.rate) else "—",
                    style = TlType.statValue,
                    color = if (available) Ink else InkFaint,
                    maxLines = 1,
                )
                Text("今日稳定率", style = TlType.foot, color = InkFaint, maxLines = 1)
            }
        }

        Spacer(Modifier.height(14.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            hours.forEach { h ->
                val status = RuntimeStabilityStatus.Companion.fromWire(h.status)
                val fill = when (status) {
                    RuntimeStabilityStatus.Green, RuntimeStabilityStatus.Amber, RuntimeStabilityStatus.Red ->
                        if (h.isCurrent) (h.observedSec / 3600f).coerceIn(0.06f, 1f) else 1f
                    else -> 0f
                }
                val bg = when (status) {
                    RuntimeStabilityStatus.Green, RuntimeStabilityStatus.Amber, RuntimeStabilityStatus.Red -> BarTrack
                    RuntimeStabilityStatus.Gray -> Color(0xFFCBD5E1)
                    RuntimeStabilityStatus.Future -> Color(0xFFE9EEF5).copy(alpha = 0.65f)
                }
                val color = barColor(status)
                val a11y = "$label ${h.label}，${statusText(status)}"
                Box(
                    Modifier
                        .weight(1f)
                        .height(34.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(bg)
                        .then(
                            if (h.isCurrent) Modifier.border(1.dp, BrandBlue.copy(alpha = 0.22f), RoundedCornerShape(4.dp))
                            else Modifier,
                        )
                        .then(
                            if (side != null) Modifier.clickable { onOpenHour(h.hour) } else Modifier,
                        )
                        .semantics { contentDescription = a11y },
                ) {
                    if (fill > 0f) {
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .fillMaxHeight(fill)
                                .background(color),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            listOf("00:00", "06:00", "12:00", "18:00", "24:00").forEach {
                Text(it, style = TlType.foot, color = InkFaint)
            }
        }
    }
}

@Composable
private fun StabilityLegend() {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LegendDot(BrandGreen, "稳定")
        LegendDot(BrandAmber, "提醒")
        LegendDot(BrandRed, "不稳定")
        LegendDot(Color(0xFFCBD5E1), "未上报")
    }
}

@Composable
private fun LegendDot(color: Color, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(7.dp).height(14.dp).clip(RoundedCornerShape(3.dp)).background(color))
        Spacer(Modifier.width(5.dp))
        Text(text, style = TlType.secDesc, color = InkSoft, maxLines = 1)
    }
}

@Composable
private fun RuntimeHourDialog(whoLabel: String, hour: RuntimeHourDto, onDismiss: () -> Unit) {
    val status = RuntimeStabilityStatus.Companion.fromWire(hour.status)
    val empty = status == RuntimeStabilityStatus.Future || status == RuntimeStabilityStatus.Gray
    val isRed = status == RuntimeStabilityStatus.Red
    val tone = when (status) {
        RuntimeStabilityStatus.Green -> PillTone.Green
        RuntimeStabilityStatus.Amber -> PillTone.Amber
        RuntimeStabilityStatus.Red -> PillTone.Red
        else -> PillTone.Gray
    }
    TlDialog(
        icon = if (isRed || status == RuntimeStabilityStatus.Amber) TlIcons.Alert else TlIcons.Activity,
        title = "$whoLabel · ${hour.label}",
        onDismiss = onDismiss,
        iconGradient = when (status) {
            RuntimeStabilityStatus.Red -> listOf(Color(0xFFEF4444), Color(0xFFF43F5E))
            RuntimeStabilityStatus.Amber -> listOf(BrandAmber, Color(0xFFFBBF24))
            RuntimeStabilityStatus.Green -> listOf(BrandGreen, Color(0xFF34D399))
            else -> listOf(Color(0xFF94A3B8), Color(0xFFCBD5E1))
        },
        content = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                Pill(statusText(status), tone = tone, dot = true)
                if (hour.isCurrent) {
                    Spacer(Modifier.width(6.dp))
                    Pill("进行中", tone = PillTone.Sky)
                }
            }
            if (empty) {
                Text(
                    if (status == RuntimeStabilityStatus.Future) "这个小时还没开始" else "这个小时未上报",
                    style = TlType.bodySm,
                    color = InkSoft,
                    modifier = Modifier.padding(top = 2.dp),
                )
            } else {
                RuntimeMetricRow("断开", "${hour.disconnectCount} 次", hour.disconnectCount > 0)
                RuntimeMetricRow(
                    "上传失败",
                    "${hour.uploadFailed} / ${hour.uploadAttempts} 次",
                    hour.uploadFailed > 0,
                    hitRed = hour.uploadFailed >= 30,
                )
                RuntimeMetricRow(
                    "未响应",
                    if (hour.unresponsiveSec < 60) "${hour.unresponsiveSec} 秒"
                    else "${formatStabilityDuration(hour.unresponsiveSec)}（${String.format(Locale.ROOT, "%.1f%%", hour.ratio * 100)}）",
                    hour.unresponsiveSec > 0,
                    hitRed = hour.ratio >= 0.5,
                )
            }
            }
        },
    ) {
        TlDialogButton("知道了", onClick = onDismiss, primary = true)
    }
}

@Composable
private fun RuntimeMetricRow(label: String, value: String, warn: Boolean, hitRed: Boolean = false) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(11.dp))
            .background(if (hitRed) Color(0xFFFEF2F2) else if (warn) Color(0xFFFFFBEB) else Color(0xFFF8FAFC))
            .border(
                1.dp,
                if (hitRed) BrandRed.copy(alpha = 0.22f) else if (warn) BrandAmber.copy(alpha = 0.24f) else Line,
                RoundedCornerShape(11.dp),
            )
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = TlType.bodySm, color = InkSoft, modifier = Modifier.weight(1f))
        Text(
            value,
            style = TlType.infoValue,
            color = if (hitRed) Color(0xFFB91C1C) else if (warn) BrandAmberInk else Ink,
            maxLines = 1,
        )
    }
}

private fun statusText(status: RuntimeStabilityStatus): String = when (status) {
    RuntimeStabilityStatus.Green -> "稳定"
    RuntimeStabilityStatus.Amber -> "提醒"
    RuntimeStabilityStatus.Red -> "不稳定"
    RuntimeStabilityStatus.Gray -> "未上报"
    RuntimeStabilityStatus.Future -> "未开始"
}

private fun barColor(status: RuntimeStabilityStatus): Color = when (status) {
    RuntimeStabilityStatus.Green -> BrandGreen
    RuntimeStabilityStatus.Amber -> BrandAmber
    RuntimeStabilityStatus.Red -> BrandRed
    else -> Color.Transparent
}

private val BarTrack = Color(0xFFE8EEF5)
