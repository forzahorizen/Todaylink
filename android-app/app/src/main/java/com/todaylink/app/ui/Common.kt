package com.todaylink.app.ui

import android.graphics.Paint
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.todaylink.app.core.GeoUtils
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.glass.glassSurface
import com.todaylink.app.ui.theme.BrandAmber
import com.todaylink.app.ui.theme.BrandAmberSoft
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandBlueSoft
import com.todaylink.app.ui.theme.BrandGreen
import com.todaylink.app.ui.theme.BrandGreenSoft
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.BrandRedSoft
import com.todaylink.app.ui.theme.BrandSky
import com.todaylink.app.ui.theme.BrandSkySoft
import com.todaylink.app.ui.theme.GlassToken
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.Line
import com.todaylink.app.ui.theme.LineSoft
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.Radius
import com.todaylink.app.ui.theme.Space
import com.todaylink.app.ui.theme.TlType

/* ────────────────────────────────────────────────────────────────
 * 设计规范组件库
 *
 * 所有尺寸、字号、灰度遵循项目 UI 设计规范，
 * 注释里保留规范类名（.tl-card / .tl-stat / .tl-pill …），便于逐条对照。
 * 页面里不要再出现裸的 RoundedCornerShape / Color(0x…) / fontSize。
 * ──────────────────────────────────────────────────────────────── */

/** 号数外观：设计规范数字用 Bahnschrift/DIN，这里用等宽数字特性近似 */
private val NumberStyle = TextStyle(fontFeatureSettings = "tnum")

/**
 * 主卡片（规范 `.tl-card` + `.tl-card-pad`）。
 *
 * 15dp 上下 / 16dp 左右内边距，卡片之间 12dp —— 和设计规范一致。
 * 之前是 16dp 四边 + 12dp 间距，看起来「卡片很胖、内容很挤」。
 */
@Composable
fun TodayCard(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 15.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .glassSurface(shape = Radius.cardShape)
            .padding(contentPadding),
        content = content,
    )
}

/** 可点击卡片：按下缩到 96%（规范 `.tl-card-press:active`） */
@Composable
fun PressableCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 15.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.96f else 1f,
        animationSpec = tween(180),
        label = "cardPress",
    )
    Column(
        modifier = modifier
            .fillMaxWidth()
            .scale(scale)
            .clip(Radius.cardShape)
            .glassSurface(shape = Radius.cardShape, shadowElevation = 8.dp)
            .clickableNoRipple(interaction, true, onClick)
            .padding(contentPadding),
        content = content,
    )
}

/**
 * 卡片标题行（规范 `.tl-sec-h`）。
 *
 * 标题 14.5sp/650、说明 10.5sp 灰、右侧动作 11.5sp 蓝 —— 三者在**同一基线**上，
 * 说明不换行。之前说明另起一行，导致「对方设备」这类卡片的头部高出一倍，
 * 和下面 4 个 tile 的比例失衡。
 */
@Composable
fun SectionTitle(
    title: String,
    subtitle: String? = null,
    trailing: @Composable (() -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            style = TlType.secTitle,
            color = Ink,
            maxLines = 1,
            modifier = Modifier.alignByBaseline(),
        )
        if (!subtitle.isNullOrBlank()) {
            Spacer(Modifier.width(8.dp))
            Text(
                subtitle,
                style = TlType.secDesc,
                color = InkFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .alignByBaseline(),
            )
        } else {
            Spacer(Modifier.weight(1f))
        }
        if (trailing != null) {
            Spacer(Modifier.weight(1f))
            Box(Modifier.align(Alignment.CenterVertically)) { trailing() }
        }
    }
}

/** 卡片右上角的文字动作（规范 `.tl-sec-a`）：蓝色小字 + 12dp 箭头 */
@Composable
fun SectionAction(text: String, onClick: () -> Unit) {
    Row(
        Modifier
            .clip(PillShape)
            .tapable(onClick)
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = TlType.secAction, color = BrandBlue)
        Icon(
            TodayChevron,
            contentDescription = null,
            tint = BrandBlue,
            modifier = Modifier.size(12.dp),
        )
    }
}

/**
 * 统计块（规范 `.tl-stat`）。
 *
 * 三处和旧版的差别：
 * - 顶部 2.5dp 的**色条**（左右各缩进 18%）—— 四格并排时，靠这条色区分语义，
 *   比把数字染成四种颜色克制得多；
 * - 数值 20sp 居中、单位 9.5sp 紧随；
 * - 玻璃底 + 15dp 圆角，比旧版的浅灰实底更轻。
 */
@Composable
fun StatTile(
    label: String,
    value: String,
    hint: String? = null,
    modifier: Modifier = Modifier,
    accent: Color = BrandBlue,
    unit: String? = null,
) {
    val (number, embeddedUnit) = remember(value) {
        val idx = value.indexOf(' ')
        if (idx > 0) value.substring(0, idx) to value.substring(idx + 1) else value to null
    }
    val resolvedUnit = unit ?: embeddedUnit
    val valueStyle = if (number.length >= 5) TlType.infoValue.copy(fontWeight = FontWeight.SemiBold) else TlType.statValue

    Column(
        modifier = modifier
            .glassSurface(shape = Radius.statShape, shadowElevation = 6.dp)
            .padding(top = 3.dp)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // 顶部色条：只占中间 64%，两端留白让它像「一条指示线」而不是「一个边框」
        Box(
            Modifier
                .padding(bottom = 7.dp)
                .fillMaxWidth(0.64f)
                .height(2.5.dp)
                .clip(RoundedCornerShape(bottomStart = 4.dp, bottomEnd = 4.dp))
                .background(accent.copy(alpha = 0.85f)),
        )
        Text(label, style = TlType.statLabel, color = InkSoft, maxLines = 1)
        Spacer(Modifier.height(3.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                number,
                style = valueStyle.merge(NumberStyle),
                color = Ink,
                maxLines = 1,
                softWrap = false,
            )
            if (!resolvedUnit.isNullOrBlank()) {
                Text(
                    resolvedUnit,
                    style = TlType.statUnit,
                    color = InkFaint,
                    maxLines = 1,
                    modifier = Modifier.padding(start = 2.dp, bottom = 2.dp),
                )
            }
        }
        if (!hint.isNullOrBlank()) {
            Text(
                hint,
                style = TlType.statUnit,
                color = InkFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 胶囊标签（规范 `.tl-pill`）。tone 决定「浅底 + 深字 + 淡边」 */
enum class PillTone { Green, Blue, Amber, Red, Gray, Sky }

@Composable
fun Pill(
    text: String,
    color: Color = BrandBlue,
    modifier: Modifier = Modifier,
    tone: PillTone? = null,
    dot: Boolean = false,
) {
    val (bg, fg, brd) = when (tone) {
        PillTone.Green -> Triple(BrandGreenSoft, Color(0xFF047857), BrandGreen.copy(alpha = 0.25f))
        PillTone.Blue -> Triple(BrandBlueSoft, Color(0xFF1D4ED8), BrandBlue.copy(alpha = 0.22f))
        PillTone.Amber -> Triple(BrandAmberSoft, Color(0xFFB45309), BrandAmber.copy(alpha = 0.30f))
        PillTone.Red -> Triple(BrandRedSoft, Color(0xFFB91C1C), BrandRed.copy(alpha = 0.25f))
        PillTone.Sky -> Triple(BrandSkySoft, Color(0xFF0369A1), BrandSky.copy(alpha = 0.25f))
        PillTone.Gray, null -> Triple(Color(0xFFF1F5F9), InkSoft, Color(0x3364748B))
    }
    val ink = if (tone == null) color else fg
    val surface = if (tone == null) color.copy(alpha = 0.12f) else bg
    Row(
        modifier
            .clip(PillShape)
            .background(surface)
            .then(if (tone != null) Modifier.border(1.dp, brd, PillShape) else Modifier)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (dot) {
            Box(Modifier.size(5.dp).clip(PillShape).background(ink))
            Spacer(Modifier.width(4.dp))
        }
        Text(text, style = TlType.pill, color = ink, maxLines = 1)
    }
}

/**
 * 空态（规范 `.tl-empty`）：46dp 圆角图标块 + 一句标题 + 一句说明。
 * 旧版只有两行灰字，占着 96dp 的高度却没有任何视觉锚点。
 */
@Composable
fun EmptyState(
    title: String,
    hint: String? = null,
    icon: ImageVector? = null,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (icon != null) {
            Box(
                Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xCCF1F5F9))
                    .border(1.dp, Line, RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = InkFaint, modifier = Modifier.size(22.dp))
            }
            Spacer(Modifier.height(8.dp))
        }
        Text(title, style = TlType.info.copy(fontWeight = FontWeight.SemiBold), color = InkSoft)
        if (!hint.isNullOrBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                hint,
                style = TlType.secDesc,
                color = InkFaint,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
    }
}

/**
 * 信息行（规范 `.tl-inforow`）：左键右值，行间 1px 淡分隔，最后一行没有线。
 * 值默认用等宽数字（精度、距离、时间），纯文本传 [textual] 关掉。
 */
@Composable
fun InfoRow(
    label: String,
    value: String,
    icon: ImageVector? = null,
    textual: Boolean = false,
    last: Boolean = false,
    valueColor: Color = Ink,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 9.5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 值文本必须限宽（weight）并靠右，否则长地址会先占满整行、
        // 把 weight 标签挤成 0 宽，出现标签和值重叠错位
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = InkSoft, modifier = Modifier.size(13.dp))
            Spacer(Modifier.width(7.dp))
        }
        Text(label, style = TlType.info, color = InkSoft, maxLines = 1)
        Spacer(Modifier.width(12.dp))
        Text(
            value,
            style = if (textual) TlType.info else TlType.infoValue.merge(NumberStyle),
            color = valueColor,
            textAlign = TextAlign.End,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
    if (!last) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(LineSoft))
    }
}

/**
 * 迷你列表行（规范 `.tl-minirow`）：时间 / 图标 / 正文 / 右侧摘要。
 * 首页「时间轴」「操作记录」两张卡用它，替代原来的整块卡片跳转。
 */
@Composable
fun MiniRow(
    time: String,
    icon: ImageVector,
    text: String,
    trailing: String? = null,
    iconTint: Color = InkSoft,
    last: Boolean = false,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            time,
            style = TlType.pill.merge(NumberStyle),
            color = InkFaint,
            maxLines = 1,
            modifier = Modifier.width(36.dp),
        )
        Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(13.dp))
        Spacer(Modifier.width(9.dp))
        Text(
            text,
            style = TlType.bodySm,
            color = Ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(trailing, style = TlType.secDesc, color = InkSoft, maxLines = 1)
                Icon(
                    TodayChevron,
                    contentDescription = null,
                    tint = InkFaint,
                    modifier = Modifier.size(12.dp),
                )
            }
        }
    }
    if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(LineSoft))
}

/**
 * 设备小格（规范 `.tl-devtile`）：30dp 彩色图标块 + 标签 + 数值。
 * 首页「对方设备」2×2 用它 —— 旧版是三个统计块横排，「今日/本月流量」被挤掉了。
 */
@Composable
fun DeviceTile(
    icon: ImageVector,
    iconTint: Color,
    iconBg: Color,
    label: String,
    value: String,
    unit: String? = null,
    modifier: Modifier = Modifier,
    valueSize: androidx.compose.ui.unit.TextUnit = 13.sp,
) {
    Row(
        modifier
            .clip(Radius.tileShape)
            .background(Color(0x80FFFFFF))
            .border(1.dp, Color(0xD9FFFFFF), Radius.tileShape)
            .padding(horizontal = 11.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(30.dp).clip(RoundedCornerShape(10.dp)).background(iconBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(16.dp))
        }
        Spacer(Modifier.width(9.dp))
        Column {
            Text(label, style = TlType.statUnit, color = InkSoft, maxLines = 1)
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    value,
                    style = TlType.rowTitle.copy(fontSize = valueSize, fontWeight = FontWeight.SemiBold),
                    color = Ink,
                    maxLines = 1,
                )
                if (!unit.isNullOrBlank()) {
                    Text(
                        unit,
                        style = TlType.statUnit,
                        color = InkFaint,
                        modifier = Modifier.padding(start = 2.dp, bottom = 1.dp),
                    )
                }
            }
        }
    }
}

/** 主按钮（规范 `.tl-btn.primary`）：蓝→青渐变胶囊 + 白描边 + 投影 */
@Composable
fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    loading: Boolean = false,
) {
    GradientButton(
        text = text,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled && !loading,
        loading = loading,
        gradient = listOf(BrandBlue.copy(alpha = 0.94f), BrandSky.copy(alpha = 0.88f)),
        contentColor = Color.White,
        containerBorder = Color(0x73FFFFFF),
    )
}

/** 次按钮（规范 `.tl-btn.ghost`）：玻璃底 + 深色字 */
@Composable
fun GhostButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    loading: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.95f else 1f, tween(200), label = "ghostPress")
    Box(
        modifier
            .scale(scale)
            .clip(PillShape)
            .glassSurface(shape = PillShape, shadowElevation = 6.dp)
            // 规范里的 ghost 是「白玻璃 + 白描边」，但那套成立的前提是背景有颜色。
            // 放在本工程的白色卡片上，白描边和白卡同色 → 按钮整块消失（截图里像一行纯文字）。
            // 这里压一条淡蓝细线，只在白底上起作用，深色/地图上依旧几乎看不见。
            .border(1.dp, BrandBlue.copy(alpha = 0.20f), PillShape)
            .clickableNoRipple(interaction, enabled) { onClick() }
            .padding(horizontal = 24.dp, vertical = 13.dp)
            .then(if (enabled) Modifier else Modifier.background(Color.Transparent)),
        contentAlignment = Alignment.Center,
    ) {
        if (loading) {
            androidx.compose.material3.CircularProgressIndicator(
                modifier = Modifier.size(15.dp),
                strokeWidth = 2.dp,
                color = BrandBlue,
            )
        } else {
            Text(text, style = TlType.button, color = if (enabled) Ink else InkFaint.copy(alpha = 0.45f))
        }
    }
}

@Composable
private fun GradientButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    loading: Boolean,
    gradient: List<Color>,
    contentColor: Color,
    containerBorder: Color,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.95f else 1f, tween(200), label = "gradientPress")
    Box(
        modifier
            .scale(scale)
            .clip(PillShape)
            .background(
                Brush.linearGradient(
                    colors = gradient.map { if (enabled) it else it.copy(alpha = 0.35f) },
                    start = Offset.Zero,
                    end = Offset(600f, 600f),
                ),
            )
            .border(1.dp, if (enabled) containerBorder else Color(0x33FFFFFF), PillShape)
            .clickableNoRipple(interaction, enabled) { onClick() }
            .padding(horizontal = 24.dp, vertical = 13.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (loading) {
            androidx.compose.material3.CircularProgressIndicator(
                modifier = Modifier.size(15.dp),
                strokeWidth = 2.dp,
                color = contentColor,
            )
        } else {
            Text(text, style = TlType.button, color = if (enabled) contentColor else contentColor.copy(alpha = 0.5f))
        }
    }
}

/**
 * 开关（规范 `.tl-switch`）：48×28 轨道，开启时蓝青渐变 + 外发光，旋钮 22dp。
 * 默认 M3 Switch 的轨道 52×32、拇指 20dp，放在 10.5sp 的说明文字旁边偏大。
 */
@Composable
fun TlSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    mini: Boolean = false,
) {
    val w = if (mini) 40.dp else 48.dp
    val h = if (mini) 24.dp else 28.dp
    val knob = if (mini) 18.dp else 22.dp
    val knobOffset by animateFloatAsState(
        targetValue = if (checked) (w - knob - 4.dp).value else 0f,
        animationSpec = tween(240),
        label = "switchKnob",
    )
    val track by animateFloatAsState(if (checked) 1f else 0f, tween(240), label = "switchTrack")
    val switchInteraction = remember { MutableInteractionSource() }

    Box(
        modifier
            .size(width = w, height = h)
            .clip(PillShape)
            .background(
                if (checked) {
                    Brush.linearGradient(
                        listOf(
                            BrandBlue.copy(alpha = 0.55f + 0.45f * track),
                            BrandSky.copy(alpha = 0.45f + 0.43f * track),
                        ),
                        start = Offset.Zero,
                        end = Offset(w.value * 3f, h.value * 3f),
                    )
                } else {
                    Brush.linearGradient(listOf(Color(0xFFE2E8F0), Color(0xFFE2E8F0)))
                },
            )
            .then(
                if (checked) Modifier.border(1.dp, Color(0x66FFFFFF), PillShape) else Modifier,
            )
            .clickableNoRipple(switchInteraction, enabled) { onCheckedChange(!checked) }
            .padding(2.dp),
    ) {
        Box(
            Modifier
                .padding(start = knobOffset.dp)
                .size(knob)
                .clip(PillShape)
                .background(Color.White),
        )
    }
}

/**
 * 输入框（规范 `.tl-field`）：50dp 胶囊、玻璃底、白描边、聚焦蓝色光圈。
 *
 * 用 BasicTextField 而不是 OutlinedTextField：M3 的输入框有 56dp 高度、
 * 内部还有 label 动画和 16dp 的水平内边距，和设计规范的胶囊形态对不上。
 */
@Composable
fun TlField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    leading: ImageVector? = null,
    /** 固定前缀（如 https://）：只展示、不可编辑，用户只填后面的域名或 IP */
    prefix: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    keyboardType: androidx.compose.ui.text.input.KeyboardType = androidx.compose.ui.text.input.KeyboardType.Text,
    visualTransformation: androidx.compose.ui.text.input.VisualTransformation =
        androidx.compose.ui.text.input.VisualTransformation.None,
    singleLine: Boolean = true,
    height: Dp = 50.dp,
    /** 非空时用实色底，避免在白色弹窗上“看不见输入框” */
    backgroundColor: Color? = null,
    borderColor: Color? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val ring by animateFloatAsState(if (focused) 1f else 0f, tween(200), label = "fieldRing")
    Row(
        modifier
            .fillMaxWidth()
            .height(height)
            .clip(PillShape)
            .then(
                if (backgroundColor != null) {
                    Modifier.background(backgroundColor)
                } else {
                    Modifier.background(
                        Brush.linearGradient(
                            listOf(Color(0xB3FFFFFF), Color(0x6BFFFFFF)),
                            start = Offset.Zero,
                            end = Offset(600f, 200f),
                        ),
                    )
                },
            )
            .border(
                width = 1.dp,
                color = if (focused) Color(0xE660A5FA) else (borderColor ?: Color(0xEBFFFFFF)),
                shape = PillShape,
            )
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            Icon(
                leading,
                contentDescription = null,
                tint = if (focused) BrandBlue else InkFaint,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(10.dp))
        }
        if (prefix != null) {
            // 协议锁死：用户只能填域名/IP，避免手滑打成 http:// 或漏协议
            Text(prefix, style = TlType.field, color = InkFaint, maxLines = 1)
            Spacer(Modifier.width(2.dp))
        }
        androidx.compose.foundation.text.BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = singleLine,
            textStyle = TlType.field.copy(color = Ink),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(BrandBlue),
            visualTransformation = visualTransformation,
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = keyboardType),
            interactionSource = interaction,
            modifier = Modifier.weight(1f),
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) {
                        Text(placeholder, style = TlType.field, color = InkFaint, maxLines = 1)
                    }
                    inner()
                }
            },
        )
        trailing?.invoke()
    }
}

/** 去掉 Material ripple 的点击：玻璃上叠 12% 灰状态层会留一块脏斑 */
fun Modifier.clickableNoRipple(
    interaction: MutableInteractionSource,
    enabled: Boolean = true,
    onClick: () -> Unit,
): Modifier = this.clickable(
    interactionSource = interaction,
    indication = null,
    enabled = enabled,
    onClick = onClick,
)

/**
 * 便捷版：内部自己 remember 一个 InteractionSource（只能在 Composable 里调用）。
 *
 * 1.1.4：统一加按压缩放。之前只有主按钮/次按钮有动效，刷新、返回、行内操作这些
 * 都是「点了没反应」，尤其玻璃背景上连 ripple 都被去掉了，用户会怀疑没点上。
 * 缩放放在这里是因为它覆盖面最广——所有用 tapable 的控件一次到位。
 */
@Composable
fun Modifier.tapable(onClick: () -> Unit): Modifier {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.96f else 1f,
        animationSpec = tween(110),
        label = "tapScale",
    )
    return this
        .scale(scale)
        .clickableNoRipple(source, true, onClick)
}

/** 12dp 细箭头（规范里 `chevron` 图标） */
val TodayChevron: ImageVector
    get() = com.todaylink.app.ui.glass.TlIcons.Chevron

/**
 * 共享查看设备提示条。
 * 这台手机是「原手机同意后共享进来」的：能看、能发消息、也能上传自己的位置与手机状态，
 * 但账号级设置（资料 / 状态 / 共享范围 / 解绑 / 撤销设备）一律只读。
 */
@Composable
fun ReadOnlyDeviceBanner(modifier: Modifier = Modifier, text: String = "") {
    Row(
        modifier
            .fillMaxWidth()
            .clip(Radius.chipShape)
            .background(Color(0xD9F0F9FF))
            .border(1.dp, BrandSky.copy(alpha = 0.30f), Radius.chipShape)
            .padding(horizontal = 13.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(Modifier.padding(top = 3.dp).size(6.dp).clip(PillShape).background(BrandSky))
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                "共享查看设备",
                style = TlType.info.copy(fontWeight = FontWeight.SemiBold),
                color = com.todaylink.app.ui.theme.BrandSkyInk,
            )
            Text(
                text.ifBlank { "这台手机由原手机授权共享：可以查看和发消息，不能修改账号设置。" },
                style = TlType.secDesc,
                color = Color(0xFF0369A1),
            )
        }
    }
}

/**
 * 在画布上画一行水平垂直都居中的文字。
 *
 * 之前是 `drawText(text, w / 2f - 80f, h / 2f, paint)` —— 那个 80 是照着某台
 * 手机的字宽试出来的，换个屏幕宽度、换个系统字号就偏了。
 * 这里用 `measureText` 量真实宽度再减一半，纵向用 ascent/descent 算基线。
 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawCenteredText(
    text: String,
    paint: Paint,
    centerX: Float,
    centerY: Float,
) {
    val tw = paint.measureText(text)
    val baseline = centerY - (paint.ascent() + paint.descent()) / 2f
    drawContext.canvas.nativeCanvas.drawText(text, centerX - tw / 2f, baseline, paint)
}

/** 无底图双点视图：等待接入地图 SDK 时的兜底 */
@Composable
fun TwoPointMap(
    ownLat: Double?,
    ownLon: Double?,
    partnerLat: Double?,
    partnerLon: Double?,
    modifier: Modifier = Modifier,
) {
    val ownPaint = remember {
        Paint().apply {
            color = android.graphics.Color.rgb(37, 99, 235)
            isAntiAlias = true
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
    }
    val partnerPaint = remember {
        Paint().apply {
            color = android.graphics.Color.rgb(239, 68, 68)
            isAntiAlias = true
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
    }

    androidx.compose.foundation.Canvas(
        modifier
            .fillMaxWidth()
            .height(220.dp)
            .clip(Radius.cardShape)
            .background(Color.White.copy(alpha = 0.6f)),
    ) {
        val w = size.width
        val h = size.height
        val grid = LineSoft
        for (i in 1..4) {
            val y = h * i / 5f
            drawLine(grid, Offset(0f, y), Offset(w, y), strokeWidth = 1.dp.toPx())
            val x = w * i / 5f
            drawLine(grid, Offset(x, 0f), Offset(x, h), strokeWidth = 1.dp.toPx())
        }
        val labelSize = 12.sp.toPx()
        ownPaint.textSize = labelSize
        partnerPaint.textSize = labelSize
        if (ownLat == null || ownLon == null || partnerLat == null || partnerLon == null) {
            drawCenteredText("等待双方位置…", ownPaint, w / 2f, h / 2f)
            return@Canvas
        }
        val pad = 20.dp.toPx()
        val minLat = minOf(ownLat, partnerLat) - 0.0008
        val maxLat = maxOf(ownLat, partnerLat) + 0.0008
        val minLon = minOf(ownLon, partnerLon) - 0.0008
        val maxLon = maxOf(ownLon, partnerLon) + 0.0008
        fun xOf(lon: Double): Float = pad + ((lon - minLon) / (maxLon - minLon)).toFloat() * (w - pad * 2)
        fun yOf(lat: Double): Float = h - pad - ((lat - minLat) / (maxLat - minLat)).toFloat() * (h - pad * 2)
        val ox = xOf(ownLon)
        val oy = yOf(ownLat)
        val px = xOf(partnerLon)
        val py = yOf(partnerLat)
        drawLine(Line, Offset(ox, oy), Offset(px, py), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        drawCircle(BrandBlue, 7.dp.toPx(), Offset(ox, oy))
        drawCircle(Color.White, 2.5.dp.toPx(), Offset(ox, oy))
        drawCircle(BrandRed, 7.dp.toPx(), Offset(px, py))
        drawCircle(Color.White, 2.5.dp.toPx(), Offset(px, py))
        val labelDx = 9.dp.toPx()
        val labelDy = 8.dp.toPx()
        drawContext.canvas.nativeCanvas.drawText("我", ox + labelDx, oy - labelDy, ownPaint)
        drawContext.canvas.nativeCanvas.drawText("TA", px + labelDx, py - labelDy, partnerPaint)
    }
}

/** 单条行程的轨迹画布：解析 "lat,lon;lat,lon" 并自动缩放 */
@Composable
fun PolylineMap(polyline: String, modifier: Modifier = Modifier) {
    val coords = remember(polyline) {
        polyline.split(';').mapNotNull { seg ->
            val parts = seg.split(',')
            if (parts.size != 2) return@mapNotNull null
            val lat = parts[0].trim().toDoubleOrNull() ?: return@mapNotNull null
            val lon = parts[1].trim().toDoubleOrNull() ?: return@mapNotNull null
            lat to lon
        }
    }
    val emptyPaint = remember {
        Paint().apply {
            color = android.graphics.Color.rgb(100, 116, 139)
            isAntiAlias = true
        }
    }

    androidx.compose.foundation.Canvas(
        modifier
            .fillMaxWidth()
            .height(240.dp)
            .clip(Radius.cardShape)
            .background(Color.White.copy(alpha = 0.6f)),
    ) {
        val w = size.width
        val h = size.height
        val grid = LineSoft
        for (i in 1..4) {
            val y = h * i / 5f
            drawLine(grid, Offset(0f, y), Offset(w, y), strokeWidth = 1.dp.toPx())
            val x = w * i / 5f
            drawLine(grid, Offset(x, 0f), Offset(x, h), strokeWidth = 1.dp.toPx())
        }
        if (coords.size < 2) {
            emptyPaint.textSize = 12.sp.toPx()
            drawCenteredText("暂无轨迹", emptyPaint, w / 2f, h / 2f)
            return@Canvas
        }
        val pad = 16.dp.toPx()
        val minLat = coords.minOf { it.first }
        val maxLat = coords.maxOf { it.first }
        val minLon = coords.minOf { it.second }
        val maxLon = coords.maxOf { it.second }
        val latSpan = (maxLat - minLat).coerceAtLeast(0.0002)
        val lonSpan = (maxLon - minLon).coerceAtLeast(0.0002)
        fun xOf(lon: Double): Float = pad + ((lon - minLon) / lonSpan).toFloat() * (w - pad * 2)
        fun yOf(lat: Double): Float = h - pad - ((lat - minLat) / latSpan).toFloat() * (h - pad * 2)
        val path = Path()
        coords.forEachIndexed { index, (lat, lon) ->
            val x = xOf(lon)
            val y = yOf(lat)
            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(
            path,
            BrandBlue,
            style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
        val (startLat, startLon) = coords.first()
        val (endLat, endLon) = coords.last()
        drawCircle(BrandGreen, 5.dp.toPx(), Offset(xOf(startLon), yOf(startLat)))
        drawCircle(BrandRed, 5.dp.toPx(), Offset(xOf(endLon), yOf(endLat)))
    }
}

/** 地图图例：只说明标记是头像、坐标已纠偏，不再画色点 */
@Composable
fun LegendRow() {
    Text(
        "地图标记为双方头像 · 已做 GCJ-02 校正",
        style = TlType.secDesc,
        color = InkSoft,
    )
}

fun distanceText(meters: Double?): String = when {
    meters == null -> "--"
    meters < 1000 -> "${meters.toInt()} m"
    else -> GeoUtils.formatDistance(meters)
}

/**
 * 大号距离展示：「21」+ 小一号的「m」。
 * 数字和单位分两个 Text、贴同一基线，任何字号下都不会裂开。
 */
@Composable
fun DistanceText(
    meters: Double?,
    modifier: Modifier = Modifier,
    color: Color = BrandBlue,
    numberStyle: TextStyle = TlType.statValue.copy(fontSize = 40.sp),
) {
    val raw = distanceText(meters)
    val idx = raw.indexOf(' ')
    val number = if (idx > 0) raw.substring(0, idx) else raw
    val unit = if (idx > 0) raw.substring(idx + 1) else null
    Row(modifier) {
        Text(
            number,
            style = numberStyle.merge(NumberStyle),
            fontWeight = FontWeight.Bold,
            color = color,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.alignByBaseline(),
        )
        if (unit != null) {
            Spacer(Modifier.width(Space.xs))
            Text(
                unit,
                style = TlType.info.copy(fontWeight = FontWeight.Medium),
                color = InkSoft,
                maxLines = 1,
                modifier = Modifier.alignByBaseline(),
            )
        }
    }
}

/* ────────────────────────────────────────────────────────────────
 * 二级页页头（设计规范 `PanelHead` / `.tl-panel-head`）
 *
 * 设计规范：58px 顶部留白 → 36px 圆形玻璃返回 → 17px/700 标题 + 10.5px 副标 → 右侧 34px 玻璃圆钮。
 * Android 用 statusBarsPadding 顶掉状态栏，其余尺寸与设计规范一致。
 * ──────────────────────────────────────────────────────────────── */

@Composable
fun TlPanelHead(
    title: String,
    onBack: () -> Unit,
    sub: String? = null,
    modifier: Modifier = Modifier,
    /** 外层已经有 16dp 边距时传 0 */
    horizontalPadding: Dp = 16.dp,
    topPadding: Dp = 10.dp,
    bottomPadding: Dp = 10.dp,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier
            .fillMaxWidth()
            // 状态栏留白由外层 Scaffold 的 padding 统一顶掉了，这里不再重复 statusBarsPadding
            .padding(
                start = horizontalPadding,
                end = horizontalPadding,
                top = topPadding,
                bottom = bottomPadding,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // .tl-back
        Box(
            Modifier
                .size(36.dp)
                .glassSurface(CircleShape, soft = true)
                .tapable(onBack),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                TlIcons.Back,
                contentDescription = "返回",
                tint = Ink,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = TlType.panelTitle,
                color = Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!sub.isNullOrBlank()) {
                Text(
                    sub,
                    style = TlType.panelSub,
                    color = InkSoft,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = actions,
        )
    }
}

/** .tl-iconbtn：34dp 玻璃圆钮，右侧工具位 */
@Composable
fun TlIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    tint: Color = InkSoft,
    enabled: Boolean = true,
) {
    Box(
        Modifier
            .size(34.dp)
            .glassSurface(CircleShape, soft = true, shadowElevation = 6.dp)
            .then(if (enabled) Modifier.tapable(onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription, tint = tint, modifier = Modifier.size(17.dp))
    }
}

/** 工具位的小号转圈（刷新中） */
@Composable
fun TlSpinner(size: Dp = 15.dp) {
    androidx.compose.material3.CircularProgressIndicator(
        modifier = Modifier.size(size),
        strokeWidth = 1.8.dp,
        color = BrandBlue,
    )
}

/* ────────────────────────────────────────────────────────────────
 * 玻璃对话框（规范 `.tl-dialog`）
 *
 * 52dp 渐变图标块 → 16.5sp/750 标题 → 12sp/1.8 行高正文 → 两个胶囊按钮。
 * 背景 150° 白 92%→72% 玻璃 + 26dp 圆角，替掉 Material AlertDialog 的白底方块。
 * ──────────────────────────────────────────────────────────────── */

@Composable
fun TlDialog(
    icon: ImageVector,
    title: String,
    onDismiss: () -> Unit,
    iconGradient: List<Color> = listOf(BrandBlue, BrandSky),
    content: @Composable ColumnScope.() -> Unit,
    buttons: @Composable RowScope.() -> Unit,
) {
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .padding(horizontal = 32.dp)
                .widthIn(max = 320.dp)
                .fillMaxWidth()
                // 设计规范里对话框底是「92% 白 + 背景模糊」。Compose 的 Dialog 开在独立窗口，
                // 拿不到下层内容做真模糊，所以这里把白度提到 100%/97% —— 不加这层补偿，
                // 后面的设置项文字会直接透上来，看起来像重影。
                .glassSurface(RoundedCornerShape(26.dp), shadowElevation = 24.dp, fillTop = 1f, fillBottom = 0.97f)
                .padding(horizontal = 22.dp, vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier
                    .size(52.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Brush.linearGradient(iconGradient)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(24.dp))
            }
            Spacer(Modifier.height(12.dp))
            Text(title, style = TlType.panelTitle.copy(fontSize = 16.5.sp), color = Ink, textAlign = TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            Column(horizontalAlignment = Alignment.CenterHorizontally, content = content)
            Spacer(Modifier.height(18.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), content = buttons)
        }
    }
}

/** 对话框按钮：主按钮蓝青渐变、危险按钮红、次按钮白玻璃，等宽 */
@Composable
fun RowScope.TlDialogButton(
    text: String,
    onClick: () -> Unit,
    primary: Boolean = false,
    danger: Boolean = false,
    enabled: Boolean = true,
) {
    val bg = when {
        danger -> Brush.linearGradient(listOf(Color(0xFFEF4444), Color(0xFFF43F5E)))
        primary -> Brush.linearGradient(listOf(BrandBlue, BrandSky))
        else -> Brush.linearGradient(listOf(Color(0xE6FFFFFF), Color(0xB3FFFFFF)))
    }
    val fg = if (primary || danger) Color.White else InkSoft
    Box(
        Modifier
            .weight(1f)
            .clip(PillShape)
            .background(bg)
            // 次按钮是白玻璃；对话框现在是不透明白，没有这条线按钮就"没了"（截图里只剩两个字）
            .then(
                if (primary || danger) Modifier
                else Modifier.border(1.dp, BrandBlue.copy(alpha = 0.20f), PillShape),
            )
            .then(if (enabled) Modifier.tapable(onClick) else Modifier)
            .padding(vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = TlType.button, color = if (enabled) fg else fg.copy(alpha = 0.5f))
    }
}
