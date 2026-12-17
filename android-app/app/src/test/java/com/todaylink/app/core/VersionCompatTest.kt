package com.todaylink.app.core

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 版本一致性判定的回归用例。
 *
 * 背景：客户端 1.5.1 起版本名改成五段式 `v1.5.1.20261123`，
 * 判定代码没剥 `v` 前缀、且先解析版本再看协议号，导致服务端 proto=1 也报「协议不兼容」。
 */
class VersionCompatTest {

    @Test
    fun `协议号优先：五段式版本名不再误报不兼容`() {
        val status = VersionCompat.evaluate("1.5.1", "v1.5.1.20261123", 1)
        assertEquals(VersionCompat.Status.PatchDrift("1.5.1", "v1.5.1.20261123"), status)
    }

    @Test
    fun `协议号不一致才报不兼容`() {
        val status = VersionCompat.evaluate("1.6.0", "v1.5.2.20261123", 2)
        assertEquals(VersionCompat.Status.Incompatible("1.6.0", "v1.5.2.20261123"), status)
    }

    @Test
    fun `协议一致且版本字符串相同时判完全一致`() {
        val status = VersionCompat.evaluate("v1.5.2.20261123", "v1.5.2.20261123", 1)
        assertEquals(VersionCompat.Status.Same, status)
    }

    @Test
    fun `老服务端没有协议号时按主次版本比较并剥掉 v 前缀`() {
        val status = VersionCompat.evaluate("1.5.1", "v1.5.1.20261123", 0)
        assertEquals(VersionCompat.Status.PatchDrift("1.5.1", "v1.5.1.20261123"), status)
    }

    @Test
    fun `老服务端主次版本不同判不兼容`() {
        val status = VersionCompat.evaluate("1.4.9", "v1.5.1.20261123", 0)
        assertEquals(VersionCompat.Status.Incompatible("1.4.9", "v1.5.1.20261123"), status)
    }

    @Test
    fun `老服务端解析不出版本时不给绿灯`() {
        val status = VersionCompat.evaluate("1.5.1", "nightly", 0)
        assertEquals(VersionCompat.Status.Incompatible("1.5.1", "nightly"), status)
    }

    @Test
    fun `协议号已确认时解析不出版本也不算不兼容`() {
        val status = VersionCompat.evaluate("1.5.1", "nightly", 1)
        assertEquals(VersionCompat.Status.PatchDrift("1.5.1", "nightly"), status)
    }

    @Test
    fun `两端完全相同且没有协议号时判一致`() {
        val status = VersionCompat.evaluate("1.5.1", "1.5.1", 0)
        assertEquals(VersionCompat.Status.Same, status)
    }
}
