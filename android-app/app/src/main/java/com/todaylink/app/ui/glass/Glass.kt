package com.todaylink.app.ui.glass

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.todaylink.app.ui.theme.GlassToken
import com.todaylink.app.ui.theme.PageBg
import com.todaylink.app.ui.theme.Radius

/* ────────────────────────────────────────────────────────────────
 * 液态玻璃材质 · 对齐设计规范
 *
 * 设计规范里的玻璃不是「一层半透明白」，配方是四层叠加（CSS `--glass` + `--glass-brd`
 * + `--glass-shadow`）：
 *
 * 1. **梯度填充**：135° 从 78% 白渐变到 52% 白。这是最关键的一层 ——
 *    单色半透明在白底上等于没有，在彩色上又像蒙了层雾；有落差才有「面」的感觉。
 * 2. **1dp 白描边**：rgba(255,255,255,.9)。玻璃边缘比中间亮，边界靠这条线立住。
 * 3. **顶部内高光**：inset 0 1px 0 白，模拟光源在正上方。
 * 4. **接触阴影**：8% 蓝灰、28px 扩散。不用纯黑，纯黑叠浅底会发脏。
 *
 * 关于真模糊：Compose 拿不到「身后的内容」，Modifier.blur 模糊的是自己。
 * 底部导航栏用 Haze（RenderEffect）做真模糊，正文卡片不做 —— 卡片底下是
 * 已经虚化过的光斑（GlassBackground 用径向渐变画的就是「虚化后的结果」），
 * 再糊一次没有信息增量，只有掉帧。
 * ──────────────────────────────────────────────────────────────── */

object Glass {
    /** 标准玻璃（卡片） */
    val Tint = Color(0xC7FFFFFF)

    /** 更薄：只做轻微区分 */
    val TintThin = Color(0xA3FFFFFF)

    /** 更厚：导航栏、浮动工具条（底下有 Haze 真模糊时用） */
    val TintThick = Color(0xB3FFFFFF)

    /** API 31 及以下没有 RenderEffect：靠不透明度换可读性 */
    val TintOpaque = Color(0xE6FFFFFF)

    val Shadow = GlassToken.Shadow
}

/** 顶亮底暗的折射边：左上最亮，右下渐隐 */
private val RimBrush = Brush.linearGradient(
    0f to Color(0xFFFFFFFF),
    0.55f to Color(0xB3FFFFFF),
    1f to Color(0x47FFFFFF),
)

/** 大面积薄玻璃用的柔边（导航栏、工具条） */
private val RimBrushSoft = Brush.linearGradient(
    0f to Color(0xCCFFFFFF),
    0.55f to Color(0x80FFFFFF),
    1f to Color(0x33FFFFFF),
)

/**
 * 玻璃本体。
 *
 * 填充用 `drawWithCache` 而不是 `Modifier.background(brush)`：
 * 静态的 `Brush.linearGradient` 建不出来「按控件实际尺寸走的 135°」——
 * 默认坐标系是无限的，卡片一宽，渐变就提前走完了，右上角会整块变成 52% 白。
 * 这里在测量完成后按 size 重建 brush，并缓存到下一次尺寸变化。
 */
fun Modifier.glassSurface(
    shape: Shape = Radius.cardShape,
    tint: Color = Color.Transparent,
    shadowElevation: Dp = 10.dp,
    soft: Boolean = false,
    /** 梯度两端的白度。导航栏这类要更实的，传 0.9 / 0.75 */
    fillTop: Float = GlassToken.FillTopAlpha,
    fillBottom: Float = GlassToken.FillBottomAlpha,
): Modifier = this
    .shadow(
        elevation = shadowElevation,
        shape = shape,
        clip = false,
        ambientColor = GlassToken.Shadow,
        spotColor = GlassToken.Shadow,
    )
    .clip(shape)
    .drawWithCache {
        val fill = Brush.linearGradient(
            colors = listOf(
                Color.White.copy(alpha = fillTop),
                Color.White.copy(alpha = fillBottom),
            ),
            start = Offset.Zero,
            end = Offset(size.width, size.height),
        )
        val outline = shape.createOutline(size, layoutDirection, this)
        // Outline → Path：Compose 的 drawOutline 在部分版本里不是公开 API，
        // 统一转成 Path 再用 drawPath 画，行为一致且不挑版本。
        val shapePath = Path().apply { addOutline(outline) }
        val highlight = Brush.verticalGradient(
            0f to GlassToken.TopHighlight,
            0.10f to Color.Transparent,
            0.92f to Color.Transparent,
            1f to GlassToken.BottomHighlight,
        )
        onDrawBehind {
            if (tint != Color.Transparent) drawPath(shapePath, tint)
            drawPath(shapePath, fill)
            // 顶部一条 1px 的亮线：玻璃厚度的高光面
            val stroke = 1.dp.toPx()
            drawPath(shapePath, highlight, style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke))
        }
    }
    .then(
        Modifier.border(
            width = if (soft) 0.8.dp else 1.dp,
            brush = if (soft) RimBrushSoft else RimBrush,
            shape = shape,
        ),
    )

/**
 * 玻璃卡片（规范 `.tl-card`）。正文区一律用它。
 *
 * 之前因「全站玻璃太雾」退回不透明白卡，现按设计规范重新玻璃化：
 * 区别是这次**背景光斑按设计规范的浓度压到 10~20%**（原来 50~78%），
 * 玻璃底下没有大块彩色时，78%→52% 的白梯度读起来是瓷，不是雾。
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = Radius.cardShape,
    tint: Color = Color.Transparent,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 15.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .glassSurface(shape = shape, tint = tint)
            .padding(contentPadding),
        content = content,
    )
}

/**
 * 页面背景：四团光斑（规范 `.tl-glassbg`）。
 *
 * 浓度是按设计规范设定的：蓝 20% / 青 20% / 绿 13% / 紫 10%。
 * 之前的版本为了「让导航栏玻璃透出颜色」把底部两团拉到 78% / 55%，
 * 在通栏白卡下没问题，但卡片改成玻璃之后，浓背景会直接透上来变成彩色斑块，
 * 文字对比度掉得厉害。现在的做法是「背景淡、玻璃有梯度」，靠梯度而不是靠背景色撑质感。
 *
 * 光斑用径向渐变画（渐变本身就是虚化结果），不依赖 RenderEffect，API 26 也能跑。
 */
@Composable
fun GlassBackground(modifier: Modifier = Modifier) {
    Canvas(modifier.fillMaxSize().background(PageBg)) {
        val w = size.width
        val h = size.height

        fun blob(color: Color, cx: Float, cy: Float, r: Float) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(color, color.copy(alpha = 0f)),
                    center = Offset(cx, cy),
                    radius = r,
                ),
                radius = r,
                center = Offset(cx, cy),
            )
        }

        // 左上：主蓝，对应「位置 / 在线」
        blob(Color(0x332563EB), -0.23f * w, -0.08f * h, 0.87f * w)
        // 右上：天青，错开蓝色避免整体发紫
        blob(Color(0x330EA5E9), 1.26f * w, 0.19f * h, 0.82f * w)
        // 左下：翠绿，对应「已连接 / 安全」
        blob(Color(0x2110B981), -0.15f * w, 1.05f * h, 0.77f * w)
        // 右下：淡紫，只做层次，不参与语义
        blob(Color(0x1A8B5CF6), 1.15f * w, 0.86f * h, 0.67f * w)
    }
}

/** 旧调用点兼容：20dp 玻璃卡 */
@Deprecated("用 Radius.cardShape 版本的 GlassCard", ReplaceWith("GlassCard"))
@Composable
fun GlassCardLegacy(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit,
) = GlassCard(
    modifier = modifier,
    shape = RoundedCornerShape(20.dp),
    contentPadding = contentPadding,
    content = content,
)
