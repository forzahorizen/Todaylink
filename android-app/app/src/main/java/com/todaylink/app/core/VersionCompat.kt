package com.todaylink.app.core

/**
 * 服务端 / 客户端版本一致性判定。
 *
 * 为什么不再用「版本号字符串是否相等」：
 * 客户端和小版本号的迭代节奏不一样（客户端已经 1.0.9，服务端可能还停在 1.0.6），
 * 但两边只要 REST/WS 报文形状没变，功能就是兼容的。
 * 拿完整版本号硬比会把「服务端落后两个补丁」报成红色的「不一致」，
 * 用户看到只会以为出问题了，实际上什么都没坏。
 *
 * 判定顺序：
 * 1. 服务端给了协议号（1.0.9+）→ **先**比协议号，这是真正的契约；
 *    版本号只用来区分「完全一致」和「补丁漂移」，不再参与兼容判断；
 * 2. 没给协议号（老服务端）→ 退化成比「主.次」版本，补丁号不同不算不一致。
 *
 * 之前把版本号解析放在协议号前面，且 [majorMinor] 不认五段式的 `v` 前缀，
 * 导致客户端升级到 `v1.5.1.20261123` 后，明明服务端 proto=1 也报「协议不兼容」。
 */
object VersionCompat {

    /** 当前客户端支持的协议版本；改报文形状时才 +1 */
    const val PROTO = 1

    sealed interface Status {
        /** 完全一致 */
        data object Same : Status

        /** 协议一致，但补丁号不同——功能可用，只是服务端还没跟上 */
        data class PatchDrift(val server: String, val client: String) : Status

        /** 协议/主次版本不兼容，可能出现字段缺失或请求被拒 */
        data class Incompatible(val server: String, val client: String) : Status
    }

    fun evaluate(serverVersion: String, clientVersion: String, serverProto: Int): Status {
        val server = serverVersion.trim()
        val client = clientVersion.trim()

        // 协议号是唯一权威：老服务端返回 0 表示「没这个字段」，不能当成协议 0
        if (serverProto > 0) {
            if (serverProto != PROTO) return Status.Incompatible(server, client)
            return if (server.isNotEmpty() && server == client) {
                Status.Same
            } else {
                Status.PatchDrift(server, client)
            }
        }

        // 老服务端：只能比主次版本号；空串 / 解析不出都按不兼容，宁可提示也不把未知当一致
        if (server.isBlank() || client.isBlank()) return Status.Incompatible(server, client)
        if (server == client) return Status.Same
        val sm = majorMinor(server) ?: return Status.Incompatible(server, client)
        val cm = majorMinor(client) ?: return Status.Incompatible(server, client)
        return if (sm.first == cm.first && sm.second == cm.second) {
            Status.PatchDrift(server, client)
        } else {
            Status.Incompatible(server, client)
        }
    }

    /**
     * "v1.5.1.20261123" / "1.0.9-beta" → (1,5) / (1,0)。
     *
     * 五段式版本名带字母前缀（默认 v），这里必须剥掉：否则首段 toIntOrNull() 为 null，
     * 客户端永远被判「协议不兼容」。连主版本号都解析不出来时返回 null。
     */
    private fun majorMinor(v: String): Pair<Int, Int>? {
        val core = v.trim()
            .substringBefore('-')
            .substringBefore('+')
            .removePrefix("v")
            .removePrefix("V")
        val parts = core.split('.')
        val major = parts.getOrNull(0)?.toIntOrNull() ?: return null
        val minor = parts.getOrNull(1)?.toIntOrNull() ?: 0
        return major to minor
    }
}
