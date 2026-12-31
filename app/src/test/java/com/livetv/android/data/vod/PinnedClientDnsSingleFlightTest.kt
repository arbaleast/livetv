package com.livetv.android.data.vod

import com.livetv.android.domain.vod.DnsPinnedSocketConnector
import com.livetv.android.domain.vod.FakePinnedSslSocket
import com.livetv.android.domain.vod.VodControlCancellation
import com.livetv.android.domain.vod.VodHttpMethod
import com.livetv.android.domain.vod.VodPreparationToken
import com.livetv.android.domain.vod.VodRequestPolicy
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteEndpointConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HostnameVerifier

/**
 * Wave 2 P2-2 / P2-3 回归：控制面与清单预读共享连接器的 DNS 单飞、单飞表清理、
 * 跨 host 隔离，以及 prep token 关闭句柄零残留。
 */
class PinnedClientDnsSingleFlightTest {

    private val host = "www2.ikanbot.com"

    @Test
    fun `default constructors create one connector per client rather than per request`() {
        val httpSource = File("src/main/java/com/livetv/android/data/vod/PinnedHttp1ControlClient.kt")
            .readText(Charsets.UTF_8)
        val defaultStart = httpSource.indexOf("constructor() : this(")
        val defaultEnd = httpSource.indexOf("/** 仅用于测试", defaultStart)
        assertTrue(defaultStart > 0 && defaultEnd > defaultStart)
        val defaultBlock = httpSource.substring(defaultStart, defaultEnd)
        assertTrue(defaultBlock.contains("connector = DnsPinnedSocketConnector("))
        assertTrue(!defaultBlock.contains("opener ="))

        val manifestSource = File(
            "src/main/java/com/livetv/android/data/vod/PinnedManifestPrefetchClient.kt",
        ).readText(Charsets.UTF_8)
        assertTrue(manifestSource.contains("opener = openerForConnector("))
        assertTrue(manifestSource.contains("DnsPinnedSocketConnector(cooldownStore = VodEndpointCooldownStore.DEFAULT)"))
        assertTrue(manifestSource.contains("private fun openerForConnector("))
    }

    private fun endpoint(baseUrl: String = "https://www2.ikanbot.com"): VodSiteEndpointConfig =
        VodSiteEndpointConfig(
            baseUrl = baseUrl,
            exactSiteHeaderHosts = setOf("www2.ikanbot.com"),
        )

    private fun policy(followRedirects: Boolean = false): VodRequestPolicy = VodRequestPolicy(
        stage = VodRequestStage.CATALOG,
        method = VodHttpMethod.GET,
        followRedirects = followRedirects,
        timeoutMs = 5_000,
    )

    private fun response(body: String): ByteArray {
        val bytes = body.toByteArray(Charsets.UTF_8)
        return ("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
            .toByteArray(Charsets.UTF_8) + bytes
    }

    private fun connector(
        resolver: (String) -> List<InetAddress>,
        body: String,
        executor: java.util.concurrent.ExecutorService,
    ): DnsPinnedSocketConnector = DnsPinnedSocketConnector(
        hostSafetyCheck = { true },
        addressSafetyCheck = { true },
        resolver = resolver,
        rawSocketFactory = { _, _, _ -> Socket() },
        tlsWrapper = { _, _, _ -> FakePinnedSslSocket(response(body)) },
        hostnameVerifier = HostnameVerifier { _, _ -> true },
        timeoutMs = 5_000,
        dnsExecutor = executor,
    )

    private fun awaitDnsWaiters(
        connector: DnsPinnedSocketConnector,
        host: String,
        expected: Int,
        timeoutMs: Long = 3_000L,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            val lookups = privateField(connector, "dnsLookups") as Map<*, *>
            val lookup = lookups[host]
            if (lookup != null) {
                val waiters = privateField(lookup, "waiters") as AtomicInteger
                if (waiters.get() >= expected) return
            }
            Thread.sleep(10)
        }
        throw AssertionError("DNS waiter count did not reach $expected for $host")
    }

    private fun awaitDnsLookupsEmpty(connector: DnsPinnedSocketConnector, timeoutMs: Long = 3_000L) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            val lookups = privateField(connector, "dnsLookups") as Map<*, *>
            if (lookups.isEmpty()) return
            Thread.sleep(10)
        }
        throw AssertionError("dnsLookups was not cleaned")
    }

    private fun privateField(instance: Any, name: String): Any? {
        val field = instance.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.get(instance)
    }

    @Test
    fun `control client coalesces concurrent same host dns and cleans flight afterwards`() {
        val resolverCalls = AtomicInteger(0)
        val resolverStarted = CountDownLatch(1)
        val releaseResolver = CountDownLatch(1)
        val dnsExecutor = Executors.newFixedThreadPool(4)
        val connector = connector(
            resolver = {
                resolverCalls.incrementAndGet()
                resolverStarted.countDown()
                releaseResolver.await(5, TimeUnit.SECONDS)
                listOf(InetAddress.getByName("93.184.216.34"))
            },
            body = "{\"ok\":true}",
            executor = dnsExecutor,
        )
        val client = PinnedHttp1ControlClient(connector = connector, maxTransientRetries = 0)
        val requestExecutor = Executors.newFixedThreadPool(4)
        val ready = CountDownLatch(4)
        try {
            val futures = (1..4).map {
                requestExecutor.submit<ControlHttpResult> {
                    ready.countDown()
                    ready.await(2, TimeUnit.SECONDS)
                    client.get("https://$host/one", policy(), endpoint())
                }
            }
            assertTrue(resolverStarted.await(2, TimeUnit.SECONDS))
            awaitDnsWaiters(connector, host, expected = 4)
            releaseResolver.countDown()
            futures.forEach { result ->
                assertTrue(result.get(5, TimeUnit.SECONDS) is ControlHttpResult.Success)
            }
            assertEquals("4 个并发同 host 请求只能触发 1 次 DNS", 1, resolverCalls.get())
            awaitDnsLookupsEmpty(connector)

            val next = client.get("https://$host/two", policy(), endpoint())
            assertTrue(next is ControlHttpResult.Success)
            assertEquals("单飞表清理后后继请求应重新解析 DNS", 2, resolverCalls.get())
        } finally {
            releaseResolver.countDown()
            requestExecutor.shutdownNow()
            dnsExecutor.shutdownNow()
        }
    }

    @Test
    fun `different hosts resolve independently without cross host blocking`() {
        val slowHost = "slow.example.com"
        val fastHost = "fast.example.com"
        val resolverCalls = AtomicInteger(0)
        val slowResolverStarted = CountDownLatch(1)
        val releaseSlow = CountDownLatch(1)
        val dnsExecutor = Executors.newFixedThreadPool(4)
        val connector = connector(
            resolver = { requestedHost ->
                resolverCalls.incrementAndGet()
                if (requestedHost == slowHost) {
                    slowResolverStarted.countDown()
                    releaseSlow.await(5, TimeUnit.SECONDS)
                }
                listOf(InetAddress.getByName("93.184.216.34"))
            },
            body = "{}",
            executor = dnsExecutor,
        )
        val client = PinnedHttp1ControlClient(connector = connector, maxTransientRetries = 0)
        val slowExecutor = Executors.newSingleThreadExecutor()
        try {
            val slow = slowExecutor.submit<ControlHttpResult> {
                client.get("https://$slowHost/a", policy(), endpoint())
            }
            assertTrue(slowResolverStarted.await(2, TimeUnit.SECONDS))
            awaitDnsWaiters(connector, slowHost, expected = 1)

            val fast = client.get("https://$fastHost/b", policy(), endpoint("https://$fastHost"))
            assertTrue("另一 host 的 DNS 不得被慢解析阻塞", fast is ControlHttpResult.Success)

            releaseSlow.countDown()
            assertTrue(slow.get(5, TimeUnit.SECONDS) is ControlHttpResult.Success)
            assertEquals(2, resolverCalls.get())
        } finally {
            releaseSlow.countDown()
            slowExecutor.shutdownNow()
            dnsExecutor.shutdownNow()
        }
    }

    @Test
    fun `manifest prefetch shares connector dns single flight`() {
        val resolverCalls = AtomicInteger(0)
        val resolverStarted = CountDownLatch(1)
        val releaseResolver = CountDownLatch(1)
        val dnsExecutor = Executors.newFixedThreadPool(4)
        val connector = connector(
            resolver = {
                resolverCalls.incrementAndGet()
                resolverStarted.countDown()
                releaseResolver.await(5, TimeUnit.SECONDS)
                listOf(InetAddress.getByName("93.184.216.34"))
            },
            body = "#EXTM3U\n#EXTINF:4.0,\nseg0.ts\n",
            executor = dnsExecutor,
        )
        val client = PinnedManifestPrefetchClient(connector = connector)
        val requestExecutor = Executors.newFixedThreadPool(2)
        val ready = CountDownLatch(2)
        try {
            val futures = (1..2).map {
                requestExecutor.submit<Pair<String, String>?> {
                    ready.countDown()
                    ready.await(2, TimeUnit.SECONDS)
                    client.prefetch("https://$host/live.m3u8", VodPreparationToken())
                }
            }
            assertTrue(resolverStarted.await(2, TimeUnit.SECONDS))
            awaitDnsWaiters(connector, host, expected = 2)
            releaseResolver.countDown()
            val results = futures.map { it.get(5, TimeUnit.SECONDS) }
            assertTrue(results.all { it != null })
            assertEquals(1, resolverCalls.get())
            assertTrue(results.all { it!!.second == "https://$host/live.m3u8" })
            awaitDnsLookupsEmpty(connector)

            assertNotNull(client.prefetch("https://$host/live2.m3u8", VodPreparationToken()))
            assertEquals(2, resolverCalls.get())
        } finally {
            releaseResolver.countDown()
            requestExecutor.shutdownNow()
            dnsExecutor.shutdownNow()
        }
    }

    @Test
    fun `control client redirect hops leave no close handlers on token`() {
        val token = VodPreparationToken()
        val opened = AtomicInteger(0)
        val opener = PinnedControlConnectionOpener { _, _, _ ->
            opened.incrementAndGet()
            val response = if (opened.get() == 1) {
                "HTTP/1.1 302 Found\r\nLocation: https://$host/next\r\nContent-Length: 0\r\n\r\n"
            } else {
                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"
            }
            PinnedControlConnectResult.Opened(
                PinnedControlConnection(
                    input = ByteArrayInputStream(response.toByteArray(Charsets.UTF_8)),
                    output = ByteArrayOutputStream(),
                ),
            )
        }
        val client = PinnedHttp1ControlClient(
            opener = opener,
            maxRedirects = 3,
            maxTransientRetries = 0,
        )
        val result = VodControlCancellation.withScope(
            VodControlCancellation.Scope(token = token),
        ) {
            client.get("https://$host/start", policy(followRedirects = true), endpoint())
        }
        assertTrue(result is ControlHttpResult.Success)
        assertEquals(2, opened.get())
        assertEquals(0, token.activeCloseHandlerCountForTest())
    }

    @Test
    fun `manifest redirect hops and cancelled read leave no close handlers`() {
        val redirectToken = VodPreparationToken()
        val manifest = "#EXTM3U\n#EXTINF:4.0,\nseg0.ts\n"
        val opened = AtomicInteger(0)
        val redirectClient = PinnedManifestPrefetchClient(
            opener = PinnedControlConnectionOpener { _, _, _ ->
                opened.incrementAndGet()
                val response = if (opened.get() == 1) {
                    "HTTP/1.1 302 Found\r\nLocation: https://$host/next.m3u8\r\nContent-Length: 0\r\n\r\n"
                } else {
                    "HTTP/1.1 200 OK\r\nContent-Length: ${manifest.length}\r\n\r\n$manifest"
                }
                PinnedControlConnectResult.Opened(
                    PinnedControlConnection(
                        input = ByteArrayInputStream(response.toByteArray(Charsets.UTF_8)),
                        output = ByteArrayOutputStream(),
                    ),
                )
            },
        )
        assertNotNull(redirectClient.prefetch("https://$host/index.m3u8", redirectToken))
        assertEquals(2, opened.get())
        assertEquals(0, redirectToken.activeCloseHandlerCountForTest())

        val cancelledToken = VodPreparationToken()
        val openedLatch = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val blockingClient = PinnedManifestPrefetchClient(
            opener = PinnedControlConnectionOpener { _, _, _ ->
                openedLatch.countDown()
                PinnedControlConnectResult.Opened(
                    PinnedControlConnection(
                        input = object : java.io.InputStream() {
                            override fun read(): Int {
                                releaseRead.await(5, TimeUnit.SECONDS)
                                return -1
                            }
                        },
                        output = ByteArrayOutputStream(),
                        close = { closed.countDown() },
                    ),
                )
            },
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<Pair<String, String>?> {
                blockingClient.prefetch("https://$host/blocked.m3u8", cancelledToken)
            }
            assertTrue(openedLatch.await(2, TimeUnit.SECONDS))
            cancelledToken.cancel()
            assertTrue("取消必须立即关闭阻塞读取的连接", closed.await(2, TimeUnit.SECONDS))
            assertNull(future.get(3, TimeUnit.SECONDS))
            assertEquals(0, cancelledToken.activeCloseHandlerCountForTest())
            assertEquals(0, redirectToken.activeCloseHandlerCountForTest())
        } finally {
            releaseRead.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `multi address dns failure and cancelled handshake leave no close handlers`() {
        val failureToken = VodPreparationToken()
        val failureExecutor = Executors.newSingleThreadExecutor()
        try {
            val connector = DnsPinnedSocketConnector(
                hostSafetyCheck = { true },
                addressSafetyCheck = { true },
                resolver = {
                    listOf(
                        InetAddress.getByName("93.184.216.34"),
                        InetAddress.getByName("93.184.216.35"),
                    )
                },
                rawSocketFactory = { _, _, _ -> throw java.net.SocketTimeoutException("no route") },
                dnsExecutor = failureExecutor,
            )
            VodControlCancellation.withScope(VodControlCancellation.Scope(token = failureToken)) {
                connector.connect("multi.example.test", 443, timeoutMs = 5_000)
            }
            assertEquals(0, failureToken.activeCloseHandlerCountForTest())
        } finally {
            failureExecutor.shutdownNow()
        }

        val handshakeToken = VodPreparationToken()
        val handshakeExecutor = Executors.newSingleThreadExecutor()
        val handshakeStarted = CountDownLatch(1)
        val releaseHandshake = CountDownLatch(1)
        val fakeSsl = FakePinnedSslSocket().apply {
            onClose = { releaseHandshake.countDown() }
            handshakeBlocker = {
                handshakeStarted.countDown()
                if (!releaseHandshake.await(5, TimeUnit.SECONDS)) {
                    throw java.net.SocketTimeoutException("fake handshake was not interrupted by close")
                }
            }
        }
        try {
            val connector = DnsPinnedSocketConnector(
                hostSafetyCheck = { true },
                addressSafetyCheck = { true },
                resolver = { listOf(InetAddress.getByName("93.184.216.34")) },
                rawSocketFactory = { _, _, _ -> Socket() },
                tlsWrapper = { _, _, _ -> fakeSsl },
                hostnameVerifier = HostnameVerifier { _, _ -> true },
                timeoutMs = 5_000,
                dnsExecutor = handshakeExecutor,
            )
            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit<com.livetv.android.domain.vod.VodPinnedConnectResult> {
                    VodControlCancellation.withScope(VodControlCancellation.Scope(token = handshakeToken)) {
                        connector.connect("handshake.example.test", 443, timeoutMs = 5_000)
                    }
                }
                assertTrue(handshakeStarted.await(2, TimeUnit.SECONDS))
                handshakeToken.cancel()
                val result = future.get(3, TimeUnit.SECONDS)
                assertTrue(result is com.livetv.android.domain.vod.VodPinnedConnectResult.Rejected)
                assertEquals(0, handshakeToken.activeCloseHandlerCountForTest())
            } finally {
                executor.shutdownNow()
            }
        } finally {
            handshakeExecutor.shutdownNow()
        }
    }
}
