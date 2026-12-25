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
                    val provider = databaseProvider ?: appContext?.let { StandaloneDatabaseProvider(it) }
                    if (provider == null) {
                        initializationFailed = true
                        return null
                    }
                    val created = SimpleCache(
                        cacheDir,
                        LeastRecentlyUsedCacheEvictor(maxBytes),
                        provider,
                    )
                    created.checkInitialization()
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

    private fun ensureWritableDirectory(dir: File): Boolean {
        if (dir.exists()) return dir.isDirectory && dir.canWrite()
        return dir.mkdirs() || (dir.exists() && dir.isDirectory && dir.canWrite())
    }

    companion object {
        private const val SUBDIR_NAME = "vod_media_cache"
        private const val HLS_SEGMENT_MERGE_GAP_MS = 150L
        const val DEFAULT_MOBILE_MAX_BYTES = 384L * 1024L * 1024L
        const val DEFAULT_TV_MAX_BYTES = 192L * 1024L * 1024L

        @Volatile
        private var instance: VodMediaCache? = null

        fun defaultMaxBytes(isTv: Boolean): Long =
            if (isTv) DEFAULT_TV_MAX_BYTES else DEFAULT_MOBILE_MAX_BYTES

        fun getInstance(context: Context): VodMediaCache {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                val appContext = context.applicationContext
                val isTv = runCatching { DeviceUtils.isTvDevice(appContext) }.getOrDefault(false)
                return VodMediaCache(
                    appContext = appContext,
                    cacheDir = File(appContext.cacheDir, SUBDIR_NAME),
                    maxBytes = defaultMaxBytes(isTv),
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
