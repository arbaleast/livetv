package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodControlCancellation
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodPreparationToken
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodSourceGroup
import com.livetv.android.domain.vod.VodTraceRecorder
import com.livetv.android.domain.vod.VodTraceContext
import com.livetv.android.domain.vod.VodTraceStage
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkLookupSummary
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.ui.VodDetailEvent
import com.livetv.android.domain.vod.ui.VodDetailUiReducer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** L2 按季拉集缓存与 L3 后台站点反查桥接纯 JVM 单测（零网络、零个人域名）。 */
class VodWorkCandidateResolverTest {

    @Test
    fun `progressive resolve records skipped sites for Stage A diagnostics without network`() {
        VodTraceRecorder.clear()
        try {
            val sessionId = VodTraceRecorder.beginSession(generation = 3, startedAtMs = 1_000)
            val resolver = VodWorkCandidateResolver(
                sitePriority = listOf("ikanbot", "ncat22", "xingfan"),
                catalogLoaderProvider = { null },
            )
            val done = CountDownLatch(1)
            resolver.resolveProgressive(
                request = VodWorkLookupRequest(
                    titleZh = "门禁剧",
                    year = 2024,
                    mediaType = "tv",
                    seasonNumber = 1,
                    episodeNumber = 1,
                ),
                onCandidateReady = { _, _ -> },
                onAllCompleted = { done.countDown() },
                generation = 3L,
                trace = VodTraceContext(sessionId, 3),
            )
            assertTrue(done.await(2, TimeUnit.SECONDS))
            val skipped = VodTraceRecorder.snapshot()
                .flatMap { it.events }
                .filter { it.stage == VodTraceStage.A && it.droppedReason == "site_skipped" }
            assertEquals(setOf("ikanbot", "ncat22", "xingfan"), skipped.mapNotNull { it.siteKey }.toSet())
        } finally {
            VodTraceRecorder.clear()
        }
    }

    @Test
    fun `successful site query records lookup_ok as an event instead of a bare B line`() {
        VodTraceRecorder.clear()
        try {
            val sessionId = VodTraceRecorder.beginSession(generation = 4, startedAtMs = 2_000)
            val loader = FakeCatalogLoader(
                searchResults = listOf(work("ikanbot", "ik-ok", "测试剧集", 2024)),
                detailByWorkId = mapOf(
                    "ik-ok" to detailWithGroup("ikanbot", "ik-ok", "s1", "高速云", 12),
                ),
            )
            val resolver = VodWorkCandidateResolver(
                sitePriority = listOf("ikanbot"),
                catalogLoaderProvider = { if (it == "ikanbot") loader else null },
            )

            val done = CountDownLatch(1)
            val summary = AtomicReference<VodWorkLookupSummary>()
            resolver.resolveProgressive(
                request = VodWorkLookupRequest(
                    titleZh = "测试剧集",
                    year = 2024,
                    mediaType = "tv",
                    seasonNumber = 1,
                    episodeNumber = 1,
                ),
                onCandidateReady = { _, _ -> },
                onAllCompleted = {
                    summary.set(it)
                    done.countDown()
                },
                generation = 4L,
                trace = VodTraceContext(sessionId, 4),
            )

            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertTrue(summary.get().candidates.isNotEmpty())
            val bEvent = VodTraceRecorder.snapshot().single().events
                .single { it.stage == VodTraceStage.B }
            assertEquals("ikanbot", bEvent.siteKey)
            assertEquals("lookup_ok", bEvent.droppedReason)
            val report = VodTraceRecorder.formatSanitizedReport()
            assertTrue(report.contains("event=lookup_ok"))
            assertFalse(report.contains("dropped=lookup_ok"))
        } finally {
            VodTraceRecorder.clear()
        }
    }

    private class FakeCatalogLoader(
        private val searchResults: List<VodWorkSummary>,
        private val detailByWorkId: Map<String, VodWorkDetail>,
    ) : VodCatalogLoader {
        override fun loadPage(categoryId: String, page: Int): VodPageResult =
            VodPageResult.PageError(page, VodLoadError.UPSTREAM)

        override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult =
            detailByWorkId[workId]?.let { VodDetailResult.Success(it) }
                ?: VodDetailResult.Failure(VodLoadError.UPSTREAM)

        override fun searchPage(query: String, page: Int): VodSearchPageResult =
            VodSearchPageResult.Success(page, searchResults, hasMore = false, totalCount = searchResults.size)
    }

    private class GatedCatalogLoader(
        private val searchResults: List<VodWorkSummary>,
        private val detailByWorkId: Map<String, VodWorkDetail>,
        private val searchStarted: CountDownLatch? = null,
        private val searchRelease: CountDownLatch? = null,
    ) : VodCatalogLoader {
        val searchCalls = AtomicInteger(0)

        override fun loadPage(categoryId: String, page: Int): VodPageResult =
            VodPageResult.PageError(page, VodLoadError.UPSTREAM)

        override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult =
            detailByWorkId[workId]?.let { VodDetailResult.Success(it) }
                ?: VodDetailResult.Failure(VodLoadError.UPSTREAM)

        override fun searchPage(query: String, page: Int): VodSearchPageResult {
            searchCalls.incrementAndGet()
            searchStarted?.countDown()
            searchRelease?.await(3, TimeUnit.SECONDS)
            return VodSearchPageResult.Success(page, searchResults, hasMore = false, totalCount = searchResults.size)
        }
    }

    private fun work(site: String, id: String, title: String, year: Int?) = VodWorkSummary(
        siteKey = site,
        workId = id,
        categoryId = "tv",
        title = title,
        posterUrl = "https://img.example.test/$id.jpg",
        detailPageUrl = "https://site.example.test/$id.html",
        year = year,
    )

    private fun detailWithGroup(
        site: String,
        workId: String,
        sourceId: String,
        displayName: String,
        episodeCount: Int,
    ): VodWorkDetail {
        val episodes = (1..episodeCount).map { ep ->
            VodEpisode(
                title = "第 $ep 集",
                ref = VodEpisodeRef(site, workId, sourceId, "ep-$ep", null, "$site-prov"),
            )
        }
        return VodWorkDetail(
            siteKey = site,
            workId = workId,
            title = "测试剧集",
            posterUrl = "",
            synopsis = "",
            sourcesState = VodAsyncSourcesState.Loaded(
                listOf(
                    VodSourceGroup(
                        sourceId = sourceId,
                        providerId = "$site-prov",
                        displayName = displayName,
                        availability = VodSourceAvailability.AVAILABLE,
                        episodes = episodes,
                    ),
                ),
            ),
        )
    }

    @Test
    fun `resolver queries enabled sites in six site priority order with exact match and sanitized display names`() {
        val ikLoader = FakeCatalogLoader(
            searchResults = listOf(work("ikanbot", "ik-1", "测试剧集", 2024)),
            detailByWorkId = mapOf("ik-1" to detailWithGroup("ikanbot", "ik-1", "s1", "高速云", 12)),
        )
        val ncLoader = FakeCatalogLoader(
            searchResults = listOf(work("ncat22", "nc-1", "测试剧集", 2024)),
            detailByWorkId = mapOf("nc-1" to detailWithGroup("ncat22", "nc-1", "s2", "ncat22", 12)),
        )
        val xfLoader = FakeCatalogLoader(
            searchResults = listOf(work("xingfan", "xf-1", "测试剧集", 2024)),
            detailByWorkId = mapOf("xf-1" to detailWithGroup("xingfan", "xf-1", "s3", "云播", 12)),
        )
        val xifangLoader = FakeCatalogLoader(
            searchResults = listOf(work("xifang", "xi-1", "测试剧集", 2024)),
            detailByWorkId = mapOf("xi-1" to detailWithGroup("xifang", "xi-1", "s4", "线路一", 12)),
        )
        val jisuzhuijuLoader = FakeCatalogLoader(
            searchResults = listOf(work("jisuzhuiju", "js-1", "测试剧集", 2024)),
            detailByWorkId = mapOf("js-1" to detailWithGroup("jisuzhuiju", "js-1", "s5", "线路甲", 12)),
        )
        val lxyyLoader = FakeCatalogLoader(
            searchResults = listOf(work("lxyy", "lx-1", "测试剧集", 2024)),
            detailByWorkId = mapOf("lx-1" to detailWithGroup("lxyy", "lx-1", "s6", "洛雪线路", 12)),
        )
        val loaders = mapOf(
            "ikanbot" to ikLoader,
            "ncat22" to ncLoader,
            "xingfan" to xfLoader,
            "xifang" to xifangLoader,
            "jisuzhuiju" to jisuzhuijuLoader,
            "lxyy" to lxyyLoader,
        )
        val resolver = VodWorkCandidateResolver(catalogLoaderProvider = { loaders[it] })

        val result = resolver.resolve(
            VodWorkLookupRequest(
                titleZh = "测试剧集",
                year = 2024,
                mediaType = "tv",
                seasonNumber = 1,
                episodeNumber = 3,
            ),
        )
        assertTrue(result is VodWorkLookupResult.Success)
        val success = result as VodWorkLookupResult.Success
        assertEquals(
            listOf("ikanbot", "ncat22", "xingfan", "xifang", "jisuzhuiju", "lxyy"),
            success.candidates.map { it.siteKey },
        )
        assertEquals("ep-3", success.candidates.first().episodeRef.episodeId)
        // 所有展示名均不得透出 tmdb 或裸 siteKey
        success.candidates.forEach { candidate ->
            assertFalse(candidate.displayName.contains("tmdb", ignoreCase = true))
            assertFalse(candidate.displayName.contains(candidate.siteKey, ignoreCase = true))
            assertTrue(candidate.displayName.isNotBlank())
        }
    }

    @Test
    fun `resolver rejects mismatched year and returns NotFound when no site matches`() {
        val wrongYearLoader = FakeCatalogLoader(
            searchResults = listOf(work("ikanbot", "ik-old", "测试电影", 2010)),
            detailByWorkId = mapOf("ik-old" to detailWithGroup("ikanbot", "ik-old", "s1", "线路一", 1)),
        )
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { if (it == "ikanbot") wrongYearLoader else null },
        )

        val result = resolver.resolve(
            VodWorkLookupRequest(
                titleZh = "测试电影",
                year = 2026,
                mediaType = "movie",
            ),
        )
        assertTrue(result is VodWorkLookupResult.NotFound)
    }

    @Test
    fun `l2 loadSeason serves disk cache and reducer updates active season while dropping stale generation`() {
        val dir = Files.createTempDirectory("vod-season-cache-test").toFile()
        try {
            val kv = object : VodKeyValueBackend {
                val map = HashMap<String, String>()
                override fun getString(key: String): String? = map[key]
                override fun putString(key: String, value: String?) {
                    if (value == null) map.remove(key) else map[key] = value
                }
            }
            val store = VodMetadataConfigStore(kv).apply {
                setTmdbReadAccessToken("sample-token")
                setCustomApiBaseUrl("https://proxy.example.com")
            }
            val cache = VodMetadataDiskCache(dir = dir, ttlMs = 60_000L, clockMs = { 1_000L })
            cache.put(
                "tmdb:season:555:1",
                """{"name":"第 1 季","poster_path":"/s1.jpg","episodes":[{"episode_number":1,"name":"第1集"},{"episode_number":2,"name":"第2集"}]}""",
            )
            val client = TmdbMetadataClient(configStore = store, diskCache = cache)
            val seasonResult = client.loadSeason("555", 1) as VodDiscoveryResult.Success
            assertTrue(seasonResult.fromCache)
            assertEquals(2, seasonResult.data.episodes.size)
            assertEquals("https://proxy.example.com/t/p/w500/s1.jpg", seasonResult.data.posterUrl)

            val initialDetail = VodWorkDetail(
                siteKey = "tmdb",
                workId = "555",
                title = "测试剧集",
                posterUrl = "",
                synopsis = "",
                seasons = listOf(
                    VodSeason(seasonNumber = 0, title = "特别篇", isSpecial = true),
                    VodSeason(seasonNumber = 1, title = "第 1 季", isSpecial = false),
                ),
            )
            var uiState = VodDetailUiReducer.reduce(
                VodDetailUiReducer.initial(),
                VodDetailEvent.SwitchWork("555", 10L),
            )
            uiState = VodDetailUiReducer.reduce(
                uiState,
                VodDetailEvent.DetailResult("555", 10L, VodDetailResult.Success(initialDetail)),
            )
            // 默认优先选中正片第 1 季而非特别篇
            assertEquals(1, uiState.activeSeasonNumber)
            assertTrue(VodDetailUiReducer.visibleEpisodes(uiState).isEmpty())

            // 过期世代 SeasonLoaded 必须丢弃
            val stale = VodDetailUiReducer.reduce(
                uiState,
                VodDetailEvent.SeasonLoaded("555", 9L, seasonResult.data),
            )
            assertTrue(VodDetailUiReducer.visibleEpisodes(stale).isEmpty())

            // 当前世代 SeasonLoaded 填充剧集网格
            val loaded = VodDetailUiReducer.reduce(
                uiState,
                VodDetailEvent.SeasonLoaded("555", 10L, seasonResult.data),
            )
            assertEquals(2, VodDetailUiReducer.visibleEpisodes(loaded).size)
            assertEquals("第1集", VodDetailUiReducer.visibleEpisodes(loaded).first().title)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `failover controller handles url-shaped ikanbot episodeId without throwing on beginPlayback`() {
        val store = com.livetv.android.domain.vod.InMemoryVodSourceQualityStore(clockMs = { 0L })
        val surface = object : com.livetv.android.domain.vod.VodPlaybackSurface {
            override fun currentPositionMs(): Long = 0L
            override fun currentDurationMs(): Long? = null
            override fun cancelPendingPreparations() = Unit
            override fun refetchCurrentSource(): Long = 1L
            override fun applyContinuity(
                action: com.livetv.android.domain.vod.VodTimelineContinuityAction,
                target: com.livetv.android.domain.vod.VodAutoSourceCandidate,
                startPositionMs: Long,
            ) = Unit
            override fun requireUserConfirm(reason: String) = Unit
            override fun reportFatal(reason: String) = Unit
        }
        val controller = com.livetv.android.domain.vod.VodPlaybackFailoverController(
            selector = com.livetv.android.domain.vod.VodAutoSourceSelector(store),
            qualityStore = store,
            surface = surface,
            clockMs = { 0L },
        )
        val ikanbotCandidate = com.livetv.android.domain.vod.VodAutoSourceCandidate(
            siteKey = "ikanbot",
            providerId = "ik-prov",
            sourceId = "src:abc123",
            mediaUrl = "https://cdn.example.test/dune3/index.m3u8",
            displayName = "优选线路",
            episodeId = "https://cdn.example.test/dune3/index.m3u8",
        )
        val ncatCandidate = com.livetv.android.domain.vod.VodAutoSourceCandidate(
            siteKey = "ncat22",
            providerId = "nc-prov",
            sourceId = "src-2",
            mediaUrl = "https://cdn2.example.test/dune3/index.m3u8",
            displayName = "高速线路",
            episodeId = "ep-1",
        )
        // 不得因 ikanbot 的 URL 形态 episodeId 抛出 IllegalArgumentException
        controller.beginPlayback(ikanbotCandidate, listOf(ikanbotCandidate, ncatCandidate))
        assertEquals("优选线路", controller.currentStatus().currentSourceDisplayName)

        // 换一条顺延到 ncat22 同样正常不崩
        val skipped = controller.skipCurrentCandidate()
        assertTrue(skipped is com.livetv.android.domain.vod.VodFailoverDecision.Switched)
        assertEquals("高速线路", controller.currentStatus().currentSourceDisplayName)
    }

    @Test
    fun `hls apple mpegurl mime normalizes to media3 hls and first frame timeout triggers failover`() {
        assertEquals(
            com.livetv.android.domain.stream.StreamTypeDetector.MIME_HLS,
            com.livetv.android.domain.stream.StreamTypeDetector.inferMimeType(
                "https://cdn.example.test/play/index.m3u8",
                "application/vnd.apple.mpegurl",
            ),
        )

        val store = com.livetv.android.domain.vod.InMemoryVodSourceQualityStore(clockMs = { 0L })
        var fatalCalled = false
        val surface = object : com.livetv.android.domain.vod.VodPlaybackSurface {
            override fun currentPositionMs(): Long = 0L
            override fun currentDurationMs(): Long? = null
            override fun cancelPendingPreparations() = Unit
            override fun refetchCurrentSource(): Long = 1L
            override fun applyContinuity(
                action: com.livetv.android.domain.vod.VodTimelineContinuityAction,
                target: com.livetv.android.domain.vod.VodAutoSourceCandidate,
                startPositionMs: Long,
            ) = Unit
            override fun requireUserConfirm(reason: String) { fatalCalled = true }
            override fun reportFatal(reason: String) { fatalCalled = true }
        }
        val controller = com.livetv.android.domain.vod.VodPlaybackFailoverController(
            selector = com.livetv.android.domain.vod.VodAutoSourceSelector(store),
            qualityStore = store,
            surface = surface,
            clockMs = { 0L },
        )
        val c1 = com.livetv.android.domain.vod.VodAutoSourceCandidate(
            siteKey = "ikanbot",
            providerId = "ik-1",
            sourceId = "s1",
            mediaUrl = "https://cdn1.example.test/index.m3u8",
            displayName = "优选线路",
            episodeId = "s1e1",
        )
        val c2 = com.livetv.android.domain.vod.VodAutoSourceCandidate(
            siteKey = "ncat22",
            providerId = "nc-1",
            sourceId = "s2",
            mediaUrl = "https://cdn2.example.test/index.m3u8",
            displayName = "高速线路",
            episodeId = "s1e1",
        )
        controller.beginPlayback(c1, listOf(c1, c2))
        val firstTimeout = controller.onFirstFrameFailed()
        assertTrue(firstTimeout is com.livetv.android.domain.vod.VodFailoverDecision.Switched)
        assertEquals("高速线路", controller.currentStatus().currentSourceDisplayName)

        val secondTimeout = controller.onFirstFrameFailed()
        assertTrue(secondTimeout is com.livetv.android.domain.vod.VodFailoverDecision.AwaitingUserConfirm)
        assertTrue("全部候选首帧超时耗尽必须通知终态关闭 Loading", fatalCalled)
    }

    @Test
    fun `resolve uses unified episode number matcher and never shifts missing or special episodes by index`() {
        val specialAndSparseDetail = VodWorkDetail(
            siteKey = "ikanbot",
            workId = "ik-sparse",
            title = "稀疏剧集",
            posterUrl = "",
            synopsis = "",
            sourcesState = VodAsyncSourcesState.Loaded(
                listOf(
                    VodSourceGroup(
                        sourceId = "s1",
                        providerId = "ik-prov",
                        displayName = "高速云",
                        availability = VodSourceAvailability.AVAILABLE,
                        episodes = listOf(
                            VodEpisode(
                                title = "特别篇 花絮",
                                ref = VodEpisodeRef("ikanbot", "ik-sparse", "s1", "ep-sp", null, "ik-prov"),
                            ),
                            VodEpisode(
                                title = "第03集",
                                ref = VodEpisodeRef("ikanbot", "ik-sparse", "s1", "ep-3", null, "ik-prov"),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val loader = FakeCatalogLoader(
            searchResults = listOf(work("ikanbot", "ik-sparse", "稀疏剧集", 2024)),
            detailByWorkId = mapOf("ik-sparse" to specialAndSparseDetail),
        )
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { if (it == "ikanbot") loader else null },
        )

        // 第 2 集在来源中缺失，不得把「第03集」按数组下标错配到第 2 集
        val ep2 = resolver.resolve(
            VodWorkLookupRequest(
                workId = "tmdb-sparse",
                titleZh = "稀疏剧集",
                year = 2024,
                mediaType = "tv",
                seasonNumber = 1,
                episodeNumber = 2,
            ),
        )
        assertTrue(ep2 is VodWorkLookupResult.NotFound)

        // 第 3 集精确命中 ep-3
        val ep3 = resolver.resolve(
            VodWorkLookupRequest(
                workId = "tmdb-sparse",
                titleZh = "稀疏剧集",
                year = 2024,
                mediaType = "tv",
                seasonNumber = 1,
                episodeNumber = 3,
            ),
        )
        assertTrue(ep3 is VodWorkLookupResult.Success)
        assertEquals("ep-3", (ep3 as VodWorkLookupResult.Success).candidates.first().episodeRef.episodeId)
    }

    @Test
    fun `progressive resolve starts on fast site before slow sites and appends them only as backup`() {
        val slowStarted = CountDownLatch(2)
        val slowRelease = CountDownLatch(2)
        val fastLoader = FakeCatalogLoader(
            searchResults = listOf(work("ikanbot", "ik-fast", "竞速剧", 2024)),
            detailByWorkId = mapOf("ik-fast" to detailWithGroup("ikanbot", "ik-fast", "s1", "优选线路", 12)),
        )
        val ncatLoader = GatedCatalogLoader(
            searchResults = listOf(work("ncat22", "nc-slow", "竞速剧", 2024)),
            detailByWorkId = mapOf("nc-slow" to detailWithGroup("ncat22", "nc-slow", "s2", "高速线路", 12)),
            searchStarted = slowStarted,
            searchRelease = slowRelease,
        )
        val xingfanLoader = GatedCatalogLoader(
            searchResults = listOf(work("xingfan", "xf-slow", "竞速剧", 2024)),
            detailByWorkId = mapOf("xf-slow" to detailWithGroup("xingfan", "xf-slow", "s3", "云播线路", 12)),
            searchStarted = slowStarted,
            searchRelease = slowRelease,
        )
        val loaders = mapOf("ikanbot" to fastLoader, "ncat22" to ncatLoader, "xingfan" to xingfanLoader)
        val resolver = VodWorkCandidateResolver(catalogLoaderProvider = { loaders[it] })

        val ready = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val firstMeta = AtomicReference<Pair<String, Boolean>>()
        val firstReady = CountDownLatch(1)
        val allDone = CountDownLatch(1)
        val summary = AtomicReference<com.livetv.android.domain.vod.VodWorkLookupSummary>()

        resolver.resolveProgressive(
            request = VodWorkLookupRequest(
                titleZh = "竞速剧",
                year = 2024,
                mediaType = "tv",
                seasonNumber = 1,
                episodeNumber = 3,
            ),
            onCandidateReady = { candidate, isFirst ->
                ready += candidate.siteKey to isFirst
                if (isFirst) firstReady.countDown()
            },
            onAllCompleted = { completed -> summary.set(completed); allDone.countDown() },
            onFirstCandidateMeta = { candidate, fromCache -> firstMeta.set(candidate.siteKey to fromCache) },
        )

        // 快源立即回调，此时两个慢源已并发启动但尚未返回
        assertTrue("快源必须立即回调首候选", firstReady.await(2, TimeUnit.SECONDS))
        assertTrue("三源必须并发执行", slowStarted.await(2, TimeUnit.SECONDS))
        assertEquals(listOf("ikanbot" to true), ready.toList())
        assertEquals(1, allDone.count)
        assertEquals("ikanbot" to false, firstMeta.get())

        // 慢源释放后只追加备用候选，不重复触发首候选回调
        slowRelease.countDown()
        slowRelease.countDown()
        assertTrue("全部站点结束后才回调完成摘要", allDone.await(2, TimeUnit.SECONDS))
        val allReady = ready.toList()
        assertEquals(3, allReady.size)
        assertEquals(1, allReady.count { it.second })
        assertEquals(setOf("ikanbot", "ncat22", "xingfan"), allReady.map { it.first }.toSet())
        assertEquals(setOf("ikanbot", "ncat22", "xingfan"), summary.get().completedSites)
        assertTrue(summary.get().isComplete)
    }

    @Test
    fun `progressive resolve cache hit callbacks immediately and SWR refresh does not block playback`() {
        val ikLoader = FakeCatalogLoader(
            searchResults = listOf(work("ikanbot", "ik-cache", "缓存剧", 2024)),
            detailByWorkId = mapOf("ik-cache" to detailWithGroup("ikanbot", "ik-cache", "s1", "优选线路", 12)),
        )
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { if (it == "ikanbot") ikLoader else null },
        )
        val request = VodWorkLookupRequest(
            titleZh = "缓存剧",
            year = 2024,
            mediaType = "tv",
            seasonNumber = 1,
            episodeNumber = 2,
            workId = "tmdb-cache",
        )
        // 预热缓存：只缓存候选引用，不落任何媒体地址
        assertTrue(resolver.resolve(request) is VodWorkLookupResult.Success)

        val ready = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val meta = CopyOnWriteArrayList<Boolean>()
        val summary = AtomicReference<com.livetv.android.domain.vod.VodWorkLookupSummary>()
        resolver.resolveProgressive(
            request = request,
            onCandidateReady = { candidate, isFirst -> ready += candidate.episodeRef.episodeId to isFirst },
            onAllCompleted = { summary.set(it) },
            onFirstCandidateMeta = { _, fromCache -> meta += fromCache },
        )
        // 命中缓存时同步立即回调既有候选，不等待后台刷新
        assertEquals(listOf(true), meta)
        assertEquals(listOf("ep-2" to true), ready.toList())
        assertTrue(summary.get().cacheHit)
        assertTrue(summary.get().isComplete)
        // 缓存内容仅为集引用，不含任何签名媒体地址
        assertTrue(summary.get().candidates.all { it.episodeRef.playPageUrl == null })
    }

    @Test
    fun `cancelling cache hit background refresh stops the shared query without retries`() {
        VodTraceRecorder.clear()
        val warmLoader = FakeCatalogLoader(
            searchResults = listOf(work("ikanbot", "ik-cache-cancel", "缓存取消", 2024)),
            detailByWorkId = mapOf(
                "ik-cache-cancel" to detailWithGroup("ikanbot", "ik-cache-cancel", "s1", "优选线路", 12),
            ),
        )
        val refreshStarted = CountDownLatch(1)
        val refreshRelease = CountDownLatch(1)
        val refreshLoader = GatedCatalogLoader(
            searchResults = listOf(work("ikanbot", "ik-cache-cancel", "缓存取消", 2024)),
            detailByWorkId = mapOf(
                "ik-cache-cancel" to detailWithGroup("ikanbot", "ik-cache-cancel", "s1", "优选线路", 12),
            ),
            searchStarted = refreshStarted,
            searchRelease = refreshRelease,
        )
        var activeLoader: VodCatalogLoader? = warmLoader
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { if (it == "ikanbot") activeLoader else null },
        )
        val request = VodWorkLookupRequest(
            titleZh = "缓存取消",
            year = 2024,
            mediaType = "tv",
            seasonNumber = 1,
            episodeNumber = 2,
            workId = "tmdb-cache-cancel",
        )
        assertTrue(resolver.resolve(request) is VodWorkLookupResult.Success)
        activeLoader = refreshLoader

        val token = VodPreparationToken()
        val completed = AtomicInteger(0)
        val sessionId = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 0L)
        try {
            VodControlCancellation.withScope(
                VodControlCancellation.Scope(
                    token = token,
                    trace = VodTraceContext(sessionId = sessionId, generation = 1),
                ),
            ) {
                resolver.resolveProgressive(
                    request = request,
                    onCandidateReady = { _, _ -> },
                    onAllCompleted = { completed.incrementAndGet() },
                    onFirstCandidateMeta = { _, _ -> },
                    generation = 1L,
                    trace = VodTraceContext(sessionId = sessionId, generation = 1),
                )
            }
            assertTrue("SWR refresh should start behind the cache hit", refreshStarted.await(2, TimeUnit.SECONDS))

            token.cancel()
            refreshRelease.countDown()
            Thread.sleep(250)

            assertEquals(1, refreshLoader.searchCalls.get())
            assertEquals(1, completed.get())
        } finally {
            refreshRelease.countDown()
            VodTraceRecorder.endSession(sessionId)
            VodTraceRecorder.clear()
        }
    }

    @Test
    fun `L2 and L3 share single-flight query for same work season and gate version`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gated = GatedCatalogLoader(
            searchResults = listOf(work("ikanbot", "ik-sf", "单飞剧", 2024)),
            detailByWorkId = mapOf("ik-sf" to detailWithGroup("ikanbot", "ik-sf", "s1", "优选线路", 12)),
            searchStarted = started,
            searchRelease = release,
        )
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { if (it == "ikanbot") gated else null },
        )
        val l2Result = AtomicReference<com.livetv.android.domain.vod.VodSeasonAvailabilityResult>()
        val l2Thread = Thread {
            l2Result.set(
                resolver.inspectSeasonAvailability(
                    VodSeasonAvailabilityRequest(
                        workId = "tmdb-sf",
                        titleZh = "单飞剧",
                        year = 2024,
                        mediaType = "tv",
                        seasonNumber = 1,
                        expectedEpisodeNumbers = listOf(3),
                    ),
                ),
            )
        }
        l2Thread.start()
        assertTrue(started.await(2, TimeUnit.SECONDS))

        val ready = CountDownLatch(1)
        val allDone = CountDownLatch(1)
        val siteSeen = AtomicReference<String>()
        resolver.resolveProgressive(
            request = VodWorkLookupRequest(
                titleZh = "单飞剧",
                year = 2024,
                mediaType = "tv",
                seasonNumber = 1,
                episodeNumber = 3,
                workId = "tmdb-sf",
            ),
            onCandidateReady = { candidate, isFirst ->
                if (isFirst) { siteSeen.set(candidate.siteKey); ready.countDown() }
            },
            onAllCompleted = { allDone.countDown() },
        )
        // L3 命中 L2 在途查询：不得重复发起第二次放网
        assertEquals(1, gated.searchCalls.get())
        release.countDown()
        l2Thread.join(3_000)
        assertTrue(ready.await(2, TimeUnit.SECONDS))
        assertTrue(allDone.await(2, TimeUnit.SECONDS))
        assertEquals("ikanbot", siteSeen.get())
        assertEquals(1, gated.searchCalls.get())
        assertEquals(setOf("ikanbot"), l2Result.get().completedSites)
        assertEquals(
            com.livetv.android.domain.vod.VodEpisodeSourceStatus.AVAILABLE,
            l2Result.get().episodeStatuses[3],
        )
    }

    @Test
    fun `l3 cache hit replays cached site droppedReason to trace recorder`() {
        val goodLoader = FakeCatalogLoader(
            searchResults = listOf(work("ikanbot", "w-1", "回放剧", 2024)),
            detailByWorkId = mapOf("w-1" to detailWithGroup("ikanbot", "w-1", "src-1", "优选线路", 1)),
        )
        val mismatchLoader = FakeCatalogLoader(
            searchResults = listOf(work("ncat22", "n-1", "回放剧剧场版", 2020)),
            detailByWorkId = emptyMap(),
        )
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot", "ncat22"),
            catalogLoaderProvider = {
                when (it) {
                    "ikanbot" -> goodLoader
                    "ncat22" -> mismatchLoader
                    else -> null
                }
            },
        )

        // L2 写入 seasonCache（ikanbot 命中、ncat22 因 title_year_mismatch 淘汰）
        resolver.inspectSeasonAvailability(
            VodSeasonAvailabilityRequest(
                workId = "tmdb-replay-1",
                titleZh = "回放剧",
                year = 2024,
                mediaType = "tv",
                seasonNumber = 1,
                expectedEpisodeNumbers = listOf(1),
            ),
        )

        // L3 开启新诊断会话并命中缓存
        com.livetv.android.domain.vod.VodTraceRecorder.clear()
        val sessionId = com.livetv.android.domain.vod.VodTraceRecorder.beginSession(generation = 1)
        val done = CountDownLatch(1)
        resolver.resolveProgressive(
            request = VodWorkLookupRequest(
                titleZh = "回放剧",
                year = 2024,
                mediaType = "tv",
                seasonNumber = 1,
                episodeNumber = 1,
                workId = "tmdb-replay-1",
            ),
            onCandidateReady = { _, _ -> },
            onAllCompleted = { done.countDown() },
            trace = VodTraceContext(sessionId, 1),
        )
        assertTrue(done.await(2, TimeUnit.SECONDS))

        val events = com.livetv.android.domain.vod.VodTraceRecorder.snapshot().firstOrNull()?.events.orEmpty()
        assertTrue(
            events.any { it.siteKey == "ncat22" && it.droppedReason == "title_mismatch_cache_hit" },
        )
        assertTrue(
            events.any { it.siteKey == "ikanbot" && it.droppedReason == "lookup_ok_cache_hit" },
        )
    }

    @Test
    fun `stage b timeout under concurrent site completion never throws and completes exactly once`() {
        val loaders = listOf("ikanbot", "ncat22", "xingfan").associateWith { site ->
            object : VodCatalogLoader {
                override fun loadPage(categoryId: String, page: Int): VodPageResult =
                    VodPageResult.PageError(page, VodLoadError.UPSTREAM)

                override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult =
                    VodDetailResult.Success(detailWithGroup(site, workId, "s1", "线路", 1))

                override fun searchPage(query: String, page: Int): VodSearchPageResult {
                    Thread.sleep(2)
                    val item = work(site, "$site-${query.hashCode()}", query, 2024)
                    return VodSearchPageResult.Success(page, listOf(item), hasMore = false, totalCount = 1)
                }
            }
        }
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot", "ncat22", "xingfan"),
            catalogLoaderProvider = { loaders[it] },
            stageBTimeoutMs = 1L,
        )
        val completions = AtomicInteger(0)
        val rounds = 80
        repeat(rounds) { index ->
            val done = CountDownLatch(1)
            resolver.resolveProgressive(
                request = VodWorkLookupRequest(
                    titleZh = "并发超时剧$index",
                    year = 2024,
                    mediaType = "tv",
                    seasonNumber = 1,
                    episodeNumber = 1,
                ),
                onCandidateReady = { _, _ -> },
                onAllCompleted = {
                    completions.incrementAndGet()
                    done.countDown()
                },
            )
            assertTrue("round $index did not complete", done.await(3, TimeUnit.SECONDS))
        }
        assertEquals(rounds, completions.get())
    }

    @Test
    fun `timed out in-flight query is evicted so the same request launches a fresh search`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gated = GatedCatalogLoader(
            searchResults = listOf(work("ikanbot", "ik-retry", "超时重试剧", 2024)),
            detailByWorkId = mapOf("ik-retry" to detailWithGroup("ikanbot", "ik-retry", "s1", "优选线路", 1)),
            searchStarted = started,
            searchRelease = release,
        )
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { if (it == "ikanbot") gated else null },
            stageBTimeoutMs = 60L,
        )
        val request = VodWorkLookupRequest(
            titleZh = "超时重试剧",
            year = 2024,
            mediaType = "tv",
            seasonNumber = 1,
            episodeNumber = 1,
        )
        val firstDone = CountDownLatch(1)
        resolver.resolveProgressive(
            request = request,
            onCandidateReady = { _, _ -> },
            onAllCompleted = { firstDone.countDown() },
        )
        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertTrue(firstDone.await(2, TimeUnit.SECONDS))

        val secondDone = CountDownLatch(1)
        resolver.resolveProgressive(
            request = request,
            onCandidateReady = { _, _ -> },
            onAllCompleted = { secondDone.countDown() },
        )
        val deadline = System.currentTimeMillis() + 2_000L
        while (gated.searchCalls.get() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(5)
        }
        assertEquals("timed-out in-flight entry must not be reused", 2, gated.searchCalls.get())
        release.countDown()
        assertTrue(secondDone.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun `cancelling one waiter keeps shared in-flight query alive for other waiter`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gated = GatedCatalogLoader(
            searchResults = listOf(work("ikanbot", "ik-shared", "共享反查剧", 2024)),
            detailByWorkId = mapOf("ik-shared" to detailWithGroup("ikanbot", "ik-shared", "s1", "优选线路", 1)),
            searchStarted = started,
            searchRelease = release,
        )
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { if (it == "ikanbot") gated else null },
        )
        val request = VodWorkLookupRequest(
            titleZh = "共享反查剧",
            year = 2024,
            mediaType = "tv",
            seasonNumber = 1,
            episodeNumber = 1,
        )
        val firstToken = VodPreparationToken()
        val secondToken = VodPreparationToken()
        val secondDone = CountDownLatch(1)
        val secondSummary = AtomicReference<com.livetv.android.domain.vod.VodWorkLookupSummary>()

        VodControlCancellation.withScope(VodControlCancellation.Scope(token = firstToken)) {
            resolver.resolveProgressive(
                request = request,
                onCandidateReady = { _, _ -> },
                onAllCompleted = { error("cancelled waiter must not report completion") },
            )
        }
        VodControlCancellation.withScope(VodControlCancellation.Scope(token = secondToken)) {
            resolver.resolveProgressive(
                request = request,
                onCandidateReady = { _, _ -> },
                onAllCompleted = {
                    secondSummary.set(it)
                    secondDone.countDown()
                },
            )
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))

        firstToken.cancel()
        release.countDown()

        assertTrue(secondDone.await(2, TimeUnit.SECONDS))
        assertEquals(1, gated.searchCalls.get())
        assertEquals(setOf("ikanbot"), secondSummary.get().completedSites)
        assertTrue(secondSummary.get().isComplete)
    }

    @Test
    fun `cancelling the last waiter interrupts site execution and evicts in-flight query`() {
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val searchCalls = AtomicInteger(0)
        val loader = object : VodCatalogLoader {
            override fun loadPage(categoryId: String, page: Int): VodPageResult =
                VodPageResult.PageError(page, VodLoadError.UPSTREAM)

            override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult =
                VodDetailResult.Success(detailWithGroup("ikanbot", workId, "s1", "优选线路", 1))

            override fun searchPage(query: String, page: Int): VodSearchPageResult {
                if (searchCalls.incrementAndGet() == 1) {
                    started.countDown()
                    try {
                        Thread.sleep(30_000)
                    } catch (e: InterruptedException) {
                        interrupted.countDown()
                        throw e
                    }
                }
                return VodSearchPageResult.Success(
                    page = page,
                    works = listOf(work("ikanbot", "ik-last", "取消共享剧", 2024)),
                    hasMore = false,
                    totalCount = 1,
                )
            }
        }
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { if (it == "ikanbot") loader else null },
        )
        val request = VodWorkLookupRequest(
            titleZh = "取消共享剧",
            year = 2024,
            mediaType = "tv",
            seasonNumber = 1,
            episodeNumber = 1,
        )
        val token = VodPreparationToken()
        val cancellations = AtomicInteger(0)

        VodControlCancellation.withScope(VodControlCancellation.Scope(token = token)) {
            resolver.resolveProgressive(
                request = request,
                onCandidateReady = { _, _ -> },
                onAllCompleted = { cancellations.incrementAndGet() },
            )
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        token.cancel()
        assertTrue("last waiter cancellation must interrupt site execution", interrupted.await(2, TimeUnit.SECONDS))

        val secondDone = CountDownLatch(1)
        resolver.resolveProgressive(
            request = request,
            onCandidateReady = { _, _ -> },
            onAllCompleted = { secondDone.countDown() },
        )
        assertTrue(secondDone.await(2, TimeUnit.SECONDS))
        assertEquals(2, searchCalls.get())
        assertEquals(0, cancellations.get())
    }
}
