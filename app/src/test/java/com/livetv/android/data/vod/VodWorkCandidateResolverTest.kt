package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodSourceGroup
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.ui.VodDetailEvent
import com.livetv.android.domain.vod.ui.VodDetailUiReducer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** L2 按季拉集缓存与 L3 后台三站反查桥接纯 JVM 单测（零网络、零个人域名）。 */
class VodWorkCandidateResolverTest {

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
    fun `resolver queries ikanbot ncat22 xingfan in priority order with exact match and sanitized display names`() {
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
        val loaders = mapOf("ikanbot" to ikLoader, "ncat22" to ncLoader, "xingfan" to xfLoader)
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
        assertEquals(listOf("ikanbot", "ncat22", "xingfan"), success.candidates.map { it.siteKey })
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
}
