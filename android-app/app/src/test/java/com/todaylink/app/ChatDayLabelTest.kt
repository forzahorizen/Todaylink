package com.todaylink.app

import com.todaylink.app.core.TimeUtils
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZonedDateTime

/**
 * 聊天日期分隔条的文案规则：
 * 今天 → 「今天」；昨天 → 「昨天」；同年 → 「M月D日」；往年 → 「YYYY年M月D日」。
 *
 * 用 Asia/Shanghai 的正午构造时间点，避开跨时区/跨零点的边界误差。
 */
class ChatDayLabelTest {

    private fun at(y: Int, m: Int, d: Int, hour: Int = 12): Long =
        ZonedDateTime.of(y, m, d, hour, 0, 0, 0, TimeUtils.ZONE).toInstant().toEpochMilli()

    private val now = at(2026, 11, 9)

    @Test
    fun `今天显示今天`() {
        assertEquals("今天", TimeUtils.chatDayLabel(at(2026, 11, 9, 8), now))
        assertEquals("今天", TimeUtils.chatDayLabel(at(2026, 11, 9, 23), now))
    }

    @Test
    fun `昨天显示昨天`() {
        assertEquals("昨天", TimeUtils.chatDayLabel(at(2026, 11, 8, 23), now))
        assertEquals("昨天", TimeUtils.chatDayLabel(at(2026, 11, 8, 0), now))
    }

    @Test
    fun `同年只显示月日`() {
        assertEquals("11月7日", TimeUtils.chatDayLabel(at(2026, 11, 7), now))
        assertEquals("1月1日", TimeUtils.chatDayLabel(at(2026, 1, 1), now))
        assertEquals("12月31日", TimeUtils.chatDayLabel(at(2026, 12, 31), now))
    }

    @Test
    fun `往年显示年份`() {
        assertEquals("2025年11月9日", TimeUtils.chatDayLabel(at(2025, 11, 9), now))
        assertEquals("2024年2月29日", TimeUtils.chatDayLabel(at(2024, 2, 29), now))
    }

    @Test
    fun `分组 key 用绝对日期`() {
        assertEquals("2026-11-09", TimeUtils.chatDayKey(at(2026, 11, 9, 1)))
        assertEquals("2026-11-09", TimeUtils.chatDayKey(at(2026, 11, 9, 23)))
        assertEquals("2026-11-08", TimeUtils.chatDayKey(at(2026, 11, 8, 23)))
    }
}
