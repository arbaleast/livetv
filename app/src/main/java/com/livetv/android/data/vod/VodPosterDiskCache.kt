package com.livetv.android.data.vod

import java.io.File
import java.io.IOException

/**
 * 海报磁盘 LRU 缓存（`cacheDir/vod_posters/`，纯 JVM 可测）。
 *
 * 只存图片原始字节，文件名为规范化地址的 `SHA-256`；先写临时文件再原子改名，写盘中断不留半截文件。
 * 条目有效期与淘汰顺序都以 `lastModified`（写入时间）为准：超过有效期或时间戳落在未来
 * （时钟回拨）即视为过期并删除；总量超过 [maxBytes] 时从最旧条目起淘汰，直到不高于 [lowWaterBytes]。
 *
 * 阈值全部由调用方注入，不在本类写死，权威值见 `VodHostWiring`。
 */
class VodPosterDiskCache(
    private val dir: File,
    private val maxBytes: Long,
    private val lowWaterBytes: Long,
    private val ttlMs: Long,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {

    private val lock = Any()

    fun get(url: String): ByteArray? = synchronized(lock) {
        val file = fileFor(url) ?: return null
        if (!file.isFile) return null
        val age = clockMs() - file.lastModified()
        if (age < 0 || age > ttlMs) {
            file.delete()
            return null
        }
        return try {
            file.readBytes()
        } catch (_: IOException) {
            file.delete()
            null
        }
    }

    fun put(url: String, bytes: ByteArray): Boolean = synchronized(lock) {
        val target = fileFor(url) ?: return false
        if (bytes.isEmpty() || bytes.size > maxBytes) return false
        if (!dir.isDirectory && !dir.mkdirs()) return false
        val tmp = File(dir, "${target.name}$TMP_SUFFIX${System.nanoTime()}")
        return try {
            tmp.writeBytes(bytes)
            tmp.setLastModified(clockMs())
            if (!tmp.renameTo(target)) {
                tmp.delete()
                false
            } else {
                trimLocked()
                true
            }
        } catch (_: IOException) {
            tmp.delete()
            false
        }
    }

    fun remove(url: String) {
        synchronized(lock) { fileFor(url)?.delete() }
    }

    fun totalBytes(): Long = synchronized(lock) { entries().sumOf { it.length() } }

    private fun trimLocked() {
        val now = clockMs()
        dir.listFiles()?.filter { it.name.contains(TMP_SUFFIX) && now - it.lastModified() > STALE_TMP_MS }
            ?.forEach { it.delete() }
        val files = entries().sortedBy { it.lastModified() }
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        for (file in files) {
            if (total <= lowWaterBytes) break
            val size = file.length()
            if (file.delete()) total -= size
        }
    }

    private fun entries(): List<File> =
        dir.listFiles()?.filter { it.isFile && !it.name.contains(TMP_SUFFIX) }.orEmpty()

    private fun fileFor(url: String): File? {
        val name = VodPosterCacheKey.fileName(url)
        if (VodPosterCacheKey.normalize(url).isEmpty()) return null
        return File(dir, name)
    }

    private companion object {
        const val TMP_SUFFIX = ".tmp"
        const val STALE_TMP_MS = 10 * 60 * 1000L
    }
}
