package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodMetadata
import com.livetv.android.domain.vod.VodMetadataSource
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodWorkSummary
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 1 协调层：阶段一摘要、缓存窥探、增量合并、失败降级、世代与 single-flight。 */
class VodMetadataCoordinatorTest {

    private class MapBackend : VodKeyValueBackend {
        private val values = HashMap<String, String?>()

        override fun getString(key: String): String? = values[key]

        override fun putString(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }
    }

    private class FakeProvider(
        @Volatile var peek: VodDiscoveryResult<VodDiscoveryDetail>? = null,
        @Volatile var loadHook: (() -> VodDiscoveryResult<VodDiscoveryDetail>)? = null,
    ) : VodDiscoveryProvider {

        val loadDetailCalls = AtomicInteger(0)

        @Volatile
        var lastForceRefresh: Boolean? = null

        override fun isConfigured(): Boolean = true

        override fun discover(
            mediaType: String,
            page: Int,
            forceRefresh: Boolean,
            onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)?,
        ): VodDiscoveryResult<List<VodDiscoveryItem>> = failure()

        override fun discoverZhHotTv(
            forceRefresh: Boolean,
            onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)?,
        ): VodDiscoveryResult<List<VodDiscoveryItem>> = failure()

        override fun discoverTrending(
            forceRefresh: Boolean,
            onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)?,
        ): VodDiscoveryResult<List<VodDiscoveryItem>> = failure()

        override fun search(
            query: String,
            page: Int,
            forceRefresh: Boolean,
            onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)?,
        ): VodDiscoveryResult<List<VodDiscoveryItem>> = failure()

        override fun loadDetail(
            mediaType: String,
            tmdbId: String,
            forceRefresh: Boolean,
            onBackgroundRefresh: ((VodDiscoveryResult<VodDiscoveryDetail>) -> Unit)?,
        ): VodDiscoveryResult<VodDiscoveryDetail> {
            loadDetailCalls.incrementAndGet()
            lastForceRefresh = forceRefresh
            return loadHook?.invoke() ?: failure()
        }

        override fun loadSeason(
            tmdbId: String,
            seasonNumber: Int,
            forceRefresh: Boolean,
            onBackgroundRefresh: ((VodDiscoveryResult<VodSeason>) -> Unit)?,
        ): VodDiscoveryResult<VodSeason> = failure()

        override fun peekDetailCache(
            mediaType: String,
            tmdbId: String,
        ): VodDiscoveryResult<VodDiscoveryDetail>? = peek

        private fun failure(): VodDiscoveryResult.Failure =
            VodDiscoveryResult.Failure(VodSiteError.NetworkUnavailable)
    }

    private class FakeGateway : DoubanMetadataGateway {
        val fetchCalls = AtomicInteger(0)
        val matchCalls = AtomicInteger(0)

        @Volatile
        var onFetch: (String) -> DoubanGatewayResult = { DoubanGatewayResult.Disabled }

        @Volatile
        var onMatch: (DoubanMatchAnchor) -> DoubanGatewayResult = { DoubanGatewayResult.Disabled }

        @Volatile
        var lastFetchMediaType: DoubanMediaType? = null

        @Volatile
        var lastMatchAnchor: DoubanMatchAnchor? = null

        override fun fetchByDoubanId(
            doubanId: String,
            mediaType: DoubanMediaType,
        ): DoubanGatewayResult {
            fetchCalls.incrementAndGet()
            lastFetchMediaType = mediaType
            return onFetch(doubanId)
        }

        override fun matchAndFetch(anchor: DoubanMatchAnchor): DoubanGatewayResult {
            matchCalls.incrementAndGet()
            lastMatchAnchor = anchor
            return onMatch(anchor)
        }
    }

    private fun seed(
        id: String = "100",
        title: String = "摘要片名",
        poster: String = "https://img.example.test/seed.jpg",
        backdrop: String? = "https://img.example.test/seed-bg.jpg",
        year: Int? = 2023,
        area: String? = "中国大陆",
        tmdbRating: Double? = 7.0,
        doubanRating: Double? = 8.8,
    ) = VodWorkSummary(
        siteKey = "tmdb",
        workId = id,
        categoryId = "tv",
        title = title,
        posterUrl = poster,
        detailPageUrl = "",
        year = year,
        area = area,
        tmdbRating = tmdbRating,
        doubanRating = doubanRating,
        titleLogoUrl = "https://img.example.test/logo.png",
        backdropUrl = backdrop,
    )

    private fun detail(
        id: String = "100",
        title: String = "TMDB 详情标题",
        originalTitle: String? = "Original Title",
        poster: String? = null,
        backdrop: String? = null,
        releaseDate: String? = "2024-01-01",
        region: String? = null,
        cast: List<String> = listOf("演员甲"),
        synopsis: String? = "TMDB 简介",
        rating: Double? = 8.5,
        verifiedAliases: List<String> = emptyList(),
        directors: List<String> = emptyList(),
    ) = VodDiscoveryDetail(
        canonicalId = "tmdb:tv:$id",
        mediaType = "tv",
        metadata = VodMetadata(
            titleZh = title,
            originalTitle = originalTitle,
            posterUrl = poster,
            backdropUrl = backdrop,
            releaseDate = releaseDate,
            region = region,
            castAndCrew = cast,
            synopsis = synopsis,
            tmdbRating = rating,
            doubanRating = null,
            titleLogoUrl = null,
        ),
        seasons = emptyList(),
        tmdbId = id,
        imdbId = "tt1234567",
        verifiedAliases = verifiedAliases,
        directors = directors,
    )

    private fun doubanSource(
        title: String? = "豆瓣中文名",
        originalTitle: String? = "豆瓣原名",
        synopsis: String? = "豆瓣简介",
        rating: Double? = 9.1,
        ratingCount: Int? = null,
        doubanId: String? = null,
    ) = VodMetadataSource(
        titleZh = title,
        originalTitle = originalTitle,
        posterUrl = null,
        backdropUrl = null,
        releaseDate = "2025-02-02",
        region = "中国大陆",
        castAndCrew = listOf("豆瓣演员"),
        synopsis = synopsis,
        rating = rating,
        titleLogoUrl = null,
        ratingCount = ratingCount,
        doubanId = doubanId,
    )

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile()

    private fun fingerprintFor(detail: VodDiscoveryDetail): String {
        val meta = detail.metadata
        val material = listOf(
            detail.imdbId.orEmpty(),
            meta.titleZh,
            meta.originalTitle.orEmpty(),
            meta.releaseDate.orEmpty().take(4),
            meta.castAndCrew.take(3).joinToString("|"),
        ).joinToString("\u001f")
        return MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(32)
    }

    private fun offlineMap(
        dir: File,
        movies: Map<Int, String> = emptyMap(),
        tvs: Map<Int, String> = emptyMap(),
    ): DoubanOfflineIdMap {
        val records = ArrayList<Pair<Int, Long>>()
        movies.forEach { (tmdbId, doubanId) ->
            records += (tmdbId and 0x3FFFFFFF) to doubanId.toLong()
        }
        tvs.forEach { (tmdbId, doubanId) ->
            records += ((1 shl 30) or (tmdbId and 0x3FFFFFFF)) to doubanId.toLong()
        }
        records.sortBy { it.first }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(DoubanOfflineIdMap.MAGIC)
            out.writeShort(DoubanOfflineIdMap.VERSION)
            out.writeShort(0)
            out.writeInt(records.size)
            out.writeInt(1_700_000_000)
            records.forEach { (key, value) ->
                out.writeInt(key)
                out.writeInt(value.toInt())
            }
        }
        val tmp = File(dir, "offline_${System.nanoTime()}.bin")
            .apply { writeBytes(bytes.toByteArray()) }
        val map = DoubanOfflineIdMap(File(dir, DoubanOfflineIdMap.FILE_NAME))
        assertTrue("测试离线映射必须安装成功", map.replaceAtomically(tmp))
        return map
    }

    private fun DoubanLinkIndex.manualLink(
        workKey: String = "tv:100",
        doubanId: String = "d-1",
    ) {
        recordManual(workKey, doubanId, "fp", DoubanLinkIndex.CURRENT_MATCHER_VERSION)
    }

    private fun request(
        seed: VodWorkSummary = seed(),
        generation: Long = 1L,
        forceRefresh: Boolean = false,
    ) = VodMetadataCoordinator.Request(
        siteKey = seed.siteKey,
        workId = seed.workId,
        mediaType = "tv",
        generation = generation,
        seed = seed,
        forceRefresh = forceRefresh,
    )

    @Test
    fun `stage one emits summary while remote tmdb is still blocked`() = runBlocking {
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val provider = FakeProvider(
            peek = null,
            loadHook = {
                started.countDown()
                gate.await(5, TimeUnit.SECONDS)
                VodDiscoveryResult.Success(detail())
            },
        )
        val coordinator = VodMetadataCoordinator(provider)
        val events = Channel<VodMetadataCoordinator.Event>(Channel.UNLIMITED)
        val job = launch {
            coordinator.observe(request()).collect { events.send(it) }
        }
        val first = withTimeout(2_000) { events.receive() }
        assertTrue(first is VodMetadataCoordinator.Event.Snapshot)
        val snapshot = first as VodMetadataCoordinator.Event.Snapshot
        assertEquals("摘要片名", snapshot.summary.title)
        assertNull(snapshot.detail)
        assertTrue(snapshot.refreshing)
        assertFalse(snapshot.networkAttempted)
        assertTrue(started.await(2, TimeUnit.SECONDS))
        gate.countDown()
        val second = withTimeout(5_000) { events.receive() }
        assertTrue(second is VodMetadataCoordinator.Event.Snapshot)
        assertNotNull((second as VodMetadataCoordinator.Event.Snapshot).detail)
        job.join()
    }

    @Test
    fun `tv detail without seasons never fabricates a fake feature episode`() = runBlocking {
        val provider = FakeProvider(
            peek = null,
            loadHook = { VodDiscoveryResult.Success(detail()) },
        )
        val coordinator = VodMetadataCoordinator(provider)

        val events = withTimeout(5_000) { coordinator.observe(request()).toList() }
        val detail = requireNotNull(
            (events.last() as VodMetadataCoordinator.Event.Snapshot).detail,
        )

        assertTrue("TV 缺少真实 seasons 时不得伪造正片", detail.seasons.isEmpty())
    }

    @Test
    fun `tmdb tv seasons are preserved exactly and never replaced by fallback`() = runBlocking {
        val realSeason = VodSeason(
            seasonNumber = 2,
            title = "第二季",
            episodes = emptyList(),
        )
        val provider = FakeProvider(
            peek = null,
            loadHook = {
                VodDiscoveryResult.Success(detail().copy(seasons = listOf(realSeason)))
            },
        )
        val coordinator = VodMetadataCoordinator(provider)

        val events = withTimeout(5_000) { coordinator.observe(request()).toList() }
        val detail = requireNotNull(
            (events.last() as VodMetadataCoordinator.Event.Snapshot).detail,
        )

        assertEquals(listOf(realSeason), detail.seasons)
        assertEquals("第二季", detail.seasons.single().title)
    }

    @Test
    fun `movie detail keeps single feature fallback when metadata has no seasons`() = runBlocking {
        val movieSeed = seed().copy(categoryId = "movie")
        val movieRequest = VodMetadataCoordinator.Request(
            siteKey = movieSeed.siteKey,
            workId = movieSeed.workId,
            mediaType = "movie",
            generation = 1L,
            seed = movieSeed,
            forceRefresh = false,
        )
        val provider = FakeProvider(
            peek = null,
            loadHook = {
                VodDiscoveryResult.Success(detail().copy(mediaType = "movie"))
            },
        )
        val coordinator = VodMetadataCoordinator(provider)

        val events = withTimeout(5_000) { coordinator.observe(movieRequest).toList() }
        val detail = requireNotNull(
            (events.last() as VodMetadataCoordinator.Event.Snapshot).detail,
        )

        assertEquals(1, detail.seasons.size)
        assertEquals("正片", detail.seasons.single().title)
        assertEquals(1, detail.seasons.single().episodes.size)
    }

    @Test
    fun `fresh cache emits full content without network request`() = runBlocking {
        val provider = FakeProvider(
            peek = VodDiscoveryResult.Success(
                data = detail(title = "缓存详情"),
                fromCache = true,
                isStale = false,
            ),
        )
        val coordinator = VodMetadataCoordinator(provider)
        val events = coordinator.observe(request()).toList()
        assertEquals(1, events.size)
        val snapshot = events.single() as VodMetadataCoordinator.Event.Snapshot
        assertEquals("缓存详情", snapshot.detail?.title)
        assertFalse(snapshot.refreshing)
        assertTrue(snapshot.fromCache)
        assertFalse(snapshot.isStale)
        assertFalse(snapshot.networkAttempted)
        assertEquals(0, provider.loadDetailCalls.get())
    }

    @Test
    fun `stale cache emits old content then refreshes with new content`() = runBlocking {
        val provider = FakeProvider(
            peek = VodDiscoveryResult.Success(
                data = detail(title = "旧缓存"),
                fromCache = true,
                isStale = true,
            ),
            loadHook = {
                VodDiscoveryResult.Success(detail(title = "新缓存"), fromCache = false, isStale = false)
            },
        )
        val coordinator = VodMetadataCoordinator(provider)
        val events = coordinator.observe(request()).toList()
        assertEquals(2, events.size)
        val stale = events[0] as VodMetadataCoordinator.Event.Snapshot
        val fresh = events[1] as VodMetadataCoordinator.Event.Snapshot
        assertEquals("旧缓存", stale.detail?.title)
        assertTrue(stale.refreshing)
        assertTrue(stale.isStale)
        assertTrue(stale.fromCache)
        assertFalse(stale.networkAttempted)
        assertEquals("新缓存", fresh.detail?.title)
        assertFalse(fresh.refreshing)
        assertFalse(fresh.isStale)
        assertTrue(fresh.networkAttempted)
        assertEquals(1, provider.loadDetailCalls.get())
        assertTrue(provider.lastForceRefresh == true)
    }

    @Test
    fun `stage two merge keeps seed fallback and fills tmdb fields`() = runBlocking {
        val provider = FakeProvider(
            peek = null,
            loadHook = { VodDiscoveryResult.Success(detail()) },
        )
        val coordinator = VodMetadataCoordinator(provider)
        val events = coordinator.observe(
            request(
                seed = seed(
                    title = "种子片名",
                    poster = "https://img.example.test/seed.jpg",
                    year = 2023,
                    area = "中国大陆",
                    tmdbRating = 7.0,
                    doubanRating = 8.8,
                ),
            ),
        ).toList()
        val final = events.last() as VodMetadataCoordinator.Event.Snapshot
        val detail = requireNotNull(final.detail)
        assertEquals("TMDB 详情标题", detail.title)
        assertEquals("https://img.example.test/seed.jpg", detail.posterUrl)
        assertEquals("中国大陆", detail.area)
        assertEquals(2024, detail.year)
        assertEquals(8.5, detail.tmdbRating!!, 0.0)
        assertEquals(8.8, detail.doubanRating!!, 0.0)
        assertEquals("TMDB 简介", detail.synopsis)
        assertTrue(detail.metaTags.contains("2024"))
        assertTrue(detail.metaTags.contains("中国大陆"))
        assertTrue(detail.metaTags.contains("TMDB 8.5"))
        assertTrue(detail.metaTags.contains("豆瓣 8.8"))
    }

    @Test
    fun `remote failure preserves summary content flag`() = runBlocking {
        val provider = FakeProvider(
            peek = null,
            loadHook = { VodDiscoveryResult.Failure(VodSiteError.Timeout(com.livetv.android.domain.vod.VodRequestStage.DETAIL)) },
        )
        val coordinator = VodMetadataCoordinator(provider)
        val events = coordinator.observe(request()).toList()
        assertEquals(2, events.size)
        val summary = events[0] as VodMetadataCoordinator.Event.Snapshot
        assertNull(summary.detail)
        val failure = events[1] as VodMetadataCoordinator.Event.Failure
        assertTrue(failure.hasContent)
        assertTrue(failure.networkAttempted)
        assertEquals(com.livetv.android.domain.vod.VodLoadError.TIMEOUT, failure.error)
    }

    @Test
    fun `stale cache failure keeps stale snapshot and emits non destructive failure`() = runBlocking {
        val provider = FakeProvider(
            peek = VodDiscoveryResult.Success(
                data = detail(title = "旧缓存"),
                fromCache = true,
                isStale = true,
            ),
            loadHook = { VodDiscoveryResult.Failure(VodSiteError.NetworkUnavailable) },
        )
        val coordinator = VodMetadataCoordinator(provider)
        val events = coordinator.observe(request()).toList()
        assertEquals(2, events.size)
        val stale = events[0] as VodMetadataCoordinator.Event.Snapshot
        assertEquals("旧缓存", stale.detail?.title)
        assertTrue(stale.refreshing)
        val failure = events[1] as VodMetadataCoordinator.Event.Failure
        assertTrue(failure.hasContent)
        assertEquals(com.livetv.android.domain.vod.VodLoadError.NETWORK, failure.error)
    }

    @Test
    fun `remote failure without summary or cache reports no content`() = runBlocking {
        val provider = FakeProvider(
            peek = null,
            loadHook = { VodDiscoveryResult.Failure(VodSiteError.NetworkUnavailable) },
        )
        val coordinator = VodMetadataCoordinator(provider)
        val events = coordinator.observe(
            request(seed = seed(title = "", poster = "")),
        ).toList()
        val failure = events.last() as VodMetadataCoordinator.Event.Failure
        assertFalse(failure.hasContent)
    }

    @Test
    fun `duplicate observe on same work shares one remote load`() = runBlocking {
        val gate = CountDownLatch(1)
        val provider = FakeProvider(
            peek = null,
            loadHook = {
                gate.await(5, TimeUnit.SECONDS)
                VodDiscoveryResult.Success(detail())
            },
        )
        val coordinator = VodMetadataCoordinator(provider)
        val events = Channel<VodMetadataCoordinator.Event>(Channel.UNLIMITED)
        val jobA = launch {
            coordinator.observe(request()).collect { events.send(it) }
        }
        val jobB = launch {
            coordinator.observe(request()).collect { events.send(it) }
        }
        val first = withTimeout(2_000) { events.receive() }
        val second = withTimeout(2_000) { events.receive() }
        assertTrue(first is VodMetadataCoordinator.Event.Snapshot)
        assertTrue(second is VodMetadataCoordinator.Event.Snapshot)
        gate.countDown()
        val nextA = withTimeout(5_000) { events.receive() }
        val nextB = withTimeout(5_000) { events.receive() }
        assertTrue(nextA is VodMetadataCoordinator.Event.Snapshot)
        assertTrue(nextB is VodMetadataCoordinator.Event.Snapshot)
        jobA.join()
        jobB.join()
        assertEquals(1, provider.loadDetailCalls.get())
    }

    @Test
    fun `cancelled collector does not cancel shared flight or cache completion`() = runBlocking {
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val cache = ConcurrentHashMap<String, VodDiscoveryDetail>()
        val provider = FakeProvider(
            peek = null,
            loadHook = {
                started.countDown()
                gate.await(5, TimeUnit.SECONDS)
                val value = detail(id = "A", title = "作品 A")
                cache["tv:A"] = value
                finished.countDown()
                VodDiscoveryResult.Success(value)
            },
        )
        val coordinator = VodMetadataCoordinator(provider)
        val events = Channel<VodMetadataCoordinator.Event>(Channel.UNLIMITED)
        val job = launch {
            coordinator.observe(
                request(seed = seed(id = "A", title = "作品 A 摘要")),
            ).collect { events.send(it) }
        }
        withTimeout(2_000) { events.receive() }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        job.cancel()
        gate.countDown()
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        assertEquals("作品 A", cache["tv:A"]?.metadata?.titleZh)
        assertEquals(1, provider.loadDetailCalls.get())
    }

    @Test
    fun `tmdb client cache peek returns fresh and stale without network`() {
        val dir = Files.createTempDirectory("vod-detail-cache").toFile()
        var now = 1_000_000L
        try {
            val cache = VodMetadataDiskCache(dir = dir, clockMs = { now })
            val payload = """
                {
                  "id": 100,
                  "name": "缓存片名",
                  "original_name": "Cache Original",
                  "overview": "缓存简介",
                  "poster_path": "/poster.jpg",
                  "backdrop_path": "/backdrop.jpg",
                  "first_air_date": "2024-01-01",
                  "vote_average": 8.4,
                  "origin_country": ["CN"],
                  "seasons": [],
                  "external_ids": {"imdb_id": "tt1234567"},
                  "alternative_titles": {"results": []},
                  "translations": {"translations": []}
                }
            """.trimIndent()
            assertTrue(cache.put("tmdb:detail:v2:tv:100", payload))
            val client = TmdbMetadataClient(
                configStore = VodMetadataConfigStore(MapBackend()),
                diskCache = cache,
            )

            val fresh = client.peekDetailCache("tv", "100")
                as? VodDiscoveryResult.Success<VodDiscoveryDetail>
            assertNotNull(fresh)
            val freshSuccess = fresh!!
            assertFalse(freshSuccess.isStale)
            assertEquals("缓存片名", freshSuccess.data.metadata.titleZh)
            assertEquals(
                "https://image.tmdb.org/t/p/w342/poster.jpg",
                freshSuccess.data.metadata.posterUrl,
            )

            now += VodMetadataDiskCache.DETAIL_FRESH_TTL_MS + 1L
            val stale = client.peekDetailCache("tv", "100")
                as? VodDiscoveryResult.Success<VodDiscoveryDetail>
            assertNotNull(stale)
            val staleSuccess = stale!!
            assertTrue(staleSuccess.isStale)
            assertTrue(staleSuccess.fromCache)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `hot path tmdb fast douban slow merges both without clearing tmdb fields`() = runBlocking {
        val dir = tempDir("coord-hot-tmdb")
        try {
            var now = 1_700_000_000_000L
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            link.manualLink()
            val gateway = FakeGateway()
            val doubanStarted = CountDownLatch(1)
            val doubanGate = CountDownLatch(1)
            gateway.onFetch = {
                doubanStarted.countDown()
                doubanGate.await(5, TimeUnit.SECONDS)
                DoubanGatewayResult.Success(doubanSource(), "d-1", "P1")
            }
            val provider = FakeProvider(
                peek = null,
                loadHook = {
                    VodDiscoveryResult.Success(
                        detail(
                            poster = "https://img.example.test/tmdb.jpg",
                            backdrop = "https://img.example.test/tmdb-bg.jpg",
                        ),
                    )
                },
            )
            val coordinator = VodMetadataCoordinator(
                provider,
                linkIndex = link,
                doubanGateway = gateway,
            )
            val events = Channel<VodMetadataCoordinator.Event>(Channel.UNLIMITED)
            val job = launch {
                coordinator.observe(request()).collect { events.send(it) }
            }
            val initial = withTimeout(2_000) {
                events.receive()
            } as VodMetadataCoordinator.Event.Snapshot
            assertNull(initial.detail)
            assertTrue(initial.refreshing)

            val tmdbSnapshot = withTimeout(2_000) {
                events.receive()
            } as VodMetadataCoordinator.Event.Snapshot
            val tmdbDetail = requireNotNull(tmdbSnapshot.detail)
            assertEquals(8.5, tmdbDetail.tmdbRating!!, 0.0)
            assertEquals("https://img.example.test/tmdb.jpg", tmdbDetail.posterUrl)
            assertTrue(tmdbSnapshot.refreshing)
            assertTrue(doubanStarted.await(2, TimeUnit.SECONDS))

            doubanGate.countDown()
            val finalSnapshot = withTimeout(5_000) {
                events.receive()
            } as VodMetadataCoordinator.Event.Snapshot
            val finalDetail = requireNotNull(finalSnapshot.detail)
            assertFalse(finalSnapshot.refreshing)
            assertEquals("豆瓣中文名", finalDetail.title)
            assertEquals("豆瓣简介", finalDetail.synopsis)
            assertEquals(9.1, finalDetail.doubanRating!!, 0.0)
            assertEquals(8.5, finalDetail.tmdbRating!!, 0.0)
            assertEquals("https://img.example.test/tmdb.jpg", finalDetail.posterUrl)
            assertEquals("https://img.example.test/tmdb-bg.jpg", finalDetail.backdropUrl)
            assertEquals(1, provider.loadDetailCalls.get())
            assertEquals(1, gateway.fetchCalls.get())
            assertEquals(0, gateway.matchCalls.get())
            job.join()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `hot path douban fast tmdb slow keeps douban title while tmdb fills rest`() = runBlocking {
        val dir = tempDir("coord-hot-douban")
        try {
            var now = 1_700_000_000_000L
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            link.manualLink()
            val gateway = FakeGateway()
            gateway.onFetch = { DoubanGatewayResult.Success(doubanSource(), "d-1", "P1") }
            val tmdbStarted = CountDownLatch(1)
            val tmdbGate = CountDownLatch(1)
            val provider = FakeProvider(
                peek = null,
                loadHook = {
                    tmdbStarted.countDown()
                    tmdbGate.await(5, TimeUnit.SECONDS)
                    VodDiscoveryResult.Success(
                        detail(
                            poster = "https://img.example.test/tmdb.jpg",
                            backdrop = "https://img.example.test/tmdb-bg.jpg",
                        ),
                    )
                },
            )
            val coordinator = VodMetadataCoordinator(
                provider,
                linkIndex = link,
                doubanGateway = gateway,
            )
            val events = Channel<VodMetadataCoordinator.Event>(Channel.UNLIMITED)
            val job = launch {
                coordinator.observe(request()).collect { events.send(it) }
            }
            withTimeout(2_000) { events.receive() }
            val doubanSnapshot = withTimeout(2_000) {
                events.receive()
            } as VodMetadataCoordinator.Event.Snapshot
            val doubanDetail = requireNotNull(doubanSnapshot.detail)
            assertEquals("豆瓣中文名", doubanDetail.title)
            assertEquals(9.1, doubanDetail.doubanRating!!, 0.0)
            assertTrue(doubanSnapshot.refreshing)
            assertTrue(tmdbStarted.await(2, TimeUnit.SECONDS))

            tmdbGate.countDown()
            val finalSnapshot = withTimeout(5_000) {
                events.receive()
            } as VodMetadataCoordinator.Event.Snapshot
            val finalDetail = requireNotNull(finalSnapshot.detail)
            assertFalse(finalSnapshot.refreshing)
            assertEquals("豆瓣中文名", finalDetail.title)
            assertEquals("豆瓣简介", finalDetail.synopsis)
            assertEquals(9.1, finalDetail.doubanRating!!, 0.0)
            assertEquals(8.5, finalDetail.tmdbRating!!, 0.0)
            assertEquals("https://img.example.test/tmdb.jpg", finalDetail.posterUrl)
            assertEquals("https://img.example.test/tmdb-bg.jpg", finalDetail.backdropUrl)
            job.join()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `hot path skips douban fetch when local douban cache is fresh and tmdb needs refresh`() =
        runBlocking {
            val dir = tempDir("coord-hot-skip-douban")
            try {
                var now = 1_700_000_000_000L
                val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
                link.manualLink()
                val cache = VodMetadataDiskCache(
                    dir = File(dir, "cache").apply { mkdirs() },
                    clockMs = { now },
                )
                cache.put("douban:detail:d-1", """{"titleZh":"豆瓣缓存","rating":9.2}""")
                val gateway = FakeGateway()
                gateway.onFetch = { throw AssertionError("豆瓣缓存 FRESH 时不得发 fetchByDoubanId") }
                val provider = FakeProvider(
                    peek = null,
                    loadHook = {
                        VodDiscoveryResult.Success(detail(title = "TMDB 刷新型"))
                    },
                )
                val coordinator = VodMetadataCoordinator(
                    provider,
                    linkIndex = link,
                    doubanGateway = gateway,
                    diskCache = cache,
                )

                val events = withTimeout(5_000) { coordinator.observe(request()).toList() }
                val final = events.last() as VodMetadataCoordinator.Event.Snapshot
                val detail = requireNotNull(final.detail)
                assertEquals("豆瓣缓存", detail.title)
                assertEquals(9.2, detail.doubanRating!!, 0.0)
                assertEquals(8.5, detail.tmdbRating!!, 0.0)
                assertEquals(1, provider.loadDetailCalls.get())
                assertEquals(0, gateway.fetchCalls.get())
                assertEquals(0, gateway.matchCalls.get())
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun `hot path skips tmdb fetch when peek is fresh and douban needs refresh`() = runBlocking {
        val dir = tempDir("coord-hot-skip-tmdb")
        try {
            var now = 1_700_000_000_000L
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            link.manualLink()
            val gateway = FakeGateway()
            gateway.onFetch = { DoubanGatewayResult.Success(doubanSource(), "d-1", "P0") }
            val provider = FakeProvider(
                peek = VodDiscoveryResult.Success(detail(title = "TMDB 缓存"), fromCache = true, isStale = false),
            )
            val coordinator = VodMetadataCoordinator(
                provider,
                linkIndex = link,
                doubanGateway = gateway,
            )

            val events = withTimeout(5_000) { coordinator.observe(request()).toList() }
            val final = events.last() as VodMetadataCoordinator.Event.Snapshot
            val detail = requireNotNull(final.detail)
            assertEquals("豆瓣中文名", detail.title)
            assertEquals(8.5, detail.tmdbRating!!, 0.0)
            assertEquals(0, provider.loadDetailCalls.get())
            assertEquals(1, gateway.fetchCalls.get())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `hot path with both sources fresh completes with zero remote requests`() = runBlocking {
        val dir = tempDir("coord-hot-both-fresh")
        try {
            var now = 1_700_000_000_000L
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            link.manualLink()
            val cache = VodMetadataDiskCache(
                dir = File(dir, "cache").apply { mkdirs() },
                clockMs = { now },
            )
            cache.put("douban:detail:d-1", """{"titleZh":"豆瓣缓存","rating":9.2}""")
            val gateway = FakeGateway()
            gateway.onFetch = { throw AssertionError("两源 FRESH 不得访问豆瓣网关") }
            val provider = FakeProvider(
                peek = VodDiscoveryResult.Success(detail(title = "TMDB 缓存"), fromCache = true, isStale = false),
            )
            val coordinator = VodMetadataCoordinator(
                provider,
                linkIndex = link,
                doubanGateway = gateway,
                diskCache = cache,
            )

            val events = withTimeout(5_000) { coordinator.observe(request()).toList() }
            val snapshot = events.single() as VodMetadataCoordinator.Event.Snapshot
            val detail = requireNotNull(snapshot.detail)
            assertFalse(snapshot.refreshing)
            assertEquals("豆瓣缓存", detail.title)
            assertEquals(9.2, detail.doubanRating!!, 0.0)
            assertEquals(8.5, detail.tmdbRating!!, 0.0)
            assertEquals(0, provider.loadDetailCalls.get())
            assertEquals(0, gateway.fetchCalls.get())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `concurrent dual source responses converge to deterministic merged state`() = runBlocking {
        val dir = tempDir("coord-race")
        try {
            var now = 1_700_000_000_000L
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            link.manualLink()
            val gateway = FakeGateway()
            gateway.onFetch = { DoubanGatewayResult.Success(doubanSource(), "d-1", "P1") }
            val provider = FakeProvider(
                peek = null,
                loadHook = {
                    VodDiscoveryResult.Success(
                        detail(poster = "https://img.example.test/tmdb.jpg"),
                    )
                },
            )
            val coordinator = VodMetadataCoordinator(
                provider,
                linkIndex = link,
                doubanGateway = gateway,
            )
            val results = coroutineScope {
                (1..20).map { round ->
                    async {
                        coordinator.observe(request(generation = round.toLong())).toList()
                    }
                }.awaitAll()
            }
            results.forEach { events ->
                val last = events.last() as VodMetadataCoordinator.Event.Snapshot
                val detail = requireNotNull(last.detail)
                assertEquals("豆瓣中文名", detail.title)
                assertEquals("豆瓣简介", detail.synopsis)
                assertEquals(8.5, detail.tmdbRating!!, 0.0)
                assertEquals(9.1, detail.doubanRating!!, 0.0)
                assertEquals("https://img.example.test/tmdb.jpg", detail.posterUrl)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `tmdb success with douban transient failures never writes negative cache`() = runBlocking {
        val dir = tempDir("coord-douban-fail")
        try {
            var now = 1_700_000_000_000L
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            link.manualLink()
            val gateway = FakeGateway()
            val provider = FakeProvider(
                peek = null,
                loadHook = { VodDiscoveryResult.Success(detail()) },
            )
            val coordinator = VodMetadataCoordinator(
                provider,
                linkIndex = link,
                doubanGateway = gateway,
            )
            listOf(
                DoubanGatewayResult.TransientFailure,
                DoubanGatewayResult.RateLimited,
                DoubanGatewayResult.Blocked,
            ).forEach { failure ->
                gateway.onFetch = { failure }
                val events = coordinator.observe(request()).toList()
                val content = events.filterIsInstance<VodMetadataCoordinator.Event.Snapshot>()
                    .lastOrNull { it.detail != null }
                assertNotNull(content)
                val detail = requireNotNull(content?.detail)
                assertEquals("TMDB 详情标题", detail.title)
                assertEquals(8.5, detail.tmdbRating!!, 0.0)
                assertTrue(
                    link.snapshot().none {
                        it.status == DoubanLinkStatus.NOT_FOUND ||
                            it.status == DoubanLinkStatus.AMBIGUOUS
                    },
                )
            }
            assertEquals(0, gateway.matchCalls.get())
            assertTrue(gateway.fetchCalls.get() >= 3)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `douban success survives tmdb failure and writes douban cache`() = runBlocking {
        val dir = tempDir("coord-tmdb-fail")
        try {
            var now = 1_700_000_000_000L
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            link.manualLink()
            val cache = VodMetadataDiskCache(
                dir = File(dir, "cache").apply { mkdirs() },
                clockMs = { now },
            )
            val gateway = FakeGateway()
            gateway.onFetch = { DoubanGatewayResult.Success(doubanSource(), "d-1", "P1") }
            val provider = FakeProvider(
                peek = null,
                loadHook = { VodDiscoveryResult.Failure(VodSiteError.NetworkUnavailable) },
            )
            val coordinator = VodMetadataCoordinator(
                provider,
                linkIndex = link,
                doubanGateway = gateway,
                diskCache = cache,
            )
            val events = coordinator.observe(request()).toList()
            val content = events.filterIsInstance<VodMetadataCoordinator.Event.Snapshot>()
                .lastOrNull { it.detail != null }
            assertNotNull(content)
            val detail = requireNotNull(content?.detail)
            assertEquals("豆瓣中文名", detail.title)
            assertEquals(9.1, detail.doubanRating!!, 0.0)
            assertNotNull("豆瓣详情必须写入豆瓣详情池", cache.getEntry("douban:detail:d-1"))
            assertEquals(
                DoubanLinkStatus.MANUAL,
                link.lookup("tv:100", "different-fp", 99)?.status,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `both source failures preserve stale tmdb douban or both`() = runBlocking {
        val dir = tempDir("coord-stale")
        try {
            var now = 1_700_000_000_000L
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            link.manualLink()
            val cache = VodMetadataDiskCache(
                dir = File(dir, "cache").apply { mkdirs() },
                clockMs = { now },
            )
            val gateway = FakeGateway()
            val provider = FakeProvider(
                peek = null,
                loadHook = { VodDiscoveryResult.Success(detail()) },
            )
            val coordinator = VodMetadataCoordinator(
                provider,
                linkIndex = link,
                doubanGateway = gateway,
                diskCache = cache,
            )
            gateway.onFetch = { DoubanGatewayResult.Success(doubanSource(), "d-1", "P1") }
            coordinator.observe(request()).toList()
            assertNotNull(cache.getEntry("douban:detail:d-1"))

            gateway.onFetch = { DoubanGatewayResult.TransientFailure }
            provider.loadHook = { VodDiscoveryResult.Failure(VodSiteError.NetworkUnavailable) }

            // 仅 TMDB Stale，豆瓣缓存仍 Fresh。
            provider.peek = VodDiscoveryResult.Success(
                detail(title = "TMDB 旧", poster = "https://img.example.test/tmdb.jpg"),
                fromCache = true,
                isStale = true,
            )
            var events = coordinator.observe(request()).toList()
            var initial = events.first() as VodMetadataCoordinator.Event.Snapshot
            assertNotNull(initial.detail)
            assertEquals("豆瓣中文名", initial.detail!!.title)
            assertEquals(9.1, initial.detail!!.doubanRating!!, 0.0)
            assertTrue(initial.refreshing)

            // 仅豆瓣 Stale，TMDB 缓存 Fresh。
            now += 8L * 24L * 60L * 60L * 1000L
            provider.peek = VodDiscoveryResult.Success(
                detail(title = "TMDB 新", poster = "https://img.example.test/tmdb.jpg"),
                fromCache = true,
                isStale = false,
            )
            events = coordinator.observe(request()).toList()
            initial = events.first() as VodMetadataCoordinator.Event.Snapshot
            assertNotNull(initial.detail)
            assertEquals("豆瓣中文名", initial.detail!!.title)
            assertTrue(initial.refreshing)

            // 双源皆 Stale。
            now += 8L * 24L * 60L * 60L * 1000L
            provider.peek = VodDiscoveryResult.Success(
                detail(title = "TMDB 旧二", poster = "https://img.example.test/tmdb.jpg"),
                fromCache = true,
                isStale = true,
            )
            events = coordinator.observe(request()).toList()
            initial = events.first() as VodMetadataCoordinator.Event.Snapshot
            assertNotNull(initial.detail)
            assertEquals("豆瓣中文名", initial.detail!!.title)
            assertTrue(initial.isStale)
            assertTrue(initial.refreshing)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `both source failures without content report failure`() = runBlocking {
        val dir = tempDir("coord-both-fail")
        try {
            var now = 1_700_000_000_000L
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            link.manualLink()
            val gateway = FakeGateway()
            gateway.onFetch = { DoubanGatewayResult.TransientFailure }
            val provider = FakeProvider(
                peek = null,
                loadHook = { VodDiscoveryResult.Failure(VodSiteError.NetworkUnavailable) },
            )
            val coordinator = VodMetadataCoordinator(
                provider,
                linkIndex = link,
                doubanGateway = gateway,
            )
            val events = coordinator.observe(
                request(seed = seed(title = "", poster = "")),
            ).toList()
            val failure = events.last() as VodMetadataCoordinator.Event.Failure
            assertFalse(failure.hasContent)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `cold path awaits tmdb anchor then negative cache short circuits until fingerprint changes`() =
        runBlocking {
            val dir = tempDir("coord-cold-negative")
            try {
                var now = 1_700_000_000_000L
                val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
                val gateway = FakeGateway()
                val tmdbDone = AtomicBoolean(false)
                val gatewaySawTmdbDone = AtomicBoolean(false)
                val provider = FakeProvider(
                    peek = null,
                    loadHook = {
                        tmdbDone.set(true)
                        VodDiscoveryResult.Success(detail())
                    },
                )
                gateway.onMatch = {
                    gatewaySawTmdbDone.set(tmdbDone.get())
                    DoubanGatewayResult.NotFound
                }
                val coordinator = VodMetadataCoordinator(
                    provider,
                    linkIndex = link,
                    doubanGateway = gateway,
                )

                coordinator.observe(request()).toList()
                assertTrue("冷路径必须先拿到 TMDB 锚点", gatewaySawTmdbDone.get())
                assertEquals(1, gateway.matchCalls.get())
                assertTrue(
                    link.snapshot().any {
                        it.workKey == "tv:100" && it.status == DoubanLinkStatus.NOT_FOUND
                    },
                )

                provider.peek = VodDiscoveryResult.Success(
                    detail(),
                    fromCache = true,
                    isStale = false,
                )
                val second = coordinator.observe(request()).toList()
                assertEquals("有效负缓存不得再次调用豆瓣网关", 1, gateway.matchCalls.get())
                assertFalse((second.first() as VodMetadataCoordinator.Event.Snapshot).refreshing)

                provider.peek = VodDiscoveryResult.Success(
                    detail(title = "TMDB 新详情"),
                    fromCache = true,
                    isStale = false,
                )
                coordinator.observe(request()).toList()
                assertEquals("指纹变化必须穿透旧负缓存", 2, gateway.matchCalls.get())
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun `p0 subject removed invalidates linked mapping without negative cache`() = runBlocking {
        val dir = tempDir("coord-subject-removed")
        try {
            var now = 1_700_000_000_000L
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            val target = detail()
            val fingerprint = fingerprintFor(target)
            link.recordLinked("tv:100", "d-1", "P1", fingerprint, 1)
            val gateway = FakeGateway()
            gateway.onFetch = { DoubanGatewayResult.SubjectRemoved }
            val provider = FakeProvider(
                peek = VodDiscoveryResult.Success(target, fromCache = true, isStale = false),
                loadHook = { VodDiscoveryResult.Success(target) },
            )
            val coordinator = VodMetadataCoordinator(
                provider,
                linkIndex = link,
                doubanGateway = gateway,
            )
            val events = coordinator.observe(request()).toList()

            assertNull(link.lookup("tv:100", fingerprint, 1))
            assertTrue(link.snapshot().isEmpty())
            assertEquals(1, gateway.fetchCalls.get())
            assertEquals(0, gateway.matchCalls.get())
            assertTrue(
                events.any {
                    it is VodMetadataCoordinator.Event.Snapshot && it.detail != null
                },
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `cancelled work a still completes tmdb douban caches and link index while b stays clean`() =
        runBlocking {
            val dir = tempDir("coord-ab")
            try {
                var now = 1_700_000_000_000L
                val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
                val cache = VodMetadataDiskCache(
                    dir = File(dir, "cache").apply { mkdirs() },
                    clockMs = { now },
                )
                val detailA = detail(id = "A", title = "作品 A")
                val fingerprintA = fingerprintFor(detailA)
                link.recordLinked("tv:A", "d-A", "P1", fingerprintA, 1)
                now += 1_000L

                val tmdbStarted = CountDownLatch(1)
                val tmdbGate = CountDownLatch(1)
                val tmdbFinished = CountDownLatch(1)
                val doubanStarted = CountDownLatch(1)
                val doubanGate = CountDownLatch(1)
                val gateway = FakeGateway()
                gateway.onFetch = {
                    doubanStarted.countDown()
                    doubanGate.await(5, TimeUnit.SECONDS)
                    DoubanGatewayResult.Success(
                        doubanSource(title = "豆瓣 A"),
                        "d-A",
                        "P1",
                    )
                }
                val provider = FakeProvider(
                    peek = null,
                    loadHook = {
                        tmdbStarted.countDown()
                        tmdbGate.await(5, TimeUnit.SECONDS)
                        cache.put("tmdb:detail:v2:tv:A", """{"id":1,"name":"作品 A"}""")
                        tmdbFinished.countDown()
                        VodDiscoveryResult.Success(detailA)
                    },
                )
                val coordinator = VodMetadataCoordinator(
                    provider,
                    linkIndex = link,
                    doubanGateway = gateway,
                    diskCache = cache,
                )
                val events = Channel<VodMetadataCoordinator.Event>(Channel.UNLIMITED)
                val job = launch {
                    coordinator.observe(
                        request(seed = seed(id = "A", title = "作品 A 摘要")),
                    ).collect { events.send(it) }
                }
                withTimeout(2_000) { events.receive() }
                assertTrue(tmdbStarted.await(2, TimeUnit.SECONDS))
                assertTrue(doubanStarted.await(2, TimeUnit.SECONDS))
                job.cancel()
                tmdbGate.countDown()
                doubanGate.countDown()
                assertTrue(tmdbFinished.await(2, TimeUnit.SECONDS))

                withTimeout(3_000) {
                    while (cache.getEntry("douban:detail:d-A") == null) delay(10)
                }
                withTimeout(3_000) {
                    while (link.snapshot().firstOrNull { it.workKey == "tv:A" }?.updatedAtMs != now) {
                        delay(10)
                    }
                }
                assertNotNull(cache.getEntry("tmdb:detail:v2:tv:A"))
                assertTrue(
                    cache.getEntry("douban:detail:d-A")?.payload.orEmpty().contains("豆瓣 A"),
                )
                assertEquals(
                    now,
                    link.snapshot().first { it.workKey == "tv:A" }.updatedAtMs,
                )

                provider.peek = VodDiscoveryResult.Success(
                    detail(id = "B", title = "作品 B"),
                    fromCache = true,
                    isStale = false,
                )
                val bEvents = coordinator.observe(
                    request(
                        seed = seed(id = "B", title = "作品 B 摘要"),
                        generation = 2L,
                    ),
                ).toList()
                assertTrue(bEvents.isNotEmpty())
                assertTrue(bEvents.all { it.workId == "B" })
                assertTrue(
                    bEvents.none {
                        it is VodMetadataCoordinator.Event.Snapshot &&
                            it.summary.title.contains("作品 A")
                    },
                )
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun `hot path passes real media type to douban gateway`() = runBlocking {
        val dir = tempDir("coord-media-type")
        try {
            var now = 1_700_000_000_000L
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            link.recordManual("movie:100", "d-1", "fp", 1)
            val gateway = FakeGateway()
            gateway.onFetch = { DoubanGatewayResult.Success(doubanSource(), "d-1", "P1") }
            val provider = FakeProvider(
                peek = VodDiscoveryResult.Success(detail(), fromCache = true, isStale = false),
                loadHook = { VodDiscoveryResult.Success(detail()) },
            )
            val coordinator = VodMetadataCoordinator(
                provider,
                linkIndex = link,
                doubanGateway = gateway,
            )
            val request = VodMetadataCoordinator.Request(
                siteKey = "tmdb",
                workId = "100",
                mediaType = "movie",
                generation = 1L,
                seed = seed(),
            )
            coordinator.observe(request).toList()
            assertEquals(DoubanMediaType.MOVIE, gateway.lastFetchMediaType)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `cold path anchor carries verified aliases directors and casts`() = runBlocking {
        val dir = tempDir("coord-anchor")
        try {
            var now = 1_700_000_000_000L
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            val gateway = FakeGateway()
            gateway.onMatch = { DoubanGatewayResult.Disabled }
            val target = detail(
                verifiedAliases = listOf("别名一", "别名二"),
                directors = listOf("导演甲"),
            )
            val provider = FakeProvider(
                peek = VodDiscoveryResult.Success(target, fromCache = true, isStale = false),
                loadHook = { VodDiscoveryResult.Success(target) },
            )
            val coordinator = VodMetadataCoordinator(
                provider,
                linkIndex = link,
                doubanGateway = gateway,
            )
            coordinator.observe(request()).toList()
            val anchor = requireNotNull(gateway.lastMatchAnchor)
            assertTrue(anchor.zhTitles.contains("TMDB 详情标题"))
            assertTrue(anchor.zhTitles.contains("别名一"))
            assertTrue(anchor.zhTitles.contains("别名二"))
            assertEquals(listOf("导演甲"), anchor.directors)
            assertEquals(listOf("演员甲"), anchor.casts)
            assertEquals(listOf("演员甲"), anchor.actors)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `douban detail cache persists rating count and douban id and reads legacy payload`() = runBlocking {
        val dir = tempDir("coord-douban-cache-fields")
        try {
            var now = 1_700_000_000_000L
            val cache = VodMetadataDiskCache(
                dir = File(dir, "cache").apply { mkdirs() },
                clockMs = { now },
            )
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            link.recordManual("tv:100", "d-1", "fp", 1)
            val gateway = FakeGateway()
            gateway.onFetch = {
                DoubanGatewayResult.Success(
                    doubanSource(ratingCount = 321, doubanId = "d-1"),
                    "d-1",
                    "P1",
                )
            }
            val provider = FakeProvider(
                peek = null,
                loadHook = { VodDiscoveryResult.Success(detail()) },
            )
            val coordinator = VodMetadataCoordinator(
                provider,
                linkIndex = link,
                doubanGateway = gateway,
                diskCache = cache,
            )
            coordinator.observe(request()).toList()
            val payload = requireNotNull(cache.getEntry("douban:detail:d-1")).payload
            val decoded = requireNotNull(coordinator.decodeDoubanSource(payload))
            assertEquals(321, decoded.ratingCount)
            assertEquals("d-1", decoded.doubanId)
            assertEquals("豆瓣中文名", decoded.titleZh)
            assertEquals(9.1, decoded.rating ?: 0.0, 0.0)

            val legacy = requireNotNull(
                coordinator.decodeDoubanSource(
                    """{"titleZh":"旧缓存","rating":7.5}""",
                ),
            )
            assertEquals("旧缓存", legacy.titleZh)
            assertNull(legacy.ratingCount)
            assertNull(legacy.doubanId)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `p0p5 offline hit runs douban in parallel with tmdb and promotes linked mapping`() =
        runBlocking {
            val dir = tempDir("coord-p05-parallel")
            try {
                var now = 1_700_000_000_000L
                val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
                val cache = VodMetadataDiskCache(
                    dir = File(dir, "cache").apply { mkdirs() },
                    clockMs = { now },
                )
                val map = offlineMap(dir, tvs = mapOf(100 to "1292052"))
                val gateway = FakeGateway()
                val fetchedIds = Collections.synchronizedList(ArrayList<String>())
                gateway.onFetch = { id ->
                    fetchedIds += id
                    DoubanGatewayResult.Success(doubanSource(title = "离线豆瓣"), id, "P0")
                }
                val tmdbGate = CountDownLatch(1)
                val target = detail()
                val provider = FakeProvider(
                    peek = null,
                    loadHook = {
                        tmdbGate.await(5, TimeUnit.SECONDS)
                        VodDiscoveryResult.Success(target)
                    },
                )
                val coordinator = VodMetadataCoordinator(
                    provider,
                    linkIndex = link,
                    doubanGateway = gateway,
                    diskCache = cache,
                    offlineIdMap = map,
                )
                val events =
                    Collections.synchronizedList(ArrayList<VodMetadataCoordinator.Event>())
                val job = launch {
                    coordinator.observe(request()).collect { events += it }
                }
                withTimeout(2_000) { while (events.isEmpty()) delay(5) }
                withTimeout(2_000) { while (provider.loadDetailCalls.get() == 0) delay(5) }
                withTimeout(2_000) {
                    while (gateway.fetchCalls.get() == 0) delay(5)
                }
                assertEquals("TMDB 未返回前豆瓣必须已被并发调用", 1, gateway.fetchCalls.get())
                assertEquals(listOf("1292052"), fetchedIds.toList())
                assertEquals(DoubanMediaType.TV, gateway.lastFetchMediaType)

                tmdbGate.countDown()
                job.join()

                val final = events.last() as VodMetadataCoordinator.Event.Snapshot
                val detail = requireNotNull(final.detail)
                assertEquals("离线豆瓣", detail.title)
                assertEquals(8.5, detail.tmdbRating!!, 0.0)
                assertEquals(9.1, detail.doubanRating!!, 0.0)
                assertEquals(1, gateway.fetchCalls.get())
                assertEquals(0, gateway.matchCalls.get())

                val linkEntry = link.snapshot().single { it.workKey == "tv:100" }
                assertEquals(DoubanLinkStatus.LINKED, linkEntry.status)
                assertEquals("P0_5_OFFLINE", linkEntry.matchLevel)
                assertEquals("1292052", linkEntry.doubanId)
                assertEquals(fingerprintFor(target), linkEntry.tmdbFingerprint)
                assertNotNull(cache.getEntry("douban:detail:1292052"))
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun `p0p5 fresh local douban cache skips fetch but still promotes offline link`() =
        runBlocking {
            val dir = tempDir("coord-p05-fresh-local")
            try {
                var now = 1_700_000_000_000L
                val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
                val cache = VodMetadataDiskCache(
                    dir = File(dir, "cache").apply { mkdirs() },
                    clockMs = { now },
                )
                cache.put("douban:detail:1292052", """{"titleZh":"离线缓存","rating":9.3}""")
                val map = offlineMap(dir, tvs = mapOf(100 to "1292052"))
                val gateway = FakeGateway()
                gateway.onFetch = { throw AssertionError("本地 FRESH 豆瓣缓存不得重复 fetch") }
                val target = detail()
                val provider = FakeProvider(
                    peek = null,
                    loadHook = { VodDiscoveryResult.Success(target) },
                )
                val coordinator = VodMetadataCoordinator(
                    provider,
                    linkIndex = link,
                    doubanGateway = gateway,
                    diskCache = cache,
                    offlineIdMap = map,
                )

                val events = withTimeout(5_000) { coordinator.observe(request()).toList() }
                val final = events.last() as VodMetadataCoordinator.Event.Snapshot
                val detail = requireNotNull(final.detail)
                assertEquals("离线缓存", detail.title)
                assertEquals(9.3, detail.doubanRating!!, 0.0)
                assertEquals(8.5, detail.tmdbRating!!, 0.0)
                assertEquals(1, provider.loadDetailCalls.get())
                assertEquals(0, gateway.fetchCalls.get())
                assertEquals(0, gateway.matchCalls.get())

                val entry = link.snapshot().single { it.workKey == "tv:100" }
                assertEquals(DoubanLinkStatus.LINKED, entry.status)
                assertEquals("P0_5_OFFLINE", entry.matchLevel)
                assertEquals("1292052", entry.doubanId)
                assertEquals(fingerprintFor(target), entry.tmdbFingerprint)
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun `p0 manual or linked entry always beats offline map`() = runBlocking {
        val dir = tempDir("coord-p05-p0-priority")
        try {
            var now = 1_700_000_000_000L
            val target = detail()
            listOf("manual", "linked").forEach { mode ->
                val caseDir = File(dir, mode).apply { mkdirs() }
                val link = DoubanLinkIndex(
                    File(caseDir, DoubanLinkIndex.FILE_NAME),
                    clockMs = { now },
                )
                if (mode == "manual") {
                    link.recordManual("tv:100", "d-manual", "fp", 1)
                } else {
                    link.recordLinked("tv:100", "d-linked", "P1", fingerprintFor(target), 1)
                }
                val map = offlineMap(caseDir, tvs = mapOf(100 to "9000001"))
                val gateway = FakeGateway()
                val fetchedIds = Collections.synchronizedList(ArrayList<String>())
                gateway.onFetch = { id ->
                    fetchedIds += id
                    DoubanGatewayResult.Success(doubanSource(), id, "P0")
                }
                val provider = FakeProvider(
                    peek = null,
                    loadHook = { VodDiscoveryResult.Success(target) },
                )
                val coordinator = VodMetadataCoordinator(
                    provider,
                    linkIndex = link,
                    doubanGateway = gateway,
                    offlineIdMap = map,
                )
                coordinator.observe(request()).toList()
                val expectedId = if (mode == "manual") "d-manual" else "d-linked"
                assertEquals("P0 必须优先于离线映射（$mode）", listOf(expectedId), fetchedIds.toList())
                assertEquals(1, gateway.fetchCalls.get())
                assertEquals(0, gateway.matchCalls.get())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `valid negative cache skips offline map entirely`() = runBlocking {
        val dir = tempDir("coord-p05-negative")
        try {
            var now = 1_700_000_000_000L
            val target = detail()
            val fingerprint = fingerprintFor(target)
            listOf(DoubanLinkStatus.NOT_FOUND, DoubanLinkStatus.AMBIGUOUS).forEach { status ->
                val caseDir = File(dir, status.name).apply { mkdirs() }
                val link = DoubanLinkIndex(
                    File(caseDir, DoubanLinkIndex.FILE_NAME),
                    clockMs = { now },
                )
                if (status == DoubanLinkStatus.NOT_FOUND) {
                    link.recordNotFound("tv:100", fingerprint, 1, releaseDate = "2024-01-01")
                } else {
                    link.recordAmbiguous("tv:100", fingerprint, 1)
                }
                val map = offlineMap(caseDir, tvs = mapOf(100 to "9000001"))
                val gateway = FakeGateway()
                gateway.onFetch = { DoubanGatewayResult.Success(doubanSource(), "d-offline", "P0") }
                val provider = FakeProvider(
                    peek = VodDiscoveryResult.Success(target, fromCache = true, isStale = false),
                    loadHook = { VodDiscoveryResult.Success(target) },
                )
                val coordinator = VodMetadataCoordinator(
                    provider,
                    linkIndex = link,
                    doubanGateway = gateway,
                    offlineIdMap = map,
                )
                coordinator.observe(request(seed = seed(doubanRating = null))).toList()
                assertEquals("有效负缓存不得触发 P0.5（$status）", 0, gateway.fetchCalls.get())
                assertEquals(0, gateway.matchCalls.get())
                assertTrue(
                    link.snapshot().none { it.status == DoubanLinkStatus.LINKED },
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `expired negative cache allows offline lookup again`() = runBlocking {
        val dir = tempDir("coord-p05-negative-expired")
        try {
            var now = 1_700_000_000_000L
            val target = detail()
            val fingerprint = fingerprintFor(target)
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            link.recordNotFound("tv:100", fingerprint, 1, releaseDate = "2024-01-01")
            now += 3L * 24L * 60L * 60L * 1000L
            val map = offlineMap(dir, tvs = mapOf(100 to "9000001"))
            val gateway = FakeGateway()
            gateway.onFetch = { id ->
                DoubanGatewayResult.Success(doubanSource(), id, "P0")
            }
            val provider = FakeProvider(
                peek = VodDiscoveryResult.Success(target, fromCache = true, isStale = false),
                loadHook = { VodDiscoveryResult.Success(target) },
            )
            val coordinator = VodMetadataCoordinator(
                provider,
                linkIndex = link,
                doubanGateway = gateway,
                offlineIdMap = map,
            )
            coordinator.observe(request()).toList()
            assertEquals("过期负缓存不得永久屏蔽离线映射", 1, gateway.fetchCalls.get())
            assertEquals("9000001", link.snapshot().single { it.workKey == "tv:100" }.doubanId)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `p0p5 subject removed falls back once to cold match and writes new linked mapping`() =
        runBlocking {
            val dir = tempDir("coord-p05-fallback-ok")
            try {
                var now = 1_700_000_000_000L
                val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
                val cache = VodMetadataDiskCache(
                    dir = File(dir, "cache").apply { mkdirs() },
                    clockMs = { now },
                )
                val map = offlineMap(dir, tvs = mapOf(100 to "9000004"))
                val gateway = FakeGateway()
                gateway.onFetch = { DoubanGatewayResult.SubjectRemoved }
                gateway.onMatch = {
                    DoubanGatewayResult.Success(
                        doubanSource(title = "冷路径豆瓣"),
                        "d-good",
                        "P2",
                    )
                }
                val target = detail()
                val provider = FakeProvider(
                    peek = null,
                    loadHook = { VodDiscoveryResult.Success(target) },
                )
                val coordinator = VodMetadataCoordinator(
                    provider,
                    linkIndex = link,
                    doubanGateway = gateway,
                    diskCache = cache,
                    offlineIdMap = map,
                )
                val events = coordinator.observe(request()).toList()
                assertEquals(1, gateway.fetchCalls.get())
                assertEquals("404 自愈最多触发一次冷路径", 1, gateway.matchCalls.get())

                val entry = link.snapshot().single { it.workKey == "tv:100" }
                assertEquals(DoubanLinkStatus.LINKED, entry.status)
                assertEquals("P2", entry.matchLevel)
                assertEquals("d-good", entry.doubanId)
                assertEquals(fingerprintFor(target), entry.tmdbFingerprint)
                assertNotNull(cache.getEntry("douban:detail:d-good"))
                assertNull("失效的离线 ID 不得写入缓存", cache.getEntry("douban:detail:9000004"))

                val final = events.last() as VodMetadataCoordinator.Event.Snapshot
                assertEquals("冷路径豆瓣", requireNotNull(final.detail).title)
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun `p0p5 subject removed then cold not found writes negative cache and stops offline retries`() =
        runBlocking {
            val dir = tempDir("coord-p05-fallback-notfound")
            try {
                var now = 1_700_000_000_000L
                val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
                val map = offlineMap(dir, tvs = mapOf(100 to "9000004"))
                val gateway = FakeGateway()
                gateway.onFetch = { DoubanGatewayResult.SubjectRemoved }
                gateway.onMatch = { DoubanGatewayResult.NotFound }
                val target = detail()
                val provider = FakeProvider(
                    peek = null,
                    loadHook = { VodDiscoveryResult.Success(target) },
                )
                val coordinator = VodMetadataCoordinator(
                    provider,
                    linkIndex = link,
                    doubanGateway = gateway,
                    offlineIdMap = map,
                )
                coordinator.observe(request()).toList()
                assertEquals(1, gateway.fetchCalls.get())
                assertEquals(1, gateway.matchCalls.get())
                val entry = requireNotNull(
                    link.lookup("tv:100", fingerprintFor(target), 1),
                )
                assertEquals(DoubanLinkStatus.NOT_FOUND, entry.status)

                provider.peek = VodDiscoveryResult.Success(
                    target,
                    fromCache = true,
                    isStale = false,
                )
                coordinator.observe(request()).toList()
                assertEquals("后续请求不得再触发 P0.5", 1, gateway.fetchCalls.get())
                assertEquals("后续请求不得再触发冷匹配", 1, gateway.matchCalls.get())
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun `p0p5 blocked rate limited transient failures keep tmdb and write no negative cache`() =
        runBlocking {
            val dir = tempDir("coord-p05-failures")
            try {
                var now = 1_700_000_000_000L
                listOf(
                    DoubanGatewayResult.Blocked,
                    DoubanGatewayResult.RateLimited,
                    DoubanGatewayResult.TransientFailure,
                ).forEachIndexed { index, failure ->
                    val caseDir = File(dir, "case$index").apply { mkdirs() }
                    val link = DoubanLinkIndex(
                        File(caseDir, DoubanLinkIndex.FILE_NAME),
                        clockMs = { now },
                    )
                    val map = offlineMap(caseDir, tvs = mapOf(100 to "1292052"))
                    val gateway = FakeGateway()
                    gateway.onFetch = { failure }
                    gateway.onMatch = { DoubanGatewayResult.Disabled }
                    val provider = FakeProvider(
                        peek = null,
                        loadHook = { VodDiscoveryResult.Success(detail()) },
                    )
                    val coordinator = VodMetadataCoordinator(
                        provider,
                        linkIndex = link,
                        doubanGateway = gateway,
                        offlineIdMap = map,
                    )
                    val events = coordinator.observe(
                        request(seed = seed(doubanRating = null)),
                    ).toList()
                    val final = events.last() as VodMetadataCoordinator.Event.Snapshot
                    val detail = requireNotNull(final.detail)
                    assertEquals("TMDB 展示必须保留", "TMDB 详情标题", detail.title)
                    assertEquals(8.5, detail.tmdbRating!!, 0.0)
                    assertNull(detail.doubanRating)
                    assertEquals(1, gateway.fetchCalls.get())
                    assertEquals("失败不得补刀冷路径搜索（$failure）", 0, gateway.matchCalls.get())
                    assertTrue(
                        "失败不得写负缓存（$failure）",
                        link.snapshot().none {
                            it.status == DoubanLinkStatus.NOT_FOUND ||
                                it.status == DoubanLinkStatus.AMBIGUOUS
                        },
                    )
                }
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun `p0p5 work a late response persists cache and link while work b events stay isolated`() =
        runBlocking {
            val dir = tempDir("coord-p05-ab")
            try {
                var now = 1_700_000_000_000L
                val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
                val cache = VodMetadataDiskCache(
                    dir = File(dir, "cache").apply { mkdirs() },
                    clockMs = { now },
                )
                val map = offlineMap(dir, tvs = mapOf(101 to "9000006"))
                val detailA = detail(id = "101", title = "作品 A")
                val detailB = detail(id = "202", title = "作品 B")
                val doubanGate = CountDownLatch(1)
                val gateway = FakeGateway()
                gateway.onFetch = { id ->
                    doubanGate.await(5, TimeUnit.SECONDS)
                    DoubanGatewayResult.Success(doubanSource(title = "豆瓣 A"), id, "P0")
                }
                gateway.onMatch = { DoubanGatewayResult.Disabled }
                val provider = FakeProvider(
                    peek = VodDiscoveryResult.Success(
                        detailA,
                        fromCache = true,
                        isStale = false,
                    ),
                    loadHook = { VodDiscoveryResult.Success(detailA) },
                )
                val coordinator = VodMetadataCoordinator(
                    provider,
                    linkIndex = link,
                    doubanGateway = gateway,
                    diskCache = cache,
                    offlineIdMap = map,
                )
                val events =
                    Collections.synchronizedList(ArrayList<VodMetadataCoordinator.Event>())
                val job = launch {
                    coordinator.observe(
                        request(
                            seed = seed(id = "101", title = "作品 A 摘要", doubanRating = null),
                        ),
                    ).collect { events += it }
                }
                withTimeout(2_000) { while (gateway.fetchCalls.get() == 0) delay(5) }
                job.cancel()
                doubanGate.countDown()

                withTimeout(3_000) {
                    while (
                        cache.getEntry("douban:detail:9000006") == null ||
                        link.snapshot().none {
                            it.workKey == "tv:101" &&
                                it.status == DoubanLinkStatus.LINKED &&
                                it.matchLevel == "P0_5_OFFLINE"
                        }
                    ) {
                        delay(10)
                    }
                }
                assertNotNull(cache.getEntry("douban:detail:9000006"))

                provider.peek = VodDiscoveryResult.Success(
                    detailB,
                    fromCache = true,
                    isStale = false,
                )
                provider.loadHook = { VodDiscoveryResult.Success(detailB) }
                val bEvents = coordinator.observe(
                    request(
                        seed = seed(id = "202", title = "作品 B 摘要", doubanRating = null),
                        generation = 2L,
                    ),
                ).toList()
                assertTrue(bEvents.isNotEmpty())
                assertTrue("B 的事件只能属于 B", bEvents.all { it.workId == "202" })
                assertTrue(
                    bEvents.none {
                        it is VodMetadataCoordinator.Event.Snapshot &&
                            it.summary.title.contains("作品 A")
                    },
                )
                val finalB = bEvents.last() as VodMetadataCoordinator.Event.Snapshot
                assertEquals("作品 B", requireNotNull(finalB.detail).title)
                assertNull(finalB.detail!!.doubanRating)
            } finally {
                dir.deleteRecursively()
            }
        }
}
