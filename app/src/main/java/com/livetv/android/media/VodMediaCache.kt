package com.livetv.android.media

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.DatabaseProvider
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import com.livetv.android.util.DeviceUtils
import java.io.File
import java.util.UUID

/**
 * HLS 分片磁盘缓存查询输入项（不可变，不含明文签名 URL）。
 */
data class VodCachedSegmentQuery(
    val cacheKey: String,
    val startMs: Long,
    val endMs: Long,
    val byteRangeOffset: Long = 0L,
    val byteRangeLength: Long = C.LENGTH_UNSET.toLong(),
)

/**
 * 单个点播来源的磁盘媒体缓存统计（不可变，不含任何明文 URL 或底层 Cache 实例）。
 */
data class VodCacheSourceStats(
    val siteKey: String,
    val displayName: String,
    val totalBytes: Long,
    val activeBytes: Long,
    val reclaimableBytes: Long,
)

/**
 * 点播媒体缓存只读分组统计快照（恒满足 `totalBytes == activeBytes + reclaimableBytes`）。
 */
data class VodCacheBreakdownSnapshot(
    val totalBytes: Long,
    val activeBytes: Long,
    val reclaimableBytes: Long,
    val maxBytes: Long,
    val sources: List<VodCacheSourceStats>,
)

/**
 * 点播媒体缓存占用与清理结果。
 *
 * [bytesBefore] / [bytesAfter] 为清理前后的磁盘占用字节数，
 * [skippedActiveKeys] 是被活跃播放会话保护而跳过的缓存 key 数。
 */
data class VodCacheClearResult(
    val bytesBefore: Long,
    val bytesAfter: Long,
    val skippedActiveKeys: Int,
) {
    val clearedBytes: Long get() = (bytesBefore - bytesAfter).coerceAtLeast(0L)
}

/**
 * 进程级点播媒体缓存管理器。
 *
 * 只在显式访问时惰性初始化一次，目录不可写、锁冲突或索引损坏时记录日志并返回 `null`，
 * 本进程生命周期内降级为纯在线播放，不反复重试初始化。
 * 所有公开方法线程安全；调用方应在后台 IO 线程触发初始化与清理。
 */
@UnstableApi
class VodMediaCache internal constructor(
    private val appContext: Context?,
    private val cacheDir: File,
    private val maxBytes: Long,
    private val injectedCache: Cache? = null,
    private val databaseProvider: DatabaseProvider? = null,
    /** 仅供单测注入阻塞/慢初始化工厂；生产为 null 走 SimpleCache。 */
    private val cacheFactory: (() -> Cache?)? = null,
) {
    private val lock = Any()
    private val activeSessions = HashMap<String, MutableSet<String>>()

    @Volatile
    private var cache: Cache? = null

    @Volatile
    private var initializationFailed = false

    /** 测试接缝：允许 Step 3b 注入回环地址安全校验，生产始终为 null。 */
    @Volatile
    var urlSafetyCheck: ((String) -> Boolean)? = null

    fun getCacheOrNull(): Cache? {
        injectedCache?.let { return MetadataSanitizingCache(it) }
        cache?.let { return it }
        synchronized(lock) {
            cache?.let { return it }
            if (initializationFailed) return null
            return try {
                if (!ensureWritableDirectory(cacheDir)) {
                    initializationFailed = true
                    null
                } else {
                    val created: Cache = if (cacheFactory != null) {
                        cacheFactory.invoke() ?: error("cacheFactory returned null")
                    } else {
                        val provider = databaseProvider ?: appContext?.let { StandaloneDatabaseProvider(it) }
                        if (provider == null) {
                            initializationFailed = true
                            return null
                        }
                        SimpleCache(
                            cacheDir,
                            LeastRecentlyUsedCacheEvictor(maxBytes),
                            provider,
                        ).also { it.checkInitialization() }
                    }
                    MetadataSanitizingCache(created).also { cache = it }
                }
            } catch (t: Throwable) {
                // 目录锁冲突、SQLite 损坏或只读文件系统：本次进程周期不再重试。
                initializationFailed = true
                cache?.release()
                cache = null
                null
            }
        }
    }

    /**
     * 主线程安全的非阻塞探测：只读已发布引用，不进入初始化锁、不等待后台预热。
     * 未就绪（首次冷启动或 warmUpAsync 仍构造中）立即返回 null，由调用方走纯在线降级。
     */
    fun getCacheIfReadyOrNull(): Cache? {
        injectedCache?.let { return MetadataSanitizingCache(it) }
        return if (initializationFailed) null else cache
    }

    fun getCacheSpaceBytes(): Long = try {
        getCacheOrNull()?.cacheSpace ?: 0L
    } catch (_: Throwable) {
        0L
    }

    fun registerActiveSession(): String {
        val sessionId = UUID.randomUUID().toString()
        synchronized(lock) {
            activeSessions[sessionId] = HashSet()
        }
        return sessionId
    }

    fun recordActiveKey(sessionId: String, key: String) {
        synchronized(lock) {
            activeSessions.getOrPut(sessionId) { HashSet() }.add(key)
        }
    }

    fun unregisterActiveSession(sessionId: String) {
        synchronized(lock) {
            activeSessions.remove(sessionId)
        }
    }

    /**
     * 逐 key 清理非活跃缓存；只对单个 key 调用 [Cache.removeResource]，
     * 绝不对缓存目录或活跃会话资源做递归删除。
     */
    fun clearUnusedResources(): VodCacheClearResult {
        val current = getCacheOrNull() ?: return VodCacheClearResult(0L, 0L, 0)
        val activeKeys = synchronized(lock) {
            activeSessions.values.flatten().toSet()
        }
        val before = getCacheSpaceBytes()
        var skipped = 0
        for (key in current.keys.toList()) {
            if (key in activeKeys) {
                skipped++
                continue
            }
            try {
                current.removeResource(key)
            } catch (_: Throwable) {
                // 单个 key 清理失败不影响其余条目。
            }
        }
        val after = getCacheSpaceBytes()
        return VodCacheClearResult(before, after, skipped)
    }

    /**
     * 批量只读查询 HLS 分片的已落盘时间区间。
     *
     * 仅加一次锁抓取 `cache.keys` 快照做预筛，未命中分片 0 次额外锁查询；
     * 任何内部异常捕获后返回空列表，不影响播放。
     */
    fun queryCachedSegmentIntervals(segments: List<VodCachedSegmentQuery>): List<LongRange> {
        if (segments.isEmpty()) return emptyList()
        return try {
            val current = getCacheOrNull() ?: return emptyList()
            val presentKeys = HashSet(current.keys)
            if (presentKeys.isEmpty()) return emptyList()

            val hitRanges = ArrayList<LongRange>()
            for (seg in segments) {
                if (seg.endMs <= seg.startMs) continue
                if (seg.cacheKey !in presentKeys) continue
                val cached = if (seg.byteRangeLength > 0L) {
                    current.isCached(seg.cacheKey, seg.byteRangeOffset, seg.byteRangeLength)
                } else {
                    val exoLen = ContentMetadata.getContentLength(current.getContentMetadata(seg.cacheKey))
                    if (exoLen > 0L) {
                        current.isCached(seg.cacheKey, 0L, exoLen)
                    } else {
                        current.getCachedSpans(seg.cacheKey).isNotEmpty()
                    }
                }
                if (cached) {
                    hitRanges.add(seg.startMs..seg.endMs)
                }
            }
            if (hitRanges.isEmpty()) return emptyList()
            hitRanges.sortWith(compareBy<LongRange> { it.first }.thenBy { it.last })
            val merged = ArrayList<LongRange>(hitRanges.size)
            var curStart = hitRanges[0].first
            var curEnd = hitRanges[0].last
            for (i in 1 until hitRanges.size) {
                val next = hitRanges[i]
                if (next.first <= curEnd + HLS_SEGMENT_MERGE_GAP_MS) {
                    if (next.last > curEnd) curEnd = next.last
                } else {
                    merged.add(curStart..curEnd)
                    curStart = next.first
                    curEnd = next.last
                }
            }
            merged.add(curStart..curEnd)
            merged
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /**
     * 只读查询 Progressive（MP4 / MKV 等）已落盘字节区间，按 `exo_len` 线性归一化为
     * `[s0, e0, s1, e1, ...]` 打包 `FloatArray`（`[0f, 1f]`）。
     * `exo_len <= 0` 或发生异常时返回空数组。
     */
    fun queryProgressiveCachedFractions(cacheKey: String): FloatArray {
        if (cacheKey.isEmpty()) return FloatArray(0)
        return try {
            val current = getCacheOrNull() ?: return FloatArray(0)
            val exoLen = ContentMetadata.getContentLength(current.getContentMetadata(cacheKey))
            if (exoLen <= 0L) return FloatArray(0)
            val spans = current.getCachedSpans(cacheKey)
            if (spans.isEmpty()) return FloatArray(0)
            val raw = ArrayList<Float>(spans.size * 2)
            for (span in spans) {
                if (!span.isCached || span.length <= 0L) continue
                val startByte = span.position.coerceIn(0L, exoLen)
                val endByte = (span.position + span.length).coerceIn(startByte, exoLen)
                if (endByte <= startByte) continue
                raw.add((startByte.toDouble() / exoLen.toDouble()).toFloat().coerceIn(0f, 1f))
                raw.add((endByte.toDouble() / exoLen.toDouble()).toFloat().coerceIn(0f, 1f))
            }
            if (raw.isEmpty()) return FloatArray(0)
            val packed = FloatArray(raw.size) { raw[it] }
            VodCachedRangeProjector.mergeFractions(packed)
        } catch (_: Throwable) {
            FloatArray(0)
        }
    }

    /**
     * 只读统计点播媒体缓存按来源分组占用，并精确切分活跃占用与可回收占用。
     * 绝不暴露 `SimpleCache` / `CacheSpan` 或明文签名 URL，异常时返回空快照。
     */
    fun queryBreakdownSnapshot(): VodCacheBreakdownSnapshot {
        val current = getCacheOrNull() ?: return VodCacheBreakdownSnapshot(0L, 0L, 0L, maxBytes, emptyList())
        return try {
            val activeKeys = synchronized(lock) {
                activeSessions.values.flatten().toSet()
            }
            val keys = current.keys.toList()
            val bySource = LinkedHashMap<String, LongArray>() // [activeBytes, reclaimableBytes]
            var totalActive = 0L
            var totalReclaimable = 0L
            for (key in keys) {
                val keyBytes = keyCachedBytes(current, key)
                if (keyBytes <= 0L) continue
                val siteKey = extractSiteKey(key)
                val bucket = bySource.getOrPut(siteKey) { LongArray(2) }
                if (key in activeKeys) {
                    bucket[0] += keyBytes
                    totalActive += keyBytes
                } else {
                    bucket[1] += keyBytes
                    totalReclaimable += keyBytes
                }
            }
            val sources = bySource.entries.map { (siteKey, bucket) ->
                val active = bucket[0]
                val reclaimable = bucket[1]
                VodCacheSourceStats(
                    siteKey = siteKey,
                    displayName = displayNameForSiteKey(siteKey),
                    totalBytes = active + reclaimable,
                    activeBytes = active,
                    reclaimableBytes = reclaimable,
                )
            }.sortedByDescending { it.totalBytes }
            VodCacheBreakdownSnapshot(
                totalBytes = totalActive + totalReclaimable,
                activeBytes = totalActive,
                reclaimableBytes = totalReclaimable,
                maxBytes = maxBytes,
                sources = sources,
            )
        } catch (_: Throwable) {
            VodCacheBreakdownSnapshot(0L, 0L, 0L, maxBytes, emptyList())
        }
    }

    /**
     * 按单来源清理非活跃缓存，严格跳过活跃播放 key 与其他来源 key；返回释放字节数。
     */
    fun clearUnusedResourcesBySource(siteKey: String): Long {
        val current = getCacheOrNull() ?: return 0L
        return try {
            val targetSite = siteKey.trim().lowercase().ifEmpty { UNKNOWN_SITE_KEY }
            val activeKeys = synchronized(lock) {
                activeSessions.values.flatten().toSet()
            }
            var freed = 0L
            for (key in current.keys.toList()) {
                if (key in activeKeys) continue
                if (extractSiteKey(key) != targetSite) continue
                val bytes = keyCachedBytes(current, key)
                try {
                    current.removeResource(key)
                    freed += bytes
                } catch (_: Throwable) {
                    // 单个 key 清理失败不影响其余条目。
                }
            }
            freed
        } catch (_: Throwable) {
            0L
        }
    }

    /**
     * 运行期调小上限时的安全 LRU 裁切：绝不 `release()` 或重建活跃 `SimpleCache`，
     * 按非活跃 key 的最大 `lastTouchTimestamp` 升序（最久未访问优先）逐 key 移除，
     * 直到总占用 `<= newMaxBytes` 或无非活跃 key 可回收；返回释放字节数。
     */
    fun trimUnusedResourcesToMaxBytes(newMaxBytes: Long): Long {
        val targetMax = newMaxBytes.coerceAtLeast(0L)
        val current = getCacheOrNull() ?: return 0L
        return try {
            val activeKeys = synchronized(lock) {
                activeSessions.values.flatten().toSet()
            }
            val allKeys = current.keys.toList()
            var totalBytes = 0L
            val candidates = ArrayList<Triple<String, Long, Long>>() // (key, lastTouch, bytes)
            for (key in allKeys) {
                val spans = current.getCachedSpans(key)
                var keyBytes = 0L
                var latestTouch = Long.MIN_VALUE
                for (span in spans) {
                    if (!span.isCached || span.length <= 0L) continue
                    keyBytes += span.length
                    if (span.lastTouchTimestamp > latestTouch) {
                        latestTouch = span.lastTouchTimestamp
                    }
                }
                if (keyBytes <= 0L) continue
                totalBytes += keyBytes
                if (key !in activeKeys) {
                    candidates.add(Triple(key, latestTouch, keyBytes))
                }
            }
            if (totalBytes <= targetMax || candidates.isEmpty()) return 0L
            candidates.sortBy { it.second } // 最久未访问优先
            var freed = 0L
            for ((key, _, bytes) in candidates) {
                if (totalBytes - freed <= targetMax) break
                try {
                    current.removeResource(key)
                    freed += bytes
                } catch (_: Throwable) {
                    // 单个 key 移除失败不影响其余条目。
                }
            }
            freed
        } catch (_: Throwable) {
            0L
        }
    }

    private fun keyCachedBytes(current: Cache, key: String): Long {
        var sum = 0L
        for (span in current.getCachedSpans(key)) {
            if (span.isCached && span.length > 0L) {
                sum += span.length
            }
        }
        return sum
    }

    private fun ensureWritableDirectory(dir: File): Boolean {
        if (dir.exists()) return dir.isDirectory && dir.canWrite()
        return dir.mkdirs() || (dir.exists() && dir.isDirectory && dir.canWrite())
    }

    companion object {
        private const val SUBDIR_NAME = "vod_media_cache"
        private const val UNKNOWN_SITE_KEY = "unknown"
        private const val HLS_SEGMENT_MERGE_GAP_MS = 150L
        const val DEFAULT_MOBILE_MAX_BYTES = 384L * 1024L * 1024L
        const val DEFAULT_TV_MAX_BYTES = 192L * 1024L * 1024L

        @Volatile
        private var instance: VodMediaCache? = null

        private val warmUpScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

        @Volatile
        private var lastWarmUpDurationMs: Long = -1L

        private val warmUpExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "livetv-vod-cache-warmup").apply { isDaemon = true }
        }

        /** 只读预热耗时（ms）；尚未完成时返回 -1L。 */
        fun lastWarmUpDurationMs(): Long = lastWarmUpDurationMs

        /**
         * 在后台 IO 线程幂等预热 SimpleCache，避免首次进入点播播放页时冷启扫描与建库抖动。
         * 仅捕获 applicationContext，严禁在主线程同步调用 [getCacheOrNull]。
         */
        fun warmUpAsync(context: Context): Boolean {
            if (!warmUpScheduled.compareAndSet(false, true)) return false
            val appContext = context.applicationContext
            try {
                warmUpExecutor.execute {
                    val startNs = System.nanoTime()
                    try {
                        getInstance(appContext).getCacheOrNull()
                    } catch (_: Throwable) {
                        // 失败沿用进程周期降级语义，不重复建库。
                    } finally {
                        lastWarmUpDurationMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
                    }
                }
                return true
            } catch (_: Throwable) {
                warmUpScheduled.set(false)
                return false
            }
        }

        internal fun resetWarmUpForTesting() {
            warmUpScheduled.set(false)
            lastWarmUpDurationMs = -1L
        }

        fun defaultMaxBytes(isTv: Boolean): Long =
            if (isTv) DEFAULT_TV_MAX_BYTES else DEFAULT_MOBILE_MAX_BYTES

        /** 从 `vod:v1:<kind>:<sanitizedSiteKey>:<hash>` 提取来源标识，异常格式回落 `"unknown"`。 */
        internal fun extractSiteKey(cacheKey: String): String {
            val parts = cacheKey.split(':')
            if (parts.size != 5 || parts[0] != "vod" || parts[1] != "v1") return UNKNOWN_SITE_KEY
            val raw = parts[3].trim().lowercase()
            return raw.ifEmpty { UNKNOWN_SITE_KEY }
        }

        internal fun displayNameForSiteKey(siteKey: String): String =
            if (siteKey == UNKNOWN_SITE_KEY) {
                "其他来源"
            } else {
                com.livetv.android.domain.vod.readableVodSourceDisplayName(siteKey)
            }

        @Volatile
        private var mobileMaxBytesProvider: ((Context) -> Long)? = null

        /** 由应用宿主注入移动端缓存上限读取器，避免 media 层反向依赖 ui 层偏好类。 */
        fun configureMobileMaxBytesProvider(provider: (Context) -> Long) {
            mobileMaxBytesProvider = provider
        }

        fun getInstance(context: Context): VodMediaCache {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                val appContext = context.applicationContext
                val isTv = runCatching { DeviceUtils.isTvDevice(appContext) }.getOrDefault(false)
                val configuredMaxBytes = if (isTv) {
                    DEFAULT_TV_MAX_BYTES
                } else {
                    mobileMaxBytesProvider?.invoke(appContext) ?: DEFAULT_MOBILE_MAX_BYTES
                }
                return VodMediaCache(
                    appContext = appContext,
                    cacheDir = File(appContext.cacheDir, SUBDIR_NAME),
                    maxBytes = configuredMaxBytes,
                ).also { instance = it }
            }
        }

        /** 测试接缝：Step 3b 注入自定义目录/容量/故障 Cache 后替换进程单例。 */
        fun installForTesting(manager: VodMediaCache?) {
            synchronized(this) {
                instance = manager
            }
        }
    }
}
