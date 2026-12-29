package com.livetv.android.domain.vod.ui

import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodWorkSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 搜索页初始关键词、静默回填、改词取消与历史去重的纯 JVM 单测。 */
class VodSearchInitialQueryPolicyTest {

    private fun work(id: String) = VodWorkSummary(
        siteKey = "xingfan",
        workId = id,
        categoryId = "dongman",
        title = "样例-$id",
        posterUrl = "https://post.example.test/$id.jpg",
        detailPageUrl = "https://www.xingfan.cc/dongman/$id/",
    )

    private fun pageLoaded(id: String) = VodSearchPageResult.Success(
        page = 1,
        works = listOf(work(id)),
        hasMore = false,
        totalCount = 1,
    )

    @Test
    fun `restored empty query never falls back to explicit input or history`() {
        val decision = VodSearchInitialQueryPolicy.decide(
            restored = true,
            restoredQuery = "",
            explicitQuery = "三体",
            recentHistory = listOf("流浪地球", "三体"),
        )

        assertEquals("", decision.query)
        assertEquals(VodSearchInitialQuerySource.RESTORED, decision.source)
        assertFalse(decision.shouldSubmit)
        assertFalse(decision.silentFill)
        assertFalse(decision.shouldRecordHistory)
    }

    @Test
    fun `restored missing query key also stays empty`() {
        val decision = VodSearchInitialQueryPolicy.decide(
            restored = true,
            restoredQuery = null,
            explicitQuery = "三体",
            recentHistory = listOf("流浪地球"),
        )

        assertEquals("", decision.query)
        assertFalse(decision.shouldSubmit)
    }

    @Test
    fun `restored non blank query restores and skips duplicate history write`() {
        val history = listOf("三体", "流浪地球")
        val decision = VodSearchInitialQueryPolicy.decide(
            restored = true,
            restoredQuery = " 三体 ",
            explicitQuery = "流浪地球",
            recentHistory = history,
        )

        assertEquals("三体", decision.query)
        assertEquals(VodSearchInitialQuerySource.RESTORED, decision.source)
        assertTrue(decision.shouldSubmit)
        assertTrue(decision.silentFill)
        assertEquals("三体".length, decision.cursorPosition)
        assertFalse(decision.shouldRecordHistory)
        val after = if (decision.shouldRecordHistory) {
            VodSearchHistoryPolicy.record(history, decision.query)
        } else {
            history
        }
        assertEquals(history, after)
    }

    @Test
    fun `first launch explicit query wins over recent history and records once`() {
        val history = listOf("流浪地球", "三体")
        val decision = VodSearchInitialQueryPolicy.decide(
            restored = false,
            restoredQuery = null,
            explicitQuery = "  三体  ",
            recentHistory = history,
        )

        assertEquals("三体", decision.query)
        assertEquals(VodSearchInitialQuerySource.EXPLICIT, decision.source)
        assertTrue(decision.shouldSubmit)
        assertTrue(decision.shouldRecordHistory)
        val after = VodSearchHistoryPolicy.record(history, decision.query)
        assertEquals(listOf("三体", "流浪地球"), after)
    }

    @Test
    fun `first launch blank explicit falls back to recent history without rewriting it`() {
        val history = listOf("流浪地球", "三体")
        val decision = VodSearchInitialQueryPolicy.decide(
            restored = false,
            restoredQuery = null,
            explicitQuery = "   ",
            recentHistory = history,
        )

        assertEquals("流浪地球", decision.query)
        assertEquals(VodSearchInitialQuerySource.RECENT_HISTORY, decision.source)
        assertTrue(decision.shouldSubmit)
        assertFalse(decision.shouldRecordHistory)
        val after = if (decision.shouldRecordHistory) {
            VodSearchHistoryPolicy.record(history, decision.query)
        } else {
            history
        }
        assertEquals(history, after)
    }

    @Test
    fun `first launch without explicit word or history stays idle`() {
        val decision = VodSearchInitialQueryPolicy.decide(
            restored = false,
            restoredQuery = null,
            explicitQuery = "  ",
            recentHistory = listOf(" ", ""),
        )

        assertEquals("", decision.query)
        assertEquals(VodSearchInitialQuerySource.NONE, decision.source)
        assertFalse(decision.shouldSubmit)
        assertFalse(decision.silentFill)
        assertFalse(decision.shouldRecordHistory)
        assertEquals(0, decision.cursorPosition)
    }

    @Test
    fun `silent fill enters loading at end and local suggestions stay idle only`() {
        val decision = VodSearchInitialQueryPolicy.decide(
            restored = false,
            restoredQuery = null,
            explicitQuery = " 流浪地球 ",
            recentHistory = emptyList(),
        )
        assertEquals("流浪地球", decision.query)
        assertTrue(decision.silentFill)
        assertEquals(decision.query.length, decision.cursorPosition)

        val loading = VodSearchUiReducer.reduce(
            VodSearchUiReducer.initial(),
            VodSearchEvent.Submit(decision.query, 1L),
        )
        assertEquals(VodSearchViewState.FIRST_LOADING, loading.view)
        assertFalse(
            VodSearchLocalSuggestPolicy.shouldSuggest(
                view = loading.view,
                historyEditing = false,
                text = decision.query,
            ),
        )
        assertTrue(
            VodSearchLocalSuggestPolicy.shouldSuggest(
                view = VodSearchViewState.IDLE,
                historyEditing = false,
                text = decision.query,
            ),
        )
        assertFalse(
            VodSearchLocalSuggestPolicy.shouldSuggest(
                view = VodSearchViewState.IDLE,
                historyEditing = true,
                text = decision.query,
            ),
        )
        assertFalse(
            VodSearchLocalSuggestPolicy.shouldSuggest(
                view = VodSearchViewState.IDLE,
                historyEditing = false,
                text = "  ",
            ),
        )
    }

    @Test
    fun `changing text during loading or in flight search returns to idle`() {
        assertTrue(
            VodSearchTextEditPolicy.shouldResetToIdle(
                suppressed = false,
                view = VodSearchViewState.FIRST_LOADING,
                hasActiveSearch = true,
            ),
        )
        assertTrue(
            VodSearchTextEditPolicy.shouldResetToIdle(
                suppressed = false,
                view = VodSearchViewState.IDLE,
                hasActiveSearch = true,
            ),
        )
        assertTrue(
            VodSearchTextEditPolicy.shouldResetToIdle(
                suppressed = false,
                view = VodSearchViewState.RESULTS,
                hasActiveSearch = false,
            ),
        )
        assertFalse(
            VodSearchTextEditPolicy.shouldResetToIdle(
                suppressed = true,
                view = VodSearchViewState.FIRST_LOADING,
                hasActiveSearch = true,
            ),
        )
        assertFalse(
            VodSearchTextEditPolicy.shouldResetToIdle(
                suppressed = false,
                view = VodSearchViewState.IDLE,
                hasActiveSearch = false,
            ),
        )
    }

    @Test
    fun `clearing or editing first loading cancels generation and drops late page`() {
        val loading = VodSearchUiReducer.reduce(
            VodSearchUiReducer.initial(),
            VodSearchEvent.Submit("三体", 1L),
        )
        val generation = 2L
        val idle = VodSearchUiReducer.reduce(loading, VodSearchEvent.Clear)
            .copy(generation = generation)

        assertEquals(VodSearchViewState.IDLE, idle.view)
        assertEquals(generation, idle.generation)
        val late = VodSearchUiReducer.reduce(
            idle,
            VodSearchEvent.PageLoaded(1L, pageLoaded("late")),
        )
        assertEquals(idle, late)
        assertTrue(late.works.isEmpty())
    }

    @Test
    fun `auto submitted first back resets to idle and second back finishes`() {
        val loading = VodSearchUiReducer.reduce(
            VodSearchUiReducer.initial(),
            VodSearchEvent.Submit("三体", 1L),
        )
        assertEquals(
            VodSearchBackAction.RESET_RESULTS_TO_IDLE,
            VodSearchBackPolicy.decide(
                historyEditing = false,
                view = loading.view,
                inputText = "三体",
            ),
        )

        val idle = VodSearchUiReducer.reduce(loading, VodSearchEvent.Clear)
            .copy(generation = 2L)
        assertEquals(
            VodSearchBackAction.FINISH_ACTIVITY,
            VodSearchBackPolicy.decide(
                historyEditing = false,
                view = idle.view,
                inputText = "",
            ),
        )
        assertEquals(
            VodSearchBackAction.CLEAR_IDLE_INPUT,
            VodSearchBackPolicy.decide(
                historyEditing = false,
                view = idle.view,
                inputText = "三体",
            ),
        )
    }
}
