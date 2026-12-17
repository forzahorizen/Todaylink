package com.todaylink.app.vm

import android.app.Application
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.todaylink.app.core.AlbumEvents
import com.todaylink.app.core.AlbumRealtime
import com.todaylink.app.core.AlbumThumbStore
import com.todaylink.app.core.ImagePrep
import com.todaylink.app.net.ApiClient
import com.todaylink.app.net.ApiException
import com.todaylink.app.net.AlbumPhotoDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 相册库（M2：列表 / 上传 / 多选）。
 *
 * 为什么单独一个 ViewModel 而不是塞进 MainViewModel：
 * MainViewModel 已经 2000+ 行、管着定位/聊天/设备/备忘录四摊事，
 * 相册这套「分页列表 + 上传队列 + 选择模式」的生命周期只在相册页有意义，
 * 混进去只会让那份状态的复制粘贴越来越容易出错。
 *
 * 删除（双方确认）、聊天引用、照片记录分别在 M3/M4/M5，这里只有读和加。
 */
class AlbumViewModel(app: Application) : AndroidViewModel(app) {

    private val api = ApiClient(app)

    val state = MutableStateFlow(AlbumUiState())

    /**
     * 上一批上传失败的本地 URI。
     * 只放内存：M2 不做「离线队列」（那是 M3 的活），
     * 杀进程后失败项就该消失 —— 悄悄在后台重传反而会吓到用户。
     */
    private var failedUris: List<Uri> = emptyList()

    /** 当前相册数据属于哪个账号；换账号时清空（见 [ensureAccount]） */
    private var loadedForAccount = ""

    init {
        // 实时事件：删除请求/结果、对方写的记录、对方看了这张照片
        viewModelScope.launch {
            AlbumEvents.flow.collect { onRealtime(it) }
        }
    }

    /* ---------------- 读取 ---------------- */

    fun refresh() {
        load(reset = true, silent = false)
        refreshPendingDeletes()
    }

    fun loadMore() = load(reset = false, silent = true)

    private fun load(reset: Boolean, silent: Boolean) {
        val s = state.value
        if (reset && s.loading) return
        if (!reset && (s.loading || s.loadingMore || !s.hasMore)) return

        val cursor = if (reset) null else s.nextCursor
        state.update {
            if (reset) it.copy(loading = !silent, error = null) else it.copy(loadingMore = true)
        }

        viewModelScope.launch {
            api.albumPhotos(cursor = cursor).fold(
                onSuccess = { res ->
                    state.update { st ->
                        if (reset) {
                            st.withPhotos(res.photos, res.nextCursor)
                        } else {
                            st.withMore(res.photos, res.nextCursor)
                        }
                    }
                },
                onFailure = { e ->
                    state.update {
                        it.copy(
                            loading = false,
                            loadingMore = false,
                            // 刷新失败时才把错误顶到页面上；下拉翻页失败就静静停下，
                            // 已经看到的照片不该因为「下一页没取到」而变成错误页
                            error = if (reset) friendly(e) else it.error,
                        )
                    }
                },
            )
        }
    }

    /* ---------------- 上传 ---------------- */

    /**
     * 从系统相册选的若干张图依次上传。
     *
     * 串行而不是并发：一条上行链路同时开 5 个 base64 请求，弱网下会把每一张都拖到超时，
     * 最后全失败；串行至少能保证「传上去一张是一张」。
     */
    fun upload(uris: List<Uri>) {
        if (uris.isEmpty() || state.value.uploadingNow) return

        viewModelScope.launch {
            var ok = 0
            var duplicates = 0
            val failed = mutableListOf<Uri>()

            state.update {
                it.copy(
                    uploading = 1,
                    uploadTotal = uris.size,
                    uploadFailed = 0,
                    duplicates = 0,
                    toast = null,
                    error = null,
                )
            }

            uris.forEachIndexed { index, uri ->
                state.update { it.copy(uploading = index + 1) }
                when (uploadOne(uri)) {
                    UPLOAD_OK -> ok += 1
                    UPLOAD_DUPLICATE -> duplicates += 1
                    else -> failed += uri
                }
            }

            failedUris = failed
            state.update { it.uploadFinished(ok, duplicates, failed.size) }

            // 传上去的几张要按服务端的口径重排（created_at、recordCount、去重后的 id）
            if (ok > 0) load(reset = true, silent = true)
        }
    }

    /** 重试上一批失败的图（顶栏「N 张失败 · 重试」） */
    fun retryFailed() {
        val retry = failedUris
        if (retry.isEmpty() || state.value.uploadingNow) return
        failedUris = emptyList()
        upload(retry)
    }

    private suspend fun uploadOne(uri: Uri): Int {
        val app = getApplication<Application>()

        // original = true：相册按「保留原图」处理，服务器不二次压缩；
        // ImagePrep 内部会在超过 16 MB 或格式不支持时自动退回压缩，不会直接失败。
        val dataUrl = withContext(Dispatchers.IO) { ImagePrep.toDataUrl(app, uri, original = true) }
            ?: return UPLOAD_FAILED

        val (width, height) = withContext(Dispatchers.IO) { readBounds(app, uri) }

        return api.albumUpload(dataUrl, width, height).fold(
            onSuccess = { if (it.ok) UPLOAD_OK else UPLOAD_FAILED },
            onFailure = { e ->
                // 409 + ALBUM_DUPLICATE：内容已经在相册里，这不是错误，按「重复」计数
                if ((e as? ApiException)?.serverCode == ALBUM_DUPLICATE) UPLOAD_DUPLICATE else UPLOAD_FAILED
            },
        )
    }

    /** 只解头部拿宽高（服务端仅用于排版；拿不到就传 0，不影响上传） */
    private fun readBounds(app: Application, uri: Uri): Pair<Int, Int> = runCatching {
        app.contentResolver.openInputStream(uri)?.use { input ->
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeStream(input, null, bounds)
            bounds.outWidth.coerceAtLeast(0) to bounds.outHeight.coerceAtLeast(0)
        }
    }.getOrNull() ?: (0 to 0)

    /* ---------------- 多选 ---------------- */

    fun enterSelection(id: String) = state.update { it.enterSelection(id) }

    fun toggleSelection(id: String) = state.update { it.toggle(id) }

    fun toggleSelectAll() = state.update { it.toggleAll() }

    fun exitSelection() = state.update { it.exitSelection() }

    fun consumeToast() = state.update { it.copy(toast = null) }

    /**
     * 相册数据跟着账号走。
     *
     * 同一台手机换账号（或解绑后换了配对）时，上一个配对的照片不能留在内存和磁盘缓存里 ——
     * 新用户一进相册就看到前任的照片是明确的隐私事故。
     * 第一次调用只记录账号，不清理（否则进 App 就把刚拉的列表清掉了）。
     */
    fun ensureAccount(accountId: String) {
        if (accountId.isBlank() || accountId == loadedForAccount) return
        if (loadedForAccount.isNotBlank()) {
            failedUris = emptyList()
            state.value = AlbumUiState()
            AlbumThumbStore.clear()
        }
        loadedForAccount = accountId
    }

    /* ---------------- 大图详情：记录 + 浏览 ---------------- */

    /** 打开某张照片：上报一次浏览（服务端 60 秒节流），并拉详情 */
    fun openPhoto(id: String) {
        if (id.isBlank()) return
        if (state.value.viewerId == id && state.value.detail?.photoId == id) return
        state.update { it.copy(viewerId = id, detail = AlbumDetailUiState(photoId = id, loading = true)) }
        viewModelScope.launch {
            val views = api.albumView(id).getOrNull()?.views
            api.albumPhoto(id).fold(
                onSuccess = { r ->
                    state.update { st ->
                        if (st.detail?.photoId != id) return@update st
                        st.copy(
                            detail = AlbumDetailUiState(
                                photoId = id,
                                records = r.records,
                                views = r.views ?: views,
                                loading = false,
                            ),
                        )
                    }
                },
                onFailure = { e ->
                    state.update { st ->
                        if (st.detail?.photoId != id) return@update st
                        st.copy(detail = st.detail?.copy(loading = false), toast = friendly(e))
                    }
                },
            )
        }
    }

    fun closePhoto() = state.update { it.copy(viewerId = null, detail = null) }

    /** 在信封背面写一条记录 */
    fun addRecord(text: String) {
        val d = state.value.detail ?: return
        val body = text.trim()
        if (body.isEmpty() || d.sending) return
        val photoId = d.photoId
        state.update { st -> st.copy(detail = st.detail?.copy(sending = true)) }
        viewModelScope.launch {
            api.albumAddRecord(photoId, body).fold(
                onSuccess = { r ->
                    val rec = r.record
                    state.update { st ->
                        val next = if (rec != null) st.withDetailRecord(photoId, rec) else st
                        next.copy(detail = next.detail?.copy(sending = false))
                    }
                },
                onFailure = { e ->
                    state.update { st ->
                        st.copy(detail = st.detail?.copy(sending = false), toast = friendly(e))
                    }
                },
            )
        }
    }

    fun deleteRecord(recordId: String) {
        val photoId = state.value.detail?.photoId ?: return
        if (recordId.isBlank()) return
        viewModelScope.launch {
            api.albumDeleteRecord(photoId, recordId).fold(
                onSuccess = { state.update { it.withoutDetailRecord(photoId, recordId) } },
                onFailure = { e -> state.update { it.copy(toast = friendly(e)) } },
            )
        }
    }

    /* ---------------- 删除：双方确认 ---------------- */

    /** 拉一次待处理请求（进页面 / 收到推送 / 删除后对账） */
    fun refreshPendingDeletes() {
        viewModelScope.launch {
            api.albumPendingDeletes().onSuccess { r ->
                state.update { it.copy(pendingDeletes = r.requests) }
            }
        }
    }

    /** 对选中的照片发起删除：一张一条请求，对方确认后才会真的删 */
    fun requestDeleteSelected() {
        val ids = state.value.selectedWithoutPending()
        if (ids.isEmpty() || state.value.deleteBusy) return
        state.update { it.copy(deleteBusy = true) }
        viewModelScope.launch {
            var ok = 0
            var pendingAlready = 0
            var failed = 0
            for (id in ids) {
                api.albumRequestDelete(id).fold(
                    onSuccess = { if (it.ok) ok += 1 else pendingAlready += 1 },
                    onFailure = { e ->
                        if ((e as? ApiException)?.serverCode == "ALBUM_DELETE_PENDING") {
                            pendingAlready += 1
                        } else {
                            failed += 1
                        }
                    },
                )
            }
            state.update {
                it.copy(
                    deleteBusy = false,
                    selectionMode = false,
                    selected = emptySet(),
                    toast = when {
                        failed > 0 -> "$failed 张发起失败，稍后再试"
                        ok > 0 -> "已发起删除，等对方确认"
                        pendingAlready > 0 -> "这些照片已经在等对方确认"
                        else -> null
                    },
                )
            }
            refreshPendingDeletes()
            load(reset = true, silent = true)
        }
    }

    fun respondDelete(requestId: String, approve: Boolean) {
        if (requestId.isBlank() || state.value.deleteBusy) return
        state.update { it.copy(deleteBusy = true) }
        viewModelScope.launch {
            api.albumRespondDelete(requestId, approve).fold(
                onSuccess = { r ->
                    val deletedId = r.photo?.id.orEmpty()
                    state.update { st ->
                        st.copy(
                            deleteBusy = false,
                            toast = if (approve) "已删除这张照片" else "已拒绝这次删除",
                            // 同意了就不能继续停在详情上，否则背面还能对着已删照片写记录
                            detail = if (approve && st.detail?.photoId == deletedId) null else st.detail,
                        )
                    }
                },
                onFailure = { e -> state.update { it.copy(deleteBusy = false, toast = friendly(e)) } },
            )
            refreshPendingDeletes()
            load(reset = true, silent = true)
        }
    }

    fun cancelDelete(requestId: String) {
        if (requestId.isBlank() || state.value.deleteBusy) return
        state.update { it.copy(deleteBusy = true) }
        viewModelScope.launch {
            api.albumCancelDelete(requestId).fold(
                onSuccess = { state.update { it.copy(deleteBusy = false, toast = "已撤销删除请求") } },
                onFailure = { e -> state.update { it.copy(deleteBusy = false, toast = friendly(e)) } },
            )
            refreshPendingDeletes()
            load(reset = true, silent = true)
        }
    }

    /* ---------------- 从聊天图片加入 ---------------- */

    fun importFromChat(url: String) {
        if (url.isBlank()) return
        viewModelScope.launch {
            api.albumImport(url).fold(
                onSuccess = {
                    state.update { st -> st.copy(toast = "已加入相册") }
                    load(reset = true, silent = true)
                },
                onFailure = { e ->
                    val dup = (e as? ApiException)?.serverCode == ALBUM_DUPLICATE
                    state.update { st -> st.copy(toast = if (dup) "这张已经在相册里了" else friendly(e)) }
                },
            )
        }
    }

    /* ---------------- 实时事件 ---------------- */

    private fun onRealtime(event: AlbumRealtime) {
        when (event) {
            is AlbumRealtime.DeleteRequested -> {
                state.update { it.copy(toast = "对方想删除一张照片，去确认一下") }
                refreshPendingDeletes()
                load(reset = true, silent = true)
            }

            is AlbumRealtime.DeleteResolved -> {
                val msg = when (event.result) {
                    "approved" -> "照片已被删除"
                    "rejected" -> "对方拒绝了删除"
                    "cancelled" -> "对方撤销了删除"
                    else -> null
                }
                state.update { st ->
                    st.copy(
                        toast = msg,
                        detail = if (event.result == "approved" && st.detail?.photoId == event.photoId) {
                            null
                        } else {
                            st.detail
                        },
                    )
                }
                refreshPendingDeletes()
                load(reset = true, silent = true)
            }

            is AlbumRealtime.RecordAdded ->
                state.update { it.withDetailRecord(event.photoId, event.record) }

            is AlbumRealtime.Viewed -> {
                // 详情正开着这张照片时，把对方的浏览次数先 +1（真实序号下次打开由服务端给）
                state.update { st ->
                    val d = st.detail ?: return@update st
                    if (d.photoId != event.photoId) return@update st
                    val v = d.views ?: com.todaylink.app.net.AlbumViewsDto()
                    st.copy(detail = d.copy(views = v.copy(partner = v.partner + 1)))
                }
            }
        }
    }

    private fun friendly(e: Throwable): String = when {        e is ApiException && e.httpCode == 403 -> "还没和对方配对，相册暂时不可用"
        e is ApiException && e.httpCode == 404 -> "服务端版本太旧，还没有相册功能"
        e is ApiException && e.authInvalid -> "登录已过期，请重新登录"
        else -> e.message ?: "加载失败，请稍后重试"
    }

    /** 服务端对重复照片的业务码（与后端 album.ts 的 ALBUM_DUPLICATE 对应） */
    private companion object {
        const val ALBUM_DUPLICATE = "ALBUM_DUPLICATE"
        const val UPLOAD_OK = 0
        const val UPLOAD_DUPLICATE = 1
        const val UPLOAD_FAILED = 2
    }
}
