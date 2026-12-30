package com.livetv.android.data.vod

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 2 元数据磁盘缓存：三池隔离、池级 LRU、TTL 钳位、旧文件兼容与清理契约。 */
class VodMetadataDiskCacheTest {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile()

    private fun legacyDigest(key: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(32)

    @Test
    fun `pools isolate capacity so catalog overflow never evicts detail or douban`() {
        val dir = tempDir("vod-pool-isolation")
        try {
            var now = 1_000L
            val cache = VodMetadataDiskCache(
                dir = dir,
                maxEntries = 2,
                clockMs = { now },
                catalogMaxEntries = 2,
                tmdbDetailMaxEntries = 2,
                doubanDetailMaxEntries = 2,
            )
            assertTrue(cache.put("tmdb:detail:v2:tv:1", """{"detail":1}"""))
            assertTrue(cache.put("tmdb:detail:v2:tv:2", """{"detail":2}"""))
            assertTrue(cache.put("douban:detail:1", """{"douban":1}"""))
            now += 1_000L
            assertTrue(cache.put("tmdb:discover:tv:1", """{"catalog":1}"""))
            now += 1_000L
            assertTrue(cache.put("tmdb:discover:tv:2", """{"catalog":2}"""))
            now += 1_000L
            assertTrue(cache.put("tmdb:discover:tv:3", """{"catalog":3}"""))

            assertNotNull("TMDB 详情池不得被目录池挤掉", cache.getEntry("tmdb:detail:v2:tv:1"))
            assertNotNull("TMDB 详情池不得被目录池挤掉", cache.getEntry("tmdb:detail:v2:tv:2"))
            assertNotNull("豆瓣详情池不得被目录池挤掉", cache.getEntry("douban:detail:1"))
            assertNull("目录池按自身配额淘汰", cache.getEntry("tmdb:discover:tv:1"))
            assertNotNull(cache.getEntry("tmdb:discover:tv:3"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `each pool evicts least recently used rather than earliest written`() {
        val dir = tempDir("vod-pool-lru")
        try {
            var now = 1_000L
            val cache = VodMetadataDiskCache(
                dir = dir,
                clockMs = { now },
                catalogMaxEntries = 2,
            )
            assertTrue(cache.put("tmdb:discover:tv:1", """{"id":1}"""))
            now += 1_000L
            assertTrue(cache.put("tmdb:discover:tv:2", """{"id":2}"""))
            now += VodMetadataDiskCache.DEFAULT_LRU_TOUCH_THRESHOLD_MS
            assertNotNull("超过 24h 阈值的读取会刷新 LRU 访问时间", cache.getEntry("tmdb:discover:tv:1"))
            now += 1_000L
            assertTrue(cache.put("tmdb:discover:tv:3", """{"id":3}"""))

            assertNotNull(cache.getEntry("tmdb:discover:tv:1"))
            assertNull("最久未访问的 tv:2 应被淘汰", cache.getEntry("tmdb:discover:tv:2"))
            assertNotNull(cache.getEntry("tmdb:discover:tv:3"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `reads do not rewrite mtime before threshold but refresh after it`() {
        val dir = tempDir("vod-pool-touch-threshold")
        try {
            var now = 1_000L
            val cache = VodMetadataDiskCache(dir = dir, clockMs = { now })
            assertTrue(cache.put("tmdb:discover:tv:1", """{"id":1}"""))
            val file = dir.listFiles()!!.single { it.name.startsWith("catalog_") }
            val writtenAt = file.lastModified()

            now += 23L * 60L * 60L * 1000L
            assertNotNull(cache.getEntry("tmdb:discover:tv:1"))
            assertEquals("24h 阈值内读取不得写回 mtime", writtenAt, file.lastModified())

            now += 2L * 60L * 60L * 1000L
            assertNotNull(cache.getEntry("tmdb:discover:tv:1"))
            assertEquals("超过 24h 阈值后读取刷新 mtime", now, file.lastModified())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `douban pool applies fresh stale boundary and maxAgeSec clamp`() {
        val dir = tempDir("vod-pool-ttl")
        try {
            var now = 10_000L
            val cache = VodMetadataDiskCache(dir = dir, clockMs = { now })
            assertTrue(cache.put("douban:detail:1", """{"id":1}"""))

            now += VodMetadataDiskCache.DOUBAN_DETAIL_FRESH_TTL_MS - 1L
            assertEquals(
                VodMetadataCacheFreshness.FRESH,
                cache.getEntry("douban:detail:1")?.freshness,
            )
            now += 2L
            assertEquals(
                VodMetadataCacheFreshness.STALE,
                cache.getEntry("douban:detail:1")?.freshness,
            )
            now = 10_000L + VodMetadataDiskCache.DEFAULT_MAX_RETENTION_MS - 1L
            assertEquals(
                VodMetadataCacheFreshness.STALE,
                cache.getEntry("douban:detail:1")?.freshness,
            )
            now = 10_000L + VodMetadataDiskCache.DEFAULT_MAX_RETENTION_MS
            assertNull("超过 30 天保留期必须未命中", cache.getEntry("douban:detail:1"))

            // 外部 maxAgeSec=1 被钳位到 1 小时；超过后立即未命中。
            val base = now
            assertTrue(cache.put("douban:detail:2", """{"id":2}""", maxAgeSec = 1L))
            now = base + VodMetadataDiskCache.DOUBAN_CACHE_MIN_MAX_AGE_MS - 1L
            assertNotNull(cache.getEntry("douban:detail:2"))
            now = base + VodMetadataDiskCache.DOUBAN_CACHE_MIN_MAX_AGE_MS
            assertNull("低值 maxAgeSec 必须钳位到 1 小时", cache.getEntry("douban:detail:2"))

            // 外部 maxAgeSec 超过 30 天时按 30 天封顶。
            val base2 = now
            assertTrue(cache.put("douban:detail:3", """{"id":3}""", maxAgeSec = 100L * 24L * 3600L))
            now = base2 + VodMetadataDiskCache.DEFAULT_MAX_RETENTION_MS - 1L
            assertNotNull(cache.getEntry("douban:detail:3"))
            now = base2 + VodMetadataDiskCache.DEFAULT_MAX_RETENTION_MS
            assertNull("高值 maxAgeSec 必须钳位到 30 天", cache.getEntry("douban:detail:3"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `corrupted pool file is removed and legacy flat cache remains readable`() {
        val dir = tempDir("vod-pool-corrupt")
        try {
            var now = 1_000L
            val cache = VodMetadataDiskCache(dir = dir, clockMs = { now })
            assertTrue(cache.put("tmdb:detail:v2:tv:9", """{"id":9}"""))
            val poolFile = dir.listFiles()!!.single { it.name.startsWith("tmdb_detail_") }
            poolFile.writeText("VODMETA1\ntruncated")
            assertNull(cache.getEntry("tmdb:detail:v2:tv:9"))
            assertFalse("损坏分池文件应被清理", poolFile.exists())

            val legacyKey = "legacy-key"
            val legacyFile = File(dir, "meta_${legacyDigest(legacyKey)}.cache")
            legacyFile.writeText("VODMETA1\n1000\n{\"old\":true}")
            now = 2_000L
            val legacyEntry = cache.getEntry(legacyKey)
            assertNotNull("旧版扁平 VODMETA1 文件应平滑可读", legacyEntry)
            assertEquals("""{"old":true}""", legacyEntry?.payload)
            assertEquals(VodMetadataCacheFreshness.FRESH, legacyEntry?.freshness)

            legacyFile.writeText("broken")
            assertNull("损坏旧文件也必须安全未命中", cache.getEntry(legacyKey))
            assertFalse(legacyFile.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `sensitive payloads are rejected and clear covers all pools`() {
        val dir = tempDir("vod-pool-clear")
        try {
            var now = 1_000L
            val cache = VodMetadataDiskCache(dir = dir, clockMs = { now })
            assertFalse(cache.put("x1", """{"v":"Authorization: Bearer fake_token_123456"}"""))
            assertFalse(cache.put("x2", """{"v":"Cookie: session=abc"}"""))
            assertFalse(cache.put("x3", """{"v":"https://cdn.example.test/a.m3u8?token=secret"}"""))

            assertTrue(cache.put("tmdb:discover:tv:1", """{"c":1}"""))
            assertTrue(cache.put("tmdb:detail:v2:tv:1", """{"d":1}"""))
            assertTrue(cache.put("douban:detail:1", """{"b":1}"""))
            assertTrue(cache.hasAnyCache())
            assertEquals(VodMetadataCachePool.CATALOG, cache.poolOf("tmdb:discover:tv:1"))
            assertEquals(VodMetadataCachePool.TMDB_DETAIL, cache.poolOf("tmdb:season:1:1"))
            assertEquals(VodMetadataCachePool.DOUBAN_DETAIL, cache.poolOf("douban:detail:1"))

            cache.clear()
            assertFalse(cache.hasAnyCache())
            assertNull(cache.getEntry("tmdb:discover:tv:1"))
            assertNull(cache.getEntry("tmdb:detail:v2:tv:1"))
            assertNull(cache.getEntry("douban:detail:1"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `douban detail pool default capacity is 384 without changing other pools`() {
        assertEquals(384, VodMetadataDiskCache.DOUBAN_DETAIL_MAX_ENTRIES)
        assertEquals(64, VodMetadataDiskCache.CATALOG_MAX_ENTRIES)
        assertEquals(128, VodMetadataDiskCache.TMDB_DETAIL_MAX_ENTRIES)
        assertEquals("旧扁平池保持 128", 128, VodMetadataDiskCache.DEFAULT_MAX_ENTRIES)

        val dir = tempDir("vod-pool-384")
        try {
            var now = 1_000L
            val cache = VodMetadataDiskCache(dir = dir, clockMs = { now })

            for (index in 1..390) {
                now += 1_000L
                assertTrue(
                    cache.put("douban:detail:$index", """{"douban":$index}"""),
                )
            }
            val doubanFiles = dir.listFiles()
                ?.filter { it.name.startsWith("douban_detail_") && it.name.endsWith(".cache") }
                .orEmpty()
            assertEquals("豆瓣详情池上限必须严格为 384", 384, doubanFiles.size)
            assertNull("最早 6 条必须按 LRU 淘汰", cache.getEntry("douban:detail:1"))
            assertNull(cache.getEntry("douban:detail:6"))
            assertNotNull(cache.getEntry("douban:detail:7"))
            assertNotNull(cache.getEntry("douban:detail:390"))

            for (index in 1..130) {
                now += 1_000L
                assertTrue(cache.put("tmdb:detail:v2:tv:$index", """{"tmdb":$index}"""))
            }
            val tmdbFiles = dir.listFiles()
                ?.filter { it.name.startsWith("tmdb_detail_") && it.name.endsWith(".cache") }
                .orEmpty()
            assertEquals("TMDB 详情池仍为 128", 128, tmdbFiles.size)
            assertNull(cache.getEntry("tmdb:detail:v2:tv:1"))
            assertNotNull(cache.getEntry("tmdb:detail:v2:tv:130"))

            for (index in 1..66) {
                now += 1_000L
                assertTrue(cache.put("tmdb:discover:tv:$index", """{"catalog":$index}"""))
            }
            val catalogFiles = dir.listFiles()
                ?.filter { it.name.startsWith("catalog_") && it.name.endsWith(".cache") }
                .orEmpty()
            assertEquals("目录池仍为 64", 64, catalogFiles.size)
            assertNull(cache.getEntry("tmdb:discover:tv:1"))
            assertNotNull(cache.getEntry("tmdb:discover:tv:66"))

            // 三池互不挤占：各自的新旧边界保持一致。
            assertNotNull(cache.getEntry("douban:detail:390"))
            assertNotNull(cache.getEntry("tmdb:detail:v2:tv:130"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
