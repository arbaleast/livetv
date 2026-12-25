package com.livetv.android.data.vod

import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.UrlSafetyState
import com.livetv.android.domain.vod.VodCircuitBreaker
import com.livetv.android.domain.vod.VodCircuitLayer
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import com.livetv.android.domain.vod.VodSessionController
import java.io.File
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Ncat22CatalogLoaderAndAdapterTest {

    private fun fixture(name: String): String =
        File("src/test/resources/vod/ncat22/$name").readText(Charsets.UTF_8)

    private fun fixtureResponse(name: String): ByteArray =
        httpBytes(body = fixture(name).toByteArray(Charsets.UTF_8))

    private fun playbackPage(token: String): ByteArray {
        val html = fixture("play_inline.html").replace("fixture-token-0001", token)
        return httpBytes(body = html.toByteArray(Charsets.UTF_8))
    }

    private fun ref(providerId: String = "prov_main"): VodEpisodeRef = VodEpisodeRef(
        siteKey = Ncat22SiteProfile.SITE_KEY,
        workId = "ncat_movie_1001",
        sourceId = "src_main",
        episodeId = "ep_01",
        playPageUrl = "/play/ncat_movie_1001-src_main-ep_01.html",
        providerId = providerId,
    )

    @Test
    fun `catalog detail playback resolves through the full offline loop`() {
        val server = FakePinnedServer()
        server.enqueueRaw(fixtureResponse("catalog_movie_hot.html"))
        server.enqueueRaw(fixtureResponse("detail_multi_source.html"))
        server.enqueueRaw(fixtureResponse("play_inline.html"))

        val loader = Ncat22CatalogLoader(PinnedHttp1ControlClient(server))
        val catalog = loader.loadCatalogPage("movie")
        assertTrue(catalog is Ncat22CatalogLoadResult.Success)
        val page = (catalog as Ncat22CatalogLoadResult.Success).page
        assertEquals(listOf("ncat_movie_1001", "ncat_movie_1002"), page.works.map { it.workId })
        assertFalse(page.hasMore)
        assertEquals(1, page.rejectedPosterCount)

        val detail = loader.loadDetail(page.works.first().workId)
        assertTrue(detail is VodDetailResult.Success)
        val work = (detail as VodDetailResult.Success).detail
        assertEquals("合成多线路影片", work.title)
        val loaded = work.sourcesState as com.livetv.android.domain.vod.VodAsyncSourcesState.Loaded
        assertEquals(
            mapOf("src_main" to "主线A", "src_backup" to "备用B"),
            loaded.groups.associate { it.sourceId to it.displayName },
        )
        val episode = loaded.groups.flatMap { it.episodes }.first {
            it.ref.sourceId == "src_main" && it.ref.episodeId == "ep_01"
        }
        assertEquals("/play/ncat_movie_1001-src_main-ep_01.html", episode.ref.playPageUrl)
        assertEquals("prov_main", episode.ref.providerId)

        val adapter = Ncat22SourceAdapter(loader, clockMs = { 1_000L }, ttlMs = 30_000L)
        val resolved = adapter.resolve(episode.ref)
        assertTrue(resolved is VodResolveResult.Success)
        val session = (resolved as VodResolveResult.Success).session
        val candidate = session.candidates.single()
        assertEquals(
            "https://media.example.invalid/live/ncat22/fixture.m3u8?token=fixture-token-0001&expires=0",
            candidate.url,
        )
        assertEquals(UrlSafetyState.VALIDATED_HTTPS, candidate.urlSafety)
        assertEquals("application/vnd.apple.mpegurl", candidate.mimeType)
        assertTrue(candidate.headers.isEmpty())
        assertTrue(candidate.allowedHeaderHosts.isEmpty())
        assertEquals(1_000L, session.resolvedAtMs)
        assertEquals(31_000L, session.expiresAtMs)
        assertEquals("/play/ncat_movie_1001-src_main-ep_01.html", session.episodeRef.playPageUrl)
        assertFalse(session.episodeRef.playPageUrl!!.contains(".m3u8", ignoreCase = true))
        assertEquals("prov_main", session.episodeRef.providerId)

        assertEquals(3, server.openCalls)
        assertEquals(3, server.closes)
        assertTrue(server.requests[0].contains("GET /channel/1.html HTTP/1.1"))
        assertTrue(server.requests[0].contains("Host: www.ncat22.com"))
        assertTrue(server.requests[0].contains("User-Agent:"))
        assertTrue(server.requests[0].contains("Accept-Encoding: gzip"))
        assertFalse(server.requests[0].contains("Range:", ignoreCase = true))
        assertTrue(server.requests[1].contains("GET /detail/ncat_movie_1001.html HTTP/1.1"))
        assertTrue(
            server.requests[2].contains(
                "GET /play/ncat_movie_1001-src_main-ep_01.html HTTP/1.1",
            ),
        )
    }

    @Test
    fun `signed 403 re-fetches the play page once then stops and stale generations are rejected`() {
        val server = FakePinnedServer()
        server.enqueueRaw(playbackPage("fixture-token-0001"))
        server.enqueueRaw(playbackPage("fixture-token-0002"))
        server.enqueueRaw(playbackPage("fixture-token-0003"))

        val adapter = Ncat22SourceAdapter(
            Ncat22CatalogLoader(PinnedHttp1ControlClient(server)),
        )
        val first = adapter.resolve(ref())
        assertTrue(first is VodResolveResult.Success)

        val controller = VodSessionController(
            (first as VodResolveResult.Success).session.candidates,
        )
        val initial = controller.initial() as VodSessionController.Decision.PlayLine
        val oldGeneration = initial.loadGeneration

        val reResolve = controller.onForbidden(initial.candidate.url, isSignedUrl = true)
        assertTrue(reResolve is VodSessionController.Decision.ReResolve)
        assertFalse(controller.isLoadCurrent(oldGeneration))
        assertTrue(
            controller.isLoadCurrent(
                (reResolve as VodSessionController.Decision.ReResolve).loadGeneration,
            ),
        )

        val second = adapter.resolve(first.session.episodeRef)
        assertTrue(second is VodResolveResult.Success)
        val recovered = controller.onReResolveResult(second)
        assertTrue(recovered is VodSessionController.Decision.PlayLine)
        val recoveredLine = recovered as VodSessionController.Decision.PlayLine
        assertNotEquals(initial.candidate.url, recoveredLine.candidate.url)

        val exhausted = controller.onForbidden(recoveredLine.candidate.url, isSignedUrl = true)
        assertTrue(exhausted is VodSessionController.Decision.Fatal)
        assertEquals(
            StreamResolveError.HTTP_FORBIDDEN,
            (exhausted as VodSessionController.Decision.Fatal).error,
        )
        assertEquals(2, server.openCalls)
    }

    @Test
    fun `tls and not-found failures do not trigger a second fetch and never leak upstream text`() {
        val tlsServer = FakePinnedServer()
        tlsServer.enqueueError(VodSiteError.TlsOrSafetyReject("fixture-secret-cert"))
        val tls = Ncat22SourceAdapter(
            Ncat22CatalogLoader(PinnedHttp1ControlClient(tlsServer)),
        ).resolve(ref())
        assertTrue(tls is VodResolveResult.Failure)
        val tlsFailure = tls as VodResolveResult.Failure
        assertEquals(StreamResolveError.UNSUPPORTED_SOURCE, tlsFailure.error)
        assertFalse(tlsFailure.message.contains("fixture-secret"))
        assertEquals(1, tlsServer.openCalls)

        val notFoundServer = FakePinnedServer()
        notFoundServer.enqueueRaw(
            httpBytes(
                statusLine = "404 Not Found",
                body = "SENSITIVE_UPSTREAM_BODY fixture-token-0001".toByteArray(StandardCharsets.UTF_8),
            ),
        )
        val notFound = Ncat22SourceAdapter(
            Ncat22CatalogLoader(PinnedHttp1ControlClient(notFoundServer)),
        ).resolve(ref())
        assertTrue(notFound is VodResolveResult.Failure)
        notFound as VodResolveResult.Failure
        assertEquals(StreamResolveError.HTTP_NOT_FOUND, notFound.error)
        assertFalse(notFound.message.contains("SENSITIVE_UPSTREAM_BODY"))
        assertFalse(notFound.message.contains("fixture-token-0001"))
        assertEquals(1, notFoundServer.openCalls)
    }

    @Test
    fun `url policy accepts public ipv4 literals and rejects private reserved and downgrade addresses`() {
        assertTrue(
            VodUrlSafetyPolicy.isAllowed(
                "https://8.8.8.8/live/ncat22/a.m3u8?token=fixture-token-0001",
            ),
        )
        val rejected = listOf(
            "https://127.0.0.1/live/a.m3u8",
            "https://10.0.0.1/live/a.m3u8",
            "https://192.168.1.10/live/a.m3u8",
            "https://169.254.1.2/live/a.m3u8",
            "https://192.0.2.10/live/a.m3u8",
            "https://198.51.100.10/live/a.m3u8",
            "https://203.0.113.10/live/a.m3u8",
            "https://[::1]/live/a.m3u8",
            "http://8.8.8.8/live/a.m3u8",
        )
        rejected.forEach { url ->
            assertFalse("expected rejected: $url", VodUrlSafetyPolicy.isAllowed(url))
        }

        val server = FakePinnedServer()
        server.enqueueRaw(
            httpBytes(
                statusLine = "302 Found",
                headers = listOf("Location" to "http://www.ncat22.com/channel/1.html"),
            ),
        )
        val result = Ncat22CatalogLoader(PinnedHttp1ControlClient(server))
            .loadCatalogPage("movie")
        assertTrue(result is Ncat22CatalogLoadResult.Failure)
        assertTrue((result as Ncat22CatalogLoadResult.Failure).siteError is VodSiteError.TlsOrSafetyReject)
        assertEquals(1, server.openCalls)
    }

    @Test
    fun `cross host 302 opens a new connection and clears site headers`() {
        val server = FakePinnedServer()
        server.enqueueRaw(
            httpBytes(
                statusLine = "302 Found",
                headers = listOf("Location" to "https://cdn.example.invalid/leak?x=1"),
            ),
        )
        server.enqueueRaw(fixtureResponse("catalog_movie_hot.html"))

        val result = Ncat22CatalogLoader(PinnedHttp1ControlClient(server))
            .loadCatalogPage("movie")
        assertTrue(result is Ncat22CatalogLoadResult.Success)
        assertEquals(2, server.openCalls)
        assertEquals(2, server.closes)
        assertTrue(server.requests[0].contains("User-Agent:"))
        assertFalse(server.requests[1].contains("User-Agent:", ignoreCase = true))
        assertTrue(server.requests[1].contains("Host: cdn.example.invalid"))
        assertTrue(server.requests[1].startsWith("GET /leak?x=1 HTTP/1.1"))
    }

    @Test
    fun `open circuit fails fast and releases the explicit half-open probe on timeout and success`() {
        val breaker = VodCircuitBreaker()
        val layer = VodCircuitLayer.CATALOG_SITE
        val key = Ncat22SiteProfile.SITE_KEY
        repeat(3) {
            breaker.recordFailure(
                layer,
                key,
                VodSiteError.HttpStatus(500, VodRequestStage.CATALOG),
            )
        }
        assertTrue(breaker.isOpen(layer, key))

        val server = FakePinnedServer()
        val loader = Ncat22CatalogLoader(
            client = PinnedHttp1ControlClient(server),
            breaker = breaker,
        )
        val blocked = loader.loadCatalogPage("movie")
        assertTrue(blocked is Ncat22CatalogLoadResult.Failure)
        assertEquals(0, server.openCalls)

        server.enqueueError(VodSiteError.Timeout(VodRequestStage.CATALOG))
        val timedOut = loader.loadCatalogPage("movie", allowHalfOpenProbe = true)
        assertTrue(timedOut is Ncat22CatalogLoadResult.Failure)
        assertEquals(1, server.openCalls)
        assertTrue(breaker.isOpen(layer, key))
        assertFalse(breaker.isHalfOpenProbeInFlight(layer, key))

        server.enqueueRaw(fixtureResponse("catalog_movie_hot.html"))
        val recovered = loader.loadCatalogPage("movie", allowHalfOpenProbe = true)
        assertTrue(recovered is Ncat22CatalogLoadResult.Success)
        assertFalse(breaker.isOpen(layer, key))
        assertEquals(0, breaker.consecutiveFailures(layer, key))
    }

    @Test
    fun `geo blocks and timeouts do not count toward the catalog breaker`() {
        val breaker = VodCircuitBreaker()
        val layer = VodCircuitLayer.CATALOG_SITE
        val key = Ncat22SiteProfile.SITE_KEY
        val server = FakePinnedServer()
        repeat(3) { server.enqueueRaw(fixtureResponse("play_geo_blocked.html")) }
        server.enqueueError(VodSiteError.Timeout(VodRequestStage.CATALOG))

        val loader = Ncat22CatalogLoader(
            client = PinnedHttp1ControlClient(server),
            breaker = breaker,
        )
        repeat(3) {
            val result = loader.loadPlayDetail("ncat_movie_1001")
            assertTrue(result is Ncat22DetailResult.Failure)
            assertEquals(VodSiteError.GeoOrRoleBlocked, (result as Ncat22DetailResult.Failure).error)
        }
        val timedOut = loader.loadCatalogPage("movie")
        assertTrue(timedOut is Ncat22CatalogLoadResult.Failure)
        assertTrue((timedOut as Ncat22CatalogLoadResult.Failure).siteError is VodSiteError.Timeout)

        assertEquals(0, breaker.consecutiveFailures(layer, key))
        assertFalse(breaker.isOpen(layer, key))
    }

    @Test
    fun `resolved session keeps signed media transient and canonical playback reference`() {
        val server = FakePinnedServer()
        val loader = Ncat22CatalogLoader(PinnedHttp1ControlClient(server))
        val adapter = Ncat22SourceAdapter(loader, clockMs = { 1_000L }, ttlMs = 30_000L)

        val withToken = ref().copy(
            playPageUrl = "/play/ncat_movie_1001-src_main-ep_01.html?token=leak",
        )
        val rejected = adapter.resolve(withToken)
        assertTrue(rejected is VodResolveResult.Failure)
        assertEquals(
            StreamResolveError.UNSUPPORTED_SOURCE,
            (rejected as VodResolveResult.Failure).error,
        )
        assertEquals(0, server.openCalls)

        val absolute = ref().copy(
            playPageUrl = Ncat22SiteProfile.playPageUrl(
                "ncat_movie_1001",
                "src_main",
                "ep_01",
            ),
        )
        server.enqueueRaw(fixtureResponse("play_inline.html"))
        val resolved = adapter.resolve(absolute)
        assertTrue(resolved is VodResolveResult.Success)
        val session = (resolved as VodResolveResult.Success).session
        assertEquals("/play/ncat_movie_1001-src_main-ep_01.html", session.episodeRef.playPageUrl)
        assertFalse(session.episodeRef.playPageUrl!!.contains("token"))
        assertEquals("prov_main", session.episodeRef.providerId)
        assertTrue(session.candidates.single().url.contains("fixture-token-0001"))
        assertEquals(1_000L, session.resolvedAtMs)
        assertEquals(31_000L, session.expiresAtMs)

        val blankProvider = adapter.resolve(ref(providerId = ""))
        assertTrue(blankProvider is VodResolveResult.Failure)
        assertEquals(
            StreamResolveError.PARSE_ERROR,
            (blankProvider as VodResolveResult.Failure).error,
        )
        assertEquals(1, server.openCalls)

        val mismatchedPath = ref().copy(
            playPageUrl = Ncat22SiteProfile.playPageUrl(
                "ncat_movie_1001",
                "src_main",
                "ep_02",
            ),
        )
        val mismatched = adapter.resolve(mismatchedPath)
        assertTrue(mismatched is VodResolveResult.Failure)
        assertEquals(1, server.openCalls)
    }

    @Test
    fun `search loader propagates the keyword and extracted t token`() {
        val server = FakePinnedServer()
        server.enqueueRaw(fixtureResponse("search_with_token.html"))
        server.enqueueRaw(fixtureResponse("search_with_token.html"))
        val loader = Ncat22CatalogLoader(PinnedHttp1ControlClient(server))

        val first = loader.loadSearchPage("合成")
        assertTrue(first is Ncat22SearchParseResult.Success)
        val page = (first as Ncat22SearchParseResult.Success).page
        assertEquals("fixture-token-0001", page.token)
        assertEquals(listOf("ncat_search_3001", "ncat_search_3002"), page.works.map { it.workId })
        assertTrue(server.requests[0].contains("GET /search?k=%E5%90%88%E6%88%90 HTTP/1.1"))
        assertFalse(server.requests[0].contains("&t="))

        val again = loader.loadSearchPage("合成", token = page.token)
        assertTrue(again is Ncat22SearchParseResult.Success)
        assertTrue(
            server.requests[1].contains(
                "GET /search?k=%E5%90%88%E6%88%90&t=fixture-token-0001 HTTP/1.1",
            ),
        )
    }

    @Test
    fun `adapter maps rate limit and server errors with diagnostics`() {
        for ((code, expectedError) in listOf(
            401 to StreamResolveError.AUTH_UNAVAILABLE,
            429 to StreamResolveError.HTTP_RATE_LIMITED,
            500 to StreamResolveError.NETWORK_ERROR,
            503 to StreamResolveError.NETWORK_ERROR,
        )) {
            val server = FakePinnedServer()
            server.enqueueRaw(httpBytes(statusLine = "$code Error"))
            val result = Ncat22SourceAdapter(
                Ncat22CatalogLoader(PinnedHttp1ControlClient(server)),
            ).resolve(ref()) as VodResolveResult.Failure
            assertEquals("http $code", expectedError, result.error)
            assertEquals("http $code", code, result.httpCode)
            val expectedDetail = when (code) {
                401 -> "auth_unavailable"
                429 -> "http_429"
                else -> "http_5xx"
            }
            assertEquals("http $code", expectedDetail, result.detailCode)
        }
    }
}
