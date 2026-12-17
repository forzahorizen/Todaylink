package com.todaylink.app

import com.todaylink.app.track.StayConfig
import com.todaylink.app.track.StayDepartureEngine
import com.todaylink.app.track.StayEvent
import com.todaylink.app.track.StayReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 在线判定状态机的单元测试。
 *
 * 核心规则：**先真的移动过、再真的静下来**，才报「到达」。
 * 所以用例里除了「走没走」，还要喂步数 —— 步数是静止的主判据。
 */
class StayDepartureEngineTest {

    /** 1 米 ≈ 0.00000899 度纬度 */
    private val metersPerDegLat = 111_320.0

    private fun lat(base: Double, meters: Double) = base + meters / metersPerDegLat

    private val cfg = StayConfig(
        maxAccuracyM = 120f,
        stayRadiusM = 120.0,
        leaveRadiusM = 200.0,
        minStayMs = 5 * 60_000L,
        graceMs = 90_000L,
        maxGapMs = 30 * 60_000L,
        autoReportStayMs = 30 * 60_000L,
        minMoveSteps = 40,
        moveDistanceM = 150.0,
        idleMs = 3 * 60_000L,
        moveSpeedMs = 1.0f,
        moveStepsPerSample = 8,
    )

    private val baseLat = 26.5823
    private val baseLon = 101.7185
    private val t0 = 1_760_000_000_000L

    /**
     * 模拟「走 4 分钟过来、然后停在原地」。
     * @param stopSteps 停下来之后每次采样还剩多少步（模拟手抖/小走动）
     */
    private fun walkThenStop(
        engine: StayDepartureEngine,
        stopMinutes: Int = 10,
        stopSteps: Int = 0,
    ): List<StayEvent> {
        val events = mutableListOf<StayEvent>()
        // 起点离目标 400 米，每 30 秒一个点，每次 40 步、速度 1.4m/s
        for (i in 0 until 8) {
            val d = 400.0 - i * 40.0
            events += engine.onPoint(
                lat = lat(baseLat, d),
                lon = baseLon,
                accuracy = 10f,
                speed = 1.4f,
                ts = t0 + i * 30_000L,
                stepsDelta = 40,
            )
        }
        // 停在原地：每 30 秒一个点，步数为 0
        val stopAt = t0 + 8 * 30_000L
        for (m in 0..stopMinutes * 2) {
            events += engine.onPoint(
                lat = baseLat,
                lon = baseLon,
                accuracy = 10f,
                speed = 0f,
                ts = stopAt + m * 30_000L,
                stepsDelta = stopSteps,
            )
        }
        return events
    }

    @Test
    fun `原地不动永远不报到达`() {
        val engine = StayDepartureEngine(cfg)
        val events = mutableListOf<StayEvent>()
        // 一直待在原地，10 分钟，没有任何步数
        for (m in 0..20) {
            events += engine.onPoint(baseLat, baseLon, 10f, 0f, t0 + m * 30_000L, stepsDelta = 0)
        }
        assertTrue("没移动过就不该有到达", events.none { it is StayEvent.Arrived })
        assertEquals(StayReason.NotMoved, engine.lastRejectReason)
    }

    @Test
    fun `走一段再停下才报到达`() {
        val engine = StayDepartureEngine(cfg)
        val events = walkThenStop(engine, stopMinutes = 10)
        val arrived = events.filterIsInstance<StayEvent.Arrived>()
        assertEquals("应该只有一次到达", 1, arrived.size)
        // 到达时间回溯到「进入半径」的那一刻，而不是确认时刻
        assertTrue(arrived[0].at <= t0 + 6 * 60_000L)
    }

    @Test
    fun `一直在走不报到达`() {
        val engine = StayDepartureEngine(cfg)
        val events = mutableListOf<StayEvent>()
        // 站在同一格但一直在迈步，步数每点 20
        for (m in 0..30) {
            events += engine.onPoint(baseLat, baseLon, 10f, 0.2f, t0 + m * 30_000L, stepsDelta = 20)
        }
        assertTrue("一直在动就不该报到达", events.none { it is StayEvent.Arrived })
        assertEquals(StayReason.StillMoving, engine.lastRejectReason)
    }

    @Test
    fun `停下后不满 idel 也不报`() {
        val engine = StayDepartureEngine(cfg)
        val events = mutableListOf<StayEvent>()
        // 走过来：最后一个运动点在 t0+240s，之后只停 1 分钟
        for (i in 0 until 8) {
            events += engine.onPoint(lat(baseLat, 400.0 - i * 40), baseLon, 10f, 1.4f, t0 + i * 30_000L, 40)
        }
        for (m in 0..2) {
            events += engine.onPoint(baseLat, baseLon, 10f, 0f, t0 + 240_000L + m * 30_000L, 0)
        }
        assertTrue(events.none { it is StayEvent.Arrived })
    }

    @Test
    fun `离开要在半径外连续待够宽限期`() {
        val engine = StayDepartureEngine(cfg)
        walkThenStop(engine, stopMinutes = 6)
        assertTrue(engine.insideStay())

        // 150m：落在迟滞区（120~200），不算离开
        var events = engine.onPoint(lat(baseLat, 150.0), baseLon, 10f, 1f, t0 + 20 * 60_000L, 20)
        assertTrue("迟滞区内不该报离开", events.isEmpty())

        // 400m：宽限期开始
        events = engine.onPoint(lat(baseLat, 400.0), baseLon, 10f, 2f, t0 + 21 * 60_000L, 30)
        assertTrue("宽限期内不该报离开", events.isEmpty())

        // 继续在外面待满 90 秒
        events = engine.onPoint(lat(baseLat, 420.0), baseLon, 10f, 2f, t0 + 21 * 60_000L + 100_000L, 30)
        val departed = events.filterIsInstance<StayEvent.Departed>()
        assertEquals(1, departed.size)
        assertEquals(t0 + 21 * 60_000L, departed[0].at)
        assertTrue(departed[0].durationMs > 15 * 60_000L)
    }

    @Test
    fun `飘点出去又回来不报离开`() {
        val engine = StayDepartureEngine(cfg)
        walkThenStop(engine, stopMinutes = 6)

        engine.onPoint(lat(baseLat, 400.0), baseLon, 10f, 2f, t0 + 20 * 60_000L, 30)
        val back = engine.onPoint(baseLat, baseLon, 10f, 0f, t0 + 20 * 60_000L + 40_000L, 0)
        assertTrue("宽限期内回来必须取消候选", back.isEmpty())

        val later = engine.onPoint(lat(baseLat, 400.0), baseLon, 10f, 2f, t0 + 22 * 60_000L, 30)
        assertTrue("重新起候选，不能立刻落锤", later.isEmpty())
    }

    @Test
    fun `精度差的点不采信`() {
        val engine = StayDepartureEngine(cfg)
        val events = engine.onPoint(baseLat, baseLon, 300f, 0f, t0, 0)
        assertTrue(events.isEmpty())
        assertFalse(engine.insideStay())
    }

    @Test
    fun `断档不凭空产出离开`() {
        val engine = StayDepartureEngine(cfg)
        walkThenStop(engine, stopMinutes = 6)
        // 隔 2 小时才来一个点（超过 maxGapMs），人在外面也一样：不能直接确认离开
        val events = engine.onPoint(lat(baseLat, 500.0), baseLon, 10f, 2f, t0 + 130 * 60_000L, 30)
        assertTrue("断档后第一条点不能直接落锤", events.none { it is StayEvent.Departed })
    }

    @Test
    fun `报过一次之后不重新走动不会再报`() {
        val engine = StayDepartureEngine(cfg)
        val first = walkThenStop(engine, stopMinutes = 8)
        assertEquals(1, first.filterIsInstance<StayEvent.Arrived>().size)

        // 继续原地待 20 分钟（步数 0）：不能出第二次到达
        val more = mutableListOf<StayEvent>()
        for (m in 0..40) {
            more += engine.onPoint(baseLat, baseLon, 10f, 0f, t0 + 40 * 60_000L + m * 30_000L, 0)
        }
        assertTrue(more.none { it is StayEvent.Arrived })
    }

    @Test
    fun `配置非法时被收敛`() {
        val bad = StayConfig(
            stayRadiusM = 300.0,
            leaveRadiusM = 50.0,
            graceMs = -5_000L,
            idleMs = -1L,
            minMoveSteps = 0,
        ).sanitized()
        assertTrue(bad.leaveRadiusM > bad.stayRadiusM)
        assertTrue(bad.graceMs >= 0L)
        assertTrue(bad.idleMs >= 60_000L)
        assertTrue(bad.minMoveSteps >= 10)
    }
}
