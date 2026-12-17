package com.todaylink.app.ui.theme

import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing

/**
 * 全局动效令牌。
 *
 * 之前 NavHost 用的是 navigation-compose 默认的 700ms 淡入淡出，
 * 和底部导航、地图加载完全不在一个节奏上，看起来就是「慢半拍 + 硬切」。
 * 这里把时长和缓动收在一处，所有转场只引用这里的常量：
 *
 * - [DurationFast] 退出/淡出：先走，避免两个页面长时间叠加
 * - [DurationBase] 进入/位移：比退出略长，形成「旧页面让位、新页面落位」
 * - [Distance] 位移距离（占屏宽比例），小位移才不抢注意力
 */
object Motion {
    /** 退出动画时长（ms） */
    const val DurationFast = 160

    /** 标准进入动画时长（ms） */
    const val DurationBase = 240

    /** 强调动画时长（ms），用于全屏地图这类大面板 */
    const val DurationEmphasis = 300

    /** 页面切换的横向位移，屏宽的 1/18（约 20dp），只做方向暗示 */
    const val Distance = 18

    /** 进入：减速曲线，落位稳 */
    val EnterEasing = LinearOutSlowInEasing

    /** 退出：加速曲线，干脆 */
    val ExitEasing = FastOutLinearInEasing

    /** 通用：两端都平滑 */
    val StandardEasing = FastOutSlowInEasing
}
