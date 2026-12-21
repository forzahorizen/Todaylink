package com.todaylink.app.track

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import com.todaylink.app.core.GeoUtils
import kotlin.math.sqrt

/**
 * 两级运动判定（1.0.17）。
 *
 * 旧实现是 `位移 >= 30m || 步数增量 >= 3`：两个条件的「或」，且步数传感器不可用时
 * deltaSince 返回 -1，实际退化成「只看 GPS 位移」—— 定位漂移一点就判成"人在移动"，
 * 这正是「定位乱跳」被当成真实行程的原因。
 *
 * 现在严格按顺序：
 *   Stage 1  传感器门禁：陀螺仪角速度 / 线性加速度 / 步数增量，判定 MOVING / STILL / UNKNOWN
 *   Stage 2  定位确认：只有 Stage 1 放行后才侦测定位位移、速度、连续点数
 *
 * 关键：**传感器不可用是 UNKNOWN，不是 0 步，也不是"没动"**。默认不允许
 * UNKNOWN 时回落到纯位移判定（allowUnknownFallback=false），并输出 evidence 留痕。
 * 宁可标「未知」，也不要把 GPS 漂移写进运动状态。
 *
 * 本类不注册两套定位、不改 Room、不改上传 DTO；只做判定并给出可回溯证据字符串。
 */
data class MotionRules(
    /** 陀螺仪角速度 RMS 阈值（rad/s） */
    val gyroRmsThreshold: Float = 0.12f,
    /** 线性加速度 RMS 阈值（m/s²，已去重力） */
    val accelRmsThreshold: Float = 0.55f,
    /** 一个采样窗口内新增步数阈值 */
    val stepDeltaThreshold: Int = 3,
    /** Stage 2 定位确认：最小位移 */
    val minMoveDistanceM: Double = 30.0,
    /**
     * Stage 2 位移阈值要跟着定位精度放大：
     * 35m 精度的点相邻差 30m 完全可能是噪声，拿固定 30m 去卡等于没卡。
     * 实际门槛 = max(minMoveDistanceM, max(prevAcc, acc) * accuracyFactor)。
     *
     * 取 1.5 的依据：两次定位误差各自约 ±r，两点距离的噪声量级 ≈ 1.5r；
     * 35m 精度 → 门槛 52m（步行 30s 约 42m，会多等一个采样点才确认移动，可接受）；
     * GPS 8m 精度 → 12m < 30m，仍按 30m 走，不影响正常步行判定。
     */
    val accuracyFactor: Double = 1.5,
    /** Stage 2 定位确认：隐含速度上限，超过视为定位漂移 */
    val maxConfirmSpeedMps: Double = 45.0,
    /** Stage 2 需要连续几个点都满足才算「定位开始移动」 */
    val minConfirmPoints: Int = 2,
    /**
     * 有步数传感器却没有步数时的"车行兜底速度"（m/s）。
     * 走路一定产生步数；步数为 0 还能算移动的，只可能是车/电动车这类位移。
     * 门槛取 5.5 m/s（≈20 km/h）：真机实测 35m 精度下，室内网络点抖动偶发 4 m/s，
     * 4.0 会被它骗过去；20 km/h 以上才认，宁可漏判慢骑，也不把「坐着玩手机」写成移动。
     */
    val vehicleSpeedMps: Double = 5.5,
    /** 传感器证据的时间窗口 */
    val sensorWindowMs: Long = 5_000L,
    /** 传感器全不可用时是否允许回落到「只看位移」。默认 false：标 UNKNOWN */
    val allowUnknownFallback: Boolean = false,
)

enum class SensorVerdict { MOVING, STILL, UNKNOWN }

data class MotionDecision(
    val moving: Boolean,
    val stage1: SensorVerdict,
    val stage2Confirmed: Boolean,
    /** 机读原因码，便于与服务端清洗规则对齐 */
    val reason: String,
    val confidence: Float,
    /** 人读证据：落日志 / 未来写进 quality 字段，做到不静默 */
    val evidence: String,
    /** -1 = 传感器不可用（未知），不是 0 步 */
    val stepsDelta: Int,
)

class MotionGate(
    context: Context,
    private val rules: MotionRules = MotionRules(),
) : SensorEventListener {

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val gyro = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val accel = sm?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)

    /** 步数由外部 StepCounter 提供，避免同一传感器重复注册（省电，也避免两个实例状态打架） */
    private var stepSource: StepCounter? = null
    @Volatile private var lastStepTotal: Float = -1f
    @Volatile private var stepDelta: Int = -1

    private val gyroSamples = ArrayDeque<Pair<Long, Float>>()
    private val accelSamples = ArrayDeque<Pair<Long, Float>>()
    @Volatile private var registered = false
    private var confirmStreak = 0

    val sensorSummary: String
        get() = "gyro=off accel=${accel != null} step=${stepSource?.available == true}"

    fun attachStepSource(counter: StepCounter) {
        stepSource = counter
        lastStepTotal = counter.snapshot()
    }

    fun start() {
        if (registered) return
        runCatching {
            /*
             * 省电：不再常驻注册 TYPE_GYROSCOPE。
             * 陀螺仪是毫安级常开传感器，而运动门禁只需要「有没有在动」——
             * 线性加速度 + 系统计步器（硬件低功耗）两条证据已经够用：
             * 走路必然产生步数，坐车/骑车由加速度 RMS 兜住，静止时两者都安静。
             * gyro 相关字段保留，仅用于日志与兼容旧规则。
             */
            accel?.let { sm?.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
            registered = true
            Log.i(TAG, "motion gate start $sensorSummary rules=$rules")
        }.onFailure { Log.w(TAG, "motion gate register failed", it) }
    }

    fun stop() {
        if (!registered) return
        runCatching { sm?.unregisterListener(this) }
        registered = false
        gyroSamples.clear()
        accelSamples.clear()
    }

    override fun onSensorChanged(event: SensorEvent) {
        val t = System.currentTimeMillis()
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
                val v = event.values
                val mag = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
                addSample(gyroSamples, t, mag)
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                val v = event.values
                val mag = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
                addSample(accelSamples, t, mag)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun addSample(buf: ArrayDeque<Pair<Long, Float>>, t: Long, v: Float) {
        synchronized(buf) {
            buf.addLast(t to v)
            while (buf.size > 256) buf.removeFirst()
        }
    }

    private fun rms(buf: ArrayDeque<Pair<Long, Float>>, now: Long): Pair<Float, Int> {
        synchronized(buf) {
            while (buf.isNotEmpty() && now - buf.first().first > rules.sensorWindowMs) buf.removeFirst()
            if (buf.isEmpty()) return 0f to 0
            var sum = 0.0
            for ((_, v) in buf) sum += v.toDouble() * v
            return sqrt(sum / buf.size).toFloat() to buf.size
        }
    }

    /** Stage 1：只依据传感器，完全不看定位。 */
    fun evaluate(now: Long = System.currentTimeMillis()): Pair<SensorVerdict, String> {
        val (g, gn) = rms(gyroSamples, now)
        val (a, an) = rms(accelSamples, now)
        val src = stepSource
        if (src != null) {
            val snap = src.snapshot()
            stepDelta = if (snap < 0f || lastStepTotal < 0f) -1
            else (snap - lastStepTotal).toInt().coerceAtLeast(0)
            lastStepTotal = snap
        }
        val hasSensor = gyro != null || accel != null || src?.available == true
        val hasFreshData = gn > 0 || an > 0 || stepDelta >= 0
        val evidence = "gyroRms=${"%.3f".format(g)}(n=$gn) " +
            "accelRms=${"%.3f".format(a)}(n=$an) stepDelta=$stepDelta $sensorSummary"

        if (!hasSensor) return SensorVerdict.UNKNOWN to "$evidence | NO_SENSOR"
        val motion = g >= rules.gyroRmsThreshold ||
            a >= rules.accelRmsThreshold ||
            (stepDelta >= 0 && stepDelta >= rules.stepDeltaThreshold)
        if (motion) return SensorVerdict.MOVING to "$evidence | S1_MOVING"
        // 有传感器但窗口内一个样本都没有：传感器可能被系统挂起，不能当作「确认静止」
        if (!hasFreshData) return SensorVerdict.UNKNOWN to "$evidence | SENSOR_STALE"
        return SensorVerdict.STILL to "$evidence | S1_STILL"
    }

    /**
     * 两级判定入口。prev* 为上一个采纳点；首点传 0 / 0 / 0。
     * accuracy 传 0 表示「没有精度信息」，此时不放大门槛（按规则里的最小位移走）。
     */
    fun decide(
        prevLat: Double,
        prevLon: Double,
        prevTs: Long,
        lat: Double,
        lon: Double,
        ts: Long,
        prevAccuracy: Float = 0f,
        accuracy: Float = 0f,
    ): MotionDecision {
        val (stage1, s1Evidence) = evaluate(ts)
        val hasPrev = prevTs > 0 && !(prevLat == 0.0 && prevLon == 0.0)
        val distanceM = if (hasPrev) GeoUtils.distanceMeters(prevLat, prevLon, lat, lon) else 0.0
        val dtSec = if (hasPrev && ts > prevTs) (ts - prevTs) / 1000.0 else 0.0
        val speed = if (dtSec > 0) distanceM / dtSec else 0.0
        // 精度越大，越不能相信「这两点之间真的移动了这么多」。
        // Float.MAX_VALUE / 非有限值表示「没有精度信息」，按 0 处理，不能把门槛顶到天上。
        fun acc(v: Float): Double =
            if (!v.isFinite() || v <= 0f || v >= 1000f) 0.0 else v.toDouble()
        val accFloor = maxOf(acc(prevAccuracy), acc(accuracy)) * rules.accuracyFactor
        val requiredM = maxOf(rules.minMoveDistanceM, accFloor)
        val locEvidence = "dist=${"%.1f".format(distanceM)}m dt=${"%.1f".format(dtSec)}s " +
            "v=${"%.1f".format(speed)}m/s need=${"%.1f".format(requiredM)}m"

        // Stage 1 未放行 → 不进入 Stage 2。这是与旧 OR 逻辑最本质的区别。
        if (stage1 == SensorVerdict.STILL) {
            confirmStreak = 0
            return MotionDecision(
                moving = false, stage1 = stage1, stage2Confirmed = false,
                reason = "S1_STILL", confidence = 0.9f,
                evidence = "$s1Evidence | $locEvidence | 门禁未放行，不侦测定位",
                stepsDelta = stepDelta,
            )
        }
        if (stage1 == SensorVerdict.UNKNOWN && !rules.allowUnknownFallback) {
            confirmStreak = 0
            return MotionDecision(
                moving = false, stage1 = stage1, stage2Confirmed = false,
                reason = "S1_UNKNOWN_NO_FALLBACK", confidence = 0f,
                evidence = "$s1Evidence | $locEvidence | 传感器证据未知，标未知而非静默判移动",
                stepsDelta = -1,
            )
        }

        // Stage 2：传感器已放行，才侦测「定位是否真的开始移动」
        // 步数约束：步数可用且为 0 时，只有速度达到车行量级才认移动。
        // 否则「坐着玩手机 + 室内 35m 网络定位漂移」会被写成 moving=true（真机实测过）。
        val stepKnown = stepDelta >= 0
        val strideOk = !stepKnown || stepDelta >= 1 || speed >= rules.vehicleSpeedMps
        val plausible = hasPrev &&
            distanceM >= requiredM &&
            speed <= rules.maxConfirmSpeedMps &&
            strideOk
        if (plausible) confirmStreak++ else confirmStreak = 0
        val confirmed = confirmStreak >= rules.minConfirmPoints
        val reason = when {
            !hasPrev -> "S2_NO_PREV_POINT"
            !strideOk -> "S2_STEPS_ZERO"
            !plausible -> "S2_NOT_CONFIRMED"
            !confirmed -> "S2_WAITING_STREAK"
            else -> "S1_MOVING_S2_CONFIRMED"
        }
        val confidence = if (stage1 == SensorVerdict.UNKNOWN) 0.35f else if (confirmed) 0.95f else 0.6f
        return MotionDecision(
            moving = confirmed,
            stage1 = stage1,
            stage2Confirmed = confirmed,
            reason = reason,
            confidence = confidence,
            evidence = "$s1Evidence | $locEvidence | streak=$confirmStreak/${rules.minConfirmPoints} " +
                "stepGate=$strideOk",
            stepsDelta = if (stepDelta < 0) -1 else stepDelta,
        )
    }

    companion object {
        private const val TAG = "TodayLinkMotion"
    }
}
