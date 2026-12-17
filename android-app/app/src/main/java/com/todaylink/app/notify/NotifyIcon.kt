package com.todaylink.app.notify

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.todaylink.app.R

/**
 * 通知的统一图标资源。
 *
 * 两个问题在这里一起解决：
 *
 * 1. **小图标只能是纯色剪影**。系统只取 alpha 通道再按状态栏色调重绘，
 *    给彩色图会变成一坨白块。所以 [smallIcon] 保持 `ic_notification` 那套
 *    「两点 + 连线」的白色剪影，形状和桌面图标一致，只是没有底色。
 *
 * 2. **大图标要位图，不能是自适应图标**。桌面图标是 adaptive-icon（XML），
 *    `setLargeIcon` 只吃 Bitmap；老实现没有位图兜底时，通知头像位会空着 ——
 *    这正是「通知里的图标和桌面不一样」的来源。现在 mipmap-*dpi 下有
 *    各密度 png（`scripts/gen_launcher_icons.py` 生成），直接解出来用。
 *
 * 解出来的 Bitmap 缓存一份，避免每条消息都重新解码。
 */
internal object NotifyIcon {

    /** 品牌蓝，用在 setColor：状态栏小图标染色和通知强调色都取它 */
    const val BRAND: Int = 0xFF3B82F6.toInt()

    @Volatile
    private var largeCached: Bitmap? = null

    /** 通知右侧/展开态的大图标（应用图标位图） */
    fun large(context: Context): Bitmap? {
        largeCached?.let { return it }
        synchronized(this) {
            largeCached?.let { return it }
            val bmp = runCatching {
                BitmapFactory.decodeResource(context.applicationContext.resources, R.mipmap.ic_launcher)
            }.getOrNull()
            largeCached = bmp
            return bmp
        }
    }
}
