package com.todaylink.app

import com.todaylink.app.core.GeoUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 坐标系转换测试。
 *
 * 系统定位给的是 WGS-84，高德底图是 GCJ-02。不做转换地图上会固定偏移几百米，
 * 这是「定位不准」最容易踩的坑，所以单独锁住行为。
 */
class GeoUtilsTest {

    private val beijingWgs = 39.908_82 to 116.397_50

    @Test
    fun `境内坐标转换后有几百米量级的偏移`() {
        val (lat, lon) = GeoUtils.wgs84ToGcj02(beijingWgs.first, beijingWgs.second)
        val shift = GeoUtils.distanceMeters(beijingWgs.first, beijingWgs.second, lat, lon)
        // 北京一带 GCJ-02 偏移约 500~700 米
        assertTrue("偏移量应在 200~900 米之间，实际 $shift", shift in 200.0..900.0)
    }

    @Test
    fun `来回转换误差小于 5 米`() {
        val (gLat, gLon) = GeoUtils.wgs84ToGcj02(beijingWgs.first, beijingWgs.second)
        val (wLat, wLon) = GeoUtils.gcj02ToWgs84(gLat, gLon)
        val err = GeoUtils.distanceMeters(beijingWgs.first, beijingWgs.second, wLat, wLon)
        assertTrue("往返误差应小于 5 米，实际 $err", err < 5.0)
    }

    @Test
    fun `境外坐标不做偏移`() {
        val lat = 35.681_236
        val lon = 139.767_124 // 东京
        val (outLat, outLon) = GeoUtils.wgs84ToGcj02(lat, lon)
        assertEquals(lat, outLat, 1e-9)
        assertEquals(lon, outLon, 1e-9)
        assertTrue(GeoUtils.isOutOfChina(lat, lon))
    }

    @Test
    fun `国内多个城市的偏移都不为 0`() {
        val samples = listOf(
            22.543_096 to 114.057_868, // 深圳
            31.230_416 to 121.473_701, // 上海
            30.572_815 to 104.066_541, // 成都
        )
        for ((lat, lon) in samples) {
            val (gLat, gLon) = GeoUtils.wgs84ToGcj02(lat, lon)
            val shift = GeoUtils.distanceMeters(lat, lon, gLat, gLon)
            assertTrue("$lat,$lon 的偏移量异常：$shift", shift in 50.0..1200.0)
        }
    }

    @Test
    fun `无效坐标被拒绝`() {
        assertTrue(!GeoUtils.isCoordValid(0.0, 0.0))
        assertTrue(!GeoUtils.isCoordValid(91.0, 100.0))
        assertTrue(GeoUtils.isCoordValid(39.9, 116.4))
    }
}
