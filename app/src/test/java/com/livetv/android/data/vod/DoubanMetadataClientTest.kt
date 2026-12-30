package com.livetv.android.data.vod

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 3 豆瓣元数据客户端：热/冷路径、失败透传、并发闸门、单飞与配置重置。 */
class DoubanMetadataClientTest {

    private class InMemoryKv : VodKeyValueBackend {
        val map = HashMap<String, String?>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    private class FakeTransport : DoubanTransport {
        val searchCalls = AtomicInteger(0)
        val subjectCalls = AtomicInteger(0)

        @Volatile
        var onSearch: (
            query: String,
            mediaType: DoubanMediaType,
            year: Int?,
        ) -> DoubanTransportResult = { _, _, _ -> DoubanTransportResult.NotFound }

        @Volatile
        var onSubject: (
            doubanId: String,
            mediaType: DoubanMediaType,
        ) -> DoubanTransportResult = { _, _ -> DoubanTransportResult.NotFound }

        override fun search(
            query: String,
            mediaType: DoubanMediaType,
            year: Int?,
            limit: Int,
        ): DoubanTransportResult {
            searchCalls.incrementAndGet()
            return onSearch(query, mediaType, year)
        }

        override fun subject(
            doubanId: String,
            mediaType: DoubanMediaType,
        ): DoubanTransportResult {
            subjectCalls.incrementAndGet()
            return onSubject(doubanId, mediaType)
        }
    }

    private fun configuredStore(): VodMetadataConfigStore =
        VodMetadataConfigStore(InMemoryKv()).apply {
            setDoubanProxyBaseUrl("https://proxy.example.test")
        }

    private fun subject(
        doubanId: String = "1292052",
        title: String = "豆瓣片名",
        rating: Double? = 9.1,
        ratingCount: Int? = 12345,
        imdbId: String? = null,
    ) = DoubanRawSubject(
        doubanId = doubanId,
        mediaType = DoubanMediaType.MOVIE,
        title = title,
        originalTitle = "Douban Original",
        year = 1994,
        countries = listOf("美国"),
        directors = listOf("导演甲"),
        actors = listOf("演员乙"),
        summary = "豆瓣简介",
        imdbId = imdbId,
        rating = rating,
        ratingCount = ratingCount,
    )

    private fun anchor(
        imdbId: String? = "tt0111161",
        mediaType: String = "movie",
    ) = DoubanMatchAnchor(
        workKey = "movie:100",
        mediaType = mediaType,
        tmdbId = "100",
        titleZh = "肖申克的救赎",
        originalTitle = "The Shawshank Redemption",
        year = 1994,
        imdbId = imdbId,
        releaseDate = "1994-09-10",
        tmdbFingerprint = "fp",
        matcherVersion = 1,
        zhTitles = listOf("肖申克的救赎"),
        casts = emptyList(),
    )

    private fun candidate(id: String) = DoubanSearchCandidate(
        doubanId = id,
        mediaType = DoubanMediaType.MOVIE,
        title = "别的片名",
        originalTitle = "Other",
        year = 1994,
    )

    @Test
    fun `hot path p0 returns source without image urls and 404 maps to subject removed`() {
        val transport = FakeTransport()
        val breaker = DoubanCircuitBreaker(nowMs = { 0L }, jitterFactor = { 1.0 })
        val client = DoubanMetadataClient(configuredStore(), transport, breaker)
        transport.onSubject = { id, _ -> DoubanTransportResult.SubjectSuccess(subject(id)) }

        val result = client.fetchByDoubanId("1292052")
        assertTrue(result is DoubanGatewayResult.Success)
        val success = result as DoubanGatewayResult.Success
        assertEquals("P0", success.matchLevel)
        assertEquals("1292052", success.doubanId)
        assertEquals("豆瓣片名", success.source.titleZh)
        assertEquals("豆瓣简介", success.source.synopsis)
        assertEquals(9.1, success.source.rating ?: 0.0, 0.0)
        assertEquals(12345, success.source.ratingCount)
        assertEquals("1292052", success.source.doubanId)
        assertEquals("导演甲", success.source.castAndCrew.first())
        assertNull(success.source.posterUrl)
        assertNull(success.source.backdropUrl)
        assertNull(success.source.titleLogoUrl)
        assertEquals(DoubanCircuitState.CLOSED, breaker.currentState())

        transport.onSubject = { _, _ -> DoubanTransportResult.NotFound }
        val removed = client.fetchByDoubanId("1292052")
        assertTrue(removed == DoubanGatewayResult.SubjectRemoved)
        assertEquals("404 不触发熔断", DoubanCircuitState.CLOSED, breaker.currentState())
    }

    @Test
    fun `cold path p1 detail failures are passed through and never become not found`() {
        val failures = listOf(
            DoubanTransportResult.RateLimited(retryAfterSec = 30L),
            DoubanTransportResult.Blocked(),
            DoubanTransportResult.TransientError(DoubanProxyErrorCode.UPSTREAM_TIMEOUT),
        )
        failures.forEach { failure ->
            val transport = FakeTransport()
            transport.onSearch = { _, _, _ ->
                DoubanTransportResult.SearchSuccess(listOf(candidate("1001"), candidate("1002")))
            }
            transport.onSubject = { _, _ -> failure }
            val breaker = DoubanCircuitBreaker(nowMs = { 0L }, jitterFactor = { 1.0 })
            val client = DoubanMetadataClient(configuredStore(), transport, breaker)

            val result = client.matchAndFetch(anchor())
            assertFalse(result == DoubanGatewayResult.NotFound)
            assertFalse(result == DoubanGatewayResult.Ambiguous)
            when (failure) {
                is DoubanTransportResult.RateLimited ->
                    assertTrue(result == DoubanGatewayResult.RateLimited)
                is DoubanTransportResult.Blocked ->
                    assertTrue(result == DoubanGatewayResult.Blocked)
                else -> assertTrue(result == DoubanGatewayResult.TransientFailure)
            }
            assertEquals("P1 补查最多 Top 2，遇到失败立即停止", 1, transport.subjectCalls.get())
        }
    }

    @Test
    fun `concurrency gate limits five distinct requests to two in flight`() {
        val transport = FakeTransport()
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val started = CountDownLatch(2)
        val release = CountDownLatch(1)
        transport.onSubject = { id, _ ->
            val now = active.incrementAndGet()
            maxActive.updateAndGet { maxOf(it, now) }
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            active.decrementAndGet()
            DoubanTransportResult.SubjectSuccess(subject(id))
        }
        val client = DoubanMetadataClient(
            configuredStore(),
            transport,
            DoubanCircuitBreaker(nowMs = { 0L }, jitterFactor = { 1.0 }),
        )
        val pool = Executors.newFixedThreadPool(5)
        try {
            val futures = (1..5).map { index ->
                pool.submit { client.fetchByDoubanId("129205$index") }
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            release.countDown()
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals("并发闸门必须限制在 2", 2, maxActive.get())
            assertEquals(5, transport.subjectCalls.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `same key concurrent requests merge into one transport call`() {
        val transport = FakeTransport()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        transport.onSubject = { id, _ ->
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            DoubanTransportResult.SubjectSuccess(subject(id))
        }
        val client = DoubanMetadataClient(
            configuredStore(),
            transport,
            DoubanCircuitBreaker(nowMs = { 0L }, jitterFactor = { 1.0 }),
        )
        val thread1 = Thread { client.fetchByDoubanId("1292052") }
        thread1.start()
        assertTrue(started.await(5, TimeUnit.SECONDS))

        val thread2 = Thread { client.fetchByDoubanId("1292052") }
        thread2.start()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (thread2.state != Thread.State.WAITING &&
            thread2.state != Thread.State.TERMINATED &&
            System.nanoTime() < deadline
        ) {
            Thread.yield()
        }
        release.countDown()
        thread1.join(5_000)
        thread2.join(5_000)
        assertEquals("同键并发必须合并为一次传输", 1, transport.subjectCalls.get())
    }

    @Test
    fun `unconfigured proxy returns disabled and config change resets breaker`() {
        val kv = InMemoryKv()
        val store = VodMetadataConfigStore(kv)
        val transport = FakeTransport()
        transport.onSubject = { _, _ -> DoubanTransportResult.Blocked() }
        val breaker = DoubanCircuitBreaker(nowMs = { 0L }, jitterFactor = { 1.0 })
        val client = DoubanMetadataClient(store, transport, breaker)

        assertTrue(client.fetchByDoubanId("1292052") == DoubanGatewayResult.Disabled)
        assertEquals("未配置代理不得发网", 0, transport.subjectCalls.get())

        assertTrue(store.setDoubanProxyBaseUrl("https://proxy.example.test"))
        assertTrue(client.fetchByDoubanId("1292052") == DoubanGatewayResult.Blocked)
        assertEquals(DoubanCircuitState.OPEN_BLOCKED, breaker.currentState())

        assertTrue(store.setDoubanProxyToken("new-token"))
        assertEquals("配置变更必须重置熔断", DoubanCircuitState.CLOSED, breaker.currentState())
        assertTrue(store.setDoubanProxyEnabled(false))
        assertEquals(DoubanCircuitState.CLOSED, breaker.currentState())
    }

    @Test
    fun `fetch by douban id passes requested media type to proxy transport`() {
        val requests = mutableListOf<DoubanHttpRequest>()
        val executor = DoubanHttpExecutor { request ->
            requests += request
            DoubanHttpResponse(
                status = 200,
                body = """
                    {
                      "schema_version":1,
                      "douban_id":"1292052",
                      "media_type":"tv",
                      "title":"豆瓣片名"
                    }
                """.trimIndent(),
            )
        }
        val transport = ProxyDoubanTransport(
            baseUrl = "https://proxy.example.test",
            executor = executor,
        )
        val client = DoubanMetadataClient(
            configuredStore(),
            transport,
            DoubanCircuitBreaker(nowMs = { 0L }, jitterFactor = { 1.0 }),
        )

        assertTrue(client.fetchByDoubanId("1292052", DoubanMediaType.TV) is DoubanGatewayResult.Success)
        assertEquals(
            "https://proxy.example.test/v1/subject/1292052?type=tv",
            requests.single().url,
        )
        assertTrue(client.fetchByDoubanId("1292052", DoubanMediaType.MOVIE) is DoubanGatewayResult.Success)
        assertEquals(
            "https://proxy.example.test/v1/subject/1292052?type=movie",
            requests.last().url,
        )
    }
}
