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

        fun get(context: Context): VodPosterCaches =
            instance ?: synchronized(this) {
                instance ?: VodPosterCaches(context.applicationContext).also { instance = it }
            }
    }
}
