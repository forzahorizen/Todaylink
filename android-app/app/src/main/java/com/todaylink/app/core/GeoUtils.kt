package com.todaylink.app.core

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import java.util.Locale

object GeoUtils {
    private const val EARTH_RADIUS_M = 6_371_000.0

    // ---------------------------------------------------------------- 坐标系
    //
    // 安卓系统定位（LocationManager / GPS / 网络定位）给出的都是 WGS-84 原始坐标，
    // 而高德、腾讯、百度这类国内地图底图用的是 GCJ-02（「火星坐标系」）。
    // 直接把 WGS-84 丢给高德画点，全国范围内会固定偏移 300~800 米，
    // 这就是「定位看起来很不准」的主因，必须在渲染前转换。
    //
    // 存储、距离计算、行程识别仍统一用 WGS-84（双方一致即可，无需转换）。

    private const val GCJ_A = 6378245.0
    private const val GCJ_EE = 0.00669342162296594323

    /** 粗略判断是否在中国境外（境外不做偏移） */
    fun isOutOfChina(lat: Double, lon: Double): Boolean =
        lon < 72.004 || lon > 137.8347 || lat < 0.8293 || lat > 55.8271

    private fun transformLat(x: Double, y: Double): Double {
        var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * Math.PI) + 20.0 * sin(2.0 * x * Math.PI)) * 2.0 / 3.0
        ret += (20.0 * sin(y * Math.PI) + 40.0 * sin(y / 3.0 * Math.PI)) * 2.0 / 3.0
        ret += (160.0 * sin(y / 12.0 * Math.PI) + 320 * sin(y * Math.PI / 30.0)) * 2.0 / 3.0
        return ret
    }

    private fun transformLon(x: Double, y: Double): Double {
        var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * Math.PI) + 20.0 * sin(2.0 * x * Math.PI)) * 2.0 / 3.0
        ret += (20.0 * sin(x * Math.PI) + 40.0 * sin(x / 3.0 * Math.PI)) * 2.0 / 3.0
        ret += (150.0 * sin(x / 12.0 * Math.PI) + 300.0 * sin(x / 30.0 * Math.PI)) * 2.0 / 3.0
        return ret
    }

    /** WGS-84 → GCJ-02，用于在高德地图上正确落点 */
    fun wgs84ToGcj02(lat: Double, lon: Double): Pair<Double, Double> {
        if (isOutOfChina(lat, lon)) return lat to lon
        var dLat = transformLat(lon - 105.0, lat - 35.0)
        var dLon = transformLon(lon - 105.0, lat - 35.0)
        val radLat = lat / 180.0 * Math.PI
        var magic = sin(radLat)
        magic = 1 - GCJ_EE * magic * magic
        val sqrtMagic = sqrt(magic)
        dLat = (dLat * 180.0) / ((GCJ_A * (1 - GCJ_EE)) / (magic * sqrtMagic) * Math.PI)
        dLon = (dLon * 180.0) / (GCJ_A / sqrtMagic * cos(radLat) * Math.PI)
        return (lat + dLat) to (lon + dLon)
    }

    /** GCJ-02 → WGS-84（迭代反算，误差 < 1 米） */
    fun gcj02ToWgs84(lat: Double, lon: Double): Pair<Double, Double> {
        if (isOutOfChina(lat, lon)) return lat to lon
        var wgsLat = lat
        var wgsLon = lon
        repeat(5) {
            val (gcjLat, gcjLon) = wgs84ToGcj02(wgsLat, wgsLon)
            wgsLat += lat - gcjLat
            wgsLon += lon - gcjLon
        }
        return wgsLat to wgsLon
    }

    /** Haversine 距离（米） */
    fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        return 2 * EARTH_RADIUS_M * atan2(sqrt(a), sqrt(1 - a))
    }

    /** 方位角（0=北，90=东） */
    fun bearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(Math.toRadians(lat2))
        val x = cos(Math.toRadians(lat1)) * sin(Math.toRadians(lat2)) -
            sin(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    /** 依据 GPS 速度判断运动状态 */
    fun motionLabel(speedMs: Double): String = when {
        speedMs < 0.6 -> "静止"
        speedMs < 2.2 -> "步行"
        speedMs < 5.5 -> "骑行"
        else -> "驾车"
    }

    fun modeLabel(mode: String): String = when (mode) {
        "walking" -> "步行"
        "cycling" -> "骑行"
        "driving" -> "驾车"
        "stationary" -> "静止"
        else -> "未知"
    }

    fun modeKey(label: String): String = when (label) {
        "步行" -> "walking"
        "骑行" -> "cycling"
        "驾车" -> "driving"
        "静止" -> "stationary"
        else -> "unknown"
    }

    fun formatDistance(meters: Double): String = when {
        meters < 1000 -> "${meters.toInt()} m"
        meters < 100_000 -> String.format(Locale.US, "%.1f km", meters / 1000.0)
        else -> String.format(Locale.US, "%.0f km", meters / 1000.0)
    }

    fun formatSpeed(metersPerSecond: Double): String =
        String.format(Locale.US, "%.1f km/h", metersPerSecond * 3.6)

    fun formatBytes(bytes: Long): String = when {
        bytes <= 0 -> "—"
        bytes < 1024 -> "$bytes B"
        bytes < 1024L * 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
        else -> String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
    }

    fun formatCoord(lat: Double, lon: Double): String =
        String.format(Locale.US, "%.5f, %.5f", lat, lon)

    /**
     * 定位来源展示：上报值保持 gps / network / fused / passive，界面统一中文。
     *
     * 之前「我的位置」卡片直接把 `own.provider` 拼进界面，用户在首页看到的是
     * 「精度 30 m · network · 23:03」——一个英文枚举夹在中文句子里。
     */
    fun providerLabel(raw: String): String = when {
        raw.isBlank() -> "未知来源"
        raw.contains("gps", true) -> "GPS 定位"
        raw.contains("network", true) -> "网络定位"
        raw.contains("fused", true) -> "融合定位"
        raw.contains("passive", true) -> "被动定位"
        else -> raw
    }

    /** 网络类型展示：上报值保持 wifi/cellular，界面统一中文 */
    fun networkLabel(raw: String): String = when {
        raw.isBlank() || raw.equals("none", true) -> "无网络"
        raw.contains("wifi", true) -> "Wi-Fi"
        raw.contains("cellular", true) || raw.contains("mobile", true) -> "移动数据"
        raw.contains("ethernet", true) -> "有线网络"
        else -> raw
    }

    /** 手机号/账号脱敏：138****8888 */
    fun maskPhone(raw: String): String = when {
        raw.length >= 7 -> raw.substring(0, 3) + "****" + raw.takeLast(4)
        raw.isBlank() -> "—"
        else -> raw
    }

    /** 邮箱脱敏：ab***@example.com */
    fun maskEmail(raw: String): String {
        val at = raw.indexOf('@')
        if (at <= 0) return raw
        val name = raw.substring(0, at)
        val tail = raw.substring(at)
        val keep = if (name.length <= 2) 1 else 2
        return name.take(keep) + "***" + tail
    }

    /** 身份证脱敏：110101********1234 */
    fun maskIdCard(raw: String): String =
        if (raw.length >= 10) raw.take(6) + "*".repeat(raw.length - 10) + raw.takeLast(4) else raw

    /** 姓名脱敏：张*、李**、欧阳* */
    fun maskName(raw: String): String = when {
        raw.isBlank() -> "—"
        raw.length == 1 -> raw
        else -> raw.take(1) + "*".repeat(raw.length - 1)
    }

    /** 账号脱敏：手机号按手机号处理，邮箱按邮箱处理，其余只留首尾 */
    fun maskAccount(raw: String): String = when {
        raw.contains('@') -> maskEmail(raw)
        raw.matches(Regex("^1\\d{10}$")) -> maskPhone(raw)
        raw.length > 6 -> raw.take(2) + "***" + raw.takeLast(2)
        else -> raw
    }

    fun isCoordValid(lat: Double, lon: Double): Boolean =
        lat in -90.0..90.0 && lon in -180.0..180.0 && !(lat == 0.0 && lon == 0.0)
}
