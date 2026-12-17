package com.todaylink.app.track

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log

/**
 * 步数传感器（TYPE_STEP_COUNTER，累计值，重启不清零）。
 *
 * 用途：判断「到底动没动」。只看位移会把 GPS 漂移当成移动，
 * 只看步数会把坐车当成走路，两个一起看才靠谱：
 *   位移 >= 30m 或 步数增量 >= 3 → 判定在移动
 *   否则 → 未移动（原地待着）
 *
 * 1.1.4 加固（华为端实测 steps 恒为 0）：
 * - `registerListener` 的返回值必须检查：没有 ACTIVITY_RECOGNITION 权限时它返回 false，
 *   不抛异常。原来 `runCatching` 只兜异常，失败被判成成功，于是一条步数都收不到还查不出原因。
 * - 注册状态和最后事件落盘，权限页可以直接看到「传感器在不在 / 注册成没成 / 多久没吐值」。
 * - 支持重复调用 start()：用户先开服务后授权，或系统把监听器摘掉，都能重试回来。
 */
class StepCounter(context: Context) : SensorEventListener {

    private val appContext = context.applicationContext
    private val sm = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val sensor: Sensor? = sm?.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)

    /** 系统计步值同时喂给「今日步数」，首页的今日移动不再只看 GPS 行程段 */
    private val dailySteps = DailySteps.getInstance(appContext)

    private val sp = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Volatile
    private var totalSteps: Float = -1f

    @Volatile
    private var registered: Boolean = false

    private var lastEventAt: Long
        get() = sp.getLong(K_LAST_EVENT_AT, 0L)
        set(v) = sp.edit().putLong(K_LAST_EVENT_AT, v).apply()

    /** 传感器在不在（有些华为机型根本不向第三方暴露计步器） */
    val available: Boolean get() = sensor != null

    /** 监听器是否注册成功（注册失败 = 没有计步权限，或系统拒绝） */
    val isRegistered: Boolean get() = registered

    /** 最近一次收到步数的时间，0 = 从未收到 */
    fun lastEventAt(): Long = lastEventAt

    /** 最近一次收到的累计步数，-1 = 从未收到 */
    fun lastEventValue(): Float = sp.getFloat(K_LAST_VALUE, -1f)

    /** @return 是否注册成功 */
    fun start(): Boolean {
        val s = sensor ?: run {
            Log.w(TAG, "no STEP_COUNTER sensor on this device")
            return false
        }
        if (registered) return true
        val ok = runCatching {
            sm?.registerListener(this, s, SensorManager.SENSOR_DELAY_NORMAL) == true
        }.getOrDefault(false)
        registered = ok
        sp.edit().putBoolean(K_REGISTERED, ok).apply()
        Log.i(TAG, "register sensor=${s.name} ok=$ok")
        return ok
    }

    fun stop() {
        registered = false
        sp.edit().putBoolean(K_REGISTERED, false).apply()
        runCatching { sm?.unregisterListener(this) }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_STEP_COUNTER) {
            val value = event.values.firstOrNull() ?: return
            totalSteps = value
            lastEventAt = System.currentTimeMillis()
            sp.edit().putFloat(K_LAST_VALUE, value).apply()
            dailySteps.ingest(value)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /** 距上次采样新增了多少步；拿不到传感器时返回 -1（调用方按「未知」处理） */
    fun deltaSince(lastTotal: Float): Int {
        if (totalSteps < 0 || lastTotal < 0) return -1
        return (totalSteps - lastTotal).toInt().coerceAtLeast(0)
    }

    /** 当前累计步数，用于下次算增量 */
    fun snapshot(): Float = totalSteps

    companion object {
        private const val TAG = "TodayLinkStep"
        private const val PREFS = "todaylink_step_health"
        private const val K_REGISTERED = "registered"
        private const val K_LAST_EVENT_AT = "last_event_at"
        private const val K_LAST_VALUE = "last_value"

        /** 位移小于这个值就不算移动（米） */
        const val MOVE_DISTANCE_M = 30.0

        /** 步数增量小于这个值就不算移动（步） */
        const val MOVE_STEPS = 3

        fun health(context: Context): Health {
            val ctx = context.applicationContext
            val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val present = sm?.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) != null
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return Health(
                sensorPresent = present,
                registered = sp.getBoolean(K_REGISTERED, false),
                lastEventAt = sp.getLong(K_LAST_EVENT_AT, 0L),
                lastValue = sp.getFloat(K_LAST_VALUE, -1f),
            )
        }
    }

    /** 计步链路健康度快照，权限页用来判断「传感器在不在 / 注册成没成 / 多久没吐值」 */
    data class Health(
        val sensorPresent: Boolean,
        val registered: Boolean,
        val lastEventAt: Long,
        val lastValue: Float,
    )
}
