package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** B-1 本地质量库：schema 隔离、脏字段拒绝、半衰期与 LRU 由委托保证。 */
class B1FileQualityStoreTest {

    private fun tempDir(): File =
        File(System.getProperty("java.io.tmpdir"), "vod-quality-b1-${System.nanoTime()}").apply { mkdirs() }

    @Test
    fun `record persists to private file and reloads on next store instance`() {
        val dir = tempDir()
        try {
            val file = File(dir, "quality.txt")
            val first = FileVodSourceQualityStore(file, clockMs = { 1_000L })
            val key = VodQualityKey("xingfan", "line-1")
            first.record(
                VodQualityObservation(
                    key = key,
                    outcome = VodQualityOutcome.SUCCESS,
                    ttffMs = 800L,
                    ttfbMs = 100L,
                    videoHeight = 1080,
                    rebufferCount = 1,
                    playedMs = 30_000L,
                ),
            )
            assertTrue(file.exists())
            val raw = file.readText(Charsets.UTF_8)
            assertFalse(raw.contains("http"))
            assertFalse(raw.contains("?"))

            val second = FileVodSourceQualityStore(file, clockMs = { 1_000L })
            val stats = second.get(key)!!
            assertEquals(1080, stats.videoHeight)
            assertEquals(800L, stats.ttffMs)
            assertEquals(1, stats.rebufferCount)
            assertEquals(30_000L, stats.totalPlayMs)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `dirty credential bearing snapshot is rejected on load`() {
        val dir = tempDir()
        try {
            val file = File(dir, "quality.txt")
            // bucket 字段写成凭据样式字符串：能通过 VodQualityKey 白名单字符校验，
            // 但 FileVodSourceQualityStore.isDirty 含 "secret" 关键字会在读取时拒绝。
            val dirtyKey = VodQualityKey("site-a", "p1", bucket = "secretBucket")
            file.writeText(
                VodSourceQualitySnapshotCodec.encode(
                    VodSourceQualitySnapshot(
                        schemaVersion = VodSourceQualitySnapshotCodec.CURRENT_SCHEMA_VERSION,
                        entries = listOf(
                            VodSourceQualityStats(
                                key = dirtyKey,
                                playAttempts = 9,
                                playSuccesses = 1,
                                sampleCount = 10,
                                successRate = 0.1,
                            ),
                        ),
                        capturedAtMs = 100L,
                    ),
                ),
                Charsets.UTF_8,
            )
            val store = FileVodSourceQualityStore(file, clockMs = { 200L })
            assertTrue(store.lastDirtyReadRejected())
            assertNull(store.get(dirtyKey))
            assertEquals(0, store.snapshot().entries.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `foreign schema version is discarded instead of being trusted`() {
        val dir = tempDir()
        try {
            val file = File(dir, "quality.txt")
            val key = VodQualityKey("site-a", "p1")
            file.writeText(
                VodSourceQualitySnapshotCodec.encode(
                    VodSourceQualitySnapshot(
                        schemaVersion = VodSourceQualitySnapshotCodec.CURRENT_SCHEMA_VERSION + 1,
                        entries = listOf(
                            VodSourceQualityStats(
                                key = key,
                                playAttempts = 9,
                                playSuccesses = 1,
                                sampleCount = 10,
                                successRate = 0.1,
                            ),
                        ),
                        capturedAtMs = 100L,
                    ),
                ),
                Charsets.UTF_8,
            )
            val store = FileVodSourceQualityStore(file, clockMs = { 200L })
            assertNull(store.get(key))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `bare ip literals are rejected on read`() {
        val dir = tempDir()
        try {
            val file = File(dir, "quality.txt")
            val key = VodQualityKey("site-a", "p1")
            val raw = VodSourceQualitySnapshotCodec.encode(
                VodSourceQualitySnapshot(
                    schemaVersion = VodSourceQualitySnapshotCodec.CURRENT_SCHEMA_VERSION,
                    entries = listOf(VodSourceQualityStats(key, playAttempts = 2, sampleCount = 2)),
                    capturedAtMs = 100L,
                ),
            )
            file.writeText(
                raw.lines().joinToString("\n") { line ->
                    if (line.startsWith("E|")) line.replace("|p1|", "|192.0.2.10|") else line
                },
                Charsets.UTF_8,
            )
            val store = FileVodSourceQualityStore(file, clockMs = { 200L })
            assertNull(store.get(key))
            assertEquals(0, store.snapshot().entries.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `atomic write leaves no temp file after publish`() {
        val dir = tempDir()
        try {
            val file = File(dir, "quality.txt")
            val store = FileVodSourceQualityStore(file, clockMs = { 0L })
            store.record(VodQualityObservation(VodQualityKey("site-b", "line-2"), VodQualityOutcome.SUCCESS))
            assertTrue(file.exists())
            assertFalse(File(dir, "quality.txt.tmp").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `record and remove keep file in sync without writing urls or query strings`() {
        val dir = tempDir()
        try {
            val file = File(dir, "quality.txt")
            val store = FileVodSourceQualityStore(file, clockMs = { 0L })
            val key = VodQualityKey("site-b", "line-2")
            store.record(VodQualityObservation(key, VodQualityOutcome.FAILURE))
            store.remove(key)
            val raw = file.readText(Charsets.UTF_8)
            assertFalse(raw.contains("line-2"))
            assertEquals(0, store.snapshot().entries.size)
        } finally {
            dir.deleteRecursively()
        }
    }
}
