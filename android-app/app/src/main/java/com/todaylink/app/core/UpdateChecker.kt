package com.todaylink.app.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 安卓端版本推送（安装包分发在独立的分发服务器，和业务服务器分开）。
 *
 * 为什么单独一台服务器：
 * 业务服务器只有 4M 带宽，几十兆的包走它会把定位上报和聊天一起拖死。
 * 分发服务器只做静态文件，nginx 直接 sendfile，不经过 Node。
 *
 * 清单地址按构建类型分两条：debug 包和 release 包签名不同，
 * 只能各自覆盖安装，混着发就是「下载完了装不上」。
 */
object UpdateChecker {

    /**
     * 1.5.0：分发地址不再写死，也不再出现在安装包里。
     * 由服务端 /api/health 的 updateBase 下发，客户端包里不出现任何域名。
     */
    private val base: String get() = ServerConfig.updateBase.trim().trimEnd('/')

    /** 服务端没下发分发地址时，不做更新检查 */
    fun available(): Boolean = base.isNotBlank()

    /** 清单地址：debug 走 -debug 那条，release 走默认那条 */
    fun manifestUrl(debugBuild: Boolean): String =
        "$base/latest${if (debugBuild) "-debug" else ""}.json"

    private fun isHttpUrl(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** 下载用的 client：读超时按「两块数据之间」算，30 秒足够；不共用业务 client 的 MODERN_TLS 限制 */
    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
                .dispatcher(HttpClients.dispatcher)
                .connectionPool(HttpClients.connectionPool)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    data class UpdateInfo(
        val versionName: String,
        val versionCode: Int,
        val apkUrl: String,
        val sizeBytes: Long,
        val sha256: String,
        val changelog: List<String>,
        val force: Boolean,
        val publishedAt: String,
    )

    sealed interface CheckResult {
        data class Available(val info: UpdateInfo) : CheckResult
        data class UpToDate(val latestName: String) : CheckResult
        data class Failed(val message: String) : CheckResult
    }

    /**
     * 只拉清单、不比较版本。给「预览更新弹窗」的测试入口用；
     * 正常启动判断仍走 check()，只有严格大于本机才提示。
     */
    suspend fun fetchLatest(context: Context): UpdateInfo? = withContext(Dispatchers.IO) {
        if (!available()) return@withContext null
        runCatching {
            val text = Request.Builder()
                .url(manifestUrl(isDebugBuild(context)))
                .header("Cache-Control", "no-cache")
                .build()
                .let { req ->
                    http.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                        resp.body?.string() ?: throw IOException("空响应")
                    }
                }
            val obj = json.parseToJsonElement(text).jsonObject
            parse(obj)?.takeIf {
                isHttpUrl(it.apkUrl) && it.sha256.isNotBlank()
            }
        }.getOrNull()
    }

    /** 拉清单并与本地 versionCode 比对。只有严格大于才算有新版（同码不同名视为已最新）。 */
    suspend fun check(context: Context): CheckResult = withContext(Dispatchers.IO) {
        val localCode = localVersionCode(context)
        val url = manifestUrl(isDebugBuild(context))
        val text = try {
            fetchManifest(url)
        } catch (e: Exception) {
            /*
             * 测试包（1.6.0-qaN）走 latest-debug.json，而分发站上通常只发正式清单，
             * 于是设置页一直显示「HTTP 404」。404 时回落到正式清单再试一次；
             * 两次都 404 才报错，且文案说人话（见 friendly）。
             */
            if (isDebugBuild(context) && e.message.orEmpty().contains("404")) {
                runCatching { fetchManifest("$base/latest.json") }.getOrElse { fallback ->
                    return@withContext CheckResult.Failed(friendly(fallback))
                }
            } else {
                return@withContext CheckResult.Failed(friendly(e))
            }
        }

        val obj = try {
            json.parseToJsonElement(text).jsonObject
        } catch (e: Exception) {
            return@withContext CheckResult.Failed("版本清单格式错误")
        }

        val info = parse(obj) ?: return@withContext CheckResult.Failed("版本清单缺少必要字段")
        // 支持 http / https 自建分发地址；下载后仍强制校验清单中的 sha256
        if (!isHttpUrl(info.apkUrl)) {
            return@withContext CheckResult.Failed("安装包地址必须以 http:// 或 https:// 开头")
        }
        // 没有 sha256 不做「校验通过」的假定：明确报失败，别让用户装上来路不明的包
        if (info.sha256.isBlank()) {
            return@withContext CheckResult.Failed("版本清单未提供 sha256，无法校验安装包")
        }
        if (info.versionCode > localCode) {
            CheckResult.Available(info)
        } else {
            /*
             * 已是最新时一律报本机版本号，不报清单里的 versionName。
             *
             * 分发服务器上的 latest.json 是静态文件，忘了更新时就会带着旧版本号
             * （实测：本机 1.1.1 / code 32，清单还停在 1.0.0 / code 1），
             * 于是「检查更新」会理直气壮地说「已是最新版本 1.0.0」——比不提示更误导。
             * 本机版本才是事实来源；清单只用来判断有没有更新的包。
             */
            CheckResult.UpToDate(localVersionName(context))
        }
    }

    private fun parse(o: JsonObject): UpdateInfo? = runCatching {
        val apkUrl = o["apkUrl"]?.jsonPrimitive?.contentOrNull ?: return null
        val code = o["versionCode"]?.jsonPrimitive?.intOrNull ?: return null
        val changelog = o["changelog"]?.let { el ->
            runCatching { el.jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull } }.getOrNull()
        } ?: emptyList()
        UpdateInfo(
            versionName = o["versionName"]?.jsonPrimitive?.contentOrNull ?: "",
            versionCode = code,
            apkUrl = apkUrl,
            sizeBytes = o["sizeBytes"]?.jsonPrimitive?.longOrNull ?: 0L,
            sha256 = o["sha256"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase(),
            changelog = changelog,
            force = runCatching { o["force"]?.jsonPrimitive?.booleanOrNull }.getOrNull() == true,
            publishedAt = o["publishedAt"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
    }.getOrNull()

    /**
     * 下载安装包，返回落地文件。
     *
     * 已经下过同一个 sha256 就直接复用（用户点了「稍后」再点进来不用重下）。
     * 边下边算 sha256，下完对不上就删掉重来——比装上一个坏包强。
     */
    suspend fun download(
        context: Context,
        info: UpdateInfo,
        onProgress: (percent: Int, bytes: Long, total: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        if (!isHttpUrl(info.apkUrl)) {
            throw IOException("安装包地址必须以 http:// 或 https:// 开头")
        }
        if (info.sha256.isBlank()) {
            throw IOException("版本清单未提供 sha256，拒绝下载无法校验的安装包")
        }
        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        val target = File(dir, "todaylink-${info.versionCode}.apk")

        if (target.exists() && sha256Of(target) == info.sha256) {
            onProgress(100, target.length(), target.length())
            return@withContext target
        }
        target.delete()

        val req = Request.Builder().url(info.apkUrl).build()
        val resp = http.newCall(req).execute()
        resp.use { r ->
            if (!r.isSuccessful) throw IOException("下载失败 HTTP ${r.code}")
            val body = r.body ?: throw IOException("空响应")
            val total = body.contentLength().takeIf { it > 0 } ?: info.sizeBytes
            val digest = MessageDigest.getInstance("SHA-256")
            var read = 0L
            var lastPercent = -1
            body.byteStream().use { input ->
                target.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        read += n
                        if (total > 0) {
                            val p = ((read * 100) / total).toInt().coerceIn(0, 100)
                            if (p != lastPercent) {
                                lastPercent = p
                                onProgress(p, read, total)
                            }
                        }
                    }
                    out.flush()
                }
            }
            val got = digest.digest().joinToString("") { "%02x".format(it) }
            if (got != info.sha256) {
                target.delete()
                throw IOException("安装包校验失败（sha256 不匹配）")
            }
            onProgress(100, read, total)
        }
        target
    }

    /**
     * 本地已下好的同版本安装包。
     *
     * 用户下载完切走、App 被系统回收，回来时状态全丢；有这个方法就能凭 sha256 认回
     * 那个文件，直接显示「已就绪」，不用再下一遍 46 MB。
     */
    fun cachedApk(context: Context, info: UpdateInfo): File? {
        val f = File(File(context.cacheDir, "update"), "todaylink-${info.versionCode}.apk")
        if (!f.exists()) return null
        // 没有 sha256 就不能凭文件大小认领缓存：长度相同不代表是同一个包
        if (info.sha256.isBlank()) return null
        return f.takeIf { runCatching { sha256Of(it) == info.sha256 }.getOrDefault(false) }
    }

    /** 系统是否允许本应用安装未知来源的包（Android 8+ 是每应用授权） */
    fun canInstall(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else true

    /** 跳系统「安装未知应用」授权页；返回 false 表示系统没这个页面可跳 */
    fun openInstallPermission(context: Context): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            true
        } else false
    }.getOrDefault(false)

    /** 拉起系统安装器。必须走 FileProvider，直接给 file:// 在 7.0+ 会切不过去。 */
    fun install(context: Context, file: File): Boolean = runCatching {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    // ---------- 本机信息 ----------

    /** 拉一份版本清单原文；HTTP 非 2xx 抛 IOException("HTTP xxx") 交给上层翻译 */
    private fun fetchManifest(url: String): String =
        Request.Builder().url(url).header("Cache-Control", "no-cache").build().let { req ->
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                resp.body?.string() ?: throw IOException("空响应")
            }
        }

    fun localVersionCode(context: Context): Int = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).let {
            @Suppress("DEPRECATION")
            it.versionCode
        }
    }.getOrDefault(0)

    fun localVersionName(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "未知"
    }.getOrDefault("未知")

    /** debug 包只能覆盖 debug 包，所以清单也要分开发 */
    private fun isDebugBuild(context: Context): Boolean =
        (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** 把 OkHttp 那套英文异常翻成一句人话，别让用户看到 failed to connect to /xxx */
    private fun friendly(e: Throwable): String {
        val msg = e.message.orEmpty()
        return when {
            e is java.net.UnknownHostException -> "解析不了分发服务器域名"
            msg.contains("timeout", true) || e is java.net.SocketTimeoutException -> "连接分发服务器超时"
            e is java.net.ConnectException -> "连不上分发服务器"
            e is javax.net.ssl.SSLException -> "分发服务器证书校验失败"
            // 404 = 这条通道还没发过版本清单（测试包走 latest-debug.json，分发站上通常只有正式清单）
            msg.contains("HTTP 404") -> "这条通道还没有发布清单"
            msg.startsWith("HTTP") -> msg
            else -> "检查更新失败：${msg.take(60).ifBlank { e.javaClass.simpleName }}"
        }
    }
}
