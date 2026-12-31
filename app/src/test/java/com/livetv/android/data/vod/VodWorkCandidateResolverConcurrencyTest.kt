package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodSourceGroup
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.VodWorkLookupSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * R-01 / N5：多站点并发汇报时，站点结果与最新快照必须在锁内形成不可变副本；
 * 慢 worker 不能覆盖新快照，超时读取也不能混入正在修改的集合。
 */
class VodWorkCandidateResolverConcurrencyTest {

    private fun work(site: String) = VodWorkSummary(
        siteKey = site,
        workId = "work-$site",
        categoryId = "tv",
        title = "并发剧集",
        posterUrl = "",
        detailPageUrl = "https://site.example.test/$site.html",
        year = 2024,
    )

    private fun detail(site: String) = VodWorkDetail(
        siteKey = site,
        workId = "work-$site",
        title = "并发剧集",
        posterUrl = "",
        synopsis = "",
        sourcesState = VodAsyncSourcesState.Loaded(
            listOf(
                VodSourceGroup(
                    sourceId = "src-$site",
                    providerId = "provider-$site",
                    displayName = "线路-$site",
                    availability = VodSourceAvailability.AVAILABLE,
                    episodes = listOf(
                        VodEpisode(
                            title = "第1集",
                            ref = VodEpisodeRef(site, "work-$site", "src-$site", "ep-1", null, "provider-$site"),
                        ),
                    ),
                ),
            ),
        ),
    )

    private fun loader(
        site: String,
        searchStarted: CountDownLatch? = null,
        searchRelease: CountDownLatch? = null,
    ): VodCatalogLoader = object : VodCatalogLoader {
        override fun loadPage(categoryId: String, page: Int): VodPageResult =
            VodPageResult.PageError(page, VodLoadError.UPSTREAM)

        override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult =
            VodDetailResult.Success(detail(site))

        override fun searchPage(query: String, page: Int): VodSearchPageResult {
            searchStarted?.countDown()
            searchRelease?.await(5, TimeUnit.SECONDS)
            return VodSearchPageResult.Success(page, listOf(work(site)), hasMore = false, totalCount = 1)
        }
    }

    private fun request() = VodWorkLookupRequest(
        workId = "tmdb-concurrent",
        titleZh = "并发剧集",
        year = 2024,
        mediaType = "tv",
        seasonNumber = 1,
        episodeNumber = 1,
    )

    @Test
    fun `many concurrent site completions keep the final summary consistent`() {
        val sites = (1..12).map { "site-$it" }
        val loaders = sites.associateWith { loader(it) }
        val resolver = VodWorkCandidateResolver(
            sitePriority = sites,
            catalogLoaderProvider = { loaders[it] },
        )

        val completed = CountDownLatch(1)
        val summaryRef = AtomicReference<VodWorkLookupSummary>()
        resolver.resolveProgressive(
            request = request(),
            onCandidateReady = { _, _ -> },
            onAllCompleted = {
                summaryRef.set(it)
                completed.countDown()
            },
        )

        assertTrue("所有并发站点必须完成聚合", completed.await(5, TimeUnit.SECONDS))
        val summary = summaryRef.get()
        assertNotNull(summary)
        assertEquals(sites.toSet(), summary.completedSites)
        assertEquals(12, summary.candidates.size)
    }

    @Test
    fun `timeout snapshot read is consistent while another slow worker is still in flight`() {
        val fastSites = (1..3).map { "fast-$it" }
        val slowSite = "slow"
        val slowRelease = CountDownLatch(1)
        val loaders = fastSites.associateWith { loader(it) } + mapOf(
            slowSite to loader(
                slowSite,
                searchStarted = CountDownLatch(1),
                searchRelease = slowRelease,
            ),
        )
        val resolver = VodWorkCandidateResolver(
            sitePriority = fastSites + slowSite,
            catalogLoaderProvider = { loaders[it] },
            stageBTimeoutMs = 1_000L,
        )

        val completed = CountDownLatch(1)
        val fastSeen = CountDownLatch(fastSites.size)
        val summaryRef = AtomicReference<VodWorkLookupSummary>()
        try {
            resolver.resolveProgressive(
                request = request(),
                onCandidateReady = { _, _ -> fastSeen.countDown() },
                onAllCompleted = {
                    summaryRef.set(it)
                    completed.countDown()
                },
            )
            assertTrue("快站点应先完成候选回调", fastSeen.await(3, TimeUnit.SECONDS))
            // 超时任务应基于锁内快照返回，不因慢站点正在修改集合而抛异常。
            assertTrue("超时摘要必须完成", completed.await(3, TimeUnit.SECONDS))
            val summary = summaryRef.get()
            assertNotNull(summary)
            assertTrue("超时摘要至少保留已完成的快站点", summary.completedSites.isNotEmpty())
            assertTrue(summary.completedSites.containsAll(fastSites))
            assertEquals("超时摘要不得伪造未完成站点", false, summary.isComplete)
        } finally {
            slowRelease.countDown()
        }
    }
}
