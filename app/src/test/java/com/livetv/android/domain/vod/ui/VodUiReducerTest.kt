package com.livetv.android.domain.vod.ui

import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.VodCatalogSnapshot
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P5-1 纯 JVM 归约器测试（入口/L1/L2/L3/播完/文案）。
 * 全部使用脱敏合成 Fixture，零 Android、零真机、零网络。
 */
class VodUiReducerTest {

    private fun work(id: String) = VodWorkSummary(
        siteKey = "site-a",
        workId = id,
        categoryId = "cat",
        title = "title-$id",
        posterUrl = "https://img.example.test/$id.jpg",
        detailPageUrl = "https://site.example.test/detail/$id.html",
    )

    private fun ref(episode: String, source: String = "src-1") = VodEpisodeRef(
        siteKey = "site-a",
        workId = "w1",
        sourceId = source,
        episodeId = episode,
        playPageUrl = "https://site.example.test/play/$episode.html",
    )

    private fun snapshot(
        works: List<VodWorkSummary> = emptyList(),
        loadedPages: Set<Int> = emptySet(),
        hasMore: Boolean = false,
        failed: Map<Int, VodLoadError> = emptyMap(),
    ) = VodCatalogSnapshot(
        siteKey = "site-a",
        categoryId = "cat",
        loadedPages = loadedPages,
        orderedWorks = works,
        hasMore = hasMore,
        failedPages = failed,
        loadGeneration = 1L,
    )

    // ------------------------------------------------------------------
    // 1. 入口隐藏策略
    // ------------------------------------------------------------------
    @Test
    fun `entry stays hidden without validated profile or explicit opt in`() {
        assertEquals(VodEntryVisibility.HIDDEN, VodEntryVisibilityPolicy.resolve(false, false))
        assertEquals(VodEntryVisibility.HIDDEN, VodEntryVisibilityPolicy.resolve(true, false))
        assertEquals(VodEntryVisibility.HIDDEN, VodEntryVisibilityPolicy.resolve(false, true))
        assertEquals(VodEntryVisibility.VISIBLE, VodEntryVisibilityPolicy.resolve(true, true))
        assertEquals(VodEntryVisibility.HIDDEN, VodEntryVisibilityPolicy.resolveProduction())
    }

    // ------------------------------------------------------------------
    // 2. L1 五态完整流转与边界
    // ------------------------------------------------------------------
    @Test
    fun `L1 first loading when no snapshot and home in flight`() {
        val state = VodCatalogUiReducer.reduce(VodCatalogUiInput(null, setOf(1)))
        assertEquals(VodCatalogViewState.FIRST_LOADING, state.view)
        assertTrue(state.works.isEmpty())
    }

    @Test
    fun `L1 first page error is full page error with retry and not empty`() {
        val state = VodCatalogUiReducer.reduce(
            VodCatalogUiInput(snapshot(failed = mapOf(1 to VodLoadError.NETWORK)), setOf(1)),
        )
        assertEquals(VodCatalogViewState.FIRST_PAGE_ERROR, state.view)
        assertEquals(VodLoadError.NETWORK, state.loadError)
        assertFalse(state.works.isNotEmpty())
    }

    @Test
    fun `L1 empty directory only when home loaded success no works no more no failure`() {
        val state = VodCatalogUiReducer.reduce(VodCatalogUiInput(snapshot(loadedPages = setOf(1))))
        assertEquals(VodCatalogViewState.EMPTY, state.view)
    }

    @Test
    fun `L1 list with has more and end reached`() {
        val more = VodCatalogUiReducer.reduce(
            VodCatalogUiInput(snapshot(works = listOf(work("a")), loadedPages = setOf(1), hasMore = true)),
        )
        assertEquals(VodCatalogViewState.LIST, more.view)
        assertTrue(more.hasMore)
        val end = VodCatalogUiReducer.reduce(
            VodCatalogUiInput(snapshot(works = listOf(work("a")), loadedPages = setOf(1, 2))),
        )
        assertEquals(VodCatalogViewState.LIST, end.view)
        assertFalse(end.hasMore)
    }

    @Test
    fun `L1 partial page failure keeps list and marks tail retry only non home`() {
        val state = VodCatalogUiReducer.reduce(
            VodCatalogUiInput(
                snapshot(
                    works = listOf(work("a"), work("b")),
                    loadedPages = setOf(1, 3),
                    failed = mapOf(2 to VodLoadError.TIMEOUT),
                ),
            ),
        )
        assertEquals(VodCatalogViewState.PARTIAL_RETRY, state.view)
        assertEquals(2, state.works.size)
        assertEquals(setOf(2), state.retryPages)
        assertFalse(state.refreshFailed)
    }

    @Test
    fun `L1 home refresh failure on existing list keeps list with non blocking hint not tail retry`() {
        val state = VodCatalogUiReducer.reduce(
            VodCatalogUiInput(
                snapshot(
                    works = listOf(work("a")),
                    loadedPages = setOf(1, 2),
                    hasMore = true,
                    failed = mapOf(1 to VodLoadError.UPSTREAM),
                ),
            ),
        )
        assertEquals(VodCatalogViewState.LIST, state.view)
        assertTrue(state.refreshFailed)
        assertTrue(state.retryPages.isEmpty())
        assertEquals(1, state.works.size)
    }

    @Test
    fun `L1 first page failure and empty directory are mutually exclusive`() {
        val failed = VodCatalogUiReducer.reduce(
            VodCatalogUiInput(snapshot(failed = mapOf(1 to VodLoadError.PARSE)), setOf(1)),
        )
        val empty = VodCatalogUiReducer.reduce(VodCatalogUiInput(snapshot(loadedPages = setOf(1))))
        assertEquals(VodCatalogViewState.FIRST_PAGE_ERROR, failed.view)
        assertEquals(VodCatalogViewState.EMPTY, empty.view)
        assertNotEqualsView(failed.view, empty.view)
    }

    private fun assertNotEqualsView(a: VodCatalogViewState, b: VodCatalogViewState) {
        assertFalse("首屏失败与空目录必须互斥", a == b)
    }

    // ------------------------------------------------------------------
    // 3. L2 详情失败与重试 / 选集切换
    // ------------------------------------------------------------------
    private fun detail(episodes: List<VodEpisode>) = VodWorkDetail(
        siteKey = "site-a",
        workId = "w1",
        title = "作品一",
        posterUrl = "https://img.example.test/w1.jpg",
        synopsis = "简介",
        seasons = if (episodes.isEmpty()) {
            emptyList()
        } else {
            listOf(com.livetv.android.domain.vod.VodSeason(1, "第 1 季", episodes = episodes))
        },
    )

    @Test
    fun `L2 same work refresh failure keeps detail view with non blocking hint`() {
        val loaded = VodDetailUiReducer.reduce(
            VodDetailUiReducer.initial(),
            VodDetailEvent.SwitchWork("w1", 5L),
        )
        val content = VodDetailUiReducer.reduce(
            loaded,
            VodDetailEvent.DetailResult("w1", 5L, VodDetailResult.Success(detail(listOf(VodEpisode("第1集", ref("e1")))))),
        )
        assertEquals(VodDetailViewState.CONTENT, content.view)
        val failed = VodDetailUiReducer.reduce(
            content,
            VodDetailEvent.DetailResult("w1", 5L, VodDetailResult.Failure(VodLoadError.NETWORK)),
        )
        assertEquals(VodDetailViewState.REFRESH_FAILED, failed.view)
        assertEquals("w1", failed.workId)
        assertEquals(content.detail, failed.detail)
    }

    @Test
    fun `L2 switch work immediately clears old detail and identity`() {
        val switched = VodDetailUiReducer.reduce(
            VodDetailUiReducer.initial(),
            VodDetailEvent.SwitchWork("w2", 9L),
        )
        assertEquals("w2", switched.workId)
        assertNull(switched.detail)
        assertEquals(VodDetailViewState.LOADING, switched.view)
        assertEquals(9L, switched.detailGeneration)
    }

    @Test
    fun `L2 stale generation result and wrong work result are discarded`() {
        val switched = VodDetailUiReducer.reduce(
            VodDetailUiReducer.initial(),
            VodDetailEvent.SwitchWork("w1", 7L),
        )
        val stale = VodDetailUiReducer.reduce(
            switched,
            VodDetailEvent.DetailResult("w1", 6L, VodDetailResult.Success(detail(emptyList()))),
        )
        assertEquals(switched, stale)
        val wrongWork = VodDetailUiReducer.reduce(
            switched,
            VodDetailEvent.DetailResult("old", 7L, VodDetailResult.Success(detail(emptyList()))),
        )
        assertEquals(switched, wrongWork)
    }

    @Test
    fun `L2 season switch keeps detail and selects episodes without reorder`() {
        val multiSeasonDetail = VodWorkDetail(
            siteKey = "site-a",
            workId = "w1",
            title = "作品一",
            posterUrl = "https://img.example.test/w1.jpg",
            synopsis = "简介",
            seasons = listOf(
                com.livetv.android.domain.vod.VodSeason(1, "第 1 季", episodes = listOf(VodEpisode("S1E1", ref("a", "s1")))),
                com.livetv.android.domain.vod.VodSeason(2, "第 2 季", episodes = listOf(VodEpisode("S2E1", ref("b", "s2")))),
            ),
        )
        val content = VodDetailUiReducer.reduce(
            VodDetailUiReducer.reduce(VodDetailUiReducer.initial(), VodDetailEvent.SwitchWork("w1", 1L)),
            VodDetailEvent.DetailResult("w1", 1L, VodDetailResult.Success(multiSeasonDetail)),
        )
        val grouped = VodDetailUiReducer.reduce(content, VodDetailEvent.SelectSeason(2))
        assertEquals(content.detail, grouped.detail)
        assertEquals(1, VodDetailUiReducer.visibleEpisodes(grouped).size)
        assertEquals("S2E1", VodDetailUiReducer.visibleEpisodes(grouped)[0].title)
        val selected = VodDetailUiReducer.reduce(grouped, VodDetailEvent.SelectEpisode(ref("b", "s2")))
        assertEquals("b", selected.selectedRef?.episodeId)
    }

    // ------------------------------------------------------------------
    // 4. L3 播控状态映射与播完态 / 首帧分离 / 世代丢弃
    // ------------------------------------------------------------------
    @Test
    fun `L3 ready does not clear first screen mask until first frame`() {
        var s = VodPlaybackUiReducer.initial(11L)
        s = VodPlaybackUiReducer.reduce(s, VodPlaybackEvent.Ready(11L))
        assertTrue(s.readyRecorded)
        assertFalse(s.firstFrameShown)
        assertEquals(VodPlaybackViewState.LOADING, s.view)
        s = VodPlaybackUiReducer.reduce(s, VodPlaybackEvent.FirstFrame(11L))
        assertTrue(s.firstFrameShown)
        assertEquals(VodPlaybackViewState.PLAYING, s.view)
    }

    @Test
    fun `L3 buffering after first frame is light rebuffering and recovers to playing on ready`() {
        var s = VodPlaybackUiReducer.initial(2L)
        s = VodPlaybackUiReducer.reduce(s, VodPlaybackEvent.FirstFrame(2L))
        s = VodPlaybackUiReducer.reduce(s, VodPlaybackEvent.Buffering(2L))
        assertEquals(VodPlaybackViewState.REBUFFERING, s.view)
        s = VodPlaybackUiReducer.reduce(s, VodPlaybackEvent.Ready(2L))
        assertEquals(VodPlaybackViewState.PLAYING, s.view)
    }

    @Test
    fun `L3 stale session events are discarded and do not clear new session mask`() {
        val fresh = VodPlaybackUiReducer.initial(20L)
        val staleFirstFrame = VodPlaybackUiReducer.reduce(fresh, VodPlaybackEvent.FirstFrame(19L))
        assertEquals(fresh, staleFirstFrame)
        val staleReady = VodPlaybackUiReducer.reduce(fresh, VodPlaybackEvent.Ready(19L))
        assertEquals(fresh, staleReady)
        val staleEnded = VodPlaybackUiReducer.reduce(fresh, VodPlaybackEvent.Ended(19L))
        assertEquals(fresh, staleEnded)
    }

    @Test
    fun `L3 unknown duration disables seek and clamps known duration`() {
        var s = VodPlaybackUiReducer.initial(3L)
        s = VodPlaybackUiReducer.reduce(s, VodPlaybackEvent.Progress(3L, 0L, null))
        assertFalse(s.seekEnabled)
        assertNull(VodPlaybackUiReducer.clampSeek(500L, null))
        s = VodPlaybackUiReducer.reduce(s, VodPlaybackEvent.Progress(3L, 0L, 1000L))
        assertTrue(s.seekEnabled)
        assertEquals(1000L, VodPlaybackUiReducer.clampSeek(5000L, 1000L))
        assertEquals(0L, VodPlaybackUiReducer.clampSeek(-5L, 1000L))
    }

    @Test
    fun `L3 fatal maps read only error and ended never enters error`() {
        var s = VodPlaybackUiReducer.initial(4L)
        s = VodPlaybackUiReducer.reduce(s, VodPlaybackEvent.Fatal(4L, StreamResolveError.HTTP_RATE_LIMITED))
        assertEquals(VodPlaybackViewState.FATAL, s.view)
        assertEquals(StreamResolveError.HTTP_RATE_LIMITED, s.fatalError)
        s = VodPlaybackUiReducer.reduce(s, VodPlaybackEvent.Ended(4L))
        assertEquals(VodPlaybackViewState.ENDED, s.view)
    }

    @Test
    fun `ended actions offer next only when next exists and never auto advance`() {
        assertEquals(
            listOf(VodEndedAction.NEXT_EPISODE, VodEndedAction.REPLAY, VodEndedAction.BACK),
            VodEndedPolicy.actions(true),
        )
        assertEquals(
            listOf(VodEndedAction.REPLAY, VodEndedAction.BACK),
            VodEndedPolicy.actions(false),
        )
        assertFalse(VodEndedPolicy.neverAutoAdvance())
    }

    // ------------------------------------------------------------------
    // 7. 重试弱提示与致命错误文案映射
    // ------------------------------------------------------------------
    @Test
    fun `retry hint is non blocking and fatal texts are readable by error kind`() {
        assertTrue(VodRetryTextPolicy.retryingHint().isNotBlank())
        val rateLimited = VodRetryTextPolicy.textFor(StreamResolveError.HTTP_RATE_LIMITED)
        val noLine = VodRetryTextPolicy.textFor(StreamResolveError.UNSUPPORTED_SOURCE)
        val parse = VodRetryTextPolicy.textFor(StreamResolveError.PARSE_ERROR)
        assertFalse(rateLimited == noLine)
        assertFalse(noLine == parse)
        assertTrue(VodRetryTextPolicy.textFor(null).isNotBlank())
    }

    // ------------------------------------------------------------------
    // 8. L3 播中抽屉互斥 / 高亮 / 控制层显隐 / 零死按钮
    // ------------------------------------------------------------------
    @Test
    fun `episode and line drawers are mutually exclusive and highlight current selection`() {
        var state = VodPlaybackUiReducer.initial(3L)
        assertFalse(VodPlaybackUiReducer.isDrawerOpen(state))

        state = VodPlaybackUiReducer.reduce(state, VodPlaybackEvent.OpenEpisodeDrawer(3L, 5))
        assertTrue(state.episodeDrawerOpen)
        assertFalse(state.lineDrawerOpen)
        assertEquals(5, state.activeEpisodeIndex)
        assertFalse(state.controlsVisible)
        assertTrue(VodPlaybackUiReducer.isDrawerOpen(state))

        // 打开线路抽屉自动关闭选集抽屉（互斥），并更新线路高亮
        state = VodPlaybackUiReducer.reduce(state, VodPlaybackEvent.OpenLineDrawer(3L, 2))
        assertTrue(state.lineDrawerOpen)
        assertFalse(state.episodeDrawerOpen)
        assertEquals(2, state.activeLineIndex)

        // 关闭抽屉恢复控制层
        state = VodPlaybackUiReducer.reduce(state, VodPlaybackEvent.CloseDrawers(3L))
        assertFalse(VodPlaybackUiReducer.isDrawerOpen(state))
        assertTrue(state.controlsVisible)
    }

    @Test
    fun `stale generation drawer event is dropped without changing drawer state`() {
        var state = VodPlaybackUiReducer.initial(1L)
        state = VodPlaybackUiReducer.reduce(state, VodPlaybackEvent.OpenEpisodeDrawer(1L, 0))
        // 旧会话世代的关抽屉事件必须丢弃，不得影响当前抽屉
        val stale = VodPlaybackUiReducer.reduce(state, VodPlaybackEvent.CloseDrawers(0L))
        assertTrue(stale.episodeDrawerOpen)
        assertEquals(0, stale.activeEpisodeIndex)
    }

    @Test
    fun `drawer entries hide when single episode or single line to avoid dead buttons`() {
        assertTrue(VodPlaybackUiReducer.episodeEntryVisible(24))
        assertFalse(VodPlaybackUiReducer.episodeEntryVisible(1))
        assertFalse(VodPlaybackUiReducer.episodeEntryVisible(0))
        assertTrue(VodPlaybackUiReducer.lineEntryVisible(5))
        assertFalse(VodPlaybackUiReducer.lineEntryVisible(1))
        assertFalse(VodPlaybackUiReducer.lineEntryVisible(0))
    }

    @Test
    fun `back with line drawer open dismisses line drawer only`() {
        val lineDismiss = VodBackStackPolicy.resolve(
            VodBackLayer.L3_PLAYER,
            episodePanelOpen = false,
            controlLayerOpen = false,
            ended = false,
            linePanelOpen = true,
        )
        assertEquals(VodBackAction.DISMISS_LINE_PANEL, lineDismiss.action)

        val episodeDismiss = VodBackStackPolicy.resolve(
            VodBackLayer.L3_PLAYER,
            episodePanelOpen = true,
            controlLayerOpen = false,
            ended = false,
            linePanelOpen = false,
        )
        assertEquals(VodBackAction.DISMISS_EPISODE_PANEL, episodeDismiss.action)

        val endedExit = VodBackStackPolicy.resolve(
            VodBackLayer.L3_PLAYER,
            episodePanelOpen = false,
            controlLayerOpen = false,
            ended = true,
            linePanelOpen = false,
        )
        assertEquals(VodBackAction.EXIT_PLAYER_TO_DETAIL, endedExit.action)
    }

    // ------------------------------------------------------------------
    // 9. L3 锁屏防误触、返回拦截优先级与手势互斥
    // ------------------------------------------------------------------
    @Test
    fun `screen lock hides controls and drawers blocks gestures and intercepts back before drawers`() {
        var s = VodPlaybackUiReducer.initial(5L)
        s = VodPlaybackUiReducer.reduce(s, VodPlaybackEvent.OpenEpisodeDrawer(5L, 1))
        assertTrue(s.episodeDrawerOpen)

        // 锁定屏幕：立即关闭抽屉、隐藏顶底栏，保留解锁按钮可见
        s = VodPlaybackUiReducer.reduce(s, VodPlaybackEvent.ToggleScreenLock(5L))
        assertTrue(s.screenLocked)
        assertFalse(s.controlsVisible)
        assertFalse(s.episodeDrawerOpen)
        assertTrue(s.lockButtonVisible)

        // 锁定态屏蔽开抽屉与展开顶底栏
        val triedDrawer = VodPlaybackUiReducer.reduce(s, VodPlaybackEvent.OpenLineDrawer(5L, 0))
        assertFalse(triedDrawer.lineDrawerOpen)
        val triedControls = VodPlaybackUiReducer.reduce(s, VodPlaybackEvent.ControlsVisibility(5L, true))
        assertFalse(triedControls.controlsVisible)

        // 锁定态单击仅切换解锁钮显隐
        s = VodPlaybackUiReducer.reduce(s, VodPlaybackEvent.SingleTapWhileLocked(5L))
        assertFalse(s.lockButtonVisible)
        s = VodPlaybackUiReducer.reduce(s, VodPlaybackEvent.SingleTapWhileLocked(5L))
        assertTrue(s.lockButtonVisible)

        // 返回键优先级：锁屏拦截 > 关抽屉 > 退回详情
        val blockedBack = VodBackStackPolicy.resolve(
            VodBackLayer.L3_PLAYER,
            episodePanelOpen = true,
            controlLayerOpen = true,
            ended = false,
            linePanelOpen = false,
            screenLocked = true,
        )
        assertEquals(VodBackAction.BLOCKED_BY_LOCK, blockedBack.action)

        // 锁屏手势互斥：拦截双击/Seek/亮度/音量，单击仅用于切换解锁钮
        assertTrue(VodMobileGesturePolicy.isBlockedByLock(true, VodMobileGesture.DOUBLE_TAP))
        assertTrue(VodMobileGesturePolicy.isBlockedByLock(true, VodMobileGesture.BRIGHTNESS_SWIPE))
        assertTrue(VodMobileGesturePolicy.isBlockedByLock(true, VodMobileGesture.VOLUME_SWIPE))
        assertTrue(VodMobileGesturePolicy.isBlockedByLock(true, VodMobileGesture.SEEK_DRAG))
        assertFalse(VodMobileGesturePolicy.isBlockedByLock(true, VodMobileGesture.SINGLE_TAP))
        assertTrue(VodMobileGesturePolicy.tapOnlyTogglesUnlock(true, VodMobileGesture.SINGLE_TAP))

        // 解锁后恢复控制层与锁屏钮
        s = VodPlaybackUiReducer.reduce(s, VodPlaybackEvent.ToggleScreenLock(5L))
        assertFalse(s.screenLocked)
        assertTrue(s.controlsVisible)
        assertTrue(s.lockButtonVisible)
    }
}
