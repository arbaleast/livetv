package com.livetv.android.media

import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import com.livetv.android.ui.shared.PlayerUiPreferenceBackend
import com.livetv.android.ui.shared.PlayerUiPreferenceStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.NavigableSet
import java.util.TreeSet

class VodMediaCacheManagementTest {

    private class FakeManagedCache(
        initialSpans: Map<String, List<CacheSpan>>,
    ) : Cache {
        val spansByKey: MutableMap<String, MutableList<CacheSpan>> =
            initialSpans.mapValues { it.value.toMutableList() }.toMutableMap()
        val removedOrder = mutableListOf<String>()
        var released = false

        override fun getUid(): Long = 1L
        override fun release() { released = true }
        override fun addListener(key: String, listener: Cache.Listener): NavigableSet<CacheSpan> = TreeSet()
        override fun removeListener(key: String, listener: Cache.Listener) = Unit
        override fun getCachedSpans(key: String): NavigableSet<CacheSpan> =
            TreeSet<CacheSpan>().apply { addAll(spansByKey[key].orEmpty()) }
        override fun getKeys(): MutableSet<String> = spansByKey.keys.toMutableSet()
        override fun getCacheSpace(): Long =
            spansByKey.values.flatten().filter { it.isCached }.sumOf { it.length }
        override fun startReadWrite(key: String, position: Long, length: Long): CacheSpan = throw UnsupportedOperationException()
        override fun startReadWriteNonBlocking(key: String, position: Long, length: Long): CacheSpan = throw UnsupportedOperationException()
        override fun startFile(key: String, position: Long, length: Long): File = throw UnsupportedOperationException()
        override fun commitFile(file: File, length: Long) = Unit
        override fun releaseHoleSpan(holeSpan: CacheSpan) = Unit
        override fun removeResource(key: String) {
            removedOrder += key
            spansByKey.remove(key)
        }
        override fun removeSpan(span: CacheSpan) = Unit
        override fun isCached(key: String, position: Long, length: Long): Boolean = false
        override fun getCachedLength(key: String, position: Long, length: Long): Long = 0L
        override fun getCachedBytes(key: String, position: Long, length: Long): Long = 0L
        override fun applyContentMetadataMutations(key: String, mutations: ContentMetadataMutations) = Unit
        override fun getContentMetadata(key: String): ContentMetadata = object : ContentMetadata {
            override fun get(name: String, defaultValue: ByteArray?): ByteArray? = defaultValue
            override fun get(name: String, defaultValue: String?): String? = defaultValue
            override fun get(name: String, defaultValue: Long): Long = defaultValue
            override fun contains(name: String): Boolean = false
        }
    }

    private fun span(key: String, len: Long, touchMs: Long): CacheSpan =
        CacheSpan(key, 0L, len, touchMs, File("/tmp/fake-$key"))

    @Test
    fun breakdown_aggregates_by_siteKey_with_unknown_fallback_and_exact_identity() {
        val kXingfanActive = "vod:v1:hls:xingfan:aaa"
        val kXingfanIdle = "vod:v1:hls:xingfan:bbb"
        val kIkanbot = "vod:v1:prog:ikanbot:ccc"
        val kLegacy = "legacy_malformed_key"
        val fake = FakeManagedCache(
            mapOf(
                kXingfanActive to listOf(span(kXingfanActive, 1000L, 500L)),
                kXingfanIdle to listOf(span(kXingfanIdle, 2000L, 400L)),
                kIkanbot to listOf(span(kIkanbot, 1500L, 300L)),
                kLegacy to listOf(span(kLegacy, 500L, 200L)),
            ),
        )
        val cache = VodMediaCache(null, File("/tmp"), maxBytes = 10_000L, injectedCache = fake)
        val sid = cache.registerActiveSession()
        cache.recordActiveKey(sid, kXingfanActive)

        val snap = cache.queryBreakdownSnapshot()
        assertEquals(5000L, snap.totalBytes)
        assertEquals(1000L, snap.activeBytes)
        assertEquals(4000L, snap.reclaimableBytes)
        assertEquals(snap.totalBytes, snap.activeBytes + snap.reclaimableBytes)
        assertEquals(3, snap.sources.size)
        assertEquals("xingfan", snap.sources[0].siteKey)
        assertEquals(3000L, snap.sources[0].totalBytes)
        assertEquals(1000L, snap.sources[0].activeBytes)
        assertEquals(2000L, snap.sources[0].reclaimableBytes)
        assertEquals("ikanbot", snap.sources[1].siteKey)
        assertEquals("unknown", snap.sources[2].siteKey)
        assertEquals("其他来源", snap.sources[2].displayName)
    }

    @Test
    fun clearUnusedResourcesBySource_only_removes_inactive_keys_of_target_source() {
        val kXingfanActive = "vod:v1:hls:xingfan:aaa"
        val kXingfanIdle = "vod:v1:hls:xingfan:bbb"
        val kIkanbot = "vod:v1:prog:ikanbot:ccc"
        val fake = FakeManagedCache(
            mapOf(
                kXingfanActive to listOf(span(kXingfanActive, 1000L, 500L)),
                kXingfanIdle to listOf(span(kXingfanIdle, 2000L, 400L)),
                kIkanbot to listOf(span(kIkanbot, 1500L, 300L)),
            ),
        )
        val cache = VodMediaCache(null, File("/tmp"), maxBytes = 10_000L, injectedCache = fake)
        val sid = cache.registerActiveSession()
        cache.recordActiveKey(sid, kXingfanActive)

        val freed = cache.clearUnusedResourcesBySource("xingfan")
        assertEquals(2000L, freed)
        assertEquals(listOf(kXingfanIdle), fake.removedOrder)
        assertTrue(kXingfanActive in fake.spansByKey)
        assertTrue(kIkanbot in fake.spansByKey)
    }

    @Test
    fun trimUnusedResourcesToMaxBytes_evicts_lru_without_releasing_cache_or_touching_active() {
        val kActiveOld = "vod:v1:hls:xingfan:active"
        val kOldest = "vod:v1:hls:ikanbot:old"
        val kMiddle = "vod:v1:hls:ncat22:mid"
        val kNewest = "vod:v1:hls:xingfan:new"
        val fake = FakeManagedCache(
            mapOf(
                kActiveOld to listOf(span(kActiveOld, 1000L, 10L)),
                kOldest to listOf(span(kOldest, 1000L, 20L)),
                kMiddle to listOf(span(kMiddle, 1000L, 30L)),
                kNewest to listOf(span(kNewest, 1000L, 40L)),
            ),
        )
        val cache = VodMediaCache(null, File("/tmp"), maxBytes = 4000L, injectedCache = fake)
        val sid = cache.registerActiveSession()
        cache.recordActiveKey(sid, kActiveOld)

        val freed = cache.trimUnusedResourcesToMaxBytes(newMaxBytes = 2000L)
        assertEquals(2000L, freed)
        assertFalse("严禁 release 活跃 SimpleCache", fake.released)
        assertEquals(listOf(kOldest, kMiddle), fake.removedOrder)
        assertTrue(kActiveOld in fake.spansByKey)
        assertTrue(kNewest in fake.spansByKey)
    }

    @Test
    fun preferences_vod_cache_quota_validates_four_tiers_and_falls_back_to_384_mib() {
        val map = mutableMapOf<String, String>()
        val store = PlayerUiPreferenceStore(
            object : PlayerUiPreferenceBackend {
                override fun getString(key: String, defaultValue: String?): String? = map[key] ?: defaultValue
                override fun putString(key: String, value: String) { map[key] = value }
                override fun getStringSet(key: String, defaultValue: Set<String>): Set<String> = defaultValue
                override fun putStringSet(key: String, value: Set<String>) = Unit
                override fun getBoolean(key: String, defaultValue: Boolean): Boolean = defaultValue
                override fun putBoolean(key: String, value: Boolean) = Unit
            },
        )
        assertEquals(PlayerUiPreferenceStore.QUOTA_384_MIB, store.getVodMediaCacheMaxBytes())
        store.setVodMediaCacheMaxBytes(PlayerUiPreferenceStore.QUOTA_1_GIB)
        assertEquals(PlayerUiPreferenceStore.QUOTA_1_GIB, store.getVodMediaCacheMaxBytes())
        // 非法值回落默认 384 MiB
        map[PlayerUiPreferenceStore.KEY_VOD_MEDIA_CACHE_MAX_BYTES] = "12345"
        assertEquals(PlayerUiPreferenceStore.QUOTA_384_MIB, store.getVodMediaCacheMaxBytes())
    }
}
