package com.livetv.android.data.vod

import java.util.Collections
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
        val searchQueries: MutableList<String> = Collections.synchronizedList(ArrayList())
        val subjectRequireImdbFlags: MutableList<Boolean> =
            Collections.synchronizedList(ArrayList())

        @Volatile
        var supportsImdbSearch: Boolean = false

        override val supportsImdbQuerySearch: Boolean
            get() = supportsImdbSearch

        @Volatile
        var prefersDetailWithoutHtml: Boolean = false

        override val prefersDetailWithoutHtmlImdb: Boolean
            get() = prefersDetailWithoutHtml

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
            searchQueries += query
            return onSearch(query, mediaType, year)
        }

        override fun subject(
            doubanId: String,
            mediaType: DoubanMediaType,
        ): DoubanTransportResult {
            return recordSubject(doubanId, mediaType, requireImdbId = false)
        }

        override fun subject(
            doubanId: String,
            mediaType: DoubanMediaType,
            requireImdbId: Boolean,
        ): DoubanTransportResult {
            return recordSubject(doubanId, mediaType, requireImdbId)
        }

        private fun recordSubject(
            doubanId: String,
            mediaType: DoubanMediaType,
            requireImdbId: Boolean,
        ): DoubanTransportResult {
            subjectCalls.incrementAndGet()
            subjectRequireImdbFlags += requireImdbId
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

    private fun candidate(
        id: String,
        title: String = "别的片名",
        year: Int? = 1994,
        imdbId: String? = null,
    ) = DoubanSearchCandidate(
        doubanId = id,
        mediaType = DoubanMediaType.MOVIE,
        title = title,
        originalTitle = "Other",
        year = year,
        imdbId = imdbId,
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

    @Test
    fun `imdb direct search is tried first and p1 detail check requires imdb id`() {
        val transport = FakeTransport().apply { supportsImdbSearch = true }
        transport.onSearch = { query, _, _ ->
            if (query == "tt0111161") {
                DoubanTransportResult.SearchSuccess(
                    listOf(candidate("1000001", title = "无关片名", year = 1990)),
                )
            } else {
                DoubanTransportResult.SearchSuccess(emptyList())
            }
        }
        transport.onSubject = { id, _ ->
            DoubanTransportResult.SubjectSuccess(subject(id, imdbId = "tt0111161"))
        }
        val client = DoubanMetadataClient(
            configuredStore(),
            transport,
            DoubanCircuitBreaker(nowMs = { 0L }, jitterFactor = { 1.0 }),
        )

        val result = client.matchAndFetch(anchor(imdbId = "tt0111161"))
        assertTrue(result is DoubanGatewayResult.Success)
        val success = result as DoubanGatewayResult.Success
        assertEquals("P1", success.matchLevel)
        assertEquals("IMDb 命中后不得再发标题搜索", listOf("tt0111161"), transport.searchQueries.toList())
        assertEquals(1, transport.subjectCalls.get())
        assertEquals(
            "P1 补查必须透传 requireImdbId = true",
            listOf(true),
            transport.subjectRequireImdbFlags.toList(),
        )
    }

    @Test
    fun `imdb search empty result falls back to title search and completes p2`() {
        val transport = FakeTransport().apply { supportsImdbSearch = true }
        transport.onSearch = { query, _, _ ->
            if (query == "tt0111161") {
                DoubanTransportResult.SearchSuccess(emptyList())
            } else {
                DoubanTransportResult.SearchSuccess(
                    listOf(
                        candidate(
                            id = "2000002",
                            title = "肖申克的救赎",
                            year = 1994,
                            imdbId = "tt9999999",
                        ),
                    ),
                )
            }
        }
        transport.onSubject = { id, _ ->
            DoubanTransportResult.SubjectSuccess(subject(id, imdbId = null))
        }
        val client = DoubanMetadataClient(
            configuredStore(),
            transport,
            DoubanCircuitBreaker(nowMs = { 0L }, jitterFactor = { 1.0 }),
        )

        val result = client.matchAndFetch(anchor(imdbId = "tt0111161"))
        assertTrue(result is DoubanGatewayResult.Success)
        val success = result as DoubanGatewayResult.Success
        assertEquals("P2", success.matchLevel)
        assertEquals("2000002", success.doubanId)
        assertEquals(
            listOf("tt0111161", "肖申克的救赎"),
            transport.searchQueries.toList(),
        )
        assertEquals(
            "P2 最终详情仍走默认路径（requireImdbId = false）",
            listOf(false),
            transport.subjectRequireImdbFlags.toList(),
        )
    }

    @Test
    fun `imdb search failure aborts without second title search and never not found`() {
        val cases: List<Pair<DoubanTransportResult, DoubanGatewayResult>> = listOf(
            DoubanTransportResult.RateLimited(retryAfterSec = 30L) to DoubanGatewayResult.RateLimited,
            DoubanTransportResult.Blocked() to DoubanGatewayResult.Blocked,
            DoubanTransportResult.TransientError(DoubanProxyErrorCode.UPSTREAM_TIMEOUT) to
                DoubanGatewayResult.TransientFailure,
            DoubanTransportResult.ParseError to DoubanGatewayResult.TransientFailure,
            DoubanTransportResult.AuthError() to DoubanGatewayResult.Disabled,
        )
        cases.forEach { (failure, expected) ->
            val transport = FakeTransport().apply { supportsImdbSearch = true }
            transport.onSearch = { _, _, _ -> failure }
            transport.onSubject = { _, _ ->
                throw AssertionError("风控/失败后绝不允许继续访问详情")
            }
            val client = DoubanMetadataClient(
                configuredStore(),
                transport,
                DoubanCircuitBreaker(nowMs = { 0L }, jitterFactor = { 1.0 }),
            )

            val result = client.matchAndFetch(anchor(imdbId = "tt0111161"))
            assertTrue("失败场景 $failure 期望 $expected，实际 $result", result == expected)
            assertFalse(result == DoubanGatewayResult.NotFound)
            assertEquals("不得发起第二次标题搜索", 1, transport.searchCalls.get())
            assertEquals(listOf("tt0111161"), transport.searchQueries.toList())
            assertEquals(0, transport.subjectCalls.get())
        }
    }

    @Test
    fun `proxy mode never uses imdb query search and keeps phase3 flow`() {
        val transport = FakeTransport()
        assertFalse(transport.supportsImdbQuerySearch)
        transport.onSearch = { _, _, _ ->
            DoubanTransportResult.SearchSuccess(
                listOf(
                    candidate(
                        id = "3000003",
                        title = "肖申克的救赎",
                        year = 1994,
                        imdbId = "tt0111161",
                    ),
                ),
            )
        }
        transport.onSubject = { id, _ ->
            DoubanTransportResult.SubjectSuccess(subject(id))
        }
        val client = DoubanMetadataClient(
            configuredStore(),
            transport,
            DoubanCircuitBreaker(nowMs = { 0L }, jitterFactor = { 1.0 }),
        )

        val result = client.matchAndFetch(anchor(imdbId = "tt0111161"))
        assertTrue(result is DoubanGatewayResult.Success)
        assertEquals("P1", (result as DoubanGatewayResult.Success).matchLevel)
        assertEquals(
            "代理模式仍只发中文标题搜索",
            listOf("肖申克的救赎"),
            transport.searchQueries.toList(),
        )
        assertEquals(
            "代理模式不请求 IMDb 校验详情路径",
            listOf(false),
            transport.subjectRequireImdbFlags.toList(),
        )
    }

    @Test
    fun `legacy proxy settings migrate to transport mode and explicit mode wins`() {
        val legacyKv = InMemoryKv().apply {
            map["douban_proxy_base_url"] = "https://proxy.example.test"
        }
        val legacy = VodMetadataConfigStore(legacyKv)
        assertEquals(DoubanTransportMode.PROXY, legacy.getDoubanTransportMode())

        legacyKv.putString("douban_transport_mode", "off")
        assertEquals(DoubanTransportMode.OFF, legacy.getDoubanTransportMode())
        legacyKv.putString("douban_transport_mode", "direct")
        assertEquals(DoubanTransportMode.DIRECT, legacy.getDoubanTransportMode())
        legacyKv.putString("douban_transport_mode", "garbage")
        assertEquals(DoubanTransportMode.OFF, legacy.getDoubanTransportMode())

        val disabledKv = InMemoryKv().apply {
            map["douban_proxy_base_url"] = "https://proxy.example.test"
            map["douban_proxy_enabled"] = "false"
        }
        assertEquals(
            DoubanTransportMode.OFF,
            VodMetadataConfigStore(disabledKv).getDoubanTransportMode(),
        )

        val invalidUrlKv = InMemoryKv().apply {
            map["douban_proxy_base_url"] = "ftp://bad.example.test"
            map["douban_proxy_enabled"] = "true"
        }
        assertEquals(
            DoubanTransportMode.OFF,
            VodMetadataConfigStore(invalidUrlKv).getDoubanTransportMode(),
        )
    }

    @Test
    fun `mode and cookie changes notify listeners sync proxy switch and reset breaker`() {
        val kv = InMemoryKv()
        val store = VodMetadataConfigStore(kv)
        val changes = AtomicInteger(0)
        store.addDoubanConfigChangedListener { changes.incrementAndGet() }
        val breaker = DoubanCircuitBreaker(nowMs = { 0L }, jitterFactor = { 1.0 })
        val client = DoubanMetadataClient(store, FakeTransport(), breaker)
        assertEquals(DoubanTransportMode.OFF, store.getDoubanTransportMode())

        store.setDoubanTransportMode(DoubanTransportMode.DIRECT)
        assertEquals(1, changes.get())
        assertFalse(store.getDoubanProxyEnabled())
        assertEquals("false", kv.map["douban_proxy_enabled"])
        breaker.record(DoubanTransportResult.RateLimited(), DoubanCircuitPermit.Normal)
        assertEquals(DoubanCircuitState.OPEN_RATE_LIMITED, breaker.currentState())

        store.setDoubanTransportMode(DoubanTransportMode.DIRECT)
        assertEquals("模式未变不得重复通知", 1, changes.get())

        store.setDoubanTransportMode(DoubanTransportMode.PROXY)
        assertEquals(2, changes.get())
        assertTrue(store.getDoubanProxyEnabled())
        assertEquals("true", kv.map["douban_proxy_enabled"])
        assertEquals("模式变化必须重置熔断器", DoubanCircuitState.CLOSED, breaker.currentState())

        breaker.record(DoubanTransportResult.Blocked(), DoubanCircuitPermit.Normal)
        assertEquals(DoubanCircuitState.OPEN_BLOCKED, breaker.currentState())
        store.setDoubanDirectCookie(" dbcl2=abc;\r\nbid=def \n")
        assertEquals(3, changes.get())
        assertEquals("dbcl2=abc;bid=def", store.getDoubanDirectCookie())
        assertEquals("Cookie 变化必须重置熔断器", DoubanCircuitState.CLOSED, breaker.currentState())

        store.setDoubanDirectCookie("dbcl2=abc;bid=def")
        assertEquals("Cookie 未变不得重复通知", 3, changes.get())
        store.setDoubanDirectCookie(null)
        assertEquals(4, changes.get())
        assertEquals("", store.getDoubanDirectCookie())
        assertNull(kv.map["douban_direct_cookie"])

        store.setDoubanTransportMode(DoubanTransportMode.OFF)
        assertEquals(5, changes.get())
        assertFalse(store.getDoubanProxyEnabled())
        assertEquals(DoubanTransportMode.OFF, store.getDoubanTransportMode())
        assertTrue(client.fetchByDoubanId("1292052") == DoubanGatewayResult.Disabled)
    }

    @Test
    fun `direct prefers local p2 matching then rexxar detail without html imdb lookup`() {
        val transport = FakeTransport().apply {
            supportsImdbSearch = true
            prefersDetailWithoutHtml = true
            onSearch = { query, _, _ ->
                if (query == "tt0111161") {
                    DoubanTransportResult.SearchSuccess(emptyList())
                } else {
                    DoubanTransportResult.SearchSuccess(
                        listOf(
                            candidate(
                                id = "2000002",
                                title = "肖申克的救赎",
                                year = 1994,
                                imdbId = null,
                            ),
                        ),
                    )
                }
            }
            onSubject = { id, _ ->
                DoubanTransportResult.SubjectSuccess(subject(id, imdbId = null))
            }
        }
        val store = configuredStore().apply {
            setDoubanTransportMode(DoubanTransportMode.DIRECT)
        }
        val client = DoubanMetadataClient(
            store,
            transport,
            DoubanCircuitBreaker(nowMs = { 0L }, jitterFactor = { 1.0 }),
        )

        val result = client.matchAndFetch(anchor(imdbId = "tt0111161"))
        assertTrue(result is DoubanGatewayResult.Success)
        val success = result as DoubanGatewayResult.Success
        assertEquals("P2", success.matchLevel)
        assertEquals("2000002", success.doubanId)
        assertEquals(
            listOf("tt0111161", "肖申克的救赎"),
            transport.searchQueries.toList(),
        )
        assertEquals(1, transport.subjectCalls.get())
        assertEquals(
            "直连模式详情必须走 Rexxar（requireImdbId=false），不得请求桌面 HTML",
            listOf(false),
            transport.subjectRequireImdbFlags.toList(),
        )
    }

    @Test
    fun `direct candidate with matching imdb matches p1 locally and fetches rexxar detail`() {
        val transport = FakeTransport().apply {
            supportsImdbSearch = true
            prefersDetailWithoutHtml = true
            onSearch = { query, _, _ ->
                if (query == "tt0111161") {
                    DoubanTransportResult.SearchSuccess(
                        listOf(
                            candidate(
                                id = "2000003",
                                title = "别的片名",
                                year = 1990,
                                imdbId = "tt0111161",
                            ),
                        ),
                    )
                } else {
                    DoubanTransportResult.SearchSuccess(emptyList())
                }
            }
            onSubject = { id, _ ->
                DoubanTransportResult.SubjectSuccess(subject(id, imdbId = "tt0111161"))
            }
        }
        val store = configuredStore().apply {
            setDoubanTransportMode(DoubanTransportMode.DIRECT)
        }
        val client = DoubanMetadataClient(
            store,
            transport,
            DoubanCircuitBreaker(nowMs = { 0L }, jitterFactor = { 1.0 }),
        )

        val result = client.matchAndFetch(anchor(imdbId = "tt0111161"))
        assertTrue(result is DoubanGatewayResult.Success)
        assertEquals("P1", (result as DoubanGatewayResult.Success).matchLevel)
        assertEquals(listOf("tt0111161"), transport.searchQueries.toList())
        assertEquals(listOf(false), transport.subjectRequireImdbFlags.toList())
    }

    @Test
    fun `half open cold path claims probe succeeds and closes breaker`() {
        var now = 0L
        val breaker = DoubanCircuitBreaker(nowMs = { now }, jitterFactor = { 1.0 })
        breaker.record(
            DoubanTransportResult.RateLimited(),
            breaker.tryAcquire(allowProbe = true),
        )
        now = 120_000L
        val transport = FakeTransport().apply {
            prefersDetailWithoutHtml = true
            onSearch = { _, _, _ ->
                DoubanTransportResult.SearchSuccess(
                    listOf(
                        candidate(
                            id = "3000003",
                            title = "肖申克的救赎",
                            year = 1994,
                            imdbId = null,
                        ),
                    ),
                )
            }
            onSubject = { id, _ ->
                DoubanTransportResult.SubjectSuccess(subject(id, imdbId = null))
            }
        }
        val store = configuredStore().apply {
            setDoubanTransportMode(DoubanTransportMode.DIRECT)
        }
        val client = DoubanMetadataClient(store, transport, breaker)

        val result = client.matchAndFetch(anchor(imdbId = "tt0111161"))
        assertTrue(result is DoubanGatewayResult.Success)
        assertEquals("P2", (result as DoubanGatewayResult.Success).matchLevel)
        assertEquals(DoubanCircuitState.CLOSED, breaker.currentState())
        assertEquals(1, transport.searchCalls.get())
        assertEquals(1, transport.subjectCalls.get())
        assertEquals(listOf(false), transport.subjectRequireImdbFlags.toList())
    }

    @Test
    fun `rejected concurrent probe logs circuit_open instead of transient`() {
        var now = 0L
        val logs = Collections.synchronizedList(ArrayList<String>())
        val breaker = DoubanCircuitBreaker(
            nowMs = { now },
            jitterFactor = { 1.0 },
            logSink = logs::add,
        )
        breaker.record(
            DoubanTransportResult.RateLimited(),
            breaker.tryAcquire(allowProbe = true),
        )
        now = 120_000L
        val claimed = breaker.tryAcquire(allowProbe = false)
        assertTrue(claimed is DoubanCircuitPermit.Probe)

        val transport = FakeTransport()
        val store = configuredStore().apply {
            setDoubanTransportMode(DoubanTransportMode.DIRECT)
        }
        val client = DoubanMetadataClient(store, transport, breaker, logSink = logs::add)
        val result = client.fetchByDoubanId("1292052")
        assertTrue(result == DoubanGatewayResult.TransientFailure)
        assertEquals(0, transport.subjectCalls.get())
        assertTrue(
            logs.any {
                it.startsWith("douban.client") &&
                    it.contains("path=hot") &&
                    it.contains("result=circuit_open")
            },
        )
        assertFalse(
            logs.any {
                it.startsWith("douban.client") && it.contains("result=transient")
            },
        )
    }
}
