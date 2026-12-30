package com.livetv.android.data.vod

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** LVDM v1 离线映射：二分查找、损坏降级、原子替换校验门禁与并发读安全。 */
class DoubanOfflineIdMapTest {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile()

    private fun movieKey(tmdbId: Int): Int = tmdbId and 0x3FFFFFFF

    private fun tvKey(tmdbId: Int): Int = (1 shl 30) or (tmdbId and 0x3FFFFFFF)

    private fun encode(
        records: List<Pair<Int, Long>>,
        magic: Int = DoubanOfflineIdMap.MAGIC,
        version: Int = DoubanOfflineIdMap.VERSION,
        flags: Int = 0,
        recordCount: Int = records.size,
        builtAtSec: Long = 1_700_000_000L,
    ): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(magic)
            out.writeShort(version)
            out.writeShort(flags)
            out.writeInt(recordCount)
            out.writeInt(builtAtSec.toInt())
            records.forEach { (key, value) ->
                out.writeInt(key)
                out.writeInt(value.toInt())
            }
        }
        return bytes.toByteArray()
    }

    private fun writeTemp(dir: File, name: String, bytes: ByteArray): File =
        File(dir, name).apply { writeBytes(bytes) }

    private fun DoubanOfflineIdMap.install(
        dir: File,
        records: List<Pair<Int, Long>>,
    ): Boolean {
        val tmp = writeTemp(dir, "tmp_${System.nanoTime()}.bin", encode(records))
        return replaceAtomically(tmp)
    }

    @Test
    fun `binary search hits first middle last and isolates movie from tv`() {
        val dir = tempDir("lvdm-lookup")
        try {
            val records = listOf(
                movieKey(1) to 11L,
                movieKey(10) to 1_000L,
                movieKey(1_000_000_000) to 3_000_000_000L,
                tvKey(1) to 200L,
                tvKey(10) to 4_000_000_000L,
                tvKey(1_000_000_000) to 4_294_967_295L,
            )
            val map = DoubanOfflineIdMap(File(dir, DoubanOfflineIdMap.FILE_NAME))
            assertTrue(map.install(dir, records))

            val meta = map.metadata()
            assertNotNull(meta)
            assertEquals(6L, meta!!.recordCount)
            assertEquals(1_700_000_000L, meta.builtAtSec)
            assertEquals(16L + 6L * 8L, meta.fileSizeBytes)

            assertEquals("11", map.lookup(DoubanMediaType.MOVIE, 1))
            assertEquals("1000", map.lookup(DoubanMediaType.MOVIE, 10))
            assertEquals("3000000000", map.lookup(DoubanMediaType.MOVIE, 1_000_000_000))
            assertEquals("200", map.lookup(DoubanMediaType.TV, 1))
            assertEquals("4000000000", map.lookup(DoubanMediaType.TV, 10))
            assertEquals("4294967295", map.lookup(DoubanMediaType.TV, 1_000_000_000))

            assertEquals("同 tmdbId 的 MOVIE 与 TV 不得串号", "1000", map.lookup(DoubanMediaType.MOVIE, 10))
            assertNull(map.lookup(DoubanMediaType.TV, 1_000_000_001))
            assertNull(map.lookup(DoubanMediaType.MOVIE, 2))
            assertNull(map.lookup(DoubanMediaType.UNKNOWN, 10))
            assertNull(map.lookup(DoubanMediaType.MOVIE, 0))
            assertNull(map.lookup(DoubanMediaType.MOVIE, -1))
            assertNull(map.lookup(DoubanMediaType.MOVIE, DoubanOfflineIdMap.MAX_TMDB_ID + 1))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `missing empty truncated and malformed files degrade to null`() {
        val dir = tempDir("lvdm-corrupt")
        try {
            val target = File(dir, DoubanOfflineIdMap.FILE_NAME)
            val map = DoubanOfflineIdMap(target)

            assertNull(map.metadata())
            assertNull(map.lookup(DoubanMediaType.MOVIE, 10))

            target.writeBytes(ByteArray(0))
            assertNull(map.metadata())
            assertNull(map.lookup(DoubanMediaType.MOVIE, 10))

            val valid = encode(listOf(movieKey(10) to 1_000L))
            target.writeBytes(valid.copyOf(valid.size - 1))
            assertNull(map.metadata())
            assertNull(map.lookup(DoubanMediaType.MOVIE, 10))

            target.writeBytes(encode(listOf(movieKey(10) to 1_000L), magic = 0x4C56444E))
            assertNull(map.metadata())
            assertNull(map.lookup(DoubanMediaType.MOVIE, 10))

            target.writeBytes(encode(listOf(movieKey(10) to 1_000L), version = 2))
            assertNull(map.metadata())
            assertNull(map.lookup(DoubanMediaType.MOVIE, 10))

            target.writeBytes(encode(listOf(movieKey(10) to 1_000L), recordCount = 2))
            assertNull(map.metadata())
            assertNull(map.lookup(DoubanMediaType.MOVIE, 10))

            target.writeBytes(encode(emptyList()))
            val empty = map.metadata()
            assertNotNull("零记录文件是合法文件头", empty)
            assertEquals(0L, empty!!.recordCount)
            assertNull(map.lookup(DoubanMediaType.MOVIE, 10))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `atomic replace validates fully and keeps old file on rejection`() {
        val dir = tempDir("lvdm-replace")
        try {
            val target = File(dir, DoubanOfflineIdMap.FILE_NAME)
            val map = DoubanOfflineIdMap(target)
            assertTrue(map.install(dir, listOf(movieKey(100) to 1_001L)))
            assertEquals("1001", map.lookup(DoubanMediaType.MOVIE, 100))

            assertTrue(
                map.install(
                    dir,
                    listOf(movieKey(100) to 2_002L, tvKey(100) to 3_003L),
                ),
            )
            assertEquals("2002", map.lookup(DoubanMediaType.MOVIE, 100))
            assertEquals("3003", map.lookup(DoubanMediaType.TV, 100))
            assertEquals(2L, map.metadata()!!.recordCount)

            val unsorted = writeTemp(
                dir,
                "bad_unsorted.bin",
                encode(listOf(movieKey(200) to 1L, movieKey(100) to 2L)),
            )
            assertFalse(map.replaceAtomically(unsorted))
            assertFalse("非法临时文件必须清理", unsorted.exists())

            val duplicate = writeTemp(
                dir,
                "bad_duplicate.bin",
                encode(listOf(movieKey(100) to 1L, movieKey(100) to 2L)),
            )
            assertFalse(map.replaceAtomically(duplicate))
            assertFalse(duplicate.exists())

            val zeroValue = writeTemp(
                dir,
                "bad_value.bin",
                encode(listOf(movieKey(100) to 0L, movieKey(101) to 2L)),
            )
            assertFalse(map.replaceAtomically(zeroValue))
            assertFalse(zeroValue.exists())

            val badMagic = writeTemp(
                dir,
                "bad_magic.bin",
                encode(listOf(movieKey(100) to 1L), magic = 0x4C56444E),
            )
            assertFalse(map.replaceAtomically(badMagic))
            assertFalse(badMagic.exists())

            // 旧的有效映射仍然完好无损。
            assertEquals("2002", map.lookup(DoubanMediaType.MOVIE, 100))
            assertEquals("3003", map.lookup(DoubanMediaType.TV, 100))
            assertEquals(2L, map.metadata()!!.recordCount)

            assertTrue(map.clear())
            assertNull(map.metadata())
            assertNull(map.lookup(DoubanMediaType.MOVIE, 100))
            assertTrue("重复 clear 视为成功", map.clear())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `concurrent lookups with atomic replacement never throw or mix versions`() {
        val dir = tempDir("lvdm-concurrent")
        try {
            val size = 64
            val oldRecords = (1..size).map { movieKey(it) to (100_000L + it) }
            val newRecords = (1..size).map { movieKey(it) to (200_000L + it) }
            val target = File(dir, DoubanOfflineIdMap.FILE_NAME)
            val map = DoubanOfflineIdMap(target)
            assertTrue(map.install(dir, oldRecords))

            val failure = AtomicReference<Throwable?>(null)
            val running = AtomicBoolean(true)
            val start = CountDownLatch(1)
            val readers = 4
            val pool = Executors.newFixedThreadPool(readers + 1)
            try {
                val readerFutures = (1..readers).map {
                    pool.submit {
                        start.await()
                        try {
                            var round = 0
                            while (running.get() && round < 2_000) {
                                val id = (round % size) + 1
                                val value = map.lookup(DoubanMediaType.MOVIE, id)
                                val oldValue = (100_000L + id).toString()
                                val newValue = (200_000L + id).toString()
                                if (value != null && value != oldValue && value != newValue) {
                                    throw AssertionError("混合版本结果: id=$id value=$value")
                                }
                                round += 1
                            }
                        } catch (t: Throwable) {
                            failure.compareAndSet(null, t)
                        }
                    }
                }
                val writer = pool.submit {
                    start.await()
                    try {
                        repeat(40) { index ->
                            val records = if (index % 2 == 0) newRecords else oldRecords
                            val tmp = writeTemp(
                                dir,
                                "race_${System.nanoTime()}_$index.bin",
                                encode(records),
                            )
                            if (!map.replaceAtomically(tmp)) {
                                throw AssertionError("合法临时文件替换失败")
                            }
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        running.set(false)
                    }
                }
                start.countDown()
                writer.get(15, TimeUnit.SECONDS)
                readerFutures.forEach { it.get(15, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }
            assertNull("并发读写不得抛异常", failure.get())
            assertEquals(64L, map.metadata()!!.recordCount)
            val sample = map.lookup(DoubanMediaType.MOVIE, 33)
            assertTrue(sample == "100033" || sample == "200033")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `fifty thousand records remain accurate for sampled lookups`() {
        val dir = tempDir("lvdm-large")
        try {
            val half = 25_000
            val records = ArrayList<Pair<Int, Long>>(half * 2)
            for (id in 1..half) {
                records += movieKey(id) to (100_000L + id)
            }
            for (id in 1..half) {
                records += tvKey(id) to (200_000L + id)
            }
            records.sortBy { it.first }
            assertEquals(50_000, records.size)
            val target = File(dir, DoubanOfflineIdMap.FILE_NAME)
            val map = DoubanOfflineIdMap(target)
            assertEquals(
                "LVDM v1 only needs enough memory to build the temp bytes",
                50_000L,
                run {
                    val tmp = writeTemp(dir, "large.bin", encode(records))
                    assertTrue(map.replaceAtomically(tmp))
                    map.metadata()!!.recordCount
                },
            )
            assertEquals("100001", map.lookup(DoubanMediaType.MOVIE, 1))
            assertEquals("112500", map.lookup(DoubanMediaType.MOVIE, 12_500))
            assertEquals("125000", map.lookup(DoubanMediaType.MOVIE, 25_000))
            assertEquals("200001", map.lookup(DoubanMediaType.TV, 1))
            assertEquals("212500", map.lookup(DoubanMediaType.TV, 12_500))
            assertEquals("225000", map.lookup(DoubanMediaType.TV, 25_000))
            assertNull(map.lookup(DoubanMediaType.MOVIE, 25_001))
            assertNull(map.lookup(DoubanMediaType.TV, 25_001))
        } finally {
            dir.deleteRecursively()
        }
    }
}
