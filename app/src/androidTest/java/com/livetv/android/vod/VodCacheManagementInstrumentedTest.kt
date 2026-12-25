package com.livetv.android.vod

import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.livetv.android.data.cache.AppCacheManager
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
import java.util.UUID

/**
 * Phase 3 真机实盘验证：真实 SimpleCache + StandaloneDatabaseProvider + MetadataSanitizingCache
 * 下的按来源统计、单来源清理、运行期 LRU 裁切与 AppCacheManager 硬排除清单保护。
 */
@RunWith(AndroidJUnit4::class)
class VodCacheManagementInstrumentedTest {

    private lateinit var rootTempDir: File
    private lateinit var cacheDir: File
    private lateinit var rawCache: SimpleCache
    private lateinit var mediaCache: VodMediaCache

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        rootTempDir = File(ctx.cacheDir, "vod_mgmt_test_${UUID.randomUUID()}").apply { mkdirs() }
        cacheDir = File(rootTempDir, "vod_media_cache").apply { mkdirs() }
        val db = StandaloneDatabaseProvider(ctx)
        rawCache = SimpleCache(cacheDir, LeastRecentlyUsedCacheEvictor(16L * 1024L * 1024L), db)
        mediaCache = VodMediaCache(
            appContext = ctx,
            cacheDir = cacheDir,
            maxBytes = 16L * 1024L * 1024L,
            injectedCache = MetadataSanitizingCache(rawCache),
        )
    }

    @After
    fun tearDown() {
        runCatching { rawCache.release() }
        rootTempDir.deleteRecursively()
    }

    private fun writeKey(key: String, sizeBytes: Int) {
        val hole = rawCache.startReadWrite(key, 0L, sizeBytes.toLong())
        try {
            val file = rawCache.startFile(key, 0L, sizeBytes.toLong())
            file.writeBytes(ByteArray(sizeBytes) { 0x42 })
            rawCache.commitFile(file, sizeBytes.toLong())
            val mutations = ContentMetadataMutations()
            ContentMetadataMutations.setContentLength(mutations, sizeBytes.toLong())
            rawCache.applyContentMetadataMutations(key, mutations)
        } finally {
            rawCache.releaseHoleSpan(hole)
        }
    }

    @Test
    fun real_simple_cache_breakdown_per_source_clear_and_lru_trim() {
        val kXingfanActive = "vod:v1:hls:xingfan:a1"
        val kXingfanIdle = "vod:v1:hls:xingfan:a2"
        val kIkanbotOld = "vod:v1:prog:ikanbot:b1"
        val kFallback = "legacy_key_no_prefix"

        writeKey(kXingfanActive, 2048)
        Thread.sleep(15)
        writeKey(kIkanbotOld, 4096)
        Thread.sleep(15)
        writeKey(kXingfanIdle, 3072)
        Thread.sleep(15)
        writeKey(kFallback, 1024)

        val sid = mediaCache.registerActiveSession()
        mediaCache.recordActiveKey(sid, kXingfanActive)

        val snap = mediaCache.queryBreakdownSnapshot()
        assertEquals(2048L + 4096L + 3072L + 1024L, snap.totalBytes)
        assertEquals(2048L, snap.activeBytes)
        assertEquals(4096L + 3072L + 1024L, snap.reclaimableBytes)
        assertEquals(snap.totalBytes, snap.activeBytes + snap.reclaimableBytes)
        assertEquals(3, snap.sources.size)

        // 按单来源清理 xingfan：仅清非活跃 kXingfanIdle，保留 kXingfanActive 与 ikanbot
        val freedXingfan = mediaCache.clearUnusedResourcesBySource("xingfan")
        assertEquals(3072L, freedXingfan)
        assertTrue(rawCache.keys.contains(kXingfanActive))
        assertFalse(rawCache.keys.contains(kXingfanIdle))
        assertTrue(rawCache.keys.contains(kIkanbotOld))

        // 运行期 LRU 裁切到 4096B：当前剩 2048(active) + 4096(ikanbot, older) + 1024(fallback, newer) = 7168
        // 应先淘汰最久未访问的 kIkanbotOld(4096)，剩余 3072 <= 4096，且不释放 SimpleCache
        val trimmed = mediaCache.trimUnusedResourcesToMaxBytes(4096L)
        assertEquals(4096L, trimmed)
        assertFalse(rawCache.keys.contains(kIkanbotOld))
        assertTrue(rawCache.keys.contains(kXingfanActive))
        assertTrue(rawCache.keys.contains(kFallback))
    }

    @Test
    fun app_cache_manager_clears_reclaimable_and_preserves_all_excluded_files() {
        val simCache = File(rootTempDir, "sim_cache").apply { mkdirs() }
        val simFiles = File(rootTempDir, "sim_files").apply { mkdirs() }

        val poster = File(File(simCache, "vod_posters").apply { mkdirs() }, "p.jpg").apply { writeBytes(ByteArray(128)) }
        val hero = File(File(simCache, "hero_frames").apply { mkdirs() }, "h.jpg").apply { writeBytes(ByteArray(256)) }
        val heroTmp = File(File(simCache, "hero_frames"), "inprogress.tmp").apply { writeBytes(ByteArray(64)) }
        val snap = File(File(simCache, "vod_snapshots").apply { mkdirs() }, "s.json").apply { writeBytes(ByteArray(128)) }
        val meta = File(File(simFiles, "vod_metadata").apply { mkdirs() }, "m.json").apply { writeBytes(ByteArray(256)) }

        val updateApk = File(File(simCache, "updates").apply { mkdirs() }, "update-100.apk").apply { writeBytes(ByteArray(1024)) }
        val updateTmp = File(File(simCache, "updates"), "update-100.apk.tmp").apply { writeBytes(ByteArray(512)) }
        val loadingCopy = File(simFiles, "loading_copy_cache.json").apply { writeBytes(ByteArray(64)) }
        val quality = File(simFiles, "vod_source_quality_v1.txt").apply { writeBytes(ByteArray(64)) }
        val perf = File(simFiles, "perf_session_log.txt").apply { writeBytes(ByteArray(64)) }

        val manager = AppCacheManager(simCache, simFiles, vodMediaCacheProvider = { null })
        val cleared = manager.clearAllReclaimable()
        assertEquals(128L + 256L + 128L + 256L, cleared)

        assertFalse(poster.exists())
        assertFalse(hero.exists())
        assertFalse(snap.exists())
        assertFalse(meta.exists())

        assertTrue(heroTmp.exists())
        assertTrue(updateApk.exists())
        assertTrue(updateTmp.exists())
        assertTrue(loadingCopy.exists())
        assertTrue(quality.exists())
        assertTrue(perf.exists())
    }
}
