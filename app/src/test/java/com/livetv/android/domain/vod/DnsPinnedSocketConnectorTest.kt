package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket

class DnsPinnedSocketConnectorTest {

    @Test
    fun `ip literal skips dns and applies tls hostname verification`() {
        val fakeSsl = FakeSslSocket()
        var connectedAddress: InetAddress? = null
        var verifiedHost: String? = null
        val connector = DnsPinnedSocketConnector(
            resolver = { throw AssertionError("DNS resolver must not run for IP literal") },
            rawSocketFactory = { address, _, _ ->
                connectedAddress = address
                Socket()
            },
            tlsWrapper = { _, _, _ -> fakeSsl },
            hostnameVerifier = HostnameVerifier { host, _ ->
                verifiedHost = host
                true
            },
            timeoutMs = 1_000,
        )

        val result = connector.connect("93.184.216.34", 443)

        assertTrue(result is VodPinnedConnectResult.Connected)
        assertEquals("93.184.216.34", connectedAddress?.hostAddress)
        assertEquals("93.184.216.34", verifiedHost)
        assertEquals("HTTPS", fakeSsl.params?.endpointIdentificationAlgorithm)
        assertTrue(fakeSsl.soTimeoutValue in 1..1_000)
        assertEquals(1, fakeSsl.handshakeCount)
        assertFalse(fakeSsl.closed)
    }

    @Test
    fun `hostname verification failure closes tls and raw sockets`() {
        val fakeSsl = FakeSslSocket()
        val raw = Socket()
        val connector = DnsPinnedSocketConnector(
            resolver = { listOf(InetAddress.getByName("93.184.216.34")) },
            rawSocketFactory = { _, _, _ -> raw },
            tlsWrapper = { _, _, _ -> fakeSsl },
            hostnameVerifier = HostnameVerifier { _, _ -> false },
        )

        val result = connector.connect("cdn.example.test", 443)

        assertTrue(result is VodPinnedConnectResult.Rejected)
        assertEquals(
            VodSiteError.TlsOrSafetyReject("hostname verification failed"),
            (result as VodPinnedConnectResult.Rejected).error,
        )
        assertTrue(fakeSsl.closed)
        assertTrue(raw.isClosed)
    }

    @Test
    fun `any unsafe resolved address rejects whole connection before sockets`() {
        var rawCalled = false
        val connector = DnsPinnedSocketConnector(
            addressSafetyCheck = { it.hostAddress != "127.0.0.1" },
            resolver = {
                listOf(
                    InetAddress.getByName("93.184.216.34"),
                    InetAddress.getByName("127.0.0.1"),
                )
            },
            rawSocketFactory = { _, _, _ ->
                rawCalled = true
                Socket()
            },
            tlsWrapper = { _, _, _ -> FakeSslSocket() },
            hostnameVerifier = HostnameVerifier { _, _ -> true },
        )

        val result = connector.connect("cdn.example.test", 443)

        assertTrue(result is VodPinnedConnectResult.Rejected)
        assertTrue((result as VodPinnedConnectResult.Rejected).error is VodSiteError.TlsOrSafetyReject)
        assertFalse(rawCalled)
    }

    @Test
    fun `default policy rejects loopback before dns and looks up nothing`() {
        val connector = DnsPinnedSocketConnector(
            resolver = { throw AssertionError("DNS must not run for rejected host") },
        )
        val result = connector.connect("127.0.0.1", 443)
        assertTrue(result is VodPinnedConnectResult.Rejected)
        assertEquals(
            VodSiteError.TlsOrSafetyReject("host rejected by safety policy"),
            (result as VodPinnedConnectResult.Rejected).error,
        )
        assertFalse(VodUrlSafetyPolicy.isAllowed("https://127.0.0.1/1.m3u8"))
    }

    @Test
    fun `loopback can only be allowed by explicit test injection`() {
        var rawCalled = false
        val connector = DnsPinnedSocketConnector(
            hostSafetyCheck = { true },
            addressSafetyCheck = { true },
            resolver = { throw AssertionError("DNS must not run for IP literal") },
            rawSocketFactory = { _, _, _ ->
                rawCalled = true
                Socket()
            },
            tlsWrapper = { _, _, _ -> FakeSslSocket() },
            hostnameVerifier = HostnameVerifier { _, _ -> true },
        )

        val result = connector.connect("127.0.0.1", 443)
        assertTrue(result is VodPinnedConnectResult.Connected)
        assertTrue(rawCalled)
        assertFalse(VodUrlSafetyPolicy.isAllowed("https://127.0.0.1/1.m3u8"))
    }

    @Test
    fun `ambiguous numeric ipv4 literal rejects without dns`() {
        val connector = DnsPinnedSocketConnector(
            resolver = { throw AssertionError("DNS must not run for numeric literal") },
        )
        val result = connector.connect("999.999.999.999", 443)
        assertTrue(result is VodPinnedConnectResult.Rejected)
        assertEquals(
            VodSiteError.TlsOrSafetyReject("ambiguous IPv4 literal"),
            (result as VodPinnedConnectResult.Rejected).error,
        )
    }

    @Test
    fun `ipv4 preferred preserving relative order and pure ipv6 falls back to v6`() {
        val v6a = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")
        val v4a = InetAddress.getByName("93.184.216.34")
        val v6b = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1947")
        val v4b = InetAddress.getByName("93.184.216.35")

        val attempted = mutableListOf<InetAddress>()
        val connector = DnsPinnedSocketConnector(
            resolver = { listOf(v6a, v4a, v6b, v4b) },
            rawSocketFactory = { addr, _, _ ->
                attempted += addr
                throw java.io.IOException("fail")
            },
        )
        val res = connector.connect("dual.example.test", 443, 10_000)
        assertTrue(res is VodPinnedConnectResult.Rejected)
        assertEquals(listOf(v4a, v4b, v6a, v6b), attempted)

        val v6OnlyAttempted = mutableListOf<InetAddress>()
        val v6Connector = DnsPinnedSocketConnector(
            resolver = { listOf(v6a, v6b) },
            rawSocketFactory = { addr, _, _ ->
                v6OnlyAttempted += addr
                Socket()
            },
            tlsWrapper = { _, _, _ -> FakeSslSocket() },
            hostnameVerifier = HostnameVerifier { _, _ -> true },
        )
        val v6Res = v6Connector.connect("v6only.example.test", 443, 10_000)
        assertTrue(v6Res is VodPinnedConnectResult.Connected)
        assertEquals(listOf(v6a), v6OnlyAttempted)
        assertEquals(0, (v6Res as VodPinnedConnectResult.Connected).connection.dnsV4Count)
        assertEquals(2, v6Res.connection.dnsV6Count)
    }

    @Test
    fun `mixed list with any unsafe address still rejects whole request`() {
        val safeV4 = InetAddress.getByName("93.184.216.34")
        val unsafeLoopback = InetAddress.getByName("127.0.0.1")
        var rawCalled = false
        val connector = DnsPinnedSocketConnector(
            resolver = { listOf(safeV4, unsafeLoopback) },
            rawSocketFactory = { _, _, _ ->
                rawCalled = true
                Socket()
            },
        )
        val res = connector.connect("mixed.example.test", 443, 10_000)
        assertTrue(res is VodPinnedConnectResult.Rejected)
        assertFalse(rawCalled)
        assertEquals(
            VodSiteError.TlsOrSafetyReject("resolved address rejected by safety policy"),
            (res as VodPinnedConnectResult.Rejected).error,
        )
    }

    @Test
    fun `multi address caps per attempt timeout and falls through on first tls failure`() {
        val v4a = InetAddress.getByName("93.184.216.34")
        val v6a = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")
        val recordedTimeouts = mutableListOf<Int>()
        var attempts = 0
        val connector = DnsPinnedSocketConnector(
            resolver = { listOf(v6a, v4a) },
            rawSocketFactory = { _, _, timeout ->
                recordedTimeouts += timeout
                Socket()
            },
            tlsWrapper = { _, _, _ ->
                attempts += 1
                if (attempts == 1) {
                    object : FakeSslSocket() {
                        override fun startHandshake() {
                            throw javax.net.ssl.SSLHandshakeException("timeout")
                        }
                    }
                } else {
                    FakeSslSocket()
                }
            },
            hostnameVerifier = HostnameVerifier { _, _ -> true },
        )

        val res = connector.connect("fallback.example.test", 443, 10_000)
        assertTrue(res is VodPinnedConnectResult.Connected)
        assertEquals(v6a, (res as VodPinnedConnectResult.Connected).connection.connectedAddress)
        assertTrue(recordedTimeouts.first() <= DnsPinnedSocketConnector.MULTI_ADDRESS_PER_ATTEMPT_CAP_MS.toInt())
        assertEquals(2, attempts)
    }

    @Test
    fun `tls handshake failure preserves attempted ipFamily and dns counts`() {
        val v6a = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")
        val connector = DnsPinnedSocketConnector(
            resolver = { listOf(v6a) },
            rawSocketFactory = { _, _, _ -> Socket() },
            tlsWrapper = { _, _, _ ->
                object : FakeSslSocket() {
                    override fun startHandshake() {
                        throw javax.net.ssl.SSLHandshakeException("handshake failed")
                    }
                }
            },
        )

        val res = connector.connect("tlsfail.example.test", 443, 10_000)
        assertTrue(res is VodPinnedConnectResult.Rejected)
        val rejected = res as VodPinnedConnectResult.Rejected
        assertEquals(VodSiteError.TlsOrSafetyReject("tls handshake failed"), rejected.error)
        assertEquals("V6", rejected.attemptedIpFamily)
        assertEquals(0, rejected.dnsV4Count)
        assertEquals(1, rejected.dnsV6Count)
    }

    @Test
    fun `tls handshake socket timeout maps to tls timeout and falls through to next address`() {
        val v4a = InetAddress.getByName("93.184.216.34")
        val v6a = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")
        var attempts = 0
        val connector = DnsPinnedSocketConnector(
            resolver = { listOf(v6a, v4a) },
            rawSocketFactory = { _, _, _ -> Socket() },
            tlsWrapper = { _, _, _ ->
                attempts += 1
                if (attempts == 1) {
                    object : FakeSslSocket() {
                        override fun startHandshake() {
                            throw SocketTimeoutException("handshake timeout")
                        }
                    }
                } else {
                    FakeSslSocket()
                }
            },
            hostnameVerifier = HostnameVerifier { _, _ -> true },
        )

        val res = connector.connect("handshake-timeout.example.test", 443, 10_000)

        assertTrue(res is VodPinnedConnectResult.Connected)
        assertEquals(v6a, (res as VodPinnedConnectResult.Connected).connection.connectedAddress)
        assertEquals(2, attempts)
    }

    @Test
    fun `tls handshake socket timeout on only address maps to tls timeout reason`() {
        val v6a = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")
        val connector = DnsPinnedSocketConnector(
            resolver = { listOf(v6a) },
            rawSocketFactory = { _, _, _ -> Socket() },
            tlsWrapper = { _, _, _ ->
                object : FakeSslSocket() {
                    override fun startHandshake() {
                        throw SocketTimeoutException("handshake timeout")
                    }
                }
            },
        )

        val res = connector.connect("handshake-timeout-only.example.test", 443, 10_000)

        assertTrue(res is VodPinnedConnectResult.Rejected)
        val rejected = res as VodPinnedConnectResult.Rejected
        assertEquals(
            VodSiteError.Timeout(VodRequestStage.CATALOG, VodSiteError.Timeout.REASON_TLS_HANDSHAKE),
            rejected.error,
        )
        assertEquals("V6", rejected.attemptedIpFamily)
    }

    @Test
    fun `retry rotateOffset rotates starting address to avoid sticking to failed address`() {
        val v4a = InetAddress.getByName("93.184.216.34")
        val v6a = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")
        val firstAttemptOrder = mutableListOf<InetAddress>()
        val secondAttemptOrder = mutableListOf<InetAddress>()

        val connector1 = DnsPinnedSocketConnector(
            resolver = { listOf(v6a, v4a) },
            rawSocketFactory = { addr, _, _ ->
                firstAttemptOrder += addr
                throw java.io.IOException("fail")
            },
        )
        connector1.connect("rotate.example.test", 443, 10_000, rotateOffset = 0)

        val connector2 = DnsPinnedSocketConnector(
            resolver = { listOf(v6a, v4a) },
            rawSocketFactory = { addr, _, _ ->
                secondAttemptOrder += addr
                throw java.io.IOException("fail")
            },
        )
        connector2.connect("rotate.example.test", 443, 10_000, rotateOffset = 1)

        assertEquals(listOf(v4a, v6a), firstAttemptOrder)
        assertEquals(listOf(v6a, v4a), secondAttemptOrder)
    }

    @Test
    fun `cooldown buckets order fresh v4 then cooled v4 then fresh v6 then cooled v6`() {
        val v4a = InetAddress.getByName("93.184.216.34")
        val v4b = InetAddress.getByName("93.184.216.35")
        val v6a = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")
        val v6b = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1947")

        var now = 1_000L
        val store = VodEndpointCooldownStore(ttlMs = 90_000L, clockMs = { now })
        store.markBad("bucket.example.test", 443, v4a.hostAddress!!)

        val attempted = mutableListOf<InetAddress>()
        val connector = DnsPinnedSocketConnector(
            resolver = { listOf(v4a, v4b, v6a, v6b) },
            rawSocketFactory = { addr, _, _ ->
                attempted += addr
                throw java.io.IOException("fail")
            },
            cooldownStore = store,
        )
        connector.connect("bucket.example.test", 443, 10_000)
        assertEquals(listOf(v4b, v4a, v6a, v6b), attempted)
    }

    @Test
    fun `cooled v4 is preferred over fresh v6 and success skips v6`() {
        val v4a = InetAddress.getByName("93.184.216.34")
        val v6a = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")
        val store = VodEndpointCooldownStore(clockMs = { 1_000L })
        store.markBad("cooled-v4.example.test", 443, v4a.hostAddress!!)
        val attempted = mutableListOf<InetAddress>()
        val connector = DnsPinnedSocketConnector(
            resolver = { listOf(v6a, v4a) },
            rawSocketFactory = { addr, _, _ ->
                attempted += addr
                Socket()
            },
            tlsWrapper = { _, _, _ -> FakeSslSocket() },
            hostnameVerifier = HostnameVerifier { _, _ -> true },
            cooldownStore = store,
        )

        val result = connector.connect("cooled-v4.example.test", 443, 10_000)

        assertTrue(result is VodPinnedConnectResult.Connected)
        val connection = (result as VodPinnedConnectResult.Connected).connection
        assertEquals(listOf(v4a), attempted)
        assertEquals(v4a, connection.connectedAddress)
        assertEquals("COOLED", connection.ipTier)
    }

    @Test
    fun `cooled v4 failure falls back to fresh v6`() {
        val v4a = InetAddress.getByName("93.184.216.34")
        val v6a = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")
        val store = VodEndpointCooldownStore(clockMs = { 1_000L })
        store.markBad("cooled-v4-fallback.example.test", 443, v4a.hostAddress!!)
        val attempted = mutableListOf<InetAddress>()
        val connector = DnsPinnedSocketConnector(
            resolver = { listOf(v6a, v4a) },
            rawSocketFactory = { addr, _, _ ->
                attempted += addr
                if (addr == v4a) throw java.io.IOException("v4 down")
                Socket()
            },
            tlsWrapper = { _, _, _ -> FakeSslSocket() },
            hostnameVerifier = HostnameVerifier { _, _ -> true },
            cooldownStore = store,
        )

        val result = connector.connect("cooled-v4-fallback.example.test", 443, 10_000)

        assertTrue(result is VodPinnedConnectResult.Connected)
        val connection = (result as VodPinnedConnectResult.Connected).connection
        assertEquals(listOf(v4a, v6a), attempted)
        assertEquals(v6a, connection.connectedAddress)
        assertEquals("FRESH", connection.ipTier)
    }

    @Test
    fun `single pure ipv6 address uses remaining request budget after dns`() {
        val v6a = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")
        val timeouts = mutableListOf<Int>()
        val connector = DnsPinnedSocketConnector(
            resolver = { listOf(v6a) },
            rawSocketFactory = { _, _, timeout ->
                timeouts += timeout
                Socket()
            },
            tlsWrapper = { _, _, _ -> FakeSslSocket() },
            hostnameVerifier = HostnameVerifier { _, _ -> true },
        )

        val result = connector.connect("v6-only-normal.example.test", 443, 3_800)

        assertTrue(result is VodPinnedConnectResult.Connected)
        val timeoutMs = timeouts.single()
        assertTrue("timeout should not exceed original budget, actual=$timeoutMs", timeoutMs <= 3_800)
        assertTrue("single address should keep the remaining budget, actual=$timeoutMs", timeoutMs >= 3_500)
    }

    @Test
    fun `multi address timeout reserves a window for fallback attempt`() {
        val v6a = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")
        val v6b = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1947")
        var nowMs = 0L
        val timeouts = mutableListOf<Int>()
        val connector = DnsPinnedSocketConnector(
            resolver = { listOf(v6a, v6b) },
            rawSocketFactory = { _, _, timeout ->
                timeouts += timeout
                nowMs += timeout.toLong()
                throw SocketTimeoutException("unreachable")
            },
            nanoTimeMs = { nowMs },
        )

        val result = connector.connect("v6-timeout.example.test", 443, 3_800)

        assertTrue(result is VodPinnedConnectResult.Rejected)
        assertEquals(listOf(1_900, 1_900), timeouts)
        assertEquals("V6", (result as VodPinnedConnectResult.Rejected).attemptedIpFamily)
    }

    @Test
    fun `multi address per attempt budget includes tls and leaves fallback window`() {
        val v6a = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")
        val v6b = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1947")
        var nowMs = 0L
        val rawTimeouts = mutableListOf<Int>()
        val tlsTimeouts = mutableListOf<Int>()
        val connector = DnsPinnedSocketConnector(
            resolver = { listOf(v6a, v6b) },
            rawSocketFactory = { address, _, timeout ->
                rawTimeouts += timeout
                if (address == v6a) {
                    nowMs += 1_500L
                    Socket()
                } else {
                    nowMs += timeout.toLong()
                    throw SocketTimeoutException("unreachable")
                }
            },
            tlsWrapper = { _, _, _ ->
                object : FakeSslSocket() {
                    override fun startHandshake() {
                        tlsTimeouts += soTimeoutValue
                        nowMs += soTimeoutValue.toLong()
                        throw SocketTimeoutException("tls timeout")
                    }
                }
            },
            nanoTimeMs = { nowMs },
        )

        val result = connector.connect("v6-tls-timeout.example.test", 443, 3_800)

        assertTrue(result is VodPinnedConnectResult.Rejected)
        assertEquals(listOf(1_900, 1_900), rawTimeouts)
        assertEquals(listOf(400), tlsTimeouts)
    }

    @Test
    fun `single cooled address is still attempted as fallback`() {
        val v4a = InetAddress.getByName("93.184.216.34")
        val store = VodEndpointCooldownStore(ttlMs = 90_000L, clockMs = { 1_000L })
        store.markBad("single.example.test", 443, v4a.hostAddress!!)

        val connector = DnsPinnedSocketConnector(
            resolver = { listOf(v4a) },
            rawSocketFactory = { _, _, _ -> Socket() },
            tlsWrapper = { _, _, _ -> FakeSslSocket() },
            hostnameVerifier = HostnameVerifier { _, _ -> true },
            cooldownStore = store,
        )
        val res = connector.connect("single.example.test", 443, 10_000)
        assertTrue(res is VodPinnedConnectResult.Connected)
        val conn = (res as VodPinnedConnectResult.Connected).connection
        assertEquals(v4a, conn.connectedAddress)
        assertEquals("COOLED", conn.ipTier)
        assertEquals(1, conn.cooledCount)
    }

    @Test
    fun `cancelled connect does not cool address but ordinary timeout still does`() {
        val token = VodPreparationToken()
        val cancelledStore = VodEndpointCooldownStore(clockMs = { 1_000L })
        val cancelledConnector = DnsPinnedSocketConnector(
            hostSafetyCheck = { true },
            addressSafetyCheck = { true },
            resolver = { listOf(InetAddress.getByName("93.184.216.34")) },
            rawSocketFactory = { _, _, _ ->
                token.cancel()
                throw SocketTimeoutException("cancelled")
            },
            cooldownStore = cancelledStore,
        )

        val cancelled = VodControlCancellation.withScope(
            VodControlCancellation.Scope(token = token),
        ) {
            cancelledConnector.connect("cancelled.example.test", 443)
        }

        assertTrue(cancelled is VodPinnedConnectResult.Rejected)
        assertFalse(
            cancelledStore.isCooled("cancelled.example.test", 443, "93.184.216.34"),
        )

        val timeoutStore = VodEndpointCooldownStore(clockMs = { 1_000L })
        val timeoutConnector = DnsPinnedSocketConnector(
            hostSafetyCheck = { true },
            addressSafetyCheck = { true },
            resolver = { listOf(InetAddress.getByName("93.184.216.34")) },
            rawSocketFactory = { _, _, _ -> throw SocketTimeoutException("timeout") },
            cooldownStore = timeoutStore,
        )

        val timedOut = timeoutConnector.connect("timeout.example.test", 443)

        assertTrue(timedOut is VodPinnedConnectResult.Rejected)
        assertTrue(
            timeoutStore.isCooled("timeout.example.test", 443, "93.184.216.34"),
        )
    }

    @Test
    fun `cooldown expires after ttl, clears on markGood, and isolates by host`() {
        var now = 1_000L
        val store = VodEndpointCooldownStore(ttlMs = 90_000L, clockMs = { now })
        store.markBad("a.example.test", 443, "93.184.216.34")

        assertTrue(store.isCooled("a.example.test", 443, "93.184.216.34"))
        assertFalse(store.isCooled("b.example.test", 443, "93.184.216.34"))

        now += 90_000L
        assertFalse(store.isCooled("a.example.test", 443, "93.184.216.34"))

        store.markBad("a.example.test", 443, "93.184.216.34")
        assertTrue(store.isCooled("a.example.test", 443, "93.184.216.34"))
        store.markGood("a.example.test", 443, "93.184.216.34")
        assertFalse(store.isCooled("a.example.test", 443, "93.184.216.34"))
    }

    @Test
    fun `blocking dns cancellation wakes promptly without cooldown or socket attempt`() {
        val resolverStarted = CountDownLatch(1)
        val releaseResolver = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-dns-cancel").apply { isDaemon = true }
        }
        val token = VodPreparationToken()
        val cooldown = VodEndpointCooldownStore()
        var rawCalled = false
        val connector = DnsPinnedSocketConnector(
            resolver = {
                resolverStarted.countDown()
                releaseResolver.await(5, TimeUnit.SECONDS)
                listOf(InetAddress.getByName("93.184.216.34"))
            },
            rawSocketFactory = { _, _, _ ->
                rawCalled = true
                Socket()
            },
            timeoutMs = 5_000,
            cooldownStore = cooldown,
            dnsExecutor = executor,
        )
        val canceller = Thread {
            resolverStarted.await(5, TimeUnit.SECONDS)
            token.cancel()
        }.apply {
            isDaemon = true
            start()
        }

        val startedAtMs = System.nanoTime() / 1_000_000L
        val result = try {
            VodControlCancellation.withScope(
                VodControlCancellation.Scope(token = token),
            ) {
                connector.connect("dns-cancel.example.test", 443)
            }
        } finally {
            releaseResolver.countDown()
            executor.shutdownNow()
            canceller.interrupt()
        }
        val elapsedMs = System.nanoTime() / 1_000_000L - startedAtMs

        assertTrue(result is VodPinnedConnectResult.Rejected)
        assertTrue("cancel should not wait for blocked resolver, elapsed=$elapsedMs", elapsedMs < 1_000L)
        assertFalse(rawCalled)
        assertFalse(cooldown.isCooled("dns-cancel.example.test", 443, "93.184.216.34"))
    }

    @Test
    fun `dns time is charged against the single address socket budget`() {
        val now = AtomicLong(0L)
        var rawTimeoutMs = -1
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-dns-budget").apply { isDaemon = true }
        }
        val connector = DnsPinnedSocketConnector(
            resolver = {
                now.addAndGet(600L)
                listOf(InetAddress.getByName("93.184.216.34"))
            },
            rawSocketFactory = { _, _, timeoutMs ->
                rawTimeoutMs = timeoutMs
                throw java.io.IOException("fail")
            },
            timeoutMs = 1_000,
            nanoTimeMs = { now.get() },
            dnsExecutor = executor,
        )

        try {
            val result = connector.connect("dns-budget.example.test", 443)
            assertTrue(result is VodPinnedConnectResult.Rejected)
            assertEquals(400, rawTimeoutMs)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `saturated dns executor fails fast without invoking resolver`() {
        val releaseWorker = CountDownLatch(1)
        val workerStarted = CountDownLatch(1)
        val executor = ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            SynchronousQueue(),
            { runnable -> Thread(runnable, "test-dns-saturated").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy(),
        )
        executor.execute {
            workerStarted.countDown()
            releaseWorker.await(5, TimeUnit.SECONDS)
        }
        assertTrue(workerStarted.await(2, TimeUnit.SECONDS))
        val resolverCalled = AtomicBoolean(false)
        val connector = DnsPinnedSocketConnector(
            resolver = {
                resolverCalled.set(true)
                listOf(InetAddress.getByName("93.184.216.34"))
            },
            timeoutMs = 1_000,
            dnsExecutor = executor,
        )

        val startedAtMs = System.nanoTime() / 1_000_000L
        val result = try {
            connector.connect("dns-saturated.example.test", 443)
        } finally {
            releaseWorker.countDown()
            executor.shutdownNow()
        }
        val elapsedMs = System.nanoTime() / 1_000_000L - startedAtMs

        assertTrue(result is VodPinnedConnectResult.Rejected)
        assertFalse(resolverCalled.get())
        assertTrue("saturation should fail fast, elapsed=$elapsedMs", elapsedMs < 500L)
    }

    @Test
    fun `normal dns resolution through injected executor preserves order and address counts`() {
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-dns-normal").apply { isDaemon = true }
        }
        val v6 = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")
        val v4 = InetAddress.getByName("93.184.216.34")
        val attempted = mutableListOf<InetAddress>()
        val connector = DnsPinnedSocketConnector(
            resolver = { listOf(v6, v4) },
            rawSocketFactory = { address, _, _ ->
                attempted += address
                throw java.io.IOException("fail")
            },
            timeoutMs = 1_000,
            dnsExecutor = executor,
        )

        try {
            val result = connector.connect("dns-order.example.test", 443)
            assertTrue(result is VodPinnedConnectResult.Rejected)
            assertEquals(listOf(v4, v6), attempted)
            val rejected = result as VodPinnedConnectResult.Rejected
            assertEquals("V6", rejected.attemptedIpFamily)
            assertEquals(1, rejected.dnsV4Count)
            assertEquals(1, rejected.dnsV6Count)
        } finally {
            executor.shutdownNow()
        }
    }
}

private open class FakeSslSocket : SSLSocket() {
    var handshakeCount = 0
    var closed = false
    var params: SSLParameters? = null
    var soTimeoutValue = 0

    override fun startHandshake() {
        handshakeCount += 1
    }

    override fun getSession(): SSLSession = dummySession()

    override fun getSupportedCipherSuites(): Array<String> = emptyArray()
    override fun getEnabledCipherSuites(): Array<String> = emptyArray()
    override fun setEnabledCipherSuites(suites: Array<String>) {}
    override fun getSupportedProtocols(): Array<String> = emptyArray()
    override fun getEnabledProtocols(): Array<String> = emptyArray()
    override fun setEnabledProtocols(protocols: Array<String>) {}
    override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener) {}
    override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener) {}
    override fun setUseClientMode(mode: Boolean) {}
    override fun getUseClientMode(): Boolean = true
    override fun setNeedClientAuth(need: Boolean) {}
    override fun getNeedClientAuth(): Boolean = false
    override fun setWantClientAuth(want: Boolean) {}
    override fun getWantClientAuth(): Boolean = false
    override fun setEnableSessionCreation(flag: Boolean) {}
    override fun getEnableSessionCreation(): Boolean = false
    override fun getSSLParameters(): SSLParameters = params ?: super.getSSLParameters()
    override fun setSSLParameters(params: SSLParameters) {
        this.params = params
    }

    override fun setSoTimeout(timeout: Int) {
        soTimeoutValue = timeout
    }

    override fun close() {
        closed = true
    }
}

private fun dummySession(): SSLSession {
    val loader = FakeSslSocket::class.java.classLoader
    return Proxy.newProxyInstance(loader, arrayOf(SSLSession::class.java)) { _, method, _ ->
        when (method.name) {
            "getPeerHost" -> "cdn.example.test"
            "getPeerPort" -> 443
            "getProtocol" -> "TLSv1.3"
            "getCipherSuite" -> "TLS_AES_128_GCM_SHA256"
            "getCreationTime" -> 0L
            "getLastAccessedTime" -> 0L
            "isValid" -> true
            "getId" -> ByteArray(0)
            "getRequestedServerNames" -> emptyList<Any>()
            else -> when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                else -> null
            }
        }
    } as SSLSession
}
