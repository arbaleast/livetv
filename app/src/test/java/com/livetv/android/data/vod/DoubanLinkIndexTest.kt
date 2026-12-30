package com.livetv.android.data.vod

import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 2 豆瓣映射与负缓存索引：2000 条 LRU、TTL、提前失效、404 与持久化。 */
class DoubanLinkIndexTest {

    private val startMs: Long = LocalDate.of(2026, 6, 1)
        .atStartOfDay(ZoneOffset.UTC)
        .toInstant()
        .toEpochMilli()

    private fun tempFile(prefix: String): File =
        File(Files.createTempDirectory(prefix).toFile(), DoubanLinkIndex.FILE_NAME)

    private fun manual(workKey: String) = DoubanLinkEntry(
        workKey = workKey,
        status = DoubanLinkStatus.MANUAL,
        doubanId = "m-$workKey",
        matchLevel = "MANUAL",
        tmdbFingerprint = "fp",
        matcherVersion = 1,
        updatedAtMs = startMs,
    )

    @Test
    fun `capacity keeps 2000 entries and evicts least recently used`() {
        val file = tempFile("douban-lru")
        try {
            val index = DoubanLinkIndex(file, clockMs = { startMs })
            assertTrue(index.putAll((0 until 2000).map { manual("tv:$it") }))
            assertEquals(2000, index.size())

            assertNotNull("访问 tv:0 后应刷新其 LRU 位置", index.lookup("tv:0", "fp", 1))
            assertTrue(index.putAll((2000 until 2005).map { manual("tv:$it") }))

            assertEquals(2000, index.size())
            assertNotNull("提前访问过的 tv:0 必须保留", index.lookup("tv:0", "fp", 1))
            assertNull("未访问的最早条目应被淘汰", index.lookup("tv:1", "fp", 1))
            assertNotNull(index.lookup("tv:1999", "fp", 1))
            assertNotNull(index.lookup("tv:2004", "fp", 1))
        } finally {
            file.parentFile?.deleteRecursively()
        }
    }

    @Test
    fun `persistence roundtrip restores fields and skips null strings`() {
        val file = tempFile("douban-persist")
        try {
            var now = startMs
            val index = DoubanLinkIndex(file, clockMs = { now })
            assertTrue(index.recordLinked("tv:100", "123456", "P1", "fp-1", 1))
            assertTrue(index.recordNotFound("tv:101", "fp-1", 1, "2026-05-01"))
            assertTrue(index.recordManual("movie:5", "998877", "fp-2", 1))

            val reloaded = DoubanLinkIndex(file, clockMs = { now })
            val linked = reloaded.lookup("tv:100", "fp-1", 1)
            assertNotNull(linked)
            assertEquals(DoubanLinkStatus.LINKED, linked?.status)
            assertEquals("123456", linked?.doubanId)
            assertEquals("P1", linked?.matchLevel)
            assertEquals("fp-1", linked?.tmdbFingerprint)
            assertEquals(1, linked?.matcherVersion)
            assertEquals(startMs, linked?.updatedAtMs)
            assertEquals(startMs + DoubanLinkIndex.LINK_FRESH_MS, linked?.freshUntilMs)
            assertEquals(startMs + DoubanLinkIndex.LINK_STALE_MS, linked?.staleUntilMs)

            val notFound = reloaded.lookup("tv:101", "fp-1", 1)
            assertNotNull(notFound)
            assertNull(notFound?.doubanId)
            assertNull(notFound?.matchLevel)
            assertNull(notFound?.staleUntilMs)

            val manualEntry = reloaded.lookup("movie:5", "changed-fp", 99)
            assertNotNull("MANUAL 不受指纹与版本影响", manualEntry)
            assertEquals(DoubanLinkStatus.MANUAL, manualEntry?.status)
            assertEquals("998877", manualEntry?.doubanId)
            assertNull(manualEntry?.freshUntilMs)
            assertNull(manualEntry?.staleUntilMs)
        } finally {
            file.parentFile?.deleteRecursively()
        }
    }

    @Test
    fun `corrupt file degrades to empty index without throwing`() {
        val file = tempFile("douban-corrupt")
        try {
            file.writeText("{not-json")
            val index = DoubanLinkIndex(file, clockMs = { startMs })
            assertEquals(0, index.size())
            assertNull(index.lookup("tv:1", "fp", 1))
        } finally {
            file.parentFile?.deleteRecursively()
        }
    }

    @Test
    fun `status specific ttl boundaries use fake clock`() {
        val file = tempFile("douban-ttl")
        try {
            var now = startMs
            val index = DoubanLinkIndex(file, clockMs = { now })
            assertTrue(index.recordManual("m", "d-m", "fp", 1))
            assertTrue(index.recordLinked("l", "d-l", "P1", "fp", 1))
            assertTrue(index.recordLinked("l-new", "d-ln", "P2", "fp", 1))
            assertTrue(index.recordNotFound("n", "fp", 1, "2026-05-01"))
            assertTrue(index.recordNotFound("o", "fp", 1, "2020-01-01"))
            assertTrue(index.recordAmbiguous("a", "fp", 1))

            now = startMs + 365L * DoubanLinkIndex.DAY_MS
            assertNotNull("MANUAL 跨 365 天仍有效", index.lookup("m", "fp", 1))

            now = startMs + 30L * DoubanLinkIndex.DAY_MS
            assertNotNull(index.lookup("l", "fp", 1))
            assertNotNull(index.lookup("l-new", "fp", 1))
            now = startMs + 31L * DoubanLinkIndex.DAY_MS
            assertNotNull("31 天进入 Stale 仍可读", index.lookup("l", "fp", 1))
            now = startMs + 90L * DoubanLinkIndex.DAY_MS
            assertNotNull(index.lookup("l", "fp", 1))
            now = startMs + 91L * DoubanLinkIndex.DAY_MS
            assertNull("91 天后过期", index.lookup("l", "fp", 1))

            now = startMs + 48L * DoubanLinkIndex.HOUR_MS
            assertNotNull(index.lookup("n", "fp", 1))
            now = startMs + 49L * DoubanLinkIndex.HOUR_MS
            assertNull("新片 49 小时过期且无 Stale", index.lookup("n", "fp", 1))

            now = startMs + 14L * DoubanLinkIndex.DAY_MS
            assertNotNull(index.lookup("o", "fp", 1))
            assertNotNull(index.lookup("a", "fp", 1))
            now = startMs + 15L * DoubanLinkIndex.DAY_MS
            assertNull("老片 15 天过期且无 Stale", index.lookup("o", "fp", 1))
            assertNull("AMBIGUOUS 15 天过期且无 Stale", index.lookup("a", "fp", 1))
        } finally {
            file.parentFile?.deleteRecursively()
        }
    }

    @Test
    fun `fingerprint and matcher version invalidate negatives but never manual`() {
        val file = tempFile("douban-invalidate")
        try {
            var now = startMs
            val index = DoubanLinkIndex(file, clockMs = { now })
            assertTrue(index.recordNotFound("n", "fp-1", 1, "2026-05-01"))
            assertTrue(index.recordAmbiguous("a", "fp-1", 1))
            assertTrue(index.recordManual("m", "d-m", "fp-1", 1))

            now = startMs + 1_000L
            assertNull("负缓存指纹变化立即失效", index.lookup("n", "fp-2", 1))
            assertNull("负缓存版本递增立即失效", index.lookup("a", "fp-1", 2))
            assertNull(index.lookup("n", "fp-1", 1))
            assertNull(index.lookup("a", "fp-1", 1))
            assertNotNull("MANUAL 不因指纹/版本失效", index.lookup("m", "fp-2", 99))
        } finally {
            file.parentFile?.deleteRecursively()
        }
    }

    @Test
    fun `404 invalidates only the matching linked mapping`() {
        val file = tempFile("douban-404")
        try {
            var now = startMs
            val index = DoubanLinkIndex(file, clockMs = { now })
            assertTrue(index.recordLinked("tv:1", "d-1", "P1", "fp-1", 1))
            assertTrue(index.recordLinked("tv:2", "d-2", "P1", "fp-1", 1))
            assertTrue(index.recordManual("tv:3", "d-3", "fp-1", 1))

            assertFalse(index.invalidateLinked("tv:1", "wrong-id"))
            assertNotNull(index.lookup("tv:1", "fp-1", 1))
            assertTrue(index.invalidateLinked("tv:1", "d-1"))
            assertNull(index.lookup("tv:1", "fp-1", 1))
            assertTrue(index.invalidateLinked("tv:2"))
            assertNull(index.lookup("tv:2", "fp-1", 1))
            assertFalse("404 不得失效 MANUAL", index.invalidateLinked("tv:3"))
            assertNotNull(index.lookup("tv:3", "fp-1", 1))
            assertEquals(1, index.size())
        } finally {
            file.parentFile?.deleteRecursively()
        }
    }
}
