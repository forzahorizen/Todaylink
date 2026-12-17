package com.todaylink.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import androidx.compose.ui.graphics.asAndroidBitmap
import com.amap.api.maps.model.BitmapDescriptor
import com.amap.api.maps.model.BitmapDescriptorFactory

/**
 * 轨迹页用到的自绘 marker。
 *
 * 高德自带的 defaultMarker 只有水滴形，写不了字；起终点和停留点需要一眼看懂，
 * 所以用 Canvas 画小图当图标（带缓存，同一文案只画一次）。
 */
internal object TrailMarkers {

    private val cache = HashMap<String, BitmapDescriptor>()

    /** 起 / 终：带小尾巴的水滴，锚点在底部尖端 */
    fun pin(ctx: Context, text: String, fill: Int): BitmapDescriptor =
        cache.getOrPut("pin|$text|$fill") {
            val d = ctx.resources.displayMetrics.density
            val w = (38 * d).toInt().coerceAtLeast(1)
            val h = (46 * d).toInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val r = 15f * d
            val cx = w / 2f
            val cy = r + 2f * d

            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = fill
                style = Paint.Style.FILL
                setShadowLayer(2.5f * d, 0f, 1.2f * d, 0x33000000)
            }
            c.drawCircle(cx, cy, r, fillPaint)
            c.drawPath(
                Path().apply {
                    moveTo(cx - r * 0.55f, cy + r * 0.62f)
                    lineTo(cx + r * 0.55f, cy + r * 0.62f)
                    lineTo(cx, h - 1f)
                    close()
                },
                fillPaint,
            )
            c.drawCircle(
                cx,
                cy,
                r,
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFFFFFFFF.toInt()
                    style = Paint.Style.STROKE
                    strokeWidth = 1.6f * d
                },
            )
            val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFFFFFF.toInt()
                textSize = 15f * d
                textAlign = Paint.Align.CENTER
                typeface = Typeface.DEFAULT_BOLD
            }
            val fm = tp.fontMetrics
            c.drawText(text, cx, cy - (fm.ascent + fm.descent) / 2f, tp)
            BitmapDescriptorFactory.fromBitmap(bmp)
        }

    /** 停留点胶囊：编号 + 时长，锚点在底部（贴着停留圆心） */
    fun stayPill(ctx: Context, index: Int, duration: String, selected: Boolean): BitmapDescriptor =
        cache.getOrPut("stay|$index|$duration|$selected") {
            val d = ctx.resources.displayMetrics.density
            val text = "$index · $duration"
            val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 12f * d
                textAlign = Paint.Align.CENTER
                typeface = Typeface.DEFAULT_BOLD
            }
            val w = (tp.measureText(text) + 24f * d).toInt().coerceAtLeast(1)
            val h = (26f * d).toInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (selected) 0xFF2563EB.toInt() else 0xF7FFFFFF.toInt()
                style = Paint.Style.FILL
                setShadowLayer(2.5f * d, 0f, 1.2f * d, 0x2E000000)
            }
            c.drawRoundRect(0f, 0f, w.toFloat(), h.toFloat(), h / 2f, h / 2f, bg)
            if (!selected) {
                c.drawRoundRect(
                    0.75f * d,
                    0.75f * d,
                    w - 0.75f * d,
                    h - 0.75f * d,
                    h / 2f,
                    h / 2f,
                    Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = 0xFFBFDBFE.toInt()
                        style = Paint.Style.STROKE
                        strokeWidth = 1.2f * d
                    },
                )
            }
            tp.color = if (selected) 0xFFFFFFFF.toInt() else 0xFF1D4ED8.toInt()
            val fm = tp.fontMetrics
            c.drawText(text, w / 2f, h / 2f - (fm.ascent + fm.descent) / 2f, tp)
            BitmapDescriptorFactory.fromBitmap(bmp)
        }

    /**
     * 头像气泡：圆形头像 + 白环 + 小尾巴，锚点在尾巴尖端。
     *
     * 原来双方位置用的是高德默认水滴（一绿一蓝），一眼能看出「两个点」但看不出「谁是谁」——
     * 尤其是对方换了头像之后，地图上还是那个蓝色水滴，割裂感很强。
     * 改成头像后：谁是谁一眼认出，颜色只用来标「这是你自己」（[ringColor] 传品牌蓝）。
     *
     * @param avatarBase64 用户头像的 base64 data URL，解码失败或为空时退化成「首字 + 渐变底」
     * @param initial 退化时显示的字，一般取名字首字
     * @param ringColor 外环颜色，0 表示用白色环（对方）
     */
    fun avatar(
        ctx: Context,
        avatarBase64: String?,
        initial: String,
        ringColor: Int = 0,
    ): BitmapDescriptor {
        val photo = runCatching { AvatarUtils.decode(avatarBase64)?.asAndroidBitmap() }.getOrNull()
        val key = "avatar|${avatarBase64.hashCode()}|$initial|$ringColor|${photo != null}"
        return cache.getOrPut(key) {
            val d = ctx.resources.displayMetrics.density
            val r = 19f * d          // 头像可见半径
            val ring = 3f * d        // 白环厚度
            val pad = 5f * d         // 留给投影的留白
            val tail = 7f * d        // 小尾巴高度
            val radius = r + ring + pad

            val w = (radius * 2).toInt().coerceAtLeast(1)
            val h = (radius * 2 + tail).toInt().coerceAtLeast(1)
            val cx = radius
            val cy = radius
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)

            // 1. 投影 + 白底圆（一次性画，阴影只加在这一层）
            c.drawCircle(
                cx,
                cy,
                r + ring,
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFFFFFFFF.toInt()
                    style = Paint.Style.FILL
                    setShadowLayer(3f * d, 0f, 1.5f * d, 0x40000000)
                },
            )

            // 2. 头像本体：用 BitmapShader 铺满圆形区域，省掉一层 saveLayer + clipPath
            if (photo != null && photo.width > 0 && photo.height > 0) {
                val shader = BitmapShader(photo, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                shader.setLocalMatrix(
                    Matrix().apply {
                        val side = r * 2f
                        setScale(side / photo.width, side / photo.height)
                        postTranslate(cx - r, cy - r)
                    },
                )
                c.drawCircle(
                    cx,
                    cy,
                    r,
                    Paint(Paint.ANTI_ALIAS_FLAG).apply { this.shader = shader },
                )
            } else {
                // 退化：和 UserAvatar 一致的蓝色渐变底 + 首字
                val grad = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = LinearGradient(
                        cx - r, cy - r, cx + r, cy + r,
                        0xFF2563EB.toInt(), 0xFF38BDF8.toInt(), Shader.TileMode.CLAMP,
                    )
                }
                c.drawCircle(cx, cy, r, grad)
                val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFFFFFFFF.toInt()
                    textSize = 16f * d
                    textAlign = Paint.Align.CENTER
                    typeface = Typeface.DEFAULT_BOLD
                }
                val fm = tp.fontMetrics
                c.drawText(
                    AvatarUtils.initial(initial),
                    cx,
                    cy - (fm.ascent + fm.descent) / 2f,
                    tp,
                )
            }

            // 3. 外环：对方是白环（靠投影和地图分开），自己是品牌蓝
            c.drawCircle(
                cx,
                cy,
                r + ring / 2f,
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = if (ringColor == 0) 0xFFFFFFFF.toInt() else ringColor
                    style = Paint.Style.STROKE
                    strokeWidth = ring
                },
            )

            // 4. 小尾巴：从圆底收成一个尖，指向真实坐标
            c.drawPath(
                Path().apply {
                    moveTo(cx - r * 0.42f, cy + r * 0.72f)
                    lineTo(cx + r * 0.42f, cy + r * 0.72f)
                    lineTo(cx, h - 1f)
                    close()
                },
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = if (ringColor == 0) 0xFFFFFFFF.toInt() else ringColor
                },
            )

            BitmapDescriptorFactory.fromBitmap(bmp)
        }
    }

    /** 回放游标：白圈蓝点 */
    fun playDot(ctx: Context): BitmapDescriptor = cache.getOrPut("playDot") {
        val d = ctx.resources.displayMetrics.density
        val size = (30 * d).toInt().coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val cx = size / 2f
        val cy = size / 2f
        c.drawCircle(
            cx,
            cy,
            size / 2f - 1f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFFFFFF.toInt()
                setShadowLayer(3f * d, 0f, 1f * d, 0x40000000)
            },
        )
        c.drawCircle(
            cx,
            cy,
            size / 2f - 4f * d,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2563EB.toInt() },
        )
        c.drawCircle(
            cx,
            cy,
            3f * d,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() },
        )
        BitmapDescriptorFactory.fromBitmap(bmp)
    }
}
