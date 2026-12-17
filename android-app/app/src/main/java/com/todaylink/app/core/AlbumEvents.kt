package com.todaylink.app.core

import com.todaylink.app.net.AlbumRecordDto
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * 相册的实时事件「信箱」。
 *
 * 为什么不走 RealtimeEvent + MainViewModel 转发：
 * 相册有自己的 ViewModel，而实时通道归 MainViewModel 持有。
 * 让相册事件从 RealtimeClient 直接投递到这里，AlbumViewModel 自己订阅，
 * 谁都不用知道对方存在 —— 比在 2200 行的 MainViewModel 里再加一层转发干净。
 *
 * 用 SharedFlow 而不是 StateFlow：这些都是「发生了一次」的一次性事件，
 * 重复派发会让背面的「TA 看了第 N 次」重复 +1。
 */
sealed interface AlbumRealtime {
    /** 对方发起了删除，等我确认 */
    data class DeleteRequested(
        val photoId: String,
        val requestId: String,
        val requesterId: String,
    ) : AlbumRealtime

    /** 删除有了结果：approved / rejected / cancelled */
    data class DeleteResolved(
        val photoId: String,
        val requestId: String,
        val result: String,
    ) : AlbumRealtime

    /** 对方写了记录（已解密） */
    data class RecordAdded(
        val photoId: String,
        val record: AlbumRecordDto,
    ) : AlbumRealtime

    /** 有人看了这张照片 */
    data class Viewed(
        val photoId: String,
        val viewerId: String,
    ) : AlbumRealtime
}

object AlbumEvents {
    private val _flow = MutableSharedFlow<AlbumRealtime>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    val flow = _flow.asSharedFlow()

    fun publish(event: AlbumRealtime) {
        _flow.tryEmit(event)
    }
}
