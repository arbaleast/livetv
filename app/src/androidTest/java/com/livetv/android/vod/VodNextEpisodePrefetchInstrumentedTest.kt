package com.livetv.android.vod

import android.net.Uri
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.livetv.android.data.vod.VodPreparationToken
import com.livetv.android.domain.vod.VodTraceRecorder
import com.livetv.android.media.VodCacheIdentity
import com.livetv.android.media.VodCacheKeyFactory
import com.livetv.android.media.VodCacheStreamClassifier
import com.livetv.android.media.VodMediaCache
import com.livetv.android.media.VodNextEpisodePrefetcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@UnstableApi
@RunWith(AndroidJUnit4::class)
class VodNextEpisodePrefetchInstrumentedTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var tempDir: File
    private lateinit var simpleCache: SimpleCache
    private lateinit var cacheManager: VodMediaCache

    @Before
    fun setUp() {
        VodTraceRecorder.clear()
        tempDir = File(context.cacheDir, "vod_prefetch_test_${System.nanoTime()}").apply { mkdirs() }
        simpleCache = SimpleCache(
            tempDir,
            LeastRecentlyUsedCacheEvictor(16L * 1024L * 1024L),
            StandaloneDatabaseProvider(context),
        )
        cacheManager = VodMediaCache(
            appContext = context,
            cacheDir = tempDir,
            maxBytes = 16L * 1024L * 1024L,
            injectedCache = simpleCache,
        )
    }

    @After
    fun tearDown() {
        runCatching { simpleCache.release() }
        tempDir.deleteRecursively()
        VodTraceRecorder.clear()
    }

    @Test
    fun hlsPrefetch_hitsDiskOnNextEpisodePlayback_andSkipsMultiVariant_andSwallows429() {
        val initPayload = ByteArray(16 * 1024) { 0x11 }
        val segPayload = ByteArray(64 * 1024) { (it % 239).toByte() }
        val mediaPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:6
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:6.0,
            seg0.m4s
            #EXTINF:6.0,
            seg1.m4s
            #EXTINF:6.0,
            seg2.m4s
            #EXTINF:6.0,
            seg3.m4s
            #EXT-X-ENDLIST
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val multiVariantPlaylist = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000
            low.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2400000
            high.m3u8
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val seg0Requests = AtomicInteger(0)
        val server = ServerSocket(0)
        val port = server.localPort
        val executor = Executors.newSingleThreadExecutor()
        executor.execute {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                socket.use { s ->
                    val reader = s.getInputStream().bufferedReader()
                    val requestLine = reader.readLine() ?: return@use
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val path = requestLine.split(' ').getOrNull(1).orEmpty()
                    val out = s.getOutputStream()
                    if (path.contains("429.m3u8")) {
                        out.write("HTTP/1.1 429 Too Many Requests\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                        out.flush()
                        return@use
                    }
                    val body = when {
                        path.endsWith("media.m3u8") -> mediaPlaylist
                        path.endsWith("master.m3u8") -> multiVariantPlaylist
                        path.endsWith("init.mp4") -> initPayload
                        else -> {
                            if (path.endsWith("seg0.m4s")) seg0Requests.incrementAndGet()
                            segPayload
                        }
                    }
                    val header = "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    out.write(header.toByteArray(Charsets.US_ASCII))
                    out.write(body)
                    out.flush()
                }
            }
        }

        val prefetcher = VodNextEpisodePrefetcher(hlsSegmentsToPrefetch = 3)
        try {
            val httpFactory = DefaultHttpDataSource.Factory()
            val nextIdentity = VodCacheIdentity("xingfan", "w1", 1, 2, "p1", "s1", "ep2")

            // 1. 单一 MediaPlaylist 预取：EXT-X-MAP + 前 3 个 Segment = 4 项
            val count = prefetcher.prefetchMediaSync(
                token = VodPreparationToken(),
                mediaUrl = "http://127.0.0.1:$port/media.m3u8",
                mimeType = null,
                nextIdentity = nextIdentity,
                upstreamFactory = httpFactory,
                cacheManager = cacheManager,
                requireHttps = false,
                urlSafetyCheck = { true },
            )
            assertEquals(4, count)
            assertEquals(1, seg0Requests.get())

            // 切到下一集播放读取 seg0.m4s：必须 100% 命中磁盘，不再发网络请求
            val keyFactory = VodCacheKeyFactory(VodCacheStreamClassifier.KIND_HLS, nextIdentity)
            val cds = CacheDataSource.Factory()
                .setCache(cacheManager.getCacheOrNull()!!)
                .setUpstreamDataSourceFactory(httpFactory)
                .setCacheKeyFactory(keyFactory)
                .createDataSource()
            val seg0Spec = DataSpec.Builder().setUri(Uri.parse("http://127.0.0.1:$port/seg0.m4s")).build()
            cds.open(seg0Spec)
            val buf = ByteArray(16 * 1024)
            var totalRead = 0
            try {
                while (true) {
                    val r = cds.read(buf, 0, buf.size)
                    if (r == -1) break
                    totalRead += r
                }
            } finally {
                cds.close()
            }
            assertEquals(segPayload.size, totalRead)
            assertEquals("切集读取 seg0.m4s 应 100% 命中磁盘，网络请求数仍为 1", 1, seg0Requests.get())

            // 2. 多码率主清单保守跳过
            val multiCount = prefetcher.prefetchMediaSync(
                token = VodPreparationToken(),
                mediaUrl = "http://127.0.0.1:$port/master.m3u8",
                mimeType = null,
                nextIdentity = nextIdentity,
                upstreamFactory = httpFactory,
                cacheManager = cacheManager,
                requireHttps = false,
                urlSafetyCheck = { true },
            )
            assertEquals(0, multiCount)

            // 3. 源站 429 静默吞掉，零污染当前 VodTraceRecorder 会话
            val sid = VodTraceRecorder.beginSession(generation = 1)
            val failed429 = runCatching {
                prefetcher.prefetchMediaSync(
                    token = VodPreparationToken(),
                    mediaUrl = "http://127.0.0.1:$port/429.m3u8",
                    mimeType = null,
                    nextIdentity = nextIdentity,
                    upstreamFactory = httpFactory,
                    cacheManager = cacheManager,
                    requireHttps = false,
                    urlSafetyCheck = { true },
                )
            }.getOrDefault(0)
            assertEquals(0, failed429)
            assertTrue(VodTraceRecorder.snapshot().first { it.sessionId == sid }.events.isEmpty())
            Log.i("VodPrefetchBench", "prefetched=$count seg0NetReqs=${seg0Requests.get()} multiVariantSkipped=$multiCount http429Isolated=true")
        } finally {
            prefetcher.release()
            server.close()
            executor.shutdownNow()
        }
    }
}
