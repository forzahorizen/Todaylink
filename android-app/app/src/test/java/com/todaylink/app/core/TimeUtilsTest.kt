package com.todaylink.app.core

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 时长文案：时间轴用「分」，不再用 "m" —— 同一行里还有「步行 106 m」，会读混。
 */
class TimeUtilsTest {

    @Test
    fun `compactMinutes 用中文单位`() {
        assertEquals("<1分", TimeUtils.compactMinutes(0))
        assertEquals("8分", TimeUtils.compactMinutes(8))
        assertEquals("59分", TimeUtils.compactMinutes(59))
        assertEquals("1小时", TimeUtils.compactMinutes(60))
        assertEquals("1小时5分", TimeUtils.compactMinutes(65))
        assertEquals("2小时", TimeUtils.compactMinutes(120))
    }

    @Test
    fun `durationCn 把毫秒换成中文时长`() {
        assertEquals("<1分", TimeUtils.durationCn(0))
        assertEquals("8分", TimeUtils.durationCn(8 * 60_000))
        assertEquals("1小时5分", TimeUtils.durationCn(65 * 60_000))
    }

    @Test
    fun `报告页的 compactDuration 保持原样`() {
        assertEquals("8m", TimeUtils.compactDuration(8 * 60_000))
        assertEquals("1h05m", TimeUtils.compactDuration(65 * 60_000))
    }
}
