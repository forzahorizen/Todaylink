package com.todaylink.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.glass.glassSurface
import com.todaylink.app.ui.theme.BrandGreen
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.Motion
import com.todaylink.app.ui.theme.TlType
import com.todaylink.app.vm.LinkNotice
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import com.todaylink.app.ui.theme.TodayShapes

/**
 * 页面级消息提醒：对方掉线/恢复时，从顶部滑下一条浮层消息。
 *
 * 和首页那条常驻红字的分工：
 * - 这里负责「刚发生」的瞬间提醒（自动消失，不挡操作）
 * - 首页红字负责「持续状态」，只要还没恢复就一直显示
 */
@Composable
fun LinkNoticeHost(
    notices: Flow<LinkNotice>,
    modifier: Modifier = Modifier,
) {
    var visible by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<LinkNotice?>(null) }

    LaunchedEffect(Unit) {
        notices.collect { n ->
            notice = n
            visible = true
        }
    }

    // 新消息进来会重启计时（key 换成 notice 实例 + visible）
    LaunchedEffect(notice, visible) {
        if (visible) {
            delay(6_000L)
            visible = false
        }
    }

    val offline = notice is LinkNotice.PartnerOffline
    val accent = if (offline) BrandRed else BrandGreen

    AnimatedVisibility(
        visible = visible && notice != null,
        enter = slideInVertically(
            animationSpec = tween(Motion.DurationBase, easing = Motion.EnterEasing),
        ) { -it } + fadeIn(tween(Motion.DurationFast)),
        exit = slideOutVertically(
            animationSpec = tween(Motion.DurationFast, easing = Motion.ExitEasing),
        ) { -it } + fadeOut(tween(Motion.DurationFast)),
        modifier = modifier,
    ) {
        Row(
            Modifier
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .fillMaxWidth()
                // 规范：顶部掉线浮层也是玻璃卡，左侧 30dp 图标块
                .glassSurface(RoundedCornerShape(18.dp), shadowElevation = 10.dp, fillTop = 0.92f, fillBottom = 0.78f)
                .clickable { visible = false }
                .padding(horizontal = 13.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(accent.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (offline) TlIcons.Alert else TlIcons.Check,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(16.dp),
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    if (offline) "对方已断开连接" else "对方已恢复连接",
                    style = TlType.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                    color = accent,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    when (val n = notice) {
                        is LinkNotice.PartnerOffline -> "最后更新 ${n.lastSeenLabel} · 对方可能没网、关机或已停止共享"
                        LinkNotice.PartnerOnline -> "位置共享已恢复，数据会继续同步"
                        null -> ""
                    },
                    style = TlType.secDesc,
                    color = InkSoft,
                )
            }
        }
    }
}
