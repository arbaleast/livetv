package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.ui.VodCatalogFooterState
import com.livetv.android.domain.vod.ui.VodCatalogFooterStatus
import com.livetv.android.domain.vod.ui.VodCatalogPaginationMath
import com.livetv.android.domain.vod.ui.VodCatalogPaginationState
import com.livetv.android.domain.vod.ui.VodCatalogViewState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2/P3：Footer 四态、精确原页重试、按 spanCount 的剩余行预加载、
 * 有限自动补页与跨分类状态隔离（纯 JVM）。
 */
class VodCatalogFooterPaginationTest {

    private fun work(id: String, categoryId: String = "movie") = VodWorkSummary(
        siteKey = "tmdb",
        workId = id,
        categoryId = categoryId,
        title = "Title-$id",
        posterUrl = "https://img.example.test/$id.jpg",
        detailPageUrl = "",
    )

    @Test
    fun `footer four states keep first page states outside footer and exhausted stops`() {
        val state = VodCatalogPaginationState()
        assertEquals(VodCatalogFooterStatus.IDLE, state.footerState.status)

        // 首屏加载/失败仍由页面状态承载，Footer 不出现。
        state.markLoading(page = 1, requestToken = 1L)
        state.updateFromUi(VodCatalogViewState.FIRST_LOADING, hasMore = true, retryPages = emptySet())
        assertEquals(VodCatalogFooterStatus.IDLE, state.footerState.status)
        state.updateFromUi(
            VodCatalogViewState.FIRST_PAGE_ERROR,
            hasMore = false,
            retryPages = setOf(1),
        )
        assertEquals(VodCatalogFooterStatus.IDLE, state.footerState.status)

        // 第 2 页开始 Footer 加载中 / 失败 / 全部加载完毕。
        val token = 2L
        state.markLoading(page = 2, requestToken = token)
        state.updateFromUi(VodCatalogViewState.LIST, hasMore = true, retryPages = emptySet())
        assertEquals(VodCatalogFooterStatus.LOADING, state.footerState.status)

        state.updateFromUi(
            VodCatalogViewState.PARTIAL_RETRY,
            hasMore = true,
            retryPages = setOf(2),
        )
        assertEquals(
            VodCatalogFooterState(VodCatalogFooterStatus.ERROR, failedPage = 2),
            state.footerState,
        )
        state.finishLoading(page = 2, requestToken = token)

        state.updateFromUi(VodCatalogViewState.LIST, hasMore = false, retryPages = emptySet())
        assertEquals(VodCatalogFooterStatus.EXHAUSTED, state.footerState.status)
        assertFalse("无更多页后不得继续自动补充", state.canAutoFill(VodCatalogViewState.LIST, true))
        assertFalse("加载失败态不得继续自动补充", state.canAutoFill(VodCatalogViewState.PARTIAL_RETRY, true))
    }

    @Test
    fun `retryFailedPage accepts exact page two only and coordinator clears marker preserving page one`() {
        val state = VodCatalogPaginationState()
        state.markLoading(page = 2, requestToken = 2L)
        state.updateFromUi(
            VodCatalogViewState.PARTIAL_RETRY,
            hasMore = true,
            retryPages = setOf(2),
        )
        assertEquals("Footer ERROR 必须记住失败的第 2 页", 2, state.retryFailedPage(2))
        assertNull("不得跳过到第 3 页", state.retryFailedPage(3))
        assertNull("首页重试不走 Footer", state.retryFailedPage(1))

        val coordinator = VodCatalogCoordinator(maxPagesPerCategory = 4)
        val generation = coordinator.nextCatalogGeneration("tmdb", "movie")
        assertTrue(coordinator.beginPageLoad("tmdb", "movie", 1, 10L, generation))
        coordinator.applyPageResult(
            "tmdb",
            "movie",
            VodPageResult.Success(page = 1, works = listOf(work("p1")), hasMore = true),
            generation,
        )
        assertTrue(coordinator.endPageLoad("tmdb", "movie", 1, 10L))

        assertTrue(coordinator.beginPageLoad("tmdb", "movie", 2, 11L, generation))
        coordinator.applyPageResult(
            "tmdb",
            "movie",
            VodPageResult.PageError(page = 2, error = VodLoadError.NETWORK),
            generation,
        )
        assertTrue(coordinator.endPageLoad("tmdb", "movie", 2, 11L))
        assertEquals(
            mapOf(2 to VodLoadError.NETWORK),
            coordinator.snapshotOf("tmdb", "movie")!!.failedPages,
        )

        assertTrue(coordinator.clearFailedPage("tmdb", "movie", 2))
        assertFalse(coordinator.clearFailedPage("tmdb", "movie", 2))
        val afterClear = coordinator.snapshotOf("tmdb", "movie")!!
        assertTrue(afterClear.failedPages.isEmpty())
        assertEquals(setOf(1), afterClear.loadedPages)
        assertEquals(listOf("p1"), afterClear.orderedWorks.map { it.workId })
        assertTrue("清除失败标记后可按原页码重新占用", coordinator.beginPageLoad("tmdb", "movie", 2, 12L, generation))
        assertTrue(coordinator.endPageLoad("tmdb", "movie", 2, 12L))

        val retryToken = 3L
        state.markLoading(page = 2, requestToken = retryToken)
        assertNull("重试加载中不得重复触发", state.retryFailedPage(2))
    }

    @Test
    fun `remaining rows uses spanCount excludes footer and triggers at one to two rows`() {
        // 12 个作品 / 3 列 = 4 行；可见作品处于第 2 行末尾时还剩 1 行。
        assertEquals(1, VodCatalogPaginationMath.remainingRows(12, lastVisibleAdapterPosition = 8, spanCount = 3))
        // 可见作品处于第 1 行末尾时还剩 2 行，进入预加载阈值。
        assertEquals(2, VodCatalogPaginationMath.remainingRows(12, lastVisibleAdapterPosition = 5, spanCount = 3))
        assertEquals(3, VodCatalogPaginationMath.remainingRows(12, lastVisibleAdapterPosition = 2, spanCount = 3))
        assertTrue(VodCatalogPaginationMath.shouldPreload(12, 8, 3))
        assertTrue(VodCatalogPaginationMath.shouldPreload(12, 5, 3))
        assertFalse(VodCatalogPaginationMath.shouldPreload(12, 2, 3))

        // Footer 位置不计入作品总数：仅作品数决定总行数，Footer 位置被夹到最后一个作品。
        assertEquals(0, VodCatalogPaginationMath.remainingRows(9, lastVisibleAdapterPosition = 9, spanCount = 3))
        assertFalse(
            "只有 Footer 可见时作品数为 0 不得触发分页",
            VodCatalogPaginationMath.shouldPreload(0, lastVisibleAdapterPosition = 0, spanCount = 3),
        )
        assertTrue(VodCatalogPaginationMath.shouldPreload(4, lastVisibleAdapterPosition = 3, spanCount = 5))

        // 作品卡片各占 1 span，Footer 占满 spanCount。
        assertEquals(1, VodCatalogPaginationMath.spanSize(0, totalItemCount = 6, footerItemCount = 1, spanCount = 3))
        assertEquals(3, VodCatalogPaginationMath.spanSize(5, totalItemCount = 6, footerItemCount = 1, spanCount = 3))
        assertEquals(5, VodCatalogPaginationMath.spanSize(5, totalItemCount = 6, footerItemCount = 1, spanCount = 5))
        assertEquals(1, VodCatalogPaginationMath.spanSize(4, totalItemCount = 6, footerItemCount = 0, spanCount = 3))
    }

    @Test
    fun `auto fill is capped at two pages and category states are isolated`() {
        val movie = VodCatalogPaginationState()
        val tv = VodCatalogPaginationState()
        assertTrue(movie.canAutoFill(VodCatalogViewState.LIST, hasMore = true))
        movie.recordAutoFill()
        assertTrue(movie.canAutoFill(VodCatalogViewState.LIST, hasMore = true))
        movie.recordAutoFill()
        assertEquals(2, movie.autoFillPages)
        assertFalse("自动补充最多 2 页", movie.canAutoFill(VodCatalogViewState.LIST, hasMore = true))
        assertTrue("另一分类的自动补充配额不受影响", tv.canAutoFill(VodCatalogViewState.LIST, hasMore = true))

        tv.markLoading(page = 2, requestToken = 7L)
        tv.updateFromUi(
            VodCatalogViewState.PARTIAL_RETRY,
            hasMore = true,
            retryPages = setOf(2),
        )
        assertEquals(VodCatalogFooterStatus.ERROR, tv.footerState.status)
        assertEquals(VodCatalogFooterStatus.IDLE, movie.footerState.status)
        assertEquals("电影分类 Footer 失败页不串到电视剧", null, movie.footerState.failedPage)

        movie.beginReload()
        assertEquals(0, movie.autoFillPages)
        assertTrue(movie.canAutoFill(VodCatalogViewState.LIST, hasMore = true))
    }
}
