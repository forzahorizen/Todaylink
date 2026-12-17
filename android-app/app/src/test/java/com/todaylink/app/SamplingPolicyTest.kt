package com.todaylink.app

import com.todaylink.app.track.SamplingInput
import com.todaylink.app.track.SamplingPolicy
import com.todaylink.app.track.SamplingTier
import com.todaylink.app.track.TrackSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自适应采样策略的单元测试。
 *
 * 核心顺序：静止判定优先级最高 → 高速 → 城区 → 默认档间隔。
 * 迟滞：升档（间隔变小）持续 30 秒生效；降档（间隔变大）持续 60 秒生效。
 */
class SamplingPolicyTest {

    private fun input(
        tier: SamplingTier,
        speedMps: Double = 0.0,
        stillMs: Long = 0L,
        urban: Boolean = false,
        nowMs: Long = 0L,
    ) = SamplingInput(tier, speedMps, stillMs, urban, nowMs)

    /* ---------- 省电档：只在静止时降频，永不提速 ---------- */

    @Test fun `省电档 静止3分钟降到600秒`() {
        val d = SamplingPolicy.targetOf(input(SamplingTier.SAVER, stillMs = 3 * 60_000L))
        assertEquals(600_000L, d.intervalMs)
    }

    @Test fun `省电档 高速也不提速`() {
        val d = SamplingPolicy.targetOf(input(SamplingTier.SAVER, speedMps = 30.0))
        assertEquals(SamplingPolicy.SAVER_INTERVAL_MS, d.intervalMs)
    }

    @Test fun `省电档 静止未满3分钟保持120秒`() {
        val d = SamplingPolicy.targetOf(input(SamplingTier.SAVER, stillMs = 2 * 60_000L))
        assertEquals(SamplingPolicy.SAVER_INTERVAL_MS, d.intervalMs)
    }

    /* ---------- 平衡档：静止 / 高速 / 城区 / 默认 四条分支 ---------- */

    @Test fun `平衡档 静止3分钟降到600秒`() {
        val d = SamplingPolicy.targetOf(input(SamplingTier.BALANCED, stillMs = 3 * 60_000L))
        assertEquals(600_000L, d.intervalMs)
    }

    @Test fun `平衡档 高速25以上提到20秒`() {
        val d = SamplingPolicy.targetOf(input(SamplingTier.BALANCED, speedMps = 26.0))
        assertEquals(SamplingPolicy.HIGH_SPEED_INTERVAL_MS, d.intervalMs)
    }

    @Test fun `平衡档 高速临界值不触发`() {
        val d = SamplingPolicy.targetOf(input(SamplingTier.BALANCED, speedMps = 24.9))
        assertEquals(SamplingPolicy.BALANCED_INTERVAL_MS, d.intervalMs)
    }

    @Test fun `平衡档 城区慢速提到10秒`() {
        val d = SamplingPolicy.targetOf(input(SamplingTier.BALANCED, speedMps = 2.0, urban = true))
        assertEquals(SamplingPolicy.URBAN_INTERVAL_MS, d.intervalMs)
    }

    @Test fun `平衡档 同样速度但非城区不提速`() {
        val d = SamplingPolicy.targetOf(input(SamplingTier.BALANCED, speedMps = 2.0, urban = false))
        assertEquals(SamplingPolicy.BALANCED_INTERVAL_MS, d.intervalMs)
    }

    @Test fun `平衡档 默认30秒`() {
        val d = SamplingPolicy.targetOf(input(SamplingTier.BALANCED, speedMps = 10.0))
        assertEquals(SamplingPolicy.BALANCED_INTERVAL_MS, d.intervalMs)
    }

    /* ---------- 高精度档：提速不降频 ---------- */

    @Test fun `高精度档 移动提到10秒`() {
        val d = SamplingPolicy.targetOf(input(SamplingTier.HIGH, speedMps = 3.0))
        assertEquals(SamplingPolicy.URBAN_INTERVAL_MS, d.intervalMs)
    }

    @Test fun `高精度档 静止也不降频`() {
        val d = SamplingPolicy.targetOf(input(SamplingTier.HIGH, stillMs = 10 * 60_000L))
        assertEquals(SamplingPolicy.HIGH_INTERVAL_MS, d.intervalMs)
    }

    /* ---------- 迟滞：升档 30 秒、降档 60 秒 ---------- */

    @Test fun `升档需要持续30秒才生效`() {
        val p = SamplingPolicy()
        // 第 0 秒首次评估：applied = 30s（普通移动）
        p.evaluate(input(SamplingTier.BALANCED, speedMps = 5.0, nowMs = 0L))
        // 第 2 秒高速出现：目标 20s < 30s，升档候选，等 30 秒
        var d = p.evaluate(input(SamplingTier.BALANCED, speedMps = 30.0, nowMs = 2_000L))
        assertTrue(d.holding)
        assertEquals(SamplingPolicy.BALANCED_INTERVAL_MS, d.intervalMs)
        // 第 30 秒：从候选起算 28 秒 < 30，保持旧值
        d = p.evaluate(input(SamplingTier.BALANCED, speedMps = 30.0, nowMs = 30_000L))
        assertTrue(d.holding)
        assertEquals(SamplingPolicy.BALANCED_INTERVAL_MS, d.intervalMs)
        // 第 32 秒：候选起算满 30 秒，切到 20s
        d = p.evaluate(input(SamplingTier.BALANCED, speedMps = 30.0, nowMs = 32_000L))
        assertFalse(d.holding)
        assertEquals(SamplingPolicy.HIGH_SPEED_INTERVAL_MS, d.intervalMs)
    }

    @Test fun `升档条件中断则重新计时`() {
        val p = SamplingPolicy()
        p.evaluate(input(SamplingTier.BALANCED, speedMps = 5.0, nowMs = 0L))
        // 第 20 秒高速候选出现
        p.evaluate(input(SamplingTier.BALANCED, speedMps = 30.0, nowMs = 20_000L))
        // 第 40 秒条件中断（回到普通移动 = 当前生效值），等待期清零
        p.evaluate(input(SamplingTier.BALANCED, speedMps = 5.0, nowMs = 40_000L))
        // 第 55 秒高速重新出现，要从头等 30 秒
        val d = p.evaluate(input(SamplingTier.BALANCED, speedMps = 30.0, nowMs = 55_000L))
        assertTrue(d.holding)
        assertEquals(SamplingPolicy.BALANCED_INTERVAL_MS, d.intervalMs)
    }

    @Test fun `降档要持续60秒才生效`() {
        val p = SamplingPolicy()
        // 第 0 秒直接以高速 20s 起步
        p.evaluate(input(SamplingTier.BALANCED, speedMps = 30.0, nowMs = 0L))
        // 速度掉下来（目标回到 30s，是降档）：要等 60 秒
        val d1 = p.evaluate(input(SamplingTier.BALANCED, speedMps = 5.0, nowMs = 10_000L))
        assertTrue(d1.holding)
        assertEquals(SamplingPolicy.HIGH_SPEED_INTERVAL_MS, d1.intervalMs)
        // 候选起算满 60 秒才切
        val d2 = p.evaluate(input(SamplingTier.BALANCED, speedMps = 5.0, nowMs = 70_000L))
        assertFalse(d2.holding)
        assertEquals(SamplingPolicy.BALANCED_INTERVAL_MS, d2.intervalMs)
    }

    /* ---------- 静止判定优先级：车停着不按高速刷 ---------- */

    @Test fun `静止判定优先于高速`() {
        val d = SamplingPolicy.targetOf(
            input(SamplingTier.BALANCED, speedMps = 30.0, stillMs = 3 * 60_000L),
        )
        assertEquals(600_000L, d.intervalMs)
    }

    /* ---------- 城区兜底判定（无高德时的轨迹特征） ---------- */

    @Test fun `轨迹兜底 走走停停频繁转弯判为城区`() {
        // 平均速度低 + 多次大转向
        val tracks = listOf(
            TrackSample(0L, 0.0, 0.0, 0.0),
            TrackSample(60_000L, 0.0005, 0.0, 90.0),
            TrackSample(120_000L, 0.0010, 0.0005, 180.0),
            TrackSample(180_000L, 0.0005, 0.0010, 90.0),
            TrackSample(240_000L, 0.0, 0.0005, 180.0),
            TrackSample(300_000L, 0.0005, 0.0, 90.0),
        )
        assertEquals(true, SamplingPolicy.urbanByTracks(tracks, nowMs = 300_000L))
    }

    @Test fun `轨迹兜底 高速直行不判为城区`() {
        // 5 分钟走 3km（10 m/s），航向几乎不变 —— 转向次数不足
        val tracks = listOf(
            TrackSample(0L, 0.0, 0.0, 90.0),
            TrackSample(60_000L, 0.0, 0.0027, 90.5),
            TrackSample(120_000L, 0.0, 0.0054, 90.0),
            TrackSample(180_000L, 0.0, 0.0081, 90.5),
            TrackSample(240_000L, 0.0, 0.0108, 90.0),
            TrackSample(300_000L, 0.0, 0.0135, 90.5),
        )
        assertEquals(false, SamplingPolicy.urbanByTracks(tracks, nowMs = 300_000L))
    }

    @Test fun `轨迹兜底 样本太少无法判断`() {
        val tracks = listOf(
            TrackSample(0L, 0.0, 0.0, 0.0),
            TrackSample(60_000L, 0.0005, 0.0, 90.0),
        )
        assertEquals(null, SamplingPolicy.urbanByTracks(tracks, nowMs = 60_000L))
    }
}
