package com.livetv.android.vod

import android.net.Uri
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.livetv.android.domain.vod.VodTraceRecorder
import com.livetv.android.media.MetadataSanitizingCache
import com.livetv.android.media.VodMediaCache
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.Executors

@UnstableApi
@RunWith(AndroidJUnit4::class)
class VodCacheHitRateAndWarmUpInstrumentedTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var tempDir: File
    private lateinit var simpleCache: SimpleCache

    @Before
    fun setUp() {
        VodTraceRecorder.clear()
        tempDir = File(context.cacheDir, "vod_hitrate_test_${System.nanoTime()}").apply { mkdirs() }
        simpleCache = SimpleCache(
            tempDir,
            LeastRecentlyUsedCacheEvictor(16L * 1024L * 1024L),
            StandaloneDatabaseProvider(context),
        )
    }

    @After
    fun tearDown() {
        runCatching { simpleCache.release() }
        tempDir.deleteRecursively()
        VodTraceRecorder.clear()
    }

    @Test
    fun warmUpAsync_isIdempotentAndRecordsDurationMs() {
        VodMediaCache.resetWarmUpForTesting()
        val first = VodMediaCache.warmUpAsync(context)
        val second = VodMediaCache.warmUpAsync(context)
        assertTrue("首次调用 warmUpAsync 应返回 true", first)
        assertFalse("重复调用 warmUpAsync 应去重返回 false", second)

        val deadline = System.currentTimeMillis() + 5_000L
        while (VodMediaCache.lastWarmUpDurationMs() < 0L && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L)
        }
        val durationMs = VodMediaCache.lastWarmUpDurationMs()
        Log.i("VodCacheBench", "warmUpAsync durationMs=$durationMs")
        assertTrue("warmUpAsync 应记录非负耗时，实际=$durationMs", durationMs >= 0L)
    }

    @Test
    fun coldReadThenHotReplay_recordsAccurateHitRates() {
        val payload = ByteArray(256 * 1024) { (it % 251).toByte() }
        val server = ServerSocket(0)
        val port = server.localPort
        val executor = Executors.newSingleThreadExecutor()
        executor.execute {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                socket.use { s ->
                    val reader = s.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = s.getOutputStream()
                    val header = "HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                    out.write(header.toByteArray(Charsets.US_ASCII))
                    out.write(payload)
                    out.flush()
                }
            }
        }
        try {
            val sanitizingCache = MetadataSanitizingCache(simpleCache)
            val httpFactory = DefaultHttpDataSource.Factory()
            val url = Uri.parse("http://127.0.0.1:$port/seg0.ts")
            val cacheKey = "vod:v1:hls:xingfan:hitrate_seg0"

            fun readOnce(sessionId: String, generation: Int) {
                VodTraceRecorder.registerCacheMetricsGeneration(sessionId, generation)
                val transferListener = object : TransferListener {
                    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
                    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
                    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
                        if (isNetwork && bytesTransferred > 0) {
                            VodTraceRecorder.recordCacheBytes(sessionId, generation, networkMediaBytesDelta = bytesTransferred.toLong())
                        }
                    }
                    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
                }
                val upstreamFactory = DataSource.Factory {
                    httpFactory.createDataSource().apply { addTransferListener(transferListener) }
                }
                val cds = CacheDataSource.Factory()
                    .setCache(sanitizingCache)
                    .setUpstreamDataSourceFactory(upstreamFactory)
                    .setEventListener(
                        object : CacheDataSource.EventListener {
                            override fun onCachedBytesRead(cacheSizeBytes: Long, cachedBytesRead: Long) {
                                if (cachedBytesRead > 0L) {
                                    VodTraceRecorder.recordCacheBytes(sessionId, generation, cachedBytesDelta = cachedBytesRead)
                                }
                            }
                            override fun onCacheIgnored(reason: Int) {
                                VodTraceRecorder.recordCacheIgnored(
                                    sessionId,
                                    generation,
                                    isUnsetLength = reason == CacheDataSource.CACHE_IGNORED_REASON_UNSET_LENGTH,
                                )
                            }
                        },
                    )
                    .createDataSource()
                val spec = DataSpec.Builder().setUri(url).setKey(cacheKey).build()
                val buf = ByteArray(16 * 1024)
                cds.open(spec)
                try {
                    while (cds.read(buf, 0, buf.size) != -1) {
                        // consume
                    }
                } finally {
                    cds.close()
                }
            }

            // 1. 冷播：0% 磁盘命中，100% 网络拉流
            val coldSid = VodTraceRecorder.beginSession(generation = 1)
            readOnce(coldSid, 1)
            val coldMetrics = VodTraceRecorder.snapshot().first { it.sessionId == coldSid }.cacheMetrics
            Log.i("VodCacheBench", "COLD cached=${coldMetrics.cachedBytes} net=${coldMetrics.networkMediaBytes} rate=${coldMetrics.hitRatePercent}%")
            assertEquals(0L, coldMetrics.cachedBytes)
            assertEquals(payload.size.toLong(), coldMetrics.networkMediaBytes)
            assertEquals(0, coldMetrics.hitRatePercent)

            // 2. 热播回放：100% 磁盘命中，0 字节网络拉流
            val hotSid = VodTraceRecorder.beginSession(generation = 1)
            readOnce(hotSid, 1)
            val hotMetrics = VodTraceRecorder.snapshot().first { it.sessionId == hotSid }.cacheMetrics
            Log.i("VodCacheBench", "HOT cached=${hotMetrics.cachedBytes} net=${hotMetrics.networkMediaBytes} rate=${hotMetrics.hitRatePercent}%")
            assertEquals(payload.size.toLong(), hotMetrics.cachedBytes)
            assertEquals(0L, hotMetrics.networkMediaBytes)
            assertEquals(100, hotMetrics.hitRatePercent)
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }
}
