package com.livetv.android.media

import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.NavigableSet
import java.util.TreeSet
import java.util.concurrent.atomic.AtomicInteger

class VodCachedRangeProjectorTest {

    private val identity = VodCacheIdentity(
        siteKey = "ikanbot",
        workId = "w1",
        seasonNumber = 1,
        episodeNumber = 1,
        providerId = "p1",
        sourceId = "s1",
        episodeId = "e1",
    )

    private fun simpleCacheWithKey(key: String, len: Long = 1000L): Cache = object : Cache {
        private val span = CacheSpan(key, 0L, len, 1_000L, File("/tmp/fake-$key"))
        override fun getUid(): Long = 1L
        override fun release() = Unit
        override fun addListener(k: String, listener: Cache.Listener): NavigableSet<CacheSpan> = TreeSet()
        override fun removeListener(k: String, listener: Cache.Listener) = Unit
        override fun getCachedSpans(k: String): NavigableSet<CacheSpan> =
            TreeSet<CacheSpan>().apply { if (k == key) add(span) }
        override fun getKeys(): MutableSet<String> = mutableSetOf(key)
        override fun getCacheSpace(): Long = len
        override fun startReadWrite(k: String, position: Long, length: Long): CacheSpan = throw UnsupportedOperationException()
        override fun startReadWriteNonBlocking(k: String, position: Long, length: Long): CacheSpan = throw UnsupportedOperationException()
        override fun startFile(k: String, position: Long, length: Long): File = throw UnsupportedOperationException()
        override fun commitFile(file: File, length: Long) = Unit
        override fun releaseHoleSpan(holeSpan: CacheSpan) = Unit
        override fun removeResource(k: String) = Unit
        override fun removeSpan(span: CacheSpan) = Unit
        override fun isCached(k: String, position: Long, length: Long): Boolean = k == key
        override fun getCachedLength(k: String, position: Long, length: Long): Long = if (k == key) len else 0L
        override fun getCachedBytes(k: String, position: Long, length: Long): Long = if (k == key) len else 0L
        override fun applyContentMetadataMutations(k: String, mutations: ContentMetadataMutations) = Unit
        override fun getContentMetadata(k: String): ContentMetadata = object : ContentMetadata {
            override fun get(name: String, defaultValue: ByteArray?): ByteArray? = defaultValue
            override fun get(name: String, defaultValue: String?): String? = defaultValue
            override fun get(name: String, defaultValue: Long): Long =
                if (k == key && name == ContentMetadata.KEY_CONTENT_LENGTH) len else defaultValue
            override fun contains(name: String): Boolean = k == key && name == ContentMetadata.KEY_CONTENT_LENGTH
        }
    }

    @Test
    fun reuses_manifest_segment_keys_on_same_reference_and_recomputes_on_new_reference() {
        val keyBuildCount = AtomicInteger(0)
        val projector = VodCachedRangeProjector { kind, id, uri ->
            keyBuildCount.incrementAndGet()
            VodCacheKeyFactory.computeKey(kind, id, uri)
        }
        val segUri = "https://cdn.example.test/seg0.ts?token=abc"
        val expectedKey = VodCacheKeyFactory.computeKey(VodCacheStreamClassifier.KIND_HLS, identity, segUri)
        val cache = VodMediaCache(null, File("/tmp"), 1024L, injectedCache = simpleCacheWithKey(expectedKey))

        val tokenA = Any()
        val snapshotA = VodCacheProjectionSnapshot(
            context = VodCacheProjectionContext(identity, VodCacheStreamClassifier.KIND_HLS, null, false, false),
            durationMs = 100_000L,
            hlsSegmentsOverride = listOf(HlsSegmentDescriptor(segUri, 10_000L, 30_000L)),
            manifestToken = tokenA,
        )

        val first = projector.project(snapshotA, cache)
        assertArrayEquals(floatArrayOf(0.1f, 0.3f), first, 0.001f)
        assertEquals(1, keyBuildCount.get())

        // 同一 manifestToken 引用二次刷新：0 次重复 SHA-256
        val second = projector.project(snapshotA, cache)
        assertArrayEquals(floatArrayOf(0.1f, 0.3f), second, 0.001f)
        assertEquals(1, keyBuildCount.get())

        // 更换 manifestToken 引用：重算 Key
        val snapshotB = snapshotA.copy(manifestToken = Any())
        projector.project(snapshotB, cache)
        assertEquals(2, keyBuildCount.get())
    }

    @Test
    fun live_fallback_unknown_and_zero_duration_return_empty() {
        val projector = VodCachedRangeProjector()
        val cache = VodMediaCache(null, File("/tmp"), 1024L, injectedCache = simpleCacheWithKey("k"))
        val baseCtx = VodCacheProjectionContext(identity, VodCacheStreamClassifier.KIND_PROG, "k", false, false)

        assertEquals(0, projector.project(VodCacheProjectionSnapshot(baseCtx.copy(isLive = true), 10_000L), cache).size)
        assertEquals(0, projector.project(VodCacheProjectionSnapshot(baseCtx.copy(isFallbackUsed = true), 10_000L), cache).size)
        assertEquals(0, projector.project(VodCacheProjectionSnapshot(baseCtx.copy(streamKind = null), 10_000L), cache).size)
        assertEquals(0, projector.project(VodCacheProjectionSnapshot(baseCtx, 0L), cache).size)
    }

    @Test
    fun containsFraction_and_mergeFractions_handle_boundaries() {
        val merged = VodCachedRangeProjector.mergeFractions(
            floatArrayOf(0.5f, 0.7f, 0.1f, 0.2f, 0.201f, 0.3f, -0.1f, 0.05f),
        )
        assertArrayEquals(floatArrayOf(0.0f, 0.05f, 0.1f, 0.3f, 0.5f, 0.7f), merged, 0.001f)
        assertTrue(VodCachedRangeProjector.containsFraction(merged, 0.15f))
        assertTrue(VodCachedRangeProjector.containsFraction(merged, 0.301f))
        assertFalse(VodCachedRangeProjector.containsFraction(merged, 0.4f))
    }
}
