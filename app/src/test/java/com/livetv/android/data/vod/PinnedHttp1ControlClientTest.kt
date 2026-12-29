package com.livetv.android.data.vod

import com.livetv.android.domain.vod.DnsPinnedSocketConnector
import com.livetv.android.domain.vod.VodHttpMethod
import com.livetv.android.domain.vod.VodControlCancellation
import com.livetv.android.domain.vod.VodRequestPolicy
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodPreparationToken
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSiteEndpointConfig
import com.livetv.android.domain.vod.VodTraceRecorder
import com.livetv.android.domain.vod.VodTraceContext
import com.livetv.android.domain.vod.VodTraceStage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PinnedHttp1ControlClient 的纯离线测试。
 *
 * 所有连接都是注入的 `PinnedControlConnectionOpener` 内存连接；测试不解析真实域名、
 * 不创建 Socket、不发起任何外网请求。
 */
class PinnedHttp1ControlClientTest {

    @Test
    fun `get writes http11 close gzip host and filters range and managed headers`() {
        val server = FakePinnedServer()
        server.enqueueRaw(httpBytes(body = "hello".toByteArray(StandardCharsets.UTF_8)))
        val client = PinnedHttp1ControlClient(server, clockMs = { 0L })

        val result = client.get(
            url = "https://www2.ikanbot.com/api/getResN?videoId=w1&mtype=1",
            policy = policy(
                siteHeaders = mapOf(
                    "User-Agent" to "ikanbot-test",
                    "X-Site" to "secret",
                    "Range" to "bytes=0-1",
                    "Host" to "evil.test",
                    "Accept-Encoding" to "br",
                ),
            ),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )

        assertTrue(result is ControlHttpResult.Success)
        val response = (result as ControlHttpResult.Success).response
        assertEquals(200, response.status)
        assertEquals("hello", response.body)
        assertEquals("https://www2.ikanbot.com/api/getResN?videoId=w1&mtype=1", response.finalUrl)
        assertEquals(0, response.redirectCount)

        val request = server.requests.single()
        assertTrue(request.startsWith("GET /api/getResN?videoId=w1&mtype=1 HTTP/1.1\r\n"))
        assertTrue(request.contains("\r\nHost: www2.ikanbot.com\r\n"))
        assertTrue(request.contains("\r\nConnection: close\r\n"))
        assertTrue(request.contains("\r\nAccept-Encoding: gzip\r\n"))
        assertTrue(request.contains("\r\nUser-Agent: ikanbot-test\r\n"))
        assertTrue(request.contains("\r\nX-Site: secret\r\n"))
        assertFalse(request.contains("\r\nRange:", ignoreCase = true))
        assertFalse(request.contains("Accept-Encoding: br", ignoreCase = true))
        assertFalse(request.contains("evil.test", ignoreCase = true))
        assertEquals(1, server.closes)
        assertEquals("www2.ikanbot.com" to 443, server.hosts.single())
    }

    @Test
    fun `post writes utf8 body with length and content type`() {
        val server = FakePinnedServer()
        server.enqueueRaw(httpBytes(body = "{\"ok\":true}".toByteArray(StandardCharsets.UTF_8)))
        val client = PinnedHttp1ControlClient(server, clockMs = { 0L })

        val body = "{\"name\":\"测试\"}"
        val result = client.post(
            url = "https://www2.ikanbot.com/api/action",
            policy = policy(stage = VodRequestStage.DETAIL),
            endpoint = IkanbotSiteProfile.ENDPOINT,
            body = body,
            contentType = "application/json; charset=utf-8",
        )

        assertTrue(result is ControlHttpResult.Success)
        val request = server.requests.single()
        assertTrue(request.startsWith("POST /api/action HTTP/1.1\r\n"))
        assertTrue(request.contains("\r\nContent-Type: application/json; charset=utf-8\r\n"))
        assertTrue(request.contains("\r\nContent-Length: ${body.toByteArray(StandardCharsets.UTF_8).size}\r\n"))
        assertTrue(request.endsWith("\r\n\r\n$body"))
        assertFalse(request.contains("\r\nRange:", ignoreCase = true))
    }

    @Test
    fun `chunked response is decoded without trailers`() {
        val server = FakePinnedServer()
        val chunked = "4\r\nWiki\r\n5\r\npedia\r\n0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
        server.enqueueRaw(
            httpBytes(
                headers = listOf("Transfer-Encoding" to "chunked"),
                body = chunked,
                addContentLength = false,
            ),
        )
        val client = PinnedHttp1ControlClient(server, clockMs = { 0L })

        val result = client.get(
            url = "https://www2.ikanbot.com/chunked",
            policy = policy(),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )

        assertEquals("Wikipedia", (result as ControlHttpResult.Success).response.body)
    }

    @Test
    fun `gzip response is decoded and max response bytes are enforced on decompressed data`() {
        val server = FakePinnedServer()
        server.enqueueRaw(
            httpBytes(
                headers = listOf("Content-Encoding" to "gzip"),
                body = gzip("hello gzip"),
            ),
        )
        val client = PinnedHttp1ControlClient(server, clockMs = { 0L })

        val result = client.get(
            url = "https://www2.ikanbot.com/gzip",
            policy = policy(),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )
        assertEquals("hello gzip", (result as ControlHttpResult.Success).response.body)

        val bombServer = FakePinnedServer()
        bombServer.enqueueRaw(
            httpBytes(
                headers = listOf("Content-Encoding" to "gzip"),
                body = gzip("a".repeat(4_096)),
            ),
        )
        val bombClient = PinnedHttp1ControlClient(bombServer, clockMs = { 0L })
        val bombResult = bombClient.get(
            url = "https://www2.ikanbot.com/bomb",
            policy = policy(maxResponseBytes = 128L),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )
        assertEquals(
            VodSiteError.ContractMismatch(VodRequestStage.CATALOG, "maxResponseBytes"),
            (bombResult as ControlHttpResult.Failure).error,
        )
    }

    @Test
    fun `content length over limit and truncated body fail closed`() {
        val server = FakePinnedServer()
        server.enqueueRaw(httpBytes(body = "x".repeat(100).toByteArray(StandardCharsets.UTF_8)))
        val client = PinnedHttp1ControlClient(server, clockMs = { 0L })
        val limited = client.get(
            url = "https://www2.ikanbot.com/length",
            policy = policy(maxResponseBytes = 32L),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )
        assertEquals(
            VodSiteError.ContractMismatch(VodRequestStage.CATALOG, "maxResponseBytes"),
            (limited as ControlHttpResult.Failure).error,
        )

        val truncatedServer = FakePinnedServer()
        truncatedServer.enqueueRaw(
            "HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nshort".toByteArray(StandardCharsets.US_ASCII),
        )
        val truncatedClient = PinnedHttp1ControlClient(truncatedServer, clockMs = { 0L })
        val truncated = truncatedClient.get(
            url = "https://www2.ikanbot.com/truncated",
            policy = policy(),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )
        assertEquals(
            VodSiteError.ContractMismatch(VodRequestStage.CATALOG, "body"),
            (truncated as ControlHttpResult.Failure).error,
        )
    }

    @Test
    fun `unsupported response encodings fail closed for every rejected value`() {
        val server = FakePinnedServer()
        val client = PinnedHttp1ControlClient(server, clockMs = { 0L })
        val values = listOf("zstd", "br", "gzip, br", "identity, zstd")

        values.forEach { encoding ->
            server.enqueueRaw(
                httpBytes(
                    headers = listOf("Content-Encoding" to encoding),
                    body = "x".toByteArray(StandardCharsets.UTF_8),
                ),
            )
            val result = client.get(
                url = "https://www2.ikanbot.com/encoding",
                policy = policy(),
                endpoint = IkanbotSiteProfile.ENDPOINT,
            )
            assertEquals(
                "encoding $encoding must use the combined fail-closed path",
                VodSiteError.ContractMismatch(VodRequestStage.CATALOG, "content-encoding"),
                (result as ControlHttpResult.Failure).error,
            )
        }

        val duplicateHeaderServer = FakePinnedServer()
        duplicateHeaderServer.enqueueRaw(
            httpBytes(
                headers = listOf(
                    "Content-Encoding" to "identity",
                    "Content-Encoding" to "br",
                ),
                body = "x".toByteArray(StandardCharsets.UTF_8),
            ),
        )
        val duplicateClient = PinnedHttp1ControlClient(duplicateHeaderServer, clockMs = { 0L })
        val duplicateResult = duplicateClient.get(
            url = "https://www2.ikanbot.com/encoding",
            policy = policy(),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )
        assertEquals(
            VodSiteError.ContractMismatch(VodRequestStage.CATALOG, "content-encoding"),
            (duplicateResult as ControlHttpResult.Failure).error,
        )
    }

    @Test
    fun `deflate response is decoded`() {
        val server = FakePinnedServer()
        server.enqueueRaw(
            httpBytes(
                headers = listOf("Content-Encoding" to "deflate"),
                body = deflate("hello deflate"),
            ),
        )
        val client = PinnedHttp1ControlClient(server, clockMs = { 0L })

        val result = client.get(
            url = "https://www2.ikanbot.com/deflate",
            policy = policy(),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )

        assertEquals(
            "hello deflate",
            (result as ControlHttpResult.Success).response.body,
        )
    }

    @Test
    fun `malformed status line and header fail with structured contract mismatch`() {
        val statusServer = FakePinnedServer()
        statusServer.enqueueRaw("NOT HTTP\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        val statusClient = PinnedHttp1ControlClient(statusServer, clockMs = { 0L })
        val status = statusClient.get(
            url = "https://www2.ikanbot.com/malformed",
            policy = policy(),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )
        assertEquals(
            VodSiteError.ContractMismatch(VodRequestStage.CATALOG, "status-line"),
            (status as ControlHttpResult.Failure).error,
        )

        val headerServer = FakePinnedServer()
        headerServer.enqueueRaw(
            "HTTP/1.1 200 OK\r\nInvalidHeader\r\n\r\n".toByteArray(StandardCharsets.US_ASCII),
        )
        val headerClient = PinnedHttp1ControlClient(headerServer, clockMs = { 0L })
        val header = headerClient.get(
            url = "https://www2.ikanbot.com/malformed",
            policy = policy(),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )
        assertEquals(
            VodSiteError.ContractMismatch(VodRequestStage.CATALOG, "headers"),
            (header as ControlHttpResult.Failure).error,
        )
    }

    @Test
    fun `cross host redirect opens a new pinned connection and clears site headers`() {
        val server = FakePinnedServer()
        server.enqueueRaw(
            httpBytes(
                statusLine = "302 Found",
                headers = listOf("Location" to "https://other.example.test/landing"),
            ),
        )
        server.enqueueRaw(httpBytes(body = "landed".toByteArray(StandardCharsets.UTF_8)))
        val client = PinnedHttp1ControlClient(server, clockMs = { 0L })

        val result = client.get(
            url = "https://www2.ikanbot.com/start",
            policy = policy(followRedirects = true, siteHeaders = mapOf("X-Site" to "secret")),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )

        val response = (result as ControlHttpResult.Success).response
        assertEquals("landed", response.body)
        assertEquals(1, response.redirectCount)
        assertEquals("https://other.example.test/landing", response.finalUrl)
        assertEquals(2, server.openCalls)
        assertEquals(
            listOf("www2.ikanbot.com" to 443, "other.example.test" to 443),
            server.hosts,
        )
        assertTrue(server.requests[0].contains("\r\nX-Site: secret\r\n"))
        assertFalse(server.requests[1].contains("X-Site:", ignoreCase = true))
        assertTrue(server.requests[1].startsWith("GET /landing HTTP/1.1\r\n"))
        assertEquals(2, server.closes)
    }

    @Test
    fun `https to http redirect downgrade is rejected without a second connection`() {
        val server = FakePinnedServer()
        server.enqueueRaw(
            httpBytes(
                statusLine = "302 Found",
                headers = listOf("Location" to "http://other.example.test/downgrade"),
            ),
        )
        val client = PinnedHttp1ControlClient(server, clockMs = { 0L })

        val result = client.get(
            url = "https://www2.ikanbot.com/start",
            policy = policy(followRedirects = true),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )

        assertEquals(
            VodSiteError.TlsOrSafetyReject("redirect downgrade"),
            (result as ControlHttpResult.Failure).error,
        )
        assertEquals(1, server.openCalls)
        assertEquals(1, server.closes)
    }

    @Test
    fun `redirect loop stops at max redirects and non following policy reports status`() {
        val loopServer = FakePinnedServer()
        repeat(2) {
            loopServer.enqueueRaw(
                httpBytes(
                    statusLine = "302 Found",
                    headers = listOf("Location" to "https://www2.ikanbot.com/again"),
                ),
            )
        }
        val loopClient = PinnedHttp1ControlClient(loopServer, clockMs = { 0L }, maxRedirects = 1)
        val loop = loopClient.get(
            url = "https://www2.ikanbot.com/start",
            policy = policy(followRedirects = true),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )
        assertEquals(
            VodSiteError.ContractMismatch(VodRequestStage.CATALOG, "maxRedirects"),
            (loop as ControlHttpResult.Failure).error,
        )
        assertEquals(2, loopServer.openCalls)

        val noFollowServer = FakePinnedServer()
        noFollowServer.enqueueRaw(
            httpBytes(
                statusLine = "302 Found",
                headers = listOf("Location" to "https://www2.ikanbot.com/again"),
            ),
        )
        val noFollowClient = PinnedHttp1ControlClient(noFollowServer, clockMs = { 0L })
        val noFollow = noFollowClient.get(
            url = "https://www2.ikanbot.com/start",
            policy = policy(followRedirects = false),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )
        assertEquals(
            VodSiteError.HttpStatus(302, VodRequestStage.CATALOG),
            (noFollow as ControlHttpResult.Failure).error,
        )
        assertEquals(1, noFollowServer.openCalls)
    }

    @Test
    fun `get and post methods and status errors map to typed failures`() {
        val server = FakePinnedServer()
        listOf(401, 403, 404, 500, 503).forEach { code ->
            server.enqueueRaw(httpBytes(statusLine = "$code Error"))
        }
        val client = PinnedHttp1ControlClient(server, clockMs = { 0L })

        listOf(401, 403, 404, 500, 503).forEach { code ->
            val result = client.get(
                url = "https://www2.ikanbot.com/status/$code",
                policy = policy(stage = VodRequestStage.RESOLVE),
                endpoint = IkanbotSiteProfile.ENDPOINT,
            )
            assertEquals(
                VodSiteError.HttpStatus(code, VodRequestStage.RESOLVE),
                (result as ControlHttpResult.Failure).error,
            )
        }
    }

    @Test
    fun `connect rejection timeout and network errors map without leaking details`() {
        val server = FakePinnedServer()
        server.enqueueError(VodSiteError.TlsOrSafetyReject("bad certificate"))
        server.enqueueError(VodSiteError.Timeout(VodRequestStage.DETAIL))
        server.enqueueError(VodSiteError.NetworkUnavailable)
        val client = PinnedHttp1ControlClient(server, clockMs = { 0L })

        val tls = client.get(
            url = "https://www2.ikanbot.com/a",
            policy = policy(),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )
        assertEquals(
            VodSiteError.TlsOrSafetyReject("bad certificate"),
            (tls as ControlHttpResult.Failure).error,
        )

        val timeout = client.get(
            url = "https://www2.ikanbot.com/b",
            policy = policy(),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )
        assertEquals(
            VodSiteError.Timeout(VodRequestStage.CATALOG),
            (timeout as ControlHttpResult.Failure).error,
        )

        val network = client.get(
            url = "https://www2.ikanbot.com/c",
            policy = policy(),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )
        assertEquals(
            VodSiteError.NetworkUnavailable,
            (network as ControlHttpResult.Failure).error,
        )
    }

    @Test
    fun `read timeout and total deadline map to timeout`() {
        val socketOpener = PinnedControlConnectionOpener { _, _, _ ->
            val failingInput = object : InputStream() {
                override fun read(): Int = throw SocketTimeoutException("read timeout")
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    throw SocketTimeoutException("read timeout")
            }
            PinnedControlConnectResult.Opened(
                PinnedControlConnection(
                    input = failingInput,
                    output = ByteArrayOutputStream(),
                ),
            )
        }
        val socketClient = PinnedHttp1ControlClient(socketOpener, clockMs = { 0L })
        val socketResult = socketClient.get(
            url = "https://www2.ikanbot.com/socket-timeout",
            policy = policy(timeoutMs = 1_000),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )
        assertEquals(
            VodSiteError.Timeout(VodRequestStage.CATALOG, VodSiteError.Timeout.REASON_READ),
            (socketResult as ControlHttpResult.Failure).error,
        )

        val response = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"
            .toByteArray(StandardCharsets.US_ASCII)
        var now = 0L
        val deadlineOpener = PinnedControlConnectionOpener { _, _, _ ->
            var index = 0
            val slowInput = object : InputStream() {
                override fun read(): Int {
                    now = 10_000L
                    return if (index < response.size) response[index++].toInt() and 0xFF else -1
                }
            }
            PinnedControlConnectResult.Opened(
                PinnedControlConnection(
                    input = slowInput,
                    output = ByteArrayOutputStream(),
                ),
            )
        }
        val deadlineClient = PinnedHttp1ControlClient(deadlineOpener, clockMs = { now })
        val deadlineResult = deadlineClient.get(
            url = "https://www2.ikanbot.com/total-timeout",
            policy = policy(timeoutMs = 1_000),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )
        assertEquals(
            VodSiteError.Timeout(VodRequestStage.CATALOG, VodSiteError.Timeout.REASON_TOTAL),
            (deadlineResult as ControlHttpResult.Failure).error,
        )
    }

    @Test
    fun `get forces GET even when caller provides a POST policy`() {
        val server = FakePinnedServer()
        server.enqueueRaw(httpBytes(body = "ok".toByteArray(StandardCharsets.UTF_8)))
        val client = PinnedHttp1ControlClient(server, clockMs = { 0L })

        client.get(
            url = "https://www2.ikanbot.com/force-get",
            policy = policy(method = VodHttpMethod.POST),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )

        assertTrue(server.requests.single().startsWith("GET /force-get HTTP/1.1\r\n"))
    }

    @Test
    fun `media and poster policies are rejected before opening a connection`() {
        val server = FakePinnedServer()
        val client = PinnedHttp1ControlClient(server, clockMs = { 0L })

        listOf(VodRequestStage.MEDIA, VodRequestStage.POSTER).forEach { stage ->
            val error = assertThrows(IllegalArgumentException::class.java) {
                client.execute(
                    url = "https://www2.ikanbot.com/control-only",
                    policy = policy(stage = stage),
                    endpoint = IkanbotSiteProfile.ENDPOINT,
                )
            }
            assertTrue(error.message.orEmpty().contains("control-plane"))
        }
        assertEquals(0, server.openCalls)
    }

    @Test
    fun idempotentGetRetriesOnceOnTlsHandshakeTimeout() {
        val server = FakePinnedServer()
        server.enqueueError(
            VodSiteError.Timeout(VodRequestStage.CATALOG, VodSiteError.Timeout.REASON_TLS_HANDSHAKE),
        )
        server.enqueueRaw(httpBytes(body = "ok".toByteArray(StandardCharsets.UTF_8)))
        val client = PinnedHttp1ControlClient(opener = server, maxTransientRetries = 1)

        val result = client.get(
            url = "https://www2.ikanbot.com/retry-tls",
            policy = policy(method = VodHttpMethod.GET, timeoutMs = 6_000),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )

        assertTrue(result is ControlHttpResult.Success)
        assertEquals("ok", (result as ControlHttpResult.Success).response.body)
        assertEquals(2, server.openCalls)
    }

    @Test
    fun idempotentGetDoesNotRetryOnTlsHandshakeReject() {
        val server = FakePinnedServer()
        server.enqueueError(VodSiteError.TlsOrSafetyReject("tls handshake failed"))
        val client = PinnedHttp1ControlClient(opener = server, maxTransientRetries = 1)

        val result = client.get(
            url = "https://www2.ikanbot.com/tls-reject",
            policy = policy(method = VodHttpMethod.GET, timeoutMs = 6_000),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )

        assertTrue(result is ControlHttpResult.Failure)
        assertEquals(
            VodSiteError.TlsOrSafetyReject("tls handshake failed"),
            (result as ControlHttpResult.Failure).error,
        )
        assertEquals(1, server.openCalls)
    }

    @Test
    fun interruptedRequestDoesNotRetryOrReportSuccess() {
        val server = FakePinnedServer()
        server.enqueueError(
            VodSiteError.Timeout(VodRequestStage.CATALOG, VodSiteError.Timeout.REASON_TLS_HANDSHAKE),
        )
        server.enqueueRaw(httpBytes(body = "ok".toByteArray(StandardCharsets.UTF_8)))
        val client = PinnedHttp1ControlClient(opener = server, maxTransientRetries = 1)

        Thread.currentThread().interrupt()
        try {
            val result = client.get(
                url = "https://www2.ikanbot.com/interrupted",
                policy = policy(method = VodHttpMethod.GET, timeoutMs = 6_000),
                endpoint = IkanbotSiteProfile.ENDPOINT,
            )
            assertTrue(result is ControlHttpResult.Failure)
            assertEquals(VodSiteError.NetworkUnavailable, (result as ControlHttpResult.Failure).error)
            assertEquals(1, server.openCalls)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun netDiagUsesExplicitSiteKeyAndExpandedHostClasses() {
        VodTraceRecorder.clear()
        try {
            val sessionId = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 0L)
            val server = FakePinnedServer()
            repeat(10) { server.enqueueRaw(httpBytes(body = "ok".toByteArray(StandardCharsets.UTF_8))) }
            val client = PinnedHttp1ControlClient(server, clockMs = { 0L })
            val endpoint = VodSiteEndpointConfig(baseUrl = "https://tv.lxyy.club")

            val events = VodControlCancellation.withScope(
                VodControlCancellation.Scope(trace = VodTraceContext(sessionId, 1)),
            ) {
                client.get(
                    url = "https://www.xifanys.com/api/a",
                    policy = policy(siteHeaders = emptyMap()),
                    endpoint = endpoint,
                )
                client.get(
                    url = "https://www.jisuzhuiju.com/api/a",
                    policy = policy(siteHeaders = emptyMap()),
                    endpoint = endpoint,
                )
                client.get(
                    url = "https://tv.lxyy.club/api/a",
                    policy = policy(siteHeaders = emptyMap()),
                    endpoint = endpoint,
                )
                client.get(
                    url = "https://www.xifanys.com/api/a",
                    policy = policy(siteHeaders = emptyMap(), siteKey = "xifang"),
                    endpoint = endpoint,
                )
                val mixedCase = client.get(
                    url = "https://www.XIFANYS.com/api/a",
                    policy = policy(siteHeaders = emptyMap()),
                    endpoint = endpoint,
                )
                assertTrue(mixedCase is ControlHttpResult.Success)
                client.get(
                    url = "https://new.playerla.com/api/hub/resolve",
                    policy = policy(siteHeaders = emptyMap()),
                    endpoint = endpoint,
                )
                client.get(
                    url = "https://playerla.com/api/hub/resolve",
                    policy = policy(siteHeaders = emptyMap()),
                    endpoint = endpoint,
                )
                client.get(
                    url = "https://back.playerla.com/api/hub/resolve",
                    policy = policy(siteHeaders = emptyMap()),
                    endpoint = endpoint,
                )
                client.get(
                    url = "https://evil-playerla.com/api/hub/resolve",
                    policy = policy(siteHeaders = emptyMap()),
                    endpoint = endpoint,
                )
                client.get(
                    url = "https://new.playerla.com/api/hub/resolve",
                    policy = policy(siteHeaders = emptyMap(), siteKey = "explicit"),
                    endpoint = endpoint,
                )
                VodTraceRecorder.snapshot().single().events
            }
            assertEquals(
                listOf(
                    "xifang", "jisuzhuiju", "lxyy", "xifang", "xifang",
                    "xingfan", "xingfan", "xingfan", "other", "explicit",
                ),
                events.map { it.siteKey },
            )
            assertEquals(
                listOf(
                    "xifang", "jisuzhuiju", "lxyy", "xifang", "xifang",
                    "xingfan", "xingfan", "xingfan", "other", "xingfan",
                ),
                events.map { it.hostClass },
            )
        } finally {
            VodTraceRecorder.clear()
        }
    }

    @Test
    fun resolvePolicyRecordsTraceStageC() {
        VodTraceRecorder.clear()
        try {
            val sessionId = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 0L)
            val server = FakePinnedServer()
            server.enqueueRaw(httpBytes(body = "ok".toByteArray(StandardCharsets.UTF_8)))
            val client = PinnedHttp1ControlClient(server, clockMs = { 0L })

            val result = VodControlCancellation.withScope(
                VodControlCancellation.Scope(trace = VodTraceContext(sessionId, 1)),
            ) {
                client.get(
                    url = "https://new.playerla.com/api/hub/resolve",
                    policy = policy(
                        stage = VodRequestStage.RESOLVE,
                        siteHeaders = emptyMap(),
                    ),
                    endpoint = XingfanSiteProfile.ENDPOINT,
                )
            }

            assertTrue(result is ControlHttpResult.Success)
            val event = VodTraceRecorder.snapshot().single().events.single()
            assertEquals(VodTraceStage.C, event.stage)
            assertEquals("xingfan", event.hostClass)
        } finally {
            VodTraceRecorder.clear()
        }
    }

    @Test
    fun cancelledControlRequestIsReportedSeparately() {
        VodTraceRecorder.clear()
        try {
            val sessionId = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 0L)
            val token = VodPreparationToken()
            var opens = 0
            val opener = PinnedControlConnectionOpener { _, _, _ ->
                opens += 1
                PinnedControlConnectResult.Opened(
                    PinnedControlConnection(
                        input = object : InputStream() {
                            override fun read(): Int {
                                token.cancel()
                                throw IOException("cancelled")
                            }
                        },
                        output = ByteArrayOutputStream(),
                    ),
                )
            }
            val client = PinnedHttp1ControlClient(opener = opener, maxTransientRetries = 1)
            val result = VodControlCancellation.withScope(
                VodControlCancellation.Scope(
                    token = token,
                    trace = VodTraceContext(sessionId, 1),
                ),
            ) {
                client.get(
                    url = "https://www2.ikanbot.com/cancel",
                    policy = policy(),
                    endpoint = IkanbotSiteProfile.ENDPOINT,
                )
            }

            assertTrue(result is ControlHttpResult.Failure)
            assertEquals(1, opens)
            val cancelledEvent = VodTraceRecorder.snapshot().single().events.single()
            assertEquals("cancelled", cancelledEvent.errorClass)
            assertTrue(VodTraceRecorder.formatSanitizedReport().contains("error=cancelled"))

            val preCancelledToken = VodPreparationToken().apply { cancel() }
            val preCancelClient = PinnedHttp1ControlClient(
                opener = PinnedControlConnectionOpener { _, _, _ ->
                    error("pre-cancelled request must not open a connection")
                },
            )
            val preCancelled = VodControlCancellation.withScope(
                VodControlCancellation.Scope(
                    token = preCancelledToken,
                    trace = VodTraceContext(sessionId, 1),
                ),
            ) {
                preCancelClient.get(
                    url = "https://www2.ikanbot.com/pre-cancel",
                    policy = policy(),
                    endpoint = IkanbotSiteProfile.ENDPOINT,
                )
            }
            assertTrue(preCancelled is ControlHttpResult.Failure)
            assertEquals(1, VodTraceRecorder.snapshot().single().events.size)

            val networkClient = PinnedHttp1ControlClient(
                opener = PinnedControlConnectionOpener { _, _, _ ->
                    PinnedControlConnectResult.Rejected(VodSiteError.NetworkUnavailable)
                },
            )
            val network = VodControlCancellation.withScope(
                VodControlCancellation.Scope(trace = VodTraceContext(sessionId, 1)),
            ) {
                networkClient.get(
                    url = "https://www2.ikanbot.com/network",
                    policy = policy(),
                    endpoint = IkanbotSiteProfile.ENDPOINT,
                )
            }
            assertTrue(network is ControlHttpResult.Failure)
            val events = VodTraceRecorder.snapshot().single().events
            assertEquals(2, events.size)
            assertEquals("network", events.last().errorClass)
        } finally {
            VodTraceRecorder.clear()
        }
    }

    @Test
    fun blockingDnsCancellationIsReportedAsCancelledWithoutRetry() {
        VodTraceRecorder.clear()
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-pinned-dns-cancel").apply { isDaemon = true }
        }
        val resolverStarted = CountDownLatch(1)
        val releaseResolver = CountDownLatch(1)
        val token = VodPreparationToken()
        var resolverCalls = 0
        var rawCalls = 0
        try {
            val sessionId = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 0L)
            val connector = DnsPinnedSocketConnector(
                resolver = {
                    resolverCalls += 1
                    resolverStarted.countDown()
                    releaseResolver.await(5, TimeUnit.SECONDS)
                    listOf(InetAddress.getByName("93.184.216.34"))
                },
                rawSocketFactory = { _, _, _ ->
                    rawCalls += 1
                    java.net.Socket()
                },
                timeoutMs = 5_000,
                dnsExecutor = executor,
            )
            val client = PinnedHttp1ControlClient(connector = connector, maxTransientRetries = 1)
            val canceller = Thread {
                resolverStarted.await(5, TimeUnit.SECONDS)
                token.cancel()
            }.apply {
                isDaemon = true
                start()
            }
            val startedAtMs = System.nanoTime() / 1_000_000L
            val result = VodControlCancellation.withScope(
                VodControlCancellation.Scope(
                    token = token,
                    trace = VodTraceContext(sessionId, 1),
                ),
            ) {
                client.get(
                    url = "https://www2.ikanbot.com/cancel-dns",
                    policy = policy(),
                    endpoint = IkanbotSiteProfile.ENDPOINT,
                )
            }
            val elapsedMs = System.nanoTime() / 1_000_000L - startedAtMs
            canceller.interrupt()

            assertTrue(result is ControlHttpResult.Failure)
            assertTrue(resolverStarted.await(1, TimeUnit.SECONDS))
            assertTrue("cancelled DNS should return quickly, elapsed=$elapsedMs", elapsedMs < 1_500L)
            assertEquals(1, resolverCalls)
            assertEquals(0, rawCalls)
            val event = VodTraceRecorder.snapshot().single().events.single()
            assertEquals("cancelled", event.errorClass)
            assertEquals(1, event.attempt)
        } finally {
            releaseResolver.countDown()
            executor.shutdownNow()
            VodTraceRecorder.clear()
        }
    }

    @Test
    fun blockingDnsTimeoutIsReportedAsTimeoutWithoutRetry() {
        VodTraceRecorder.clear()
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-pinned-dns-timeout").apply { isDaemon = true }
        }
        val resolverStarted = CountDownLatch(1)
        val releaseResolver = CountDownLatch(1)
        var resolverCalls = 0
        var rawCalls = 0
        try {
            val sessionId = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 0L)
            val connector = DnsPinnedSocketConnector(
                resolver = {
                    resolverCalls += 1
                    resolverStarted.countDown()
                    releaseResolver.await(5, TimeUnit.SECONDS)
                    listOf(InetAddress.getByName("93.184.216.34"))
                },
                rawSocketFactory = { _, _, _ ->
                    rawCalls += 1
                    java.net.Socket()
                },
                timeoutMs = 200,
                dnsExecutor = executor,
            )
            val client = PinnedHttp1ControlClient(connector = connector, maxTransientRetries = 1)
            val startedAtMs = System.nanoTime() / 1_000_000L
            val result = VodControlCancellation.withScope(
                VodControlCancellation.Scope(
                    trace = VodTraceContext(sessionId, 1),
                ),
            ) {
                client.get(
                    url = "https://www2.ikanbot.com/timeout-dns",
                    policy = policy(timeoutMs = 200),
                    endpoint = IkanbotSiteProfile.ENDPOINT,
                )
            }
            val elapsedMs = System.nanoTime() / 1_000_000L - startedAtMs

            assertTrue(result is ControlHttpResult.Failure)
            val error = (result as ControlHttpResult.Failure).error
            assertTrue(error is VodSiteError.Timeout)
            assertEquals(VodSiteError.Timeout.REASON_DNS, (error as VodSiteError.Timeout).reason)
            assertTrue(resolverStarted.await(1, TimeUnit.SECONDS))
            assertTrue("DNS timeout should honor budget, elapsed=$elapsedMs", elapsedMs < 1_500L)
            assertEquals(1, resolverCalls)
            assertEquals(0, rawCalls)
            val event = VodTraceRecorder.snapshot().single().events.single()
            assertEquals("timeout", event.errorClass)
            assertEquals(1, event.attempt)
        } finally {
            releaseResolver.countDown()
            executor.shutdownNow()
            VodTraceRecorder.clear()
        }
    }

    @Test
    fun explicitSiteKeyDoesNotBypassHttpsRequirement() {
        val server = FakePinnedServer()
        val client = PinnedHttp1ControlClient(server, clockMs = { 0L })

        val result = client.get(
            url = "http://www.xifanys.com/api/a",
            policy = policy(siteHeaders = mapOf("X-Site" to "secret"), siteKey = "xifang"),
            endpoint = VodSiteEndpointConfig(baseUrl = "https://www.xifanys.com"),
        )

        assertTrue(result is ControlHttpResult.Failure)
        assertTrue((result as ControlHttpResult.Failure).error is VodSiteError.TlsOrSafetyReject)
        assertEquals(0, server.openCalls)
    }

    @Test
    fun idempotentGetDoesNotRetryOnHttp4xxOrSafetyReject() {
        val server404 = FakePinnedServer()
        server404.enqueueRaw(httpBytes(statusLine = "404 Not Found", body = "nope".toByteArray(StandardCharsets.UTF_8)))
        val client404 = PinnedHttp1ControlClient(opener = server404, maxTransientRetries = 1)

        val res404 = client404.get(
            url = "https://www2.ikanbot.com/missing",
            policy = policy(method = VodHttpMethod.GET, timeoutMs = 6_000),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )
        assertTrue(res404 is ControlHttpResult.Failure)
        assertEquals(1, server404.openCalls)

        val serverSafety = FakePinnedServer()
        serverSafety.enqueueError(VodSiteError.TlsOrSafetyReject("resolved address rejected by safety policy"))
        val clientSafety = PinnedHttp1ControlClient(opener = serverSafety, maxTransientRetries = 1)

        val resSafety = clientSafety.get(
            url = "https://www2.ikanbot.com/blocked",
            policy = policy(method = VodHttpMethod.GET, timeoutMs = 6_000),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )
        assertTrue(resSafety is ControlHttpResult.Failure)
        assertEquals(1, serverSafety.openCalls)
    }

    @Test
    fun postDoesNotRetryOnTransientNetworkFailure() {
        val server = FakePinnedServer()
        server.enqueueError(VodSiteError.NetworkUnavailable)
        val client = PinnedHttp1ControlClient(opener = server, maxTransientRetries = 1)

        val result = client.post(
            url = "https://www2.ikanbot.com/api",
            policy = policy(method = VodHttpMethod.POST, timeoutMs = 6_000),
            endpoint = IkanbotSiteProfile.ENDPOINT,
            body = "{}",
        )

        assertTrue(result is ControlHttpResult.Failure)
        assertEquals(1, server.openCalls)
    }

    @Test
    fun readTimeoutInvokesTransientFailureCallbackAnd404DoesNot() {
        var transientFailureCount = 0
        var successCount = 0
        val timeoutOpener = PinnedControlConnectionOpener { _, _, _ ->
            PinnedControlConnectResult.Opened(
                PinnedControlConnection(
                    input = object : java.io.InputStream() {
                        override fun read(): Int = throw java.net.SocketTimeoutException("read timeout")
                    },
                    output = ByteArrayOutputStream(),
                    onResponseSuccess = { successCount += 1 },
                    onResponseTransientFailure = { transientFailureCount += 1 },
                ),
            )
        }
        val timeoutClient = PinnedHttp1ControlClient(opener = timeoutOpener, maxTransientRetries = 0)
        val timeoutRes = timeoutClient.get(
            url = "https://www2.ikanbot.com/slow-read",
            policy = policy(method = VodHttpMethod.GET, timeoutMs = 5_000),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )
        assertTrue(timeoutRes is ControlHttpResult.Failure)
        assertEquals(1, transientFailureCount)
        assertEquals(0, successCount)

        var failureOn404 = 0
        val notFoundOpener = PinnedControlConnectionOpener { _, _, _ ->
            PinnedControlConnectResult.Opened(
                PinnedControlConnection(
                    input = httpBytes(statusLine = "404 Not Found", body = "nope".toByteArray(StandardCharsets.UTF_8)).inputStream(),
                    output = ByteArrayOutputStream(),
                    onResponseTransientFailure = { failureOn404 += 1 },
                ),
            )
        }
        val notFoundClient = PinnedHttp1ControlClient(opener = notFoundOpener, maxTransientRetries = 0)
        val notFoundRes = notFoundClient.get(
            url = "https://www2.ikanbot.com/missing-no-cooldown",
            policy = policy(method = VodHttpMethod.GET, timeoutMs = 5_000),
            endpoint = IkanbotSiteProfile.ENDPOINT,
        )
        assertTrue(notFoundRes is ControlHttpResult.Failure)
        assertEquals(0, failureOn404)
    }

    private fun policy(
        stage: VodRequestStage = VodRequestStage.CATALOG,
        method: VodHttpMethod = VodHttpMethod.GET,
        followRedirects: Boolean = false,
        siteHeaders: Map<String, String> = mapOf("User-Agent" to "ikanbot-test"),
        timeoutMs: Int = 5_000,
        maxResponseBytes: Long = 1_024L * 1_024L,
        siteKey: String? = null,
    ): VodRequestPolicy = VodRequestPolicy(
        stage = stage,
        method = method,
        siteHeaders = siteHeaders,
        followRedirects = followRedirects,
        timeoutMs = timeoutMs,
        maxResponseBytes = maxResponseBytes,
        siteKey = siteKey,
    )
}

/**
 * 内存版 pinned 连接队列。每个请求按顺序消费一个预置响应或连接错误。
 */
internal class FakePinnedServer(
    initialResponses: List<Any> = emptyList(),
) : PinnedControlConnectionOpener {
    private val queue = ArrayDeque<Any>(initialResponses)
    val requests = mutableListOf<String>()
    val hosts = mutableListOf<Pair<String, Int>>()
    val readTimeouts = mutableListOf<Int>()
    var openCalls: Int = 0
    var closes: Int = 0

    fun enqueueRaw(bytes: ByteArray) {
        queue.addLast(bytes)
    }

    fun enqueueError(error: VodSiteError) {
        queue.addLast(error)
    }

    override fun open(host: String, port: Int, timeoutMs: Int): PinnedControlConnectResult {
        openCalls += 1
        hosts += host to port
        if (queue.isEmpty()) error("unexpected connection for $host:$port")
        return when (val next = queue.removeFirst()) {
            is VodSiteError -> PinnedControlConnectResult.Rejected(next)
            is ByteArray -> {
                val output = ByteArrayOutputStream()
                PinnedControlConnectResult.Opened(
                    PinnedControlConnection(
                        input = ByteArrayInputStream(next),
                        output = output,
                        close = {
                            closes += 1
                            requests += output.toString(Charsets.UTF_8.name())
                        },
                        setReadTimeout = { readTimeouts += it },
                    ),
                )
            }
            else -> error("unsupported fake response type: ${next::class}")
        }
    }
}

/** 构造完整的 HTTP/1.1 响应字节；默认自动补 Content-Length。 */
internal fun httpBytes(
    statusLine: String = "200 OK",
    headers: List<Pair<String, String>> = emptyList(),
    body: ByteArray = ByteArray(0),
    addContentLength: Boolean = true,
): ByteArray {
    val allHeaders = headers.toMutableList()
    if (
        addContentLength &&
        allHeaders.none { it.first.equals("Content-Length", ignoreCase = true) } &&
        allHeaders.none { it.first.equals("Transfer-Encoding", ignoreCase = true) }
    ) {
        allHeaders += "Content-Length" to body.size.toString()
    }
    val head = buildString {
        append("HTTP/1.1 ").append(statusLine).append("\r\n")
        for ((name, value) in allHeaders) {
            append(name).append(": ").append(value).append("\r\n")
        }
        append("\r\n")
    }.toByteArray(StandardCharsets.ISO_8859_1)
    return head + body
}

/** gzip 压缩测试正文。 */
internal fun gzip(text: String): ByteArray {
    val out = ByteArrayOutputStream()
    GZIPOutputStream(out).use { it.write(text.toByteArray(StandardCharsets.UTF_8)) }
    return out.toByteArray()
}

/** zlib 包装的 deflate 压缩测试正文。 */
internal fun deflate(text: String): ByteArray {
    val out = ByteArrayOutputStream()
    DeflaterOutputStream(out, Deflater()).use { it.write(text.toByteArray(StandardCharsets.UTF_8)) }
    return out.toByteArray()
}
