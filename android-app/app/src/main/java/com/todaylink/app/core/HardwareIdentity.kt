package com.todaylink.app.core

import android.content.Context
import android.provider.Settings
import java.security.MessageDigest

/**
 * 设备身份（OpenUDID 在 Android 上的等价物）。
 *
 * 为什么要这个：
 * 之前 deviceId 是安装时随机生成的 UUID，存在 DataStore 里。只要用户清一次数据、
 * 重装一次，或者系统「清理」把存储清了，这台手机就会拿到一个新的 deviceId，
 * 服务端于是把它当成「另一台新手机」—— 连主设备重登录都会被要求向别人申请审批，
 * 甚至让共享设备弹出「同意登录」的窗口。
 *
 * 主设备是谁必须由硬件决定，不能由安装实例决定：
 * - `Settings.Secure.ANDROID_ID` 在 Android 8+ 由系统按「设备 + 应用签名 + 用户」派生，
 *   卸载重装、清数据都不变，是 Android 官方推荐的非重置标识；
 * - 再做一次 SHA-256 取前 15 字节，输出 31 位十六进制，不明文上传系统原值，
 *   也不依赖任何需要额外权限的标识（IMEI / 序列号在 Android 10+ 都拿不到）。
 *
 * 拿到 ANDROID_ID 就返回稳定 ID；极端情况下（定制 ROM 返回空 / 老设备返回已知的假值）
 * 返回 null，调用方保持原来的「安装实例随机 ID」行为 —— 宁可退化成旧逻辑，
 * 也不能用型号拼一个会撞车的假唯一 ID。
 */
internal object HardwareIdentity {

    /** 前缀便于服务端/日志一眼认出这是硬件稳定 ID，而不是老的随机 UUID */
    private const val PREFIX = "u"

    /** 已知的 Android 2.2 时代假 ANDROID_ID，出现它就等于没拿到 */
    private const val BOGUS_ANDROID_ID = "9774d56d682e549c"

    fun stableId(context: Context): String? {
        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull()?.trim().orEmpty()

        if (androidId.length < 8 || androidId.equals(BOGUS_ANDROID_ID, ignoreCase = true)) {
            return null
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("todaylink.device|$androidId".toByteArray(Charsets.UTF_8))
        return PREFIX + digest.take(15).joinToString("") { "%02x".format(it) }
    }
}
