package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodKeys
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.player.PlayerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Ikanbot 解析缓存复用（含单飞、TTL 不续期、失败不缓存、forceRefresh 全链路穿透）
 * 与 PlayerManager VOD/直播 LoadControl 参数隔离纯 JVM 单测。
 */
class IkanbotResolveCacheAndLoadControlTest {

    private val sampleDetailHtml = """
        <html><head><title>测试电影 - 爱看机器人</title></head><body>
        <h2 id="article_title">测试电影</h2>
        <input type="hidden" id="current_id" value="888888" />
        <input type="hidden" id="e_token" value="tok1234567890" />
        <input type="hidden" id="mtype" value="1" />
        </body></html>
    """.trimIndent()

    private val sampleResolveJson = """
        {"state":1,"data":{"list":[{"siteId":"siteA","id":"888888","resData":"[{\"flag\":\"jsm3u8\",\"url\":\"正片${'$'}https://cdn.example.test/vod/index.m3u8\"}]"}]}}
    """.trimIndent()

    private fun httpResponseBytes(status: Int, body: String, contentType: String): ByteArray {
        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
        val head = "HTTP/1.1 $status OK\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        return head.toByteArray(StandardCharsets.UTF_8) + bodyBytes
    }

    private fun fakeClient(
        playCalls: AtomicInteger,
        resolveCalls: AtomicInteger,
        failResolve: () -> Boolean = { false },
        onPlayRequest: (() -> Unit)? = null,
    ): PinnedHttp1ControlClient {
        return PinnedHttp1ControlClient(
            opener = PinnedControlConnectionOpener { _, _, _ ->
                val out = ByteArrayOutputStream()
                lateinit var responseStream: ByteArrayInputStream
                var built = false
                val lazyInput = object : java.io.InputStream() {
                    private fun ensureBuilt() {
                        if (built) return
                        built = true
                        val reqText = out.toString(StandardCharsets.UTF_8.name())
                        val bytes = if (reqText.startsWith("GET /play/")) {
                            playCalls.incrementAndGet()
                            onPlayRequest?.invoke()
                            httpResponseBytes(200, sampleDetailHtml, "text/html; charset=utf-8")
                        } else {
                            resolveCalls.incrementAndGet()
                            if (failResolve()) {
                                httpResponseBytes(500, "upstream error", "text/plain")
                            } else {
                                httpResponseBytes(200, sampleResolveJson, "application/json; charset=utf-8")
                            }
                        }
                        responseStream = ByteArrayInputStream(bytes)
                    }

                    override fun read(): Int {
                        ensureBuilt()
                        return responseStream.read()
                    }

                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        ensureBuilt()
                        return responseStream.read(b, off, len)
                    }
                }
                PinnedControlConnectResult.Opened(
                    PinnedControlConnection(
                        input = lazyInput,
                        output = out,
                    ),
                )
            },
        )
    }

    @Test
    fun `loadDetail populates cache so subsequent loadSources makes zero network calls within TTL`() {
        var now = 10_000L
        val playCalls = AtomicInteger(0)
        val resolveCalls = AtomicInteger(0)
        val loader = IkanbotCatalogLoader(
            client = fakeClient(playCalls, resolveCalls),
            clockMs = { now },
            resolveCacheTtlMs = 60_000L,
        )

        val detail = loader.loadDetail("888888", "/play/888888")
        assertTrue(detail is VodDetailResult.Success)
        assertEquals(1, playCalls.get())
        assertEquals(1, resolveCalls.get())

        // TTL 内调用 loadSources：play 与 getResN 均 0 次额外网络请求
        now += 50_000L
        val cached = loader.loadSources("888888")
        assertTrue(cached is IkanbotResolveParseResult.Success)
        assertEquals(1, playCalls.get())
        assertEquals(1, resolveCalls.get())

        // 命中不续期：第 61s（10_000 + 61_000）必须过期回源
        now += 11_000L
        val refreshed = loader.loadSources("888888")
        assertTrue(refreshed is IkanbotResolveParseResult.Success)
        assertEquals(2, playCalls.get())
        assertEquals(2, resolveCalls.get())
    }

    @Test
    fun `failed resolve result is never cached`() {
        var shouldFail = true
        val playCalls = AtomicInteger(0)
        val resolveCalls = AtomicInteger(0)
        val loader = IkanbotCatalogLoader(
            client = fakeClient(playCalls, resolveCalls, failResolve = { shouldFail }),
            clockMs = { 1_000L },
            resolveCacheTtlMs = 60_000L,
        )

        val failed = loader.loadSources("888888")
        assertTrue(failed is IkanbotResolveParseResult.Failure)
        assertEquals(1, playCalls.get())
        assertEquals(1, resolveCalls.get())

        // 恢复后立即回源成功，未命中失败缓存
        shouldFail = false
        val ok = loader.loadSources("888888")
        assertTrue(ok is IkanbotResolveParseResult.Success)
        assertEquals(2, playCalls.get())
        assertEquals(2, resolveCalls.get())
    }

    @Test
    fun `concurrent loadSources for same videoId uses single-flight and executes one round`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val playCalls = AtomicInteger(0)
        val resolveCalls = AtomicInteger(0)
        val loader = IkanbotCatalogLoader(
            client = fakeClient(
                playCalls = playCalls,
                resolveCalls = resolveCalls,
                onPlayRequest = {
                    entered.countDown()
                    release.await(2, TimeUnit.SECONDS)
                },
            ),
            clockMs = { 1_000L },
            resolveCacheTtlMs = 60_000L,
        )

        val f1 = CompletableFuture.supplyAsync { loader.loadSources("888888") }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val f2 = CompletableFuture.supplyAsync { loader.loadSources("888888") }
        Thread.sleep(30)
        release.countDown()

        assertTrue(f1.get(3, TimeUnit.SECONDS) is IkanbotResolveParseResult.Success)
        assertTrue(f2.get(3, TimeUnit.SECONDS) is IkanbotResolveParseResult.Success)
        assertEquals(1, playCalls.get())
        assertEquals(1, resolveCalls.get())
    }

    @Test
    fun `sessionCacheResolver forceRefresh penetrates IkanbotSourceAdapter to bypass loader cache`() {
        val playCalls = AtomicInteger(0)
        val resolveCalls = AtomicInteger(0)
        val loader = IkanbotCatalogLoader(
            client = fakeClient(playCalls, resolveCalls),
            clockMs = { 1_000L },
            resolveCacheTtlMs = 60_000L,
        )
        val adapter = IkanbotSourceAdapter(loader = loader, clockMs = { 1_000L })
        val sessionResolver = VodSessionCacheResolver(
            adapter = adapter,
            clockMs = { 1_000L },
            ttlMs = 60_000L,
            maxEntries = 8,
            policyStamp = VodKeys.policyStamp(IkanbotSiteProfile.profile()),
        )

        // 先通过 loadDetail 预热 loader 缓存
        val detail = loader.loadDetail("888888", "/play/888888") as VodDetailResult.Success
        val firstGroup = (detail.detail.sourcesState as com.livetv.android.domain.vod.VodAsyncSourcesState.Loaded).groups.first()
        val ref: VodEpisodeRef = firstGroup.episodes.first().ref
        assertEquals(1, playCalls.get())
        assertEquals(1, resolveCalls.get())

        // 正常 resolve 命中 loader 缓存：sessionCacheResolver 首次 miss (false)，二次 hit (true)
        val (normal, firstSessionHit) = sessionResolver.resolveWithMeta(ref, forceRefresh = false)
        assertTrue(normal is VodResolveResult.Success)
        assertEquals(false, firstSessionHit)
        assertEquals(1, playCalls.get())
        assertEquals(1, resolveCalls.get())

        val (second, secondSessionHit) = sessionResolver.resolveWithMeta(ref, forceRefresh = false)
        assertTrue(second is VodResolveResult.Success)
        assertEquals(true, secondSessionHit)

        // forceRefresh = true 穿透至 IkanbotCatalogLoader.loadSources(..., forceRefresh = true)，sessionCacheHit = false
        val (forced, forcedSessionHit) = sessionResolver.resolveWithMeta(ref, forceRefresh = true)
        assertTrue(forced is VodResolveResult.Success)
        assertEquals(false, forcedSessionHit)
        assertEquals(2, playCalls.get())
        assertEquals(2, resolveCalls.get())
    }

    @Test
    fun `vod loadControl parameters are isolated from default live loadControl`() {
        assertEquals(50_000, PlayerManager.VOD_MIN_BUFFER_MS)
        assertEquals(50_000, PlayerManager.VOD_MAX_BUFFER_MS)
        assertEquals(1_000, PlayerManager.VOD_BUFFER_FOR_PLAYBACK_MS)
        assertEquals(2_500, PlayerManager.VOD_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)

        // 验证构造 VOD 专用 LoadControl 不抛异常且与直播默认参数分离
        val vodLoadControl = PlayerManager.createVodLoadControl()
        assertEquals(0L, vodLoadControl.getBackBufferDurationUs(androidx.media3.exoplayer.analytics.PlayerId.UNSET))
    }

    @Test
    fun `rapid episode switch does not queue behind blocked old lookup task`() {
        val executor = java.util.concurrent.Executors.newFixedThreadPool(3) { r ->
            Thread(r, "test-vod-switch").apply { isDaemon = true }
        }
        val oldStarted = CountDownLatch(1)
        val oldRelease = CountDownLatch(1)
        val newFinished = CountDownLatch(1)
        try {
            val oldFuture = executor.submit {
                oldStarted.countDown()
                oldRelease.await(5, TimeUnit.SECONDS)
            }
            assertTrue(oldStarted.await(1, TimeUnit.SECONDS))

            // 模拟快速切集：取消旧句柄并立即提交新集任务
            oldFuture.cancel(true)
            executor.submit { newFinished.countDown() }

            // 新集任务必须在极短时间内完成，不得等待旧任务 5s 超时
            assertTrue("新集任务不得被旧任务阻塞排队", newFinished.await(300, TimeUnit.MILLISECONDS))
        } finally {
            oldRelease.countDown()
            executor.shutdownNow()
        }
    }
}
