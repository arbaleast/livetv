package com.livetv.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [HeroFrameCachePolicy] 的纯 JVM 测试：文件命名、LRU、像素门槛与 sidecar 契约。 */
class HeroFrameCachePolicyTest {

    @Test
    fun `safe file name is a fixed length sha256 frame id`() {
        val name = HeroFrameCachePolicy.safeFileName("cctv:cctv4")
        assertTrue(name.startsWith("frame_"))
        assertTrue(name.endsWith(".jpg"))
        assertEquals("frame_${name.removePrefix("frame_").removeSuffix(".jpg")}.jpg", name)
        assertEquals(6 + 64 + 4, name.length)
        assertFalse(HeroFrameCachePolicy.isSafeFileName("../escape.jpg"))
        assertFalse(HeroFrameCachePolicy.isSafeFileName("frame_short.jpg"))
    }

    @Test
    fun `prune keeps newest entries first and enforces entry and byte caps`() {
        val entries = (0 until 32).map { index ->
            HeroFrameCachePolicy.CacheEntry(
                fileName = "frame_${index.toString().padStart(64, '0')}.jpg",
                channelId = "channel:$index",
                lastModifiedMs = index.toLong(),
                sizeBytes = 100_000L,
            )
        }
        val kept = HeroFrameCachePolicy.pruneToLimit(entries)
        assertEquals(20, kept.size)
        assertTrue(kept.all { it.fileName !in entries.take(12).map { e -> e.fileName } })

        val large = listOf(
            HeroFrameCachePolicy.CacheEntry("frame_a.jpg", "a", 1_600_000L, 3L),
            HeroFrameCachePolicy.CacheEntry("frame_b.jpg", "b", 1_600_000L, 2L),
            HeroFrameCachePolicy.CacheEntry("frame_c.jpg", "c", 400_000L, 1L),
        )
        val byteLimited = HeroFrameCachePolicy.pruneToLimit(large)
        assertEquals(listOf("frame_a.jpg", "frame_c.jpg"), byteLimited.map { it.fileName })
    }

    @Test
    fun `orphan files include all temp files and stale sidecars`() {
        val retained = setOf("frame_a.jpg", "frame_b.jpg")
        val present = setOf(
            "frame_a.jpg",
            "frame_b.jpg",
            "frame_a.jpg.tmp",
            "frame_c.jpg.tmp",
            "frame_a.jpg.meta",
            "frame_d.jpg.meta",
            "notes.txt",
        )
        assertEquals(
            setOf("frame_a.jpg.tmp", "frame_c.jpg.tmp", "frame_d.jpg.meta"),
            HeroFrameCachePolicy.orphanFiles(present.toList(), retained.toList()).toSet(),
        )
    }

    @Test
    fun `pixel analysis rejects black single color and near black frames but keeps dark highlights`() {
        fun frameOf(colorAt: (Int, Int) -> Int) =
            HeroFrameCachePolicy.analyzeFrame(64, 64, colorAt)

        val black = frameOf { _, _ -> 0xFF000000.toInt() }
        assertFalse(HeroFrameCachePolicy.isValidFrame(black))

        val nearBlack = frameOf { _, _ -> 0xFF0A0A0C.toInt() }
        assertFalse(HeroFrameCachePolicy.isValidFrame(nearBlack))

        val flat = frameOf { _, _ -> 0xFFC86432.toInt() }
        assertFalse(HeroFrameCachePolicy.isValidFrame(flat))

        val vivid = frameOf { x, y -> if ((x + y) % 2 == 0) 0xFFE8B978.toInt() else 0xFF284C8A.toInt() }
        assertTrue(HeroFrameCachePolicy.isValidFrame(vivid))

        val darkScene = frameOf { x, y ->
            if (x == 11 && y == 11) 0xFFFFFFFF.toInt() else 0xFF040408.toInt()
        }
        assertTrue(HeroFrameCachePolicy.isValidFrame(darkScene))
    }

    @Test
    fun `channel identity must match exactly`() {
        assertTrue(HeroFrameCachePolicy.channelMatches("cctv:cctv4", "cctv:cctv4"))
        assertFalse(HeroFrameCachePolicy.channelMatches("cctv:cctv4", "cctv:cctv4K"))
        assertFalse(HeroFrameCachePolicy.channelMatches("", ""))
    }

    @Test
    fun `meta round trip survives special channel ids and rejects corruption`() {
        val id = "mgtv:湖南卫视/4K|专场"
        val fileName = "frame_${"a".repeat(64)}.jpg"
        val meta = HeroFrameCachePolicy.encodeMeta(
            HeroFrameCachePolicy.CacheEntry(fileName, id, 48_000L, 1_234_567L),
        )
        val decoded = HeroFrameCachePolicy.decodeMeta(meta)
        assertEquals(fileName, decoded?.fileName)
        assertEquals(id, decoded?.channelId)
        assertEquals(48_000L, decoded?.sizeBytes)
        assertNull(HeroFrameCachePolicy.decodeMeta("broken|meta"))
    }

    @Test
    fun `scaled dimension caps long edge without upscaling`() {
        assertEquals(640, HeroFrameCachePolicy.scaledDimension(1920, 640))
        assertEquals(640, HeroFrameCachePolicy.scaledDimension(1080, 640))
        assertEquals(480, HeroFrameCachePolicy.scaledDimension(480, 640))
    }
}
