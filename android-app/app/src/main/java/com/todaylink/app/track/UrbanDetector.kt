package com.todaylink.app.track

import com.todaylink.app.core.HttpClients
import android.content.Context
import android.util.Log
import com.todaylink.app.BuildConfig
import com.todaylink.app.ui.AddressResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 城区判定。
 *
 * 规则：高德逆地理的 `township` 以「街道」结尾，或 `businessAreas` 非空 → 城区。
 * 缓存按 ~1 km 网格（纬经度各乘 100 取整）+ 10 分钟有效期：
 * 城区判定是为了「决定要不要提到 10 秒」，没必要每个点都请求一次，
 * 1 km 内路况属性基本一致，10 分钟内人走不出几个网格。
 *
 * 只有 [cached] 是同步的，给采样循环用（绝不能在那里等网络）；
 * [resolve] 是挂起函数，由后台协程调用，结果写回缓存供下一次采样使用。
 * 没有 Key、超时、失败一律返回 null，调用方按「非城区」处理 —— 宁可不提速，也不误提速。
 *
 * 防刷爆配额（E-A19）：
 * - [inFlight] 保证同一时刻只有一条 regeo 在跑，后台高频唤醒不会并发堆请求；
 * - 失败（超时 / status!=1）也写一条短 TTL 的「失败缓存」，否则失败不缓存 →
 *   每次采样都重试 → 后台无限并发 regeo 把高德配额刷光。
 */
object UrbanDetector {

    private const val TAG = "TodayLinkUrban"
    private const val TTL_MS = 10 * 60_000L
    /** 失败缓存的短 TTL：别把「这次没判出来」当成永久结论，但也不能每个周期都重试 */
    private const val FAILED_TTL_MS = 60_000L

    /** urban == null 表示「这次没判出来」，同样是一条有效缓存（阻止立即重试） */
    private data class Entry(val urban: Boolean?, val at: Long) {
        val failed: Boolean get() = urban == null
    }

    private val cache = HashMap<String, Entry>()
    private val inFlight = AtomicBoolean(false)

    private val http by lazy {
        OkHttpClient.Builder()
                .dispatcher(HttpClients.dispatcher)
                .connectionPool(HttpClients.connectionPool)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    /** 1 km 级网格 key：0.01 度纬度约 1.11 km */
    private fun gridKey(lat: Double, lon: Double): String {
        val gLat = Math.round(lat * 100.0)
        val gLon = Math.round(lon * 100.0)
        return "${gLat}_${gLon}"
    }

    /** 取未过期的缓存项（含「失败」项）；过期就删掉并返回 null */
    private fun cachedEntry(lat: Double, lon: Double): Entry? {
        val key = gridKey(lat, lon)
        synchronized(cache) {
            val e = cache[key] ?: return null
            val ttl = if (e.failed) FAILED_TTL_MS else TTL_MS
            if (System.currentTimeMillis() - e.at > ttl) {
                cache.remove(key)
                return null
            }
            return e
        }
    }

    /** 只读缓存；过期或没有都返回 null（不触发请求、不阻塞） */
    fun cached(lat: Double, lon: Double): Boolean? = cachedEntry(lat, lon)?.urban

    /**
     * 请求并写缓存。坐标必须是 GCJ-02（调用方先转），与 AddressResolver 口径一致。
     * 返回 null 表示这次没判出来（失败/超时/无 Key），不代表「非城区」。
     */
    suspend fun resolve(context: Context, lat: Double, lon: Double): Boolean? {
        // 命中任何缓存（含失败缓存）都直接返回，绝不再发一次网络请求
        cachedEntry(lat, lon)?.let { return it.urban }
        if (BuildConfig.AMAP_WEB_KEY.isBlank()) return null
        // 全局串行：采样循环 / 多个唤醒源同时调用时只放一条请求出去
        if (!inFlight.compareAndSet(false, true)) return null

        val urban = try {
            val url = "https://restapi.amap.com/v3/geocode/regeo" +
                "?output=json&location=$lon,$lat&key=${BuildConfig.AMAP_WEB_KEY}" +
                "&radius=1000&extensions=all"

            withTimeoutOrNull(5_000L) {
                withContext(Dispatchers.IO) {
                    runCatching {
                        val body = http.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                            if (!resp.isSuccessful) return@runCatching null
                            resp.body?.string().orEmpty()
                        }
                        if (body.isBlank()) return@runCatching null
                        val json = JSONObject(body)
                        if (json.optString("status") != "1") {
                            Log.w(TAG, "regeo failed: ${json.optString("info")}")
                            return@runCatching null
                        }
                        val comp = json.optJSONObject("regeocode")
                            ?.optJSONObject("addressComponent") ?: return@runCatching null
                        // 高德无数据时 township 可能是空数组 []，optString 会得到 ""
                        val township = comp.optString("township")
                        val areas = comp.optJSONArray("businessAreas")
                        township.endsWith("街道") || (areas != null && areas.length() > 0)
                    }.getOrNull()
                }
            }
        } finally {
            // 无论成功、失败、超时、协程被取消，都要把 in-flight 让出来
            inFlight.set(false)
        }

        // 成功和失败都写缓存：失败写短 TTL，避免后台无限重试刷爆配额
        synchronized(cache) {
            if (cache.size > 512) cache.clear()
            cache[gridKey(lat, lon)] = Entry(urban, System.currentTimeMillis())
        }
        Log.i(TAG, "urban=$urban grid=${gridKey(lat, lon)}${if (urban == null) " (failed, short ttl)" else ""}")
        // 顺带把地址解析也预热一次，停留卡片随后就能直接显示（失败无影响）
        if (urban == true) {
            runCatching { AddressResolver.reverse(context, lat, lon) }
        }
        return urban
    }
}
