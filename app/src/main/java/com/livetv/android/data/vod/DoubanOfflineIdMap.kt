package com.livetv.android.data.vod

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantReadWriteLock

/** 校验通过的 `LVDM` 文件头元数据。 */
data class OfflineMapMetadata(
    val recordCount: Long,
    val builtAtSec: Long,
    val fileSizeBytes: Long,
)

/**
 * 零 SQLite 的豆瓣离线 ID 映射只读索引（`LVDM` v1，固定 8 字节记录，Big-Endian）。
 *
 * 文件布局：
 * ```text
 * [Header: 16 bytes]
 *   0..3   magic       = 0x4C56444D ("LVDM")
 *   4..5   version     = uint16 (1)
 *   6..7   flags       = uint16 (0)
 *   8..11  recordCount = uint32
 *   12..15 builtAtSec  = uint32
 * [Records: recordCount * 8 bytes, 按 key 严格升序]
 *   0..3   key   = (mediaTypeBit << 30) | (tmdbId & 0x3FFFFFFF)
 *   4..7   value = doubanId (uint32)
 * ```
 *
 * 并发安全：读路径持读锁，按需用 [RandomAccessFile] 做二分查找；写路径（原子替换/清空）
 * 持写锁。刻意不使用 `MappedByteBuffer`，避免后台并发读期间换文件触发 `SIGBUS`。
 * 任何缺失、损坏或非法输入都静默降级为 `null`，不向上抛异常。
 */
class DoubanOfflineIdMap(
    private val file: File,
) {
    private val readWriteLock = ReentrantReadWriteLock()
    private val readLock = readWriteLock.readLock()
    private val writeLock = readWriteLock.writeLock()

    private var cachedValidated: Boolean = false
    private var cachedLastModified: Long = 0L
    private var cachedLength: Long = 0L
    private var cachedMetadata: OfflineMapMetadata? = null

    /** 校验后的文件头元数据；文件不存在/损坏或缓存结构不匹配时返回 `null`。 */
    fun metadata(): OfflineMapMetadata? {
        readLock.lock()
        return try {
            validatedHeaderLocked()
        } catch (_: Exception) {
            null
        } finally {
            readLock.unlock()
        }
    }

    /**
     * 精确二分查找：`mediaType` 必须为 MOVIE/TV，`tmdbId` 必须在 `1..0x3FFFFFFF`。
     * 未命中、非法参数、文件缺失或损坏一律返回 `null`。
     */
    fun lookup(mediaType: DoubanMediaType, tmdbId: Int): String? {
        if (mediaType == DoubanMediaType.UNKNOWN) return null
        if (tmdbId !in 1..MAX_TMDB_ID) return null
        val targetKey = ((if (mediaType == DoubanMediaType.TV) 1 else 0) shl 30) or
            (tmdbId and TMDB_ID_MASK)

        readLock.lock()
        try {
            val meta = validatedHeaderLocked() ?: return null
            val count = meta.recordCount
            if (count <= 0L) return null
            RandomAccessFile(file, "r").use { raf ->
                var low = 0L
                var high = count - 1L
                val record = ByteArray(RECORD_BYTES)
                val buffer = ByteBuffer.wrap(record)
                while (low <= high) {
                    val mid = (low + high) ushr 1
                    raf.seek(HEADER_BYTES + mid * RECORD_BYTES)
                    raf.readFully(record)
                    buffer.clear()
                    val key = buffer.int
                    val value = buffer.int.toLong() and 0xFFFF_FFFFL
                    when {
                        key == targetKey -> return value.takeIf { it > 0L }?.toString()
                        key < targetKey -> low = mid + 1L
                        else -> high = mid - 1L
                    }
                }
            }
            return null
        } catch (_: Exception) {
            return null
        } finally {
            readLock.unlock()
        }
    }

    /**
     * 原子替换映射文件：先完整校验临时文件（文件头 + 全部记录 key 严格递增且 value > 0），
     * 校验失败删除临时文件并返回 `false`，绝不破坏现有有效文件；校验通过后 rename 覆盖。
     */
    fun replaceAtomically(sourceTempFile: File): Boolean {
        writeLock.lock()
        try {
            if (validateFullFile(sourceTempFile) == null) {
                runCatching { sourceTempFile.delete() }
                return false
            }
            val parent = file.absoluteFile.parentFile
            if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
                runCatching { sourceTempFile.delete() }
                return false
            }
            val renamed = runCatching { sourceTempFile.renameTo(file) }.getOrDefault(false)
            if (!renamed) {
                runCatching { sourceTempFile.delete() }
                return false
            }
            invalidateCacheLocked()
            return true
        } catch (_: Exception) {
            runCatching { sourceTempFile.delete() }
            return false
        } finally {
            writeLock.unlock()
        }
    }

    /** 删除映射文件并重置头缓存；文件本就不存在时视为成功。 */
    fun clear(): Boolean {
        writeLock.lock()
        try {
            invalidateCacheLocked()
            if (!file.exists()) return true
            return file.delete()
        } catch (_: Exception) {
            return false
        } finally {
            writeLock.unlock()
        }
    }

    private fun validatedHeaderLocked(): OfflineMapMetadata? {
        val target = file
        if (!target.isFile) {
            invalidateCacheLocked()
            return null
        }
        val length = target.length()
        val lastModified = target.lastModified()
        if (cachedValidated && cachedLastModified == lastModified && cachedLength == length) {
            return cachedMetadata
        }
        val metadata = runCatching { readHeader(target, length) }.getOrNull()
        cachedValidated = true
        cachedLastModified = lastModified
        cachedLength = length
        cachedMetadata = metadata
        return metadata
    }

    private fun invalidateCacheLocked() {
        cachedValidated = false
        cachedLastModified = 0L
        cachedLength = 0L
        cachedMetadata = null
    }

    private fun readHeader(target: File, length: Long): OfflineMapMetadata? {
        if (length < HEADER_BYTES) return null
        val header = ByteArray(HEADER_BYTES)
        RandomAccessFile(target, "r").use { raf -> raf.readFully(header) }
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        if (buffer.int != MAGIC) return null
        val version = buffer.short.toInt() and 0xFFFF
        if (version != VERSION) return null
        buffer.short // flags 当前保留为 0，读取但不在 v1 校验中拒绝
        val recordCount = buffer.int.toLong() and 0xFFFF_FFFFL
        val builtAtSec = buffer.int.toLong() and 0xFFFF_FFFFL
        val expectedLength = HEADER_BYTES + recordCount * RECORD_BYTES
        if (expectedLength != length) return null
        return OfflineMapMetadata(
            recordCount = recordCount,
            builtAtSec = builtAtSec,
            fileSizeBytes = length,
        )
    }

    private fun validateFullFile(target: File): OfflineMapMetadata? {
        if (!target.isFile) return null
        val length = target.length()
        if (length < HEADER_BYTES) return null
        return try {
            DataInputStream(BufferedInputStream(FileInputStream(target))).use { input ->
                val magic = input.readInt()
                if (magic != MAGIC) return null
                val version = input.readUnsignedShort()
                if (version != VERSION) return null
                input.readUnsignedShort() // flags
                val recordCount = input.readInt().toLong() and 0xFFFF_FFFFL
                val builtAtSec = input.readInt().toLong() and 0xFFFF_FFFFL
                if (HEADER_BYTES + recordCount * RECORD_BYTES != length) return null

                var previousKey = Int.MIN_VALUE
                var index = 0L
                while (index < recordCount) {
                    val key = input.readInt()
                    val value = input.readInt().toLong() and 0xFFFF_FFFFL
                    // bit31 恒为 0，且 key 必须严格单调递增、value 必须为正。
                    if (key < 0) return null
                    if (index > 0L && key <= previousKey) return null
                    if (value <= 0L) return null
                    previousKey = key
                    index += 1L
                }
                OfflineMapMetadata(
                    recordCount = recordCount,
                    builtAtSec = builtAtSec,
                    fileSizeBytes = length,
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val FILE_NAME: String = "douban_tmdb_map.bin"
        const val MAGIC: Int = 0x4C56444D // "LVDM"
        const val VERSION: Int = 1
        const val HEADER_BYTES: Int = 16
        const val RECORD_BYTES: Int = 8
        const val MAX_TMDB_ID: Int = 0x3FFFFFFF
        const val TMDB_ID_MASK: Int = 0x3FFFFFFF
        const val MAX_DOUBAN_ID: Long = 0xFFFF_FFFFL
    }
}
