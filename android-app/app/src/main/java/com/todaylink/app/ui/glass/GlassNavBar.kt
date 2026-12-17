package com.todaylink.app.ui.glass

import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.BrandRose
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.Motion
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.hazeChild

/** 底部 tab 的一项目。图标必须是自绘线性图标，实心图标和玻璃质感冲突 */
data class GlassTab(
    val route: String,
    val label: String,
    val icon: ImageVector,
)

/* ────────────────────────────────────────────────────────────────
 * 底栏几何常量（对齐 设计规范 .tl-tabbar）
 *
 * 设计规范：height 64 / radius 32 / left·right 14 / bottom 14。
 * 页面要让「最后一张卡片能滚到导航栏上方」，就必须知道栏子遮了多少高度，
 * 所以数字只在这里定义，页面一律用 [GlassNavBarBottomSpace] 取。
 * ──────────────────────────────────────────────────────────────── */

/** 胶囊本身高度 */
private val NavBarHeight: Dp = 64.dp

/** 胶囊底边离系统手势条的距离 */
private val NavBarBottomGap: Dp = 14.dp

/** 胶囊左右留白 */
private val NavBarSideGap: Dp = 14.dp

/**
 * 底栏一共遮掉多少高度（含系统导航栏 inset）。
 *
 * 用法：`Column(Modifier.verticalScroll(state).padding(bottom = GlassNavBarBottomSpace()))`
 * 加了之后列表会从导航栏**底下**滚过去 —— 这是真模糊成立的前提。
 */
@Composable
fun GlassNavBarBottomSpace(): Dp =
    NavBarHeight + NavBarBottomGap +
        WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

/**
 * 液态玻璃底部导航栏。
 *
 * 形态按 设计规范重做：**64dp 高的悬浮胶囊，左右各留 14dp，底边离手势条 14dp**。
 * 和上一版的差别：
 * - 高度 79 → 64：设计规范的胶囊更扁，tab 项只放 21dp 图标 + 9.5sp 标签；
 * - 去掉「选中项背后的椭圆底色」：设计规范里选中只改图标颜色 + 一点上浮和投影，
 *   多一层底色会让玻璃里出现第二种白；
 * - 未读徽标贴图标右上角（top 7 / 右偏移 20），渐变红 + 1.5dp 白描边。
 *
 * 底下是 Haze 真模糊（API 32+）。API 31 没有 RenderEffect，只能把底色提到 90%。
 */
@Composable
fun GlassNavBar(
    tabs: List<GlassTab>,
    currentRoute: String?,
    onSelect: (String) -> Unit,
    hazeState: HazeState?,
    modifier: Modifier = Modifier,
    unread: Int = 0,
    /**
     * 按 tab 给角标数量（目前只有相册用：等自己确认的删除请求数）。
     * 聊天未读仍走 [unread]，两条通道互不覆盖。
     */
    badges: Map<String, Int> = emptyMap(),
) {
    val blurSupported = Build.VERSION.SDK_INT >= 32
    val activeHaze = if (blurSupported) hazeState else null

    Box(modifier = modifier.fillMaxWidth()) {
        // 底部通栏虚化带：胶囊是悬浮的，缝隙里会露出没糊过的正文
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .height(NavBarBottomGap)
                .then(
                    if (activeHaze != null) {
                        Modifier.hazeChild(
                            state = activeHaze,
                            style = HazeStyle(
                                tint = Color.Transparent,
                                blurRadius = 18.dp,
                                noiseFactor = 0f,
                            ),
                        )
                    } else {
                        Modifier
                    },
                )
                // 越靠下越白：内容到屏幕最下沿彻底消失，不留半截字
                .background(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        1f to Color(0xCCF6F8FB),
                    ),
                ),
        )

        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = NavBarSideGap, end = NavBarSideGap, bottom = NavBarBottomGap)
                .height(NavBarHeight)
                .then(
                    if (activeHaze != null) {
                        Modifier.hazeChild(
                            state = activeHaze,
                            shape = RoundedCornerShape(32.dp),
                            style = HazeStyle(
                                tint = Color.Transparent,
                                blurRadius = 26.dp,
                                noiseFactor = 0f,
                            ),
                        )
                    } else {
                        Modifier
                    },
                )
                .glassSurface(
                    shape = RoundedCornerShape(32.dp),
                    shadowElevation = 12.dp,
                    soft = true,
                    fillTop = if (blurSupported) 0.82f else 0.94f,
                    fillBottom = if (blurSupported) 0.58f else 0.86f,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            tabs.forEach { tab ->
                val count = if (tab.route == "chat") unread else badges[tab.route] ?: 0
                GlassNavItem(
                    tab = tab,
                    selected = tab.route == currentRoute,
                    unread = count,
                    modifier = Modifier.weight(1f),
                    onClick = { onSelect(tab.route) },
                )
            }
        }
    }
}

@Composable
private fun GlassNavItem(
    tab: GlassTab,
    selected: Boolean,
    unread: Int,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val color by animateColorAsState(
        targetValue = if (selected) BrandBlue else InkFaint,
        animationSpec = tween(Motion.DurationFast, easing = Motion.StandardEasing),
        label = "navItemColor",
    )
    // 选中态：图标上浮 1dp + 放大 8%（规范 .tl-tabitem.on .tl-ico）
    val lift by animateFloatAsState(
        targetValue = if (selected) 1f else 0f,
        animationSpec = tween(Motion.DurationBase, easing = Motion.EnterEasing),
        label = "navItemLift",
    )
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val press by animateFloatAsState(if (pressed) 0.88f else 1f, tween(120), label = "navPress")

    Column(
        modifier = modifier
            .height(NavBarHeight)
            .clip(RoundedCornerShape(24.dp))
            .then(
                Modifier.background(
                    Color.White.copy(alpha = if (pressed) 0.28f else 0f),
                ),
            )
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        /*
         * 角标浮在图标右上角，不参与 Box 尺寸计算。
         * 原来用 padding(start=20dp) 把它「撑」出去，未读数一出现就把整个 tab
         * 顶宽、图标被挤到一边 —— 就是「消息提示和图标抢位置」。
         */
        Box(
            modifier = Modifier.size(26.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = tab.icon,
                contentDescription = tab.label,
                modifier = Modifier
                    .size(21.dp)
                    .graphicsLayer {
                        translationY = -1.dp.toPx() * lift
                        val s = press * (1f + 0.08f * lift)
                        scaleX = s
                        scaleY = s
                    },
                tint = color,
            )
            if (unread > 0) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 8.dp, y = (-7).dp)
                        .height(16.dp)
                        .widthIn(min = 16.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Brush.linearGradient(listOf(BrandRed, BrandRose)))
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (unread > 99) "99+" else "$unread",
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1,
                    )
                }
            }
        }
        Spacer(Modifier.height(3.dp))
        Text(
            text = tab.label,
            fontSize = 9.5.sp,
            color = color,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.5.sp,
            maxLines = 1,
        )
    }
}
