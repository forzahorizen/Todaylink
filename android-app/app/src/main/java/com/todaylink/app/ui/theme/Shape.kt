package com.todaylink.app.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/**
 * 圆角体系。
 *
 * 改之前全项目散着 15 种圆角值、56 处（1/2/4/6/8/9/10/12/14/16/18/20/23/24/999），
 * 同一个页面里卡片 20、内嵌块 14、标签 999 并存，层级关系全靠肉眼猜。
 * 现在收敛成 5 档，每一档只有一个含义：
 *
 * - [extraSmall] 8dp ：图标容器、缩略图、小方块（28~32dp 的方块用它）
 * - [small]      12dp：内嵌小块（StatTile、标签容器、输入框、提示条）
 * - [medium]     16dp：次级卡片、浮动面板
 * - [large]      20dp：主卡片（TodayCard）、地图卡、大输入框
 * - [extraLarge] 28dp：全屏面板、底部抽屉
 *
 * 另外两个不进 [Shapes] 的特殊形状：
 * - [PillShape]   胶囊：状态标签、圆形按钮
 * - [SheetShape]  只有上圆角：底部抽屉（下沿贴屏幕边，不能有圆角）
 * - [bubbleShape] 聊天气泡：靠说话人那一侧的下角收小
 *
 * 新写界面时优先引用这里，不要再写裸的 RoundedCornerShape。
 */
val TodayShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(16.dp),
    // 主卡片 22dp：规范里 `.tl-card` 的 radius。20 和 22 的差别在单张卡上看不出来，
    // 但卡片里再嵌 15/16 的统计块时，20 会让内外圆角的差值过小，看起来是「叠了两层白框」。
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

/** 胶囊形状：状态标签、圆形图标按钮 */
val PillShape = RoundedCornerShape(percent = 50)

/** 底部抽屉：只有上沿圆角，下沿要和屏幕边缘齐平 */
val SheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)

/**
 * 聊天气泡。
 *
 * 三个角是 16dp，靠说话人那一侧的下角收到 4dp —— 形成一个小小的「指向」，
 * 比四个角一样圆更像对话，也比画一个真正的三角形尾巴省事。
 * 之前的写法是在 ChatScreen 里内联一个四参数 RoundedCornerShape，
 * 别人要复用只能复制粘贴，所以抽成函数。
 */
fun bubbleShape(mine: Boolean): Shape = RoundedCornerShape(
    topStart = 19.dp,
    topEnd = 19.dp,
    bottomStart = if (mine) 19.dp else 6.dp,
    bottomEnd = if (mine) 6.dp else 19.dp,
)
