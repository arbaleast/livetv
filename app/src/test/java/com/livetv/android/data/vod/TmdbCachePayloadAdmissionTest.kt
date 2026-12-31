package com.livetv.android.data.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/**
 * Wave 3 P2-5：TMDB 发现/搜索缓存业务级准入、空结果不锁死 6 小时、后台 SWR 不覆盖有效旧缓存。
 */
class TmdbCachePayloadAdmissionTest {

    private class MapBackend : VodKeyValueBackend {
        private val map = HashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    private fun configStore(): VodMetadataConfigStore = VodMetadataConfigStore(MapBackend()).apply {
        setTmdbReadAccessToken("sample-read-token")
        setCustomApiBaseUrl("https://proxy.example.com")
    }

    private fun fakeClient(
        bodyProvider: () -> String,
        calls: AtomicInteger,
    ): PinnedHttp1ControlClient = PinnedHttp1ControlClient(
        opener = PinnedControlConnectionOpener { _, _, _ ->
            calls.incrementAndGet()
            val body = bodyProvider().toByteArray(StandardCharsets.UTF_8)
            val response = (
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                    "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                ).toByteArray(StandardCharsets.UTF_8) + body
            PinnedControlConnectResult.Opened(
                PinnedControlConnection(
                    input = ByteArrayInputStream(response),
                    output = ByteArrayOutputStream(),
                ),
            )
        },
    )

    private fun <T> withTempCache(block: (VodMetadataDiskCache, (Long) -> Unit) -> T): T {
        val dir = Files.createTempDirectory("tmdb-admission").toFile()
        try {
            var now = 1_000L
            val cache = VodMetadataDiskCache(dir = dir, clockMs = { now })
            return block(cache) { advance -> now += advance }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `empty valid list and malformed responses are not cached for six hours`() {
        val bodies = listOf(
            """{"page":1,"total_results":0,"results":[]}""" to true,
            """{"results":[]}""" to false,
            """{"status_code":25,"status_message":"Rate limited"}""" to false,
            """{}""" to false,
        )
        for ((badBody, expectEmptySuccess) in bodies) {
            withTempCache { cache, advance ->
                val calls = AtomicInteger(0)
                var body = badBody
                val client = TmdbMetadataClient(
                    configStore = configStore(),
                    diskCache = cache,
                    httpClient = fakeClient({ body }, calls),
                    backgroundExecutor = Executor { it.run() },
                )
                val first = client.discover("movie", 1)
                if (expectEmptySuccess) {
                    assertTrue("valid empty list should be displayed", first is VodDiscoveryResult.Success)
                    assertTrue((first as VodDiscoveryResult.Success).data.isEmpty())
                } else {
                    assertTrue("malformed/error response must be explicit failure", first is VodDiscoveryResult.Failure)
                }
                assertEquals("first request for $badBody", 1, calls.get())

                advance(VodMetadataDiskCache.CATALOG_FRESH_TTL_MS / 6L)
                body = """{"page":1,"total_results":1,"results":[{"id":9,"title":"恢复后的电影"}]}"""
                val result = client.discover("movie", 1)
                assertTrue(result is VodDiscoveryResult.Success)
                assertFalse((result as VodDiscoveryResult.Success).fromCache)
                assertEquals("bad body must not be served from cache: $badBody", 2, calls.get())
            }
        }
    }

    @Test
    fun `background swr empty or malformed refresh never overwrites valid non empty cache`() {
        val badBodies = listOf(
            """{"page":1,"total_results":0,"results":[]}""",
            """{"success":false,"status_message":"Rate limited"}""",
            """{}""",
        )
        for (badBody in badBodies) {
            withTempCache { cache, advance ->
                val valid = """{"page":1,"total_results":1,"results":[{"id":1,"name":"旧剧"}]}"""
                cache.put("tmdb:discover:tv:1", valid)
                advance(VodMetadataDiskCache.CATALOG_FRESH_TTL_MS + 1L)

                val calls = AtomicInteger(0)
                var backgroundResult: VodDiscoveryResult<List<VodDiscoveryItem>>? = null
                val client = TmdbMetadataClient(
                    configStore = configStore(),
                    diskCache = cache,
                    httpClient = fakeClient({ badBody }, calls),
                    backgroundExecutor = Executor { it.run() },
                )
                val immediate = client.discover(
                    mediaType = "tv",
                    page = 1,
                    onBackgroundRefresh = { backgroundResult = it },
                )
                val immediateSuccess = immediate as VodDiscoveryResult.Success
                assertTrue(immediateSuccess.fromCache)
                assertEquals(1, immediateSuccess.data.size)
                assertNotNull(backgroundResult)
                assertTrue("bad refresh should report refreshFailed", backgroundResult!!.let {
                    it is VodDiscoveryResult.Success && it.refreshFailed
                })
                assertEquals(valid, cache.getEntry("tmdb:discover:tv:1")?.payload)
                assertEquals(1, calls.get())
            }
        }
    }

    @Test
    fun `valid non empty list is cached for six hours and served from fresh cache`() {
        withTempCache { cache, advance ->
            val calls = AtomicInteger(0)
            val valid = """{"page":1,"total_results":1,"results":[{"id":7,"name":"有效剧集"}]}"""
            val client = TmdbMetadataClient(
                configStore = configStore(),
                diskCache = cache,
                httpClient = fakeClient({ valid }, calls),
                backgroundExecutor = Executor { it.run() },
            )
            val first = client.discover("tv", 1) as VodDiscoveryResult.Success
            assertFalse(first.fromCache)
            assertEquals(1, first.data.size)
            advance(60L * 60L * 1_000L)
            val second = client.discover("tv", 1) as VodDiscoveryResult.Success
            assertTrue(second.fromCache)
            assertEquals(1, second.data.size)
            assertEquals(1, calls.get())
        }
    }

    @Test
    fun `empty season episodes are displayed but not cached for seven days`() {
        withTempCache { cache, advance ->
            val calls = AtomicInteger(0)
            val emptySeason = """{"name":"空季","episodes":[]}"""
            val client = TmdbMetadataClient(
                configStore = configStore(),
                diskCache = cache,
                httpClient = fakeClient({ emptySeason }, calls),
                backgroundExecutor = Executor { it.run() },
            )
            val first = client.loadSeason("123", 1)
            assertTrue(first is VodDiscoveryResult.Success)
            assertTrue((first as VodDiscoveryResult.Success).data.episodes.isEmpty())
            assertEquals(1, calls.get())
            assertTrue(cache.getEntry("tmdb:season:123:1") == null)

            advance(60L * 60L * 1_000L)
            val second = client.loadSeason("123", 1)
            assertTrue(second is VodDiscoveryResult.Success)
            assertEquals("empty episodes must not be cached for 7 days", 2, calls.get())
        }
    }

    @Test
    fun `null error fields are not treated as error envelopes`() {
        withTempCache { cache, advance ->
            val calls = AtomicInteger(0)
            val body = """{"error":null,"status_message":null,"page":1,"total_results":1,"results":[{"id":2,"name":"空值非错误"}]}"""
            val client = TmdbMetadataClient(
                configStore = configStore(),
                diskCache = cache,
                httpClient = fakeClient({ body }, calls),
                backgroundExecutor = Executor { it.run() },
            )
            val first = client.discover("tv", 1) as VodDiscoveryResult.Success
            assertEquals(1, first.data.size)
            assertEquals(1, calls.get())
            advance(60L * 60L * 1_000L)
            val second = client.discover("tv", 1) as VodDiscoveryResult.Success
            assertTrue(second.fromCache)
            assertEquals(1, calls.get())
        }
    }
}
