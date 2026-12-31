package com.livetv.android.data.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 元数据持久化 SWR、Single-flight 并发合并、禁存凭据校验与「综艺」查询 URL 合法性纯 JVM 单测。
 */
class VodMetadataSwrTest {

    private class InMemoryKv : VodKeyValueBackend {
        val map = HashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    private fun fakeHttpClient(
        handler: (String) -> String?,
    ): Pair<PinnedHttp1ControlClient, AtomicInteger> {
        val callCount = AtomicInteger(0)
        val client = PinnedHttp1ControlClient(
            opener = PinnedControlConnectionOpener { _, _, _ ->
                callCount.incrementAndGet()
                val reqOut = ByteArrayOutputStream()
                val lazyIn = object : InputStream() {
                    private var delegate: ByteArrayInputStream? = null
                    private fun ensure(): ByteArrayInputStream {
                        val existing = delegate
                        if (existing != null) return existing
                        val reqLine = reqOut.toString(StandardCharsets.UTF_8.name())
                            .lineSequence().firstOrNull().orEmpty()
                        val path = reqLine.split(" ").getOrNull(1).orEmpty()
                        val body = handler(path)
                        val bytes = if (body == null) {
                            "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                .toByteArray(StandardCharsets.UTF_8)
                        } else {
                            val b = body.toByteArray(StandardCharsets.UTF_8)
                            ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n"
                                .toByteArray(StandardCharsets.UTF_8) + b)
                        }
                        return ByteArrayInputStream(bytes).also { delegate = it }
                    }

                    override fun read(): Int = ensure().read()
                    override fun read(b: ByteArray, off: Int, len: Int): Int = ensure().read(b, off, len)
                }
                PinnedControlConnectResult.Opened(
                    PinnedControlConnection(
                        input = lazyIn,
                        output = reqOut,
                    ),
                )
            },
        )
        return client to callCount
    }

    private fun configuredStore(): VodMetadataConfigStore = VodMetadataConfigStore(InMemoryKv()).apply {
        setTmdbReadAccessToken("sample-read-token")
        setCustomApiBaseUrl("https://proxy.example.com")
    }

    @Test
    fun `fresh cache hit returns immediately without issuing any network call`() {
        val dir = Files.createTempDirectory("vod-swr-fresh").toFile()
        try {
            var now = 100_000L
            val cache = VodMetadataDiskCache(dir = dir, clockMs = { now })
            val (httpClient, calls) = fakeHttpClient { """{"page":1,"total_results":1,"results":[{"id":1,"name":"新剧"}]}""" }
            val client = TmdbMetadataClient(
                configStore = configuredStore(),
                diskCache = cache,
                httpClient = httpClient,
                backgroundExecutor = Executor { it.run() },
            )
            cache.put("tmdb:discover:tv:1", """{"page":1,"total_results":1,"results":[{"id":1,"name":"缓存剧集","vote_average":8.2}]}""")

            now += VodMetadataDiskCache.CATALOG_FRESH_TTL_MS - 1_000L
            val res = client.discover("tv", 1) as VodDiscoveryResult.Success
            assertTrue(res.fromCache)
            assertFalse(res.isStale)
            assertEquals("缓存剧集", res.data.single().metadata.titleZh)
            assertEquals("fresh 命中不得发起网络请求", 0, calls.get())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `stale hit returns cached data immediately and updates disk via background refresh`() {
        val dir = Files.createTempDirectory("vod-swr-stale").toFile()
        try {
            var now = 1_000L
            val cache = VodMetadataDiskCache(dir = dir, clockMs = { now })
            val (httpClient, calls) = fakeHttpClient {
                """{"page":1,"total_results":1,"results":[{"id":1,"name":"刷新后剧集","vote_average":9.1}]}"""
            }
            val client = TmdbMetadataClient(
                configStore = configuredStore(),
                diskCache = cache,
                httpClient = httpClient,
                backgroundExecutor = Executor { it.run() },
            )
            cache.put("tmdb:discover:tv:1", """{"page":1,"total_results":1,"results":[{"id":1,"name":"旧缓存剧集","vote_average":7.5}]}""")

            // 超过 6h 进入 stale 态（仍在 30d 最大保留期内）
            now += VodMetadataDiskCache.CATALOG_FRESH_TTL_MS + 1_000L
            var bgResult: VodDiscoveryResult<List<VodDiscoveryItem>>? = null
            val immediate = client.discover("tv", 1, onBackgroundRefresh = { bgResult = it }) as VodDiscoveryResult.Success
            assertTrue(immediate.fromCache)
            assertTrue(immediate.isStale)
            assertEquals("旧缓存剧集", immediate.data.single().metadata.titleZh)

            assertEquals("stale 命中应触发 1 次后台刷新", 1, calls.get())
            val refreshed = bgResult as VodDiscoveryResult.Success
            assertFalse(refreshed.fromCache)
            assertFalse(refreshed.isStale)
            assertFalse(refreshed.refreshFailed)
            assertEquals("刷新后剧集", refreshed.data.single().metadata.titleZh)

            // 再次读取直接命中新 fresh 缓存，不再发网
            val second = client.discover("tv", 1) as VodDiscoveryResult.Success
            assertTrue(second.fromCache)
            assertFalse(second.isStale)
            assertEquals("刷新后剧集", second.data.single().metadata.titleZh)
            assertEquals(1, calls.get())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `background refresh failure preserves stale cache on disk and emits non-blocking refreshFailed`() {
        val dir = Files.createTempDirectory("vod-swr-fail-keep").toFile()
        try {
            var now = 1_000L
            val cache = VodMetadataDiskCache(dir = dir, clockMs = { now })
            val (httpClient, calls) = fakeHttpClient { null } // 模拟 503 上游异常
            val client = TmdbMetadataClient(
                configStore = configuredStore(),
                diskCache = cache,
                httpClient = httpClient,
                backgroundExecutor = Executor { it.run() },
            )
            cache.put("tmdb:discover:movie:1", """{"page":1,"total_results":1,"results":[{"id":9,"title":"旧电影","vote_average":8.0}]}""")

            now += VodMetadataDiskCache.CATALOG_FRESH_TTL_MS + 5_000L
            var bgResult: VodDiscoveryResult<List<VodDiscoveryItem>>? = null
            val immediate = client.discover("movie", 1, onBackgroundRefresh = { bgResult = it }) as VodDiscoveryResult.Success
            assertEquals("旧电影", immediate.data.single().metadata.titleZh)
            assertEquals(1, calls.get())

            val bg = bgResult as VodDiscoveryResult.Success
            assertTrue(bg.refreshFailed)
            assertTrue(bg.isStale)
            assertEquals("旧电影", bg.data.single().metadata.titleZh)
            assertNotNull("失败不得删除本地 stale 快照", cache.getEntry("tmdb:discover:movie:1"))

            // 主动强制刷新失败同样保留旧值
            val forced = client.discover("movie", 1, forceRefresh = true) as VodDiscoveryResult.Success
            assertTrue(forced.refreshFailed)
            assertEquals("旧电影", forced.data.single().metadata.titleZh)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `concurrent stale reads coalesce into a single in-flight network refresh`() {
        val dir = Files.createTempDirectory("vod-swr-singleflight").toFile()
        val pool = Executors.newFixedThreadPool(2)
        try {
            var now = 1_000L
            val cache = VodMetadataDiskCache(dir = dir, clockMs = { now })
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val (httpClient, calls) = fakeHttpClient {
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
                """{"page":1,"total_results":1,"results":[{"id":7,"name":"合并刷新结果","vote_average":8.8}]}"""
            }
            val client = TmdbMetadataClient(
                configStore = configuredStore(),
                diskCache = cache,
                httpClient = httpClient,
                backgroundExecutor = pool,
            )
            cache.put("tmdb:discover:tv:1", """{"page":1,"total_results":1,"results":[{"id":7,"name":"旧值","vote_average":7.0}]}""")
            now += VodMetadataDiskCache.CATALOG_FRESH_TTL_MS + 1_000L

            val results = CopyOnWriteArrayList<VodDiscoveryResult<List<VodDiscoveryItem>>>()
            val done = CountDownLatch(2)
            client.discover("tv", 1, onBackgroundRefresh = { results.add(it); done.countDown() })
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            client.discover("tv", 1, onBackgroundRefresh = { results.add(it); done.countDown() })
            release.countDown()

            assertTrue(done.await(3, TimeUnit.SECONDS))
            assertEquals("同一 key 并发刷新必须合并为 1 次网络请求", 1, calls.get())
            assertEquals(2, results.size)
            results.forEach {
                assertEquals("合并刷新结果", (it as VodDiscoveryResult.Success).data.single().metadata.titleZh)
            }
        } finally {
            pool.shutdownNow()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `disk cache forbids persisting tokens cookies or signed urls and cleans legacy dir`() {
        val filesDir = Files.createTempDirectory("vod-swr-files").toFile()
        val legacyDir = Files.createTempDirectory("vod-swr-legacy").toFile()
        try {
            val cache = VodMetadataDiskCache(dir = filesDir)
            assertFalse(cache.put("k1", """{"auth":"Authorization: Bearer fake_secret_token_12345"}"""))
            assertFalse(cache.put("k2", """{"header":"Cookie: session=abc"}"""))
            assertFalse(cache.put("k3", """{"url":"https://cdn.example.test/a.m3u8?token=secret123"}"""))
            assertFalse(cache.put("tmdb_read_access_token", """{"ok":true}"""))
            assertFalse(cache.hasAnyCache())

            legacyDir.resolve("old.cache").writeText("old")
            cache.cleanLegacyDirectory(legacyDir)
            assertFalse("旧 cacheDir 迁移目录应被静默清理", legacyDir.exists())
        } finally {
            filesDir.deleteRecursively()
            legacyDir.deleteRecursively()
        }
    }

    @Test
    fun `disk cache evicts least recently used entry beyond max entries`() {
        val dir = Files.createTempDirectory("vod-meta-lru").toFile()
        try {
            var now = 1_000L
            val cache = VodMetadataDiskCache(
                dir = dir,
                maxEntries = 2,
                clockMs = { now },
            )
            cache.put("a", """{"id":1}""")
            now += 1_000L
            cache.put("b", """{"id":2}""")
            now += 1_000L
            now += VodMetadataDiskCache.DEFAULT_LRU_TOUCH_THRESHOLD_MS
            assertNotNull(cache.getEntry("a"))
            now += 1_000L
            cache.put("c", """{"id":3}""")

            assertNotNull("最近访问的条目应保留", cache.getEntry("a"))
            assertTrue("最久未访问的条目应被淘汰", cache.getEntry("b") == null)
            assertNotNull("新条目应保留", cache.getEntry("c"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `disk cache expires entries after thirty day retention window`() {
        val dir = Files.createTempDirectory("vod-meta-retention").toFile()
        try {
            var now = 1_000L
            val cache = VodMetadataDiskCache(dir = dir, clockMs = { now })
            cache.put("k", """{"id":1}""")
            now += VodMetadataDiskCache.DEFAULT_MAX_RETENTION_MS
            assertTrue(cache.getEntry("k") == null)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `variety category uses percent-encoded pipe for valid java URI and parses results`() {
        val dir = Files.createTempDirectory("vod-swr-variety").toFile()
        try {
            val requestedPaths = mutableListOf<String>()
            val (httpClient, _) = fakeHttpClient { path ->
                requestedPaths += path
                // 验证路径能被 java.net.URI 无异常解析
                URI("https://proxy.example.com$path")
                """{"page":1,"total_results":1,"results":[{"id":88,"name":"示例综艺","vote_average":8.1,"first_air_date":"2026-01-01"}]}"""
            }
            val client = TmdbMetadataClient(
                configStore = configuredStore(),
                diskCache = VodMetadataDiskCache(dir = dir),
                httpClient = httpClient,
            )
            val result = client.discover("variety", 1)
            assertTrue(result is VodDiscoveryResult.Success)
            val success = result as VodDiscoveryResult.Success
            assertEquals("示例综艺", success.data.single().metadata.titleZh)
            assertTrue(requestedPaths.single().contains("with_genres=10764%7C10767"))
            assertFalse(requestedPaths.single().contains("|"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `generation check discards delayed background refresh after category switch`() {
        val dir = Files.createTempDirectory("vod-swr-gen").toFile()
        val pool = Executors.newSingleThreadExecutor()
        try {
            var now = 1_000L
            val cache = VodMetadataDiskCache(dir = dir, clockMs = { now })
            val releaseOld = CountDownLatch(1)
            val oldBgDone = CountDownLatch(1)
            val (httpClient, _) = fakeHttpClient { path ->
                if (path.contains("/discover/movie")) {
                    releaseOld.await(3, TimeUnit.SECONDS)
                    """{"page":1,"total_results":1,"results":[{"id":10,"title":"迟到的电影刷新","vote_average":8.5}]}"""
                } else {
                    """{"page":1,"total_results":1,"results":[{"id":20,"name":"最新电视剧","vote_average":9.0}]}"""
                }
            }
            val client = TmdbMetadataClient(
                configStore = configuredStore(),
                diskCache = cache,
                httpClient = httpClient,
                backgroundExecutor = pool,
            )
            cache.put("tmdb:discover:movie:1", """{"page":1,"total_results":1,"results":[{"id":10,"title":"旧电影","vote_average":7.0}]}""")
            now += VodMetadataDiskCache.CATALOG_FRESH_TTL_MS + 1_000L

            var activeGeneration = 1
            var displayedTitle = ""
            val gen1 = activeGeneration
            val first = client.discover("movie", 1, onBackgroundRefresh = { refreshed ->
                if (gen1 == activeGeneration && refreshed is VodDiscoveryResult.Success && !refreshed.refreshFailed) {
                    displayedTitle = refreshed.data.single().metadata.titleZh
                }
                oldBgDone.countDown()
            }) as VodDiscoveryResult.Success
            displayedTitle = first.data.single().metadata.titleZh
            assertEquals("旧电影", displayedTitle)

            // 用户切换分类，世代递增
            activeGeneration += 1
            val gen2 = activeGeneration
            val second = client.discover("tv", 1) as VodDiscoveryResult.Success
            if (gen2 == activeGeneration) {
                displayedTitle = second.data.single().metadata.titleZh
            }
            assertEquals("最新电视剧", displayedTitle)

            // 放行旧世代的后台刷新，不应覆盖当前页面
            releaseOld.countDown()
            assertTrue(oldBgDone.await(3, TimeUnit.SECONDS))
            assertEquals("旧世代后台响应不得覆盖新世代 UI 状态", "最新电视剧", displayedTitle)
        } finally {
            pool.shutdownNow()
            dir.deleteRecursively()
        }
    }
}
