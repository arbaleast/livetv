package com.livetv.android.data.cache

import android.content.Context
import com.livetv.android.data.vod.VodMetadataDiskCache
import com.livetv.android.util.HeroFrameCachePolicy
import java.io.File

/** 点播媒体缓存统计摘要（供 data 层与 media 层解耦）。 */
data class VodMediaCacheBreakdown(
    val totalBytes: Long,
    val activeBytes: Long,
    val reclaimableBytes: Long,
)

/** 点播媒体缓存清理结果摘要（供 data 层与 media 层解耦）。 */
data class VodMediaCacheClearSummary(
    val bytesBefore: Long,
    val bytesAfter: Long,
    val skippedActiveKeys: Int,
) {
    val clearedBytes: Long get() = (bytesBefore - bytesAfter).coerceAtLeast(0L)
}

/** 缓存管理一级总览分类（严格 3 类真实自有目录，不含虚构「其他缓存」）。 */
enum class AppCacheCategory {
    VOD_MEDIA,
    POSTER_AND_HERO,
    CATALOG_AND_METADATA,
}

/** 单个缓存分类统计。 */
data class AppCacheCategoryStats(
    val category: AppCacheCategory,
    val totalBytes: Long,
    val reclaimableBytes: Long,
    val activeBytes: Long,
)

/** 应用级缓存一级总览只读快照。 */
data class AppCacheOverviewSnapshot(
    val totalBytes: Long,
    val reclaimableBytes: Long,
    val activeBytes: Long,
    val vodMediaBytes: Long,
    val posterAndHeroBytes: Long,
    val catalogAndMetadataBytes: Long,
    val categories: List<AppCacheCategoryStats>,
)

/**
 * 应用级缓存聚合协调器（纯 IO 后台调用，严禁触碰硬排除清单中的目录与文件）。
 *
 * 管辖 5 个真实自有缓存目录：
 * - 点播媒体缓存：`cacheDir/vod_media_cache/`（委托 [VodMediaCache]，逐 key 安全清理）
 * - 海报与首帧：`cacheDir/vod_posters/` + `cacheDir/hero_frames/`（清理时同步清内存 LRU，跳过 `.tmp`）
 * - 目录与元数据：`cacheDir/vod_snapshots/` + `filesDir/vod_metadata/`（清理时跳过 `.tmp`）
 *
 * 严禁统计或清理：`cacheDir/updates/`、`filesDir/loading_copy_cache.json`、
 * `filesDir/vod_source_quality_v1.txt`、`filesDir/perf_session_log.txt`、`shared_prefs`、`app_webview/`。
 */
class AppCacheManager internal constructor(
    private val cacheDir: File,
    private val filesDir: File,
    private val vodMediaCacheProvider: () -> VodMediaCacheDelegate?,
    private val onClearPosterMemory: () -> Unit = {},
    private val onClearHeroMemory: () -> Unit = {},
) {
    constructor(context: Context) : this(
        cacheDir = context.applicationContext.cacheDir,
        filesDir = context.applicationContext.filesDir,
        vodMediaCacheProvider = { vodMediaCacheDelegate },
        onClearPosterMemory = { kotlin.runCatching { memoryClearDelegate?.clearPosterMemory(context.applicationContext) } },
        onClearHeroMemory = { kotlin.runCatching { memoryClearDelegate?.clearHeroMemory(context.applicationContext) } },
    )

    private val posterDir: File get() = File(cacheDir, POSTER_CACHE_DIR)
    private val heroDir: File get() = File(cacheDir, HeroFrameCachePolicy.CACHE_DIR)
    private val snapshotDir: File get() = File(cacheDir, SNAPSHOT_CACHE_DIR)
    private val metadataDir: File get() = File(filesDir, VodMetadataDiskCache.CACHE_DIR_NAME)

    fun queryOverviewSnapshot(): AppCacheOverviewSnapshot {
        val vodBreakdown = runCatching { vodMediaCacheProvider()?.queryBreakdown() }.getOrNull()
        val vodTotal = vodBreakdown?.totalBytes ?: 0L
        val vodActive = vodBreakdown?.activeBytes ?: 0L
        val vodReclaimable = vodBreakdown?.reclaimableBytes ?: 0L

        val posterAndHeroBytes = directoryBytesExcludingTmp(posterDir) + directoryBytesExcludingTmp(heroDir)
        val catalogAndMetadataBytes = directoryBytesExcludingTmp(snapshotDir) + directoryBytesExcludingTmp(metadataDir)

        val totalBytes = vodTotal + posterAndHeroBytes + catalogAndMetadataBytes
        val reclaimableBytes = vodReclaimable + posterAndHeroBytes + catalogAndMetadataBytes
        val categories = listOf(
            AppCacheCategoryStats(AppCacheCategory.VOD_MEDIA, vodTotal, vodReclaimable, vodActive),
            AppCacheCategoryStats(AppCacheCategory.POSTER_AND_HERO, posterAndHeroBytes, posterAndHeroBytes, 0L),
            AppCacheCategoryStats(AppCacheCategory.CATALOG_AND_METADATA, catalogAndMetadataBytes, catalogAndMetadataBytes, 0L),
        )
        return AppCacheOverviewSnapshot(
            totalBytes = totalBytes,
            reclaimableBytes = reclaimableBytes,
            activeBytes = vodActive,
            vodMediaBytes = vodTotal,
            posterAndHeroBytes = posterAndHeroBytes,
            catalogAndMetadataBytes = catalogAndMetadataBytes,
            categories = categories,
        )
    }

    fun clearVodMediaUnused(): VodMediaCacheClearSummary =
        runCatching { vodMediaCacheProvider()?.clearUnused() }.getOrNull()
            ?: VodMediaCacheClearSummary(0L, 0L, 0)

    fun clearPosterAndHero(): Long {
        val before = directoryBytesExcludingTmp(posterDir) + directoryBytesExcludingTmp(heroDir)
        clearDirectoryExcludingTmp(posterDir)
        clearDirectoryExcludingTmp(heroDir)
        runCatching { onClearPosterMemory() }
        runCatching { onClearHeroMemory() }
        val after = directoryBytesExcludingTmp(posterDir) + directoryBytesExcludingTmp(heroDir)
        return (before - after).coerceAtLeast(0L)
    }

    fun clearCatalogAndMetadata(): Long {
        val before = directoryBytesExcludingTmp(snapshotDir) + directoryBytesExcludingTmp(metadataDir)
        clearDirectoryExcludingTmp(snapshotDir)
        clearDirectoryExcludingTmp(metadataDir)
        val after = directoryBytesExcludingTmp(snapshotDir) + directoryBytesExcludingTmp(metadataDir)
        return (before - after).coerceAtLeast(0L)
    }

    fun clearAllReclaimable(): Long {
        val vodCleared = clearVodMediaUnused().clearedBytes
        val posterHeroCleared = clearPosterAndHero()
        val catalogMetaCleared = clearCatalogAndMetadata()
        return vodCleared + posterHeroCleared + catalogMetaCleared
    }

    /** 供应用宿主注入 media 层点播媒体缓存委托，避免 data 层依赖 media 包。 */
    interface VodMediaCacheDelegate {
        fun queryBreakdown(): VodMediaCacheBreakdown?
        fun clearUnused(): VodMediaCacheClearSummary?
    }

    /** 供应用宿主注入 UI 层内存缓存清理委托，避免 data 层反向依赖 ui 包。 */
    interface MemoryCacheClearDelegate {
        fun clearPosterMemory(context: Context)
        fun clearHeroMemory(context: Context)
    }

    companion object {
        const val POSTER_CACHE_DIR: String = "vod_posters"
        const val SNAPSHOT_CACHE_DIR: String = "vod_snapshots"
        const val DEFAULT_MIN_VISIBLE_FRACTION: Float = 0.04f

        @Volatile
        private var vodMediaCacheDelegate: VodMediaCacheDelegate? = null

        @Volatile
        private var memoryClearDelegate: MemoryCacheClearDelegate? = null

        fun configureVodMediaCacheDelegate(delegate: VodMediaCacheDelegate) {
            vodMediaCacheDelegate = delegate
        }

        fun configureMemoryClearDelegate(delegate: MemoryCacheClearDelegate) {
            memoryClearDelegate = delegate
        }

        /**
         * 纯函数占比条段宽算法：
         * - 全 0 返回全 0 数组；
         * - 非 0 极小段保底 [minVisibleFraction]，其余段按比例压缩并严格归一化使总和为 `1f`。
         */
        fun computeSegmentFractions(
            bytesList: List<Long>,
            minVisibleFraction: Float = DEFAULT_MIN_VISIBLE_FRACTION,
        ): FloatArray {
            if (bytesList.isEmpty()) return FloatArray(0)
            val sanitized = bytesList.map { it.coerceAtLeast(0L) }
            val total = sanitized.sum()
            if (total <= 0L) return FloatArray(bytesList.size) { 0f }

            val nonZeroCount = sanitized.count { it > 0L }
            val effectiveMin = minOf(minVisibleFraction.coerceAtLeast(0f), 1f / nonZeroCount.toFloat())
            val raw = FloatArray(sanitized.size) { i ->
                if (sanitized[i] == 0L) 0f else (sanitized[i].toDouble() / total.toDouble()).toFloat()
            }
            var boostNeeded = 0f
            var surplusPool = 0f
            for (i in raw.indices) {
                if (raw[i] > 0f && raw[i] < effectiveMin) {
                    boostNeeded += (effectiveMin - raw[i])
                    raw[i] = effectiveMin
                } else if (raw[i] > effectiveMin) {
                    surplusPool += (raw[i] - effectiveMin)
                }
            }
            if (boostNeeded > 0f && surplusPool > 0f) {
                for (i in raw.indices) {
                    if (raw[i] > effectiveMin) {
                        val reducible = raw[i] - effectiveMin
                        raw[i] -= boostNeeded * (reducible / surplusPool)
                    }
                }
            }
            val sum = raw.sum()
            if (sum > 0f) {
                for (i in raw.indices) raw[i] /= sum
            }
            return raw
        }

        private fun directoryBytesExcludingTmp(dir: File): Long {
            if (!dir.exists() || !dir.isDirectory) return 0L
            return runCatching {
                var total = 0L
                val children = dir.listFiles() ?: return@runCatching 0L
                for (child in children) {
                    if (child.isFile && !child.name.endsWith(".tmp")) {
                        total += child.length().coerceAtLeast(0L)
                    }
                }
                total
            }.getOrDefault(0L)
        }

        private fun clearDirectoryExcludingTmp(dir: File) {
            if (!dir.exists() || !dir.isDirectory) return
            runCatching {
                val children = dir.listFiles() ?: return@runCatching
                for (child in children) {
                    if (child.isFile && !child.name.endsWith(".tmp")) {
                        runCatching { child.delete() }
                    }
                }
            }
        }
    }
}
