package com.livetv.android.media

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * R-04 纯 JVM 回环：用生产同一份 [ScopedHeaderRedirectPolicy] 逐跳驱动真实
 * `HttpURLConnection`，验证重定向后专用请求头按 Host 白名单重新过滤。
 *
 * 本地服务用 JDK [ServerSocket] 实现最小 HTTP/1.1，零额外依赖。
 */
class VodScopedHeaderLoopbackTest {

    private lateinit var serverSocket: ServerSocket
    private lateinit var acceptThread: Thread
    private var port: Int = 0
    private val receivedHeaders = ConcurrentHashMap<String, Map<String, String>>()
    private val requestCount = AtomicInteger(0)

    private val scopedHeaders = mapOf(
        "Referer" to "https://source.example.test/play",
        "Origin" to "https://source.example.test",
        "X-Scoped-Token" to "scoped-token",
    )

    @Before
    fun setUp() {
        serverSocket = ServerSocket(0, 50, InetAddress.getByName("0.0.0.0"))
        port = serverSocket.localPort
        acceptThread = thread(isDaemon = true, name = "vod-loopback-http") {
            while (!serverSocket.isClosed) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: SocketException) {
                    break
                }
                thread(isDaemon = true) { handle(socket) }
            }
        }
    }

    @After
    fun tearDown() {
        serverSocket.close()
        acceptThread.join(2_000)
    }

    private fun handle(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 2_000
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine().orEmpty()
            val path = requestLine.split(' ').getOrNull(1)?.substringBefore('?').orEmpty()
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val separator = line.indexOf(':')
                if (separator > 0) {
                    headers[line.substring(0, separator).trim().lowercase()] =
                        line.substring(separator + 1).trim()
                }
            }
            requestCount.incrementAndGet()
            receivedHeaders[path] = headers
            val location = when (path) {
                "/non-whitelist-start" -> "http://127.0.0.2:$port/non-whitelist-hop"
                "/whitelist-start" -> "http://127.0.0.1:$port/whitelist-hop"
                "/http-start" -> "http://127.0.0.1:$port/http-hop"
                "/loop" -> "http://127.0.0.1:$port/loop"
                else -> null
            }
            val response = if (location != null) {
                "HTTP/1.1 302 Found\r\nLocation: $location\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            } else if (path == "/http-hop" || path == "/whitelist-hop" || path == "/non-whitelist-hop") {
                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
            } else {
                "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            }
            client.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
            client.getOutputStream().flush()
        }
    }

    /**
     * 与 ScopedHeaderDataSource 的逐跳策略保持一致：每跳按白名单过滤请求头，
     * 3xx 由 [ScopedHeaderRedirectPolicy.nextRedirectUrl] 裁决，最多跟随 5 次。
     */
    private fun fetch(
        startUrl: String,
        allowedHostSuffixes: Set<String>,
        requireHttps: Boolean,
        safetyCheck: ((String) -> Boolean)? = null,
        headers: Map<String, String> = scopedHeaders,
    ): Int {
        var currentUrl = startUrl
        var hops = 0
        while (true) {
            if (requireHttps && !currentUrl.startsWith("https://", ignoreCase = true)) {
                throw IOException("VOD media URL must be HTTPS")
            }
            if (safetyCheck?.invoke(currentUrl) == false) {
                throw IOException("VOD media URL rejected by safety policy")
            }
            val scoped = ScopedHeaderRedirectPolicy.requestHeadersForHop(
                url = currentUrl,
                headers = headers,
                allowedHostSuffixes = allowedHostSuffixes,
                requireHttps = requireHttps,
            )
            val connection = URI(currentUrl).toURL().openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 2_000
            connection.readTimeout = 2_000
            scoped.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            val status = connection.responseCode
            if (status in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                val next = ScopedHeaderRedirectPolicy.nextRedirectUrl(
                    baseUrl = currentUrl,
                    location = location,
                    responseCode = status,
                    requireHttps = requireHttps,
                    urlSafetyCheck = safetyCheck,
                    allowedHostSuffixes = allowedHostSuffixes,
                ) ?: throw IOException("redirect rejected: HTTP $status")
                if (hops >= MAX_REDIRECTS) throw IOException("too many redirects")
                currentUrl = next
                hops++
                continue
            }
            connection.inputStream?.use { it.readBytes() }
            connection.disconnect()
            return status
        }
    }

    @Test
    fun `redirect to non whitelisted host drops scoped headers on second hop`() {
        val status = fetch(
            startUrl = "http://127.0.0.1:$port/non-whitelist-start",
            allowedHostSuffixes = setOf("127.0.0.1"),
            requireHttps = false,
        )

        assertEquals(200, status)
        assertTrue(receivedHeaders.getValue("/non-whitelist-start").containsKey("referer"))
        assertTrue(
            ScopedHeaderRedirectPolicy.requestHeadersForHop(
                url = "http://127.0.0.2:$port/non-whitelist-hop",
                headers = scopedHeaders,
                allowedHostSuffixes = setOf("127.0.0.1"),
                requireHttps = false,
            ).isEmpty(),
        )
        val secondHop = receivedHeaders.getValue("/non-whitelist-hop")
        assertNull(secondHop["referer"])
        assertNull(secondHop["origin"])
        assertNull(secondHop["x-scoped-token"])
    }

    @Test
    fun `redirect to whitelisted host reattaches scoped headers on second hop`() {
        val status = fetch(
            startUrl = "http://127.0.0.1:$port/whitelist-start",
            allowedHostSuffixes = setOf("127.0.0.1"),
            requireHttps = false,
        )

        assertEquals(200, status)
        assertTrue(
            ScopedHeaderRedirectPolicy.requestHeadersForHop(
                url = "http://127.0.0.1:$port/whitelist-hop",
                headers = scopedHeaders,
                allowedHostSuffixes = setOf("127.0.0.1"),
                requireHttps = false,
            ).containsKey("Origin"),
        )
        val secondHop = receivedHeaders.getValue("/whitelist-hop")
        assertEquals("https://source.example.test/play", secondHop["referer"])
        assertEquals("scoped-token", secondHop["x-scoped-token"])
    }

    @Test
    fun `live follows whitelisted http redirect while vod rejects cleartext`() {
        val liveStatus = fetch(
            startUrl = "http://127.0.0.1:$port/http-start",
            allowedHostSuffixes = setOf("127.0.0.1"),
            requireHttps = false,
        )
        assertEquals(200, liveStatus)

        val before = requestCount.get()
        var threw = false
        try {
            fetch(
                startUrl = "http://127.0.0.1:$port/http-start",
                allowedHostSuffixes = setOf("127.0.0.1"),
                requireHttps = true,
            )
        } catch (_: IOException) {
            threw = true
        }
        assertTrue("VOD must reject cleartext start URL", threw)
        assertEquals("VOD cleartext rejection must not open a connection", before, requestCount.get())

        assertNull(
            ScopedHeaderRedirectPolicy.nextRedirectUrl(
                baseUrl = "https://127.0.0.1:$port/http-start",
                location = "http://127.0.0.1:$port/http-hop",
                responseCode = 302,
                requireHttps = true,
                urlSafetyCheck = null,
                allowedHostSuffixes = setOf("127.0.0.1"),
            ),
        )
    }

    @Test
    fun `redirect loop stops after five hops without hanging`() {
        requestCount.set(0)
        var threw = false
        try {
            fetch(
                startUrl = "http://127.0.0.1:$port/loop",
                allowedHostSuffixes = setOf("127.0.0.1"),
                requireHttps = false,
            )
        } catch (e: IOException) {
            threw = e.message?.contains("too many redirects") == true
        }

        assertTrue("loop must fail with too many redirects", threw)
        assertEquals(MAX_REDIRECTS + 1, requestCount.get())
    }

    @Test
    fun `mgtv live allows whitelisted cleartext redirect and carries scoped headers`() {
        val mgtvHeaders = mapOf(
            "Origin" to "https://www.mgtv.com",
            "Referer" to "https://www.mgtv.com/",
        )
        val cleartextTarget = ScopedHeaderRedirectPolicy.nextRedirectUrl(
            baseUrl = "https://padal.qing.mgtv.com/live.m3u8",
            location = "http://hlsal-1.qing.mgtv.com/live.m3u8",
            responseCode = 302,
            requireHttps = false,
            urlSafetyCheck = null,
            allowedHostSuffixes = setOf("mgtv.com"),
        )
        assertEquals("http://hlsal-1.qing.mgtv.com/live.m3u8", cleartextTarget)
        val target = cleartextTarget ?: throw AssertionError("cleartext redirect must be allowed")

        assertEquals(
            mgtvHeaders,
            ScopedHeaderRedirectPolicy.requestHeadersForHop(
                url = target,
                headers = mgtvHeaders,
                allowedHostSuffixes = setOf("mgtv.com"),
                requireHttps = false,
            ),
        )

        // 回环模拟明文回源：白名单内的 HTTP 目标保留专用请求头。
        val status = fetch(
            startUrl = "http://127.0.0.1:$port/http-start",
            allowedHostSuffixes = setOf("127.0.0.1"),
            requireHttps = false,
            headers = mgtvHeaders,
        )
        assertEquals(200, status)
        val secondHop = receivedHeaders.getValue("/http-hop")
        assertEquals("https://www.mgtv.com/", secondHop["referer"])
    }

    @Test
    fun `mgtv live allows non whitelist redirect and strips scoped headers`() {
        val mgtvHeaders = mapOf(
            "Origin" to "https://www.mgtv.com",
            "Referer" to "https://www.mgtv.com/",
        )
        val nonWhitelistTarget = ScopedHeaderRedirectPolicy.nextRedirectUrl(
            baseUrl = "https://padal.qing.mgtv.com/live.m3u8",
            location = "https://cdn.thirdparty.invalid/live.m3u8",
            responseCode = 302,
            requireHttps = false,
            urlSafetyCheck = null,
            allowedHostSuffixes = setOf("mgtv.com"),
        )
        assertEquals("https://cdn.thirdparty.invalid/live.m3u8", nonWhitelistTarget)
        val target = nonWhitelistTarget ?: throw AssertionError("live redirect must be allowed")
        assertTrue(
            ScopedHeaderRedirectPolicy.requestHeadersForHop(
                url = target,
                headers = mgtvHeaders,
                allowedHostSuffixes = setOf("mgtv.com"),
                requireHttps = false,
            ).isEmpty(),
        )

        val status = fetch(
            startUrl = "http://127.0.0.1:$port/non-whitelist-start",
            allowedHostSuffixes = setOf("127.0.0.1"),
            requireHttps = false,
            headers = mgtvHeaders,
        )
        assertEquals(200, status)
        assertEquals(
            "https://www.mgtv.com/",
            receivedHeaders.getValue("/non-whitelist-start")["referer"],
        )
        val secondHop = receivedHeaders.getValue("/non-whitelist-hop")
        assertNull(secondHop["referer"])
        assertNull(secondHop["origin"])
        assertNull(secondHop["x-scoped-token"])
    }

    private companion object {
        const val MAX_REDIRECTS = 5
    }
}
