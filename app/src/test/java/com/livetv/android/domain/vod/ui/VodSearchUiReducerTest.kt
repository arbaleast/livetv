package com.livetv.android.domain.vod.ui

import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodWorkSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** L1.5 影视搜索纯 Kotlin 归约与搜索历史策略单测（零 Android 依赖）。 */
class VodSearchUiReducerTest {

    private fun work(id: String) = VodWorkSummary(
        siteKey = "xingfan",
        workId = id,
        categoryId = "dongman",
        title = "样例-$id",
        posterUrl = "https://post.example.test/$id.jpg",
        detailPageUrl = "https://www.xingfan.cc/dongman/$id/",
    )

    @Test
    fun `blank submit is ignored and valid submit enters first loading`() {
        val idle = VodSearchUiReducer.initial()
        assertEquals(idle, VodSearchUiReducer.reduce(idle, VodSearchEvent.Submit("   ", 1L)))

        val loading = VodSearchUiReducer.reduce(idle, VodSearchEvent.Submit(" 指环王 ", 1L))
        assertEquals(VodSearchViewState.FIRST_LOADING, loading.view)
        assertEquals("指环王", loading.query)
        assertEquals(1L, loading.generation)
    }

    @Test
    fun `search handles results paging dedupe partial tail retry and empty state`() {
        var s = VodSearchUiReducer.reduce(VodSearchUiReducer.initial(), VodSearchEvent.Submit("人", 1L))
        s = VodSearchUiReducer.reduce(
            s,
            VodSearchEvent.PageLoaded(
                1L,
                VodSearchPageResult.Success(1, listOf(work("a"), work("b")), hasMore = true, totalCount = 30),
            ),
        )
        assertEquals(VodSearchViewState.RESULTS, s.view)
        assertEquals(2, s.works.size)
        assertEquals(30, s.totalCount)
        assertEquals(2, VodSearchUiReducer.nextPageToLoad(s))

        // 第 2 页失败保留已有结果并切到尾部局部重试态
        s = VodSearchUiReducer.reduce(s, VodSearchEvent.LoadNextStarted(1L, 2))
        s = VodSearchUiReducer.reduce(
            s,
            VodSearchEvent.PageLoaded(1L, VodSearchPageResult.PageError(2, VodLoadError.NETWORK)),
        )
        assertEquals(VodSearchViewState.PARTIAL_RETRY, s.view)
        assertEquals(2, s.works.size)
        assertEquals(2, s.retryPage)

        // 重试第 2 页成功，跨页去重并保留总结果数
        s = VodSearchUiReducer.reduce(s, VodSearchEvent.LoadNextStarted(1L, 2))
        s = VodSearchUiReducer.reduce(
            s,
            VodSearchEvent.PageLoaded(
                1L,
                VodSearchPageResult.Success(2, listOf(work("b"), work("c")), hasMore = false, totalCount = null),
            ),
        )
        assertEquals(VodSearchViewState.RESULTS, s.view)
        assertEquals(listOf("a", "b", "c"), s.works.map { it.workId })
        assertEquals(30, s.totalCount)
        assertNull(VodSearchUiReducer.nextPageToLoad(s))

        // 无结果词进入 EMPTY 态且与首屏失败互斥
        val emptyStart = VodSearchUiReducer.reduce(s, VodSearchEvent.Submit("不存在", 2L))
        val emptyEnd = VodSearchUiReducer.reduce(
            emptyStart,
            VodSearchEvent.PageLoaded(2L, VodSearchPageResult.Success(1, emptyList(), hasMore = false, totalCount = 0)),
        )
        assertEquals(VodSearchViewState.EMPTY, emptyEnd.view)
        assertTrue(emptyEnd.works.isEmpty())
        assertFalse(emptyEnd.hasMore)
    }

    @Test
    fun `stale generation search response is discarded after switching query or clearing`() {
        val q1 = VodSearchUiReducer.reduce(VodSearchUiReducer.initial(), VodSearchEvent.Submit("甲", 1L))
        val q2 = VodSearchUiReducer.reduce(q1, VodSearchEvent.Submit("乙", 2L))
        val afterStale = VodSearchUiReducer.reduce(
            q2,
            VodSearchEvent.PageLoaded(1L, VodSearchPageResult.Success(1, listOf(work("old")), hasMore = false)),
        )
        assertEquals(q2, afterStale)
        assertTrue(afterStale.works.isEmpty())

        val cleared = VodSearchUiReducer.reduce(q2, VodSearchEvent.Clear)
        assertEquals(VodSearchViewState.IDLE, cleared.view)
        val afterClearStale = VodSearchUiReducer.reduce(
            cleared,
            VodSearchEvent.PageLoaded(2L, VodSearchPageResult.Success(1, listOf(work("late")), hasMore = false)),
        )
        assertEquals(VodSearchViewState.IDLE, afterClearStale.view)
    }

    @Test
    fun `history policy normalizes dedupes promotes newest caps size removes single and clears`() {
        var list = emptyList<String>()
        list = VodSearchHistoryPolicy.record(list, "   ")
        assertTrue(list.isEmpty())

        list = VodSearchHistoryPolicy.record(list, "指环王", maxSize = 3)
        list = VodSearchHistoryPolicy.record(list, "隐瞒", maxSize = 3)
        list = VodSearchHistoryPolicy.record(list, "  指环王  ", maxSize = 3)
        assertEquals(listOf("指环王", "隐瞒"), list)

        list = VodSearchHistoryPolicy.record(list, "动漫", maxSize = 3)
        list = VodSearchHistoryPolicy.record(list, "科幻", maxSize = 3)
        assertEquals(listOf("科幻", "动漫", "指环王"), list)

        list = VodSearchHistoryPolicy.remove(list, "动漫")
        assertEquals(listOf("科幻", "指环王"), list)

        assertTrue(VodSearchHistoryPolicy.clear().isEmpty())
    }
}
