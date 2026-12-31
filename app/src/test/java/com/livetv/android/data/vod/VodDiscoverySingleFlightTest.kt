package com.livetv.android.data.vod

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.vod.VodSiteError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * P1：Provider cache-miss single-flight、SWR 三路径网络次数与脱敏请求级日志纯 JVM 单测。
 */
class VodDiscoverySingleFlightTest {

    private class InMemoryKv : VodKeyValueBackend {
        val map = HashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    private class RecordingLogSink : LogSink {
        val messages = CopyOnWriteArrayList<String>()

        private fun record(msg: () -> String) {
            messages += msg()
        }

        override fun d(tag: LogTag, msg: () -> String) = record(msg)
        override fun i(tag: LogTag, msg: () -> String) = record(msg)
        override fun w(tag: LogTag, throwable: Throwable?, msg: () -> String) = record(msg)
        override fun e(tag: LogTag, throwable: Throwable?, msg: () -> String) = record(msg)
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

    private fun throwingHttpClient(
        error: Throwable,
    ): Pair<PinnedHttp1ControlClient, AtomicInteger> {
        val callCount = AtomicInteger(0)
        val client = PinnedHttp1ControlClient(
            opener = PinnedControlConnectionOpener { _, _, _ ->
                callCount.incrementAndGet()
                throw error
            },
        )
        return client to callCount
    }

    private fun configuredStore(): VodMetadataConfigStore = VodMetadataConfigStore(InMemoryKv()).apply {
        setTmdbReadAccessToken("sample-read-token")
        setCustomApiBaseUrl("https://proxy.example.com")
    }

    @Test
    fun `fresh cache hit issues zero network calls and logs sanitized request fields`() {
        val dir = Files.createTempDirectory("vod-p1-fresh").toFile()
        try {
            var now = 100_000L
            val cache = VodMetadataDiskCache(dir = dir, clockMs = { now })
            val (httpClient, calls) = fakeHttpClient { """{"page":1,"total_results":1,"results":[{"id":1,"name":"新剧"}]}""" }
            val logs = RecordingLogSink()
            val client = TmdbMetadataClient(
                configStore = configuredStore(),
                diskCache = cache,
                httpClient = httpClient,
                backgroundExecutor = Executor { it.run() },
                logSink = logs,
            )
            cache.put("tmdb:discover:tv:1", """{"page":1,"total_results":1,"results":[{"id":1,"name":"缓存剧集","vote_average":8.2}]}""")
            now += VodMetadataDiskCache.CATALOG_FRESH_TTL_MS - 1_000L

            val res = client.discover("tv", 1) as VodDiscoveryResult.Success
            assertTrue(res.fromCache)
            assertFalse(res.isStale)
            assertEquals("fresh 命中不得发起网络请求", 0, calls.get())

            val record = logs.messages.single()
            assertTrue(record.contains("categoryId=tv"))
            assertTrue(record.contains("page=1"))
            assertTrue(record.contains("requestId=vod-"))
            assertTrue(record.contains("cachePath=fresh"))
            assertTrue(record.contains("logicalLoads=1"))
            assertTrue(record.contains("attemptCount=0"))
            assertTrue(record.contains("durationMs="))
            assertTrue(record.contains("result=success-cache-hit"))
            assertFalse(record.contains("sample-read-token"))
            assertFalse(record.contains("proxy.example.com"))
            assertFalse(record.contains("Authorization"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `stale cache hit coalesces concurrent background refresh into one network call`() {
        val dir = Files.createTempDirectory("vod-p1-stale").toFile()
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
            val logs = RecordingLogSink()
            val client = TmdbMetadataClient(
                configStore = configuredStore(),
                diskCache = cache,
                httpClient = httpClient,
                backgroundExecutor = pool,
                logSink = logs,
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
            assertEquals("同一 key 并发 stale 刷新必须合并为 1 次网络请求", 1, calls.get())
            assertEquals(2, results.size)
            results.forEach {
                assertEquals("合并刷新结果", (it as VodDiscoveryResult.Success).data.single().metadata.titleZh)
            }
            val bgLogs = logs.messages.filter { it.contains("cachePath=stale") && it.contains("attemptCount=1") }
            assertEquals("后台 stale 刷新只应记录一条网络尝试日志", 1, bgLogs.size)
            logs.messages.forEach { record ->
                assertFalse(record.contains("sample-read-token"))
                assertFalse(record.contains("proxy.example.com"))
                assertFalse(record.contains("Authorization"))
            }
        } finally {
            pool.shutdownNow()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `concurrent cache misses for same key execute network only once`() {
        val dir = Files.createTempDirectory("vod-p1-miss").toFile()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val cache = VodMetadataDiskCache(dir = dir)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val (httpClient, calls) = fakeHttpClient {
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
                """{"page":1,"total_results":1,"results":[{"id":1,"title":"新剧","vote_average":8.8}]}"""
            }
            val logs = RecordingLogSink()
            val client = TmdbMetadataClient(
                configStore = configuredStore(),
                diskCache = cache,
                httpClient = httpClient,
                backgroundExecutor = Executor { it.run() },
                logSink = logs,
            )
            val start = CountDownLatch(1)
            val first = pool.submit<VodDiscoveryResult<List<VodDiscoveryItem>>> {
                start.await()
                client.discover("movie", 1)
            }
            val second = pool.submit<VodDiscoveryResult<List<VodDiscoveryItem>>> {
                start.await()
                client.discover("movie", 1)
            }
            start.countDown()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            // 等待第二个调用进入 single-flight 等待点，再断言实际网络层只被调用 1 次。
            Thread.sleep(250L)
            assertEquals("并发 cache miss 在真实网络执行层必须只触发 1 次", 1, calls.get())
            release.countDown()

            val r1 = first.get(3, TimeUnit.SECONDS)
            val r2 = second.get(3, TimeUnit.SECONDS)
            assertTrue(r1 is VodDiscoveryResult.Success)
            assertTrue(r2 is VodDiscoveryResult.Success)
            assertEquals("新剧", (r1 as VodDiscoveryResult.Success).data.single().metadata.titleZh)
            assertEquals("新剧", (r2 as VodDiscoveryResult.Success).data.single().metadata.titleZh)
            assertEquals(1, calls.get())

            val missLogs = logs.messages.filter { it.contains("cachePath=miss") && it.contains("result=success") }
            assertEquals("两个逻辑加载各记录一条日志", 2, missLogs.size)
            assertTrue(missLogs.all { it.contains("attemptCount=1") })
            assertEquals(2, missLogs.map { Regex("requestId=(\\S+)").find(it)!!.groupValues[1] }.toSet().size)
            logs.messages.forEach { record ->
                assertFalse(record.contains("sample-read-token"))
                assertFalse(record.contains("proxy.example.com"))
                assertFalse(record.contains("Authorization"))
            }
        } finally {
            pool.shutdownNow()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `one throwing background waiter does not starve later waiters`() {
        val dir = Files.createTempDirectory("vod-p1-waiter-isolation").toFile()
        val pool = Executors.newFixedThreadPool(2)
        try {
            var now = 1_000L
            val cache = VodMetadataDiskCache(dir = dir, clockMs = { now })
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val (httpClient, calls) = fakeHttpClient {
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
                """{"page":1,"total_results":1,"results":[{"id":8,"name":"隔离刷新结果","vote_average":8.8}]}"""
            }
            val logs = RecordingLogSink()
            val client = TmdbMetadataClient(
                configStore = configuredStore(),
                diskCache = cache,
                httpClient = httpClient,
                backgroundExecutor = pool,
                logSink = logs,
            )
            cache.put("tmdb:discover:tv:1", """{"page":1,"total_results":1,"results":[{"id":8,"name":"旧值","vote_average":7.0}]}""")
            now += VodMetadataDiskCache.CATALOG_FRESH_TTL_MS + 1_000L

            val secondReceived = CountDownLatch(1)
            val secondResults = CopyOnWriteArrayList<VodDiscoveryResult<List<VodDiscoveryItem>>>()
            client.discover("tv", 1, onBackgroundRefresh = {
                throw RuntimeException("first waiter failed")
            })
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            client.discover("tv", 1, onBackgroundRefresh = {
                secondResults += it
                secondReceived.countDown()
            })
            release.countDown()

            assertTrue("第二个 waiter 不得被第一个异常中断", secondReceived.await(3, TimeUnit.SECONDS))
            assertEquals(1, calls.get())
            assertEquals("隔离刷新结果", (secondResults.single() as VodDiscoveryResult.Success).data.single().metadata.titleZh)
            assertTrue(logs.messages.any { it.contains("background refresh waiter failed") })
        } finally {
            pool.shutdownNow()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `timeout retries at most twice and logs attemptCount two`() {
        val dir = Files.createTempDirectory("vod-p1-timeout").toFile()
        try {
            val cache = VodMetadataDiskCache(dir = dir)
            val (httpClient, calls) = throwingHttpClient(SocketTimeoutException("simulated timeout"))
            val logs = RecordingLogSink()
            val client = TmdbMetadataClient(
                configStore = configuredStore(),
                diskCache = cache,
                httpClient = httpClient,
                backgroundExecutor = Executor { it.run() },
                logSink = logs,
            )
            val result = client.discover("movie", 1)
            assertTrue(result is VodDiscoveryResult.Failure)
            assertTrue((result as VodDiscoveryResult.Failure).error is VodSiteError.Timeout)
            assertEquals("Timeout 最多 2 次网络尝试", 2, calls.get())

            val record = logs.messages.single()
            assertTrue(record.contains("cachePath=miss"))
            assertTrue(record.contains("attemptCount=2"))
            assertTrue(record.contains("result=failure"))
            assertFalse(record.contains("sample-read-token"))
            assertFalse(record.contains("proxy.example.com"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
