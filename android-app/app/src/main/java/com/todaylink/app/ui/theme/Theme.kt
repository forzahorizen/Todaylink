package com.todaylink.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/* ────────────────────────────────────────────────────────────────
 * 品牌色
 *
 * 只保留「一个主色 + 一组语义色」，不再让界面里出现裸的十六进制。
 * 主色用蓝不是因为它好看，而是因为这类产品要传达「稳定、可信、在线」，
 * 蓝在中文语境里最不容易出错。青（BrandSky）只做渐变副色和次要强调，
 * 避免和主色抢层级。
 * ──────────────────────────────────────────────────────────────── */

/** 主色：行动点、选中态、我方标记 */
val BrandBlue = Color(0xFF2563EB)

/** 主色深压：按下态、需要更强对比的文字 */
val BrandBlueDeep = Color(0xFF1D4ED8)

/** 副色：渐变终点、次要强调 */
val BrandSky = Color(0xFF0EA5E9)

/** 在线 / 安全 / 已连接 */
val BrandGreen = Color(0xFF10B981)

/** 提醒 / 待确认 / 电量为中 */
val BrandAmber = Color(0xFFF59E0B)

/** 失联 / 危险 / 需要处理 */
val BrandRed = Color(0xFFEF4444)

/* ────────────────────────────────────────────────────────────────
 * 中性色
 *
 * 三级文字 + 三级背景 + 两级描边，够用且不会失控。
 * 之前的问题是「深灰只有一种、浅灰只有一种」，
 * 结果所有次要信息都挤在同一个灰度上，读起来没有主次。
 * ──────────────────────────────────────────────────────────────── */

/** 一级文字：标题、关键数值 */
val Ink = Color(0xFF0F172A)

/** 二级文字：正文、说明 */
val InkSoft = Color(0xFF64748B)

/**
 * 三级文字：时间戳、单位、禁用态。
 *
 * 原 #94A3B8 在 #F6F8FB 上的对比度是 2.56:1，10sp 的小字（统计标签、页脚说明、
 * 迷你列表的时间）在真机上几乎读不出来。设计规范做 AA 修正时把它收到 #64748B，
 * 这里跟上 —— 三级文字靠**字号和字重**区分层级，不靠继续往下压灰度。
 */
val InkFaint = Color(0xFF64748B)

/** 页面底色 */
val PageBg = Color(0xFFF6F8FB)

/** 卡片底色 */
val CardBg = Color(0xFFFFFFFF)

/** 卡片内嵌块底色（比页面底色再深一档，用来区分层级） */
val SurfaceSunken = Color(0xFFF1F5F9)

/** 描边：卡片外框 */
val Line = Color(0xFFE2E8F0)

/** 描边：分隔线、内嵌块边界（更淡，不抢视线） */
val LineSoft = Color(0xFFEEF2F7)

/* ────────────────────────────────────────────────────────────────
 * 语义色底板
 *
 * 所有「浅色底 + 深色字」的标签、提示条统一从这四个里取，
 * 不要再各自调 alpha —— alpha 叠在灰底和叠在白底上出来的颜色是不一样的，
 * 这是之前标签颜色「同一含义、两种观感」的根因。
 * ──────────────────────────────────────────────────────────────── */

val BrandBlueSoft = Color(0xFFEFF6FF)
val BrandGreenSoft = Color(0xFFECFDF5)
val BrandAmberSoft = Color(0xFFFFFBEB)
val BrandRedSoft = Color(0xFFFEF2F2)

/** 语义色对应的深色文字（保证在 Soft 底上对比度 ≥ 4.5:1） */
val BrandBlueInk = Color(0xFF1E40AF)
val BrandGreenInk = Color(0xFF047857)
val BrandAmberInk = Color(0xFFB45309)
val BrandRedInk = Color(0xFFB91C1C)

private val LightColors = lightColorScheme(
    primary = BrandBlue,
    onPrimary = Color.White,
    primaryContainer = BrandBlueSoft,
    onPrimaryContainer = BrandBlueInk,

    secondary = BrandSky,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE0F2FE),
    onSecondaryContainer = Color(0xFF075985),

    tertiary = BrandGreen,
    onTertiary = Color.White,
    tertiaryContainer = BrandGreenSoft,
    onTertiaryContainer = BrandGreenInk,

    background = PageBg,
    onBackground = Ink,

    surface = CardBg,
    onSurface = Ink,
    surfaceVariant = SurfaceSunken,
    onSurfaceVariant = InkSoft,

    // M3 1.2 起的分层表面：底部弹层、悬浮卡片靠这个区分层次，
    // 不用再手动调 elevation 或 alpha。
    surfaceDim = Color(0xFFEDF1F7),
    surfaceBright = CardBg,
    surfaceContainerLowest = CardBg,
    surfaceContainerLow = Color(0xFFFBFCFE),
    surfaceContainer = PageBg,
    surfaceContainerHigh = SurfaceSunken,
    surfaceContainerHighest = Color(0xFFE9EEF5),

    outline = Line,
    outlineVariant = LineSoft,

    error = BrandRed,
    onError = Color.White,
    errorContainer = BrandRedSoft,
    onErrorContainer = BrandRedInk,

    // 反色表面：Snackbar 用。默认是 #313033 那种偏紫的黑，和品牌色不搭。
    inverseSurface = Ink,
    inverseOnSurface = Color(0xFFF8FAFC),
    inversePrimary = Color(0xFF93C5FD),

    scrim = Color(0xFF0F172A),
)

/**
 * 全局主题入口。
 *
 * 三件事在这里统一：调色板、[TodayTypography]（中文行高/字距）、
 * [TodayShapes]（四档圆角）。界面层不要再自己 new RoundedCornerShape。
 *
 * 目前只有浅色。深色模式不是把颜色取反就完事 —— 位置地图、轨迹线、
 * 状态色在深底上都要重新定对比度，属于独立一轮工作，这里先不做半成品。
 */
@Composable
fun TodayLinkTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = LightColors,
        typography = TodayTypography,
        shapes = TodayShapes,
        content = content,
    )
}
