package com.livetv.android.data.vod

import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.UrlSafetyState
import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodCircuitBreaker
import com.livetv.android.domain.vod.VodCircuitLayer
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodSourceGroup
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PomoCatalogLoaderAndAdapterTest {

    private fun resource(name: String): String =
        requireNotNull(javaClass.classLoader?.getResource("vod/pomo/$name")) {
            "missing fixture: $name"
        }.readText()

    private fun html(name: String): ByteArray = httpBytes(
        headers = listOf("Content-Type" to "text/html; charset=utf-8"),
        body = resource(name).toByteArray(StandardCharsets.UTF_8),
    )

    private fun json(name: String): ByteArray = httpBytes(
        headers = listOf("Content-Type" to "application/json; charset=utf-8"),
        body = resource(name).toByteArray(StandardCharsets.UTF_8),
    )

    @Test
    fun `search page uses keyword query and parses same site cards`() {
        val server = FakePinnedServer(listOf(html("search_page.html")))
        val result = loader(server).searchPage("流浪地球", 1)
        assertTrue(result is com.livetv.android.domain.vod.VodSearchPageResult.Success)
        val success = result as com.livetv.android.domain.vod.VodSearchPageResult.Success
        assertEquals(2, success.works.size)
        assertEquals("198", success.works.first().workId)
        assertTrue(server.requests.single().startsWith("GET /?keyword=%E6%B5%81%E6%B5%AA%E5%9C%B0%E7%90%83 HTTP/1.1"))
        assertTrue(loader(server).searchPage("流浪地球", 2) is com.livetv.android.domain.vod.VodSearchPageResult.PageError)
    }

    private fun loader(
        server: FakePinnedServer,
        breaker: VodCircuitBreaker? = null,
        scheduler: PomoSecondaryScheduler? = null,
        clockMs: () -> Long = { 1_000L },
        sourceCacheTtlMs: Long = PomoCatalogLoader.DEFAULT_SOURCE_CACHE_TTL_MS,
        sourceCacheMaxEntries: Int = PomoCatalogLoader.DEFAULT_SOURCE_CACHE_MAX_ENTRIES,
    ): PomoCatalogLoader = PomoCatalogLoader(
        client = PinnedHttp1ControlClient(server, clockMs = clockMs),
        breaker = breaker,
        clockMs = clockMs,
        scheduler = scheduler,
        sourceCacheTtlMs = sourceCacheTtlMs,
        sourceCacheMaxEntries = sourceCacheMaxEntries,
    )

    private fun request(
        workId: String = "1001",
        title: String = "合成多来源剧集",
        year: Int? = 2024,
        area: String? = "大陆",
        generation: Long = 1L,
    ): PomoSecondaryRequest = PomoSecondaryRequest(
        workId = workId,
        title = title,
        year = year,
        area = area,
        generation = generation,
    )

    private fun sourceGroups(state: VodAsyncSourcesState.Loaded): List<VodSourceGroup> = state.groups

    private fun firstRef(
        state: VodAsyncSourcesState.Loaded,
        providerId: String,
    ): VodEpisodeRef = sourceGroups(state)
        .first { group -> group.providerId == providerId }
        .episodes
        .first()
        .ref

    /** Fixture uses a placeholder host; adapter host validation is tested with the real site identity. */
    private fun xiguaAdapterRef(state: VodAsyncSourcesState.Loaded): VodEpisodeRef =
        firstRef(state, PomoSiteProfile.PROVIDER_XIGUA).copy(
            playPageUrl = PomoSiteProfile.playbackPageUrl("1001"),
        )

    private class ManualSecondaryScheduler : PomoSecondaryScheduler {
        private val timers = mutableListOf<() -> Unit>()
        private val workers = mutableListOf<() -> Unit>()

        var scheduleCalls: Int = 0
            private set
        var executeCalls: Int = 0
            private set

        override fun schedule(delayMs: Long, task: () -> Unit): PomoCancellable {
            scheduleCalls += 1
            timers += task
            return PomoCancellable { }
        }

        override fun execute(task: () -> Unit) {
            executeCalls += 1
            workers += task
        }

        fun runTimers() {
            val pending = timers.toList()
            timers.clear()
            pending.forEach { it() }
        }

        fun runWorkers() {
            val pending = workers.toList()
            workers.clear()
            pending.forEach { it() }
        }
    }

    @Test
    fun `base detail is separated from secondary sources and parse is never called`() {
        val server = FakePinnedServer(
            listOf(html("detail_multi_source.html"), json("search_fengbao.json"), json("auto_detail_fengbao.json")),
        )
        val loader = loader(server)

        val base = loader.loadDetail("1001") as VodDetailResult.Success
        assertEquals("合成多来源剧集", base.detail.title)
        assertEquals(2024, base.detail.year)
        assertTrue(base.detail.seasons.isEmpty())
        assertEquals(VodAsyncSourcesState.Idle, base.detail.sourcesState)
        assertEquals(1, server.requests.size)
        assertTrue(server.requests.none { it.contains("auto_search") })
        assertTrue(server.requests.none { it.contains("type=parse") })

        val loaded = loader.loadSecondarySourcesNow(request("1001")) as VodAsyncSourcesState.Loaded
        assertTrue(loaded.canPlayImmediately)
        assertTrue(loaded.groups.any { it.providerId == PomoSiteProfile.PROVIDER_FENGBAO && it.availability == VodSourceAvailability.AVAILABLE })
        assertEquals(3, server.requests.size)
        assertTrue(server.requests.none { it.contains("type=parse") })
        assertEquals(VodAsyncSourcesState.Idle, base.detail.sourcesState)
        assertEquals("合成多来源剧集", base.detail.title)
    }

    @Test
    fun `secondary failure leaves base metadata available`() {
        val server = FakePinnedServer(
            listOf(html("detail_multi_source.html"), VodSiteError.NetworkUnavailable),
        )
        val loader = loader(server)
        val base = loader.loadDetail("1001") as VodDetailResult.Success

        val failed = loader.loadSecondarySourcesNow(request("1001"))
        assertEquals(VodAsyncSourcesState.Failed(VodSiteError.NetworkUnavailable), failed)
        assertEquals("合成多来源剧集", base.detail.title)
        assertEquals(2024, base.detail.year)
        assertEquals(VodAsyncSourcesState.Idle, base.detail.sourcesState)
        assertEquals(1, server.requests.count { it.contains("/1001") })
        assertTrue(server.requests.none { it.contains("type=parse") })
    }

    @Test
    fun `same generation requests are debounced and merged`() {
        val scheduler = ManualSecondaryScheduler()
        val server = FakePinnedServer(
            listOf(json("search_fengbao.json"), json("auto_detail_fengbao.json")),
        )
        val loader = loader(server, scheduler = scheduler)
        val firstStates = mutableListOf<VodAsyncSourcesState>()
        val secondStates = mutableListOf<VodAsyncSourcesState>()
        val req = request("1001")

        loader.requestSecondarySources(req) { firstStates += it }
        loader.requestSecondarySources(req) { secondStates += it }

        assertEquals(1, scheduler.scheduleCalls)
        assertEquals(0, scheduler.executeCalls)
        assertTrue(server.requests.isEmpty())

        scheduler.runTimers()
        assertEquals(1, scheduler.executeCalls)
        scheduler.runWorkers()

        assertEquals(1, firstStates.size)
        assertEquals(1, secondStates.size)
        assertTrue(firstStates.single() is VodAsyncSourcesState.Loaded)
        assertEquals(firstStates.single(), secondStates.single())
        assertEquals(2, server.requests.size)
        assertTrue(server.requests.none { it.contains("type=parse") })
    }

    @Test
    fun `same work newer generation discards stale callback`() {
        val scheduler = ManualSecondaryScheduler()
        val server = FakePinnedServer(
            listOf(json("search_fengbao.json"), json("auto_detail_fengbao.json")),
        )
        val loader = loader(server, scheduler = scheduler)
        val staleStates = mutableListOf<VodAsyncSourcesState>()
        val freshStates = mutableListOf<VodAsyncSourcesState>()

        loader.requestSecondarySources(request("1001", generation = 1L)) { staleStates += it }
        loader.requestSecondarySources(request("1001", generation = 2L)) { freshStates += it }

        assertEquals(2, scheduler.scheduleCalls)
        scheduler.runTimers()
        scheduler.runWorkers()

        assertTrue(staleStates.isEmpty())
        assertEquals(1, freshStates.size)
        assertTrue(freshStates.single() is VodAsyncSourcesState.Loaded)
        assertEquals(2, server.requests.size)
    }

    @Test
    fun `switching works cancels earlier work and cancellation prevents callback`() {
        val scheduler = ManualSecondaryScheduler()
        val server = FakePinnedServer(
            listOf(json("search_fengbao.json"), json("auto_detail_fengbao.json")),
        )
        val loader = loader(server, scheduler = scheduler)
        val oldStates = mutableListOf<VodAsyncSourcesState>()
        val newStates = mutableListOf<VodAsyncSourcesState>()

        loader.requestSecondarySources(request("1001")) { oldStates += it }
        loader.requestSecondarySources(request("1002")) { newStates += it }

        scheduler.runTimers()
        scheduler.runWorkers()

        assertTrue(oldStates.isEmpty())
        assertEquals(1, newStates.size)
        assertTrue(newStates.single() is VodAsyncSourcesState.Loaded)
        assertEquals(2, server.requests.size)

        val cancelledStates = mutableListOf<VodAsyncSourcesState>()
        val handle = loader.requestSecondarySources(request("1003")) { cancelledStates += it }
        handle.cancel()
        scheduler.runTimers()
        scheduler.runWorkers()
        assertTrue(cancelledStates.isEmpty())
        assertEquals(2, server.requests.size)
    }

    @Test
    fun `tiantang 403 cooldown does not block fengbao and isolates breakers`() {
        val breaker = VodCircuitBreaker(1)
        val server = FakePinnedServer(
            listOf(
                json("search_fengbao_tiantang.json"),
                json("auto_detail_fengbao.json"),
                httpBytes(statusLine = "403 Forbidden", body = "地区受限".toByteArray(StandardCharsets.UTF_8)),
                json("search_fengbao_tiantang.json"),
                json("auto_detail_fengbao.json"),
            ),
        )
        val loader = loader(server, breaker = breaker)
        val req = request("1001")

        val first = loader.loadSecondarySourcesNow(req) as VodAsyncSourcesState.Loaded
        assertTrue(first.groups.any { it.providerId == PomoSiteProfile.PROVIDER_FENGBAO })
        assertTrue(loader.isProviderCoolingDown(PomoSiteProfile.PROVIDER_TIANTANG))
        assertFalse(loader.isProviderCoolingDown(PomoSiteProfile.PROVIDER_FENGBAO))
        assertTrue(breaker.isOpen(VodCircuitLayer.PLAYBACK_PROVIDER, PomoSiteProfile.PROVIDER_TIANTANG))
        assertFalse(breaker.isOpen(VodCircuitLayer.PLAYBACK_PROVIDER, PomoSiteProfile.PROVIDER_FENGBAO))
        assertFalse(breaker.isOpen(VodCircuitLayer.CATALOG_SITE, PomoSiteProfile.SITE_KEY))
        assertEquals(1, server.requests.count { it.contains("site=tiantang") })

        val second = loader.loadSecondarySourcesNow(req) as VodAsyncSourcesState.Loaded
        assertTrue(second.canPlayImmediately)
        assertTrue(second.groups.any { it.providerId == PomoSiteProfile.PROVIDER_FENGBAO })
        assertEquals(1, server.requests.count { it.contains("site=tiantang") })
        assertEquals(2, server.requests.count { it.contains("site=fengbao") })
        assertTrue(server.requests.none { it.contains("type=parse") })
    }

    @Test
    fun `open catalog breaker fast fails by default and releases half open probe exception`() {
        val breaker = VodCircuitBreaker(1)
        val firstResponse = httpBytes(statusLine = "500 Internal Server Error")
        var opens = 0
        val opener = PinnedControlConnectionOpener { _, _, _ ->
            opens += 1
            if (opens == 1) {
                PinnedControlConnectResult.Opened(
                    PinnedControlConnection(
                        input = ByteArrayInputStream(firstResponse),
                        output = ByteArrayOutputStream(),
                    ),
                )
            } else {
                val failingOutput = object : OutputStream() {
                    override fun write(b: Int) {
                        throw IllegalStateException("simulated output failure")
                    }
                }
                PinnedControlConnectResult.Opened(
                    PinnedControlConnection(
                        input = ByteArrayInputStream(ByteArray(0)),
                        output = failingOutput,
                    ),
                )
            }
        }
        val loader = PomoCatalogLoader(
            client = PinnedHttp1ControlClient(opener, clockMs = { 0L }),
            breaker = breaker,
        )

        val first = loader.loadCatalogPage(PomoSiteProfile.CATEGORY_DIANSHIJU) as PomoCatalogLoadResult.Failure
        assertEquals(VodLoadError.UPSTREAM, first.error)
        assertTrue(breaker.isOpen(VodCircuitLayer.CATALOG_SITE, PomoSiteProfile.SITE_KEY))

        val blocked = loader.loadCatalogPage(PomoSiteProfile.CATEGORY_DIANSHIJU) as PomoCatalogLoadResult.Failure
        assertEquals(VodLoadError.UPSTREAM, blocked.error)
        assertEquals(1, opens)
        assertTrue(breaker.isOpen(VodCircuitLayer.CATALOG_SITE, PomoSiteProfile.SITE_KEY))
        assertFalse(breaker.isHalfOpenProbeInFlight(VodCircuitLayer.CATALOG_SITE, PomoSiteProfile.SITE_KEY))

        assertThrows(IllegalStateException::class.java) {
            loader.loadCatalogPage(PomoSiteProfile.CATEGORY_DIANSHIJU, allowHalfOpenProbe = true)
        }
        assertEquals(2, opens)
        assertTrue(breaker.isOpen(VodCircuitLayer.CATALOG_SITE, PomoSiteProfile.SITE_KEY))
        assertFalse(breaker.isHalfOpenProbeInFlight(VodCircuitLayer.CATALOG_SITE, PomoSiteProfile.SITE_KEY))
    }

    @Test
    fun `prefiltered and match errors do not open catalog site breaker`() {
        val prefiltered = listOf(
            VodSiteError.NetworkUnavailable,
            VodSiteError.Timeout(VodRequestStage.RESOLVE),
            VodSiteError.GeoOrRoleBlocked,
            VodSiteError.SignedUrlExpired,
            VodSiteError.NoTrustedMatch,
            VodSiteError.AmbiguousMatch(2),
            VodSiteError.EmptyPlayableSources,
        )
        prefiltered.forEach { error ->
            val breaker = VodCircuitBreaker(1)
            val server = FakePinnedServer(listOf(error))
            val result = loader(server, breaker).loadAutoSearch("合成多来源剧集")
            assertTrue(result is PomoAutoSearchParseResult.Failure)
            assertEquals(error, (result as PomoAutoSearchParseResult.Failure).error)
            assertFalse("prefiltered error $error opened catalog breaker", breaker.isOpen(VodCircuitLayer.CATALOG_SITE, PomoSiteProfile.SITE_KEY))
            assertEquals(0, breaker.consecutiveFailures(VodCircuitLayer.CATALOG_SITE, PomoSiteProfile.SITE_KEY))
        }

        val ambiguousBreaker = VodCircuitBreaker(1)
        val ambiguousServer = FakePinnedServer(listOf(json("search_ambiguous.json")))
        val ambiguous = loader(ambiguousServer, ambiguousBreaker).loadSecondarySourcesNow(
            request("1001", area = null),
        )
        assertTrue(ambiguous is VodAsyncSourcesState.Ambiguous)
        assertFalse(ambiguous.canPlayImmediately)
        assertFalse(ambiguousBreaker.isOpen(VodCircuitLayer.CATALOG_SITE, PomoSiteProfile.SITE_KEY))

        val noMatchBreaker = VodCircuitBreaker(1)
        val noMatchServer = FakePinnedServer(listOf(json("search_not_found.json")))
        val noMatch = loader(noMatchServer, noMatchBreaker).loadSecondarySourcesNow(request("1001"))
        assertTrue(noMatch is VodAsyncSourcesState.NoMatch)
        assertFalse(noMatchBreaker.isOpen(VodCircuitLayer.CATALOG_SITE, PomoSiteProfile.SITE_KEY))
    }

    @Test
    fun `fengbao resolves from in memory direct media with empty play page`() {
        val server = FakePinnedServer(
            listOf(json("search_fengbao.json"), json("auto_detail_fengbao.json")),
        )
        val loader = loader(server, clockMs = { 1_000L })
        val state = loader.loadSecondarySourcesNow(request("1001")) as VodAsyncSourcesState.Loaded
        val ref = firstRef(state, PomoSiteProfile.PROVIDER_FENGBAO)
        val adapter = PomoSourceAdapter(loader, clockMs = { 1_000L })

        assertNull(ref.playPageUrl)
        val result = adapter.resolve(ref) as VodResolveResult.Success
        val candidate = result.session.candidates.single()
        assertEquals("https://media.pomo-fixture.example/fengbao/main-ep1.m3u8", candidate.url)
        assertNull(result.session.episodeRef.playPageUrl)
        assertEquals(emptyMap<String, String>(), candidate.headers)
        assertEquals(emptySet<String>(), candidate.allowedHeaderHosts)
        assertEquals(UrlSafetyState.VALIDATED_HTTPS, candidate.urlSafety)
        assertEquals(1_000L, result.session.resolvedAtMs)
        assertEquals(1_000L + PomoSourceAdapter.DEFAULT_TTL_MS, result.session.expiresAtMs)
        assertEquals(2, server.requests.size)
    }

    @Test
    fun `xigua resolves non signed play page with short ttl and no site headers`() {
        val server = FakePinnedServer(
            listOf(
                json("search_xigua.json"),
                json("auto_detail_xigua.json"),
                html("play_inline.html"),
            ),
        )
        val loader = loader(server, clockMs = { 5_000L })
        val state = loader.loadSecondarySourcesNow(request("1001")) as VodAsyncSourcesState.Loaded
        val ref = xiguaAdapterRef(state)
        val adapter = PomoSourceAdapter(loader, clockMs = { 5_000L })

        assertTrue(ref.playPageUrl!!.startsWith("https://pomo.mom/?plugin=plyr_player&gid="))
        val result = adapter.resolve(ref) as VodResolveResult.Success
        val candidate = result.session.candidates.single()
        assertEquals("https://media.pomo-fixture.example/xigua/master.m3u8", candidate.url)
        assertEquals(ref.playPageUrl, result.session.episodeRef.playPageUrl)
        assertEquals(emptyMap<String, String>(), candidate.headers)
        assertEquals(PomoSourceAdapter.MIME_HLS, candidate.mimeType)
        assertEquals(5_000L + PomoSourceAdapter.DEFAULT_TTL_MS, result.session.expiresAtMs)
        assertEquals(3, server.requests.size)
        assertTrue(server.requests.none { it.contains("type=parse") })
    }

    @Test
    fun `xigua 403 is surfaced without adapter-level refetch loop`() {
        val server = FakePinnedServer(
            listOf(
                json("search_xigua.json"),
                json("auto_detail_xigua.json"),
                httpBytes(statusLine = "403 Forbidden"),
            ),
        )
        val loader = loader(server)
        val state = loader.loadSecondarySourcesNow(request("1001")) as VodAsyncSourcesState.Loaded
        val ref = xiguaAdapterRef(state)
        val adapter = PomoSourceAdapter(loader)

        val result = adapter.resolve(ref) as VodResolveResult.Failure
        assertEquals(StreamResolveError.HTTP_FORBIDDEN, result.error)
        assertEquals(1, server.requests.count { it.contains("plugin=plyr_player") })
        assertTrue(server.requests.none { it.contains("type=parse") })
    }

    @Test
    fun `tiantang cooldown is provider scoped and does not block xigua`() {
        val breaker = VodCircuitBreaker(1)
        val server = FakePinnedServer(
            listOf(
                httpBytes(statusLine = "403 Forbidden"),
                json("search_xigua.json"),
                json("auto_detail_xigua.json"),
            ),
        )
        val loader = loader(server, breaker = breaker)
        val cooled = loader.loadAutoDetail("1001", "tiantang", "t1001", "tiantang")
        assertEquals(
            VodSiteError.GeoOrRoleBlocked,
            (cooled as PomoAutoDetailParseResult.Failure).error,
        )
        assertTrue(loader.isProviderCoolingDown(PomoSiteProfile.PROVIDER_TIANTANG))

        val loaded = loader.loadSecondarySourcesNow(request("1001")) as VodAsyncSourcesState.Loaded
        assertTrue(loaded.canPlayImmediately)
        assertTrue(loaded.groups.any { it.providerId == PomoSiteProfile.PROVIDER_XIGUA })
        assertFalse(breaker.isOpen(VodCircuitLayer.PLAYBACK_PROVIDER, PomoSiteProfile.PROVIDER_XIGUA))
    }

    @Test
    fun `xigua 401 is surfaced without adapter-level refetch`() {
        val server = FakePinnedServer(
            listOf(
                json("search_xigua.json"),
                json("auto_detail_xigua.json"),
                httpBytes(statusLine = "401 Unauthorized"),
            ),
        )
        val loader = loader(server)
        val state = loader.loadSecondarySourcesNow(request("1001")) as VodAsyncSourcesState.Loaded
        val ref = xiguaAdapterRef(state)
        val adapter = PomoSourceAdapter(loader)

        val result = adapter.resolve(ref) as VodResolveResult.Failure
        assertEquals(StreamResolveError.AUTH_UNAVAILABLE, result.error)
        assertEquals(1, server.requests.count { it.contains("plugin=plyr_player") })
    }

    @Test
    fun `xigua tls and 404 failures are not refetched`() {
        val server = FakePinnedServer(
            listOf(
                json("search_xigua.json"),
                json("auto_detail_xigua.json"),
                VodSiteError.TlsOrSafetyReject("certificate fixture"),
                httpBytes(statusLine = "404 Not Found"),
            ),
        )
        val loader = loader(server)
        val state = loader.loadSecondarySourcesNow(request("1001")) as VodAsyncSourcesState.Loaded
        val ref = xiguaAdapterRef(state)
        val adapter = PomoSourceAdapter(loader)

        val opensBefore = server.openCalls
        val tls = adapter.resolve(ref) as VodResolveResult.Failure
        assertEquals(StreamResolveError.UNSUPPORTED_SOURCE, tls.error)
        assertEquals(opensBefore + 1, server.openCalls)

        val opensAfterTls = server.openCalls
        val notFound = adapter.resolve(ref) as VodResolveResult.Failure
        assertEquals(StreamResolveError.HTTP_NOT_FOUND, notFound.error)
        assertEquals(opensAfterTls + 1, server.openCalls)
    }

    @Test
    fun `xigua missing inline page with aggregate requirement is unsupported without parse or cooldown`() {
        val breaker = VodCircuitBreaker(1)
        val server = FakePinnedServer(
            listOf(
                json("search_xigua.json"),
                json("auto_detail_xigua.json"),
                html("play_missing_source.html"),
            ),
        )
        val loader = loader(server, breaker = breaker)
        val state = loader.loadSecondarySourcesNow(request("1001")) as VodAsyncSourcesState.Loaded
        val ref = xiguaAdapterRef(state)
        val adapter = PomoSourceAdapter(loader)

        val result = adapter.resolve(ref) as VodResolveResult.Failure
        assertEquals(StreamResolveError.UNSUPPORTED_SOURCE, result.error)
        assertEquals("playback page requires aggregate sources", result.message)
        assertEquals("aggregate_required", result.detailCode)
        assertEquals(1, server.requests.count { it.contains("plugin=plyr_player") })
        assertTrue(server.requests.none { it.contains("type=parse") })
        assertFalse(breaker.isOpen(VodCircuitLayer.PLAYBACK_PROVIDER, PomoSiteProfile.PROVIDER_XIGUA))
    }

    @Test
    fun `xigua 429 and 5xx keep rate limit and network semantics`() {
        for ((statusLine, expectedError, expectedDetail) in listOf(
            Triple("429 Too Many Requests", StreamResolveError.HTTP_RATE_LIMITED, "http_429"),
            Triple("500 Internal Server Error", StreamResolveError.NETWORK_ERROR, "http_5xx"),
            Triple("503 Service Unavailable", StreamResolveError.NETWORK_ERROR, "http_5xx"),
        )) {
            val server = FakePinnedServer(
                listOf(
                    json("search_xigua.json"),
                    json("auto_detail_xigua.json"),
                    httpBytes(statusLine = statusLine),
                ),
            )
            val loader = loader(server)
            val state = loader.loadSecondarySourcesNow(request("1001")) as VodAsyncSourcesState.Loaded
            val ref = xiguaAdapterRef(state)
            val result = PomoSourceAdapter(loader).resolve(ref) as VodResolveResult.Failure
            assertEquals(statusLine, expectedError, result.error)
            assertEquals(statusLine, expectedDetail, result.detailCode)
            assertEquals(statusLine, 1, server.requests.count { it.contains("plugin=plyr_player") })
            assertTrue(server.requests.none { it.contains("type=parse") })
        }
    }

    @Test
    fun `fengbao failures pass through site error and diagnostics`() {
        val sourceId = PomoParser.sourceId(
            providerId = PomoSiteProfile.PROVIDER_FENGBAO,
            sourceName = "fengbao",
            recordId = "f1001",
            routeKey = "route",
        )
        val ref = VodEpisodeRef(
            siteKey = PomoSiteProfile.SITE_KEY,
            workId = "1001",
            sourceId = sourceId,
            episodeId = "f1001-ep1",
            playPageUrl = null,
            providerId = PomoSiteProfile.PROVIDER_FENGBAO,
        )
        val cases = listOf(
            Triple(httpBytes(statusLine = "403 Forbidden"), StreamResolveError.HTTP_FORBIDDEN, "http_forbidden"),
            Triple(httpBytes(statusLine = "429 Too Many Requests"), StreamResolveError.HTTP_RATE_LIMITED, "http_429"),
            Triple(httpBytes(statusLine = "500 Internal Server Error"), StreamResolveError.NETWORK_ERROR, "http_5xx"),
            Triple(VodSiteError.Timeout(VodRequestStage.RESOLVE), StreamResolveError.NETWORK_ERROR, "timeout"),
        )
        for ((failureResponse, expectedError, expectedDetail) in cases) {
            val server = FakePinnedServer(listOf(failureResponse))
            val loader = loader(server)
            val result = PomoSourceAdapter(loader).resolve(ref) as VodResolveResult.Failure
            assertEquals(expectedError, result.error)
            assertEquals(expectedDetail, result.detailCode)
            assertTrue(server.requests.none { it.contains("type=parse") })
        }
    }

    @Test
    fun `fengbao direct media cache expires and refetches after ttl`() {
        var now = 0L
        val server = FakePinnedServer(
            listOf(
                json("search_fengbao.json"),
                json("auto_detail_fengbao.json"),
                json("auto_detail_fengbao.json"),
            ),
        )
        val loader = loader(
            server,
            clockMs = { now },
            sourceCacheTtlMs = 100L,
        )
        val state = loader.loadSecondarySourcesNow(request("1001")) as VodAsyncSourcesState.Loaded
        val ref = firstRef(state, PomoSiteProfile.PROVIDER_FENGBAO)
        val adapter = PomoSourceAdapter(loader, clockMs = { now })

        assertTrue(adapter.resolve(ref) is VodResolveResult.Success)
        assertEquals(2, server.requests.size)

        now = 101L
        assertTrue(adapter.resolve(ref) is VodResolveResult.Success)
        assertEquals(3, server.requests.size)
    }

    @Test
    fun `fengbao direct media cache evicts the oldest entry beyond capacity`() {
        val server = FakePinnedServer(
            listOf(
                json("search_fengbao.json"),
                json("auto_detail_fengbao.json"),
                json("search_fengbao.json"),
                json("auto_detail_fengbao.json"),
                json("auto_detail_fengbao.json"),
            ),
        )
        val loader = loader(server, sourceCacheMaxEntries = 1)
        val firstState = loader.loadSecondarySourcesNow(request("1001")) as VodAsyncSourcesState.Loaded
        val firstRef = firstRef(firstState, PomoSiteProfile.PROVIDER_FENGBAO)
        loader.loadSecondarySourcesNow(request("2001"))
        val adapter = PomoSourceAdapter(loader)

        assertTrue(adapter.resolve(firstRef) is VodResolveResult.Success)
        assertEquals(5, server.requests.size)
    }

    @Test
    fun `invalidate site clears fengbao direct media cache`() {
        val server = FakePinnedServer(
            listOf(
                json("search_fengbao.json"),
                json("auto_detail_fengbao.json"),
                json("auto_detail_fengbao.json"),
            ),
        )
        val loader = loader(server)
        val state = loader.loadSecondarySourcesNow(request("1001")) as VodAsyncSourcesState.Loaded
        val ref = firstRef(state, PomoSiteProfile.PROVIDER_FENGBAO)
        val adapter = PomoSourceAdapter(loader)

        assertTrue(adapter.resolve(ref) is VodResolveResult.Success)
        assertEquals(2, server.requests.size)

        loader.invalidateSite(PomoSiteProfile.SITE_KEY)
        assertTrue(adapter.resolve(ref) is VodResolveResult.Success)
        assertEquals(3, server.requests.size)
    }
}
