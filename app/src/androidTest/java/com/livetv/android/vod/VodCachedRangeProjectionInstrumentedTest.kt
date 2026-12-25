package com.livetv.android.vod

import android.util.Log
import androidx.media3.common.C
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.livetv.android.media.HlsSegmentDescriptor
import com.livetv.android.media.MetadataSanitizingCache
import com.livetv.android.media.VodCacheIdentity
import com.livetv.android.media.VodCacheKeyFactory
import com.livetv.android.media.VodCacheProjectionContext
import com.livetv.android.media.VodCacheProjectionSnapshot
import com.livetv.android.media.VodCacheStreamClassifier
import com.livetv.android.media.VodCachedRangeProjector
import com.livetv.android.media.VodMediaCache
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase C 真机压测：真实 SimpleCache + StandaloneDatabaseProvider + MetadataSanitizingCache
 * 下 645 个 HLS 分片（含普通分片与 EXT-X-BYTERANGE）稀疏缓存投影准确性、零重复 SHA-256 与冷/热耗时实测。
 */
@RunWith(AndroidJUnit4::class)
class VodCachedRangeProjectionInstrumentedTest {

    private lateinit var cacheDir: File
    private lateinit var rawCache: SimpleCache
    private lateinit var mediaCache: VodMediaCache

    private val identity = VodCacheIdentity(
        siteKey = "xingfan",
        workId = "work-645",
        seasonNumber = 1,
        episodeNumber = 1,
        providerId = "prov-1",
        sourceId = "src-1",
        episodeId = "ep-1",
    )

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        cacheDir = File(ctx.cacheDir, "vod_proj_bench_${UUID.randomUUID()}").apply { mkdirs() }
        val db = StandaloneDatabaseProvider(ctx)
        rawCache = SimpleCache(cacheDir, LeastRecentlyUsedCacheEvictor(32L * 1024L * 1024L), db)
        mediaCache = VodMediaCache(
            appContext = ctx,
            cacheDir = cacheDir,
            maxBytes = 32L * 1024L * 1024L,
            injectedCache = MetadataSanitizingCache(rawCache),
        )
    }

    @After
    fun tearDown() {
        runCatching { rawCache.release() }
        cacheDir.deleteRecursively()
    }

    private fun writeFullSegment(key: String, sizeBytes: Int) {
        val hole = rawCache.startReadWrite(key, 0L, sizeBytes.toLong())
        try {
            val file = rawCache.startFile(key, 0L, sizeBytes.toLong())
            file.writeBytes(ByteArray(sizeBytes) { 0x5A })
            rawCache.commitFile(file, sizeBytes.toLong())
            val mutations = ContentMetadataMutations()
            ContentMetadataMutations.setContentLength(mutations, sizeBytes.toLong())
            rawCache.applyContentMetadataMutations(key, mutations)
        } finally {
            rawCache.releaseHoleSpan(hole)
        }
    }

    private fun writeByteRangeSegment(key: String, offset: Long, length: Int) {
        val hole = rawCache.startReadWrite(key, offset, length.toLong())
        try {
            val file = rawCache.startFile(key, offset, length.toLong())
            file.writeBytes(ByteArray(length) { 0x3C })
            rawCache.commitFile(file, length.toLong())
        } finally {
            rawCache.releaseHoleSpan(hole)
        }
    }

    @Test
    fun benchmark_645_hls_segments_projection_accuracy_key_reuse_and_latency() {
        val totalSegments = 645
        val segDurationMs = 4_000L
        val totalDurationMs = totalSegments * segDurationMs

        // 构造 645 个分片，稀疏写入 45 个（3 组连续区间：0..14、200..214、500..514，其中 500..514 为 EXT-X-BYTERANGE）
        val cachedIndices = (0..14).toSet() + (200..214).toSet() + (500..514).toSet()
        val descriptors = ArrayList<HlsSegmentDescriptor>(totalSegments)
        for (i in 0 until totalSegments) {
            val isByteRange = i in 500..514
            val uri = if (isByteRange) {
                "https://cdn.example.test/vod/muxed.mp4?token=sig_$i"
            } else {
                "https://cdn.example.test/vod/seg_$i.ts?token=sig_$i"
            }
            val brOffset = if (isByteRange) (i - 500) * 1024L else 0L
            val brLen = if (isByteRange) 1024L else C.LENGTH_UNSET.toLong()
            descriptors.add(
                HlsSegmentDescriptor(
                    resolvedUri = uri,
                    startMs = i * segDurationMs,
                    endMs = (i + 1) * segDurationMs,
                    byteRangeOffset = brOffset,
                    byteRangeLength = brLen,
                ),
            )
            if (i in cachedIndices) {
                val key = VodCacheKeyFactory.computeKey(VodCacheStreamClassifier.KIND_HLS, identity, uri)
                if (isByteRange) {
                    writeByteRangeSegment(key, brOffset, 1024)
                } else {
                    writeFullSegment(key, 512)
                }
            }
        }

        val keyBuildCalls = AtomicInteger(0)
        val projector = VodCachedRangeProjector { kind, id, uri ->
            keyBuildCalls.incrementAndGet()
            VodCacheKeyFactory.computeKey(kind, id, uri)
        }
        val manifestToken = Any()
        val snapshot = VodCacheProjectionSnapshot(
            context = VodCacheProjectionContext(
                identity = identity,
                streamKind = VodCacheStreamClassifier.KIND_HLS,
                progressiveCacheKey = null,
                isFallbackUsed = false,
                isLive = false,
            ),
            durationMs = totalDurationMs,
            hlsSegmentsOverride = descriptors,
            manifestToken = manifestToken,
        )

        // 5 次冷算（每次清空 Key 缓存）
        val coldMs = LongArray(5)
        var lastResult = FloatArray(0)
        for (round in 0 until 5) {
            projector.clearCachedManifestKeys()
            val t0 = System.nanoTime()
            lastResult = projector.project(snapshot, mediaCache)
            coldMs[round] = (System.nanoTime() - t0) / 1_000_000L
        }
        assertEquals("每次冷算 645 次建 Key，5 次共 3225", 645 * 5, keyBuildCalls.get())

        // 5 次热刷（复用同一 manifestToken，0 次重复 SHA-256）
        val hotMs = LongArray(5)
        for (round in 0 until 5) {
            val t0 = System.nanoTime()
            lastResult = projector.project(snapshot, mediaCache)
            hotMs[round] = (System.nanoTime() - t0) / 1_000_000L
        }
        assertEquals("热刷期间不得重复建 Key", 645 * 5, keyBuildCalls.get())

        // 校验合并后的 3 段归一化区间：[0..15/645], [200..215/645], [500..515/645]
        assertEquals("应合并为 3 段（6 个浮点值）", 6, lastResult.size)
        assertEquals(0f, lastResult[0], 0.002f)
        assertEquals(15f / 645f, lastResult[1], 0.002f)
        assertEquals(200f / 645f, lastResult[2], 0.002f)
        assertEquals(215f / 645f, lastResult[3], 0.002f)
        assertEquals(500f / 645f, lastResult[4], 0.002f)
        assertEquals(515f / 645f, lastResult[5], 0.002f)

        coldMs.sort()
        hotMs.sort()
        val summary = "VOD_CACHE_BENCH_645 cold_median=${coldMs[2]}ms cold_p95=${coldMs[4]}ms " +
            "hot_median=${hotMs[2]}ms hot_p95=${hotMs[4]}ms"
        Log.i("VodCacheBench", summary)
        println(summary)
        assertTrue("热刷中位数应在合理范围内: $summary", hotMs[2] < 200L)
    }
}
