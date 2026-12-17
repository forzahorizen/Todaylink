package com.todaylink.app.track

import com.todaylink.app.core.GeoUtils
import com.todaylink.app.data.LocationPoint
import com.todaylink.app.data.StayEntity
import com.todaylink.app.data.TripEntity
import kotlin.math.roundToInt

data class DetectConfig(
    val maxAccuracyM: Float = 100f,

    /**
     * 移动速度下限（m/s）。
     *
     * 原值 1.2（= 4.3 km/h）是把「原地漂移」误判成移动的唯一防线，但真人正常步速
     * 只有 1.0~1.4 m/s：实测一整天步行速度区间在 0.6~1.29 m/s，
     * 全部卡在 1.2 下面 → 整天被判成「静止」→ 只产出停留、一段行程都没有。
     * 防线改由「位移门槛随精度放大」承担，速度门槛退到 0.5（1.8 km/h）。
     */
    val minMoveSpeedMs: Double = 0.5,

    val minTripDistanceM: Double = 120.0,
    val minTripDurationMs: Long = 2 * 60_000,
    val minStayDurationMs: Long = 8 * 60_000,
    val maxGapMs: Long = 10 * 60_000,
    val jitterDistanceM: Double = 8.0,

    /** 静止漂移死区：与原点的距离在这个半径内一律视为没动，不累计距离 */
    val stationaryRadiusM: Double = 30.0,

    /**
     * 位移门槛随精度放大：两点距离的噪声量级 ≈ 1.5 × 精度。
     * 网络定位精度 40 m → 门槛 60 m（漂移不算移动）；GPS 精度 8 m → 门槛 30 m（走路照常认）。
     * 与 MotionGate 的「门槛 = max(30, max(prevAcc, acc) × 1.5)」同一套口径。
     */
    val accuracyFactor: Double = 1.5,

    /** 尖刺剔除：先远离 50m 以上、又在 3 分钟内回到原点 30m 内 → 该点不记录 */
    val spikeOutM: Double = 50.0,
    val spikeReturnM: Double = 30.0,
    val spikeMaxReturnMs: Long = 3 * 60_000,

    /**
     * 测速平滑窗口（区间个数）。
     * 单区间测速会被 GNSS 噪声打散，连续步行被切成 30~60 秒的碎片，
     * 碎片永远凑不满「≥120 秒」的行程门槛 → 一段行程都出不来。
     */
    val speedWindow: Int = 3,

    /** 移动区间之间允许的静态空档：等红灯、接电话不该把一段行程劈成两段 */
    val mergeGapMs: Long = 90_000,

    /** 速度上限（m/s）≈ 250 km/h。超过就是坐标跳飞，不是人走的。 */
    val maxPlausibleSpeedMs: Double = 70.0,
)

data class DetectResult(
    val trips: List<TripEntity>,
    val stays: List<StayEntity>,
)

/**
 * 行程识别（纯函数，无 Android 依赖，可在 JVM 单测中验证）：
 * - 精度差的点过滤
 * - 相邻点距离/时间计算速度
 * - 连续运动 ≥2 分钟且 ≥120 米 → 一段行程
 * - 连续静止 ≥8 分钟 → 一个停留点
 * - 超过 10 分钟的点间隔视为断档，分段处理
 * - 交通方式按平均速度：步行 < 8km/h、骑行 < 20km/h、其余驾车
 *
 * 修复：慢速步行被误判成静止、连续步行被切碎导致行程恒为 0。
 * 详见同目录 TRIP-DETECTOR-FIX.md。
 */
object TripDetector {

    fun detect(
        date: String,
        raw: List<LocationPoint>,
        config: DetectConfig = DetectConfig(),
    ): DetectResult {
        val points = sanitize(raw, config)
        if (points.size < 2) return DetectResult(emptyList(), emptyList())

        val trips = mutableListOf<TripEntity>()
        val stays = mutableListOf<StayEntity>()

        for (segment in splitByGap(points, config.maxGapMs)) {
            /*
             * 坐标跳飞（例如误报成远处的热点坐标）会让两段脱敏数据之间
             * 出现 1000 公里的「位移」，直接算出一段 2000 km 的假行程。
             * 超过 maxPlausibleSpeedMs 的区间一律不算移动，在这里断开。
             */
            for (piece in splitByImplausibleSpeed(segment, config)) {
                /*
                 * 先清洗再识别：
                 * 1) 尖刺剔除 —— 位置突然跳出去、又在几分钟内回到原处，是定位漂移不是移动；
                 * 2) 静止死区 —— 原地待着时 30m 内的来回偏移不累计距离（半径随精度放大）。
                 * 两步都只在内存里做，原始点仍按原样上报（服务端保留全量，可回溯）。
                 */
                val cleaned = suppressStationaryDrift(despike(piece, config), config)
                if (cleaned.size < 2) continue
                detectSegment(date, cleaned, config, trips, stays)
            }
        }

        return DetectResult(
            trips = trips.sortedBy { it.startTs },
            stays = stays.sortedBy { it.arrivalTs },
        )
    }

    private fun detectSegment(
        date: String,
        points: List<LocationPoint>,
        config: DetectConfig,
        trips: MutableList<TripEntity>,
        stays: MutableList<StayEntity>,
    ) {
        val n = points.size
        val intervals = n - 1
        val distance = DoubleArray(intervals)
        val seconds = DoubleArray(intervals)
        val rawSpeed = DoubleArray(intervals)
        // 每个区间的位移门槛：随两端精度放大
        val minDistance = DoubleArray(intervals)

        for (i in 0 until intervals) {
            seconds[i] = (points[i + 1].ts - points[i].ts) / 1000.0
            distance[i] = GeoUtils.distanceMeters(
                points[i].lat, points[i].lon,
                points[i + 1].lat, points[i + 1].lon,
            )
            rawSpeed[i] = if (seconds[i] > 0) distance[i] / seconds[i] else 0.0
            minDistance[i] = maxOf(
                config.stationaryRadiusM,
                maxOf(accuracyOf(points[i]), accuracyOf(points[i + 1])) * config.accuracyFactor,
            )
        }

        // 滑动窗口测速：窗口内的距离 / 时间，抵消单区间的噪声抖动
        val speed = DoubleArray(intervals)
        val win = config.speedWindow.coerceAtLeast(1)
        for (i in 0 until intervals) {
            val lo = maxOf(0, i - win + 1)
            var d = 0.0
            var t = 0.0
            for (k in lo..i) {
                d += distance[k]
                t += seconds[k]
            }
            speed[i] = if (t > 0) d / t else 0.0
        }

        val moving = BooleanArray(intervals)
        for (i in 0 until intervals) {
            moving[i] = seconds[i] > 0 &&
                distance[i] >= minDistance[i] &&
                distance[i] >= config.jitterDistanceM &&
                speed[i] >= config.minMoveSpeedMs
        }

        // 切成连续区间
        val runs = mutableListOf<Run>()
        var i = 0
        while (i < intervals) {
            val mv = moving[i]
            var j = i
            while (j < intervals && moving[j] == mv) j += 1
            runs += Run(mv, i, j)
            i = j
        }

        // 移动段之间只隔着很短的静态段 → 并成一段行程
        val merged = mutableListOf<Run>()
        var k = 0
        while (k < runs.size) {
            val r = runs[k]
            if (!r.moving) {
                merged += r
                k += 1
                continue
            }
            var end = r.end
            var j = k + 1
            while (j + 1 < runs.size && !runs[j].moving && runs[j + 1].moving) {
                var gap = 0.0
                for (x in runs[j].start until runs[j].end) gap += seconds[x]
                if (gap > config.mergeGapMs / 1000.0) break
                end = runs[j + 1].end
                j += 2
            }
            merged += Run(true, r.start, end)
            k = if (j > k + 1) j else k + 1
        }

        for (run in merged) {
            val start = run.start
            val end = minOf(run.end, points.size - 1)
            if (end <= start) continue

            val duration = points[end].ts - points[start].ts
            var dist = 0.0
            var maxSpeed = 0.0
            for (x in start until end) {
                dist += distance[x]
                if (rawSpeed[x] > maxSpeed) maxSpeed = rawSpeed[x]
            }

            if (run.moving) {
                if (duration >= config.minTripDurationMs && dist >= config.minTripDistanceM) {
                    trips += buildTrip(date, points, start, end, dist, duration, maxSpeed)
                }
            } else {
                if (duration >= config.minStayDurationMs) {
                    stays += buildStay(date, points, start, end)
                }
            }
        }
    }

    private class Run(val moving: Boolean, val start: Int, val end: Int)

    private fun buildTrip(
        date: String,
        points: List<LocationPoint>,
        start: Int,
        end: Int,
        distanceM: Double,
        durationMs: Long,
        maxSpeedMs: Double,
    ): TripEntity {
        val durationSec = (durationMs / 1000.0).coerceAtLeast(1.0)
        val avg = distanceM / durationSec
        val mode = when {
            avg < 2.2 -> "walking"
            avg < 5.5 -> "cycling"
            else -> "driving"
        }
        val first = points[start]
        val last = points[end]
        return TripEntity(
            id = "trip_${date}_${first.ts}",
            localDate = date,
            startTs = first.ts,
            endTs = last.ts,
            startLat = first.lat,
            startLon = first.lon,
            endLat = last.lat,
            endLon = last.lon,
            distanceM = distanceM,
            durationMs = durationMs,
            avgSpeedMs = avg,
            maxSpeedMs = maxSpeedMs,
            mode = mode,
            pointCount = end - start + 1,
            polyline = downsample(points, start, end, 200).joinToString(";") { "${it.lat},${it.lon}" },
        )
    }

    private fun buildStay(
        date: String,
        points: List<LocationPoint>,
        start: Int,
        end: Int,
    ): StayEntity {
        val slice = points.subList(start, end + 1)
        val lat = slice.sumOf { it.lat } / slice.size
        val lon = slice.sumOf { it.lon } / slice.size
        val radius = slice.maxOf { GeoUtils.distanceMeters(lat, lon, it.lat, it.lon) }
        return StayEntity(
            id = "stay_${date}_${slice.first().ts}",
            localDate = date,
            arrivalTs = slice.first().ts,
            departureTs = slice.last().ts,
            lat = lat,
            lon = lon,
            radiusM = radius,
            address = "",
        )
    }

    private fun sanitize(raw: List<LocationPoint>, config: DetectConfig): List<LocationPoint> {
        val out = ArrayList<LocationPoint>(raw.size)
        for (point in raw.sortedBy { it.ts }) {
            if (!GeoUtils.isCoordValid(point.lat, point.lon)) continue
            if (point.accuracy > 0f && point.accuracy > config.maxAccuracyM) continue

            val last = out.lastOrNull()
            if (last != null) {
                if (point.ts - last.ts < 3_000L) {
                    val d = GeoUtils.distanceMeters(last.lat, last.lon, point.lat, point.lon)
                    if (d < 3.0) continue
                }
            }
            out += point
        }
        return out
    }

    /** 精度取用：0 / 负数视为「没有精度信息」，按 0 处理（门槛取下限 30m） */
    private fun accuracyOf(point: LocationPoint): Double =
        if (point.accuracy > 0f) point.accuracy.toDouble() else 0.0

    /**
     * 尖刺剔除：A → B → C 中，B 先远离 A、又很快回到 C 附近，且 A 与 C 本身很近，
     * 说明 B 是一次定位漂移（典型：室内 GNSS 突然跳到几百米外又跳回来）。
     *
     * 判定用的是「出去的距离」和「回来的距离」都够大、而首尾距离够小，
     * 不看速度 —— 漂移往往发生在几秒内，用速度判只会把它当成高速移动。
     * 迭代最多 3 轮，处理连续多个漂移点。原始点不动，只在识别行程时剔除。
     */
    private fun despike(points: List<LocationPoint>, config: DetectConfig): List<LocationPoint> {
        if (points.size < 3) return points
        var cur = points
        repeat(3) {
            if (cur.size < 3) return cur
            val out = ArrayList<LocationPoint>(cur.size)
            out += cur[0]
            var removed = false
            var i = 1
            while (i < cur.size - 1) {
                val a = out.last()
                val b = cur[i]
                val c = cur[i + 1]
                val ab = GeoUtils.distanceMeters(a.lat, a.lon, b.lat, b.lon)
                val bc = GeoUtils.distanceMeters(b.lat, b.lon, c.lat, c.lon)
                val ac = GeoUtils.distanceMeters(a.lat, a.lon, c.lat, c.lon)
                val quickReturn = c.ts - b.ts in 1..config.spikeMaxReturnMs
                if (quickReturn && ab >= config.spikeOutM && bc >= config.spikeOutM && ac <= config.spikeReturnM) {
                    removed = true
                    i += 1
                    continue
                }
                out += b
                i += 1
            }
            out += cur.last()
            cur = out
            if (!removed) return cur
        }
        return cur
    }

    /**
     * 静止漂移抑制：以「走出静止圈」为唯一条件。
     *
     * 站在原地时，GNSS 会在 20-30m 内来回跳，按速度判每次都算「移动」，
     * 一天能累出好几公里。这里改成锚点模型：只要还在锚点圈内，
     * 这个点就不输出，不参与距离累计、也不参与移动/静止分段；
     * 走出圈的第一个点才成为新锚点。
     *
     * 半径随精度放大（max(30m, 精度×1.5)）：网络定位精度 40m 时圈是 60m，
     * 原地漂移推不动锚点；GPS 精度 8m 时圈还是 30m，真实步行照常被认出来。
     *
     * 代价是每次真实移动的前 30m 不计入距离（行程门槛本来就是 120m，
     * 相对误差可接受），换来的是「坐着不动里程不再乱涨」。
     * 原始点不在这一层删除，仍按原样入库/上报，可回溯。
     */
    private fun suppressStationaryDrift(
        points: List<LocationPoint>,
        config: DetectConfig,
    ): List<LocationPoint> {
        if (points.size < 2) return points
        val out = ArrayList<LocationPoint>(points.size)
        var anchor = points[0]
        out += anchor
        for (p in points.drop(1)) {
            val radius = maxOf(
                config.stationaryRadiusM,
                maxOf(accuracyOf(anchor), accuracyOf(p)) * config.accuracyFactor,
            )
            // 还在静止圈内 → 判为未移动，直接跳过
            if (GeoUtils.distanceMeters(anchor.lat, anchor.lon, p.lat, p.lon) <= radius) continue
            anchor = p
            out += p
        }
        // 末尾补回最后一个原始点：否则长时间原地不动会被压成一个点，
        // 停留（stay）就因为没有时间跨度而消失。
        val last = points.last()
        if (out.last().ts != last.ts) out += last
        return out
    }

    private fun splitByGap(points: List<LocationPoint>, maxGapMs: Long): List<List<LocationPoint>> {
        val segments = mutableListOf<List<LocationPoint>>()
        var current = mutableListOf<LocationPoint>()
        for (point in points) {
            if (current.isNotEmpty() && point.ts - current.last().ts > maxGapMs) {
                segments += current
                current = mutableListOf()
            }
            current += point
        }
        if (current.isNotEmpty()) segments += current
        return segments
    }

    /**
     * 坐标跳飞保护：相邻两点的 implied 速度超过 maxPlausibleSpeedMs 就不是人走的，
     * 在这里断开，让跳飞前后的点各自成段。
     *
     * 实测出现过一条远离当前城市的跳变点插在正常定位中间，
     * 两头各一千多公里 —— 不拦的话会算出一段 2000 km 的假行程。
     */
    private fun splitByImplausibleSpeed(
        points: List<LocationPoint>,
        config: DetectConfig,
    ): List<List<LocationPoint>> {
        if (points.size < 2) return listOf(points)
        val out = mutableListOf<List<LocationPoint>>()
        var current = mutableListOf(points[0])
        for (i in 0 until points.size - 1) {
            val dt = points[i + 1].ts - points[i].ts
            val d = GeoUtils.distanceMeters(
                points[i].lat, points[i].lon,
                points[i + 1].lat, points[i + 1].lon,
            )
            if (dt > 0 && d / (dt / 1000.0) > config.maxPlausibleSpeedMs) {
                if (current.size >= 2) out += current
                current = mutableListOf(points[i + 1])
            } else {
                current += points[i + 1]
            }
        }
        if (current.size >= 2) out += current
        return out
    }

    private fun downsample(
        points: List<LocationPoint>,
        start: Int,
        end: Int,
        maxCount: Int,
    ): List<LocationPoint> {
        val count = end - start + 1
        if (count <= maxCount) return points.subList(start, end + 1)
        val step = (count - 1).toDouble() / (maxCount - 1)
        return (0 until maxCount).map { index ->
            val offset = (index * step).roundToInt().coerceIn(0, count - 1)
            points[start + offset]
        }
    }
}
