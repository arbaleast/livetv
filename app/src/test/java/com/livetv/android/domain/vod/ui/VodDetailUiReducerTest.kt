package com.livetv.android.domain.vod.ui

import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** L2 渐进加载中间态、增量合并与失败保留的纯 JVM 归约测试。 */
class VodDetailUiReducerTest {

    private fun summary(
        id: String = "w1",
        title: String = "摘要片名",
        poster: String = "https://img.example.test/$id.jpg",
    ) = VodWorkSummary(
        siteKey = "tmdb",
        workId = id,
        categoryId = "tv",
        title = title,
        posterUrl = poster,
        detailPageUrl = "",
        year = 2024,
        area = "中国大陆",
        tmdbRating = 8.2,
        doubanRating = 7.9,
    )

    private fun detail(
        id: String = "w1",
        title: String = "详情片名",
        synopsis: String = "详情简介",
    ) = VodWorkDetail(
        siteKey = "tmdb",
        workId = id,
        title = title,
        posterUrl = "https://img.example.test/detail-$id.jpg",
        synopsis = synopsis,
        seasons = listOf(
            VodSeason(
                seasonNumber = 1,
                title = "第 1 季",
                episodes = listOf(
                    VodEpisode(
                        title = "第 1 集",
                        ref = VodEpisodeRef(
                            siteKey = "tmdb",
                            workId = id,
                            sourceId = "s1",
                            episodeId = "s1e1",
                            playPageUrl = null,
                            providerId = "tmdb",
                        ),
                    ),
                ),
            ),
        ),
    )

    @Test
    fun `switch work with summary enters progressive state without full screen loading`() {
        val state = VodDetailUiReducer.reduce(
            VodDetailUiReducer.initial(),
            VodDetailEvent.SwitchWork("w1", 1L, summary()),
        )
        assertEquals(VodDetailViewState.PROGRESSIVE_LOADING, state.view)
        assertEquals("w1", state.workId)
        assertNull(state.detail)
        assertEquals("摘要片名", state.summary?.title)
        assertTrue(state.refreshing)
    }

    @Test
    fun `summary ready keeps renderable content while remote is pending`() {
        val switched = VodDetailUiReducer.reduce(
            VodDetailUiReducer.initial(),
            VodDetailEvent.SwitchWork("w1", 1L),
        )
        val state = VodDetailUiReducer.reduce(
            switched,
            VodDetailEvent.SummaryReady("w1", 1L, summary(), refreshing = true),
        )
        assertEquals(VodDetailViewState.PROGRESSIVE_LOADING, state.view)
        assertEquals("摘要片名", state.summary?.title)
        assertTrue(state.refreshing)
    }

    @Test
    fun `incremental detail with refreshing keeps progressive state and then content`() {
        val initial = VodDetailUiReducer.reduce(
            VodDetailUiReducer.initial(),
            VodDetailEvent.SwitchWork("w1", 1L, summary()),
        )
        val progressive = VodDetailUiReducer.reduce(
            initial,
            VodDetailEvent.DetailResult("w1", 1L, VodDetailResult.Success(detail()), refreshing = true),
        )
        assertEquals(VodDetailViewState.PROGRESSIVE_LOADING, progressive.view)
        assertEquals("详情简介", progressive.detail?.synopsis)
        assertEquals("摘要片名", progressive.summary?.title)
        assertTrue(progressive.refreshing)

        val content = VodDetailUiReducer.reduce(
            progressive,
            VodDetailEvent.DetailResult("w1", 1L, VodDetailResult.Success(detail()), refreshing = false),
        )
        assertEquals(VodDetailViewState.CONTENT, content.view)
        assertFalse(content.refreshing)
        assertEquals("详情片名", content.detail?.title)
    }

    @Test
    fun `failure with summary preserves content and converges loading indicator`() {
        val initial = VodDetailUiReducer.reduce(
            VodDetailUiReducer.initial(),
            VodDetailEvent.SwitchWork("w1", 1L, summary()),
        )
        val failed = VodDetailUiReducer.reduce(
            initial,
            VodDetailEvent.DetailResult("w1", 1L, VodDetailResult.Failure(VodLoadError.NETWORK)),
        )
        assertEquals(VodDetailViewState.REFRESH_FAILED, failed.view)
        assertEquals("摘要片名", failed.summary?.title)
        assertFalse(failed.refreshing)
    }

    @Test
    fun `failure with loaded detail preserves detail`() {
        val content = VodDetailUiReducer.reduce(
            VodDetailUiReducer.reduce(
                VodDetailUiReducer.initial(),
                VodDetailEvent.SwitchWork("w1", 1L, summary()),
            ),
            VodDetailEvent.DetailResult("w1", 1L, VodDetailResult.Success(detail()), refreshing = false),
        )
        val failed = VodDetailUiReducer.reduce(
            content,
            VodDetailEvent.DetailResult("w1", 1L, VodDetailResult.Failure(VodLoadError.TIMEOUT)),
        )
        assertEquals(VodDetailViewState.REFRESH_FAILED, failed.view)
        assertEquals(content.detail, failed.detail)
    }

    @Test
    fun `failure with no summary and no cache enters retryable failure`() {
        val switched = VodDetailUiReducer.reduce(
            VodDetailUiReducer.initial(),
            VodDetailEvent.SwitchWork("w1", 1L),
        )
        val failed = VodDetailUiReducer.reduce(
            switched,
            VodDetailEvent.DetailResult("w1", 1L, VodDetailResult.Failure(VodLoadError.NETWORK)),
        )
        assertEquals(VodDetailViewState.FAILURE, failed.view)
        assertNull(failed.detail)
        assertNull(failed.summary)
        assertFalse(failed.refreshing)
    }

    @Test
    fun `stale generation and wrong work events are discarded`() {
        val current = VodDetailUiReducer.reduce(
            VodDetailUiReducer.initial(),
            VodDetailEvent.SwitchWork("w1", 2L, summary()),
        )
        val staleSummary = VodDetailUiReducer.reduce(
            current,
            VodDetailEvent.SummaryReady("w1", 1L, summary(title = "旧摘要")),
        )
        assertEquals(current, staleSummary)
        val staleDetail = VodDetailUiReducer.reduce(
            current,
            VodDetailEvent.DetailResult("w1", 1L, VodDetailResult.Success(detail(title = "旧详情"))),
        )
        assertEquals(current, staleDetail)
        val wrongWork = VodDetailUiReducer.reduce(
            current,
            VodDetailEvent.DetailResult("w2", 2L, VodDetailResult.Success(detail(title = "别的作品"))),
        )
        assertEquals(current, wrongWork)
    }
}
