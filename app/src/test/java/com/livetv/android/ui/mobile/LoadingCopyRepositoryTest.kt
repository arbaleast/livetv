package com.livetv.android.ui.mobile

import com.livetv.android.data.mgtv.TinyHttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LoadingCopyRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val directExecutor = Executor { it.run() }

    private val sampleJson = """
        {
          "schemaVersion": 1,
          "minAppVersionCode": 1,
          "ttlSeconds": 60,
          "tips": {
            "switch": ["远端测试文案 {channel}"]
          }
        }
    """.trimIndent()

    @Test
    fun `200 OK fetches, parses, persists atomically, and updates memory snapshot`() {
        val cacheFile = File(tempFolder.root, "loading_copy_cache.json")
        val store = FileLoadingCopyStore(cacheFile)
        val server = HeaderMockServer { _ ->
            MockResponse(
                code = 200,
                headers = mapOf("ETag" to "\"v1\""),
                body = sampleJson,
            )
        }
        server.use { srv ->
            var fakeNow = 10_000L
            val repo = LoadingCopyRepository(
                defaultUrl = "${srv.baseUrl}/tips.json",
                currentAppVersionCode = 1,
                store = store,
                fetcher = HttpUrlConnectionLoadingCopyFetcher(),
                nowMs = { fakeNow },
                executor = directExecutor,
                preloadAsync = false,
            )

            assertEquals(LoadingCopyRepository.Source.BUILTIN, repo.currentSnapshot().source)
            var updated = false
            repo.refreshIfNeededAsync { updated = it }
            assertTrue(updated)

            val snap = repo.currentSnapshot()
            assertEquals(LoadingCopyRepository.Source.REMOTE, snap.source)
            assertEquals("\"v1\"", snap.etag)
            assertEquals(10_000L, snap.fetchedAtMs)
            assertEquals(listOf("远端测试文案 {channel}"), snap.config?.tips?.switch)

            // 验证已原子落盘，重新加载仍可读取 CACHE
            val reloaded = LoadingCopyRepository(
                defaultUrl = "",
                currentAppVersionCode = 1,
                store = FileLoadingCopyStore(cacheFile),
                fetcher = HttpUrlConnectionLoadingCopyFetcher(),
                executor = directExecutor,
                preloadAsync = false,
            )
            assertEquals(LoadingCopyRepository.Source.CACHE, reloaded.currentSnapshot().source)
            assertEquals("\"v1\"", reloaded.currentSnapshot().etag)
        }
    }

    @Test
    fun `skips network request within TTL and sends If-None-Match on 304 renewal`() {
        val cacheFile = File(tempFolder.root, "loading_copy_cache.json")
        val store = FileLoadingCopyStore(cacheFile)
        val requestCount = AtomicInteger(0)
        var nextResponse = MockResponse(
            code = 200,
            headers = mapOf("ETag" to "\"etag-1\""),
            body = sampleJson,
        )
        var lastIfNoneMatch: String? = null

        val server = HeaderMockServer { headers ->
            requestCount.incrementAndGet()
            lastIfNoneMatch = headers["if-none-match"]
            nextResponse
        }

        server.use { srv ->
            var fakeNow = 1_000L
            val repo = LoadingCopyRepository(
                defaultUrl = "${srv.baseUrl}/tips.json",
                currentAppVersionCode = 1,
                store = store,
                fetcher = HttpUrlConnectionLoadingCopyFetcher(),
                nowMs = { fakeNow },
                executor = directExecutor,
                preloadAsync = false,
            )

            repo.refreshIfNeededAsync()
            assertEquals(1, requestCount.get())

            // TTL 为 60s：30s 后不应发起网络请求
            fakeNow = 31_000L
            repo.refreshIfNeededAsync()
            assertEquals(1, requestCount.get())

            // 超过 60s 后携带 If-None-Match 请求，服务端返回 304
            fakeNow = 65_000L
            nextResponse = MockResponse(
                code = 304,
                headers = mapOf("ETag" to "\"etag-2\""),
                body = "",
            )
            var updated = false
            repo.refreshIfNeededAsync { updated = it }
            assertTrue(updated)
            assertEquals(2, requestCount.get())
            assertEquals("\"etag-1\"", lastIfNoneMatch)
            assertEquals("\"etag-2\"", repo.currentSnapshot().etag)
            assertEquals(65_000L, repo.currentSnapshot().fetchedAtMs)
            assertEquals(listOf("远端测试文案 {channel}"), repo.currentSnapshot().config?.tips?.switch)
        }
    }

    @Test
    fun `redirects within limit succeed while over-limit, downgrade, oversize, and 500 fail safely`() {
        val hops = AtomicInteger(0)
        val server = HeaderMockServer { _ ->
            val count = hops.incrementAndGet()
            if (count <= 2) {
                MockResponse(code = 302, headers = mapOf("Location" to "/step$count"), body = "")
            } else {
                MockResponse(code = 200, body = sampleJson)
            }
        }
        val fetcher = HttpUrlConnectionLoadingCopyFetcher(
            connectTimeoutMs = 1_000,
            readTimeoutMs = 1_000,
            maxResponseBytes = 64 * 1024,
            maxRedirects = 3,
        )

        server.use { srv ->
            val ok = fetcher.fetch("${srv.baseUrl}/start", null)
            assertTrue(ok is LoadingCopyFetchResult.Success)
        }

        // 超过 3 跳重定向失败
        val loopServer = HeaderMockServer { _ ->
            MockResponse(code = 302, headers = mapOf("Location" to "/loop"), body = "")
        }
        loopServer.use { srv ->
            val fail = fetcher.fetch("${srv.baseUrl}/loop", null)
            assertTrue(fail is LoadingCopyFetchResult.Failed)
        }

        // 禁止非 localhost 明文 HTTP
        val nonLocalHttp = fetcher.fetch("http://example.com/tips.json", null)
        assertTrue(nonLocalHttp is LoadingCopyFetchResult.Failed)

        // 超过 64KB 响应体硬上限中止
        val oversizeBody = "{\"schemaVersion\":1,\"tips\":{\"switch\":[\"" + "a".repeat(70 * 1024) + "\"]}}"
        TinyHttpServer { 200 to oversizeBody }.use { srv ->
            val tooBig = fetcher.fetch("${srv.baseUrl}/big.json", null)
            assertTrue(tooBig is LoadingCopyFetchResult.Failed)
        }

        // 500 错误静默失败并保留旧缓存
        val cacheFile = File(tempFolder.root, "keep_old.json")
        val store = FileLoadingCopyStore(cacheFile)
        store.write(CachedLoadingCopy(sampleJson, "\"old\"", 1_000L, 1L))
        TinyHttpServer { 500 to "error" }.use { srv ->
            val repo = LoadingCopyRepository(
                defaultUrl = "${srv.baseUrl}/err.json",
                currentAppVersionCode = 1,
                store = store,
                fetcher = fetcher,
                nowMs = { 5_000L },
                executor = directExecutor,
                preloadAsync = false,
            )
            var updated = true
            repo.refreshIfNeededAsync { updated = it }
            assertFalse(updated)
            assertEquals(listOf("远端测试文案 {channel}"), repo.currentSnapshot().config?.tips?.switch)
        }
    }

    @Test
    fun `corrupted local cache falls back to builtin and concurrent refresh is single-flight`() {
        val cacheFile = File(tempFolder.root, "corrupt.json")
        cacheFile.writeText("{corrupted_json", StandardCharsets.UTF_8)
        val store = FileLoadingCopyStore(cacheFile)

        val repo = LoadingCopyRepository(
            defaultUrl = "",
            currentAppVersionCode = 1,
            store = store,
            fetcher = HttpUrlConnectionLoadingCopyFetcher(),
            executor = directExecutor,
            preloadAsync = false,
        )
        assertEquals(LoadingCopyRepository.Source.BUILTIN, repo.currentSnapshot().source)
        assertNull(repo.currentSnapshot().config)
        assertFalse(cacheFile.exists())

        // 并发 single-flight 测试
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fetchCalls = AtomicInteger(0)
        val blockingFetcher = LoadingCopyHttpFetcher { _, _ ->
            fetchCalls.incrementAndGet()
            entered.countDown()
            release.await(2, TimeUnit.SECONDS)
            LoadingCopyFetchResult.Success(sampleJson, "\"sf\"")
        }
        val asyncRepo = LoadingCopyRepository(
            defaultUrl = "https://example.com/tips.json",
            currentAppVersionCode = 1,
            store = FileLoadingCopyStore(File(tempFolder.root, "sf.json")),
            fetcher = blockingFetcher,
            preloadAsync = false,
        )
        asyncRepo.refreshIfNeededAsync()
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        // 并发第二次调用应被 inFlight 拦截
        asyncRepo.refreshIfNeededAsync()
        release.countDown()
        Thread.sleep(100)
        assertEquals(1, fetchCalls.get())
        assertNotNull(asyncRepo.currentSnapshot().config)
    }

    private data class MockResponse(
        val code: Int,
        val headers: Map<String, String> = emptyMap(),
        val body: String,
    )

    private class HeaderMockServer(
        private val responder: (Map<String, String>) -> MockResponse,
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val baseUrl: String get() = "http://127.0.0.1:${serverSocket.localPort}"

        private val acceptor = Thread {
            while (!serverSocket.isClosed) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: IOException) {
                    break
                }
                Thread { serve(socket) }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }

        init {
            acceptor.start()
        }

        private fun serve(socket: Socket) {
            try {
                socket.use { s ->
                    val reader = s.getInputStream().bufferedReader(StandardCharsets.ISO_8859_1)
                    reader.readLine() ?: return
                    val reqHeaders = linkedMapOf<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0) {
                            reqHeaders[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                        }
                    }
                    val resp = responder(reqHeaders)
                    val bytes = resp.body.toByteArray(StandardCharsets.UTF_8)
                    val head = buildString {
                        append("HTTP/1.1 ").append(resp.code).append(" OK\r\n")
                        resp.headers.forEach { (k, v) -> append(k).append(": ").append(v).append("\r\n") }
                        if (resp.code != 304) {
                            append("Content-Length: ").append(bytes.size).append("\r\n")
                        }
                        append("Connection: close\r\n\r\n")
                    }
                    val out = s.getOutputStream()
                    out.write(head.toByteArray(StandardCharsets.ISO_8859_1))
                    if (resp.code != 304) {
                        out.write(bytes)
                    }
                    out.flush()
                }
            } catch (_: IOException) {
            }
        }

        override fun close() {
            runCatching { serverSocket.close() }
        }
    }
}
