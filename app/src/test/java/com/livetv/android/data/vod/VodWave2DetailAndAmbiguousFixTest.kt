package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodCrossSiteCandidate
import com.livetv.android.domain.vod.VodCrossSiteMatcher
import com.livetv.android.domain.vod.VodCrossSiteMediaType
import com.livetv.android.domain.vod.VodCrossSiteRequest
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodMatchStatus
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodSourceGroup
import com.livetv.android.domain.vod.VodTraceRecorder
import com.livetv.android.domain.vod.VodTraceContext
import com.livetv.android.domain.vod.VodTraceEvent
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.ui.vod.VodPlaybackCoordinator
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wave 2 纯 JVM 回归单测：覆盖 detailCode 透传、empty_source 三分、episode_not_found 与单侧空 area 消歧。 */
class VodWave2DetailAndAmbiguousFixTest {

    private fun resolveWithTrace(
        resolver: VodWorkCandidateResolver,
        request: VodWorkLookupRequest,
        sessionId: String,
        generation: Int,
    ): List<VodTraceEvent> {
        val done = CountDownLatch(1)
        resolver.resolveProgressive(
            request = request,
            onCandidateReady = { _, _ -> },
            onAllCompleted = { done.countDown() },
            generation = generation.toLong(),
            trace = VodTraceContext(sessionId, generation),
        )
        assertTrue(done.await(2, TimeUnit.SECONDS))
        return VodTraceRecorder.snapshot().first { it.sessionId == sessionId }.events
    }

    @Test
    fun `matcher merges single-sided blank area into EXACT_MATCH but keeps distinct non-blank areas AMBIGUOUS`() {
        val req = VodCrossSiteRequest(
            title = "三体",
            year = 2023,
            mediaType = VodCrossSiteMediaType.SERIES,
            season = 1,
        )
        val withArea = VodCrossSiteCandidate(
            siteKey = "ikanbot",
            workId = "1",
            title = "三体",
            year = 2023,
            mediaType = VodCrossSiteMediaType.SERIES,
            area = "中国大陆",
            payload = "1",
        )
        val blankArea = withArea.copy(workId = "2", area = "")
        val merged = VodCrossSiteMatcher.match(req, listOf(blankArea, withArea))
        assertEquals(VodMatchStatus.EXACT_MATCH, merged.status)
        assertEquals(2, merged.selectedSources.size)
        // 非空 area 优先排在首位
        assertEquals("1", merged.selectedSources.first().workId)

        val usArea = withArea.copy(workId = "3", area = "美国")
        val ambiguous = VodCrossSiteMatcher.match(req, listOf(withArea, usArea))
        assertEquals(VodMatchStatus.AMBIGUOUS, ambiguous.status)
    }

    @Test
    fun `resolver propagates detailCode and distinguishes season_not_found vs empty_source_unavailable`() {
        fun singleSiteLoader(
            detailResult: VodDetailResult,
            cardTitle: String = "测试剧",
        ): VodCatalogLoader = object : VodCatalogLoader {
            override fun loadPage(categoryId: String, page: Int): VodPageResult =
                VodPageResult.PageError(page, VodLoadError.PARSE)

            override fun searchPage(query: String, page: Int): VodSearchPageResult =
                VodSearchPageResult.Success(
                    page = 1,
                    works = listOf(
                        VodWorkSummary(
                            siteKey = "ikanbot",
                            workId = "100",
                            categoryId = "tv",
                            title = cardTitle,
                            posterUrl = "",
                            detailPageUrl = "https://ikanbot.example.test/play/100",
                            year = 2024,
                        ),
                    ),
                    hasMore = false,
                )

            override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult = detailResult
        }

        // 1. detailCode 透传
        VodTraceRecorder.clear()
        val sid1 = VodTraceRecorder.beginSession(generation = 1)
        val r1 = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { singleSiteLoader(VodDetailResult.Failure(VodLoadError.PARSE, "detail_missing_e_token")) },
        )
        val events1 = resolveWithTrace(
            r1,
            VodWorkLookupRequest("测试剧", year = 2024, mediaType = "tv", seasonNumber = 1, episodeNumber = 1, workId = "w1"),
            sid1,
            1,
        )
        assertTrue(events1.any { it.droppedReason == "detail_missing_e_token" })

        // 2. empty_source_unavailable
        VodTraceRecorder.clear()
        val sid2 = VodTraceRecorder.beginSession(generation = 2)
        val unavailableDetail = VodWorkDetail(
            siteKey = "ikanbot",
            workId = "100",
            title = "测试剧",
            posterUrl = "",
            synopsis = "",
            sourcesState = VodAsyncSourcesState.Loaded(
                listOf(
                    VodSourceGroup(
                        sourceId = "s1",
                        providerId = "ikanbot",
                        displayName = "线路1",
                        availability = VodSourceAvailability.UNAVAILABLE,
                        episodes = emptyList(),
                    ),
                ),
            ),
        )
        val r2 = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { singleSiteLoader(VodDetailResult.Success(unavailableDetail)) },
        )
        val events2 = resolveWithTrace(
            r2,
            VodWorkLookupRequest("测试剧", year = 2024, mediaType = "tv", seasonNumber = 1, episodeNumber = 1, workId = "w2"),
            sid2,
            2,
        )
        assertTrue(events2.any { it.droppedReason == "empty_source_unavailable" })

        // 3. season_not_found（详情只有 S1，但请求 S2）
        VodTraceRecorder.clear()
        val sid3 = VodTraceRecorder.beginSession(generation = 3)
        val s1OnlyDetail = VodWorkDetail(
            siteKey = "ikanbot",
            workId = "100",
            title = "测试剧",
            posterUrl = "",
            synopsis = "",
            seasons = listOf(
                VodSeason(
                    seasonNumber = 1,
                    title = "第 1 季",
                    episodes = listOf(VodEpisode("第 1 集", VodEpisodeRef("ikanbot", "100", "s1", "e1", null))),
                ),
            ),
        )
        val r3 = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { singleSiteLoader(VodDetailResult.Success(s1OnlyDetail), cardTitle = "测试剧 第2季") },
        )
        val events3 = resolveWithTrace(
            r3,
            VodWorkLookupRequest("测试剧", year = 2024, mediaType = "tv", seasonNumber = 2, episodeNumber = 1, workId = "w3"),
            sid3,
            3,
        )
        assertTrue(events3.any { it.droppedReason == "season_not_found" })
    }

    @Test
    fun `metadataTraceReason distinguishes episode_not_found from metadata_empty`() {
        assertEquals(
            "episode_not_found",
            VodPlaybackCoordinator.metadataTraceReason(
                candidateCount = 0,
                failedSiteCount = 0,
                isComplete = true,
                cacheHit = false,
                hasOtherEpisodes = true,
            ),
        )
        assertEquals(
            "metadata_empty",
            VodPlaybackCoordinator.metadataTraceReason(
                candidateCount = 0,
                failedSiteCount = 0,
                isComplete = true,
                cacheHit = false,
                hasOtherEpisodes = false,
            ),
        )
    }
}
