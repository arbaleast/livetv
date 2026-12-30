package com.livetv.android.data.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 3 代理传输：URL、鉴权头、超时映射与脱敏日志。 */
class ProxyDoubanTransportTest {

    private class FakeExecutor : DoubanHttpExecutor {
        val requests = mutableListOf<DoubanHttpRequest>()
        var response: DoubanHttpResponse = DoubanHttpResponse(
            status = 200,
            body = """{"schema_version":1,"items":[]}""",
        )

        override fun execute(request: DoubanHttpRequest): DoubanHttpResponse {
            requests += request
            return response
        }
    }

    @Test
    fun `search normalizes base path and encodes query`() {
        val executor = FakeExecutor()
        val transport = ProxyDoubanTransport(
            baseUrl = "  https://proxy.example.test/  ",
            token = null,
            executor = executor,
        )
        val result = transport.search("肖 申克", DoubanMediaType.MOVIE, year = 1994)
        assertTrue(result is DoubanTransportResult.SearchSuccess)
        val request = executor.requests.single()
        assertEquals(
            "https://proxy.example.test/v1/search?q=%E8%82%96%20%E7%94%B3%E5%85%8B&type=movie&year=1994&limit=8",
            request.url,
        )
        assertEquals("application/json", request.headers["Accept"])
        assertNull(request.headers["Authorization"])
        assertEquals(ProxyDoubanTransport.SEARCH_TIMEOUT_MS, request.timeoutMs)
    }

    @Test
    fun `subject validates douban id before network and appends type`() {
        val executor = FakeExecutor()
        executor.response = DoubanHttpResponse(
            status = 200,
            body = """
                {
                  "schema_version":1,
                  "douban_id":"1292052",
                  "media_type":"movie",
                  "title":"肖申克的救赎"
                }
            """.trimIndent(),
        )
        val transport = ProxyDoubanTransport("http://127.0.0.1:8080/", executor = executor)

        val invalid = transport.subject("not-an-id", DoubanMediaType.MOVIE)
        assertTrue(invalid == DoubanTransportResult.InvalidRequest)
        assertEquals("非法 douban_id 不得发网", 0, executor.requests.size)

        val valid = transport.subject("1292052", DoubanMediaType.MOVIE)
        assertTrue(valid is DoubanTransportResult.SubjectSuccess)
        assertEquals(
            "http://127.0.0.1:8080/v1/subject/1292052?type=movie",
            executor.requests.single().url,
        )
        assertEquals(ProxyDoubanTransport.SUBJECT_TIMEOUT_MS, executor.requests.single().timeoutMs)
    }

    @Test
    fun `bearer token is optional and never leaks into diagnostics`() {
        val executor = FakeExecutor()
        executor.response = DoubanHttpResponse(
            status = 200,
            body = """{"schema_version":1,"items":[]}""",
            headers = mapOf(
                "X-Proxy-Cache" to "HIT",
                "X-Upstream-Source" to "douban",
                "X-Request-Id" to "req-1",
            ),
        )
        val logs = mutableListOf<String>()
        val transport = ProxyDoubanTransport(
            baseUrl = "https://proxy.example.test",
            token = "super-secret-token",
            executor = executor,
            diagnosticLogger = { logs += it },
        )
        transport.search("test", DoubanMediaType.TV)
        val headers = executor.requests.single().headers
        assertEquals("Bearer super-secret-token", headers["Authorization"])
        assertTrue(logs.single().contains("cache=HIT"))
        assertFalse(logs.single().contains("super-secret-token"))
        assertFalse(logs.single().contains("Authorization"))

        val noToken = ProxyDoubanTransport(
            baseUrl = "https://proxy.example.test",
            token = null,
            executor = executor,
        )
        noToken.search("test", DoubanMediaType.TV)
        assertNull(executor.requests.last().headers["Authorization"])
    }

    @Test
    fun `io timeout and blocked responses map to transport failures`() {
        val executor = FakeExecutor()
        val transport = ProxyDoubanTransport("https://proxy.example.test", executor = executor)

        executor.response = DoubanHttpResponse(failure = DoubanHttpFailure.TIMEOUT)
        val timeout = transport.search("test", DoubanMediaType.MOVIE)
        assertTrue(timeout is DoubanTransportResult.TransientError)
        assertEquals(
            DoubanProxyErrorCode.UPSTREAM_TIMEOUT,
            (timeout as DoubanTransportResult.TransientError).code,
        )

        executor.response = DoubanHttpResponse(failure = DoubanHttpFailure.IO)
        val io = transport.search("test", DoubanMediaType.MOVIE)
        assertTrue(io is DoubanTransportResult.TransientError)
        assertEquals(
            DoubanProxyErrorCode.UPSTREAM_UNAVAILABLE,
            (io as DoubanTransportResult.TransientError).code,
        )

        executor.response = DoubanHttpResponse(status = 403, body = "<html>blocked</html>")
        assertTrue(transport.search("test", DoubanMediaType.MOVIE) is DoubanTransportResult.Blocked)
    }

    @Test
    fun `normalize base url accepts http https and rejects unsafe forms`() {
        assertEquals(
            "https://proxy.example.test",
            ProxyDoubanTransport.normalizeBaseUrl(" https://proxy.example.test/ "),
        )
        assertEquals(
            "http://127.0.0.1:8080",
            ProxyDoubanTransport.normalizeBaseUrl("http://127.0.0.1:8080/"),
        )
        assertNull(ProxyDoubanTransport.normalizeBaseUrl("ftp://proxy.example.test"))
        assertNull(ProxyDoubanTransport.normalizeBaseUrl("https://user@proxy.example.test"))
        assertNull(ProxyDoubanTransport.normalizeBaseUrl("https://proxy.example.test?x=1"))
    }
}
