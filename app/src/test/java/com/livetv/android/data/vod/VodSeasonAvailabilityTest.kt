package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodCategory
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodEpisodeSourceStatus
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodSourceGroup
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * L2 按季播放源存在性检查、准确集号解析与内存缓存纯 JVM 单测。
 */
class VodSeasonAvailabilityTest {

    private class FakeLoader(
        private val siteKey: String,
        private val searchHandler: (String) -> VodSearchPageResult,
        private val detailHandler: (String) -> VodDetailResult,
    ) : VodCatalogLoader {
        val searchCalls = AtomicInteger(0)
        val detailCalls = AtomicInteger(0)

        override fun loadPage(categoryId: String, page: Int): VodPageResult =
            VodPageResult.PageError(page, VodLoadError.UPSTREAM)

        override fun searchPage(query: String, page: Int): VodSearchPageResult {
            searchCalls.incrementAndGet()
            return searchHandler(query)
        }

        override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult {
            detailCalls.incrementAndGet()
            return detailHandler(workId)
        }
    }

    private fun workSummary(siteKey: String, workId: String, title: String, year: Int = 2024) = VodWorkSummary(
        siteKey = siteKey,
        workId = workId,
        categoryId = "tv",
        title = title,
        posterUrl = "",
        detailPageUrl = "https://example.test/$workId",
        year = year,
    )

    private fun episode(siteKey: String, id: String, title: String) = VodEpisode(
        ref = VodEpisodeRef(
            siteKey = siteKey,
            providerId = siteKey,
            workId = "w1",
            sourceId = "s1",
            episodeId = id,
            playPageUrl = "https://example.test/play/$id",
        ),
        title = title,
    )

    private fun detailWithEpisodes(siteKey: String, workId: String, title: String, eps: List<VodEpisode>) =
        VodDetailResult.Success(
            VodWorkDetail(
                siteKey = siteKey,
                workId = workId,
                title = title,
                posterUrl = "",
                synopsis = "",
                sourcesState = VodAsyncSourcesState.Loaded(
                    listOf(
                        VodSourceGroup(
                            providerId = siteKey,
                            sourceId = "s1",
                            displayName = "线路1",
                            availability = VodSourceAvailability.AVAILABLE,
                            episodes = eps,
                        ),
                    ),
                ),
            ),
        )

    @Test
    fun `missing out-of-order and special episodes never shift by array index`() {
        val loader = FakeLoader(
            siteKey = "ikanbot",
            searchHandler = { VodSearchPageResult.Success(1, listOf(workSummary("ikanbot", "w1", "三体")), false) },
            detailHandler = {
                detailWithEpisodes(
                    "ikanbot", "w1", "三体",
                    listOf(
                        episode("ikanbot", "e-sp", "特别篇 幕后"),
                        episode("ikanbot", "e3", "第03集"),
                        episode("ikanbot", "e1", "E01"),
                        episode("ikanbot", "e5", "S01E05"),
                        episode("ikanbot", "e-range", "第1-2集合集"),
                    ),
                )
            },
        )
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { if (it == "ikanbot") loader else null },
        )

        val result = resolver.inspectSeasonAvailability(
            VodSeasonAvailabilityRequest(
                workId = "tmdb-100",
                titleZh = "三体",
                year = 2024,
                seasonNumber = 1,
                expectedEpisodeNumbers = listOf(1, 2, 3, 4, 5),
            ),
        )

        assertTrue(result.isComplete)
        assertEquals(VodEpisodeSourceStatus.AVAILABLE, result.episodeStatuses[1])
        assertEquals(VodEpisodeSourceStatus.AVAILABLE, result.episodeStatuses[3])
        assertEquals(VodEpisodeSourceStatus.AVAILABLE, result.episodeStatuses[5])
        // 含未映射特别篇/合集条目，缺失集归为 UNKNOWN 而非盲目按数组下标错配或误判 NO_MATCH
        assertEquals(VodEpisodeSourceStatus.UNKNOWN, result.episodeStatuses[2])
        assertEquals(VodEpisodeSourceStatus.UNKNOWN, result.episodeStatuses[4])
    }

    @Test
    fun `partial site failure with other sites no match marks UNKNOWN instead of NO_MATCH`() {
        val failedLoader = FakeLoader(
            siteKey = "ikanbot",
            searchHandler = { VodSearchPageResult.PageError(1, VodLoadError.TIMEOUT) },
            detailHandler = { VodDetailResult.Failure(VodLoadError.TIMEOUT) },
        )
        val emptyLoader = FakeLoader(
            siteKey = "ncat22",
            searchHandler = { VodSearchPageResult.Success(1, emptyList(), false) },
            detailHandler = { VodDetailResult.Failure(VodLoadError.UPSTREAM) },
        )
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot", "ncat22"),
            catalogLoaderProvider = {
                when (it) {
                    "ikanbot" -> failedLoader
                    "ncat22" -> emptyLoader
                    else -> null
                }
            },
        )

        val result = resolver.inspectSeasonAvailability(
            VodSeasonAvailabilityRequest(
                workId = "tmdb-200",
                titleZh = "漫长的季节",
                year = 2023,
                seasonNumber = 1,
                expectedEpisodeNumbers = listOf(1, 2),
            ),
        )

        assertFalse(result.isComplete)
        assertEquals(setOf("ncat22"), result.completedSites)
        assertEquals(setOf("ikanbot"), result.failedSites)
        assertEquals(VodEpisodeSourceStatus.UNKNOWN, result.episodeStatuses[1])
        assertEquals(VodEpisodeSourceStatus.UNKNOWN, result.episodeStatuses[2])
    }

    @Test
    fun `all applicable sites complete with no match marks NO_MATCH`() {
        val empty1 = FakeLoader("ikanbot", { VodSearchPageResult.Success(1, emptyList(), false) }, { VodDetailResult.Failure(VodLoadError.UPSTREAM) })
        val empty2 = FakeLoader("ncat22", { VodSearchPageResult.Success(1, emptyList(), false) }, { VodDetailResult.Failure(VodLoadError.UPSTREAM) })
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot", "ncat22"),
            catalogLoaderProvider = { if (it == "ikanbot") empty1 else empty2 },
        )

        val result = resolver.inspectSeasonAvailability(
            VodSeasonAvailabilityRequest(
                workId = "tmdb-300",
                titleZh = "冷门剧",
                year = 2025,
                seasonNumber = 1,
                expectedEpisodeNumbers = listOf(1, 2),
            ),
        )

        assertTrue(result.isComplete)
        assertEquals(setOf("ikanbot", "ncat22"), result.completedSites)
        assertTrue(result.failedSites.isEmpty())
        assertEquals(VodEpisodeSourceStatus.NO_MATCH, result.episodeStatuses[1])
        assertEquals(VodEpisodeSourceStatus.NO_MATCH, result.episodeStatuses[2])
    }

    @Test
    fun `single missing episode does not discard other available episodes in same season`() {
        val loader = FakeLoader(
            siteKey = "ikanbot",
            searchHandler = { VodSearchPageResult.Success(1, listOf(workSummary("ikanbot", "w9", "繁花")), false) },
            detailHandler = {
                detailWithEpisodes(
                    "ikanbot", "w9", "繁花",
                    listOf(
                        episode("ikanbot", "e1", "第01集"),
                        episode("ikanbot", "e3", "第03集"),
                    ),
                )
            },
        )
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { loader },
        )

        val result = resolver.inspectSeasonAvailability(
            VodSeasonAvailabilityRequest(
                workId = "tmdb-400",
                titleZh = "繁花",
                year = 2024,
                seasonNumber = 1,
                expectedEpisodeNumbers = listOf(1, 2, 3),
            ),
        )

        assertTrue(result.isComplete)
        assertEquals(VodEpisodeSourceStatus.AVAILABLE, result.episodeStatuses[1])
        assertEquals(VodEpisodeSourceStatus.NO_MATCH, result.episodeStatuses[2])
        assertEquals(VodEpisodeSourceStatus.AVAILABLE, result.episodeStatuses[3])
    }

    @Test
    fun `season cache honors TTL forceRefresh and never caches failed UNKNOWN as NO_MATCH`() {
        var now = 1_000L
        var shouldFail = true
        val loader = FakeLoader(
            siteKey = "ikanbot",
            searchHandler = {
                if (shouldFail) {
                    VodSearchPageResult.PageError(1, VodLoadError.NETWORK)
                } else {
                    VodSearchPageResult.Success(1, listOf(workSummary("ikanbot", "w10", "庆余年")), false)
                }
            },
            detailHandler = {
                detailWithEpisodes("ikanbot", "w10", "庆余年", listOf(episode("ikanbot", "e1", "第01集")))
            },
        )
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { loader },
            clockMs = { now },
            seasonCacheTtlMs = 60_000L,
        )
        val req = VodSeasonAvailabilityRequest(
            workId = "tmdb-500",
            titleZh = "庆余年",
            year = 2024,
            seasonNumber = 1,
            expectedEpisodeNumbers = listOf(1, 2),
        )

        // 1) 失败时返回 UNKNOWN 且不得写入缓存
        val failed = resolver.inspectSeasonAvailability(req)
        assertFalse(failed.isComplete)
        assertEquals(VodEpisodeSourceStatus.UNKNOWN, failed.episodeStatuses[1])
        assertEquals(1, loader.searchCalls.get())

        // 2) 网络恢复后重试立即成功并缓存
        shouldFail = false
        val ok = resolver.inspectSeasonAvailability(req)
        assertTrue(ok.isComplete)
        assertEquals(VodEpisodeSourceStatus.AVAILABLE, ok.episodeStatuses[1])
        assertEquals(VodEpisodeSourceStatus.NO_MATCH, ok.episodeStatuses[2])
        assertEquals(2, loader.searchCalls.get())

        // 3) TTL 内命中缓存，不发网
        now += 30_000L
        val cached = resolver.inspectSeasonAvailability(req)
        assertEquals(VodEpisodeSourceStatus.AVAILABLE, cached.episodeStatuses[1])
        assertEquals(2, loader.searchCalls.get())

        // 4) forceRefresh 绕过缓存
        resolver.inspectSeasonAvailability(req.copy(forceRefresh = true))
        assertEquals(3, loader.searchCalls.get())

        // 5) TTL 过期后重新拉取
        now += 61_000L
        resolver.inspectSeasonAvailability(req)
        assertEquals(4, loader.searchCalls.get())
    }

    @Test
    fun `parallel three sites partial success preserves AVAILABLE even when other two sites fail`() {
        val fastHit = FakeLoader(
            siteKey = "ikanbot",
            searchHandler = { VodSearchPageResult.Success(1, listOf(workSummary("ikanbot", "w11", "狂飙")), false) },
            detailHandler = {
                detailWithEpisodes("ikanbot", "w11", "狂飙", listOf(episode("ikanbot", "e1", "第01集")))
            },
        )
        val slowTimeout = FakeLoader(
            siteKey = "ncat22",
            searchHandler = {
                Thread.sleep(40)
                VodSearchPageResult.PageError(1, VodLoadError.TIMEOUT)
            },
            detailHandler = { VodDetailResult.Failure(VodLoadError.TIMEOUT) },
        )
        val slowNetworkErr = FakeLoader(
            siteKey = "xingfan",
            searchHandler = {
                Thread.sleep(40)
                VodSearchPageResult.PageError(1, VodLoadError.NETWORK)
            },
            detailHandler = { VodDetailResult.Failure(VodLoadError.NETWORK) },
        )
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot", "ncat22", "xingfan"),
            catalogLoaderProvider = {
                when (it) {
                    "ikanbot" -> fastHit
                    "ncat22" -> slowTimeout
                    "xingfan" -> slowNetworkErr
                    else -> null
                }
            },
        )

        val progressSnapshots = java.util.concurrent.CopyOnWriteArrayList<com.livetv.android.domain.vod.VodSeasonAvailabilityResult>()
        val finalResult = resolver.inspectSeasonAvailability(
            request = VodSeasonAvailabilityRequest(
                workId = "tmdb-600",
                titleZh = "狂飙",
                year = 2024,
                seasonNumber = 1,
                expectedEpisodeNumbers = listOf(1, 2),
            ),
            onProgress = { progressSnapshots += it },
        )

        assertFalse(finalResult.isComplete)
        assertEquals(VodEpisodeSourceStatus.AVAILABLE, finalResult.episodeStatuses[1])
        // 其他站失败，未命中的第 2 集保持 UNKNOWN 而非误判 NO_MATCH
        assertEquals(VodEpisodeSourceStatus.UNKNOWN, finalResult.episodeStatuses[2])
        assertTrue(progressSnapshots.any { it.episodeStatuses[1] == VodEpisodeSourceStatus.AVAILABLE })
    }

    @Test
    fun `l2 and l3 share single-flight in-flight query without duplicate upstream searches`() {
        val searchEntered = java.util.concurrent.CountDownLatch(1)
        val releaseSearch = java.util.concurrent.CountDownLatch(1)
        val loader = FakeLoader(
            siteKey = "ikanbot",
            searchHandler = {
                searchEntered.countDown()
                releaseSearch.await(2, java.util.concurrent.TimeUnit.SECONDS)
                VodSearchPageResult.Success(1, listOf(workSummary("ikanbot", "w12", "琅琊榜")), false)
            },
            detailHandler = {
                detailWithEpisodes(
                    "ikanbot", "w12", "琅琊榜",
                    listOf(
                        episode("ikanbot", "e1", "第01集"),
                        episode("ikanbot", "e2", "第02集"),
                    ),
                )
            },
        )
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { if (it == "ikanbot") loader else null },
        )

        val l2Future = java.util.concurrent.CompletableFuture.supplyAsync {
            resolver.inspectSeasonAvailability(
                VodSeasonAvailabilityRequest(
                    workId = "tmdb-700",
                    titleZh = "琅琊榜",
                    year = 2024,
                    seasonNumber = 1,
                    expectedEpisodeNumbers = listOf(1, 2),
                ),
            )
        }
        assertTrue(searchEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))

        // L2 查询尚在途时，L3 立即发起同作品同季 resolve()
        val l3Future = java.util.concurrent.CompletableFuture.supplyAsync {
            resolver.resolve(
                VodWorkLookupRequest(
                    workId = "tmdb-700",
                    titleZh = "琅琊榜",
                    year = 2024,
                    mediaType = "tv",
                    seasonNumber = 1,
                    episodeNumber = 2,
                ),
            )
        }
        Thread.sleep(30)
        releaseSearch.countDown()

        val l2Result = l2Future.get(3, java.util.concurrent.TimeUnit.SECONDS)
        val l3Result = l3Future.get(3, java.util.concurrent.TimeUnit.SECONDS)

        assertEquals(VodEpisodeSourceStatus.AVAILABLE, l2Result.episodeStatuses[2])
        assertTrue(l3Result is VodWorkLookupResult.Success)
        assertEquals("e2", (l3Result as VodWorkLookupResult.Success).candidates.first().episodeRef.episodeId)
        assertEquals("L2 与 L3 共享在途查询，上游搜索只应执行 1 次", 1, loader.searchCalls.get())
    }

    @Test
    fun `partial success caches playableIndex for L3 cacheHit while keeping missing episodes UNKNOWN`() {
        val hitLoader = FakeLoader(
            siteKey = "ikanbot",
            searchHandler = { VodSearchPageResult.Success(1, listOf(workSummary("ikanbot", "w13", "沙丘3")), false) },
            detailHandler = {
                detailWithEpisodes("ikanbot", "w13", "沙丘3", listOf(episode("ikanbot", "e1", "第01集")))
            },
        )
        val failLoader1 = FakeLoader(
            siteKey = "ncat22",
            searchHandler = { VodSearchPageResult.PageError(1, VodLoadError.TIMEOUT) },
            detailHandler = { VodDetailResult.Failure(VodLoadError.TIMEOUT) },
        )
        val failLoader2 = FakeLoader(
            siteKey = "xingfan",
            searchHandler = { VodSearchPageResult.PageError(1, VodLoadError.NETWORK) },
            detailHandler = { VodDetailResult.Failure(VodLoadError.NETWORK) },
        )
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot", "ncat22", "xingfan"),
            catalogLoaderProvider = {
                when (it) {
                    "ikanbot" -> hitLoader
                    "ncat22" -> failLoader1
                    "xingfan" -> failLoader2
                    else -> null
                }
            },
        )

        // 1) L2 检查：1 站成功 + 2 站失败 -> 第 1 集 AVAILABLE，第 2 集保持 UNKNOWN（绝非 NO_MATCH）
        val l2 = resolver.inspectSeasonAvailability(
            VodSeasonAvailabilityRequest(
                workId = "tmdb-800",
                titleZh = "沙丘3",
                year = 2024,
                seasonNumber = 1,
                expectedEpisodeNumbers = listOf(1, 2),
            ),
        )
        assertFalse(l2.isComplete)
        assertEquals(VodEpisodeSourceStatus.AVAILABLE, l2.episodeStatuses[1])
        assertEquals(VodEpisodeSourceStatus.UNKNOWN, l2.episodeStatuses[2])

        // 2) L3 resolveProgressive 必须立即命中缓存（cacheHit=true）
        var firstFromCache = false
        val done = java.util.concurrent.CountDownLatch(1)
        resolver.resolveProgressive(
            request = VodWorkLookupRequest(
                workId = "tmdb-800",
                titleZh = "沙丘3",
                year = 2024,
                mediaType = "tv",
                seasonNumber = 1,
                episodeNumber = 1,
            ),
            onCandidateReady = { _, _ -> },
            onFirstCandidateMeta = { _, fromCache ->
                firstFromCache = fromCache
                done.countDown()
            },
        )
        assertTrue(done.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue("1 站成功 + 2 站失败时，L3 应命中部分成功缓存 (cacheHit=true)", firstFromCache)
    }
}
