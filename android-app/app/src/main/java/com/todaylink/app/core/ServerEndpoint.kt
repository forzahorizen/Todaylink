package com.todaylink.app.core

import java.net.URI

/**
 * 服务器地址的规范化与校验。
 *
 * 为什么需要这一层：
 * 1.0.6 之后地址被写死进 APK（BuildConfig.SERVER_URL），登录页不再让用户填。
 * 但地址一旦写死，换服务器 / 自建 / 局域网联调都必须重新打包，测试和交付都卡在这里。
 * 现在改成「登录页可填 + 持久化 + 可测试」，那么用户输入就必须先被收敛成唯一合法形式——
 * 手填地址最容易出的三类事故：漏协议（被当成相对路径）、端口写错、多打/少打协议。
 *
 * 规则（与 ApiClient 的安全策略保持一致）：
 * - 支持 http:// 与 https://；不带协议时默认 https://（与旧版及公网 HTTPS 服务器一致；
 *   自建 HTTP 服务端请显式写 http://）
 * - 允许带端口（http 省略 80、https 省略 443），允许带子路径（反向代理到 /todaylink 的场景），不允许 query/fragment
 * - 去掉尾部斜杠，避免拼出 //api/health
 * - 公网长期使用仍建议 HTTPS
 */
object ServerEndpoint {

    /** 规范化结果：成功给出可直接拼路径的 base，失败给出能直接展示给用户的中文原因 */
    sealed interface Result {
        data class Ok(val url: String) : Result
        data class Error(val message: String) : Result
    }

    private val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")

    /**
     * 把任意输入收敛成 `http://` 或 `https://` 开头的 `scheme://host[:port][/path]`。
     * 注意：这里不做 DNS 解析、不发请求——可达性交给「测试连接」，职责分开。
     */
    fun normalize(input: String): Result {
        val raw = input.trim()
        if (raw.isEmpty()) return Result.Error("请填写服务器地址")

        val lower = raw.lowercase()
        val hasHttp = lower.startsWith("http://")
        val hasHttps = lower.startsWith("https://")
        if (!hasHttp && !hasHttps && SCHEME.containsMatchIn(raw)) {
            return Result.Error("只支持 http:// 或 https:// 地址")
        }
        // 不带协议：默认 https://（与旧版行为一致）；要用 HTTP 请显式写 http://
        val withScheme = if (hasHttp || hasHttps) raw else "https://$raw"

        val uri = try {
            URI(withScheme)
        } catch (_: Exception) {
            return Result.Error("地址格式不正确，例：https://example.com 或 http://192.168.1.10:8787")
        }

        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return Result.Error("只支持 http:// 或 https:// 地址")
        }
        if (uri.userInfo != null) return Result.Error("地址里不要带账号密码")
        if (uri.query != null || uri.fragment != null) return Result.Error("地址里不要带 ? 或 # 参数")

        val host = uri.host?.trim().orEmpty()
        if (host.isEmpty()) return Result.Error("地址里没有主机名，例：https://example.com")
        if (host.any { it.isWhitespace() }) return Result.Error("地址不能包含空格")

        val port = uri.port
        if (port != -1 && port !in 1..65535) return Result.Error("端口超出范围（1–65535）")

        val defaultPort = if (scheme == "https") 443 else 80
        // IPv6 的 host 在 URI 里带方括号，拼回去时不能重复加
        val authority = buildString {
            append(host)
            if (port != -1 && port != defaultPort) append(':').append(port)
        }
        val path = uri.path.orEmpty().trimEnd('/')

        return Result.Ok("$scheme://$authority$path")
    }

    /** 只用于展示的「已加密 / 未加密」判断，绝不把完整地址塞进设置页 */
    fun secureLabel(url: String): String =
        if (url.trim().startsWith("https://", ignoreCase = true)) "已连接 · HTTPS 加密" else "已连接 · HTTP 明文"

    /** 设置页展示用：只留主机名，隐藏端口与路径细节 */
    fun hostLabel(url: String): String {
        val host = runCatching { URI(url.trim()).host }.getOrNull().orEmpty()
        return host.ifBlank { url.trim() }
    }
}
