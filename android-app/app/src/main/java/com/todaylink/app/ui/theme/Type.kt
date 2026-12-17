package com.todaylink.app.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.sp

/**
 * 中文排版标尺。
 *
 * 之前直接用 `Typography()` 的默认值（Roboto 的英文标尺），中文读起来有两个问题：
 * 1. 行高偏紧：英文小写字母没有下伸部，14sp/20sp 够用；汉字是满格方块，
 *    同样的行高会显得字挤在一起，长段落（权限说明、关于卡片）尤其明显。
 * 2. 字距被拉正：M3 默认给 body 加了 0.25sp 的 letterSpacing，英文是排版习惯，
 *    中文加字距只会让词内断裂，必须归零。
 *
 * 另外统一关掉 includeFontPadding 并指定 Trim 策略：M3 默认会在文字上下留
 * 一份「给拉丁字母下伸部」的空白，中文场景下就是肉眼可见的、对不齐的间距。
 */
private val ChineseTextStyle = PlatformTextStyle(includeFontPadding = false)

private fun zh(
    size: Int,
    lineHeight: Int,
    weight: FontWeight = FontWeight.Normal,
    tracking: Double = 0.0,
) = TextStyle(
    fontFamily = FontFamily.Default,
    fontWeight = weight,
    fontSize = size.sp,
    lineHeight = lineHeight.sp,
    letterSpacing = tracking.sp,
    platformStyle = ChineseTextStyle,
    lineHeightStyle = LineHeightStyle(
        alignment = LineHeightStyle.Alignment.Center,
        trim = LineHeightStyle.Trim.None,
    ),
)

/**
 * 层级只保留 4 档，不再靠「字号差 1sp」区分：
 * Display（大数字）→ Headline（页面标题）→ Title（卡片标题）→ Body（正文）→ Label（辅助）。
 */
val TodayTypography = Typography(
    // 大数字：双方距离、统计值。字重拉满，行高压紧，避免数字上下留白过大
    displaySmall = zh(36, 42, FontWeight.Bold),
    displayMedium = zh(44, 50, FontWeight.Bold),
    displayLarge = zh(52, 58, FontWeight.Bold),

    headlineMedium = zh(28, 36, FontWeight.Bold),
    headlineSmall = zh(24, 32, FontWeight.Bold),

    titleLarge = zh(20, 28, FontWeight.SemiBold),
    titleMedium = zh(16, 24, FontWeight.SemiBold),
    titleSmall = zh(14, 20, FontWeight.SemiBold),

    bodyLarge = zh(16, 26),
    bodyMedium = zh(14, 23),
    bodySmall = zh(12, 19),

    labelLarge = zh(14, 20, FontWeight.SemiBold),
    labelMedium = zh(12, 17, FontWeight.Medium),
    labelSmall = zh(11, 16, FontWeight.Medium),
)
