package com.todaylink.app

import com.todaylink.app.net.AlbumDeleteRequestDto
import com.todaylink.app.net.AlbumPhotoDto
import com.todaylink.app.net.AlbumRecordDto
import com.todaylink.app.vm.AlbumDetailUiState
import com.todaylink.app.vm.AlbumUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 相册页的纯状态机（选择模式 + 分页合并 + 上传收尾）。
 *
 * 这些是最容易出边界 bug、又完全不需要真机的地方：
 * - 刷新/翻页之后选择集还要不要保持；
 * - 对方删掉照片后，「已选择 N 项」会不会和屏幕上的高亮对不上；
 * - 游标分页跨页拿到重复 id 时会不会出现两张一样的图。
 *
 * 全部跑在 JVM 上（`./gradlew :app:testDebugUnitTest`），不用连服务端。
 */
class AlbumStateTest {

    private fun photo(id: String, state: String = "active") = AlbumPhotoDto(id = id, state = state)

    private fun listed(vararg ids: String) = ids.map { photo(it) }

    /* ---------------- 选择模式 ---------------- */

    @Test
    fun `长按进入选择模式并选中第一张`() {
        val s = AlbumUiState(photos = listed("a", "b", "c")).enterSelection("b")
        assertTrue(s.selectionMode)
        assertEquals(setOf("b"), s.selected)
        assertEquals(1, s.selectedCount)
    }

    @Test
    fun `选择模式下再点一次取消选中，但模式保持`() {
        val s = AlbumUiState(photos = listed("a", "b")).enterSelection("a").toggle("a")
        assertTrue("取消到 0 张也不该自动退出，用户可能只是想换一张", s.selectionMode)
        assertTrue(s.selected.isEmpty())
    }

    @Test
    fun `全选后再点全选会清空`() {
        val all = AlbumUiState(photos = listed("a", "b", "c")).toggleAll()
        assertEquals(setOf("a", "b", "c"), all.selected)
        assertTrue(all.allSelected)

        val none = all.toggleAll()
        assertTrue(none.selected.isEmpty())
        assertFalse(none.allSelected)
    }

    @Test
    fun `空相册时不能算全选`() {
        assertFalse(AlbumUiState().toggleAll().allSelected)
    }

    @Test
    fun `退出选择模式清空选择集`() {
        val s = AlbumUiState(photos = listed("a")).enterSelection("a").exitSelection()
        assertFalse(s.selectionMode)
        assertTrue(s.selected.isEmpty())
    }

    /* ---------------- 刷新 / 翻页 ---------------- */

    @Test
    fun `刷新会过滤掉已删除的照片`() {
        val s = AlbumUiState().withPhotos(
            listOf(photo("a"), photo("b", state = "deleted")),
            cursor = null,
        )
        assertEquals(listOf("a"), s.photos.map { it.id })
    }

    @Test
    fun `刷新后丢掉已经不存在的选中项`() {
        val before = AlbumUiState(photos = listed("a", "b", "c"))
            .enterSelection("a")
            .toggle("c")
        // c 被对方删了：刷新后只剩 a、b
        val after = before.withPhotos(listed("a", "b"), cursor = null)
        assertEquals(setOf("a"), after.selected)
        assertTrue(after.selectionMode)
    }

    @Test
    fun `选中的照片全被删掉时自动退出选择模式`() {
        val before = AlbumUiState(photos = listed("a")).enterSelection("a")
        val after = before.withPhotos(listed("b"), cursor = null)
        assertFalse("选中的没了还留在选择模式，顶栏会卡在「已选择 0 项」", after.selectionMode)
        assertTrue(after.selected.isEmpty())
    }

    @Test
    fun `不在选择模式时刷新不会凭空选中任何照片`() {
        val s = AlbumUiState().withPhotos(listed("a", "b"), cursor = null)
        assertFalse(s.selectionMode)
        assertTrue(s.selected.isEmpty())
    }

    @Test
    fun `追加下一页按 id 去重`() {
        val page1 = AlbumUiState().withPhotos(listed("a", "b"), cursor = "c1")
        val page2 = page1.withMore(listOf(photo("b"), photo("c")), cursor = null)
        assertEquals(listOf("a", "b", "c"), page2.photos.map { it.id })
        assertNull("没有下一页时游标必须置空，否则会无限请求", page2.nextCursor)
        assertFalse(page2.hasMore)
    }

    @Test
    fun `追加下一页跳过已删除的照片`() {
        val s = AlbumUiState().withPhotos(listed("a"), cursor = "c1")
            .withMore(listOf(photo("b", state = "deleted"), photo("c")), cursor = null)
        assertEquals(listOf("a", "c"), s.photos.map { it.id })
    }

    @Test
    fun `加载与错误标志在成功后被清掉`() {
        val failed = AlbumUiState().copy(loading = true, error = "断网了")
        val ok = failed.withPhotos(listed("a"), cursor = null)
        assertFalse(ok.loading)
        assertNull(ok.error)
    }

    /* ---------------- 上传收尾 ---------------- */

    @Test
    fun `上传结束后按成功-重复-失败汇总一条提示`() {
        val s = AlbumUiState().copy(uploading = 3, uploadTotal = 3)
            .uploadFinished(okCount = 2, duplicateCount = 1, failedCount = 0)
        assertEquals(0, s.uploading)
        assertEquals(0, s.uploadTotal)
        assertFalse(s.uploadingNow)
        assertEquals("已加入 2 张 · 1 张已在相册", s.toast)
        assertEquals(0, s.uploadFailed)
    }

    @Test
    fun `只有失败时提示里不吹成功`() {
        val s = AlbumUiState().uploadFinished(okCount = 0, duplicateCount = 0, failedCount = 2)
        assertEquals("2 张上传失败", s.toast)
        assertEquals(2, s.uploadFailed)
    }

    @Test
    fun `全部重复时提示已在相册`() {
        val s = AlbumUiState().uploadFinished(okCount = 0, duplicateCount = 3, failedCount = 0)
        assertEquals("3 张已在相册", s.toast)
        assertEquals(3, s.duplicates)
    }

    /* ---------------- 双方确认删除 ---------------- */

    private fun deleteReq(photoId: String, mine: Boolean, status: String = "pending") =
        AlbumDeleteRequestDto(id = "req_$photoId", photoId = photoId, status = status, mine = mine)

    @Test
    fun `角标只数等我确认的请求`() {
        val s = AlbumUiState(
            photos = listed("a", "b", "c"),
            pendingDeletes = listOf(
                deleteReq("a", mine = false),          // 等对方确认 → 不算
                deleteReq("b", mine = true),           // 等我确认 → 算
                deleteReq("c", mine = false, status = "approved"), // 已处理 → 不算
            ),
        )
        assertEquals(1, s.waitingForMe)
    }

    @Test
    fun `已经有待处理请求的照片不会被重复发起`() {
        val s = AlbumUiState(
            photos = listed("a", "b"),
            selected = setOf("a", "b"),
            pendingDeletes = listOf(deleteReq("a", mine = false)),
        )
        assertEquals(listOf("b"), s.selectedWithoutPending())
        assertEquals("req_a", s.pendingRequestFor("a")?.id)
        // 这条是对方发起的，所以「我的待确认」为空
        assertEquals(null, s.myPendingRequestFor("a"))
    }

    @Test
    fun `只有我自己发起的请求才算我的待确认`() {
        val s = AlbumUiState(pendingDeletes = listOf(deleteReq("a", mine = false)))
        assertEquals(null, s.myPendingRequestFor("a"))
    }

    /* ---------------- 记录（信封背面） ---------------- */

    private fun record(id: String, author: String = "u1") =
        AlbumRecordDto(id = id, authorId = author, body = "内容$id", createdAt = 1L)

    @Test
    fun `同一条记录被本地插入和实时推送各来一次时不会重复`() {
        val d = AlbumDetailUiState(photoId = "a").withRecord(record("r1")).withRecord(record("r1"))
        assertEquals(1, d.records.size)
    }

    @Test
    fun `详情只接受当前这张照片的记录`() {
        val s = AlbumUiState(detail = AlbumDetailUiState(photoId = "a", records = listOf(record("r1"))))
        val same = s.withDetailRecord("a", record("r2"))
        assertEquals(2, same.detail?.records?.size)
        val other = s.withDetailRecord("b", record("r3"))
        assertEquals(1, other.detail?.records?.size)
    }

    @Test
    fun `删掉记录后详情里同步消失`() {
        val s = AlbumUiState(detail = AlbumDetailUiState(photoId = "a", records = listOf(record("r1"), record("r2"))))
        val after = s.withoutDetailRecord("a", "r1")
        assertEquals(listOf("r2"), after.detail?.records?.map { it.id })
    }
}
