package com.livetv.android.media

import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.util.NavigableSet
import java.util.TreeSet
import java.util.concurrent.atomic.AtomicInteger

class VodMediaCacheRangeQueryTest {

    private class CountingRangeCache(
        private val keysSet: Set<String>,
        private val spansByKey: Map<String, List<CacheSpan>> = emptyMap(),
        private val exoLenByKey: Map<String, Long> = emptyMap(),
        private val throwOnKeys: Boolean = false,
    ) : Cache {
        val getKeysCalls = AtomicInteger(0)
        val isCachedCalls = AtomicInteger(0)
        val getMetadataCalls = AtomicInteger(0)
        val getSpansCalls = AtomicInteger(0)

        override fun getUid(): Long = 1L
        override fun release() = Unit
        override fun addListener(key: String, listener: Cache.Listener): NavigableSet<CacheSpan> = TreeSet()
        override fun removeListener(key: String, listener: Cache.Listener) = Unit
        override fun getKeys(): MutableSet<String> {
            getKeysCalls.incrementAndGet()
            if (throwOnKeys) throw IllegalStateException("injected cache error")
            return keysSet.toMutableSet()
        }

        override fun getCachedSpans(key: String): NavigableSet<CacheSpan> {
            getSpansCalls.incrementAndGet()
            return TreeSet<CacheSpan>().apply { addAll(spansByKey[key].orEmpty()) }
        }

        override fun getCacheSpace(): Long = 0L
        override fun startReadWrite(key: String, position: Long, length: Long): CacheSpan = throw UnsupportedOperationException()
        override fun startReadWriteNonBlocking(key: String, position: Long, length: Long): CacheSpan = throw UnsupportedOperationException()
        override fun startFile(key: String, position: Long, length: Long): File = throw UnsupportedOperationException()
        override fun commitFile(file: File, length: Long) = Unit
        override fun releaseHoleSpan(holeSpan: CacheSpan) = Unit
        override fun removeResource(key: String) = Unit
        override fun removeSpan(span: CacheSpan) = Unit

        override fun isCached(key: String, position: Long, length: Long): Boolean {
            isCachedCalls.incrementAndGet()
            val spans = spansByKey[key].orEmpty()
            return spans.any { it.isCached && it.position <= position && (it.position + it.length) >= (position + length) }
        }

        override fun getCachedLength(key: String, position: Long, length: Long): Long = 0L
        override fun getCachedBytes(key: String, position: Long, length: Long): Long = 0L
        override fun applyContentMetadataMutations(key: String, mutations: ContentMetadataMutations) = Unit

        override fun getContentMetadata(key: String): ContentMetadata {
            getMetadataCalls.incrementAndGet()
            val len = exoLenByKey[key]
            return object : ContentMetadata {
                override fun get(name: String, defaultValue: ByteArray?): ByteArray? = defaultValue
                override fun get(name: String, defaultValue: String?): String? = defaultValue
                override fun get(name: String, defaultValue: Long): Long =
                    if (name == ContentMetadata.KEY_CONTENT_LENGTH && len != null) len else defaultValue
                override fun contains(name: String): Boolean =
                    name == ContentMetadata.KEY_CONTENT_LENGTH && len != null
            }
        }
    }

    private fun cachedSpan(key: String, pos: Long, len: Long): CacheSpan =
        CacheSpan(key, pos, len, 1_000L, File("/tmp/fake-$key-$pos"))

    private fun holeSpan(key: String, pos: Long, len: Long): CacheSpan =
        CacheSpan(key, pos, len, -1L, null)

    @Test
    fun hls_query_prefilters_missing_keys_and_merges_adjacent_segments() {
        val fake = CountingRangeCache(
            keysSet = setOf("k1", "k2", "k_partial", "k_byterange"),
            exoLenByKey = mapOf("k1" to 1000L, "k2" to 1000L, "k_partial" to 1000L),
            spansByKey = mapOf(
                "k1" to listOf(cachedSpan("k1", 0L, 1000L)),
                "k2" to listOf(cachedSpan("k2", 0L, 1000L)),
                "k_partial" to listOf(cachedSpan("k_partial", 0L, 400L)), // 半截分片不应命中
                "k_byterange" to listOf(cachedSpan("k_byterange", 500L, 300L)),
            ),
        )
        val manager = VodMediaCache(appContext = null, cacheDir = File("/tmp"), maxBytes = 1024L, injectedCache = fake)
        val queries = listOf(
            VodCachedSegmentQuery("k_missing_1", 0L, 5000L),
            VodCachedSegmentQuery("k_missing_2", 5000L, 10000L),
            VodCachedSegmentQuery("k1", 10000L, 15000L),
            VodCachedSegmentQuery("k2", 15080L, 20000L), // 80ms 微缝应合并
            VodCachedSegmentQuery("k_partial", 20000L, 25000L),
            VodCachedSegmentQuery("k_byterange", 30000L, 35000L, byteRangeOffset = 500L, byteRangeLength = 300L),
        )

        val result = manager.queryCachedSegmentIntervals(queries)
        assertEquals(listOf(10000L..20000L, 30000L..35000L), result)
        assertEquals("仅加一次锁抓取 keys", 1, fake.getKeysCalls.get())
        // 4 个在 presentKeys 中的分片（k1, k2, k_partial, k_byterange）触发 isCached；2 个缺失分片 0 次查询
        assertEquals(4, fake.isCachedCalls.get())
    }

    @Test
    fun progressive_query_maps_spans_by_exo_len_and_returns_empty_when_exo_len_missing() {
        val fake = CountingRangeCache(
            keysSet = setOf("prog_ok", "prog_nolen"),
            exoLenByKey = mapOf("prog_ok" to 1000L),
            spansByKey = mapOf(
                "prog_ok" to listOf(
                    cachedSpan("prog_ok", 0L, 250L),
                    holeSpan("prog_ok", 250L, 250L), // 未落盘 hole 忽略
                    cachedSpan("prog_ok", 500L, 300L),
                ),
                "prog_nolen" to listOf(cachedSpan("prog_nolen", 0L, 250L)),
            ),
        )
        val manager = VodMediaCache(appContext = null, cacheDir = File("/tmp"), maxBytes = 1024L, injectedCache = fake)

        val fractions = manager.queryProgressiveCachedFractions("prog_ok")
        assertArrayEquals(floatArrayOf(0.0f, 0.25f, 0.5f, 0.8f), fractions, 0.001f)
        assertEquals(0, manager.queryProgressiveCachedFractions("prog_nolen").size)
    }

    @Test
    fun cache_exception_degrades_safely_to_empty() {
        val broken = CountingRangeCache(keysSet = emptySet(), throwOnKeys = true)
        val manager = VodMediaCache(appContext = null, cacheDir = File("/tmp"), maxBytes = 1024L, injectedCache = broken)
        assertEquals(emptyList<LongRange>(), manager.queryCachedSegmentIntervals(listOf(VodCachedSegmentQuery("k1", 0L, 1000L))))
    }
}
