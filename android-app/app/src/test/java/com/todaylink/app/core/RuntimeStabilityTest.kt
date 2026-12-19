package com.todaylink.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class RuntimeStabilityTest {

    @Test
    fun redLinesUseInclusiveBoundaries() {
        assertEquals(RuntimeStabilityStatus.Green, RuntimeStabilityRules.judge(3600, 0, 0, 0))
        assertEquals(RuntimeStabilityStatus.Amber, RuntimeStabilityRules.judge(3600, 0, 29, 0))
        assertEquals(RuntimeStabilityStatus.Red, RuntimeStabilityRules.judge(3600, 0, 30, 0))
        assertEquals(RuntimeStabilityStatus.Red, RuntimeStabilityRules.judge(3600, 1, 0, 0))
        assertEquals(RuntimeStabilityStatus.Amber, RuntimeStabilityRules.judge(3600, 0, 0, 29 * 60 + 59))
        assertEquals(RuntimeStabilityStatus.Red, RuntimeStabilityRules.judge(3600, 0, 0, 30 * 60))
    }

    @Test
    fun currentHourUsesObservedDurationAsDenominator() {
        // 已观测 37 分钟：18:29 琥珀，18:30 达到 50% 触发红线
        assertEquals(RuntimeStabilityStatus.Amber, RuntimeStabilityRules.judge(37 * 60, 0, 0, 18 * 60 + 29))
        assertEquals(RuntimeStabilityStatus.Red, RuntimeStabilityRules.judge(37 * 60, 0, 0, 18 * 60 + 30))
        // 已观测为空时不能被 0 除；无观测不能凭未响应判红
        assertEquals(RuntimeStabilityStatus.Green, RuntimeStabilityRules.judge(0, 0, 0, 0))
    }

    @Test
    fun stableRateOnlyCountsCompletedHours() {
        assertEquals(92.9, RuntimeStabilityRules.stableRate(13, 14)!!, 0.0001)
        assertEquals(100.0, RuntimeStabilityRules.stableRate(14, 14)!!, 0.0001)
        assertNull(RuntimeStabilityRules.stableRate(0, 0))
    }

    @Test
    fun heartbeatGapBeyondGraceCountsAsUnresponsive() {
        assertEquals(0L, RuntimeStabilityRules.unresponsiveMs(0))
        assertEquals(0L, RuntimeStabilityRules.unresponsiveMs(3 * 60_000L))
        assertEquals(0L, RuntimeStabilityRules.unresponsiveMs(RuntimeStabilityRules.HEARTBEAT_GRACE_MS))
        assertEquals(4 * 60_000L, RuntimeStabilityRules.unresponsiveMs(10 * 60_000L))
        assertEquals(18 * 60_000L + 30_000L, RuntimeStabilityRules.unresponsiveMs(24 * 60_000L + 30_000L))
    }

    @Test
    fun intervalIsSplitAtLocalHourAndUnresponsiveTailIsAttributedToRightBuckets() {
        val zone = ZoneId.of("Asia/Shanghai")
        val start = ZonedDateTime.of(2026, 12, 19, 14, 50, 0, 0, zone).toInstant().toEpochMilli()
        val duration = 20 * 60_000L // 14:50 → 15:10
        val unresponsive = 14 * 60_000L // 旧信号后超过宽限期 14 分钟未响应
        val parts = splitStabilityInterval(start, duration, unresponsive, zone)
        assertEquals(2, parts.size)
        assertEquals("2026-12-19", parts[0].date)
        assertEquals(14, parts[0].hour)
        assertEquals(10 * 60_000L, parts[0].observedMs)
        assertEquals(4 * 60_000L, parts[0].unresponsiveMs)
        assertEquals(15, parts[1].hour)
        assertEquals(10 * 60_000L, parts[1].observedMs)
        assertEquals(10 * 60_000L, parts[1].unresponsiveMs)
        assertEquals(duration, parts.sumOf { it.observedMs })
        assertEquals(unresponsive, parts.sumOf { it.unresponsiveMs })
        assertTrue(parts.all { it.unresponsiveMs <= it.observedMs })
    }

    @Test
    fun normalShortIntervalStaysGreen() {
        val zone = ZoneId.of("Asia/Shanghai")
        val start = ZonedDateTime.of(2026, 12, 19, 9, 0, 0, 0, zone).toInstant().toEpochMilli()
        val gap = 3 * 60_000L
        val unres = RuntimeStabilityRules.unresponsiveMs(gap)
        val parts = splitStabilityInterval(start, gap, unres, zone)
        assertEquals(1, parts.size)
        assertEquals(gap, parts[0].observedMs)
        assertEquals(0L, parts[0].unresponsiveMs)
        val status = RuntimeStabilityRules.judge(
            observedSec = (parts[0].observedMs / 1000).toInt(),
            disconnectCount = 0,
            uploadFailed = 0,
            unresponsiveSec = (parts[0].unresponsiveMs / 1000).toInt(),
        )
        assertEquals(RuntimeStabilityStatus.Green, status)
    }
}
