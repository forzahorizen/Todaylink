package com.todaylink.app.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/* ────────────────────────────────────────────────────────────────
 * 设计令牌 · 对齐项目 UI 设计规范
 *
 * 设计规范里的 `.tl-root` 变量（--blue / --glass / --glass-brd …）就是这张表。
 * 以前每个页面各自写 0x8CFFFFFF 这种半透明白，同一个「玻璃」在不同页面
 * 出来三种灰度；现在只允许从这里取。
 *
 * 三档语义色（蓝=行动/在线，青=渐变终点，绿=已连接，琥珀=待处理，红=失联）
 * 和设计规范一一对应，不要再自己调 alpha 造颜色。
 * ──────────────────────────────────────────────────────────────── */

/** 设计规范里有、之前项目没用的两个色：消息/状态气泡的粉与紫 */
val BrandRose = Color(0xFFEC4899)
val BrandViolet = Color(0xFF8B5CF6)

/** 主色的浅色底（规范 .tl-pill.blue）与青色底（.tl-pill.sky） */
val BrandSkySoft = Color(0xFFF0F9FF)
val BrandSkyInk = Color(0xFF0369A1)
val BrandVioletSoft = Color(0xFFEDE9FE)

/**
 * 文字灰度。
 *
 * 设计规范做过一次 AA 修正：`--ink-faint` 从 #94A3B8（2.56:1，不达标）收到 #64748B。
 * 这里保持一致 —— 10sp 的小字在浅色玻璃上，原来那档灰几乎读不出来。
 */
val InkFaintAa = Color(0xFF64748B)

/**
 * 玻璃材质常量（CSS `--glass*`）。
 *
 * `FillTop/FillBottom` 是 135° 线性渐变的两端：左上 78% 白、右下 52% 白。
 * 这个差值就是「一块玻璃」和「一张白纸」的区别 —— 单色半透明看起来是磨砂塑料，
 * 有梯度才有折射感。
 */
object GlassToken {
    const val FillTopAlpha = 0.78f
    const val FillBottomAlpha = 0.52f
    val Border = Color(0xE6FFFFFF)      // rgba(255,255,255,.9)
    val BorderSoft = Color(0xB3FFFFFF)
    val Shadow = Color(0x140F172A)      // rgba(15,23,42,.08)
    val TopHighlight = Color(0xF2FFFFFF) // inset 0 1px 0 rgba(255,255,255,.95)
    val BottomHighlight = Color(0x73FFFFFF)
}

/**
 * 圆角：设计规范里 22（主卡）/ 16（统计块、时间轴卡）/ 15（设备小块、代码位）/
 * 14（工具栏、提示条）/ 26（对话框）/ 28（抽屉）。
 */
object Radius {
    val card = 22.dp
    val stat = 16.dp
    val tile = 15.dp
    val chip = 14.dp
    val dialog = 26.dp
    val sheet = 28.dp
    val icon = 12.dp

    val cardShape = RoundedCornerShape(card)
    val statShape = RoundedCornerShape(stat)
    val tileShape = RoundedCornerShape(tile)
    val chipShape = RoundedCornerShape(chip)
    val dialogShape = RoundedCornerShape(dialog)
    val sheetShape = RoundedCornerShape(topStart = sheet, topEnd = sheet)
    val iconShape = RoundedCornerShape(icon)
}

private val TlPlatformStyle = PlatformTextStyle(includeFontPadding = false)

private fun tl(
    size: Float,
    lineHeight: Float,
    weight: FontWeight = FontWeight.Normal,
    tracking: Float = 0f,
) = TextStyle(
    fontWeight = weight,
    fontSize = size.sp,
    lineHeight = lineHeight.sp,
    letterSpacing = tracking.sp,
    platformStyle = TlPlatformStyle,
    lineHeightStyle = LineHeightStyle(
        alignment = LineHeightStyle.Alignment.Center,
        trim = LineHeightStyle.Trim.None,
    ),
)

/**
 * 设计规范的排版标尺。屏幕里凡是「设计规范写了 font-size 的地方」都从这里取，
 * 不要再拿 MaterialTheme.typography 的档位去凑 —— 设计规范用的是 14.5 / 12.5 / 10.5
 * 这种半像素级字号，M3 的档位里没有对应项，硬凑就会整体大一号。
 */
object TlType {
    /** 页面大标题：规范 `.tl-head .ht` 26sp/750 */
    val head = tl(26f, 30f, FontWeight.Bold, 0.3f)

    /** 大标题下的一行状态：11.5sp */
    val headSub = tl(11.5f, 16f, FontWeight.Normal)

    /** 卡片标题：14.5sp/650 */
    val secTitle = tl(14.5f, 20f, FontWeight.SemiBold, 0.2f)

    /** 卡片标题旁的说明：10.5sp */
    val secDesc = tl(10.5f, 15f)

    /** 卡片右侧的文字按钮：11.5sp/500 */
    val secAction = tl(11.5f, 16f, FontWeight.Medium)

    /** 信息行：12.5sp */
    val info = tl(12.5f, 19f)

    /** 信息行的值：12.5sp/550 */
    val infoValue = tl(12.5f, 19f, FontWeight.Medium, 0.2f)

    /** 统计块的标签：10sp */
    val statLabel = tl(10f, 14f)

    /** 统计块的数值：20sp/650 */
    val statValue = tl(20f, 22f, FontWeight.SemiBold)

    /** 统计块的单位：9.5sp */
    val statUnit = tl(9.5f, 13f)

    /** 胶囊标签：10sp/600 */
    val pill = tl(10f, 13f, FontWeight.SemiBold, 0.2f)

    /** 按钮：14sp/600 */
    val button = tl(14f, 20f, FontWeight.SemiBold, 0.5f)

    /** 小按钮：12sp/600 */
    val buttonSm = tl(12f, 16f, FontWeight.SemiBold)

    /** 输入框：14sp */
    val field = tl(14f, 20f)

    /** 正文：13sp，行高 1.55 */
    val body = tl(13f, 20f)

    /** 小号正文：12sp */
    val bodySm = tl(12f, 18f)

    /** 注脚：9.5sp */
    val foot = tl(9.5f, 17f)

    /** 面板标题：17sp/700 */
    val panelTitle = tl(17f, 22f, FontWeight.Bold, 0.3f)

    /** 面板副标：10.5sp */
    val panelSub = tl(10.5f, 15f)

    /** 聊天对象名：16.5sp/700 */
    val chatName = tl(16.5f, 22f, FontWeight.Bold)

    /** 设置行标题：13sp/550 */
    val rowTitle = tl(13f, 18f, FontWeight.Medium)

    /** 设置行说明：10sp */
    val rowDesc = tl(10f, 14f)

    /** 设置行的值：11.5sp */
    val rowValue = tl(11.5f, 16f)

    /** 登录页产品名：27sp/750 */
    val loginName = tl(27f, 32f, FontWeight.Bold, 1f)

    /** 登录页 slogan：11.5sp，字距 2.5 */
    val loginSlogan = tl(11.5f, 16f, FontWeight.Normal, 2.5f)

    /** 资料页昵称：21sp/750 */
    val profileName = tl(21f, 26f, FontWeight.Bold)
}
