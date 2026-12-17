package com.todaylink.app.core

import android.content.Context
import android.os.SystemClock
import com.todaylink.app.net.DeviceEventDto
import org.json.JSONArray
import org.json.JSONObject

/**
 * 手机操作记录的本地暂存区（开关机 / 应用切换）。
 *
 * 为什么用 SharedPreferences 而不是 Room：这些记录只用于「攒一批传上去」，
 * 量小（一天几百条）、生命周期短（传完即删），没必要再动 Room 的 migration。
 */
class DeviceEventStore(context: Context) {

    data class Record(
        val id: String,
        val ts: Long,
        val type: String,
        val label: String,
        val pkg: String,
        var uploaded: Boolean,
    )

    private val sp = context.getSharedPreferences("todaylink_events", Context.MODE_PRIVATE)

    fun load(): List<Record> {
        val raw = sp.getString(KEY_EVENTS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Record(
                    id = o.getString("id"),
                    ts = o.getLong("ts"),
                    type = o.getString("type"),
                    label = o.optString("label"),
                    pkg = o.optString("pkg"),
                    uploaded = o.optInt("uploaded") == 1,
                )
            }
        }.getOrDefault(emptyList())
    }

    fun save(list: List<Record>) {
        val arr = JSONArray()
        list.forEach { r ->
            arr.put(
                JSONObject()
                    .put("id", r.id)
                    .put("ts", r.ts)
                    .put("type", r.type)
                    .put("label", r.label)
                    .put("pkg", r.pkg)
                    .put("uploaded", if (r.uploaded) 1 else 0),
            )
        }
        sp.edit().putString(KEY_EVENTS, arr.toString()).apply()
    }

    /** 已存在的 id 直接跳过，返回真正新增的条数 */
    @Synchronized
    fun add(records: List<Record>): Int {
        val existing = load().associateBy { it.id }.toMutableMap()
        var added = 0
        records.forEach { r ->
            if (existing.containsKey(r.id)) return@forEach
            existing[r.id] = r
            added += 1
        }
        prune(existing.values.toList())
        return added
    }

    fun pending(): List<Record> = load().filter { !it.uploaded }

    /**
     * 当前前台应用的包名（跨进程存活）。
     *
     * 采集侧靠它做「前台状态机」：同一应用连续多次 MOVE_TO_FOREGROUND 只记一次，
     * 不是当前前台的应用发来的 MOVE_TO_BACKGROUND 直接忽略。
     * 不持久化的话，服务每次重启都会把「人正在用的那个 App」再记一次打开。
     */
    fun lastForeground(): String = sp.getString(KEY_FOREGROUND, "").orEmpty()

    fun setLastForeground(pkg: String) {
        sp.edit().putString(KEY_FOREGROUND, pkg).apply()
    }

    fun markUploaded(ids: List<String>) {
        if (ids.isEmpty()) return
        val list = load().map { if (it.id in ids) it.copy(uploaded = true) else it }
        prune(list)
    }

    /** 操作记录只允许存在 1 天（滚动 24 小时，避免跨零点时把刚产生的事件清掉） */
    private fun prune(list: List<Record>) {
        val cutoff = System.currentTimeMillis() - 24 * 3600_000L
        val kept = list
            .filter { it.ts >= cutoff }
            .sortedBy { it.ts }
            .takeLast(MAX_RECORDS)
        save(kept)
    }

    // ---------- 开机时间（跨进程共享） ----------

    fun lastBootTs(): Long = sp.getLong(KEY_BOOT, 0L)

    fun setLastBootTs(ts: Long) {
        sp.edit().putLong(KEY_BOOT, ts).apply()
    }

    // ---------- 应用事件游标 ----------

    fun eventsCursor(): Long {
        val stored = sp.getLong(KEY_CURSOR, 0L)
        val startOfToday = TimeUtils.startOfDay(TimeUtils.today())
        return if (stored <= 0) startOfToday else maxOf(stored, startOfToday - 60 * 60_000L)
    }

    fun setEventsCursor(ts: Long) {
        sp.edit().putLong(KEY_CURSOR, ts).apply()
    }

    companion object {
        private const val KEY_FOREGROUND = "last_foreground_pkg"
        private const val KEY_EVENTS = "events"
        private const val KEY_BOOT = "boot_ts"
        private const val KEY_CURSOR = "events_cursor"
        private const val MAX_RECORDS = 600

        fun recordId(ts: Long, type: String, pkg: String): String = "$ts-$type-$pkg"
    }
}

/** 关机瞬间的兜底记录：真正关机时间拿不到，但至少能留下「最后在线」 */
fun recordShutdown(context: Context, ts: Long = System.currentTimeMillis()) {
    val store = DeviceEventStore(context)
    val boot = store.lastBootTs()
    // 关机时间 ≈ 本次开机的结束；服务端只用来展示，不需要精确到秒
    if (boot > 0 && ts - boot > 60_000L) {
        store.add(
            listOf(
                DeviceEventStore.Record(
                    id = DeviceEventStore.recordId(boot, "shutdown", ""),
                    ts = boot,
                    type = "shutdown",
                    label = "关机",
                    pkg = "",
                    uploaded = false,
                ),
            ),
        )
    }
    store.setLastBootTs(0L)
}

/** 开机时间：系统已运行时长倒推，比监听广播可靠（不用等 BOOT_COMPLETED） */
fun bootTimestamp(): Long = System.currentTimeMillis() - SystemClock.elapsedRealtime()
