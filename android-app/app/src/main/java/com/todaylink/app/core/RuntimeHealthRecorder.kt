package com.todaylink.app.core

import android.content.Context
import android.os.SystemClock
import com.todaylink.app.BuildConfig
import com.todaylink.app.net.ApiClient
import com.todaylink.app.net.RuntimeHealthBucketDto
import com.todaylink.app.net.RuntimeHealthReportRequest
import com.todaylink.app.net.RuntimeHealthReportResponse
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 后台运行稳定性的本机小时桶。
 *
 * 只累计聚合计数（不含任何业务内容）：
 *  - 观测 / 未响应：由相邻两次成功心跳/保活时间差按小时切桶，超过宽限期的尾部算未响应；
 *  - 上传尝试与失败：Uploader 每次后台业务上传请求记一次；
 *  - 明确断开：RealtimeClient 在已连接后发生非正常断开时记一次。
 *
 * 所有写操作都同步落 SharedPreferences，进程被系统杀掉后计数仍在；
 * 重启/关闭后台守护时 onMonitoringInactive 会清掉上次存活点，避免把主动暂停算成未响应。
 */
object RuntimeHealthRecorder {
    private const val PREFS = "todaylink_runtime_health"
    private const val KEY_BUCKETS = "buckets_v1"
    private const val KEY_LAST_ALIVE_ELAPSED = "last_alive_elapsed"
    private const val KEY_MONITORING_ACTIVE = "monitoring_active"
    private const val RETENTION_DAYS = 2L
    private const val MAX_BACKFILL_MS = 3 * 24 * 3600_000L
    private val lock = Any()
    private val dateFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)

    private data class LocalBucket(
        var observedMs: Long = 0L,
        var unresponsiveMs: Long = 0L,
        var disconnectCount: Int = 0,
        var uploadAttempts: Int = 0,
        var uploadFailed: Int = 0,
        var updatedAt: Long = 0L,
    )

    private fun key(date: String, hour: Int): String = "$date:$hour"

    private fun loadBuckets(prefs: android.content.SharedPreferences): MutableMap<String, LocalBucket> {
        val out = HashMap<String, LocalBucket>()
        val raw = prefs.getString(KEY_BUCKETS, "").orEmpty()
        if (raw.isBlank()) return out
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return out
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val obj = root.optJSONObject(k) ?: continue
            out[k] = LocalBucket(
                observedMs = obj.optLong("observedMs", 0L),
                unresponsiveMs = obj.optLong("unresponsiveMs", 0L),
                disconnectCount = obj.optInt("disconnectCount", 0),
                uploadAttempts = obj.optInt("uploadAttempts", 0),
                uploadFailed = obj.optInt("uploadFailed", 0),
                updatedAt = obj.optLong("updatedAt", 0L),
            )
        }
        return out
    }

    private fun saveBuckets(prefs: android.content.SharedPreferences, buckets: Map<String, LocalBucket>) {
        val root = JSONObject()
        for ((k, b) in buckets) {
            root.put(
                k,
                JSONObject()
                    .put("observedMs", b.observedMs)
                    .put("unresponsiveMs", b.unresponsiveMs)
                    .put("disconnectCount", b.disconnectCount)
                    .put("uploadAttempts", b.uploadAttempts)
                    .put("uploadFailed", b.uploadFailed)
                    .put("updatedAt", b.updatedAt),
            )
        }
        prefs.edit().putString(KEY_BUCKETS, root.toString()).apply()
    }

    private fun zone(): ZoneId = ZoneId.systemDefault()

    private fun todayKey(nowWall: Long, zone: ZoneId): String =
        Instant.ofEpochMilli(nowWall).atZone(zone).toLocalDate().format(dateFmt)

    private fun offsetMinutes(nowWall: Long, zone: ZoneId): Int =
        zone.rules.getOffset(Instant.ofEpochMilli(nowWall)).totalSeconds / 60

    private fun bucketFor(
        map: MutableMap<String, LocalBucket>,
        date: String,
        hour: Int,
    ): LocalBucket = map.getOrPut(key(date, hour)) { LocalBucket() }

    private fun addParts(
        map: MutableMap<String, LocalBucket>,
        parts: List<StabilityIntervalPart>,
        touchAt: Long,
    ) {
        for (part in parts) {
            val b = bucketFor(map, part.date, part.hour)
            b.observedMs += max(0L, part.observedMs)
            b.unresponsiveMs += max(0L, part.unresponsiveMs)
            b.updatedAt = max(b.updatedAt, touchAt)
        }
    }

    private fun prune(map: MutableMap<String, LocalBucket>, nowWall: Long, zone: ZoneId) {
        val cutoff = Instant.ofEpochMilli(nowWall).atZone(zone).toLocalDate()
            .minusDays(RETENTION_DAYS).format(dateFmt)
        map.keys.removeAll { k ->
            val date = k.substringBefore(':')
            date < cutoff
        }
    }

    private fun prefs(context: Context): android.content.SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun currentBucket(map: MutableMap<String, LocalBucket>, nowWall: Long, zone: ZoneId): LocalBucket {
        val zdt = Instant.ofEpochMilli(nowWall).atZone(zone)
        return bucketFor(map, zdt.toLocalDate().format(dateFmt), zdt.hour).also {
            it.updatedAt = max(it.updatedAt, nowWall)
        }
    }

    /** Uploader 每次后台业务上传请求的结果：成功或失败都算一次尝试，失败额外累计。可被任一上传线程调用。 */
    fun onUploadAttempt(context: Context, success: Boolean, nowWall: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val prefs = prefs(context)
            val z = zone()
            val map = loadBuckets(prefs)
            val b = currentBucket(map, nowWall, z)
            b.uploadAttempts += 1
            if (!success) b.uploadFailed += 1
            prune(map, nowWall, z)
            saveBuckets(prefs, map)
        }
    }

    /** 已建立的实时连接发生非正常断开：同一段离线只应调用一次。 */
    fun onDisconnect(context: Context, nowWall: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val prefs = prefs(context)
            val z = zone()
            val map = loadBuckets(prefs)
            val b = currentBucket(map, nowWall, z)
            b.disconnectCount += 1
            prune(map, nowWall, z)
            saveBuckets(prefs, map)
        }
    }

    /**
     * 一轮后台心跳/保活确认设备仍有响应。
     * 两次成功信号之间的时间记入观测；超过宽限期的尾部记入未响应。
     * 首次启用或设备重启（elapsedRealtime 回退）只建立起点，不追溯。
     */
    fun onAlive(
        context: Context,
        nowWall: Long = System.currentTimeMillis(),
        nowElapsed: Long = SystemClock.elapsedRealtime(),
    ) {
        synchronized(lock) {
            val prefs = prefs(context)
            val z = zone()
            val map = loadBuckets(prefs)
            val wasActive = prefs.getBoolean(KEY_MONITORING_ACTIVE, false)
            val lastElapsed = prefs.getLong(KEY_LAST_ALIVE_ELAPSED, 0L)
            if (wasActive && lastElapsed > 0L && nowElapsed > lastElapsed) {
                val gap = min(nowElapsed - lastElapsed, MAX_BACKFILL_MS)
                val parts = splitStabilityInterval(
                    startWallMs = nowWall - gap,
                    durationMs = gap,
                    unresponsiveMs = RuntimeStabilityRules.unresponsiveMs(gap),
                    zone = z,
                )
                addParts(map, parts, nowWall)
            }
            currentBucket(map, nowWall, z)
            prune(map, nowWall, z)
            saveBuckets(prefs, map)
            prefs.edit()
                .putLong(KEY_LAST_ALIVE_ELAPSED, nowElapsed)
                .putBoolean(KEY_MONITORING_ACTIVE, true)
                .apply()
        }
    }

    /** 后台守护关闭 / 退出登录：停止观测，不把主动暂停的时间算成未响应。已统计的桶保留。 */
    fun onMonitoringInactive(context: Context) {
        synchronized(lock) {
            prefs(context).edit()
                .putLong(KEY_LAST_ALIVE_ELAPSED, 0L)
                .putBoolean(KEY_MONITORING_ACTIVE, false)
                .apply()
        }
    }

    /** 当前是否处于后台守护观测状态；上报时带给服务端，用于区分「失联」和「主动暂停」 */
    fun isMonitoringActive(context: Context): Boolean =
        prefs(context).getBoolean(KEY_MONITORING_ACTIVE, false)

    /**
     * 生成上报用的小时桶快照。
     * 若当前仍处于监测状态，会把「上次成功信号 → 现在」的暂定间隔也算进返回值，但不会写回本地；
     * 下一次成功心跳到来时才正式入账，避免同一次间隔被重复累计。
     */
    fun snapshot(
        context: Context,
        nowWall: Long = System.currentTimeMillis(),
        nowElapsed: Long = SystemClock.elapsedRealtime(),
    ): List<RuntimeHealthBucketDto> {
        synchronized(lock) {
            val prefs = prefs(context)
            val z = zone()
            val stored = loadBuckets(prefs)
            val view = stored.mapValuesTo(HashMap()) { (_, b) -> b.copy() }
            val active = prefs.getBoolean(KEY_MONITORING_ACTIVE, false)
            val lastElapsed = prefs.getLong(KEY_LAST_ALIVE_ELAPSED, 0L)
            if (active && lastElapsed > 0L && nowElapsed > lastElapsed) {
                val gap = min(nowElapsed - lastElapsed, MAX_BACKFILL_MS)
                val parts = splitStabilityInterval(
                    startWallMs = nowWall - gap,
                    durationMs = gap,
                    unresponsiveMs = RuntimeStabilityRules.unresponsiveMs(gap),
                    zone = z,
                )
                addParts(view, parts, nowWall)
            }
            val now = Instant.ofEpochMilli(nowWall).atZone(z)
            val today = now.toLocalDate().format(dateFmt)
            val offset = offsetMinutes(nowWall, z)
            val out = ArrayList<RuntimeHealthBucketDto>(view.size)
            for ((k, b) in view) {
                val sep = k.lastIndexOf(':')
                if (sep <= 0) continue
                val date = k.substring(0, sep)
                val hour = k.substring(sep + 1).toIntOrNull() ?: continue
                if (hour !in 0..23 || date > today) continue
                val observedSec = (b.observedMs / 1000.0).roundToInt().coerceIn(0, 3600)
                val unresponsiveSec = (b.unresponsiveMs / 1000.0).roundToInt().coerceIn(0, observedSec)
                val attempts = b.uploadAttempts.coerceAtLeast(0)
                val failed = b.uploadFailed.coerceIn(0, attempts)
                val disconnect = b.disconnectCount.coerceAtLeast(0)
                if (observedSec == 0 && attempts == 0 && failed == 0 && disconnect == 0) continue
                val finalized = date < today || (date == today && hour < now.hour)
                out.add(
                    RuntimeHealthBucketDto(
                        date = date,
                        hour = hour,
                        observedSec = observedSec,
                        disconnectCount = disconnect,
                        uploadAttempts = attempts,
                        uploadFailed = failed,
                        unresponsiveSec = unresponsiveSec,
                        finalized = finalized,
                        updatedAt = if (b.updatedAt > 0L) b.updatedAt else nowWall,
                        tzOffsetMinutes = offset,
                    ),
                )
            }
            out.sortWith(compareBy<RuntimeHealthBucketDto> { it.date }.thenBy { it.hour })
            return out
        }
    }

    /** 把当前快照上报到服务端；失败由下一次心跳或页面刷新重试，不阻塞业务。 */
    suspend fun reportSnapshot(
        context: Context,
        api: ApiClient = ApiClient(context),
        nowWall: Long = System.currentTimeMillis(),
        nowElapsed: Long = SystemClock.elapsedRealtime(),
    ): Result<RuntimeHealthReportResponse> {
        val z = zone()
        val buckets = snapshot(context, nowWall, nowElapsed)
        val request = RuntimeHealthReportRequest(
            buckets = buckets,
            tzOffsetMinutes = offsetMinutes(nowWall, z),
            platform = "android",
            appVersion = BuildConfig.VERSION_NAME,
            monitoringActive = isMonitoringActive(context),
        )
        return api.reportRuntimeHealth(request)
    }
}
