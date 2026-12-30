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

/** 元数据磁盘缓存命名空间池；池间独立容量与 LRU。 */
enum class VodMetadataCachePool {
    CATALOG,
    TMDB_DETAIL,
    DOUBAN_DETAIL,
    LEGACY,
}

/**
 * 元数据持久化磁盘缓存（`filesDir/vod_metadata/`，纯 JVM 可测）。
 *
 * - 按命名空间分池：目录、TMDB 详情与分季、豆瓣原始详情各自独立容量与 LRU；
 * - 采用临时文件 + `renameTo` 原子写入防损坏；
 * - 支持 fresh / stale / expired 三态（SWR）；
 * - 兼容旧版扁平 `meta_*.cache` 文件读取，旧文件损坏时安全清理；
 * - 写入前强制校验禁止落盘 Token、Cookie、Authorization 头或签名流 URL 查询参数。
 */
class VodMetadataDiskCache(
    private val dir: File,
    private val ttlMs: Long = CATALOG_FRESH_TTL_MS,
    private val maxRetentionMs: Long = DEFAULT_MAX_RETENTION_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clockMs: () -> Long = System::currentTimeMillis,
    /**
     * 读取命中后的 LRU 时间戳刷新阈值：仅在距上次修改超过该阈值时写回 mtime，
     * 保留 LRU 语义同时避免高频读放大为高频写 IO。0 表示每次读取都刷新。
     */
    private val lruTouchThresholdMs: Long = DEFAULT_LRU_TOUCH_THRESHOLD_MS,
    private val catalogMaxEntries: Int = CATALOG_MAX_ENTRIES,
    private val tmdbDetailMaxEntries: Int = TMDB_DETAIL_MAX_ENTRIES,
    private val doubanDetailMaxEntries: Int = DOUBAN_DETAIL_MAX_ENTRIES,
    /**
     * 可选失效通知：参数为被覆写/移除的 doubanId；null 表示清空整个 overlay LRU
     * （clear 或 DOUBAN_DETAIL trim 驱逐时无法从哈希文件名反查 id，采取全清）。
     */
    private val onDoubanDetailInvalidated: ((String?) -> Unit)? = null,
) {
    init {
        require(ttlMs > 0L) { "ttlMs must be positive" }
        require(maxRetentionMs >= ttlMs) { "maxRetentionMs must be >= ttlMs" }
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(lruTouchThresholdMs >= 0L) { "lruTouchThresholdMs must be non-negative" }
        require(catalogMaxEntries > 0) { "catalogMaxEntries must be positive" }
        require(tmdbDetailMaxEntries > 0) { "tmdbDetailMaxEntries must be positive" }
        require(doubanDetailMaxEntries > 0) { "doubanDetailMaxEntries must be positive" }
    }

    /** 每个命名空间独立锁；不同池的 IO 可并行，且禁止在持有一个池锁时获取另一个池锁。 */
    private val poolLocks: Map<VodMetadataCachePool, Any> =
        VodMetadataCachePool.values().associateWith { Any() }

    /** 仅记录本进程写入过的 DOUBAN_DETAIL 文件名 -> doubanId，由 DOUBAN_DETAIL 池锁保护。 */
    private val doubanIdByFileName = HashMap<String, String>()

    private fun lockFor(pool: VodMetadataCachePool): Any = poolLocks.getValue(pool)

    fun put(cacheKey: String, payload: String, maxAgeSec: Long? = null): Boolean {
        if (cacheKey.isBlank() || payload.isBlank()) return false
        if (containsForbiddenSecret(cacheKey) || containsForbiddenSecret(payload)) return false
        val pool = poolOf(cacheKey)
        val target = fileFor(pool, cacheKey)
        val tmp = File(dir, "${target.name}.tmp${System.nanoTime()}")
        val doubanId = if (pool == VodMetadataCachePool.DOUBAN_DETAIL) {
            cacheKey.removePrefix(DOUBAN_DETAIL_PREFIX)
        } else {
            null
        }
        var written = false
        val invalidated: List<String?> = synchronized(lockFor(pool)) {
            if (!dir.isDirectory && !dir.mkdirs()) return false
            val now = clockMs()
            val maxAgeMs = resolveMaxAgeMs(maxAgeSec)
            val content = "$HEADER_V2\n$now\n$maxAgeMs\n$payload"
            try {
                tmp.writeText(content, Charsets.UTF_8)
                tmp.setLastModified(now)
                if (tmp.renameTo(target)) {
                    written = true
                    target.setLastModified(now)
                    legacyFileFor(cacheKey).takeIf { it.isFile }?.delete()
                    if (pool == VodMetadataCachePool.DOUBAN_DETAIL) {
                        doubanIdByFileName[target.name] = doubanId.orEmpty()
                    }
                    val trimmed = trimPoolLocked(pool)
                    if (pool == VodMetadataCachePool.DOUBAN_DETAIL) trimmed + doubanId else trimmed
                } else {
                    tmp.delete()
                    emptyList()
                }
            } catch (_: IOException) {
                tmp.delete()
                emptyList()
            }
        }
        // 失效通知必须在释放池锁后触发，避免回调重新进入缓存/overlay 导致跨池嵌套。
        val callback = onDoubanDetailInvalidated
        if (callback != null && invalidated.isNotEmpty()) {
            invalidated.forEach { callback(it) }
        }
        return written
    }

    /**
     * SWR 读取：返回 fresh 或 stale 条目；仅在文件缺失、损坏、时钟倒拨或超过保留期时返回 null 并清理。
     */
    fun getEntry(
        cacheKey: String,
        freshTtlMs: Long? = null,
    ): VodMetadataCacheEntry? {
        if (cacheKey.isBlank()) return null
        val pool = poolOf(cacheKey)
        return synchronized(lockFor(pool)) {
            val now = clockMs()
            val effectiveFreshTtl = freshTtlMs ?: defaultFreshTtlFor(pool)
            val target = fileFor(pool, cacheKey)
            val fromTarget = target.isFile
            val file = if (fromTarget) target else legacyFileFor(cacheKey)
            if (!file.isFile) return@synchronized null
            val entry = readEntry(file, now, effectiveFreshTtl)
            if (entry == null) {
                file.delete()
                return@synchronized null
            }
            // 超阈值刷新：保留访问顺序语义，但 24h 内不把每次命中放大为一次 mtime 写。
            if (now - file.lastModified() >= lruTouchThresholdMs) {
                file.setLastModified(now)
            }
            entry
        }
    }

    /** 兼容严格 TTL 读取：仅返回未过 [ttlMs] 的 fresh 载荷；过期条目同步清理。 */
    fun get(cacheKey: String): String? {
        val entry = getEntry(cacheKey, freshTtlMs = ttlMs) ?: return null
        if (entry.freshness != VodMetadataCacheFreshness.FRESH) {
            remove(cacheKey)
            return null
        }
        return entry.payload
    }

    fun hasFresh(cacheKey: String): Boolean =
        getEntry(cacheKey)?.freshness == VodMetadataCacheFreshness.FRESH

    fun hasAnyCache(): Boolean =
        dir.listFiles()?.any { it.isFile && it.name.endsWith(".cache") } == true

    fun remove(cacheKey: String) {
        if (cacheKey.isBlank()) return
        val pool = poolOf(cacheKey)
        val doubanId = if (pool == VodMetadataCachePool.DOUBAN_DETAIL) {
            cacheKey.removePrefix(DOUBAN_DETAIL_PREFIX)
        } else {
            null
        }
        synchronized(lockFor(pool)) {
            val target = fileFor(pool, cacheKey)
            target.delete()
            doubanIdByFileName.remove(target.name)
            legacyFileFor(cacheKey).takeIf { it.isFile }?.delete()
        }
        if (pool == VodMetadataCachePool.DOUBAN_DETAIL) {
            onDoubanDetailInvalidated?.invoke(doubanId)
        }
    }

    fun clear() {
        // 逐池加锁清理，绝不嵌套持有多个池锁；每一池只处理自己的文件前缀。
        VodMetadataCachePool.values().forEach { pool ->
            synchronized(lockFor(pool)) {
                filesForPoolLocked(pool).forEach { it.deleteRecursively() }
                if (pool == VodMetadataCachePool.DOUBAN_DETAIL) {
                    doubanIdByFileName.clear()
                }
            }
        }
        onDoubanDetailInvalidated?.invoke(null)
    }

    /** 静默清理旧 `cacheDir/vod_metadata/` 迁移残留目录。 */
    fun cleanLegacyDirectory(legacyDir: File) {
        if (legacyDir == dir || !legacyDir.exists()) return
        runCatching { legacyDir.deleteRecursively() }
    }

    /** 暴露池归属，便于测试与诊断；不改变缓存淘汰状态。 */
    fun poolOf(cacheKey: String): VodMetadataCachePool = when {
        cacheKey.startsWith("douban:detail:") -> VodMetadataCachePool.DOUBAN_DETAIL
        cacheKey.startsWith("tmdb:detail:") || cacheKey.startsWith("tmdb:season:") ->
            VodMetadataCachePool.TMDB_DETAIL
        cacheKey.startsWith("tmdb:discover:") ||
            cacheKey.startsWith("tmdb:search:") ||
            cacheKey.startsWith("tmdb:catalog:") ||
            cacheKey == "tmdb_hot_zh_tv" ||
            cacheKey == "tmdb_hot_trending" -> VodMetadataCachePool.CATALOG
        else -> VodMetadataCachePool.LEGACY
    }

    private fun readEntry(
        file: File,
        now: Long,
        freshTtlMs: Long,
    ): VodMetadataCacheEntry? {
        val raw = try {
            file.readText(Charsets.UTF_8)
        } catch (_: IOException) {
            return null
        }
        val firstNl = raw.indexOf('\n')
        if (firstNl < 0) return null
        val header = raw.substring(0, firstNl)
        val secondNl = raw.indexOf('\n', firstNl + 1)
        if (secondNl < 0) return null
        val savedAt = raw.substring(firstNl + 1, secondNl).toLongOrNull() ?: return null
        val entryMaxAgeMs: Long
        val payload: String
        when (header) {
            HEADER_V1 -> {
                entryMaxAgeMs = maxRetentionMs
                payload = raw.substring(secondNl + 1)
            }
            HEADER_V2 -> {
                val thirdNl = raw.indexOf('\n', secondNl + 1)
                if (thirdNl < 0) return null
                val rawMaxAge = raw.substring(secondNl + 1, thirdNl).toLongOrNull() ?: return null
                entryMaxAgeMs = rawMaxAge.coerceAtLeast(1L)
                payload = raw.substring(thirdNl + 1)
            }
            else -> return null
        }
        if (savedAt > now) return null
        val ageMs = now - savedAt
        val effectiveRetentionMs = minOf(entryMaxAgeMs, maxRetentionMs)
        if (ageMs >= effectiveRetentionMs) return null
        if (payload.isBlank() || containsForbiddenSecret(payload)) return null
        val freshness = if (ageMs < freshTtlMs) {
            VodMetadataCacheFreshness.FRESH
        } else {
            VodMetadataCacheFreshness.STALE
        }
        return VodMetadataCacheEntry(payload = payload, savedAtMs = savedAt, freshness = freshness)
    }

    private fun resolveMaxAgeMs(maxAgeSec: Long?): Long {
        if (maxAgeSec == null) return maxRetentionMs
        val maxAllowedMs = minOf(DOUBAN_CACHE_MAX_MAX_AGE_MS, maxRetentionMs)
        val minAllowedMs = minOf(DOUBAN_CACHE_MIN_MAX_AGE_MS, maxAllowedMs)
        return (maxAgeSec * 1_000L).coerceIn(minAllowedMs, maxAllowedMs)
    }

    private fun defaultFreshTtlFor(pool: VodMetadataCachePool): Long = when (pool) {
        VodMetadataCachePool.CATALOG -> CATALOG_FRESH_TTL_MS
        VodMetadataCachePool.TMDB_DETAIL -> DETAIL_FRESH_TTL_MS
        VodMetadataCachePool.DOUBAN_DETAIL -> DOUBAN_DETAIL_FRESH_TTL_MS
        VodMetadataCachePool.LEGACY -> ttlMs
    }

    private fun containsForbiddenSecret(text: String): Boolean =
        FORBIDDEN_SECRET_PATTERNS.any { it.containsMatchIn(text) }

    private fun fileFor(pool: VodMetadataCachePool, cacheKey: String): File {
        val prefix = when (pool) {
            VodMetadataCachePool.CATALOG -> "catalog"
            VodMetadataCachePool.TMDB_DETAIL -> "tmdb_detail"
            VodMetadataCachePool.DOUBAN_DETAIL -> "douban_detail"
            VodMetadataCachePool.LEGACY -> "legacy"
        }
        return File(dir, "${prefix}_${digest(cacheKey)}.cache")
    }

    private fun legacyFileFor(cacheKey: String): File =
        File(dir, "meta_${digest(cacheKey)}.cache")

    private fun digest(cacheKey: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(cacheKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(32)

    private fun poolPrefixes(pool: VodMetadataCachePool): List<String> = when (pool) {
        VodMetadataCachePool.CATALOG -> listOf("catalog_")
        VodMetadataCachePool.TMDB_DETAIL -> listOf("tmdb_detail_")
        VodMetadataCachePool.DOUBAN_DETAIL -> listOf("douban_detail_")
        VodMetadataCachePool.LEGACY -> listOf("legacy_", "meta_")
    }

    /** 当前池的普通缓存文件（不含其余池），调用方必须持有对应池锁。 */
    private fun filesForPoolLocked(pool: VodMetadataCachePool): List<File> {
        val prefixes = poolPrefixes(pool)
        return dir.listFiles()
            ?.filter { file ->
                prefixes.any { prefix -> file.name.startsWith(prefix) }
            }
            .orEmpty()
    }

    private fun trimPoolLocked(pool: VodMetadataCachePool): List<String?> {
        val cap = when (pool) {
            VodMetadataCachePool.CATALOG -> catalogMaxEntries
            VodMetadataCachePool.TMDB_DETAIL -> tmdbDetailMaxEntries
            VodMetadataCachePool.DOUBAN_DETAIL -> doubanDetailMaxEntries
            VodMetadataCachePool.LEGACY -> maxEntries
        }
        val files = filesForPoolLocked(pool)
            .filter { it.isFile && it.name.endsWith(".cache") }
        if (files.size <= cap) return emptyList()
        val removed = mutableListOf<String?>()
        files.sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
            .take(files.size - cap)
            .forEach { file ->
                if (file.delete() && pool == VodMetadataCachePool.DOUBAN_DETAIL) {
                    // 已知 id 精准移除；跨进程遗留文件无法反查时返回 null 由调用方全清。
                    removed.add(doubanIdByFileName.remove(file.name))
                }
            }
        return removed
    }

    companion object {
        const val CACHE_DIR_NAME: String = "vod_metadata"
        private const val DOUBAN_DETAIL_PREFIX: String = "douban:detail:"

        /** 发现页分类列表 fresh 窗口：6 小时。 */
        const val CATALOG_FRESH_TTL_MS: Long = 6L * 60L * 60L * 1000L

        /** 作品详情与分季剧集 fresh 窗口：7 天。 */
        const val DETAIL_FRESH_TTL_MS: Long = 7L * 24L * 60L * 60L * 1000L

        /** 豆瓣原始详情 fresh 窗口：7 天。 */
        const val DOUBAN_DETAIL_FRESH_TTL_MS: Long = 7L * 24L * 60L * 60L * 1000L

        /** stale 最大保留窗口：30 天（超限按 expired 清理）。 */
        const val DEFAULT_MAX_RETENTION_MS: Long = 30L * 24L * 60L * 60L * 1000L

        /** 旧版扁平原语键池上限；保留原构造参数兼容既有调用方。 */
        const val DEFAULT_MAX_ENTRIES: Int = 128

        /** 读取命中后仅在超过该阈值时刷新 mtime，避免把每次读取放大为写 IO。 */
        const val DEFAULT_LRU_TOUCH_THRESHOLD_MS: Long = 24L * 60L * 60L * 1000L

        const val CATALOG_MAX_ENTRIES: Int = 64
        const val TMDB_DETAIL_MAX_ENTRIES: Int = 128
        const val DOUBAN_DETAIL_MAX_ENTRIES: Int = 384

        const val DOUBAN_CACHE_MIN_MAX_AGE_MS: Long = 60L * 60L * 1000L
        const val DOUBAN_CACHE_MAX_MAX_AGE_MS: Long = 30L * 24L * 60L * 60L * 1000L
        const val DOUBAN_CACHE_MIN_MAX_AGE_SEC: Long = 3_600L
        const val DOUBAN_CACHE_MAX_MAX_AGE_SEC: Long = 2_592_000L

        const val DEFAULT_TTL_MS: Long = CATALOG_FRESH_TTL_MS
        private const val HEADER_V1: String = "VODMETA1"
        private const val HEADER_V2: String = "VODMETA2"

        private val FORBIDDEN_SECRET_PATTERNS = listOf(
            Regex("""(?i)\bAuthorization\s*:"""),
            Regex("""(?i)\bBearer\s+[A-Za-z0-9._-]{10,}"""),
            Regex("""(?i)\b(?:Set-)?Cookie\s*:"""),
            Regex("""(?i)tmdb_read_access_token"""),
            Regex("""(?i)[?&](?:token|signature|sig|expires|auth)=[^&\s]+"""),
        )
    }
}
