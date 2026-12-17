package com.todaylink.app.track

import java.security.MessageDigest

/**
 * 上传前本地脱敏。
 *
 * 原则：**只上传功能必需的最小集合**，凡是可以推断出「这是谁的哪台手机」的字段一律替换成稳定别名。
 *
 * - 设备名：不上传机型（"HUAWEI NOP-AN00" 一看就知道是谁的机器），换成按随机 UUID 派生的 "设备 A1B2"
 * - 应用：只保留包名和时长（报告要按应用统计），应用显示名只取包名最后一段，不带厂商后缀里的账号信息
 * - 网络类型：只输出 wifi / cellular / none / ethernet，不带运营商名、SSID、基站信息
 * - 位置/电量/流量/存储：功能本身需要，保留原值
 *
 * 设备 UUID 是安装时随机生成的，不绑定任何硬件标识，因此可以安全地作为聚合主键。
 */
object Sanitizer {

    /** 机型 → 稳定别名，同一台设备永远同一个名字，但看不出真实型号 */
    fun deviceName(deviceId: String, rawName: String): String {
        val seed = deviceId.ifBlank { rawName }
        val hash = MessageDigest.getInstance("MD5")
            .digest(seed.toByteArray())
            .take(2)
            .joinToString("") { "%02X".format(it) }
        return "设备 $hash"
    }

    /** 应用显示名：去掉可能带账号/厂商的中文名，只留包名末段 */
    fun appLabel(packageName: String): String {
        val tail = packageName.substringAfterLast('.').ifBlank { packageName }
        return tail.take(24)
    }

    /**
     * 网络类型：只输出 core/GeoUtils.networkLabel 认得的规范值
     * （wifi / cellular / none / ethernet），不带 SSID 与运营商。
     *
     * 入参是 DeviceStatusCollector 采到的中文原始值（WiFi / 移动网络 / 离线 /
     * 以太网 / 未知…）。原来的 else 把「离线 / 以太网 / 未知」一律归成 cellular，
     * 等于凭空报「对方在用移动数据」，还和 GeoUtils 的展示口径对不上。
     * 这里逐类映射，未知 / 离线落到 none，以太网落到 ethernet。
     */
    fun networkLabel(raw: String): String = when {
        raw.isBlank() -> "none"
        raw.contains("wifi", true) -> "wifi"
        raw.contains("5G", true) || raw.contains("4G", true) || raw.contains("3G", true) ||
            raw.contains("cellular", true) || raw.contains("移动", true) ||
            raw.contains("蜂窝", true) -> "cellular"
        raw.contains("以太网", true) || raw.contains("ethernet", true) -> "ethernet"
        raw.contains("离线", true) || raw.contains("无网络", true) ||
            raw.contains("none", true) || raw.contains("未知", true) ||
            raw.contains("其他", true) -> "none"
        // 兜底保守：认不出来的宁可标无网络，也不要误报成有蜂窝流量
        else -> "none"
    }
}
