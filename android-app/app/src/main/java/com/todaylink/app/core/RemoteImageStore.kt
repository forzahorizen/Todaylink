package com.todaylink.app.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 聊天图片的极简加载器。
 *
 * 为什么不用 Coil：这个工程到现在没有图片加载库，为了聊天里的一列缩略图
 * 引一整个 Coil（含它自己的 OKHttp 栈和磁盘缓存）不划算。这里只做三件事：
 * 下载、解码、按 URL 缓存。滚回列表时不重复下载，够用了。
 *
 * 缓存按字节数算（堆的 1/8，8~48MB），不是按张数 —— 一张 1600px 的图和一张表情差两个数量级，
 * 按张数算要么爆内存要么浪费。
 */
object RemoteImageStore {

    /**
     * 自定义表情的根目录，由 TodayLinkApp 在启动时注入。
     * 本地路径分支只允许读这个目录下的文件，避免消息正文伪造 `file://` 路径
     * 去读应用私有目录里的其他文件（数据库、prefs 等）。
     */
    @Volatile
    private var stickersDir: File? = null

    fun init(context: Context) {
        stickersDir = File(context.filesDir, "stickers").canonicalFile
    }

    private val client = OkHttpClient.Builder()
                .dispatcher(HttpClients.dispatcher)
                .connectionPool(HttpClients.connectionPool)
        // 与 ApiClient 保持一致：HTTPS 走现代 TLS，同时允许 HTTP 服务端的图片/语音资源
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /*
     * 1.4.0：上限从固定 24MB 改成「可用堆的 1/8」，夹在 8~48MB 之间。
     *
     * 固定 24MB 在小内存机上偏激进（后台常驻 + 聊天图很容易顶到 GC），
     * 在大内存机上又偏保守（明明能多留几张，却频繁回源下载）。
     * 按比例算两头都合适；下限 8MB 保证低端机不会因为太小而失去缓存意义，
     * 上限 48MB 防止 12GB 机型一口气占掉太多。
     */
    private val cacheBytes: Int = (Runtime.getRuntime().maxMemory() / 8)
        .coerceIn(8L * 1024 * 1024, 48L * 1024 * 1024)
        .toInt()

    private val cache = object : LruCache<String, Bitmap>(cacheBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /** 已经在缓存里就直接给，UI 不用先闪一下空白 */
    fun peek(url: String): Bitmap? = cache.get(url)

    suspend fun load(url: String): Bitmap? {
        cache.get(url)?.let { return it }
        if (url.isBlank()) return null

        /*
         * 自定义表情存的是本机绝对路径（filesDir/stickers/xxx.jpg），不是 URL。
         * 原来一律交给 OkHttp，`.url("/data/...")` 直接抛异常 → 返回 null →
         * 界面只剩一块占位白底，看起来就是「添加的表情是纯白的」。
         */
        if (!url.startsWith("http", true) && !url.startsWith("data:", true)) {
            return withContext(Dispatchers.IO) {
                val root = stickersDir ?: return@withContext null
                val path = url.removePrefix("file://").removePrefix("file:")
                val file = runCatching { File(path).canonicalFile }.getOrNull()
                    ?: return@withContext null
                // 只允许 filesDir/stickers/ 下的文件；canonicalFile 已解析 .. 和符号链接
                if (!file.path.startsWith(root.path + File.separator)) {
                    return@withContext null
                }
                runCatching {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.absolutePath, bounds)
                    val sample = calculateSample(bounds.outWidth, bounds.outHeight, 2048)
                    val options = BitmapFactory.Options().apply { inSampleSize = sample }
                    BitmapFactory.decodeFile(file.absolutePath, options)
                }.getOrNull()?.also { cache.put(url, it) }
            }
        }

        return withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder().url(url).build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val bytes = response.body?.bytes() ?: return@use null
                    // 先只读尺寸再按需采样：聊天缩略图 900px 够，但全屏预览要 2048px，
                    // 否则「原图」在接收端仍被压成 900px 的糊图。
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    val sample = calculateSample(bounds.outWidth, bounds.outHeight, 2048)
                    val options = BitmapFactory.Options().apply { inSampleSize = sample }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                }
            }.getOrNull()?.also { cache.put(url, it) }
        }
    }

    private fun calculateSample(width: Int, height: Int, target: Int): Int {
        if (width <= 0 || height <= 0) return 1
        var sample = 1
        var longest = maxOf(width, height)
        while (longest / 2 >= target) {
            longest /= 2
            sample *= 2
        }
        return sample
    }
}
