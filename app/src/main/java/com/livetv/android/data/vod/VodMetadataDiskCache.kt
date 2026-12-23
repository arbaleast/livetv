package com.livetv.android.data.vod

import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * 元数据磁盘缓存（`cacheDir/vod_metadata/`，纯 JVM 可测）。
 *
 * 沿用 `VodCatalogSnapshotStore` 原子写盘风格（先写临时文件再 `renameTo`），
 * 仅保存脱敏后的元数据 JSON/文本载荷与写入时间戳，严禁保存凭据、Token 或签名流地址。
 */
class VodMetadataDiskCache(
    private val dir: File,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    init {
        require(ttlMs > 0L) { "ttlMs must be positive" }
    }

    private val lock = Any()

    fun put(cacheKey: String, payload: String): Boolean = synchronized(lock) {
        if (cacheKey.isBlank() || payload.isBlank()) return false
        if (!dir.isDirectory && !dir.mkdirs()) return false
        val target = fileFor(cacheKey)
        val tmp = File(dir, "${target.name}.tmp${System.nanoTime()}")
        val content = "$HEADER_V1\n${clockMs()}\n$payload"
        return try {
            tmp.writeText(content, Charsets.UTF_8)
            if (tmp.renameTo(target)) true else {
                tmp.delete()
                false
            }
        } catch (_: IOException) {
            tmp.delete()
            false
        }
    }

    fun get(cacheKey: String): String? = synchronized(lock) {
        if (cacheKey.isBlank()) return null
        val target = fileFor(cacheKey)
        if (!target.isFile) return null
        val raw = try {
            target.readText(Charsets.UTF_8)
        } catch (_: IOException) {
            target.delete()
            return null
        }
        val firstNl = raw.indexOf('\n')
        val secondNl = if (firstNl >= 0) raw.indexOf('\n', firstNl + 1) else -1
        if (firstNl < 0 || secondNl < 0) {
            target.delete()
            return null
        }
        val header = raw.substring(0, firstNl)
        val savedAt = raw.substring(firstNl + 1, secondNl).toLongOrNull()
        val now = clockMs()
        if (header != HEADER_V1 || savedAt == null || savedAt > now || now - savedAt >= ttlMs) {
            target.delete()
            return null
        }
        return raw.substring(secondNl + 1)
    }

    fun hasFresh(cacheKey: String): Boolean = get(cacheKey) != null

    fun hasAnyCache(): Boolean = synchronized(lock) {
        dir.listFiles()?.any { it.isFile && it.name.endsWith(".cache") } == true
    }

    fun remove(cacheKey: String) {
        synchronized(lock) {
            if (cacheKey.isBlank()) return
            fileFor(cacheKey).delete()
        }
    }

    fun clear() = synchronized(lock) {
        dir.listFiles()?.forEach { it.delete() }
    }

    private fun fileFor(cacheKey: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(cacheKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(32)
        return File(dir, "meta_$digest.cache")
    }

    companion object {
        const val CACHE_DIR_NAME: String = "vod_metadata"
        const val DEFAULT_TTL_MS: Long = 6L * 60L * 60L * 1000L
        private const val HEADER_V1: String = "VODMETA1"
    }
}
