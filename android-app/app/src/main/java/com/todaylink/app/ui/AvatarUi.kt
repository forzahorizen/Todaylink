package com.todaylink.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/**
 * 头像相关工具。
 *
 * 头像走「base64 data URL」这条土路子的原因：项目没有对象存储，服务端只有 SQLite 单文件，
 * 与其自己搭文件服务，不如把 256px 的 JPEG（约 8~20KB）直接塞进 users.avatar 字段。
 */
object AvatarUtils {

    /** 首页/聊天/资料卡共用的位图缓存，避免每次重组都解一遍 base64 */
    private val cache = HashMap<String, ImageBitmap>()

    fun decode(base64: String?): ImageBitmap? {
        val raw = base64?.trim().orEmpty()
        if (raw.isBlank() || raw.length < 32) return null
        cache[raw]?.let { return it }
        val bytes = runCatching {
            val payload = raw.substringAfter("base64,", "")
            if (payload.isBlank()) return null
            Base64.decode(payload, Base64.DEFAULT)
        }.getOrNull() ?: return null
        val bitmap = runCatching {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull() ?: return null
        if (bitmap.width < 4 || bitmap.height < 4) return null
        val image = bitmap.asImageBitmap()
        cache[raw] = image
        return image
    }

    /** 头像首字：取字符串第一个字符 */
    fun initial(text: String): String = text.trim().take(1).ifBlank { "我" }

    /**
     * 读相册图片 → 裁成 256 见方以内的正方形 → JPEG → base64 data URL。
     * 大图先按 inSampleSize 缩再进内存，避免选张 1200 万像素的图把进程 OOM 掉。
     */
    suspend fun toUploadDataUrl(context: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
        runCatching {
            val resolver = context.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val width = bounds.outWidth
            val height = bounds.outHeight
            if (width <= 0 || height <= 0) return@runCatching null

            var sample = 1
            while (maxOf(width, height) / sample > 512) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = resolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, options)
            } ?: return@runCatching null

            val side = minOf(decoded.width, decoded.height)
            val x = (decoded.width - side) / 2
            val y = (decoded.height - side) / 2
            val cropped = runCatching { Bitmap.createBitmap(decoded, x, y, side, side) }
                .getOrNull() ?: decoded
            val scaled = runCatching {
                Bitmap.createScaledBitmap(cropped, 256, 256, true)
            }.getOrNull() ?: cropped

            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)
            val bytes = out.toByteArray()
            "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
        }.getOrNull()
    }

    /**
     * 头像裁剪的底图：先按不超过 [target] 采样，再居中裁成正方形。
     * 用户在裁剪框里平移/缩放的是这张底图。
     */
    suspend fun loadSquareBitmap(context: Context, uri: Uri, target: Int = 512): Bitmap? =
        withContext(Dispatchers.IO) {
            runCatching {
                val resolver = context.contentResolver
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                val width = bounds.outWidth
                val height = bounds.outHeight
                if (width <= 0 || height <= 0) return@runCatching null

                var sample = 1
                while (maxOf(width, height) / sample > target) sample *= 2
                val decoded = resolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
                } ?: return@runCatching null

                val side = minOf(decoded.width, decoded.height)
                val x = (decoded.width - side) / 2
                val y = (decoded.height - side) / 2
                val square = runCatching { Bitmap.createBitmap(decoded, x, y, side, side) }
                    .getOrNull() ?: decoded
                if (square.width <= target) square
                else Bitmap.createScaledBitmap(square, target, target, true)
            }.getOrNull()
        }

    /**
     * 把裁剪框里的可见区域落成 256×256 JPEG data URL。
     * [offsetX]/[offsetY] 是 Compose 手势的像素位移，[viewportPx] 是裁剪圆的外接正方形边长。
     */
    suspend fun cropToDataUrl(
        context: Context,
        uri: Uri,
        zoom: Float,
        offsetX: Float,
        offsetY: Float,
        viewportPx: Float,
    ): String? = withContext(Dispatchers.IO) {
        runCatching {
            val base = loadSquareBitmap(context, uri, 512) ?: return@runCatching null
            val z = zoom.coerceIn(1f, 4f)
            val viewport = viewportPx.coerceAtLeast(1f)
            val side = (base.width / z).coerceIn(32f, base.width.toFloat())
            val centerX = base.width / 2f - offsetX * base.width / (viewport * z)
            val centerY = base.height / 2f - offsetY * base.height / (viewport * z)
            val left = (centerX - side / 2f).coerceIn(0f, base.width - side)
            val top = (centerY - side / 2f).coerceIn(0f, base.height - side)
            val cropped = Bitmap.createBitmap(
                base,
                left.toInt().coerceIn(0, (base.width - side.toInt()).coerceAtLeast(0)),
                top.toInt().coerceIn(0, (base.height - side.toInt()).coerceAtLeast(0)),
                side.toInt().coerceAtLeast(1),
                side.toInt().coerceAtLeast(1),
            )
            val scaled = Bitmap.createScaledBitmap(cropped, 256, 256, true)
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
            "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }.getOrNull()
    }
}

/**
 * 通用头像：有图用图，没图用首字 + 渐变底。
 */
@Composable
fun UserAvatar(
    avatarBase64: String?,
    fallbackText: String,
    size: Dp = 40.dp,
    background: Brush = Brush.linearGradient(listOf(Color(0xFF2563EB), Color(0xFF38BDF8))),
    modifier: Modifier = Modifier,
) {
    val image by produceState<ImageBitmap?>(initialValue = null, avatarBase64) {
        value = withContext(Dispatchers.Default) { AvatarUtils.decode(avatarBase64) }
    }
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(background),
        contentAlignment = Alignment.Center,
    ) {
        if (image != null) {
            androidx.compose.foundation.Image(
                bitmap = image!!,
                contentDescription = "头像",
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(size),
            )
        } else {
            Text(
                AvatarUtils.initial(fallbackText),
                color = Color.White,
                fontSize = (size.value * 0.4f).sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

/** 图片文件名，仅用于日志与错误提示 */
fun Uri.displayName(context: Context): String = runCatching {
    context.contentResolver.query(this, null, null, null, null)?.use { cursor ->
        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
    }
}.getOrNull().orEmpty()
