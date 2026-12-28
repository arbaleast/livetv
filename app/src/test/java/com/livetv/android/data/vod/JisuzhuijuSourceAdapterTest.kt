package com.livetv.android.data.vod

import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuBodyTooLargeException
import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuControlRejectedException
import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuHttpFetcher
import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuHttpResult
import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuSourceAdapter
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.UrlSafetyState
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodResolveResult
import java.io.IOException
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** jisuzhuiju 播放 API 协议、URL 直连判定、错误归一与日志脱敏测试。 */
class JisuzhuijuSourceAdapterTest {

    private fun ref(
        siteKey: String = "jisuzhuiju",
        workId: String = "301",
        sourceId: String = "qq",
        episodeId: String = "1",
        playPageUrl: String? = "https://jisuzhuiju.com/vodplay/301-qq-1.html",
        providerId: String = "jisuzhuiju",
    ): VodEpisodeRef = VodEpisodeRef(
        siteKey = siteKey,
        workId = workId,
        sourceId = sourceId,
        episodeId = episodeId,
        playPageUrl = playPageUrl,
        providerId = providerId,
    )

    private fun successBody(
        url: String = "https://cdn.example.invalid/301/index.m3u8?token=secret",
        mode: String? = "native",
    ): String {
        val modePart = if (mode == null) "" else ""","mode":${jsonString(mode)}"""
        return """{"code":200$modePart,"url":${jsonString(url)}}"""
    }

    private fun jsonString(value: String): String =
        org.json.JSONObject.quote(value)

    private fun adapterReturning(
        status: Int = 200,
        body: String = "",
        headers: Map<String, String> = emptyMap(),
        calls: () -> Unit = {},
    ): JisuzhuijuSourceAdapter = JisuzhuijuSourceAdapter(
        fetcher = JisuzhuijuHttpFetcher {
            calls()
            JisuzhuijuHttpResult(status, body, headers)
        },
        clockMs = { 1_234L },
    )

    @Test
    fun `resolve returns one validated direct hls candidate`() {
        var calls = 0
        val logs = JisuzhuijuRecordingLogSink()
        val result = JisuzhuijuSourceAdapter(
            fetcher = JisuzhuijuHttpFetcher { url ->
                calls++
                assertEquals(
                    "https://jisuzhuiju.com/api/play-url?vodId=301&playFrom=qq&index=1",
                    url,
                )
                JisuzhuijuHttpResult(200, successBody(), emptyMap())
            },
            logSink = logs,
            clockMs = { 1_234L },
        ).resolve(ref())
        assertEquals(1, calls)

        val session = (result as VodResolveResult.Success).session
        assertEquals(ref(), session.episodeRef)
        assertEquals(1_234L, session.resolvedAtMs)
        assertNull(session.expiresAtMs)
        val candidate = session.candidates.single()
        assertEquals("https://cdn.example.invalid/301/index.m3u8?token=secret", candidate.url)
        assertEquals(0, candidate.priority)
        assertTrue(candidate.headers.isEmpty())
        assertTrue(candidate.allowedHeaderHosts.isEmpty())
        assertEquals("application/vnd.apple.mpegurl", candidate.mimeType)
        assertEquals(UrlSafetyState.VALIDATED_HTTPS, candidate.urlSafety)
        assertEquals("jisuzhuiju", candidate.providerKey)
        assertTrue(logs.lines.isEmpty())
    }

    @Test
    fun `null or blank play page url is accepted and validation failures do not fetch`() {
        var calls = 0
        val adapter = JisuzhuijuSourceAdapter(
            fetcher = JisuzhuijuHttpFetcher {
                calls++
                JisuzhuijuHttpResult(200, successBody(), emptyMap())
            },
        )
        val nullPage = adapter.resolve(ref(playPageUrl = null))
        assertTrue(nullPage is VodResolveResult.Success)
        val blankPage = adapter.resolve(ref(playPageUrl = "   "))
        assertTrue(blankPage is VodResolveResult.Success)
        assertEquals(2, calls)

        val validations = listOf(
            ref(siteKey = "xifang"),
            ref(providerId = "xifang"),
            ref(workId = "301/../1"),
            ref(sourceId = "QQ"),
            ref(episodeId = "0"),
            ref(playPageUrl = "https://jisuzhuiju.com/vodplay/301-qq-2.html"),
        )
        validations.forEach { candidate ->
            val failure = adapter.resolve(candidate) as VodResolveResult.Failure
            if (candidate.siteKey != "jisuzhuiju" || candidate.providerId != "jisuzhuiju") {
                assertEquals(StreamResolveError.UNSUPPORTED_SOURCE, failure.error)
                assertEquals("source_mismatch", failure.detailCode)
            } else {
                assertEquals(StreamResolveError.PARSE_ERROR, failure.error)
                assertEquals("contract_mismatch", failure.detailCode)
            }
        }
        assertEquals(2, calls)
    }

    @Test
    fun `missing null empty and differently cased native modes are accepted`() {
        val bodies = listOf(
            """{"code":200,"url":"https://cdn.example.invalid/301/index.m3u8"}""",
            """{"code":200,"mode":null,"url":"https://cdn.example.invalid/301/index.m3u8"}""",
            """{"code":200,"mode":"","url":"https://cdn.example.invalid/301/index.M3U8"}""",
            successBody(mode = "native"),
        )
        bodies.forEach { body ->
            val result = adapterReturning(body = body).resolve(ref())
            assertTrue(result is VodResolveResult.Success)
        }
    }

    @Test
    fun `direct hls url with query and fragment is accepted`() {
        val url = "https://cdn.example.invalid/301/index.m3u8?token=x#frag"
        val result = adapterReturning(body = successBody(url = url)).resolve(ref())
        val session = (result as VodResolveResult.Success).session
        val candidate = session.candidates.single()
        assertEquals(url, candidate.url)
        assertTrue(candidate.headers.isEmpty())
        assertTrue(candidate.allowedHeaderHosts.isEmpty())
    }

    @Test
    fun `non-2xx statuses follow the resolve error table`() {
        val cases = listOf(
            Triple(401, StreamResolveError.AUTH_UNAVAILABLE, "http_401"),
            Triple(403, StreamResolveError.HTTP_FORBIDDEN, "http_forbidden"),
            Triple(404, StreamResolveError.HTTP_NOT_FOUND, "http_404"),
            Triple(429, StreamResolveError.HTTP_RATE_LIMITED, "http_429"),
            Triple(500, StreamResolveError.NETWORK_ERROR, "http_5xx"),
            Triple(599, StreamResolveError.NETWORK_ERROR, "http_5xx"),
            Triple(418, StreamResolveError.NETWORK_ERROR, "http_error"),
        )
        cases.forEach { (status, error, detail) ->
            val result = adapterReturning(status = status, body = "error").resolve(ref())
            val failure = result as VodResolveResult.Failure
            assertEquals(error, failure.error)
            assertEquals(detail, failure.detailCode)
            assertEquals(status, failure.httpCode)
        }
    }

    @Test
    fun `challenge is checked before status and rejected`() {
        val bodyChallenge = adapterReturning(
            status = 403,
            body = "<title>Just a moment...</title>",
        ).resolve(ref()) as VodResolveResult.Failure
        assertEquals(StreamResolveError.HTTP_FORBIDDEN, bodyChallenge.error)
        assertEquals("safety_rejected", bodyChallenge.detailCode)
        assertEquals(403, bodyChallenge.httpCode)

        val headerChallenge = adapterReturning(
            status = 200,
            headers = mapOf("CF-Mitigated" to "challenge"),
        ).resolve(ref()) as VodResolveResult.Failure
        assertEquals(StreamResolveError.HTTP_FORBIDDEN, headerChallenge.error)
        assertEquals("safety_rejected", headerChallenge.detailCode)
        assertEquals(200, headerChallenge.httpCode)
    }

    @Test
    fun `play api JSON contract and mode errors are normalized`() {
        val cases = listOf(
            Triple("not-json", StreamResolveError.PARSE_ERROR, "contract_mismatch"),
            Triple("""{}""", StreamResolveError.PARSE_ERROR, "contract_mismatch"),
            Triple("""{"code":"200"}""", StreamResolveError.PARSE_ERROR, "contract_mismatch"),
            Triple("""{"code":201,"mode":"native"}""", StreamResolveError.PARSE_ERROR, "contract_mismatch"),
            Triple("""{"code":200,"mode":5,"url":"https://cdn.example.invalid/a.m3u8"}""", StreamResolveError.PARSE_ERROR, "contract_mismatch"),
            Triple("""{"code":500,"mode":"native"}""", StreamResolveError.UNSUPPORTED_SOURCE, "api_no_url"),
            Triple("""{"code":500,"msg":"解析接口未返回有效地址"}""", StreamResolveError.UNSUPPORTED_SOURCE, "api_no_url"),
            Triple("""{"code":200,"mode":"iframe","url":"https://cdn.example.invalid/a.m3u8"}""", StreamResolveError.UNSUPPORTED_SOURCE, "iframe_unsupported"),
            Triple("""{"code":200,"mode":"hls","url":"https://cdn.example.invalid/a.m3u8"}""", StreamResolveError.UNSUPPORTED_SOURCE, "unsupported_mode"),
        )
        cases.forEach { (body, error, detail) ->
            val failure = adapterReturning(body = body).resolve(ref()) as VodResolveResult.Failure
            assertEquals(error, failure.error)
            assertEquals(detail, failure.detailCode)
        }
    }

    @Test
    fun `play api url must be a safe direct https m3u8`() {
        val invalidUrls = listOf(
            "",
            "http://cdn.example.invalid/301/index.m3u8",
            "https://cdn.example.invalid/301/index.mp4",
            "https://127.0.0.1/301/index.m3u8",
            "https://user@cdn.example.invalid/301/index.m3u8",
            "https://cdn.example.invalid/",
        )
        invalidUrls.forEach { url ->
            val failure = adapterReturning(body = successBody(url = url)).resolve(ref())
                as VodResolveResult.Failure
            assertEquals(StreamResolveError.UNSUPPORTED_SOURCE, failure.error)
            assertEquals("not_direct_hls", failure.detailCode)
        }
        val missingUrl = adapterReturning(
            body = """{"code":200,"mode":"native"}""",
        ).resolve(ref()) as VodResolveResult.Failure
        assertEquals("not_direct_hls", missingUrl.detailCode)
        val numericUrl = adapterReturning(
            body = """{"code":200,"mode":"native","url":42}""",
        ).resolve(ref()) as VodResolveResult.Failure
        assertEquals("not_direct_hls", numericUrl.detailCode)
    }

    @Test
    fun `fetch exceptions map to normalized resolve failures and log only codes`() {
        data class Case(
            val throwable: Throwable,
            val error: StreamResolveError,
            val detail: String,
        )
        val cases = listOf(
            Case(JisuzhuijuBodyTooLargeException(), StreamResolveError.PARSE_ERROR, "body_too_large"),
            Case(JisuzhuijuControlRejectedException(), StreamResolveError.HTTP_FORBIDDEN, "safety_rejected"),
            Case(SocketTimeoutException("timeout"), StreamResolveError.NETWORK_ERROR, "timeout"),
            Case(IOException("network"), StreamResolveError.NETWORK_ERROR, "network_error"),
            Case(IllegalStateException("bad"), StreamResolveError.PARSE_ERROR, "parse_error"),
        )
        cases.forEach { case ->
            val logs = JisuzhuijuRecordingLogSink()
            val adapter = JisuzhuijuSourceAdapter(
                fetcher = JisuzhuijuHttpFetcher { throw case.throwable },
                logSink = logs,
            )
            val failure = adapter.resolve(ref()) as VodResolveResult.Failure
            assertEquals(case.error, failure.error)
            assertEquals(case.detail, failure.detailCode)
            assertTrue(logs.lines.any { it.contains("detail=${case.detail}") })
            assertTrue(logs.lines.none { it.contains("http") || it.contains("?") || it.contains("token") })
        }
    }
}
