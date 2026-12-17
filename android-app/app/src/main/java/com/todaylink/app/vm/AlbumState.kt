package com.todaylink.app.vm

import com.todaylink.app.net.AlbumDeleteRequestDto
import com.todaylink.app.net.AlbumPhotoDto
import com.todaylink.app.net.AlbumRecordDto
import com.todaylink.app.net.AlbumViewsDto

/** 当前打开的那张照片的详情：信封背面的记录 + 浏览记录 */
data class AlbumDetailUiState(
    val photoId: String = "",
    val records: List<AlbumRecordDto> = emptyList(),
    val views: AlbumViewsDto? = null,
    val loading: Boolean = false,
    /** 正在发一条记录 */
    val sending: Boolean = false,
) {
    /** 追加一条记录；同一条被「本地乐观插入 + 服务端实时推送」各来一次时不会重复 */
    fun withRecord(record: AlbumRecordDto): AlbumDetailUiState =
        if (records.any { it.id == record.id }) this else copy(records = records + record)

    fun withoutRecord(recordId: String): AlbumDetailUiState =
        copy(records = records.filterNot { it.id == recordId })
}

/**
 * 相册页的全部界面状态 + 选择模式的加减法。
 *
 * 这个文件**刻意不 import 任何 Android 类**：相册页最容易出边界 bug 的地方
 * 不是网络，而是「刷新之后选择集怎么办」「两人同时上传导致游标跨页重复」
 * 这类纯数据操作。放在这里就能用 JVM 单测覆盖（见 `AlbumStateTest`），
 * 不用连真机也能验证。
 */
data class AlbumUiState(
    val photos: List<AlbumPhotoDto> = emptyList(),
    /** 首屏 / 手动刷新：整页转圈 */
    val loading: Boolean = false,
    /** 下拉到列表末尾，正在取下一页 */
    val loadingMore: Boolean = false,
    /** 下一页游标；null = 没有更多了 */
    val nextCursor: String? = null,
    val error: String? = null,
    /** 长按进入的多选模式（图 1 的「已选择 N 项 / 全选 / 关闭」） */
    val selectionMode: Boolean = false,
    val selected: Set<String> = emptySet(),
    /** 上传进度：当前第几张（1 起）；0 = 没在传 */
    val uploading: Int = 0,
    val uploadTotal: Int = 0,
    /** 这一批里失败的张数（点了「重试」才会重传，不自动重试，避免弱网下反复烧流量） */
    val uploadFailed: Int = 0,
    /** 这一批里因为「已在相册」被服务端判重的张数 */
    val duplicates: Int = 0,
    /** 一次性提示，展示完由页面消费掉（`onConsumeToast`） */
    val toast: String? = null,
    /** 正在发起删除（接口往返期间禁用按钮，避免连点发出多个请求） */
    val deleteBusy: Boolean = false,
    /** 待处理的删除请求：包含我发起的和等对方确认的 */
    val pendingDeletes: List<AlbumDeleteRequestDto> = emptyList(),
    /** 当前打开的大图详情（记录 + 浏览） */
    val detail: AlbumDetailUiState? = null,
    /**
     * 大图查看器正在看哪一张（null = 没开）。
     *
     * 放在状态里而不是页面内 remember：查看器现在是 AppNav 最外层的全屏 overlay
     * （不再套 Dialog —— vivo 上 Dialog 会在顶部留一条状态栏缝隙），
     * 页面和 overlay 是两处组合，只能靠状态通信。
     */
    val viewerId: String? = null,
) {
    val hasMore: Boolean get() = nextCursor != null
    val uploadingNow: Boolean get() = uploading > 0
    val selectedCount: Int get() = selected.size
    val allSelected: Boolean get() = photos.isNotEmpty() && photos.all { it.id in selected }

    /** 等**我**决定的删除请求数量：tab 角标用它 */
    val waitingForMe: Int get() = pendingDeletes.count { !it.mine && it.status == "pending" }

    fun pendingRequestFor(photoId: String): AlbumDeleteRequestDto? =
        pendingDeletes.firstOrNull { it.photoId == photoId }

    /** 这张照片的删除请求是不是我自己发起的（决定显示「等对方确认」还是「你来决定」） */
    fun myPendingRequestFor(photoId: String): AlbumDeleteRequestDto? =
        pendingDeletes.firstOrNull { it.photoId == photoId && it.mine }

    /** 选中的照片里有多少张已经有待处理请求（这些不能再发起删除） */
    fun selectedWithoutPending(): List<String> =
        selected.filter { id -> pendingDeletes.none { it.photoId == id } }

    /**
     * 整页替换（首屏 / 刷新 / 上传完成后重新对齐服务端）。
     *
     * 选择集要跟着收敛：刷新期间对方可能删掉了几张，留着已经不在列表里的 id
     * 会让「已选择 3 项」和屏幕上高亮的 2 张对不上；
     * 一张都不剩时自动退出选择模式，别让顶栏卡在「已选择 0 项」。
     */
    fun withPhotos(list: List<AlbumPhotoDto>, cursor: String?): AlbumUiState {
        val alive = list.filterNot { it.isDeleted }
        val kept = if (selectionMode) {
            val ids = alive.mapTo(HashSet()) { it.id }
            selected.filterTo(LinkedHashSet()) { it in ids }
        } else {
            emptySet()
        }
        return copy(
            photos = alive,
            nextCursor = cursor,
            loading = false,
            loadingMore = false,
            error = null,
            selected = kept,
            selectionMode = selectionMode && kept.isNotEmpty(),
        )
    }

    /**
     * 追加下一页。
     *
     * 按 id 去重是必须的：游标分页在「翻页的同时对方上传了新照片」时，
     * 下一页的第一条可能正是上一页最后一条（服务端按 created_at DESC，
     * 新旧照片的 created_at 相同就会换页重复）。不去重会在网格里出现两张一样的图。
     */
    fun withMore(list: List<AlbumPhotoDto>, cursor: String?): AlbumUiState {
        val seen = photos.mapTo(HashSet()) { it.id }
        val extra = list.filterNot { it.isDeleted || it.id in seen }
        return copy(
            photos = photos + extra,
            nextCursor = cursor,
            loadingMore = false,
            error = null,
        )
    }

    fun enterSelection(id: String): AlbumUiState =
        copy(selectionMode = true, selected = setOf(id))

    fun toggle(id: String): AlbumUiState =
        if (id in selected) copy(selected = selected - id) else copy(selected = selected + id)

    /** 全选 / 取消全选：先看当前是不是已经全选 */
    fun toggleAll(): AlbumUiState =
        copy(selected = if (allSelected) emptySet() else photos.mapTo(LinkedHashSet()) { it.id })

    fun exitSelection(): AlbumUiState = copy(selectionMode = false, selected = emptySet())

    /** 详情里追加一条记录（只在这张照片正开着时生效） */
    fun withDetailRecord(photoId: String, record: AlbumRecordDto): AlbumUiState {
        val d = detail ?: return this
        if (d.photoId != photoId) return this
        return copy(detail = d.withRecord(record))
    }

    fun withoutDetailRecord(photoId: String, recordId: String): AlbumUiState {
        val d = detail ?: return this
        if (d.photoId != photoId) return this
        return copy(detail = d.withoutRecord(recordId))
    }

    /** 上传结束后的收尾：清进度、给出这次的结果提示 */
    fun uploadFinished(okCount: Int, duplicateCount: Int, failedCount: Int): AlbumUiState {
        val parts = buildList {
            if (okCount > 0) add("已加入 $okCount 张")
            if (duplicateCount > 0) add("$duplicateCount 张已在相册")
            if (failedCount > 0) add("$failedCount 张上传失败")
        }
        return copy(
            uploading = 0,
            uploadTotal = 0,
            uploadFailed = failedCount,
            duplicates = duplicateCount,
            toast = parts.joinToString(" · ").ifBlank { null },
        )
    }
}
