package com.livetv.android.data.vod

import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** 元数据磁盘缓存新鲜度状态（SWR 契约）。 */
enum class VodMetadataCacheFreshness {
    FRESH,
    STALE,
}

/** 磁盘缓存命中条目（含写入时间戳与 fresh / stale 状态）。 */
data class VodMetadataCacheEntry(
    val payload: String,
    val savedAtMs: Long,
    val freshness: VodMetadataCacheFreshness,
)

/**
 * 元数据持久化磁盘缓存（`filesDir/vod_metadata/`，纯 JVM 可测）。
 *
 * - 采用临时文件 + `renameTo` 原子写入防损坏；
 * - 条目数超过 [maxEntries] 时按最近访问时间淘汰最旧条目；
 * - 支持 fresh / stale / expired 三态（SWR）：未过 fresh 窗口返回 [VodMetadataCacheFreshness.FRESH]，
 *   超过 fresh 窗口但仍在保留窗口内返回 [VodMetadataCacheFreshness.STALE] 且保留原文件不删除，
 *   超过最大保留期或损坏时清理并返回 null；
 * - 写入前强制校验禁止落盘 Token、Cookie、Authorization 头或签名流 URL 查询参数。
 */
class VodMetadataDiskCache(
    private val dir: File,
    private val ttlMs: Long = CATALOG_FRESH_TTL_MS,
    private val maxRetentionMs: Long = DEFAULT_MAX_RETENTION_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    init {
        require(ttlMs > 0L) { "ttlMs must be positive" }
        require(maxRetentionMs >= ttlMs) { "maxRetentionMs must be >= ttlMs" }
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    private val lock = Any()

    fun put(cacheKey: String, payload: String): Boolean = synchronized(lock) {
        if (cacheKey.isBlank() || payload.isBlank()) return false
        if (containsForbiddenSecret(cacheKey) || containsForbiddenSecret(payload)) return false
        if (!dir.isDirectory && !dir.mkdirs()) return false
        val target = fileFor(cacheKey)
        val tmp = File(dir, "${target.name}.tmp${System.nanoTime()}")
        val content = "$HEADER_V1\n${clockMs()}\n$payload"
        return try {
            tmp.writeText(content, Charsets.UTF_8)
            tmp.setLastModified(clockMs())
            if (tmp.renameTo(target)) {
                target.setLastModified(clockMs())
                trimLocked()
                true
            } else {
                tmp.delete()
                false
            }
        } catch (_: IOException) {
            tmp.delete()
            false
        }
    }

    /**
     * SWR 读取：返回 fresh 或 stale 条目；仅在文件缺失、损坏、时钟倒拨或超过 [maxRetentionMs] 时返回 null 并清理。
     */
    fun getEntry(
        cacheKey: String,
        freshTtlMs: Long = ttlMs,
    ): VodMetadataCacheEntry? = synchronized(lock) {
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
        if (header != HEADER_V1 || savedAt == null || savedAt > now) {
            target.delete()
            return null
        }
        val ageMs = now - savedAt
        if (ageMs >= maxRetentionMs) {
            target.delete()
            return null
        }
        val payload = raw.substring(secondNl + 1)
        if (payload.isBlank() || containsForbiddenSecret(payload)) {
            target.delete()
            return null
        }
        target.setLastModified(now)
        val freshness = if (ageMs < freshTtlMs) {
            VodMetadataCacheFreshness.FRESH
        } else {
            VodMetadataCacheFreshness.STALE
        }
        return VodMetadataCacheEntry(payload = payload, savedAtMs = savedAt, freshness = freshness)
    }

    /** 兼容严格 TTL 读取：仅返回未过 [ttlMs] 的 fresh 载荷；过期条目同步清理。 */
    fun get(cacheKey: String): String? = synchronized(lock) {
        val entry = getEntry(cacheKey, freshTtlMs = ttlMs) ?: return null
        if (entry.freshness != VodMetadataCacheFreshness.FRESH) {
            fileFor(cacheKey).delete()
            return null
        }
        return entry.payload
    }

    fun hasFresh(cacheKey: String): Boolean =
        getEntry(cacheKey, freshTtlMs = ttlMs)?.freshness == VodMetadataCacheFreshness.FRESH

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

    /** 静默清理旧 `cacheDir/vod_metadata/` 迁移残留目录。 */
    fun cleanLegacyDirectory(legacyDir: File) {
        if (legacyDir == dir || !legacyDir.exists()) return
        runCatching { legacyDir.deleteRecursively() }
    }

    private fun containsForbiddenSecret(text: String): Boolean =
        FORBIDDEN_SECRET_PATTERNS.any { it.containsMatchIn(text) }

    private fun fileFor(cacheKey: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(cacheKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(32)
        return File(dir, "meta_$digest.cache")
    }

    private fun trimLocked() {
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".cache") } ?: return
        if (files.size <= maxEntries) return
        files.sortedBy { it.lastModified() }
            .take(files.size - maxEntries)
            .forEach { it.delete() }
    }

    companion object {
        const val CACHE_DIR_NAME: String = "vod_metadata"

        /** 发现页分类列表 fresh 窗口：6 小时（6–12 小时契约内）。 */
        const val CATALOG_FRESH_TTL_MS: Long = 6L * 60L * 60L * 1000L

        /** 作品详情与分季剧集 fresh 窗口：7 天。 */
        const val DETAIL_FRESH_TTL_MS: Long = 7L * 24L * 60L * 60L * 1000L

        /** stale 最大保留窗口：30 天（超限按 expired 清理）。 */
        const val DEFAULT_MAX_RETENTION_MS: Long = 30L * 24L * 60L * 60L * 1000L

        /** 元数据磁盘缓存条目数上限，超出时按最近访问时间淘汰最旧条目。 */
        const val DEFAULT_MAX_ENTRIES: Int = 128

        const val DEFAULT_TTL_MS: Long = CATALOG_FRESH_TTL_MS
        private const val HEADER_V1: String = "VODMETA1"

        private val FORBIDDEN_SECRET_PATTERNS = listOf(
            Regex("""(?i)\bAuthorization\s*:"""),
            Regex("""(?i)\bBearer\s+[A-Za-z0-9._-]{10,}"""),
            Regex("""(?i)\b(?:Set-)?Cookie\s*:"""),
            Regex("""(?i)tmdb_read_access_token"""),
            Regex("""(?i)[?&](?:token|signature|sig|expires|auth)=[^&\s]+"""),
        )
    }
}
