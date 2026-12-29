package com.livetv.android.data.vod.lxyy

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.UrlSafetyState
import com.livetv.android.domain.vod.VodControlCancellation
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodPreparationToken
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodResolveResult
import java.io.IOException
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** lxyy 播放解析：直接解码 ref、单次详情复核、HLS 校验、错误归一与日志脱敏。 */
class LxyySourceAdapterTest {

    private class RecordingLogSink : LogSink {
        val lines = mutableListOf<String>()
        override fun d(tag: LogTag, msg: () -> String) { lines += msg() }
        override fun i(tag: LogTag, msg: () -> String) { lines += msg() }
        override fun w(tag: LogTag, throwable: Throwable?, msg: () -> String) { lines += msg() }
        override fun e(tag: LogTag, throwable: Throwable?, msg: () -> String) { lines += msg() }
    }

    private fun workId(): String =
        LxyyProtocol.encodeWorkId(LxyyProtocol.workKey("三体", 2023, "国产剧"))!!

    private fun sourceId(
        source: String = "mj",
        group: String = "mjzy",
        upstreamId: String = "up-1",
    ): String = LxyyProtocol.encodeSourceId(source, group, upstreamId)!!

    private fun episodeId(
        source: String = "mj",
        group: String = "mjzy",
        name: String = "第1集",
    ): String = LxyyProtocol.encodeEpisodeId(source, group, name)!!

    private fun ref(
        siteKey: String = "lxyy",
        workId: String = workId(),
        sourceId: String = sourceId(),
        episodeId: String = episodeId(),
        providerId: String = "mj",
    ): VodEpisodeRef = VodEpisodeRef(
        siteKey = siteKey,
        workId = workId,
        sourceId = sourceId,
        episodeId = episodeId,
        playPageUrl = null,
        providerId = providerId,
    )

    private fun detailBody(
        source: String = "mj",
        upstreamId: String = "up-1",
        group: String = "mjzy",
        episodeName: String = "第1集",
        url: String = "https://cdn.example.invalid/mj/index.m3u8?token=secret",
    ): String = """
        {"success":true,"details":[{"source":"$source","id":"$upstreamId","name":"三体",
        "type":"国产剧","year":"2023","area":"大陆","content":"简介","pic":"https://img.example.invalid/p.jpg",
        "source_name":"线路mj","episodes":[{"group":"$group","episodes":[
        {"name":"$episodeName","url":"$url"}]}]}]}
    """.trimIndent()

    private fun adapter(
        status: Int = 200,
        body: String = detailBody(),
        headers: Map<String, String> = emptyMap(),
        logs: RecordingLogSink = RecordingLogSink(),
        fetcher: (String) -> LxyyHttpResult = { LxyyHttpResult(status, body, headers) },
    ): LxyySourceAdapter = LxyySourceAdapter(
        fetcher = LxyyHttpFetcher { url, _ -> fetcher(url) },
        logSink = logs,
        clockMs = { 1_234L },
    )

    private fun failure(result: VodResolveResult): VodResolveResult.Failure =
        result as VodResolveResult.Failure

    @Test
    fun `resolve fetches detail once and returns validated direct hls candidate`() {
        val requests = mutableListOf<String>()
        val logs = RecordingLogSink()
        val target = ref()
        val adapter = adapter(logs = logs) { url ->
            requests += url
            LxyyHttpResult(200, detailBody(), emptyMap())
        }

        val result = adapter.resolve(target)

        assertEquals(1, requests.size)
        val request = requests.single()
        assertEquals(LxyyProtocol.detailUrl("mj", "up-1"), request)
        assertTrue(request.contains("action=detail"))
        assertFalse(request.contains("action=search"))
        val session = (result as VodResolveResult.Success).session
        assertEquals(target, session.episodeRef)
        assertEquals(1_234L, session.resolvedAtMs)
        assertNull(session.expiresAtMs)
        val candidate = session.candidates.single()
        assertEquals(
            "https://cdn.example.invalid/mj/index.m3u8?token=secret",
            candidate.url,
        )
        assertEquals(0, candidate.priority)
        assertTrue(candidate.headers.isEmpty())
        assertTrue(candidate.allowedHeaderHosts.isEmpty())
        assertEquals("application/vnd.apple.mpegurl", candidate.mimeType)
        assertEquals(UrlSafetyState.VALIDATED_HTTPS, candidate.urlSafety)
        assertEquals("lxyy", candidate.providerKey)
        assertTrue(logs.lines.isEmpty())
    }

    @Test
    fun `invalid identifiers and mismatches are rejected without fetching`() {
        var calls = 0
        val logs = RecordingLogSink()
        val adapter = adapter(logs = logs) {
            calls++
            error("must not fetch")
        }
        val cases = listOf(
            ref(siteKey = "xifang") to Pair(StreamResolveError.UNSUPPORTED_SOURCE, "unsupported_source"),
            ref(workId = "bad") to Pair(StreamResolveError.PARSE_ERROR, "contract_mismatch"),
            ref(sourceId = "bad") to Pair(StreamResolveError.PARSE_ERROR, "contract_mismatch"),
            ref(episodeId = "bad") to Pair(StreamResolveError.PARSE_ERROR, "contract_mismatch"),
            ref(providerId = "jl") to Pair(StreamResolveError.UNSUPPORTED_SOURCE, "not_direct_hls"),
            ref(providerId = "dytt") to Pair(StreamResolveError.UNSUPPORTED_SOURCE, "not_direct_hls"),
            ref(episodeId = episodeId(group = "other")) to Pair(
                StreamResolveError.PARSE_ERROR,
                "contract_mismatch",
            ),
            ref(
                sourceId = sourceId(source = "qilin", group = "g"),
                episodeId = episodeId(source = "qilin", group = "g"),
                providerId = "qilin",
            ) to Pair(StreamResolveError.UNSUPPORTED_SOURCE, "not_direct_hls"),
            ref(
                sourceId = sourceId(source = "jl", group = "g"),
                episodeId = episodeId(source = "jl", group = "g"),
                providerId = "jl",
            ) to Pair(StreamResolveError.UNSUPPORTED_SOURCE, "not_direct_hls"),
            ref(
                sourceId = sourceId(source = "dytt", group = "g"),
                episodeId = episodeId(source = "dytt", group = "g"),
                providerId = "dytt",
            ) to Pair(StreamResolveError.UNSUPPORTED_SOURCE, "not_direct_hls"),
        )

        cases.forEach { (target, expected) ->
            val result = failure(adapter.resolve(target))
            assertEquals(expected.first, result.error)
            assertEquals(expected.second, result.detailCode)
        }
        assertEquals(0, calls)
        assertTrue(logs.lines.isEmpty())
    }

    @Test
    fun `http statuses follow the resolve error table`() {
        val cases = listOf(
            Triple(401, StreamResolveError.AUTH_UNAVAILABLE, "http_401"),
            Triple(403, StreamResolveError.HTTP_FORBIDDEN, "http_forbidden"),
            Triple(404, StreamResolveError.HTTP_NOT_FOUND, "http_404"),
            Triple(410, StreamResolveError.HTTP_NOT_FOUND, "http_404"),
            Triple(429, StreamResolveError.HTTP_RATE_LIMITED, "http_429"),
            Triple(500, StreamResolveError.NETWORK_ERROR, "http_5xx"),
            Triple(599, StreamResolveError.NETWORK_ERROR, "http_5xx"),
            Triple(418, StreamResolveError.NETWORK_ERROR, "http_error"),
        )
        cases.forEach { (status, error, detail) ->
            val result = failure(adapter(status = status, body = "error").resolve(ref()))
            assertEquals(error, result.error)
            assertEquals(detail, result.detailCode)
            assertEquals(status, result.httpCode)
        }
    }

    @Test
    fun `challenge page is rejected before status and contract parsing`() {
        val logs = RecordingLogSink()
        val statusChallenge = failure(
            adapter(status = 403, body = "<title>Just a moment...</title>", logs = logs)
                .resolve(ref()),
        )
        assertEquals(StreamResolveError.HTTP_FORBIDDEN, statusChallenge.error)
        assertEquals("safety_rejected", statusChallenge.detailCode)
        assertEquals(403, statusChallenge.httpCode)

        val headerChallenge = failure(
            adapter(status = 200, headers = mapOf("CF-Mitigated" to "challenge"))
                .resolve(ref()),
        )
        assertEquals(StreamResolveError.HTTP_FORBIDDEN, headerChallenge.error)
        assertEquals("safety_rejected", headerChallenge.detailCode)
        assertEquals(200, headerChallenge.httpCode)
        assertTrue(logs.lines.single().contains("safety_rejected"))
    }

    @Test
    fun `detail payload failures map to documented resolve codes`() {
        val cases = listOf(
            """{"success":false,"need_captcha":true}""" to
                Pair(StreamResolveError.HTTP_RATE_LIMITED, "need_captcha"),
            """{"success":false}""" to
                Pair(StreamResolveError.NETWORK_ERROR, "upstream_rejected"),
            "not-json" to Pair(StreamResolveError.PARSE_ERROR, "parse_error"),
            """{"success":true,"details":{}}""" to Pair(StreamResolveError.PARSE_ERROR, "parse_error"),
            """{"success":true,"details":[{"source":"360zy","id":"up-1","name":"三体","episodes":[]}]}""" to
                Pair(StreamResolveError.NO_PLAYABLE_SOURCE, "source_not_found"),
            detailBody(group = "other") to Pair(StreamResolveError.NO_PLAYABLE_SOURCE, "group_not_found"),
            detailBody(episodeName = "第2集") to
                Pair(StreamResolveError.NO_PLAYABLE_SOURCE, "episode_not_found"),
            detailBody(url = "http://cdn.example.invalid/mj/index.m3u8") to
                Pair(StreamResolveError.UNSUPPORTED_SOURCE, "not_direct_hls"),
            detailBody(url = "https://cdn.example.invalid/mj/index.mp4") to
                Pair(StreamResolveError.UNSUPPORTED_SOURCE, "not_direct_hls"),
        )
        cases.forEach { (body, expected) ->
            val result = failure(adapter(body = body).resolve(ref()))
            assertEquals(expected.first, result.error)
            assertEquals(expected.second, result.detailCode)
        }
    }

    @Test
    fun `fetch exceptions map and logs avoid urls and response bodies`() {
        data class Case(
            val throwable: Throwable,
            val error: StreamResolveError,
            val detail: String,
        )
        val cases = listOf(
            Case(LxyyBodyTooLargeException(), StreamResolveError.PARSE_ERROR, "body_too_large"),
            Case(LxyyControlRejectedException(), StreamResolveError.HTTP_FORBIDDEN, "safety_rejected"),
            Case(SocketTimeoutException("timeout"), StreamResolveError.NETWORK_ERROR, "timeout"),
            Case(IOException("network"), StreamResolveError.NETWORK_ERROR, "network_error"),
            Case(IllegalStateException("bad"), StreamResolveError.PARSE_ERROR, "parse_error"),
        )
        cases.forEach { case ->
            val logs = RecordingLogSink()
            val adapter = adapter(logs = logs) { throw case.throwable }
            val result = failure(adapter.resolve(ref()))
            assertEquals(case.error, result.error)
            assertEquals(case.detail, result.detailCode)
            val output = logs.lines.joinToString("\n")
            assertTrue(output.contains(case.detail))
            assertFalse(output.contains("https://"))
            assertFalse(output.contains("tv.lxyy.club"))
            assertFalse(output.contains("up-1"))
            assertFalse(output.contains("第1集"))
        }
    }

    @Test
    fun `adapter fetches fresh detail instead of reading loader cache`() {
        val search = """{"success":true,"results":[{"source":"mj","id":"up-1","name":"三体","year":"2023","type":"国产剧","area":"大陆","source_name":"线路mj"}]}"""
        var calls = 0
        val fetcher = LxyyHttpFetcher { url, _ ->
            calls += 1
            if (url.contains("action=search")) {
                LxyyHttpResult(200, search, emptyMap())
            } else {
                LxyyHttpResult(200, detailBody(), emptyMap())
            }
        }
        val loader = LxyyCatalogLoader(fetcher = fetcher, clockMs = { 1_000L })
        assertTrue(loader.loadDetail(workId(), "") is VodDetailResult.Success)
        val afterLoader = calls

        val adapter = LxyySourceAdapter(fetcher = fetcher, clockMs = { 1_234L })
        val resolved = adapter.resolve(ref())

        assertTrue(resolved is VodResolveResult.Success)
        assertEquals(afterLoader + 1, calls)
    }

    @Test
    fun `resolve request carries explicit RESOLVE stage`() {
        val stages = mutableListOf<VodRequestStage>()
        val adapter = LxyySourceAdapter(
            fetcher = LxyyHttpFetcher { _, stage ->
                stages += stage
                LxyyHttpResult(200, detailBody(), emptyMap())
            },
            clockMs = { 1_234L },
        )

        assertTrue(adapter.resolve(ref()) is VodResolveResult.Success)
        assertEquals(listOf(VodRequestStage.RESOLVE), stages)
    }

    @Test
    fun `cancelled scope stops before request and cancellation exception maps to network error`() {
        val token = VodPreparationToken()
        var calls = 0
        val adapter = adapter { calls += 1; error("must not fetch") }
        val cancelled = VodControlCancellation.withScope(
            VodControlCancellation.Scope(token = token),
        ) {
            token.cancel()
            failure(adapter.resolve(ref()))
        }
        assertEquals(StreamResolveError.NETWORK_ERROR, cancelled.error)
        assertEquals("cancelled", cancelled.detailCode)
        assertEquals(0, calls)

        val thrown = failure(
            adapter { throw LxyyRequestCancelledException() }.resolve(ref()),
        )
        assertEquals(StreamResolveError.NETWORK_ERROR, thrown.error)
        assertEquals("cancelled", thrown.detailCode)
    }
}
