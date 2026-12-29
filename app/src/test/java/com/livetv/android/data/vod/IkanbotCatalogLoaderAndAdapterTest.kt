package com.livetv.android.data.vod

import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.UrlSafetyState
import com.livetv.android.domain.vod.VodCircuitBreaker
import com.livetv.android.domain.vod.VodCircuitLayer
import com.livetv.android.domain.vod.VodControlCancellation
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodRequestHeaderPolicy
import com.livetv.android.domain.vod.VodRequestPolicy
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSiteEndpointConfig
import com.livetv.android.domain.vod.VodSiteGate
import com.livetv.android.domain.vod.VodSiteRegistry
import com.livetv.android.domain.vod.VodTraceRecorder
import com.livetv.android.domain.vod.VodTraceContext
import com.livetv.android.domain.vod.VodTraceStage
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

/**
 * `IkanbotCatalogLoader` 与 `IkanbotSourceAdapter` 的组合离线测试。
 *
 * 目录页 -> 详情页 -> getResN -> 来源分组/解析会话全部复用合成 Fixture 与内存
 * `FakePinnedServer`；不创建 Socket、不访问外部网络，也不修改运行时门禁。
 */
class IkanbotCatalogLoaderAndAdapterTest {

    @Test
    fun `catalog first page and cursor page use endpoint policy and parser`() {
        val server = FakePinnedServer()
        server.enqueueRaw(httpBytes(body = fixture("catalog_movie_hot.html").toByteArray(StandardCharsets.UTF_8)))
        server.enqueueRaw(httpBytes(body = fixture("catalog_movie_page2.html").toByteArray(StandardCharsets.UTF_8)))
        val loader = loader(server)

        val first = loader.loadCatalogPage("movie", null) as IkanbotCatalogLoadResult.Success
        assertEquals(1, first.pageNumber)
        assertNull(first.pageCursor)
        assertEquals(2, first.page.works.size)
        assertEquals("movie-1001", first.page.works[0].workId)
        assertEquals("/play/movie-1001", first.page.works[0].detailPageUrl)
        assertEquals("p-2", first.page.nextPageCursor)
        assertTrue(first.page.hasMore)

        val second = loader.loadCatalogPage("movie", "p-2") as IkanbotCatalogLoadResult.Success
        assertEquals(2, second.pageNumber)
        assertEquals("p-2", second.pageCursor)
        assertEquals(1, second.page.works.size)
        assertEquals("movie-2001", second.page.works[0].workId)
        assertNull(second.page.nextPageCursor)
        assertFalse(second.page.hasMore)

        assertEquals(2, server.openCalls)
        val firstRequest = server.requests[0]
        assertTrue(firstRequest.startsWith("GET /hot/index-movie-"))
        assertTrue(firstRequest.contains(".html HTTP/1.1\r\n"))
        assertTrue(firstRequest.contains("\r\nHost: www2.ikanbot.com\r\n"))
        assertTrue(firstRequest.contains("\r\nAccept-Encoding: gzip\r\n"))
        assertTrue(firstRequest.contains("\r\nUser-Agent:"))
        assertFalse(firstRequest.contains("\r\nRange:", ignoreCase = true))

        val secondRequest = server.requests[1]
        assertTrue(secondRequest.startsWith("GET /hot/index-movie-"))
        assertTrue(secondRequest.contains("-p-2.html HTTP/1.1\r\n"))
    }

    @Test
    fun `loadPage adapts to coordinator result and rejects invalid page before network`() {
        val server = FakePinnedServer()
        server.enqueueRaw(httpBytes(body = fixture("catalog_movie_page2.html").toByteArray(StandardCharsets.UTF_8)))
        val loader = loader(server)

        val success = loader.loadPage("movie", 2) as VodPageResult.Success
        assertEquals(2, success.page)
        assertEquals(1, success.works.size)
        assertFalse(success.hasMore)
        assertTrue(server.requests.single().contains("-p-2.html"))

        val invalid = loader.loadPage("movie", 0)
        assertEquals(VodPageResult.PageError(0, VodLoadError.PARSE), invalid)

        val badCategory = loader.loadCatalogPage("unknown", null) as IkanbotCatalogLoadResult.Failure
        assertEquals(VodLoadError.PARSE, badCategory.error)
        assertNull(badCategory.siteError)
        assertEquals(1, server.openCalls)
    }

    @Test
    fun `detail uses play page path and missing mtype fails closed`() {
        val server = FakePinnedServer()
        server.enqueueRaw(httpBytes(body = fixture("play_detail_movie.html").toByteArray(StandardCharsets.UTF_8)))
        server.enqueueRaw(httpBytes(body = fixture("play_detail_tv.html").toByteArray(StandardCharsets.UTF_8)))
        server.enqueueRaw(
            httpBytes(body = fixture("play_detail_missing_mtype.html").toByteArray(StandardCharsets.UTF_8)),
        )
        val loader = loader(server)

        val movie = loader.loadPlayDetail("movie-1001") as IkanbotDetailResult.Success
        assertEquals("movie-1001", movie.detail.videoId)
        assertEquals(1, movie.detail.mType)
        assertEquals("示例电影一", movie.detail.title)

        val tv = loader.loadPlayDetail("tv-2001") as IkanbotDetailResult.Success
        assertEquals(2, tv.detail.mType)
        assertEquals("示例剧集一", tv.detail.title)

        val missing = loader.loadPlayDetail("tv-2001") as IkanbotDetailResult.Success
        assertEquals("tv-2001", missing.detail.videoId)
        assertEquals(null, missing.detail.mType)

        assertTrue(server.requests[0].startsWith("GET /play/movie-1001 HTTP/1.1\r\n"))
        assertTrue(server.requests[1].startsWith("GET /play/tv-2001 HTTP/1.1\r\n"))
        assertEquals(3, server.openCalls)

        val invalid = loader.loadPlayDetail("../tv-2001") as IkanbotDetailResult.Failure
        assertEquals(
            VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "videoId"),
            invalid.error,
        )
        assertEquals(3, server.openCalls)
    }

    @Test
    fun `loadDetail triggers resolve and exposes loaded source groups and episodes`() {
        val server = FakePinnedServer()
        server.enqueueRaw(httpBytes(body = fixture("play_detail_movie.html").toByteArray(StandardCharsets.UTF_8)))
        server.enqueueRaw(httpBytes(body = fixture("getResN_multi_entry.json").toByteArray(StandardCharsets.UTF_8)))
        val loader = loader(server)

        val detail = loader.loadDetail("movie-1001", "/play/movie-1001") as VodDetailResult.Success
        assertEquals("示例电影一", detail.detail.title)
        assertEquals("movie-1001", detail.detail.workId)
        assertEquals("ikanbot", detail.detail.siteKey)
        val state = detail.detail.sourcesState as com.livetv.android.domain.vod.VodAsyncSourcesState.Loaded
        assertEquals(6, state.groups.sumOf { it.episodes.size })
        assertEquals(3, state.groups.size)
        assertTrue(state.canPlayImmediately)
        assertEquals("/play/movie-1001", state.groups.first().episodes.first().ref.playPageUrl)
        assertTrue(server.requests[0].startsWith("GET /play/movie-1001 HTTP/1.1\r\n"))
        assertTrue(server.requests[1].startsWith("GET /api/getResN?videoId=movie-1001&mtype=1 HTTP/1.1\r\n"))
        assertEquals(2, server.openCalls)
    }

    @Test
    fun `loadDetail resolves failure into explicit failed sources state instead of idle`() {
        val server = FakePinnedServer()
        server.enqueueRaw(httpBytes(body = fixture("play_detail_movie.html").toByteArray(StandardCharsets.UTF_8)))
        server.enqueueRaw(httpBytes(body = fixture("getResN_state_error.json").toByteArray(StandardCharsets.UTF_8)))
        val loader = loader(server)

        val detail = loader.loadDetail("movie-1001", "/play/movie-1001") as VodDetailResult.Success
        assertEquals("示例电影一", detail.detail.title)
        assertTrue(detail.detail.seasons.isEmpty())
        val state = detail.detail.sourcesState as com.livetv.android.domain.vod.VodAsyncSourcesState.Failed
        assertEquals(
            VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "state"),
            state.error,
        )
        assertEquals(2, server.openCalls)
    }

    @Test
    fun `loadDetail missing mtype returns detail failure instead of idle success`() {
        val server = FakePinnedServer()
        server.enqueueRaw(
            httpBytes(body = fixture("play_detail_missing_mtype.html").toByteArray(StandardCharsets.UTF_8)),
        )
        val loader = loader(server)

        val detail = loader.loadDetail("tv-2001", "/play/tv-2001") as VodDetailResult.Success
        assertTrue(detail.detail.sourcesState is com.livetv.android.domain.vod.VodAsyncSourcesState.Failed)
        assertEquals(3, server.openCalls)
    }

    @Test
    fun `loadDetail getResN uses DETAIL stage with resolve policy and trace stage B`() {
        VodTraceRecorder.clear()
        try {
            val server = FakePinnedServer()
            server.enqueueRaw(httpBytes(body = fixture("play_detail_movie.html").toByteArray(StandardCharsets.UTF_8)))
            server.enqueueRaw(httpBytes(body = fixture("getResN_multi_entry.json").toByteArray(StandardCharsets.UTF_8)))
            val (loader, fetcher) = recordingLoader(server)
            val sessionId = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 0L)

            val detail = VodControlCancellation.withScope(
                VodControlCancellation.Scope(trace = VodTraceContext(sessionId, 1)),
            ) {
                loader.loadDetail("movie-1001", "/play/movie-1001")
            }
            assertTrue(detail is VodDetailResult.Success)

            val resolveCall = fetcher.calls.single { it.url.contains("/api/getResN?") }
            val expected = IkanbotSiteProfile.requestPolicies().resolve.copy(stage = VodRequestStage.DETAIL)
            assertEquals(VodRequestStage.DETAIL, resolveCall.policy.stage)
            assertEquals(expected, resolveCall.policy)

            val trace = VodTraceRecorder.snapshot().single { it.sessionId == sessionId }
            assertEquals(listOf(VodTraceStage.B, VodTraceStage.B), trace.events.map { it.stage })
            assertEquals(listOf("ikanbot", "ikanbot"), trace.events.map { it.siteKey })
        } finally {
            VodTraceRecorder.clear()
        }
    }

    @Test
    fun `loadDetail mtype fallback keeps DETAIL stage for both getResN attempts`() {
        VodTraceRecorder.clear()
        try {
            val server = FakePinnedServer()
            server.enqueueRaw(
                httpBytes(body = fixture("play_detail_missing_mtype.html").toByteArray(StandardCharsets.UTF_8)),
            )
            server.enqueueRaw(
                httpBytes(body = fixture("getResN_state_error.json").toByteArray(StandardCharsets.UTF_8)),
            )
            server.enqueueRaw(
                httpBytes(body = fixture("getResN_multi_entry.json").toByteArray(StandardCharsets.UTF_8)),
            )
            val (loader, fetcher) = recordingLoader(server)
            val sessionId = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 0L)

            val detail = VodControlCancellation.withScope(
                VodControlCancellation.Scope(trace = VodTraceContext(sessionId, 1)),
            ) {
                loader.loadDetail("tv-2001", "/play/tv-2001")
            }
            assertTrue(detail is VodDetailResult.Success)

            val resolveCalls = fetcher.calls.filter { it.url.contains("/api/getResN?") }
            assertEquals(2, resolveCalls.size)
            assertTrue(resolveCalls[0].url.contains("videoId=tv-2001&mtype=2"))
            assertTrue(resolveCalls[1].url.contains("videoId=tv-2001&mtype=1"))
            val expected = IkanbotSiteProfile.requestPolicies().resolve.copy(stage = VodRequestStage.DETAIL)
            assertTrue(resolveCalls.all { it.policy == expected })

            val trace = VodTraceRecorder.snapshot().single { it.sessionId == sessionId }
            assertEquals(
                listOf(VodTraceStage.B, VodTraceStage.B, VodTraceStage.B),
                trace.events.map { it.stage },
            )
        } finally {
            VodTraceRecorder.clear()
        }
    }

    @Test
    fun `loadSources getResN uses RESOLVE stage and trace stage C`() {
        VodTraceRecorder.clear()
        try {
            val server = FakePinnedServer()
            server.enqueueRaw(httpBytes(body = fixture("play_detail_movie.html").toByteArray(StandardCharsets.UTF_8)))
            server.enqueueRaw(httpBytes(body = fixture("getResN_multi_entry.json").toByteArray(StandardCharsets.UTF_8)))
            val (loader, fetcher) = recordingLoader(server)
            val sessionId = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 0L)

            val result = VodControlCancellation.withScope(
                VodControlCancellation.Scope(trace = VodTraceContext(sessionId, 1)),
            ) {
                loader.loadSources("movie-1001")
            }
            assertTrue(result is IkanbotResolveParseResult.Success)

            val resolveCall = fetcher.calls.single { it.url.contains("/api/getResN?") }
            assertEquals(VodRequestStage.RESOLVE, resolveCall.policy.stage)
            assertEquals(IkanbotSiteProfile.requestPolicies().resolve, resolveCall.policy)

            val trace = VodTraceRecorder.snapshot().single { it.sessionId == sessionId }
            assertEquals(listOf(VodTraceStage.B, VodTraceStage.C), trace.events.map { it.stage })
        } finally {
            VodTraceRecorder.clear()
        }
    }

    @Test
    fun `adapter resolve getResN uses RESOLVE stage and trace stage C`() {
        VodTraceRecorder.clear()
        try {
            val server = FakePinnedServer()
            server.enqueueRaw(httpBytes(body = fixture("play_detail_movie.html").toByteArray(StandardCharsets.UTF_8)))
            server.enqueueRaw(httpBytes(body = fixture("getResN_multi_entry.json").toByteArray(StandardCharsets.UTF_8)))
            val fetcher = RecordingHttpFetcher(PinnedHttp1ControlClient(server, clockMs = { 0L }))
            val adapter = IkanbotSourceAdapter(fetcher = fetcher, clockMs = { 0L }, ttlMs = 30_000L)
            val sessionId = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 0L)

            val result = VodControlCancellation.withScope(
                VodControlCancellation.Scope(trace = VodTraceContext(sessionId, 1)),
            ) {
                adapter.resolve(parsedRef())
            }
            assertTrue(result is VodResolveResult.Success)

            val resolveCall = fetcher.calls.single { it.url.contains("/api/getResN?") }
            assertEquals(VodRequestStage.RESOLVE, resolveCall.policy.stage)
            assertEquals(IkanbotSiteProfile.requestPolicies().resolve, resolveCall.policy)

            val trace = VodTraceRecorder.snapshot().single { it.sessionId == sessionId }
            assertEquals(listOf(VodTraceStage.B, VodTraceStage.C), trace.events.map { it.stage })
        } finally {
            VodTraceRecorder.clear()
        }
    }

    @Test
    fun `resolve imports groups and media urls using requested video id`() {
        val server = FakePinnedServer()
        server.enqueueRaw(httpBytes(body = fixture("getResN_multi_entry.json").toByteArray(StandardCharsets.UTF_8)))
        server.enqueueRaw(httpBytes(body = fixture("getResN_state_error.json").toByteArray(StandardCharsets.UTF_8)))
        val loader = loader(server)

        val success = loader.loadResolve("work-1", 1) as IkanbotResolveParseResult.Success
        assertEquals(3, success.groups.size)
        assertEquals(2, success.groups[0].episodes.size)
        assertEquals("线路一", success.groups[0].providerId)
        assertEquals("线路一", success.groups[1].providerId)
        assertEquals("暴风", success.groups[2].providerId)
        assertEquals(
            "https://cdn.example.test/multi/line-a-1.m3u8?token=alpha",
            success.mediaUrl(success.groups[0].sourceId, success.groups[0].episodes[0].ref.episodeId),
        )
        assertEquals("/play/work-1", success.groups[0].episodes[0].ref.playPageUrl)

        val stateFailure = loader.loadResolve("work-1", 1) as IkanbotResolveParseResult.Failure
        val stateError = stateFailure.error as VodSiteError.ContractMismatch
        assertEquals(VodRequestStage.RESOLVE, stateError.stage)
        assertEquals("state", stateError.missingField)

        assertTrue(server.requests[0].startsWith("GET /api/getResN?videoId=work-1&mtype=1 HTTP/1.1\r\n"))
        assertEquals(2, server.openCalls)

        val invalidMtype = loader.loadResolve("work-1", 3) as IkanbotResolveParseResult.Failure
        assertEquals(
            VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "mtype"),
            invalidMtype.error,
        )
        val invalidVideo = loader.loadResolve("../work-1", 1) as IkanbotResolveParseResult.Failure
        assertEquals(
            VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "videoId"),
            invalidVideo.error,
        )
        assertEquals(2, server.openCalls)
    }

    @Test
    fun `loadSources chains detail mtype into resolve`() {
        val server = FakePinnedServer()
        server.enqueueRaw(httpBytes(body = fixture("play_detail_movie.html").toByteArray(StandardCharsets.UTF_8)))
        server.enqueueRaw(httpBytes(body = fixture("getResN_multi_entry.json").toByteArray(StandardCharsets.UTF_8)))
        server.enqueueRaw(
            httpBytes(body = fixture("play_detail_missing_mtype.html").toByteArray(StandardCharsets.UTF_8)),
        )
        val loader = loader(server)

        val success = loader.loadSources("movie-1001") as IkanbotResolveParseResult.Success
        assertEquals(3, success.groups.size)
        assertEquals("/play/movie-1001", success.groups[0].episodes[0].ref.playPageUrl)
        assertTrue(server.requests[0].startsWith("GET /play/movie-1001 HTTP/1.1\r\n"))
        assertTrue(server.requests[1].startsWith("GET /api/getResN?videoId=movie-1001&mtype=1 HTTP/1.1\r\n"))
        assertEquals(2, server.openCalls)

        val missing = loader.loadSources("tv-2001") as IkanbotResolveParseResult.Failure
        assertTrue(missing.error is VodSiteError)
        assertEquals(5, server.openCalls)
    }

    @Test
    fun `adapter returns canonical ref and empty media headers with conservative ttl`() {
        val server = FakePinnedServer()
        server.enqueueRaw(httpBytes(body = fixture("play_detail_movie.html").toByteArray(StandardCharsets.UTF_8)))
        server.enqueueRaw(httpBytes(body = fixture("getResN_multi_entry.json").toByteArray(StandardCharsets.UTF_8)))
        val adapter = adapter(server, clockMs = 1_000L, ttlMs = 30_000L)
        val ref = parsedRef()

        val session = (adapter.resolve(ref) as VodResolveResult.Success).session
        assertEquals("movie-1001", session.episodeRef.workId)
        assertEquals(ref.sourceId, session.episodeRef.sourceId)
        assertEquals(ref.episodeId, session.episodeRef.episodeId)
        assertEquals("/play/movie-1001", session.episodeRef.playPageUrl)
        assertFalse(session.episodeRef.playPageUrl!!.contains(".m3u8"))
        assertEquals(1_000L, session.resolvedAtMs)
        assertEquals(31_000L, session.expiresAtMs)

        val candidate = session.candidates.single()
        assertEquals(
            "https://cdn.example.test/multi/line-a-1.m3u8?token=alpha",
            candidate.url,
        )
        assertEquals(IkanbotSourceAdapter.MIME_HLS, candidate.mimeType)
        assertTrue(candidate.headers.isEmpty())
        assertTrue(candidate.allowedHeaderHosts.isEmpty())
        assertEquals(UrlSafetyState.VALIDATED_HTTPS, candidate.urlSafety)

        assertEquals(2, server.openCalls)
        assertEquals(2, server.requests.size)
        server.requests.forEach { request ->
            assertTrue(request.contains("\r\nAccept-Encoding: gzip\r\n"))
            assertFalse(request.contains("\r\nRange:", ignoreCase = true))
            assertFalse(request.contains("Cdn-Cookie", ignoreCase = true))
        }
    }

    @Test
    fun `adapter gates playback page media and poster header policy`() {
        val endpoint = IkanbotSiteProfile.ENDPOINT
        val policies = IkanbotSiteProfile.requestPolicies()
        val playPage = "https://www2.ikanbot.com/play/movie-1001"

        val playbackHeaders = VodRequestHeaderPolicy.headersFor(
            policies = policies,
            endpoint = endpoint,
            url = playPage,
            stage = VodRequestStage.PLAYBACK_PAGE,
        )
        assertEquals(IkanbotSiteProfile.defaultSiteHeaders(), playbackHeaders)
        assertTrue(playbackHeaders.isNotEmpty())

        assertTrue(
            VodRequestHeaderPolicy.headersFor(
                policies = policies,
                endpoint = endpoint,
                url = playPage,
                stage = VodRequestStage.MEDIA,
            ).isEmpty(),
        )
        assertTrue(
            VodRequestHeaderPolicy.headersFor(
                policies = policies,
                endpoint = endpoint,
                url = "https://img.example.test/poster/movie-1001.jpg",
                stage = VodRequestStage.POSTER,
            ).isEmpty(),
        )
        assertTrue(IkanbotSiteProfile.PLAYBACK_MEDIA_HEADERS.isEmpty())
    }

    @Test
    fun `adapter rejects unsafe refs without network`() {
        val server = FakePinnedServer()
        val adapter = adapter(server, clockMs = 1_000L, ttlMs = 30_000L)
        val ref = parsedRef()

        val wrongSite = adapter.resolve(ref.copy(siteKey = "other")) as VodResolveResult.Failure
        assertEquals(StreamResolveError.UNSUPPORTED_SOURCE, wrongSite.error)

        val mediaPlayPage = adapter.resolve(ref.copy(playPageUrl = "/play/movie-1001.m3u8")) as VodResolveResult.Failure
        assertEquals(StreamResolveError.UNSUPPORTED_SOURCE, mediaPlayPage.error)

        val externalPlayPage = adapter.resolve(
            ref.copy(playPageUrl = "https://evil.example.test/play/movie-1001"),
        ) as VodResolveResult.Failure
        assertEquals(StreamResolveError.UNSUPPORTED_SOURCE, externalPlayPage.error)

        val queryPlayPage = adapter.resolve(
            ref.copy(playPageUrl = "https://www2.ikanbot.com/play/movie-1001?sign=secret"),
        ) as VodResolveResult.Failure
        assertEquals(StreamResolveError.UNSUPPORTED_SOURCE, queryPlayPage.error)

        val fragmentPlayPage = adapter.resolve(
            ref.copy(playPageUrl = "https://www2.ikanbot.com/play/movie-1001#frag"),
        ) as VodResolveResult.Failure
        assertEquals(StreamResolveError.UNSUPPORTED_SOURCE, fragmentPlayPage.error)

        val userInfoPlayPage = adapter.resolve(
            ref.copy(playPageUrl = "https://user@www2.ikanbot.com/play/movie-1001"),
        ) as VodResolveResult.Failure
        assertEquals(StreamResolveError.UNSUPPORTED_SOURCE, userInfoPlayPage.error)

        val mismatchedPlayPage = adapter.resolve(
            ref.copy(workId = "movie-1002"),
        ) as VodResolveResult.Failure
        assertEquals(StreamResolveError.UNSUPPORTED_SOURCE, mismatchedPlayPage.error)

        val invalidId = adapter.resolve(ref.copy(workId = "../movie-1001")) as VodResolveResult.Failure
        assertEquals(StreamResolveError.PARSE_ERROR, invalidId.error)

        assertEquals(0, server.openCalls)
    }

    @Test
    fun `adapter accepts canonical absolute play page from same origin`() {
        val server = FakePinnedServer()
        server.enqueueRaw(httpBytes(body = fixture("play_detail_movie.html").toByteArray(StandardCharsets.UTF_8)))
        server.enqueueRaw(httpBytes(body = fixture("getResN_multi_entry.json").toByteArray(StandardCharsets.UTF_8)))
        val result = adapter(server, 1_000L, 30_000L).resolve(
            parsedRef().copy(playPageUrl = "https://www2.ikanbot.com/play/movie-1001"),
        ) as VodResolveResult.Success

        assertEquals("/play/movie-1001", result.session.episodeRef.playPageUrl)
        assertEquals(2, server.openCalls)
    }

    @Test
    fun `adapter maps http failures and contract failures without leaking body`() {
        val cases = listOf(
            401 to StreamResolveError.AUTH_UNAVAILABLE,
            403 to StreamResolveError.HTTP_FORBIDDEN,
            404 to StreamResolveError.HTTP_NOT_FOUND,
            429 to StreamResolveError.HTTP_RATE_LIMITED,
            500 to StreamResolveError.NETWORK_ERROR,
        )
        cases.forEach { (code, expected) ->
            val server = FakePinnedServer()
            server.enqueueRaw(httpBytes(statusLine = "$code Error", body = "sensitive-upstream".toByteArray(StandardCharsets.UTF_8)))
            val result = adapter(server, 1_000L, 30_000L).resolve(parsedRef()) as VodResolveResult.Failure
            assertEquals("http $code", expected, result.error)
            assertEquals("http $code", code, result.httpCode)
            val expectedDetail = when (code) {
                401 -> "auth_unavailable"
                403 -> "http_forbidden"
                404 -> "http_not_found"
                429 -> "http_429"
                else -> "http_5xx"
            }
            assertEquals("http $code", expectedDetail, result.detailCode)
            assertFalse(result.message.contains("sensitive-upstream"))
            assertEquals(1, server.openCalls)
        }

        val missingMtypeServer = FakePinnedServer()
        missingMtypeServer.enqueueRaw(
            httpBytes(body = fixture("play_detail_missing_mtype.html").toByteArray(StandardCharsets.UTF_8)),
        )
        val missingMtype = adapter(missingMtypeServer, 1_000L, 30_000L)
            .resolve(parsedRef().copy(workId = "tv-2001", playPageUrl = "/play/tv-2001")) as VodResolveResult.Failure
        assertEquals(StreamResolveError.NETWORK_ERROR, missingMtype.error)

        val stateErrorServer = FakePinnedServer()
        stateErrorServer.enqueueRaw(
            httpBytes(body = fixture("play_detail_movie.html").toByteArray(StandardCharsets.UTF_8)),
        )
        stateErrorServer.enqueueRaw(
            httpBytes(body = fixture("getResN_state_error.json").toByteArray(StandardCharsets.UTF_8)),
        )
        val stateError = adapter(stateErrorServer, 1_000L, 30_000L).resolve(parsedRef()) as VodResolveResult.Failure
        assertEquals(StreamResolveError.PARSE_ERROR, stateError.error)
    }

    @Test
    fun `adapter maps control plane 403 through classify as forbidden`() {
        val server = FakePinnedServer()
        server.enqueueRaw(httpBytes(body = fixture("play_detail_movie.html").toByteArray(StandardCharsets.UTF_8)))
        server.enqueueRaw(
            httpBytes(
                statusLine = "403 Forbidden",
                body = "sensitive-upstream".toByteArray(StandardCharsets.UTF_8),
            ),
        )

        val result = adapter(server, 1_000L, 30_000L).resolve(parsedRef()) as VodResolveResult.Failure

        assertEquals(StreamResolveError.HTTP_FORBIDDEN, result.error)
        assertEquals("upstream http 403", result.message)
        assertFalse(result.message.contains("sensitive-upstream"))
        assertEquals(2, server.openCalls)
    }

    @Test
    fun `adapter returns unsupported source for unknown source and episode`() {
        val server = FakePinnedServer()
        server.enqueueRaw(httpBytes(body = fixture("play_detail_movie.html").toByteArray(StandardCharsets.UTF_8)))
        server.enqueueRaw(httpBytes(body = fixture("getResN_multi_entry.json").toByteArray(StandardCharsets.UTF_8)))
        val adapter = adapter(server, 1_000L, 30_000L)
        val ref = parsedRef()

        val unknownSource = adapter.resolve(ref.copy(sourceId = "siteA:work-1:线路一:0000000000000000"))
            as VodResolveResult.Failure
        assertEquals(StreamResolveError.UNSUPPORTED_SOURCE, unknownSource.error)

        val server2 = FakePinnedServer()
        server2.enqueueRaw(httpBytes(body = fixture("play_detail_movie.html").toByteArray(StandardCharsets.UTF_8)))
        server2.enqueueRaw(httpBytes(body = fixture("getResN_multi_entry.json").toByteArray(StandardCharsets.UTF_8)))
        val unknownEpisode = adapter(server2, 1_000L, 30_000L)
            .resolve(ref.copy(episodeId = "https://cdn.example.test/multi/missing.m3u8")) as VodResolveResult.Failure
        assertEquals(StreamResolveError.UNSUPPORTED_SOURCE, unknownEpisode.error)
    }

    @Test
    fun `http failures open catalog breaker and half open success closes it`() {
        val breaker = VodCircuitBreaker(1)
        val server = FakePinnedServer()
        server.enqueueRaw(httpBytes(statusLine = "500 Internal Server Error"))
        val loader = loader(server, breaker)

        val failure = loader.loadCatalogPage("movie", null) as IkanbotCatalogLoadResult.Failure
        assertEquals(VodLoadError.UPSTREAM, failure.error)
        assertEquals(VodSiteError.HttpStatus(500, VodRequestStage.CATALOG), failure.siteError)
        assertTrue(breaker.isOpen(VodCircuitLayer.CATALOG_SITE, IkanbotSiteProfile.SITE_KEY))

        val blockedPage = loader.loadPage("movie", 1) as VodPageResult.PageError
        assertEquals(VodLoadError.UPSTREAM, blockedPage.error)
        val blockedDetail = loader.loadPlayDetail("movie-1001") as IkanbotDetailResult.Failure
        assertEquals(VodSiteError.NetworkUnavailable, blockedDetail.error)
        val blockedResolve = loader.loadResolve("movie-1001", 1) as IkanbotResolveParseResult.Failure
        assertEquals(VodSiteError.NetworkUnavailable, blockedResolve.error)
        val blockedSources = loader.loadSources("movie-1001") as IkanbotResolveParseResult.Failure
        assertEquals(VodSiteError.NetworkUnavailable, blockedSources.error)
        assertEquals(1, server.openCalls)
        assertEquals(1, breaker.consecutiveFailures(VodCircuitLayer.CATALOG_SITE, IkanbotSiteProfile.SITE_KEY))
        assertFalse(breaker.isHalfOpenProbeInFlight(VodCircuitLayer.CATALOG_SITE, IkanbotSiteProfile.SITE_KEY))

        server.enqueueRaw(httpBytes(body = fixture("catalog_movie_hot.html").toByteArray(StandardCharsets.UTF_8)))
        val recovered = loader.loadCatalogPage("movie", null, allowHalfOpenProbe = true) as IkanbotCatalogLoadResult.Success
        assertEquals(2, recovered.page.works.size)
        assertFalse(breaker.isOpen(VodCircuitLayer.CATALOG_SITE, IkanbotSiteProfile.SITE_KEY))
        assertFalse(breaker.isHalfOpenProbeInFlight(VodCircuitLayer.CATALOG_SITE, IkanbotSiteProfile.SITE_KEY))
        assertEquals(2, server.openCalls)
    }

    @Test
    fun `prefiltered site errors do not count toward catalog breaker`() {
        val prefiltered = listOf(
            VodSiteError.NetworkUnavailable,
            VodSiteError.Timeout(VodRequestStage.CATALOG),
            VodSiteError.GeoOrRoleBlocked,
            VodSiteError.SignedUrlExpired,
            VodSiteError.NoTrustedMatch,
            VodSiteError.AmbiguousMatch(2),
            VodSiteError.EmptyPlayableSources,
        )
        prefiltered.forEach { error ->
            val breaker = VodCircuitBreaker(1)
            val server = FakePinnedServer()
            server.enqueueError(error)
            val result = loader(server, breaker).loadCatalogPage("movie", null) as IkanbotCatalogLoadResult.Failure
            assertEquals(error, result.siteError)
            assertFalse(
                "prefiltered error $error must not open the breaker",
                breaker.isOpen(VodCircuitLayer.CATALOG_SITE, IkanbotSiteProfile.SITE_KEY),
            )
            assertEquals(
                0,
                breaker.consecutiveFailures(VodCircuitLayer.CATALOG_SITE, IkanbotSiteProfile.SITE_KEY),
            )
        }
    }

    @Test
    fun `half open prefiltered failure releases probe without counting and next success recovers`() {
        val breaker = VodCircuitBreaker(1)
        val server = FakePinnedServer()
        server.enqueueRaw(httpBytes(statusLine = "500 Internal Server Error"))
        server.enqueueError(VodSiteError.GeoOrRoleBlocked)
        server.enqueueRaw(httpBytes(body = fixture("catalog_movie_hot.html").toByteArray(StandardCharsets.UTF_8)))
        val loader = loader(server, breaker)

        loader.loadCatalogPage("movie", null)
        assertTrue(breaker.isOpen(VodCircuitLayer.CATALOG_SITE, IkanbotSiteProfile.SITE_KEY))

        val probe = loader.loadCatalogPage("movie", null, allowHalfOpenProbe = true)
            as IkanbotCatalogLoadResult.Failure
        assertEquals(VodSiteError.GeoOrRoleBlocked, probe.siteError)
        assertTrue(breaker.isOpen(VodCircuitLayer.CATALOG_SITE, IkanbotSiteProfile.SITE_KEY))
        assertFalse(breaker.isHalfOpenProbeInFlight(VodCircuitLayer.CATALOG_SITE, IkanbotSiteProfile.SITE_KEY))
        assertEquals(1, breaker.consecutiveFailures(VodCircuitLayer.CATALOG_SITE, IkanbotSiteProfile.SITE_KEY))
        assertEquals(2, server.openCalls)

        val blocked = loader.loadCatalogPage("movie", null) as IkanbotCatalogLoadResult.Failure
        assertEquals(VodLoadError.UPSTREAM, blocked.error)
        assertTrue(breaker.isOpen(VodCircuitLayer.CATALOG_SITE, IkanbotSiteProfile.SITE_KEY))
        assertEquals(2, server.openCalls)

        val recovered = loader.loadCatalogPage("movie", null, allowHalfOpenProbe = true)
            as IkanbotCatalogLoadResult.Success
        assertEquals(2, recovered.page.works.size)
        assertFalse(breaker.isOpen(VodCircuitLayer.CATALOG_SITE, IkanbotSiteProfile.SITE_KEY))
    }

    @Test
    fun `half open probe exception releases in flight flag in finally`() {
        val breaker = VodCircuitBreaker(1)
        val firstResponse = httpBytes(statusLine = "500 Internal Server Error")
        var calls = 0
        val opener = PinnedControlConnectionOpener { _, _, _ ->
            calls += 1
            if (calls == 1) {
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
        val loader = IkanbotCatalogLoader(
            client = PinnedHttp1ControlClient(opener, clockMs = { 0L }),
            breaker = breaker,
        )

        loader.loadCatalogPage("movie", null)
        assertTrue(breaker.isOpen(VodCircuitLayer.CATALOG_SITE, IkanbotSiteProfile.SITE_KEY))

        assertThrows(IllegalStateException::class.java) {
            loader.loadCatalogPage("movie", null, allowHalfOpenProbe = true)
        }
        assertTrue(breaker.isOpen(VodCircuitLayer.CATALOG_SITE, IkanbotSiteProfile.SITE_KEY))
        assertFalse(breaker.isHalfOpenProbeInFlight(VodCircuitLayer.CATALOG_SITE, IkanbotSiteProfile.SITE_KEY))
    }

    @Test
    fun `closed gate does not register ikanbot`() {
        val registry = VodSiteRegistry.build(
            registrations = listOf(IkanbotSiteProfile.createRegistration()),
            validatorRegistry = IkanbotSiteProfile.registry(),
            gate = VodSiteGate.Closed,
        )
        assertTrue(registry.enabledSites.isEmpty())
        assertFalse(registry.isEnabled(IkanbotSiteProfile.SITE_KEY))
    }

    @Test
    fun `search page uses encoded query and parses cards`() {
        val server = FakePinnedServer()
        server.enqueueRaw(httpBytes(body = fixture("search_result_media.html").toByteArray(StandardCharsets.UTF_8)))
        val loader = loader(server)

        val result = loader.searchPage("流浪地球", 1) as com.livetv.android.domain.vod.VodSearchPageResult.Success
        assertEquals(2, result.works.size)
        assertEquals("398682", result.works.first().workId)
        assertEquals(2019, result.works.first().year)
        assertTrue(server.requests.single().startsWith("GET /search?q=%E6%B5%81%E6%B5%AA%E5%9C%B0%E7%90%83 HTTP/1.1"))
        assertTrue(loader.searchPage("流浪地球", 2) is com.livetv.android.domain.vod.VodSearchPageResult.PageError)
        assertEquals(1, server.openCalls)
    }

    private fun loader(server: FakePinnedServer, breaker: VodCircuitBreaker? = null): IkanbotCatalogLoader =
        IkanbotCatalogLoader(
            client = PinnedHttp1ControlClient(server, clockMs = { 0L }),
            breaker = breaker,
        )

    private fun recordingLoader(
        server: FakePinnedServer,
    ): Pair<IkanbotCatalogLoader, RecordingHttpFetcher> {
        val fetcher = RecordingHttpFetcher(PinnedHttp1ControlClient(server, clockMs = { 0L }))
        return IkanbotCatalogLoader(client = fetcher, clockMs = { 0L }) to fetcher
    }

    private fun adapter(server: FakePinnedServer, clockMs: Long, ttlMs: Long): IkanbotSourceAdapter =
        IkanbotSourceAdapter(
            loader = loader(server),
            clockMs = { clockMs },
            ttlMs = ttlMs,
        )

    private fun parsedRef(): VodEpisodeRef {
        val success = IkanbotParser.parseGetResN(
            json = fixture("getResN_multi_entry.json"),
            requestedVideoId = "movie-1001",
            siteKey = IkanbotSiteProfile.SITE_KEY,
            baseUrl = IkanbotSiteProfile.BASE_URL,
        ) as IkanbotResolveParseResult.Success
        val group = success.groups[0]
        return group.episodes[0].ref.copy(
            workId = "movie-1001",
            playPageUrl = "/play/movie-1001",
        )
    }

    private fun fixture(name: String): String =
        javaClass.getResource("/vod/ikanbot/$name")!!.readText()
}

private class RecordingHttpFetcher(
    private val delegate: VodControlHttpFetcher,
) : VodControlHttpFetcher {
    data class Call(val url: String, val policy: VodRequestPolicy)

    val calls = mutableListOf<Call>()

    override fun execute(
        url: String,
        policy: VodRequestPolicy,
        endpoint: VodSiteEndpointConfig,
        body: String?,
        contentType: String?,
    ): ControlHttpResult {
        calls += Call(url, policy)
        return delegate.execute(url, policy, endpoint, body, contentType)
    }
}
