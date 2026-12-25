package com.livetv.android.data.cache

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class AppCacheManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun overview_and_clearAllReclaimable_strictly_preserve_excluded_files_and_tmp() {
        val cacheDir = tempFolder.newFolder("cache")
        val filesDir = tempFolder.newFolder("files")

        // 可回收缓存文件
        val posterFile = File(File(cacheDir, "vod_posters").apply { mkdirs() }, "p1.jpg").apply { writeBytes(ByteArray(100)) }
        val heroFile = File(File(cacheDir, "hero_frames").apply { mkdirs() }, "h1.jpg").apply { writeBytes(ByteArray(200)) }
        val heroTmp = File(File(cacheDir, "hero_frames"), "writing.tmp").apply { writeBytes(ByteArray(50)) }
        val snapFile = File(File(cacheDir, "vod_snapshots").apply { mkdirs() }, "s1.json").apply { writeBytes(ByteArray(300)) }
        val metaFile = File(File(filesDir, "vod_metadata").apply { mkdirs() }, "m1.json").apply { writeBytes(ByteArray(400)) }

        // 硬排除文件（严禁计入统计，严禁清理）
        val updateApk = File(File(cacheDir, "updates").apply { mkdirs() }, "update-999.apk").apply { writeBytes(ByteArray(5000)) }
        val updateTmp = File(File(cacheDir, "updates"), "downloading.tmp").apply { writeBytes(ByteArray(2000)) }
        val loadingCopy = File(filesDir, "loading_copy_cache.json").apply { writeBytes(ByteArray(120)) }
        val qualityStore = File(filesDir, "vod_source_quality_v1.txt").apply { writeBytes(ByteArray(150)) }
        val perfLog = File(filesDir, "perf_session_log.txt").apply { writeBytes(ByteArray(180)) }

        val posterMemCleared = AtomicInteger(0)
        val heroMemCleared = AtomicInteger(0)
        val manager = AppCacheManager(
            cacheDir = cacheDir,
            filesDir = filesDir,
            vodMediaCacheProvider = { null },
            onClearPosterMemory = { posterMemCleared.incrementAndGet() },
            onClearHeroMemory = { heroMemCleared.incrementAndGet() },
        )

        val overview = manager.queryOverviewSnapshot()
        assertEquals(300L, overview.posterAndHeroBytes) // 100 + 200（不含 writing.tmp）
        assertEquals(700L, overview.catalogAndMetadataBytes) // 300 + 400
        assertEquals(1000L, overview.totalBytes)
        assertEquals(1000L, overview.reclaimableBytes)

        val cleared = manager.clearAllReclaimable()
        assertEquals(1000L, cleared)
        assertEquals(1, posterMemCleared.get())
        assertEquals(1, heroMemCleared.get())

        // 可回收缓存已清空
        assertFalse(posterFile.exists())
        assertFalse(heroFile.exists())
        assertFalse(snapFile.exists())
        assertFalse(metaFile.exists())

        // 硬排除文件与 .tmp 100% 原样保留
        assertTrue(heroTmp.exists())
        assertTrue(updateApk.exists())
        assertTrue(updateTmp.exists())
        assertTrue(loadingCopy.exists())
        assertTrue(qualityStore.exists())
        assertTrue(perfLog.exists())
    }

    @Test
    fun computeSegmentFractions_handles_zero_single_and_tiny_nonzero_floor() {
        val allZero = AppCacheManager.computeSegmentFractions(listOf(0L, 0L, 0L))
        assertEquals(0f, allZero.sum(), 0.0001f)

        val single = AppCacheManager.computeSegmentFractions(listOf(100L, 0L, 0L))
        assertEquals(1f, single[0], 0.0001f)
        assertEquals(0f, single[1], 0.0001f)

        val tiny = AppCacheManager.computeSegmentFractions(listOf(10_000L, 1L, 1L), minVisibleFraction = 0.04f)
        assertTrue(tiny[1] >= 0.0399f)
        assertTrue(tiny[2] >= 0.0399f)
        assertEquals(1f, tiny.sum(), 0.0001f)
    }
}
