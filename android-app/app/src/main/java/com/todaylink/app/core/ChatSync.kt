package com.todaylink.app.core

import android.content.Context

/**
 * 消息推送进度（WebSocket 主通道与心跳轮询兜底共用）。
 *
 * 两条通道都会收到同一条消息：WS 实时弹一次，3 分钟后心跳再拉增量时如果不看进度，
 * 会把同一条消息又弹一遍。这里只记「已经提醒到哪个时间点」，
 * 谁先处理谁写，另一条通道看到就不再重复。
 *
 * 与 Room 里的聊天记录无关：用户清空记录不该影响提醒进度，反过来也一样。
 */
object ChatSync {

    private const val PREF = "chat_sync"
    private const val KEY_LAST_MSG_TS = "last_msg_ts"

    fun lastTs(context: Context): Long =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getLong(KEY_LAST_MSG_TS, 0L)

    /** 只允许前进，防止补发的旧消息把进度顶回去 */
    fun markSeen(context: Context, ts: Long) {
        if (ts <= 0L) return
        val sp = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        if (ts <= sp.getLong(KEY_LAST_MSG_TS, 0L)) return
        sp.edit().putLong(KEY_LAST_MSG_TS, ts).apply()
    }
}
