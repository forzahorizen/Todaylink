package com.todaylink.app.track

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.Calendar

/**
 * 「今日移动」的步数源：系统计步传感器 TYPE_STEP_COUNTER（vivo 叫 pedometer）。
 *
 * 健康 App 也是读这颗硬件计步器，所以口径可以对齐：vivo 健康 2774 步 / 2.13 km，
 * 传感器给的就是同一份步数。之前首页只累加服务端 GPS 行程段，室内走动生成不了行程段，
 * 数字就一直是 0.0 km。
 *
 * 这颗传感器给的是「自上次开机累计」值，跨日不归零。要得到「今日步数」必须减掉
 * 今天 0 点那一刻的累计值（基线）。我们拿不到历史 0 点值，只能用「持续记下来的
 * 前一天最后累计值」近似 —— 只要 App 跨过一次 0 点（采集服务常驻时必然跨过），
 * 第二天的今日步数就和系统健康 App 完全一致。
 *
 * 首跑当天没有前一天基线，只能从 App 启动后开始计（不会虚报启动前走过的路），
 * 这是硬件计数器的固有限制，不是 bug。
 */
class DailySteps private constructor(context: Context) {

    companion object {
        @Volatile private var INSTANCE: DailySteps? = null

        /** 全局单例：采集服务（常驻）和首页 UI 共用同一份内存状态，避免两边各算各的 */
        fun getInstance(context: Context): DailySteps =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: DailySteps(context.applicationContext).also { INSTANCE = it }
            }

        private const val TAG = "TodayLinkSteps"

        /** 米/步。对照 vivo 健康 2774 步 = 2.13 km（0.768），取通用默认值 0.75 */
        const val STEP_LENGTH_M = 0.75

        private const val K_SCHEMA = "schema"
        private const val SCHEMA = 2

        private const val K_LAST_TOTAL = "last_total"
        private const val K_LAST_TOTAL_DAY = "last_total_day"
        private const val K_BASE = "day_base"
        private const val K_BASE_DAY = "day_base_day"
        private const val K_STEPS = "steps"
        private const val K_SEED_DAY = "seed_day"

        /** 同日重试阈值：健康 App 比我们记的多出这么多步，说明基线该重设 */
        private const val SEED_RETRY_DELTA = 30
    }

    private val appContext = context.applicationContext
    private val sp = appContext.getSharedPreferences("todaylink_daily_steps", Context.MODE_PRIVATE)

    @Volatile private var lastTotal: Float = sp.getFloat(K_LAST_TOTAL, -1f)
    @Volatile private var lastTotalDay: String = sp.getString(K_LAST_TOTAL_DAY, "") ?: ""
    @Volatile private var base: Float = sp.getFloat(K_BASE, -1f)
    @Volatile private var baseDay: String = sp.getString(K_BASE_DAY, "") ?: ""
    @Volatile private var steps: Int = sp.getInt(K_STEPS, 0)
    @Volatile private var seedDay: String = sp.getString(K_SEED_DAY, "") ?: ""

    @Volatile private var loggedFirstValue = false

    init {
        // 升包后清掉上一版遗留的错误基线（曾把自开机累计整段当今日基线，导致今日恒为 0）
        if (sp.getInt(K_SCHEMA, 0) < SCHEMA) {
            sp.edit().clear().putInt(K_SCHEMA, SCHEMA).apply()
            lastTotal = -1f; lastTotalDay = ""; base = -1f; baseDay = ""; steps = 0; seedDay = ""
        }
    }

    private fun dayKey(now: Long): String {
        val c = Calendar.getInstance().apply { timeInMillis = now }
        return "%04d%02d%02d".format(
            c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH),
        )
    }

    private fun yesterdayKey(now: Long): String {
        val c = Calendar.getInstance().apply {
            timeInMillis = now
            add(Calendar.DAY_OF_MONTH, -1)
        }
        return "%04d%02d%02d".format(
            c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH),
        )
    }

    /** 传感器每吐一个值就喂进来；服务常驻时由 StepCounter 调，打开首页时由 probeOnce 调 */
    @Synchronized
    fun ingest(total: Float, now: Long = System.currentTimeMillis()) {
        if (total < 0f) return
        if (!loggedFirstValue) {
            Log.i(TAG, "first total=$total base=$base baseDay=$baseDay lastTotal=$lastTotal")
            loggedFirstValue = true
        }

        // 累计值回退 = 传感器被重置（重启 / 某些厂商的 0 点归零）。平移基线，别把今天走过的步数丢掉
        if (lastTotal >= 0f && total < lastTotal - 1f) {
            Log.i(TAG, "sensor reset total=$total steps=$steps -> shift base")
            base = (total - steps).coerceAtLeast(0f)
            baseDay = dayKey(now)
            lastTotal = total
            lastTotalDay = baseDay
            save()
            return
        }

        val today = dayKey(now)
        // 进入新的一天：用「前一天最后累计值」作今日基线，即可还原系统健康 App 的今日步数
        if (baseDay != today) {
            base = if (lastTotalDay == yesterdayKey(now) && lastTotal >= 0f) {
                lastTotal
            } else {
                // 跨了多天 / 首次运行：没有可用的昨日基线，只能从这一刻起计
                total
            }
            baseDay = today
            steps = 0
            Log.i(TAG, "new day base=$base (prevDayTotal=$lastTotal lastTotalDay=$lastTotalDay)")
        }

        val derived = (total - base).toInt().coerceAtLeast(0)
        if (derived > steps) steps = derived
        lastTotal = total
        lastTotalDay = today
        Log.d(TAG, "ingest total=$total base=$base steps=$steps")
        save()
    }

    /** 今日步数；跨日但还没收到新的传感器事件时返回 0，不拿昨天的数冒充 */
    @Synchronized
    fun today(now: Long = System.currentTimeMillis()): Int =
        if (baseDay == dayKey(now)) steps else 0

    fun todayDistanceM(now: Long = System.currentTimeMillis()): Double =
        today(now) * STEP_LENGTH_M

    /**
     * 用系统健康 App（Health Connect）的「今日 0 点以来步数」回灌基线：
     * base = 当前累计 − 健康步数，使今日步数立刻等于升包前已走的量。
     *
     * 必须已有传感器读数（lastTotal ≥ 0）才能定位基线；每天只回灌一次。
     * 若健康步数反而比我们已经计出来的还少（异常/口径偏差），不回灌，保留自己的计数。
     */
    @Synchronized
    fun seedFromHealthConnect(hcTodaySteps: Int, now: Long = System.currentTimeMillis()): Boolean {
        if (lastTotal < 0f) return false
        /*
         * 健康 App 今天还没有步数（刚过零点 / 刚授权 / 还没同步）时不回灌，
         * 更不能记 seedDay —— 一旦记上，当天就再也不会重试，首页会永远停在 0。
         * 上一版正是这里写成了「0 也算种子」，用户看到文案变成「已完成」但数字不动。
         */
        if (hcTodaySteps <= 0) {
            Log.i(TAG, "seed skipped: hc=$hcTodaySteps lastTotal=$lastTotal steps=$steps")
            return false
        }
        val today = dayKey(now)
        // 已经补过且健康步数没明显超出我们自己记的 → 不必再来一次
        if (seedDay == today && hcTodaySteps <= steps + SEED_RETRY_DELTA) return false
        if (hcTodaySteps < steps) return false
        base = (lastTotal - hcTodaySteps).coerceAtLeast(0f)
        baseDay = today
        steps = hcTodaySteps
        seedDay = today
        Log.i(TAG, "seed from HC hc=$hcTodaySteps lastTotal=$lastTotal base=$base steps=$steps")
        save()
        return true
    }

    /** 今天是否已经用 Health Connect 回灌过（首页据此隐藏「补全」入口） */
    @Synchronized
    fun isSeededToday(now: Long = System.currentTimeMillis()): Boolean = seedDay == dayKey(now)

    /**
     * 首页可见时主动读一次传感器：后台服务万一被系统杀掉，也能立刻拿到系统当前步数。
     * 注册后多数厂商会立刻 flush 当前累计值；为确保不空等，3 秒没值就回落到共享实例里
     * 已有的（服务常驻时由 StepCounter 持续喂入）或落到 sp 持久值。
     */
    fun probeOnce(onResult: (Int) -> Unit) {
        val sm = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
        if (sm == null || sensor == null) {
            Log.w(TAG, "probe no sensor")
            onResult(today())
            return
        }
        val handler = Handler(Looper.getMainLooper())
        var timeout: Runnable? = null
        val listener = object : SensorEventListener {
            private var fired = false
            override fun onSensorChanged(event: SensorEvent) {
                if (event.sensor.type != Sensor.TYPE_STEP_COUNTER || fired) return
                val value = event.values.firstOrNull() ?: return
                fired = true
                Log.i(TAG, "probe event value=$value")
                ingest(value)
                timeout?.let { handler.removeCallbacks(it) }
                runCatching { sm.unregisterListener(this) }
                onResult(today())
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        val registered = runCatching {
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
        }.getOrDefault(false)
        Log.i(TAG, "probe registered=$registered base=$base baseDay=$baseDay steps=$steps")
        if (!registered) {
            onResult(today())
            return
        }
        timeout = Runnable {
            runCatching { sm.unregisterListener(listener) }
            val cached = today()
            if (cached <= 0) reloadFromPrefs()
            Log.i(TAG, "probe timeout cached=$cached afterReload=${today()}")
            onResult(today())
        }
        handler.postDelayed(timeout, 3000L)
    }

    /** 跨实例把 sp 里的今日步数重新读进内存（服务先写、UI 后开时兜底） */
    @Synchronized
    fun reloadFromPrefs() {
        lastTotal = sp.getFloat(K_LAST_TOTAL, -1f)
        lastTotalDay = sp.getString(K_LAST_TOTAL_DAY, "") ?: ""
        base = sp.getFloat(K_BASE, -1f)
        baseDay = sp.getString(K_BASE_DAY, "") ?: ""
        steps = sp.getInt(K_STEPS, 0)
        seedDay = sp.getString(K_SEED_DAY, "") ?: ""
        /*
         * 旧版本在健康步数为 0 时也把 seedDay 记成今天，于是当天永远不再重试，
         * 首页一直停在 0 步。这里把「标记补过、实际一步都没有」的假种子清掉，
         * 让升级后的第一次刷新能重新回灌。
         */
        if (seedDay == dayKey(System.currentTimeMillis()) && steps <= 0) {
            Log.i(TAG, "drop empty seed (seedDay=$seedDay steps=$steps)")
            seedDay = ""
            sp.edit().putString(K_SEED_DAY, "").apply()
        }
    }

    @Synchronized
    private fun save() {
        sp.edit()
            .putFloat(K_LAST_TOTAL, lastTotal)
            .putString(K_LAST_TOTAL_DAY, lastTotalDay)
            .putFloat(K_BASE, base)
            .putString(K_BASE_DAY, baseDay)
            .putInt(K_STEPS, steps)
            .putString(K_SEED_DAY, seedDay)
            .apply()
    }
}
