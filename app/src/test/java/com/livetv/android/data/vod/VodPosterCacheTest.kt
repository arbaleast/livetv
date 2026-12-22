package com.livetv.android.data.vod

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 海报缓存键、磁盘 LRU、内存 LRU 与失败冷却：纯 JVM，全部使用合成地址与合成字节。 */
class VodPosterCacheTest {

    private lateinit var dir: File
    private var now = 1_000_000L

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("vod-poster-test").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun disk(max: Long = 100, low: Long = 60, ttl: Long = 1_000) =
        VodPosterDiskCache(File(dir, "p"), max, low, ttl) { now }

    @Test
    fun `equivalent urls share one key and file name is a sha256 hex`() {
        val a = VodPosterCacheKey.normalize("HTTPS://IMG.Example.test:443/a/b.jpg?utm_source=x&v=2#frag")
        val b = VodPosterCacheKey.normalize("https://img.example.test/a/b.jpg?v=2")
        assertEquals(b, a)
        assertEquals("https://img.example.test/a/b.jpg?v=2", a)
        val name = VodPosterCacheKey.fileName("https://img.example.test/a/b.jpg?v=2")
        assertEquals(64, name.length)
        assertTrue(name.all { it in "0123456789abcdef" })
        assertEquals("", VodPosterCacheKey.normalize("   "))
    }

    @Test
    fun `disk cache hit then ttl expiry removes the entry`() {
        val cache = disk()
        val url = "https://img.example.test/1.jpg"
        assertTrue(cache.put(url, ByteArray(10) { 1 }))
        assertArrayEquals(ByteArray(10) { 1 }, cache.get(url))
        now += 1_001
        assertNull(cache.get(url))
        assertEquals(0L, cache.totalBytes())
    }

    @Test
    fun `future timestamp from clock rollback counts as expired`() {
        val cache = disk()
        val url = "https://img.example.test/2.jpg"
        cache.put(url, ByteArray(5))
        now -= 10_000
        assertNull(cache.get(url))
    }

    @Test
    fun `disk cache over limit evicts oldest first down to low water`() {
        val cache = disk(max = 100, low = 60, ttl = 1_000_000)
        for (i in 1..4) {
            now += 10
            assertTrue(cache.put("https://img.example.test/$i.jpg", ByteArray(30)))
        }
        // 第 4 次写入后总量 120 > 100，从最旧开始淘汰到 <= 60。
        assertTrue(cache.totalBytes() <= 60)
        assertNull(cache.get("https://img.example.test/1.jpg"))
        assertNull(cache.get("https://img.example.test/2.jpg"))
        assertNotNull(cache.get("https://img.example.test/4.jpg"))
    }

    @Test
    fun `put leaves no temp file and rejects empty or oversize bytes`() {
        val cache = disk(max = 50)
        assertTrue(cache.put("https://img.example.test/a.jpg", ByteArray(20)))
        assertFalse(cache.put("https://img.example.test/b.jpg", ByteArray(0)))
        assertFalse(cache.put("https://img.example.test/c.jpg", ByteArray(51)))
        assertFalse(cache.put("", ByteArray(5)))
        val names = File(dir, "p").listFiles()!!.map { it.name }
        assertTrue(names.none { it.contains(".tmp") })
        assertEquals(1, names.size)
    }

    @Test
    fun `remove clears a self healed entry`() {
        val cache = disk()
        val url = "https://img.example.test/d.jpg"
        cache.put(url, ByteArray(8))
        cache.remove(url)
        assertNull(cache.get(url))
    }

    @Test
    fun `memory cache evicts least recently used and skips oversize values`() {
        val mem = VodPosterMemoryCache<ByteArray>(maxBytes = 100) { it.size.toLong() }
        mem.put("a", ByteArray(40))
        mem.put("b", ByteArray(40))
        assertNotNull(mem.get("a"))
        mem.put("c", ByteArray(40))
        assertNull(mem.get("b"))
        assertNotNull(mem.get("a"))
        mem.put("huge", ByteArray(101))
        assertNull(mem.get("huge"))
        assertTrue(mem.sizeBytes() <= 100)
        mem.clear()
        assertEquals(0L, mem.sizeBytes())
    }

    @Test
    fun `failure cooldown blocks within window and releases after`() {
        val cd = VodPosterFailureCooldown(cooldownMs = 60_000) { now }
        assertFalse(cd.isCoolingDown("k"))
        cd.markFailed("k")
        now += 59_999
        assertTrue(cd.isCoolingDown("k"))
        now += 2
        assertFalse(cd.isCoolingDown("k"))
        assertFalse(cd.isCoolingDown("other"))
    }

    @Test
    fun `site partitioned key separates same url and keeps url normalization`() {
        val noisy = "HTTPS://IMG.Example.test:443/a/b.jpg?utm_source=x&v=2#frag"
        val a = VodPosterCacheKey.cacheKey("site-a", noisy)
        val b = VodPosterCacheKey.cacheKey("site-b", noisy)
        assertNotEquals(a, b)
        assertEquals(VodPosterCacheKey.cacheKey("site-a", "https://img.example.test/a/b.jpg?v=2"), a)
    }

    @Test
    fun `disk cache keeps same url separate across site keys`() {
        val cache = disk(max = 100, low = 60, ttl = 1_000_000)
        val url = "https://img.example.test/shared.jpg"
        val a = VodPosterCacheKey.cacheKey("site-a", url)
        val b = VodPosterCacheKey.cacheKey("site-b", url)
        assertTrue(cache.put(a, ByteArray(10) { 1 }))
        assertTrue(cache.put(b, ByteArray(10) { 2 }))
        assertArrayEquals(ByteArray(10) { 1 }, cache.get(a))
        assertArrayEquals(ByteArray(10) { 2 }, cache.get(b))
        cache.remove(a)
        assertNull(cache.get(a))
        assertArrayEquals(ByteArray(10) { 2 }, cache.get(b))
    }
}
