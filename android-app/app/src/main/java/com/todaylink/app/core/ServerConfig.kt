package com.todaylink.app.core

import com.todaylink.app.BuildConfig

/**
 * 服务器地址（1.5.0 起**不再内置任何默认值**）。
 *
 * 安装包里没有业务服务器地址，也没有分发站地址 —— 第一次启动必须先填地址、
 * 测试连接通过，才进登录页。地址只存在本机 DataStore，不上传、不进日志。
 *
 * [updateBase] 是服务端在 /api/health 里下发的安装包分发地址，
 * 登录/探活后才有值；没值就不做更新检查（而不是连一个写死的域名）。
 */
object ServerConfig {

    val BASE_URL: String = BuildConfig.SERVER_URL.trim().trimEnd('/')

    /** 服务端下发的安装包分发基地址（如 https://xxx/dl/android），空 = 不支持更新检查 */
    @Volatile
    var updateBase: String = ""

    /** 对外展示的「连接状态」文案，绝不显示真实地址 */
    val maskedLabel: String
        get() = if (BASE_URL.startsWith("https://", ignoreCase = true)) "已连接 · HTTPS 加密" else "已连接"
}
