package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodEpisodeSourceStatus
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodSourceGroup
import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Wave 3 P2-4：残缺候选快照（failedSites 非空）只允许已命中健康剧集复用；
 * 目标集缺失时必须重新发网补抓，不得把残缺缓存当 isFinal=true。
 */
class VodCandidateCachePartialRefreshTest {

    private class SwitchableLoader(
        private val site: String,
        private val workId: String,
        private val title: String,
        private val episodeCount: Int,
        @Volatile var healthy: Boolean,
    ) : VodCatalogLoader {
        val searchCalls = AtomicInteger(0)

        private val work = VodWorkSummary(
            siteKey = site,
            workId = workId,
            categoryId = "tv",
            title = title,
            posterUrl = "",
            detailPageUrl = "",
            year = 2024,
        )

        private val detail = VodWorkDetail(
            siteKey = site,
            workId = workId,
            title = title,
            posterUrl = "",
            synopsis = "",
            sourcesState = VodAsyncSourcesState.Loaded(
                listOf(
                    VodSourceGroup(
                        sourceId = "s1",
                        providerId = "$site-prov",
                        displayName = "线路",
                        availability = VodSourceAvailability.AVAILABLE,
                        episodes = (1..episodeCount).map { ep ->
                            VodEpisode(
                                title = "第 $ep 集",
                                ref = VodEpisodeRef(
                                    siteKey = site,
                                    workId = workId,
                                    sourceId = "s1",
                                    episodeId = "s1e$ep",
                                    playPageUrl = null,
                                    providerId = "$site-prov",
                                ),
                            )
                        },
                    ),
                ),
            ),
        )

        override fun loadPage(categoryId: String, page: Int): VodPageResult =
            VodPageResult.PageError(page, VodLoadError.UPSTREAM)

        override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult =
            if (healthy) VodDetailResult.Success(detail) else VodDetailResult.Failure(VodLoadError.TIMEOUT)

        override fun searchPage(query: String, page: Int): VodSearchPageResult {
            searchCalls.incrementAndGet()
            if (!healthy) return VodSearchPageResult.PageError(page, VodLoadError.TIMEOUT)
            return VodSearchPageResult.Success(page, listOf(work), hasMore = false, totalCount = 1)
        }
    }

    private fun resolver(
        a: SwitchableLoader,
        b: SwitchableLoader,
    ): VodWorkCandidateResolver = VodWorkCandidateResolver(
        sitePriority = listOf("ikanbot", "ncat22"),
        catalogLoaderProvider = { site ->
            when (site) {
                "ikanbot" -> a
                "ncat22" -> b
                else -> null
            }
        },
        clockMs = { 0L },
    )

    private fun availability(episodes: List<Int>) = VodSeasonAvailabilityRequest(
        workId = "partial-cache-work",
        titleZh = "残缺缓存剧",
        year = 2024,
        mediaType = "tv",
        seasonNumber = 1,
        expectedEpisodeNumbers = episodes,
    )

    private fun lookup(episode: Int) = VodWorkLookupRequest(
        titleZh = "残缺缓存剧",
        year = 2024,
        mediaType = "tv",
        seasonNumber = 1,
        episodeNumber = episode,
        workId = "partial-cache-work",
    )

    @Test
    fun `empty expected episode set cannot vacuously hit partial cache`() {
        val a = SwitchableLoader("ikanbot", "ik-4", "残缺缓存剧", episodeCount = 1, healthy = true)
        val b = SwitchableLoader("ncat22", "nc-4", "残缺缓存剧", episodeCount = 2, healthy = false)
        val resolver = resolver(a, b)

        val partial = resolver.inspectSeasonAvailability(availability(listOf(1)))
        assertEquals(VodEpisodeSourceStatus.AVAILABLE, partial.episodeStatuses[1])
        assertEquals(1, a.searchCalls.get())
        assertEquals(1, b.searchCalls.get())

        val emptyRequest = resolver.inspectSeasonAvailability(availability(emptyList()))
        assertTrue(emptyRequest.episodeStatuses.isEmpty())
        assertFalse("空 expectedEps 不得继承残缺缓存的 isComplete=false 快照", emptyRequest.isComplete)
        assertTrue("空 expectedEps 不得继承残缺缓存的 failedSites", emptyRequest.failedSites.isEmpty())
        assertEquals(1, a.searchCalls.get())
        assertEquals(1, b.searchCalls.get())
    }

    @Test
    fun `partial cache reuses healthy hit but refetches missing episode and recovers`() {
        val a = SwitchableLoader("ikanbot", "ik-1", "残缺缓存剧", episodeCount = 1, healthy = true)
        val b = SwitchableLoader("ncat22", "nc-1", "残缺缓存剧", episodeCount = 2, healthy = false)
        val resolver = resolver(a, b)

        val first = resolver.inspectSeasonAvailability(availability(listOf(1)))
        assertEquals(VodEpisodeSourceStatus.AVAILABLE, first.episodeStatuses[1])
        assertEquals(setOf("ncat22"), first.failedSites)
        assertEquals(1, a.searchCalls.get())
        assertEquals(1, b.searchCalls.get())

        // 目标剧集已在缓存的 availableEpisodes 中命中：允许复用健康候选，不重复打满站点。
        val cachedHit = resolver.inspectSeasonAvailability(availability(listOf(1)))
        assertEquals(VodEpisodeSourceStatus.AVAILABLE, cachedHit.episodeStatuses[1])
        assertEquals(1, a.searchCalls.get())
        assertEquals(1, b.searchCalls.get())

        // 目标剧集未命中且 failedSites 非空：不得以残缺缓存判 final，必须补抓。
        b.healthy = true
        val recovered = resolver.inspectSeasonAvailability(availability(listOf(2)))
        assertEquals(VodEpisodeSourceStatus.AVAILABLE, recovered.episodeStatuses[2])
        assertEquals(2, b.searchCalls.get())
    }

    @Test
    fun `resolve partial cache refetches missing target episode instead of returning cached failure`() {
        val a = SwitchableLoader("ikanbot", "ik-2", "残缺缓存剧", episodeCount = 1, healthy = true)
        val b = SwitchableLoader("ncat22", "nc-2", "残缺缓存剧", episodeCount = 2, healthy = false)
        val resolver = resolver(a, b)

        assertTrue(resolver.resolve(lookup(1)) is VodWorkLookupResult.Success)
        assertEquals(1, b.searchCalls.get())
        // 第 2 集不在残缺缓存命中集中：必须重新发网，B 恢复后应成功。
        b.healthy = true
        val second = resolver.resolve(lookup(2))
        assertTrue("残缺缓存不得把缺失集固化为 Failed", second is VodWorkLookupResult.Success)
        assertEquals(2, b.searchCalls.get())
    }

    @Test
    fun `complete cache hit avoids network for both availability and resolve`() {
        val a = SwitchableLoader("ikanbot", "ik-3", "残缺缓存剧", episodeCount = 2, healthy = true)
        val b = SwitchableLoader("ncat22", "nc-3", "残缺缓存剧", episodeCount = 2, healthy = true)
        val resolver = resolver(a, b)

        val first = resolver.inspectSeasonAvailability(availability(listOf(1, 2)))
        assertEquals(VodEpisodeSourceStatus.AVAILABLE, first.episodeStatuses[1])
        assertEquals(VodEpisodeSourceStatus.AVAILABLE, first.episodeStatuses[2])
        assertTrue(first.isComplete)
        assertEquals(1, a.searchCalls.get())
        assertEquals(1, b.searchCalls.get())

        val cached = resolver.inspectSeasonAvailability(availability(listOf(1, 2)))
        assertTrue(cached.isComplete)
        assertEquals(1, a.searchCalls.get())
        assertEquals(1, b.searchCalls.get())

        val resolved = resolver.resolve(lookup(2))
        assertTrue(resolved is VodWorkLookupResult.Success)
        assertEquals(1, a.searchCalls.get())
        assertEquals(1, b.searchCalls.get())
    }
}
