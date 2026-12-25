package com.livetv.android.ui.vod

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import com.livetv.android.data.vod.VodPosterCacheKey
import com.livetv.android.data.vod.VodPosterDiskCache
import com.livetv.android.data.vod.VodPosterFailureCooldown
import com.livetv.android.data.vod.VodPosterMemoryCache
import java.io.File

/**
 * 海报缓存进程级持有者（ui/vod）。
 *
 * 内存 LRU 上限取 `min(POSTER_MEMORY_MAX_BYTES, maxMemory / 8)`；磁盘 LRU 位于
 * `cacheDir/vod_posters/`。首次由已通过门控的 VOD 页面按需创建，门控关闭时不会被触达，
 * 因而不产生任何缓存读写。系统回调 `onTrimMemory` 达到运行中偏低档位时清空内存层。
 */
class VodPosterCaches private constructor(context: Context) {

    val memory: VodPosterMemoryCache<Bitmap> = VodPosterMemoryCache(
        maxBytes = minOf(VodHostWiring.POSTER_MEMORY_MAX_BYTES, Runtime.getRuntime().maxMemory() / 8L),
        sizeOf = { it.allocationByteCount.toLong() },
    )

    val disk: VodPosterDiskCache = VodPosterDiskCache(
        dir = File(context.cacheDir, VodHostWiring.POSTER_CACHE_DIR),
        maxBytes = VodHostWiring.POSTER_DISK_MAX_BYTES,
        lowWaterBytes = VodHostWiring.POSTER_DISK_LOW_WATER_BYTES,
        ttlMs = VodHostWiring.POSTER_DISK_TTL_MS,
    )

    val cooldown: VodPosterFailureCooldown = VodPosterFailureCooldown(
        cooldownMs = VodHostWiring.POSTER_FAILURE_COOLDOWN_MS,
        clockMs = { android.os.SystemClock.elapsedRealtime() },
    )

    /** 内存 / 磁盘 / 冷却三层共用的站点隔离键，避免调用方各自拼出不一致的键。 */
    fun cacheKey(siteKey: String, url: String): String = VodPosterCacheKey.cacheKey(siteKey, url)

    /** 内存层按尺寸桶分键，消除 `targetWidthPx=0` 语义歧义与大小图互相击穿/覆盖。 */
    fun memoryKey(cacheKey: String, targetWidthPx: Int): String =
        "$cacheKey#${sizeBucket(targetWidthPx)}"

    /** 清理全部海报磁盘缓存（跳过 `.tmp`）并同步清空内存 LRU，避免展示已删旧图。 */
    fun clearAll() {
        memory.clear()
        val dir = File(diskDirPath)
        if (!dir.isDirectory) return
        runCatching {
            dir.listFiles()?.forEach { file ->
                if (file.isFile && !file.name.endsWith(".tmp")) {
                    runCatching { file.delete() }
                }
            }
        }
    }

    private val diskDirPath: String = File(context.cacheDir, VodHostWiring.POSTER_CACHE_DIR).absolutePath

    init {
        context.registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) memory.clear()
            }

            override fun onConfigurationChanged(newConfig: Configuration) = Unit

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() {
                memory.clear()
            }
        })
    }

    companion object {
        @Volatile
        private var instance: VodPosterCaches? = null

        fun sizeBucket(targetWidthPx: Int): String = when {
            targetWidthPx <= 0 -> "auto"
            targetWidthPx <= 240 -> "s240"
            targetWidthPx <= 420 -> "s420"
            targetWidthPx <= 640 -> "s640"
            else -> "sMax"
        }

        fun get(context: Context): VodPosterCaches =
            instance ?: synchronized(this) {
                instance ?: VodPosterCaches(context.applicationContext).also { instance = it }
            }
    }
}
