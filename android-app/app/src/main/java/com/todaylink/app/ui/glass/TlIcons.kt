package com.todaylink.app.ui.glass

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/* ────────────────────────────────────────────────────────────────
 * 线性图标 · 遵循项目 UI 规范定义的矢量路径
 *
 * 设计规范里每个图标都是 24×24 网格、1.8px 描边、圆头圆角，颜色跟 currentColor 走。
 * 这里用 PathParser 把同一段 path data 变成 ImageVector，stroke 固定黑色、
 * 由 Icon(tint=…) 覆写 —— 这样图标和设计规范是**同一条曲线**，不是「差不多」的 Material 图标。
 *
 * 为什么不直接用 material-icons：核心包里没有 battery/wifi/storage 这些，
 * 扩展包要额外 4MB 依赖，而且 Filled 系列是实心图形，压在玻璃上和线性图标两套语言。
 * ──────────────────────────────────────────────────────────────── */

/** 圆：转成两段 180° 圆弧，和 SVG <circle> 等价 */
private fun circle(cx: Float, cy: Float, r: Float): String =
    "M${cx - r} ${cy} a$r $r 0 1 1 ${2 * r} 0 a$r $r 0 1 1 ${-2 * r} 0"

/** 圆角矩形：SVG <rect rx> 的标准转法 */
private fun rect(x: Float, y: Float, w: Float, h: Float, r: Float = 0f): String {
    if (r <= 0f) return "M$x ${y}h$w v$h h${-w}z"
    return "M${x + r} ${y}h${w - 2 * r}a$r $r 0 0 1 $r ${r}v${h - 2 * r}" +
        "a$r $r 0 0 1 ${-r} ${r}h${-(w - 2 * r)}a$r $r 0 0 1 ${-r} ${-r}" +
        "v${-(h - 2 * r)}a$r $r 0 0 1 $r ${-r}z"
}

private fun icon(name: String, vararg paths: String): ImageVector =
    ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        paths.forEach { d ->
            addPath(
                pathData = PathParser().parsePathString(d).toNodes(),
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
        }
    }.build()

object TlIcons {

    /* ── 主导航 ── */
    val Place: ImageVector by lazy {
        icon(
            "place",
            "M12 21s-7-5.1-7-11a7 7 0 0 1 14 0c0 5.9-7 11-7 11z",
            circle(12f, 10f, 2.6f),
        )
    }
    val Chat: ImageVector by lazy {
        icon(
            "chat",
            "M21 12a8 8 0 0 1-8 8H4l2.3-2.9A8 8 0 1 1 21 12z",
            "M8.5 12h.01M12 12h.01M15.5 12h.01",
        )
    }
    val Report: ImageVector by lazy {
        icon(
            "report",
            rect(4f, 3f, 16f, 18f, 3f),
            "M8 8h8M8 12h8M8 16h4",
        )
    }
    val Settings: ImageVector by lazy {
        icon(
            "settings",
            circle(12f, 12f, 3f),
            "M19.4 15a1.7 1.7 0 0 0 .34 1.87l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06" +
                "a1.7 1.7 0 0 0-1.87-.34 1.7 1.7 0 0 0-1 1.55V21a2 2 0 1 1-4 0v-.09" +
                "a1.7 1.7 0 0 0-1.11-1.55 1.7 1.7 0 0 0-1.87.34l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06" +
                "a1.7 1.7 0 0 0 .34-1.87 1.7 1.7 0 0 0-1.55-1H3a2 2 0 1 1 0-4h.09A1.7 1.7 0 0 0 4.64 8.6" +
                "a1.7 1.7 0 0 0-.34-1.87l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.7 1.7 0 0 0 1.87.34H9" +
                "a1.7 1.7 0 0 0 1-1.55V3a2 2 0 1 1 4 0v.09a1.7 1.7 0 0 0 1 1.55 1.7 1.7 0 0 0 1.87-.34" +
                "l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.7 1.7 0 0 0-.34 1.87V9a1.7 1.7 0 0 0 1.55 1H21" +
                "a2 2 0 1 1 0 4h-.09a1.7 1.7 0 0 0-1.51 1z",
        )
    }

    /* ── 通用 ── */
    val Back: ImageVector by lazy { icon("back", "M15 5l-7 7 7 7") }
    val Chevron: ImageVector by lazy { icon("chevron", "M9 6l6 6-6 6") }
    val ChevronDown: ImageVector by lazy { icon("chevronDown", "M6 9l6 6 6-6") }
    val ArrowLeft: ImageVector by lazy { icon("arrowL", "M14 6l-6 6 6 6") }
    val Refresh: ImageVector by lazy {
        icon("refresh", "M20 11a8 8 0 1 0-2.3 6.3", "M20 5v6h-6")
    }
    val Sync: ImageVector by lazy {
        icon(
            "sync",
            "M4 9a8 8 0 0 1 13.7-4.6L20 7", "M20 3v4h-4",
            "M20 15a8 8 0 0 1-13.7 4.6L4 17", "M4 21v-4h4",
        )
    }
    val Send: ImageVector by lazy {
        icon("send", "M21 3L10.5 13.5", "M21 3l-6.8 18-3.7-7.3L3 10l18-7z")
    }
    val Check: ImageVector by lazy { icon("check", "M4.5 12.5l5 5 10-11") }
    val X: ImageVector by lazy { icon("x", "M6 6l12 12M18 6L6 18") }
    val Alert: ImageVector by lazy {
        icon("alert", "M12 3l10 17.5H2L12 3z", "M12 10v4.5M12 17.8h.01")
    }
    val Info: ImageVector by lazy {
        icon("info", circle(12f, 12f, 9f), "M12 11v5.5M12 7.6h.01")
    }
    val Dots: ImageVector by lazy {
        icon("dots", circle(5f, 12f, 1.4f), circle(12f, 12f, 1.4f), circle(19f, 12f, 1.4f))
    }

    /* ── 设备状态 ── */
    val Battery: ImageVector by lazy {
        icon("battery", rect(2f, 8f, 17f, 9f, 2.5f), "M22 11v3", "M5.5 11v3M9 11v3M12.5 11v3")
    }
    val Bolt: ImageVector by lazy { icon("bolt", "M13 2L4.5 13.5H11L10 22l8.5-11.5H12L13 2z") }
    val Wifi: ImageVector by lazy {
        icon(
            "wifi",
            "M2.5 9a15 15 0 0 1 19 0",
            "M5.8 12.5a10 10 0 0 1 12.4 0",
            "M9.2 16a5 5 0 0 1 5.6 0",
            "M12 19.5h.01",
        )
    }
    val Cellular: ImageVector by lazy {
        icon("signal", "M4 18h.01M8.5 18v-3.5M13 18v-7M17.5 18V7.5")
    }
    val Storage: ImageVector by lazy {
        icon(
            "storage",
            rect(3f, 4f, 18f, 7f, 2f), rect(3f, 13f, 18f, 7f, 2f),
            "M7 7.5h.01M7 16.5h.01",
        )
    }
    val Cpu: ImageVector by lazy {
        icon(
            "cpu",
            rect(6f, 6f, 12f, 12f, 2f), rect(10f, 10f, 4f, 4f, 0f),
            "M9 2v4M15 2v4M9 18v4M15 18v4M2 9h4M2 15h4M18 9h4M18 15h4",
        )
    }
    val Screen: ImageVector by lazy {
        icon("screen", rect(3f, 4f, 18f, 13f, 2.5f), "M8 21h8M12 17v4")
    }
    val Clock: ImageVector by lazy {
        icon("clock", circle(12f, 12f, 9f), "M12 7v5l3.5 2")
    }
    val Phone: ImageVector by lazy {
        icon("phone", rect(6.5f, 2.5f, 11f, 19f, 2.8f), "M10.5 18.5h3")
    }
    /* ── 聊天输入区（1.1.0：语音 / 表情 / 更多） ── */
    val Mic: ImageVector by lazy {
        icon(
            "mic",
            "M12 3.6a2.4 2.4 0 0 1 2.4 2.4v5a2.4 2.4 0 0 1-4.8 0V6A2.4 2.4 0 0 1 12 3.6z",
            "M6.8 11.4v.6a5.2 5.2 0 0 0 10.4 0v-.6",
            "M12 17.2v3.2",
            "M9.2 20.4h5.6",
        )
    }

    val Emoji: ImageVector by lazy {
        icon(
            "emoji",
            "M12 3.2a8.8 8.8 0 1 0 0 17.6 8.8 8.8 0 0 0 0-17.6z",
            "M8.6 13.4a4.2 4.2 0 0 0 6.8 0",
        )
    }

    val Plus: ImageVector by lazy { icon("plus", "M12 5.4v13.2M5.4 12h13.2") }

    /*
     * 引用：画成「带两行字的小消息气泡」。
     * 原来那对双引号弧线在 24dp 下缩成一团，真机上看着就是两个 "5"，
     * 完全认不出是引用 —— 形状要比语义准确更重要。
     */
    val QuoteMark: ImageVector by lazy {
        icon(
            "quote",
            "M4.5 5.5h15A1.5 1.5 0 0 1 21 7v7a1.5 1.5 0 0 1-1.5 1.5h-8l-5 3v-3h-2A1.5 1.5 0 0 1 3 14V7a1.5 1.5 0 0 1 1.5-1.5z",
            "M7.5 9.5h9M7.5 12.5h5.5",
        )
    }

    val Activity: ImageVector by lazy { icon("activity", "M2.5 12h4l3-8 5 16 3-8h4") }
    val Signal: ImageVector by lazy {
        icon("signal", "M4 18h.01M8.5 18v-3.5M13 18v-7M17.5 18V7.5")
    }
    val Target: ImageVector by lazy {
        icon("target", circle(12f, 12f, 8.5f), circle(12f, 12f, 4.5f), circle(12f, 12f, 1f))
    }
    val Locate: ImageVector by lazy {
        icon(
            "locate",
            circle(12f, 12f, 3.2f),
            "M12 2v3.5M12 18.5V22M2 12h3.5M18.5 12H22",
            circle(12f, 12f, 8f),
        )
    }
    val Layers: ImageVector by lazy {
        icon(
            "layers",
            "M12 3l9 5-9 5-9-5 9-5z",
            "M3.5 12.5L12 17l8.5-4.5M3.5 16.5L12 21l8.5-4.5",
        )
    }
    val Expand: ImageVector by lazy {
        icon("expand", "M9 3H3v6M15 3h6v6M9 21H3v-6M15 21h6v-6")
    }
    val Swap: ImageVector by lazy {
        icon("swap", "M4 8h13l-3.5-3.5M20 16H7l3.5 3.5")
    }
    val Walk: ImageVector by lazy {
        icon(
            "walk",
            circle(13.5f, 4.5f, 1.8f),
            "M12 8l-2.5 5 3 2.5V21M12 8l3 2.5 2.5 1M9.5 13L7 21M12.5 15.5L15 21",
        )
    }
    val Pin: ImageVector by lazy {
        icon("pin", "M12 21s-7-5.1-7-11a7 7 0 0 1 14 0c0 5.9-7 11-7 11z", circle(12f, 10f, 2.4f))
    }

    /* ── 导航 / 面板 ── */
    val Home: ImageVector by lazy {
        icon("home", "M3.5 10.5L12 3l8.5 7.5", "M5.5 9.5V21h13V9.5", "M10 21v-6h4v6")
    }
    val User: ImageVector by lazy {
        icon("user", circle(12f, 8f, 4f), "M4.5 21a7.5 7.5 0 0 1 15 0")
    }
    val Users: ImageVector by lazy {
        icon(
            "users",
            circle(9f, 8f, 3.6f),
            "M2.5 20a6.5 6.5 0 0 1 13 0",
            "M16 4.8a3.6 3.6 0 0 1 0 6.9M17.5 14.2a6.5 6.5 0 0 1 4 5.8",
        )
    }
    val Shield: ImageVector by lazy {
        icon(
            "shield",
            "M12 2l8 3.5V11c0 5.2-3.4 8.6-8 11-4.6-2.4-8-5.8-8-11V5.5L12 2z",
            "M8.8 11.8l2.3 2.3 4.2-4.4",
        )
    }
    val Lock: ImageVector by lazy {
        icon(
            "lock",
            rect(4.5f, 10f, 15f, 10.5f, 2.5f),
            "M8 10V7a4 4 0 0 1 8 0v3",
            "M12 14v2.5",
        )
    }
    val Logout: ImageVector by lazy {
        icon(
            "logout",
            "M14 4h4a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2h-4",
            "M10 8l-4 4 4 4M6 12h10",
        )
    }
    val Trash: ImageVector by lazy {
        icon(
            "trash",
            "M4 7h16M9 7V4.5A1.5 1.5 0 0 1 10.5 3h3A1.5 1.5 0 0 1 15 4.5V7",
            "M6.5 7l1 13a1.5 1.5 0 0 0 1.5 1.4h6a1.5 1.5 0 0 0 1.5-1.4l1-13",
            "M10 11v6M14 11v6",
        )
    }
    val Edit: ImageVector by lazy {
        icon("edit", "M4 20h4L20.5 7.5a2.1 2.1 0 0 0-3-3L5 17v3z", "M14.5 6.5l3 3")
    }
    val Camera: ImageVector by lazy {
        icon(
            "camera",
            "M3 8.5A2.5 2.5 0 0 1 5.5 6h1.7l1.3-2h7l1.3 2h1.7A2.5 2.5 0 0 1 21 8.5v9" +
                "a2.5 2.5 0 0 1-2.5 2.5h-13A2.5 2.5 0 0 1 3 17.5v-9z",
            circle(12f, 13f, 3.6f),
        )
    }
    val Image: ImageVector by lazy {
        icon(
            "image",
            rect(3f, 4f, 18f, 16f, 3f),
            circle(9f, 10f, 2f),
            "M4.5 18.5l5-5 3.5 3.5 3-3 4 4",
        )
    }
    /*
     * 相册（M2 新增的第五个 tab）。
     *
     * 和 Image 的区别是「两张叠在一起」：相册是一个**集合**，
     * 单张照片的图标（Image）在聊天里已经表示「发图」了，
     * 导航栏再用同一个图形，用户会以为点进去是发照片。
     */
    val Album: ImageVector by lazy {
        icon(
            "album",
            rect(7f, 3f, 13.5f, 12.5f, 3f),
            "M4.5 7.5v10.5a1.5 1.5 0 0 0 1.5 1.5h10.5",
            circle(17f, 6.6f, 1.3f),
        )
    }
    val Eye: ImageVector by lazy {
        icon(
            "eye",
            "M2.5 12S6 5.5 12 5.5 21.5 12 21.5 12 18 18.5 12 18.5 2.5 12 2.5 12z",
            circle(12f, 12f, 3f),
        )
    }
    /*
     * 信封：相册照片背面的入口。
     * 设计规范里是「图片左上方一个半透明信封」，点一下照片翻到背后写记录。
     */
    val Mail: ImageVector by lazy {
        icon(
            "mail",
            rect(3f, 5f, 18f, 14f, 3f),
            "M3.8 7.4l8.2 5.8 8.2-5.8",
        )
    }
    val Play: ImageVector by lazy { icon("play", "M7 4.5l12 7.5-12 7.5v-15z") }
    val Pause: ImageVector by lazy { icon("pause", "M8 5v14M16 5v14") }
    val Link: ImageVector by lazy {
        icon(
            "link",
            "M10 13.5a4.5 4.5 0 0 0 6.4.4l2.6-2.6a4.5 4.5 0 0 0-6.4-6.4l-1.5 1.5",
            "M14 10.5a4.5 4.5 0 0 0-6.4-.4L5 12.7a4.5 4.5 0 0 0 6.4 6.4l1.5-1.5",
        )
    }
    val Upload: ImageVector by lazy {
        icon(
            "upload",
            "M12 16V4M7.5 8.5L12 4l4.5 4.5",
            "M4 15v3.5A2.5 2.5 0 0 0 6.5 21h11a2.5 2.5 0 0 0 2.5-2.5V15",
        )
    }
    val Download: ImageVector by lazy {
        icon(
            "download",
            "M12 4v12M7.5 11.5L12 16l4.5-4.5",
            "M4 15v3.5A2.5 2.5 0 0 0 6.5 21h11a2.5 2.5 0 0 0 2.5-2.5V15",
        )
    }
    val Menu: ImageVector by lazy { icon("menu", "M4 7h16M4 12h16M4 17h16") }
    val Search: ImageVector by lazy {
        icon("search", circle(11f, 11f, 6.5f), "M15.8 15.8L21 21")
    }
    val Close: ImageVector by lazy { icon("close", "M6 6l12 12M18 6L6 18") }
}
