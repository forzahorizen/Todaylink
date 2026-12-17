package com.todaylink.app.ui

import com.todaylink.app.core.GeoUtils
import com.todaylink.app.net.PointDto
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot

/**
 * 轨迹预处理：原始定位点 → 能看的线。
 *
 * 原始数据有三个毛病，直接连成线就是「蜘蛛网」：
 * 1. 静止时同一位置反复上报（几十个点叠在一起）
 * 2. 网络定位点精度 50~60m，会突然甩出去 60~100m 再回来（尖刺）
 * 3. 中间断联十几分钟，直连会画出一条「瞬移」长线
 *
 * 处理顺序：清点 → 分段 → 每段 Douglas-Peucker 抽稀。
 */
internal object TrailGeometry {

    /** 精度差于此值的点直接丢（网络定位的粗点，50m 以上基本都会甩出尖刺） */
    private const val MAX_ACCURACY = 50f

    /** 位移小于此值视为原地重复上报 */
    private const val MIN_MOVE_M = 3.0

    /** 隐含速度超过此值（约 216km/h）判为跳点 */
    private const val MAX_SPEED_MS = 60.0

    /** 尖刺判定：往前跳这么多、又马上缩回来 */
    private const val SPIKE_JUMP_M = 32.0
    private const val SPIKE_BACK_M = 22.0
    private const val SPIKE_MIN_ACCURACY = 38f

    /** 超过这个间隔算「信号中断」，线要断开 */
    const val GAP_MS = 15 * 60 * 1000L

    fun clean(raw: List<PointDto>): List<PointDto> {
        val sorted = raw
            .asSequence()
            .filter { GeoUtils.isCoordValid(it.lat, it.lon) }
            .filter { it.accuracy <= 0f || it.accuracy <= MAX_ACCURACY }
            .sortedBy { it.ts }
            .toList()
        if (sorted.size < 3) return sorted

        val kept = ArrayList<PointDto>(sorted.size)
        sorted.forEachIndexed { index, p ->
            val prev = kept.lastOrNull()
            if (prev == null) {
                kept.add(p)
                return@forEachIndexed
            }
            val d = GeoUtils.distanceMeters(prev.lat, prev.lon, p.lat, p.lon)
            if (d < MIN_MOVE_M) return@forEachIndexed

            val dtSec = (p.ts - prev.ts).coerceAtLeast(1L) / 1000.0
            if (p.accuracy > 35f && d / dtSec > MAX_SPEED_MS) return@forEachIndexed

            // 尖刺：前后都在附近，只有它自己甩出去很远
            if (p.accuracy >= SPIKE_MIN_ACCURACY && index + 1 < sorted.size && d > SPIKE_JUMP_M) {
                val next = sorted[index + 1]
                val back = GeoUtils.distanceMeters(p.lat, p.lon, next.lat, next.lon)
                if (back < SPIKE_BACK_M) return@forEachIndexed
            }
            kept.add(p)
        }

        // 最后一个点代表「现在」，即使原地不动也要保留
        val lastRaw = sorted.last()
        val lastKept = kept.lastOrNull()
        if (lastKept == null) {
            kept.add(lastRaw)
        } else if (lastKept.ts != lastRaw.ts &&
            GeoUtils.distanceMeters(lastKept.lat, lastKept.lon, lastRaw.lat, lastRaw.lon) >= MIN_MOVE_M
        ) {
            kept.add(lastRaw)
        }
        return kept
    }

    /** 按时间间隔断段：断点之间不画实线，用虚线提示信号丢失 */
    fun segments(points: List<PointDto>, gapMs: Long = GAP_MS): List<List<PointDto>> {
        if (points.size < 2) return if (points.isEmpty()) emptyList() else listOf(points)
        val out = mutableListOf<List<PointDto>>()
        var current = mutableListOf(points.first())
        for (i in 1 until points.size) {
            val prev = points[i - 1]
            val p = points[i]
            val gap = p.ts - prev.ts > gapMs
            val jump = GeoUtils.distanceMeters(prev.lat, prev.lon, p.lat, p.lon) > 3000.0
            if (gap || jump) {
                if (current.isNotEmpty()) out.add(current)
                current = mutableListOf()
            }
            current.add(p)
        }
        if (current.isNotEmpty()) out.add(current)
        return out
    }

    /** Douglas-Peucker：误差 tolerance 米以内的中间点全部丢掉 */
    fun simplify(points: List<PointDto>, toleranceM: Double = 4.0): List<PointDto> {
        if (points.size <= 2) return points
        val keep = BooleanArray(points.size)
        keep[0] = true
        keep[points.lastIndex] = true
        val stack = ArrayDeque<IntArray>()
        stack.addLast(intArrayOf(0, points.lastIndex))
        while (stack.isNotEmpty()) {
            val (start, end) = stack.removeLast()
            if (end <= start + 1) continue
            var far = -1
            var maxD = 0.0
            for (i in start + 1 until end) {
                val d = perpendicularMeters(points[i], points[start], points[end])
                if (d > maxD) {
                    maxD = d
                    far = i
                }
            }
            if (maxD > toleranceM && far > 0) {
                keep[far] = true
                stack.addLast(intArrayOf(start, far))
                stack.addLast(intArrayOf(far, end))
            }
        }
        return points.filterIndexed { index, _ -> keep[index] }
    }

    /** 点到线段的垂距（把经纬度近似成平面米） */
    private fun perpendicularMeters(p: PointDto, a: PointDto, b: PointDto): Double {
        val latRad = Math.toRadians((a.lat + b.lat) / 2.0)
        val kx = 111_320.0 * cos(latRad)
        val ky = 110_540.0
        val px = (p.lon - a.lon) * kx
        val py = (p.lat - a.lat) * ky
        val bx = (b.lon - a.lon) * kx
        val by = (b.lat - a.lat) * ky
        val len = hypot(bx, by)
        return if (len < 1e-6) hypot(px, py) else abs(bx * py - by * px) / len
    }

    /**
     * 折线平滑：每个拐点做二次贝塞尔倒角，输出更密的点。
     * 高德只画直线段，点稀的时候一眼就是「一条折线接一条折线」；
     * 倒角后是一条连续曲线，不会过冲（比 Catmull-Rom 安全）。
     */
    fun smooth(points: List<PointDto>, samples: Int = 5): List<PointDto> {
        if (points.size < 3 || samples < 2) return points
        val out = ArrayList<PointDto>(points.size * samples)
        out.add(points.first())
        for (i in 1 until points.lastIndex) {
            val prev = points[i - 1]
            val cur = points[i]
            val next = points[i + 1]
            val startLat = (prev.lat + cur.lat) / 2.0
            val startLon = (prev.lon + cur.lon) / 2.0
            val endLat = (cur.lat + next.lat) / 2.0
            val endLon = (cur.lon + next.lon) / 2.0
            val startTs = (prev.ts + cur.ts) / 2
            val endTs = (cur.ts + next.ts) / 2
            for (s in 1..samples) {
                val t = s.toDouble() / samples
                val mt = 1.0 - t
                val lat = mt * mt * startLat + 2 * mt * t * cur.lat + t * t * endLat
                val lon = mt * mt * startLon + 2 * mt * t * cur.lon + t * t * endLon
                val ts = (startTs + (endTs - startTs) * t).toLong()
                out.add(PointDto(ts = ts, lat = lat, lon = lon))
            }
        }
        out.add(points.last())
        return out
    }

    /** 解析 TripDto.polyline（"lat,lon;lat,lon"），拿不到就返回 null */
    fun tripMidpoint(polyline: String): Pair<Double, Double>? {
        if (polyline.isBlank()) return null
        val coords = polyline.split(';').mapNotNull { seg ->
            val parts = seg.split(',')
            if (parts.size < 2) return@mapNotNull null
            val lat = parts[0].trim().toDoubleOrNull() ?: return@mapNotNull null
            val lon = parts[1].trim().toDoubleOrNull() ?: return@mapNotNull null
            lat to lon
        }
        if (coords.isEmpty()) return null
        return coords[coords.size / 2]
    }
}
