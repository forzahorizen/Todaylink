package com.todaylink.app.ui

import com.todaylink.app.core.HttpClients
import android.content.Context
import android.util.Log
import com.todaylink.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 逆地理编码：把停留点坐标换成人类可读的地址（"成都市温江区学府路北段辅路…"）。
 *
 * 用高德 Web 服务 REST 接口，不引搜索 SDK（能少 ~6MB 包体）。
 * - 传进来的坐标必须是 GCJ-02（高德坐标系），调用方用 amapLatLng 转一次
 * - 结果带内存缓存，同一个点反复出现只请求一次
 * - 失败 / 超时返回空串，界面退化成显示坐标，不影响其他内容
 */
object AddressResolver {

    private const val TAG = "TodayLinkGeo"
    private val cache = LinkedHashMap<String, String>(64, 0.75f, true)

    private val http by lazy {
        OkHttpClient.Builder()
                .dispatcher(HttpClients.dispatcher)
                .connectionPool(HttpClients.connectionPool)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    suspend fun reverse(context: Context, lat: Double, lon: Double): String {
        // 没配 Web 服务 Key 就直接放弃：这个请求发出去也只会拿到 USERKEY_PLAT_NOMATCH，
        // 白等 6 秒超时，界面还是一样的「坐标 xx,xx」。直接返回空串让界面立刻退化。
        if (BuildConfig.AMAP_WEB_KEY.isBlank()) return ""

        val key = String.format("%.5f,%.5f", lat, lon)
        synchronized(cache) { cache[key] }?.let { return it }

        val url = "https://restapi.amap.com/v3/geocode/regeo" +
            "?output=json&location=$lon,$lat&key=${BuildConfig.AMAP_WEB_KEY}&radius=300&extensions=base"

        val address = withTimeoutOrNull(6_000L) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val body = http.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                        if (!resp.isSuccessful) return@runCatching ""
                        resp.body?.string().orEmpty()
                    }
                    if (body.isBlank()) return@runCatching ""
                    val json = JSONObject(body)
                    if (json.optString("status") != "1") {
                        Log.w(TAG, "regeo failed: ${json.optString("info")} (${json.optString("infocode")})")
                        return@runCatching ""
                    }
                    json.optJSONObject("regeocode")?.optString("formatted_address").orEmpty()
                }.getOrDefault("")
            }
        } ?: ""

        // 只缓存成功结果。以前失败也写进缓存，导致 Key 配错一次之后，
        // 同一个坐标在这个进程里永远不再重试，必须杀进程才恢复。
        if (address.isNotBlank()) {
            synchronized(cache) {
                if (cache.size > 256) cache.clear()
                cache[key] = address
            }
        }
        return address
    }
}
