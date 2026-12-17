package com.todaylink.app.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 相册缩略图缓存（只缓存，**不写系统相册**）。
 *
 * 和聊天图片那一套 [RemoteImageStore] 刻意分开，理由有三条：
 *
 * 1. **目录隔离**：相册是共享资产、聊天是私聊记录，清理策略不同；
 *    混在一个缓存里，将来「清空聊天缓存」会顺手把相册缩略图也清掉。
 * 2. **有磁盘缓存**：聊天图只在内存里留一份（滚回列表重下即可），
 *    相册一屏 3 列要滚很久，每次都重下等于每次进页面都走一遍流量。
 * 3. **EXIF 方向**：手机原片大多是「横着存、靠 EXIF 标记要转 90°」。
 *    BitmapFactory 不认 EXIF，直接用会把竖拍的照片显示成躺倒的。
 *    这里解码后按 EXIF 转正 —— 只影响显示，服务器上仍是原图字节。
 *
 * 缓存目录挂在 `cacheDir` 下：系统空间不足可以自己清掉，我们永远能重建。
 * 本对象不做任何 MediaStore 写入，相册照片不会出现在系统相册里。
 */
object AlbumThumbStore {

    /** 网格里的正方形缩略图：3 列在 1080p 屏上约 340px，420 留了 2 倍余量 */
    const val TARGET_GRID = 420

    /** 全屏查看器：再高手机屏也只剩几百 px 的可视面积，1600 已经比屏幕细 */
    const val TARGET_FULL = 1600

    /** 磁盘上限：两人份相册按 300KB/张算，64MB 大约能缓存 200 张 */
    private const val MAX_DISK_BYTES = 64L * 1024 * 1024
    private const val PRUNE_TARGET_BYTES = 48L * 1024 * 1024
    private const val MAX_FILE_AGE_MS = 30L * 24 * 3600 * 1000

    /** 单张下载上限：与 /uploads 的相册体积上限同量级，防一个坏地址把内存吃满 */
    private const val MAX_DOWNLOAD_BYTES = 24L * 1024 * 1024

    @Volatile
    private var dir: File? = null

    private val writeTick = AtomicInteger(0)

    fun init(context: Context) {
        dir = File(context.cacheDir, "album_thumbs").apply { runCatching { mkdirs() } }
    }

    /*
     * 内存缓存按 url+目标尺寸做 key：同一张图在网格（420）和查看器（1600）
     * 是两个不同的 Bitmap，共用 key 会互相顶掉。
     */
    private val memory = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 16).coerceIn(4L * 1024 * 1024, 16L * 1024 * 1024).toInt(),
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val client = OkHttpClient.Builder()
        .dispatcher(HttpClients.dispatcher)
        .connectionPool(HttpClients.connectionPool)
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT))
        // 列表滚动时大量小图并发：别让一张慢图把后面所有格子堵住
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /** 同步取内存里的那张，命中就不用等一帧空白 */
    fun peek(url: String, target: Int = TARGET_GRID): Bitmap? = memory.get(keyOf(url, target))

    suspend fun load(url: String, target: Int = TARGET_GRID): Bitmap? {
        if (url.isBlank()) return null
        memory.get(keyOf(url, target))?.let { return it }

        return withContext(Dispatchers.IO) {
            val file = cacheFile(url) ?: return@withContext null
            // 磁盘里存的是**原始字节**（不是解码后的图）：一次下载同时服务网格和查看器
            val bytes = if (file.exists() && file.length() > 0L) {
                runCatching { file.readBytes() }.getOrNull()
            } else {
                null
            }
            val raw = bytes ?: runCatching { download(url) }
                .getOrNull()
                ?.also { save(file, it) }
                ?: return@withContext null

            val bitmap = decodeUpright(raw, target) ?: return@withContext null
            memory.put(keyOf(url, target), bitmap)
            bitmap
        }
    }

    /** 清掉某一台服务器/某个账号的缓存（退出登录、换配对时用得上） */
    fun clear() {
        memory.evictAll()
        runCatching { dir?.listFiles()?.forEach { it.delete() } }
    }

    fun cachedBytes(): Long =
        runCatching { dir?.listFiles()?.sumOf { it.length() } ?: 0L }.getOrDefault(0L)

    /* ---------------- 内部 ---------------- */

    private fun keyOf(url: String, target: Int): String = "$url|$target"

    private fun cacheFile(url: String): File? {
        val root = dir ?: return null
        val digest = MessageDigest.getInstance("SHA-1").digest(url.toByteArray())
        val name = digest.joinToString("") { "%02x".format(it) } + ".bin"
        return File(root, name)
    }

    private fun download(url: String): ByteArray? {
        val request = Request.Builder().url(url).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val type = response.header("Content-Type").orEmpty()
            // 只收图片：地址拼错时可能拿到一坨 HTML 错误页，解出来是空白
            if (!type.startsWith("image/")) return null
            val body = response.body ?: return null
            if (body.contentLength() > MAX_DOWNLOAD_BYTES) return null
            val bytes = body.bytes()
            return if (bytes.size > MAX_DOWNLOAD_BYTES) null else bytes
        }
    }

    private fun save(file: File, bytes: ByteArray) {
        runCatching { file.writeBytes(bytes) }
        // 每 16 次写清一次账：既不用每次遍历目录，也不会让缓存无限长
        if (writeTick.incrementAndGet() % 16 == 0) prune()
    }

    private fun prune() {
        val files = runCatching { dir?.listFiles()?.toList() }.getOrNull() ?: return
        val now = System.currentTimeMillis()
        var total = 0L
        for (f in files) {
            if (now - f.lastModified() > MAX_FILE_AGE_MS) {
                runCatching { f.delete() }
            } else {
                total += f.length()
            }
        }
        if (total <= MAX_DISK_BYTES) return
        // 超限：从最旧的开始删，一直删到目标水位
        val sorted = files.filter { it.exists() }.sortedBy { it.lastModified() }
        for (f in sorted) {
            if (total <= PRUNE_TARGET_BYTES) break
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) total -= len
        }
    }

    /**
     * 解码成「正立」的位图：先按目标尺寸降采样（省内存），再按 EXIF 转正。
     *
     * 顺序很关键：先旋转后降采样会让一张 4000×3000 的竖拍图在旋转时再占一份内存，
     * 低端机上直接 OOM；先降采样再转，旋转的源图已经只有 500px 级。
     */
    private fun decodeUpright(bytes: ByteArray, target: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, target)
        }
        val decoded = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) }
            .getOrNull() ?: return null

        val matrix = exifMatrix(bytes) ?: return decoded
        return runCatching {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        }.getOrNull()?.also {
            if (it !== decoded) runCatching { decoded.recycle() }
        } ?: decoded
    }

    private fun sampleSize(width: Int, height: Int, target: Int): Int {
        var sample = 1
        var longest = maxOf(width, height)
        while (longest / 2 >= target) {
            longest /= 2
            sample *= 2
        }
        return sample
    }

    /** EXIF 方向 → 变换矩阵；方向正常（或读不出）时返回 null，免得白拷一份 Bitmap */
    private fun exifMatrix(bytes: ByteArray): Matrix? {
        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(bytes))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val matrix = Matrix()
        return when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.apply { postRotate(90f) }
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.apply { postRotate(180f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.apply { postRotate(270f) }
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.apply { postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.apply { postScale(1f, -1f) }
            ExifInterface.ORIENTATION_TRANSPOSE -> matrix.apply {
                postRotate(90f)
                postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> matrix.apply {
                postRotate(270f)
                postScale(-1f, 1f)
            }
            else -> null
        }
    }
}
