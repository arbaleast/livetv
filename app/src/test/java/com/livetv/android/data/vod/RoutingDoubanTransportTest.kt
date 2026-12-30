package com.livetv.android.data.vod

import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 三态豆瓣传输路由：DIRECT / PROXY 动态切换、Off 零网络与能力透出。 */
class RoutingDoubanTransportTest {

    private class RecordingTransport(
        override val supportsImdbQuerySearch: Boolean,
        override val prefersDetailWithoutHtmlImdb: Boolean = false,
        var result: DoubanTransportResult = DoubanTransportResult.NotFound,
    ) : DoubanTransport {
        val searchCalls = AtomicInteger(0)
        val subjectCalls = AtomicInteger(0)
        val requireImdbFlags = ArrayList<Boolean>()

        override fun search(
            query: String,
            mediaType: DoubanMediaType,
            year: Int?,
            limit: Int,
        ): DoubanTransportResult {
            searchCalls.incrementAndGet()
            return result
        }

        override fun subject(
            doubanId: String,
            mediaType: DoubanMediaType,
        ): DoubanTransportResult = subject(doubanId, mediaType, requireImdbId = false)

        override fun subject(
            doubanId: String,
            mediaType: DoubanMediaType,
            requireImdbId: Boolean,
        ): DoubanTransportResult {
            subjectCalls.incrementAndGet()
            requireImdbFlags += requireImdbId
            return result
        }
    }

    private class MemoryKv : VodKeyValueBackend {
        val map = HashMap<String, String?>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    @Test
    fun `direct mode routes to direct transport and exposes current imdb search capability`() {
        val direct = RecordingTransport(
            supportsImdbQuerySearch = false,
            prefersDetailWithoutHtmlImdb = true,
        )
        val proxy = RecordingTransport(supportsImdbQuerySearch = false)
        val routing = RoutingDoubanTransport(
            modeProvider = { DoubanTransportMode.DIRECT },
            directTransport = direct,
            proxyTransport = proxy,
        )
        assertFalse(routing.supportsImdbQuerySearch)
        assertTrue(routing.prefersDetailWithoutHtmlImdb)
        routing.search("tt0111161", DoubanMediaType.MOVIE, null, 8)
        routing.subject("1292052", DoubanMediaType.MOVIE)
        routing.subject("1292052", DoubanMediaType.MOVIE, requireImdbId = true)

        assertEquals(1, direct.searchCalls.get())
        assertEquals(2, direct.subjectCalls.get())
        assertEquals(listOf(false, true), direct.requireImdbFlags)
        assertEquals(0, proxy.searchCalls.get())
        assertEquals(0, proxy.subjectCalls.get())
    }

    @Test
    fun `proxy mode routes to proxy transport and hides imdb search capability`() {
        val direct = RecordingTransport(
            supportsImdbQuerySearch = false,
            prefersDetailWithoutHtmlImdb = true,
        )
        val proxy = RecordingTransport(supportsImdbQuerySearch = false)
        val routing = RoutingDoubanTransport(
            modeProvider = { DoubanTransportMode.PROXY },
            directTransport = direct,
            proxyTransport = proxy,
        )
        assertFalse(routing.supportsImdbQuerySearch)
        assertFalse(routing.prefersDetailWithoutHtmlImdb)
        routing.search("肖申克", DoubanMediaType.MOVIE, 1994, 8)
        routing.subject("1292052", DoubanMediaType.MOVIE)
        routing.subject("1292052", DoubanMediaType.MOVIE, requireImdbId = true)

        assertEquals(0, direct.searchCalls.get())
        assertEquals(0, direct.subjectCalls.get())
        assertEquals(1, proxy.searchCalls.get())
        assertEquals(2, proxy.subjectCalls.get())
        assertEquals(listOf(false, true), proxy.requireImdbFlags)
    }

    @Test
    fun `mode changes take effect immediately without recreating routing transport`() {
        var mode = DoubanTransportMode.OFF
        val direct = RecordingTransport(
            supportsImdbQuerySearch = false,
            prefersDetailWithoutHtmlImdb = true,
        )
        val proxy = RecordingTransport(supportsImdbQuerySearch = false)
        val routing = RoutingDoubanTransport(
            modeProvider = { mode },
            directTransport = direct,
            proxyTransport = proxy,
        )
        assertFalse(routing.supportsImdbQuerySearch)
        assertFalse(routing.prefersDetailWithoutHtmlImdb)
        assertTrue(routing.search("q", DoubanMediaType.MOVIE) == DoubanTransportResult.InvalidRequest)
        assertTrue(
            routing.subject("1292052", DoubanMediaType.MOVIE) ==
                DoubanTransportResult.InvalidRequest,
        )
        assertEquals(0, direct.searchCalls.get() + proxy.searchCalls.get())
        assertEquals(0, direct.subjectCalls.get() + proxy.subjectCalls.get())

        mode = DoubanTransportMode.DIRECT
        assertFalse(routing.supportsImdbQuerySearch)
        assertTrue(routing.prefersDetailWithoutHtmlImdb)
        routing.search("q", DoubanMediaType.MOVIE)
        assertEquals(1, direct.searchCalls.get())
        assertEquals(0, proxy.searchCalls.get())

        mode = DoubanTransportMode.PROXY
        assertFalse(routing.supportsImdbQuerySearch)
        assertFalse(routing.prefersDetailWithoutHtmlImdb)
        routing.subject("1292052", DoubanMediaType.MOVIE)
        assertEquals(0, direct.subjectCalls.get())
        assertEquals(1, proxy.subjectCalls.get())
    }

    @Test
    fun `off mode makes client return disabled with zero transport calls`() {
        val store = VodMetadataConfigStore(MemoryKv()).apply {
            setDoubanTransportMode(DoubanTransportMode.OFF)
        }
        val direct = RecordingTransport(supportsImdbQuerySearch = false)
        val proxy = RecordingTransport(supportsImdbQuerySearch = false)
        val routing = RoutingDoubanTransport(
            modeProvider = { store.getDoubanTransportMode() },
            directTransport = direct,
            proxyTransport = proxy,
        )
        val client = DoubanMetadataClient(
            configStore = store,
            transport = routing,
            circuitBreaker = DoubanCircuitBreaker(nowMs = { 0L }, jitterFactor = { 1.0 }),
        )
        val anchor = DoubanMatchAnchor(
            workKey = "movie:100",
            mediaType = "movie",
            tmdbId = "100",
            titleZh = "肖申克的救赎",
            originalTitle = "The Shawshank Redemption",
            year = 1994,
            imdbId = "tt0111161",
            tmdbFingerprint = "fp",
            matcherVersion = 1,
        )
        assertTrue(client.fetchByDoubanId("1292052") == DoubanGatewayResult.Disabled)
        assertTrue(client.matchAndFetch(anchor) == DoubanGatewayResult.Disabled)
        assertEquals(0, direct.searchCalls.get() + direct.subjectCalls.get())
        assertEquals(0, proxy.searchCalls.get() + proxy.subjectCalls.get())
    }

    @Test
    fun `direct mode enables client without proxy address while proxy mode requires valid address`() {
        val store = VodMetadataConfigStore(MemoryKv()).apply {
            setDoubanTransportMode(DoubanTransportMode.DIRECT)
        }
        val direct = RecordingTransport(supportsImdbQuerySearch = false)
        val proxy = RecordingTransport(supportsImdbQuerySearch = false)
        val routing = RoutingDoubanTransport(
            modeProvider = { store.getDoubanTransportMode() },
            directTransport = direct,
            proxyTransport = proxy,
        )
        val client = DoubanMetadataClient(
            configStore = store,
            transport = routing,
            circuitBreaker = DoubanCircuitBreaker(nowMs = { 0L }, jitterFactor = { 1.0 }),
        )
        assertTrue(client.fetchByDoubanId("1292052") == DoubanGatewayResult.SubjectRemoved)
        assertEquals(1, direct.subjectCalls.get())
        assertEquals(0, proxy.subjectCalls.get())

        store.setDoubanTransportMode(DoubanTransportMode.PROXY)
        assertTrue(
            "PROXY 但代理地址为空必须 Disabled",
            client.fetchByDoubanId("1292052") == DoubanGatewayResult.Disabled,
        )
        assertEquals(1, direct.subjectCalls.get())
        assertEquals(0, proxy.subjectCalls.get())

        store.setDoubanProxyBaseUrl("https://proxy.example.test")
        assertTrue(client.fetchByDoubanId("1292052") == DoubanGatewayResult.SubjectRemoved)
        assertEquals(1, proxy.subjectCalls.get())
    }
}
