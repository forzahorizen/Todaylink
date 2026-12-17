package com.todaylink.app.core

import android.content.Context
import com.todaylink.app.data.AppDatabase
import com.todaylink.app.data.ChatMessageEntity
import com.todaylink.app.net.ChatMessageDto

/**
 * 本地聊天存档的**唯一入口**。
 *
 * 1.0.16 之前聊天页每次进入都先 `GET /api/messages`，网络回来之后才从 Room 读一次并上屏，
 * 弱网/超时就是一屏空白。现在 Room 是唯一事实来源：UI 订阅它的 Flow，所有写入
 * （实时消息、心跳补拉、手动发送、服务端同步）都只写库，界面自动跟随，云端只做后台增量。
 *
 * 之所以抽成对象而不是各写各的：MainViewModel 和 HeartbeatReceiver 处在两个进程入口，
 * 之前两边对「这条消息属于哪个会话」「是否已上传」的口径不一致，分别会导致
 * 串消息和重复补发。这里统一 pairId 计算、IGNORE 语义和 uploaded 只前进的规则。
 */
object ChatStore {

    /** 0 正常 / 1 发送中 / 2 发送失败（留在本地等补发） */
    const val STATUS_OK = 0
    const val STATUS_PENDING = 1
    const val STATUS_FAILED = 2

    private const val PREF = "chat_store"
    private const val KEY_CLEARED_AT = "cleared_at_"

    /**
     * 当前会话标识。**不能**用消息自己的 from/to 推导：本地乐观消息 from/to 都是空的，
     * 老代码会算出 `pair:`，按会话过滤后这条消息就永远读不出来了。
     */
    fun pairId(s: AppSettings): String {
        val saved = s.pairId.trim()
        if (saved.isNotBlank()) return saved
        return "pair:" + listOf(s.userId, s.partnerId)
            .filter { it.isNotBlank() }
            .sorted()
            .joinToString(":")
    }

    /**
     * 清空水位**按会话存**：换账号 / 重新配对后，旧会话的水位不能压制新会话的历史。
     * 同时把心跳补拉的进度推到同一时刻，否则下一轮 3 分钟心跳又会把服务端旧档拉回来。
     */
    fun clearedAt(context: Context, pid: String): Long =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getLong(KEY_CLEARED_AT + pid, 0L)

    fun markCleared(context: Context, pid: String) {
        val now = System.currentTimeMillis()
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putLong(KEY_CLEARED_AT + pid, now).apply()
        ChatSync.markSeen(context, now)
    }

    private fun entityOf(
        m: ChatMessageDto,
        s: AppSettings,
        pid: String,
        uploaded: Boolean,
        status: Int,
    ) = ChatMessageEntity(
        id = m.id.ifBlank { "m_${m.ts}_${m.body.hashCode()}" },
        pairId = pid,
        from = m.from.ifBlank { if (m.mine) s.userId else "" },
        to = m.to,
        body = m.body,
        ts = m.ts,
        kind = m.kind,
        uploaded = uploaded,
        status = status,
        quoteId = m.quoteId,
        quoteBody = m.quoteBody,
        quoteFrom = m.quoteFrom,
        recalledAt = m.recalledAt,
        durationMs = m.durationMs,
    )

    /** 还原发送中/失败态：以前这两个标记只在内存里，重进页面就变成一条「看起来发成功了」的气泡 */
    fun dtoOf(e: ChatMessageEntity, myId: String) = ChatMessageDto(
        id = e.id,
        from = e.from,
        to = e.to,
        body = e.body,
        ts = e.ts,
        mine = e.from.isNotBlank() && e.from == myId,
        kind = e.kind,
        pending = e.status == STATUS_PENDING,
        failed = e.status == STATUS_FAILED,
        quoteId = e.quoteId,
        quoteBody = e.quoteBody,
        quoteFrom = e.quoteFrom,
        recalledAt = e.recalledAt,
        durationMs = e.durationMs,
    )

    /**
     * 写入本地存档。
     *
     * 用 IGNORE 而不是 REPLACE：RESP 回执、WS 回环、心跳补拉、手动同步可能几乎同时写同一个 id，
     * REPLACE 会让「后落地的那条」整行覆盖，把已经确认上传的记录改回 uploaded=false，
     * 于是同一条消息被无限补发。现在同 id 只保留首次写入，uploaded 通过 markUploaded 单向前进。
     */
    suspend fun persist(
        context: Context,
        s: AppSettings,
        items: List<ChatMessageDto>,
        uploaded: Boolean,
        status: Int = STATUS_OK,
        /** 用户主动点「服务器同步至本地」时传 false，允许把清空之前的旧档拉回来 */
        respectClear: Boolean = true,
    ) {
        if (items.isEmpty()) return
        val dao = AppDatabase.get(context).chatMessageDao()
        val pid = pairId(s)
        /*
         * 清空水位在**写入口**统一兜底，而不是只在 loadChat 里算 since。
         * 心跳补拉、WS 回环、在途云同步都是独立入口，任何一个漏判都会让
         * 「清空本机聊天记录」在几分钟内失效。用户手动下载全量时放行。
         */
        val floor = if (respectClear) clearedAt(context, pid) else 0L
        val kept = if (floor > 0L) items.filter { it.ts > floor } else items
        if (kept.isEmpty()) return
        // 老版本把 from/to 为空的本地消息写成 pairId='pair:'，按会话隔离后读不到，先归位。
        // 显式带旧 pairId 的双参重载：只归位本会话那批 'pair:' 记录（E-A30）
        dao.repairLegacyPair(pid, "pair:")
        val entities = kept.map { entityOf(it, s, pid, uploaded, status) }
        dao.upsertAll(entities)
        // 「服务端已确认」是单向状态，后写者不能把它退回未上传。
        // 分批：/messages/sync 最多回 5000 条，一条 IN (...) 会撞 SQLite 参数上限。
        // 只改 uploaded，不动 status —— 发送中的消息不能被旁路写入提前标成完成。
        if (uploaded) {
            entities.map { it.id }.chunked(400).forEach { chunk -> dao.markUploaded(chunk) }
        }
        /*
         * 撤回是「后到的状态」，而 upsert 是 IGNORE —— 本地已有的行不会被服务端回来的
         * recalledAt 覆盖。所以单独补一次 UPDATE，否则对方撤回后这边只会收到一条
         * 不影响任何显示的空洞通知。
         */
        entities.filter { it.recalledAt > 0L }.forEach { dao.markRecalled(it.id, it.recalledAt) }
    }
}
