package com.todaylink.app.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import kotlin.math.max

/**
 * 发图前的本地预处理。
 *
 * 目的只有一个：把「相册里随手一张 4 MB 的图」压到 200~400 KB。
 * 不压的话，服务端 1.5 MB 上限会直接拒掉，而用户看到的是「发送失败」，
 * 他不会知道是被体积卡住的。
 *
 * 长边压到 1600 px：聊天窗里最宽也就 700 px 左右，再高的分辨率在手机上
 * 看不出来，只是白白多传几百 KB。
 */
object ImagePrep {

    private const val MAX_EDGE = 1600
    private const val QUALITY = 85
    /** 服务端压缩图上限 1.5 MB；原图走单独的上限 16 MB */
    private const val MAX_BYTES = 1_100_000
    private const val MAX_ORIGINAL_BYTES = 16_000_000
    private val ORIGINAL_MIMES = setOf(
        "image/jpeg", "image/jpg", "image/png", "image/webp", "image/gif",
    )

    /**
     * @param original true = 尽量发原图字节（不重编码）；服务端 16 MB 上限内才走原图，
     *                 超过或格式不支持时退回压缩，避免直接失败。
     */
    fun toDataUrl(context: Context, uri: Uri, original: Boolean = false): String? {
        if (original) {
            val mime = runCatching { context.contentResolver.getType(uri)?.lowercase() }.getOrNull()
            if (mime in ORIGINAL_MIMES) {
                val raw = runCatching {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                }.getOrNull()
                if (raw != null && raw.size in 1..MAX_ORIGINAL_BYTES) {
                    val safeMime = if (mime == "image/jpg") "image/jpeg" else mime
                    return "data:$safeMime;base64,${Base64.encodeToString(raw, Base64.NO_WRAP)}"
                }
            }
        }

        val original = runCatching {
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        }.getOrNull() ?: return null

        var bitmap = original
        val longEdge = max(original.width, original.height)
        if (longEdge > MAX_EDGE) {
            val scale = MAX_EDGE.toFloat() / longEdge
            val targetW = (original.width * scale).toInt().coerceAtLeast(1)
            val targetH = (original.height * scale).toInt().coerceAtLeast(1)
            bitmap = runCatching { Bitmap.createScaledBitmap(original, targetW, targetH, true) }
                .getOrDefault(original)
        }

        var bytes = compress(bitmap, QUALITY)
        // 压完还超标就继续降质，最多两轮；再不行就交给服务端拒绝
        var quality = QUALITY
        while (bytes.size > MAX_BYTES && quality > 55) {
            quality -= 15
            bytes = compress(bitmap, quality)
        }

        if (bitmap !== original) runCatching { bitmap.recycle() }
        runCatching { original.recycle() }

        if (bytes.isEmpty()) return null
        val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        return "data:image/jpeg;base64,$base64"
    }

    private fun compress(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }
}
