package com.todaylink.app.ui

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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.todaylink.app.core.TimeUtils
import com.todaylink.app.data.MemoEntity
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.glass.glassSurface
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandGreen
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.LineSoft
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.TlType
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 备忘录。
 *
 * 只做「记录」和「计划」两种形态，不做标签、不做富文本 ——
 * 首页那张卡只露前两条，写太复杂反而看不完。
 *
 * 删除是真的从列表消失（本地写墓碑），点圆圈是勾完成。
 * 两者是不同动作：勾完还能留着回看，删了就不在了。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoScreen(
    memos: List<MemoEntity>,
    onBack: () -> Unit,
    onSave: (String, String, String, String, String, Boolean, Boolean) -> Unit,
    onToggle: (String) -> Unit,
    onDelete: (String) -> Unit,
    onPullFromServer: () -> Unit,
) {
    val today = remember { dayKey(0) }
    var editing by remember { mutableStateOf<MemoEntity?>(null) }
    var showEditor by remember { mutableStateOf(false) }

    val todayPlans = remember(memos, today) {
        memos.filter { it.kind == "plan" && (it.planDate == today || it.planDate.isBlank()) }
    }
    val doneCount = todayPlans.count { it.done }
    val percent = if (todayPlans.isEmpty()) 0 else (doneCount * 100 / todayPlans.size)

    val pending = remember(memos) {
        memos.filter { !it.done }.sortedWith(compareByDescending<MemoEntity> { it.pinned }.thenByDescending { it.updatedAt })
    }
    val finished = remember(memos) {
        memos.filter { it.done }.sortedByDescending { it.updatedAt }
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        // 页头
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 16.dp, top = 8.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(36.dp).clip(CircleShape).clickable(onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                Icon(TlIcons.ArrowLeft, contentDescription = "返回", tint = Ink, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.width(6.dp))
            Column(Modifier.weight(1f)) {
                Text("备忘录", style = TlType.head, color = Ink)
                Text(
                    if (todayPlans.isEmpty()) "今天还没有安排" else "今天 $doneCount / ${todayPlans.size}",
                    style = TlType.headSub,
                    color = InkSoft,
                )
            }
            Box(
                Modifier.size(34.dp).clip(CircleShape)
                    .glassSurface(shape = CircleShape, shadowElevation = 3.dp, fillTop = 0.8f, fillBottom = 0.6f)
                    .clickable(onClick = onPullFromServer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(TlIcons.Refresh, contentDescription = "从服务器拉取", tint = InkSoft, modifier = Modifier.size(16.dp))
            }
        }

        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                TodayCard(
                    done = doneCount,
                    total = todayPlans.size,
                    percent = percent,
                )
            }

            if (pending.isEmpty() && finished.isEmpty()) {
                item {
                    Box(Modifier.fillMaxWidth().padding(vertical = 60.dp), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("还空着", style = TlType.secTitle, color = Ink)
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "写一句今晚要做的事，或者留一条只想记住的话",
                                style = TlType.secDesc,
                                color = InkSoft,
                            )
                        }
                    }
                }
            }

            if (pending.isNotEmpty()) {
                item { SectionLabel("待办", pending.size) }
                items(pending, key = { it.id }) { memo ->
                    MemoCard(
                        memo = memo,
                        onToggle = { onToggle(memo.id) },
                        onClick = {
                            editing = memo
                            showEditor = true
                        },
                    )
                }
            }

            if (finished.isNotEmpty()) {
                item { SectionLabel("已完成", finished.size) }
                items(finished, key = { it.id }) { memo ->
                    MemoCard(
                        memo = memo,
                        onToggle = { onToggle(memo.id) },
                        onClick = {
                            editing = memo
                            showEditor = true
                        },
                    )
                }
            }
        }
    }

    // 新建按钮：浮在列表底部中央，双手都够得到
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Row(
            Modifier
                .padding(bottom = 34.dp)
                .clip(PillShape)
                .background(BrandBlue)
                .clickable {
                    editing = null
                    showEditor = true
                }
                .padding(horizontal = 22.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(TlIcons.Plus, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("写一条", style = TlType.rowTitle, color = Color.White)
        }
    }

    if (showEditor) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showEditor = false },
            sheetState = sheetState,
            containerColor = Color.Transparent,
            dragHandle = null,
        ) {
            MemoEditor(
                memo = editing,
                onDismiss = { showEditor = false },
                onSave = { id, title, content, kind, planDate, done, pinned ->
                    onSave(id, title, content, kind, planDate, done, pinned)
                    showEditor = false
                },
                onDelete = { id ->
                    onDelete(id)
                    showEditor = false
                },
            )
        }
    }
}

@Composable
private fun TodayCard(done: Int, total: Int, percent: Int) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .glassSurface(shape = RoundedCornerShape(18.dp), shadowElevation = 5.dp, fillTop = 0.9f, fillBottom = 0.72f)
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Column(Modifier.weight(1f)) {
                Text("今日计划", style = TlType.statLabel, color = InkSoft)
                Spacer(Modifier.height(2.dp))
                Text("$done / $total", style = TlType.head, color = Ink)
            }
            Text("$percent%", style = TlType.secTitle, color = BrandBlue)
        }
        Spacer(Modifier.height(10.dp))
        Box(
            Modifier.fillMaxWidth().height(7.dp).clip(PillShape).background(Color(0x14202A37)),
        ) {
            Box(
                Modifier
                    .fillMaxWidth(percent / 100f)
                    .height(7.dp)
                    .clip(PillShape)
                    .background(BrandBlue),
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            when {
                total == 0 -> "在下面写一条计划，它会出现在这里"
                percent >= 100 -> "收工，剩下的时间算自己的"
                percent >= 60 -> "过半了，节奏还行"
                else -> "先挑最容易的一件开始"
            },
            style = TlType.secDesc,
            color = InkSoft,
        )
    }
}

@Composable
private fun SectionLabel(title: String, count: Int) {
    Row(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = TlType.statLabel, color = InkSoft, modifier = Modifier.weight(1f))
        Text("$count", style = TlType.statUnit, color = InkFaint)
    }
}

@Composable
private fun MemoCard(memo: MemoEntity, onToggle: () -> Unit, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .glassSurface(shape = RoundedCornerShape(16.dp), shadowElevation = 3.dp, fillTop = 0.88f, fillBottom = 0.7f)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier
                .padding(top = 2.dp)
                .size(20.dp)
                .clip(CircleShape)
                .background(if (memo.done) BrandGreen else Color.Transparent)
                .then(
                    if (memo.done) Modifier else Modifier.background(Color(0x14202A37)),
                )
                .clickable(onClick = onToggle),
            contentAlignment = Alignment.Center,
        ) {
            if (memo.done) {
                Icon(TlIcons.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(12.dp))
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    memo.title.ifBlank { memo.content.take(24).ifBlank { "无标题" } },
                    style = TlType.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                    color = if (memo.done) InkFaint else Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (memo.pinned) {
                    Spacer(Modifier.width(6.dp))
                    Box(Modifier.size(6.dp).clip(CircleShape).background(BrandBlue))
                }
            }
            if (memo.content.isNotBlank() && memo.title.isNotBlank()) {
                Spacer(Modifier.height(3.dp))
                Text(
                    memo.content,
                    style = TlType.secDesc,
                    color = InkSoft,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (memo.kind == "plan") "计划" else "记录",
                    style = TlType.statUnit,
                    color = if (memo.kind == "plan") BrandBlue else InkFaint,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (memo.kind == "plan" && memo.planDate.isNotBlank()) planLabel(memo.planDate) else TimeUtils.timeLabel(memo.updatedAt),
                    style = TlType.statUnit,
                    color = InkFaint,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MemoEditor(
    memo: MemoEntity?,
    onDismiss: () -> Unit,
    onSave: (String, String, String, String, String, Boolean, Boolean) -> Unit,
    onDelete: (String) -> Unit,
) {
    var title by remember { mutableStateOf(memo?.title.orEmpty()) }
    var content by remember { mutableStateOf(memo?.content.orEmpty()) }
    var kind by remember { mutableStateOf(memo?.kind ?: "note") }
    var planDate by remember { mutableStateOf(memo?.planDate?.ifBlank { dayKey(0) } ?: dayKey(0)) }
    var pinned by remember { mutableStateOf(memo?.pinned ?: false) }
    var done by remember { mutableStateOf(memo?.done ?: false) }

    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(bottom = 26.dp)
            .clip(RoundedCornerShape(22.dp))
            .glassSurface(shape = RoundedCornerShape(22.dp), shadowElevation = 12.dp, fillTop = 0.97f, fillBottom = 0.88f)
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (memo == null) "新建" else "编辑", style = TlType.secTitle, color = Ink, modifier = Modifier.weight(1f))
            Text("关闭", style = TlType.secDesc, color = InkSoft, modifier = Modifier.clickable(onClick = onDismiss))
        }

        Spacer(Modifier.height(14.dp))

        // 类型切换
        Row(
            Modifier.clip(PillShape).background(Color(0x12202A37)).padding(3.dp),
        ) {
            listOf("note" to "记录", "plan" to "计划").forEach { (value, label) ->
                val active = kind == value
                Box(
                    Modifier
                        .clip(PillShape)
                        .background(if (active) Color.White else Color.Transparent)
                        .clickable { kind = value }
                        .padding(horizontal = 18.dp, vertical = 7.dp),
                ) {
                    Text(
                        label,
                        style = TlType.secDesc,
                        color = if (active) Ink else InkSoft,
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        TlField(
            value = title,
            onValueChange = { title = it.take(60) },
            placeholder = "一句话标题",
            height = 46.dp,
        )
        Spacer(Modifier.height(10.dp))
        TlField(
            value = content,
            onValueChange = { content = it.take(800) },
            placeholder = "想写点什么",
            height = 96.dp,
            singleLine = false,
        )

        if (kind == "plan") {
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0, 1, 2).forEach { offset ->
                    val key = dayKey(offset)
                    val active = planDate == key
                    Box(
                        Modifier
                            .clip(PillShape)
                            .background(if (active) BrandBlue.copy(alpha = 0.14f) else Color(0x0F202A37))
                            .clickable { planDate = key }
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    ) {
                        Text(
                            listOf("今天", "明天", "后天")[offset],
                            style = TlType.secDesc,
                            color = if (active) BrandBlue else InkSoft,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("置顶", style = TlType.rowTitle, color = Ink, modifier = Modifier.weight(1f))
            TlSwitch(checked = pinned, onCheckedChange = { pinned = it })
        }

        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (memo != null) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0x14C75B5B))
                        .clickable { onDelete(memo.id) }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Text("删除", style = TlType.rowTitle, color = BrandRed)
                }
            }
            Box(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
                    .background(BrandBlue)
                    .clickable {
                        if (title.isNotBlank() || content.isNotBlank()) {
                            onSave(
                                memo?.id.orEmpty(),
                                title,
                                content,
                                kind,
                                if (kind == "plan") planDate else "",
                                if (kind == "plan") done else false,
                                pinned,
                            )
                        }
                    }
                    .padding(vertical = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("保存", style = TlType.rowTitle, color = Color.White)
            }
        }
    }
}

private fun dayKey(offsetDays: Int): String {
    val cal = Calendar.getInstance()
    cal.add(Calendar.DAY_OF_MONTH, offsetDays)
    return SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(cal.time)
}

private fun planLabel(date: String): String {
    if (date == dayKey(0)) return "今天"
    if (date == dayKey(1)) return "明天"
    if (date == dayKey(2)) return "后天"
    val parts = date.split("-")
    return if (parts.size == 3) "${parts[1].toIntOrNull() ?: parts[1]}/${parts[2].toIntOrNull() ?: parts[2]}" else date
}
