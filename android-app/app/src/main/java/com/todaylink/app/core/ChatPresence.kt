package com.todaylink.app.core

/**
 * 聊天页是否正开着。采集服务收到对方消息时用它判断「要不要发通知」——
 * 人正在聊天页里当然不再弹一条；退到别的 tab 或后台时才需要前台推送。
 */
object ChatPresence {
    @Volatile
    var open: Boolean = false
        private set

    fun enter() {
        open = true
    }

    fun exit() {
        open = false
    }
}
