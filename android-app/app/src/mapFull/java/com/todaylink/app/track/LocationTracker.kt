package com.todaylink.app.track

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Criteria
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import kotlin.math.abs

/**
 * 系统定位封装（1.0.17）。
 *
 * 与 1.0.16 的区别：**显式调用系统 GNSS 通道**，不再让 `getBestProvider` 替我们随便挑。
 *
 * 实测依据（数百个定位点样本）：
 * provider 全部是 `harmony`，一条 `GPS_PROVIDER` 都没有。原因是旧实现用 Criteria +
 * getBestProvider 并把 GPS / NETWORK / bestProvider 一起注册，厂商系统把融合定位
 * 报成自定义 provider，多个源各推各的、精度从 3m 跳到 252m —— 观感就是「定位乱跳」。
 *
 * 但**不能写死只认 GPS_PROVIDER**：部分机型上它未必可用，写死会直接零采点。
 * 所以这里：
 *   1) 优先 GPS_PROVIDER；
 *   2) 从 allProviders 里找出满足 ACCURACY_FINE 的厂商 GNSS provider 作为等价通道；
 *   3) NETWORK_PROVIDER 仅在需要时作兜底，且不得覆盖新鲜的 GNSS 点；
 *   4) 注册 GnssStatus.Callback 记录卫星数，作为「到底有没有用到 GPS」的可查证据；
 *   5) 所有被拒的点走 [onRejected] 留痕，不再静默 return。
 *
 * [start] 的签名与两套注册的调用方式完全不变（服务 tracker + MainViewModel.fgTracker
 * 是设计如此，绝不合并）；[onRejected] 用属性注入，避免改动参数列表影响尾随 lambda。
 */
class LocationTracker(private val context: Context) {

    private val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private var listener: LocationListener? = null
    private var gnssCallback: GnssStatus.Callback? = null
    private var lastEmitted: Location? = null
    private var currentMinDistanceM = 0f
    /** 当前已注册的 provider，动态改间隔时要按同一组重注册 */
    private var registeredProviders: List<String> = emptyList()
    @Volatile private var currentIntervalMs = 0L

    @Volatile private var satellites = -1
    @Volatile private var activeProvider = ""
    @Volatile private var activeSourceKind = "unknown"

    /**
     * 被拒绝的点（去重 / 精度回退 / 陈旧点）连同原因码交给调用方记录。
     * 不设置时行为与 1.0.16 一致（安静丢弃），设置后可满足「不静默清洗」。
     */
    var onRejected: ((Location, String) -> Unit)? = null

    data class SourceSnapshot(
        val provider: String,
        val sourceKind: String,
        val satellites: Int,
    )

    /** 当前实际使用的是哪条定位通道、有没有卫星 —— 可直接写进日志或质量上报 */
    fun sourceSnapshot(): SourceSnapshot = SourceSnapshot(activeProvider, activeSourceKind, satellites)

    fun hasFinePermission(): Boolean = ContextCompat.checkSelfPermission(
        context, Manifest.permission.ACCESS_FINE_LOCATION,
    ) == PackageManager.PERMISSION_GRANTED

    fun hasCoarsePermission(): Boolean = ContextCompat.checkSelfPermission(
        context, Manifest.permission.ACCESS_COARSE_LOCATION,
    ) == PackageManager.PERMISSION_GRANTED

    fun hasBackgroundPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        return ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_BACKGROUND_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isLocationEnabled(): Boolean = try {
        lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) ||
            gnssProviders().isNotEmpty()
    } catch (_: Exception) {
        false
    }

    private fun canRead(): Boolean = hasFinePermission() || hasCoarsePermission()

    private fun fineCriteria() = Criteria().apply {
        accuracy = if (hasFinePermission()) Criteria.ACCURACY_FINE else Criteria.ACCURACY_COARSE
        powerRequirement = Criteria.POWER_HIGH
        isAltitudeRequired = false
        isBearingRequired = true
        isSpeedRequired = true
        isCostAllowed = true
    }

    /**
     * 系统 GNSS 通道：GPS_PROVIDER 优先，再补厂商的 GNSS provider。
     * 排除 network / passive / fused：它们只是转发别人的结果，一起注册会收到成对重复回调。
     */
    private fun gnssProviders(): List<String> {
        val out = linkedSetOf<String>()
        if (runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)) {
            out += LocationManager.GPS_PROVIDER
        }
        runCatching {
            val criteria = fineCriteria()
            for (p in lm.allProviders.orEmpty()) {
                if (p == LocationManager.GPS_PROVIDER ||
                    p == LocationManager.NETWORK_PROVIDER ||
                    p == LocationManager.PASSIVE_PROVIDER ||
                    p.equals("fused", ignoreCase = true)
                ) continue
                val provider = lm.getProvider(p) ?: continue
                if (!provider.meetsCriteria(criteria)) continue
                if (!runCatching { lm.isProviderEnabled(p) }.getOrDefault(false)) continue
                out += p
            }
        }
        return out.toList()
    }

    private fun sourceKindOf(provider: String?): String = when {
        provider.isNullOrBlank() -> "unknown"
        provider.equals(LocationManager.GPS_PROVIDER, true) || provider.contains("gnss", true) -> "gnss"
        provider.equals(LocationManager.NETWORK_PROVIDER, true) -> "network"
        provider.equals("fused", true) -> "fused"
        else -> "vendor-gnss"
    }

    @SuppressLint("MissingPermission")
    fun start(
        intervalMs: Long,
        minDistanceM: Float,
        useGps: Boolean,
        useNetwork: Boolean,
        onLocation: (Location) -> Unit,
    ): Boolean {
        stop()
        if (!canRead()) return false
        currentMinDistanceM = minDistanceM
        currentIntervalMs = intervalMs
        lastEmitted = null

        val callback = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                Log.i(
                    TAG,
                    "loc provider=${location.provider} acc=${location.accuracy}m " +
                        "sats=$satellites src=${sourceKindOf(location.provider)} " +
                        "age=${System.currentTimeMillis() - location.time}ms",
                )
                emit(location, onLocation)
            }

            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

            override fun onProviderEnabled(provider: String) = Unit

            override fun onProviderDisabled(provider: String) = Unit
        }
        listener = callback

        val providers = linkedSetOf<String>()
        if (useGps) providers += gnssProviders()
        if (useNetwork) providers += LocationManager.NETWORK_PROVIDER

        var started = false
        for (provider in providers) {
            if (!runCatching { lm.isProviderEnabled(provider) }.getOrDefault(false)) continue
            runCatching {
                lm.requestLocationUpdates(provider, intervalMs, minDistanceM, callback, Looper.getMainLooper())
                started = true
                Log.i(TAG, "registered provider=$provider kind=${sourceKindOf(provider)} " +
                    "interval=${intervalMs}ms minDist=${minDistanceM}m")
            }.onFailure { Log.w(TAG, "register failed provider=$provider", it) }
        }
        if (providers.isEmpty()) {
            Log.w(TAG, "no GNSS/network provider enabled (useGps=$useGps useNetwork=$useNetwork)")
        }
        registeredProviders = providers.toList()

        registerGnssStatus()
        // 冷启动先用缓存点顶一下，再主动要一次新鲜定位；两者都走同一套去重/质量门禁
        lastKnown()?.let { emit(it, onLocation) }
        requestFresh(onLocation)
        return started
    }

    /**
     * 统一出口：所有来源的点都在这里过门禁，被拒的点带原因码回调 [onRejected]。
     */
    private fun emit(location: Location, onLocation: (Location) -> Unit) {
        if (!isFresh(location)) {
            onRejected?.invoke(location, "STALE_OR_FUTURE")
            return
        }
        val prev = lastEmitted
        if (prev != null) {
            val dt = abs(location.time - prev.time)
            val moved = prev.distanceTo(location)
            val better = location.hasAccuracy() &&
                (!prev.hasAccuracy() || location.accuracy < prev.accuracy)

            // 多 provider 几乎同时推同一个点：只留精度最好的那个
            if (dt < 1_000L && moved < currentMinDistanceM.coerceAtLeast(1f) && !better) {
                onRejected?.invoke(location, "DUP_MULTI_PROVIDER")
                return
            }
            // 已经拿到**强** GNSS 点，随后的网络点不得把它盖掉。
            // 注意「强」：室内 vivo 会回一个 30m+ 的粗 GNSS 点，若无条件压制网络点，
            // 接下来 60s 的网络定位会被全丢（实测 reason=NETWORK_AFTER_GNSS 刷屏），
            // 点位变稀 → 事后看就像空窗。所以只有 GNSS 精度够好时才压制，且窗口缩到 45s。
            val prevIsStrongGnss = sourceKindOf(prev.provider) == "gnss" &&
                prev.hasAccuracy() && prev.accuracy <= STRONG_GNSS_ACC_M
            if (sourceKindOf(location.provider) == "network" &&
                prevIsStrongGnss &&
                dt < 45_000L &&
                !better
            ) {
                onRejected?.invoke(location, "NETWORK_AFTER_GNSS")
                return
            }
            // 人几乎没动时，精度差 2 倍以上的点不采纳（8m → 47m 来回跳的根因）
            if (location.hasAccuracy() && prev.hasAccuracy() &&
                location.accuracy > prev.accuracy * 2f &&
                moved < 50f && dt < 60_000L && !better
            ) {
                onRejected?.invoke(location, "ACCURACY_REGRESSION")
                return
            }
        }
        lastEmitted = location
        activeProvider = location.provider.orEmpty()
        activeSourceKind = sourceKindOf(activeProvider)
        onLocation(location)
    }

    @SuppressLint("MissingPermission")
    private fun registerGnssStatus() {
        if (!hasFinePermission()) return
        runCatching {
            val cb = object : GnssStatus.Callback() {
                override fun onStarted() = Unit
                override fun onStopped() { satellites = 0 }
                override fun onFirstFix(ttffMillis: Int) = Unit
                override fun onSatelliteStatusChanged(status: GnssStatus) {
                    satellites = status.satelliteCount
                }
            }
            // 必须显式给 Handler：start() 常在 Dispatchers.IO 的 worker 线程里被调用，
            // 单参重载会用当前线程 new Handler()，没有 Looper 就直接抛
            // "Can't create handler inside thread that has not called Looper.prepare()"，
            // 卫星数会永远是 -1（实测踩到）。
            // 用双参重载（API 24+）而不是单参（API 30+），顺带避免 minSdk 26 上的 NoSuchMethodError。
            lm.registerGnssStatusCallback(cb, Handler(Looper.getMainLooper()))
            gnssCallback = cb
        }.onFailure { Log.w(TAG, "GnssStatus register failed", it) }
    }

    /**
     * 动态调整采样间隔（自适应采样用）。
     *
     * 只改时间间隔，**不动 minDistance**：静止时降到 600 s 后，人一旦走出 60/100/180 米
     * 仍会被位移触发回调，不会出现「降频之后再也醒不过来」。
     * 重注册而不是 stop/start，避免重建 listener 打断 GNSS 状态与缓存点。
     */
    @SuppressLint("MissingPermission")
    fun updateInterval(intervalMs: Long): Boolean {
        val cb = listener ?: return false
        if (registeredProviders.isEmpty()) return false
        if (intervalMs == currentIntervalMs) return false
        return runCatching {
            lm.removeUpdates(cb)
            var registered = false
            for (provider in registeredProviders) {
                if (!runCatching { lm.isProviderEnabled(provider) }.getOrDefault(false)) continue
                lm.requestLocationUpdates(
                    provider, intervalMs, currentMinDistanceM, cb, Looper.getMainLooper(),
                )
                registered = true
            }
            currentIntervalMs = intervalMs
            Log.i(TAG, "interval updated=${intervalMs}ms providers=$registeredProviders")
            registered
        }.onFailure { Log.w(TAG, "updateInterval failed", it) }.getOrDefault(false)
    }

    fun stop() {
        listener?.let { runCatching { lm.removeUpdates(it) } }
        listener = null
        registeredProviders = emptyList()
        gnssCallback?.let { runCatching { lm.unregisterGnssStatusCallback(it) } }
        gnssCallback = null
    }

    /**
     * 一次性索取当前定位：GNSS 优先，网络并行兜底（室内无星时不至于干等 30 秒）。
     * 谁先回不重要 —— [emit] 会按源优先级与精度决定采纳哪个。
     */
    @SuppressLint("MissingPermission")
    fun requestFresh(onLocation: (Location) -> Unit) {
        if (!canRead()) return
        val providers = linkedSetOf<String>()
        providers += gnssProviders()
        if (runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)) {
            providers += LocationManager.NETWORK_PROVIDER
        }
        for (provider in providers) requestFreshFrom(provider, onLocation)
    }

    @SuppressLint("MissingPermission")
    private fun requestFreshFrom(provider: String, onLocation: (Location) -> Unit) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                lm.getCurrentLocation(provider, null, context.mainExecutor) { loc ->
                    if (loc != null) emit(loc, onLocation)
                }
            } else {
                @Suppress("DEPRECATION")
                lm.requestSingleUpdate(provider, object : LocationListener {
                    override fun onLocationChanged(location: Location) = emit(location, onLocation)

                    @Deprecated("Deprecated in Java")
                    override fun onStatusChanged(p: String?, status: Int, extras: Bundle?) = Unit

                    override fun onProviderEnabled(p: String) = Unit

                    override fun onProviderDisabled(p: String) = Unit
                }, Looper.getMainLooper())
            }
        }.onFailure { Log.w(TAG, "fresh request failed provider=$provider", it) }
    }

    /**
     * 缓存定位：只要 [FRESH_MS] 内的点；按「源优先级 → 精度 → 新鲜度」挑，
     * 不再把刚刷新过但精度 2000 米的网络点当成当前位置。
     */
    @SuppressLint("MissingPermission")
    fun lastKnown(): Location? {
        if (!canRead()) return null
        val candidates = linkedSetOf<String>().apply {
            addAll(gnssProviders())
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
            add("fused")
        }.mapNotNull { provider ->
            runCatching { lm.getLastKnownLocation(provider) }.getOrNull()
        }.filter { isFresh(it) }

        if (candidates.isEmpty()) return null
        val rank = { p: String? -> when (sourceKindOf(p)) {
            "gnss" -> 0
            "vendor-gnss" -> 1
            "fused" -> 2
            "network" -> 3
            else -> 4
        } }
        return candidates.minWithOrNull(
            compareBy<Location> { rank(it.provider) }
                .thenBy { if (it.hasAccuracy()) it.accuracy else 9_999f }
                .thenByDescending { it.time },
        )
    }

    private fun isFresh(loc: Location): Boolean {
        val age = System.currentTimeMillis() - loc.time
        // GPS 时间来自卫星，可能比系统时钟超前几百毫秒（日志见过 age=-656ms）
        return loc.time > 0 && age in -CLOCK_SKEW_MS..FRESH_MS
    }

    companion object {
        private const val TAG = "TodayLinkLoc"

        /** 超过这个时间的缓存点不再当成「当前位置」 */
        const val FRESH_MS = 3 * 60_000L

        /** 允许的时间戳超前量（卫星时间 vs 系统时钟） */
        const val CLOCK_SKEW_MS = 60_000L

        /** 只有精度好于这个值的 GNSS 点，才允许压掉随后的网络点 */
        const val STRONG_GNSS_ACC_M = 25f
    }
}
