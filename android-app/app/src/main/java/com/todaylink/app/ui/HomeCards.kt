package com.todaylink.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.todaylink.app.data.MemoEntity
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandBlueInk
import com.todaylink.app.ui.theme.BrandBlueSoft
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.TlType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 首页的备忘录卡（1.1.0）。
 *
 * 只露「进度 + 前两条没做的」。首页是看状态的地方，不是清单页 ——
 * 五条以上堆在这里会把地图挤下去，点「全部」进备忘录页。
 */
@Composable
fun MemoHomeCard(
    memos: List<MemoEntity>,
    onClick: () -> Unit,
) {
    val today = remember {
        SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
    }
    val todayPlans = remember(memos, today) {
        memos.filter { it.kind == "plan" && (it.planDate == today || it.planDate.isBlank()) }
    }
    val doneCount = todayPlans.count { it.done }
    val percent = if (todayPlans.isEmpty()) 0 else doneCount * 100 / todayPlans.size

    val preview = remember(memos) {
        memos.filter { !it.done }
            .sortedWith(compareByDescending<MemoEntity> { it.pinned }.thenByDescending { it.updatedAt })
            .take(2)
    }

    TodayCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
        Column(Modifier.fillMaxWidth().tapable(onClick)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("备忘录", style = TlType.statLabel, color = InkFaint)
                    Spacer(Modifier.height(3.dp))
                    Text(
                        when {
                            todayPlans.isEmpty() && memos.isEmpty() -> "还没有安排"
                            todayPlans.isEmpty() -> "${memos.size} 条记录"
                            doneCount == todayPlans.size -> "今天的都做完了"
                            else -> "${todayPlans.size - doneCount} 件待办"
                        },
                        style = TlType.rowTitle.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                        color = Ink,
                    )
                }
                Row(
                    Modifier
                        .clip(PillShape)
                        .background(BrandBlueSoft)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("全部", style = TlType.statUnit, color = BrandBlueInk)
                    Icon(
                        TlIcons.Chevron,
                        contentDescription = null,
                        tint = BrandBlueInk,
                        modifier = Modifier.size(11.dp),
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            Box(
                Modifier.fillMaxWidth().height(5.dp).clip(PillShape).background(Color(0x14202A37)),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(percent / 100f)
                        .height(5.dp)
                        .clip(PillShape)
                        .background(BrandBlue),
                )
            }

            if (preview.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                preview.forEach { memo ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(5.dp).clip(PillShape).background(BrandBlue))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            memo.title.ifBlank { memo.content.take(20) }.ifBlank { "无标题" },
                            style = TlType.secDesc,
                            color = Ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (memo.kind == "plan" && memo.planDate.isNotBlank()) {
                            Text(
                                if (memo.planDate == today) "今天" else memo.planDate.takeLast(5),
                                style = TlType.statUnit,
                                color = InkFaint,
                            )
                        }
                    }
                }
            } else if (memos.isEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text("记一条今晚要做的事", style = TlType.secDesc, color = InkSoft)
            }
        }
    }
}
