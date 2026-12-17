package com.todaylink.app.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.material3.Icon
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.todaylink.app.core.TimeUtils
import com.todaylink.app.net.DeviceEventDto
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.theme.BrandAmber
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandGreen
import com.todaylink.app.ui.theme.BrandSky
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.LineSoft
import com.todaylink.app.ui.theme.TlType
import kotlin.math.roundToInt

/**
 * 操作记录详情页（规范 `OperationsPanel`）。
 *
 * 结构照规范：面板头（右侧「今日」胶囊）→ 今日概览（三块 StatTile + 开关机两行）
 * → 应用使用流水（32dp 渐变应用块 + 名称/时长 + 右侧时间）→ 页脚。
 *
 * 数据和旧版一致：还是那批 `boot / shutdown / app_open / app_close`，
 * 只是把「按小时分组」换成了规范里的「最近优先」平铺 —— 每行右侧本来就有时间，
 * 再套一层小时标题反而要来回对两次时间。
 */
@Composable
fun OperationDetailScreen(
    partnerLabel: String,
    events: List<DeviceEventDto>,
    offline: Boolean,
    onBack: () -> Unit,
    /**
     * 对方今日屏幕时长（毫秒），来自系统汇总（/api/reports/overview 的 usage.screenOnMs）。
     *
     * **必须用这个，而不是把下面那些应用会话时长相加**：熄屏后客户端不再上报 app_close，
     * 好几个应用会一直挂着「正在使用」，相加会把 7 小时算成 11 小时。
     * 传 0 表示还没拿到汇总，这时退回「会话区间并集」的估算，并在副标题里说明。
     */
    screenOnMs: Long = 0L,
    /** 对方今日解锁次数（同一份系统汇总） */
    unlockCount: Int = 0,
) {
    val name = partnerLabel.ifBlank { "对方" }
    var showAllSessions by remember { mutableStateOf(false) }

    /*
     * 把 app_open / app_close 合并成「一次使用会话」。
     *
     * 用户的原话是「不可能一个人打开淘宝一分钟，打开又关闭」—— 他要看的是
     * 「淘宝 · 1 分钟」这一行，而不是「打开淘宝」「退出淘宝」两行（更不是重复的很多行）。
     * 采集端已经在源头把重复事件压掉了（见 DeviceEventCollector 的前台状态机），
     * 这里再按包名配对一次：没配上的 open 就是「还在用」。
     */
    val sessions = remember(events) { buildAppSessions(events) }
    val boot = events.lastOrNull { it.type == "boot" }
    val shutdown = events.lastOrNull { it.type == "shutdown" }
    val latest = events.maxOfOrNull { it.ts } ?: 0L

    val now = System.currentTimeMillis()
    /*
     * 兜底估算：会话区间**并集**（不是和）。
     * 没关掉的会话按「最后一次上报时间」收口，而不是按 now ——
     * 对方手机深夜熄屏后我们这边早就没有数据了，按 now 会把整夜算成屏幕时长。
     */
    val estMs = unionDurationMs(sessions, if (latest > 0) latest else now)
    val totalMs = if (screenOnMs > 0) screenOnMs else estMs
    val authoritative = screenOnMs > 0
    val hours = (totalMs / 3_600_000.0 * 10).roundToInt() / 10.0

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            TlPanelHead(
                title = "操作记录",
                onBack = onBack,
                sub = "$name 的手机 · 今天 · 倒序",
                horizontalPadding = 0.dp,
                topPadding = 6.dp,
            ) {
                Pill("今日", tone = PillTone.Sky)
            }
        }

        item {
            TodayCard {
                SectionTitle("今日概览", if (authoritative) "来自对方上报" else "按会话估算")
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StatTile(
                        "屏幕时长",
                        "$hours",
                        modifier = Modifier.weight(1f),
                        accent = BrandBlue,
                        unit = "小时",
                    )
                    StatTile(
                        "应用会话",
                        "${sessions.size}",
                        modifier = Modifier.weight(1f),
                        accent = BrandSky,
                        unit = "段",
                    )
                    StatTile(
                        "使用应用",
                        "${sessions.map { it.pkg }.distinct().size}",
                        modifier = Modifier.weight(1f),
                        accent = BrandGreen,
                        unit = "个",
                    )
                }
                Spacer(Modifier.height(6.dp))
                InfoRow(
                    label = "开机",
                    value = if (boot != null) TimeUtils.timeLabel(boot.ts) else "—",
                    icon = TlIcons.Bolt,
                )
                InfoRow(
                    label = "关机",
                    value = if (shutdown != null) TimeUtils.timeLabel(shutdown.ts) else "—",
                    icon = TlIcons.Lock,
                )
                if (unlockCount > 0) {
                    InfoRow(
                        label = "解锁",
                        value = "$unlockCount 次",
                        icon = TlIcons.Eye,
                    )
                }
                InfoRow(
                    label = "最近活动",
                    value = if (latest > 0) TimeUtils.timeLabel(latest) else "—",
                    icon = TlIcons.Clock,
                    last = true,
                )
            }
        }

        item {
            TodayCard {
                if (sessions.isEmpty()) {
                    SectionTitle("应用使用流水", "最近优先")
                    EmptyState(
                        title = if (events.isEmpty()) {
                            if (offline) "对方已断开，暂时拿不到操作记录" else "还没有记录"
                        } else {
                            "今天没有应用切换"
                        },
                        hint = if (events.isEmpty() && !offline) "对方手机更新到 1.0.5 后开始上报" else null,
                        icon = TlIcons.Activity,
                    )
                } else {
                    SectionTitle(
                        title = "应用使用流水",
                        subtitle = "最近优先",
                        trailing = if (sessions.size > INLINE_SESSIONS) {
                            {
                                SectionAction("全部 ${sessions.size} 段") {
                                    showAllSessions = true
                                }
                            }
                        } else {
                            null
                        },
                    )
                    /*
                     * 只内联前 15 段。
                     *
                     * 之前把 499 段全部塞进这一张卡里，进页面要一次性组合 500 个行组件，
                     * 真机上会导致「点操作记录卡一下」。
                     * 剩下的走「全部」浮层，那里面是 LazyColumn，只组合可见的那几行。
                     */
                    sessions.take(INLINE_SESSIONS).forEachIndexed { i, s ->
                        OpRow(s, last = i == sessions.take(INLINE_SESSIONS).lastIndex)
                    }
                    if (sessions.size > INLINE_SESSIONS) {
                        Spacer(Modifier.height(4.dp))
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(com.todaylink.app.ui.theme.PillShape)
                                .background(com.todaylink.app.ui.theme.BrandBlueSoft)
                                .clickable { showAllSessions = true }
                                .padding(vertical = 9.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "查看全部 ${sessions.size} 段",
                                style = TlType.secAction,
                                color = BrandBlue,
                            )
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                TlIcons.Chevron,
                                contentDescription = null,
                                tint = BrandBlue,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                    }
                }
            }
        }

        item {
            Text(
                "数据由对方手机上报 · 未授权不会出现 · 不含聊天内容与浏览记录",
                style = TlType.foot,
                color = InkFaint,
                modifier = Modifier.padding(horizontal = 2.dp, vertical = 4.dp),
            )
        }
    }

    // 全部会话：惰性列表，只组合屏幕上看得见的那些行
    if (showAllSessions) {
        SessionAllDialog(sessions = sessions, onDismiss = { showAllSessions = false })
    }
}

/** 全部应用会话（惰性渲染，避免一次组合几百行） */
@Composable
private fun SessionAllDialog(sessions: List<AppSession>, onDismiss: () -> Unit) {
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                // 四个角都圆、下边留出导航栏：贴着屏幕底边会被切掉一块
                .padding(top = 60.dp, bottom = 104.dp)
                .clip(com.todaylink.app.ui.theme.Radius.cardShape)
                .background(Color(0xFAFFFFFF))
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("应用使用流水", style = TlType.panelTitle, color = Ink)
                    Spacer(Modifier.height(2.dp))
                    Text("${sessions.size} 段 · 最近优先", style = TlType.panelSub, color = InkSoft)
                }
                Text(
                    "关闭",
                    style = TlType.secAction,
                    color = BrandBlue,
                    modifier = Modifier
                        .clip(com.todaylink.app.ui.theme.PillShape)
                        .clickable(onClick = onDismiss)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
            Spacer(Modifier.height(6.dp))
            LazyColumn(Modifier.fillMaxWidth()) {
                items(sessions.size) { index ->
                    OpRow(sessions[index], last = index == sessions.lastIndex)
                }
            }
        }
    }
}

/** 规范 `.tl-oprow`：32dp 渐变应用块 + 名称/说明 + 右侧时间 */
@Composable
private fun OpRow(session: AppSession, last: Boolean) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val tint = appTint(session.pkg.ifBlank { session.label })
        Box(
            Modifier
                .size(32.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(
                    Brush.linearGradient(
                        listOf(tint, tint.copy(alpha = 0.8f)),
                        start = Offset.Zero,
                        end = Offset(32f, 32f),
                    ),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                session.label.trim().take(1).ifBlank { "·" },
                style = TlType.bodySm.copy(fontWeight = FontWeight.SemiBold),
                color = Color.White,
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                session.label.ifBlank { "某个应用" },
                style = TlType.rowTitle,
                color = Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            if (session.endTs <= 0) {
                UsingNow()
            } else {
                val mins = (session.endTs - session.startTs) / 60_000L
                Text(
                    if (mins < 1) "使用不到 1 分钟" else "使用 $mins 分钟",
                    style = TlType.statLabel,
                    color = InkSoft,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(
            if (session.endTs > 0) {
                "${TimeUtils.timeLabel(session.startTs)}–${TimeUtils.timeLabel(session.endTs)}"
            } else {
                TimeUtils.timeLabel(session.startTs)
            },
            style = TlType.statLabel.copy(fontFamily = FontFamily.Monospace),
            color = InkFaint,
        )
    }
    if (!last) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(LineSoft))
    }
}

/** 规范 `.using`：绿字 + 5dp 呼吸点 */
@Composable
private fun UsingNow() {
    val blink by rememberInfiniteTransition(label = "using").animateFloat(
        initialValue = 0.25f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "usingDot",
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(5.dp).clip(CircleShape).background(BrandGreen.copy(alpha = blink)))
        Spacer(Modifier.width(4.dp))
        Text("正在使用", style = TlType.statLabel, color = BrandGreen)
    }
}

/**
 * 应用色块取色：按包名散列固定，同一个应用每次进来颜色一样。
 * 不用随机色 —— 颜色成了「哪个应用」的视觉记忆，闪来闪去反而更乱。
 */
private fun appTint(key: String): Color {
    val palette = listOf(
        BrandBlue,
        BrandSky,
        BrandGreen,
        Color(0xFF7C3AED),
        BrandAmber,
        Color(0xFFEC4899),
    )
    val idx = ((key.hashCode() % palette.size) + palette.size) % palette.size
    return palette[idx]
}

/**
 * 会话区间并集（毫秒）。
 *
 * 不能用「时长相加」：多个应用可以同时处于「打开未关闭」状态（熄屏后没有 close 事件），
 * 相加等于把重叠的时间段算了好几遍。这里先按起点排序，再合并重叠区间。
 */
private fun unionDurationMs(sessions: List<AppSession>, watermark: Long): Long {
    if (sessions.isEmpty()) return 0L
    val intervals = sessions
        .map { s ->
            val end = if (s.endTs > 0) s.endTs else watermark
            s.startTs to maxOf(end, s.startTs)
        }
        .sortedBy { it.first }

    var total = 0L
    var curStart = -1L
    var curEnd = -1L
    for ((start, end) in intervals) {
        if (curStart < 0) {
            curStart = start
            curEnd = end
            continue
        }
        if (start <= curEnd) {
            curEnd = maxOf(curEnd, end)
        } else {
            total += curEnd - curStart
            curStart = start
            curEnd = end
        }
    }
    if (curStart >= 0) total += curEnd - curStart
    return total.coerceAtLeast(0L)
}

/**
 * 内联展示的最大会话数。
 *
 * 卡片里只画前 15 段，超出的走「全部」浮层：之前 499 段全塞进一张卡，
 * 进页面要一次性组合 500 个行组件，真机上表现为「点操作记录卡一下」。
 */
private const val INLINE_SESSIONS = 15

/** 一次应用使用会话：从打开到退出（endTs = 0 表示还在用） */private data class AppSession(
    val pkg: String,
    val label: String,
    val startTs: Long,
    val endTs: Long,
)

/**
 * 把开关事件配对成会话。
 *
 * 同一个包连续两次 open（采集端已压过，这里再兜一层）只认第一次；
 * close 找不到对应的 open 就丢掉 —— 这种孤儿记录正是以前那种「打开又关闭」的重复噪声。
 */
private fun buildAppSessions(events: List<DeviceEventDto>): List<AppSession> {
    val sorted = events
        .filter { it.type == "app_open" || it.type == "app_close" }
        .sortedBy { it.ts }
    val open = HashMap<String, Pair<Long, String>>()
    val out = ArrayList<AppSession>()
    for (e in sorted) {
        if (e.type == "app_open") {
            open.putIfAbsent(e.pkg, e.ts to e.label)
        } else {
            val started = open.remove(e.pkg) ?: continue
            out += AppSession(e.pkg, started.second.ifBlank { e.label }, started.first, e.ts)
        }
    }
    // 还没关的：按「使用中」展示
    open.forEach { (pkg, v) -> out += AppSession(pkg, v.second, v.first, 0L) }
    return out.sortedByDescending { it.startTs }
}
