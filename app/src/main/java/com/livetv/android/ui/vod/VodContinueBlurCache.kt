package com.livetv.android.ui.vod

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import com.livetv.android.util.HeroAmbientBlurPolicy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 继续观看 Hero 兜底底图的独立模糊缓存。
 *
 * 复用 [HeroAmbientBlurPolicy] 的纯 Kotlin 降采样 + 盒式模糊，在后台线程生成低清模糊图，
 * 与直播 hero_frames 的内存缓存隔离，并响应系统内存裁剪。
 */
internal object VodContinueBlurCache {
    private const val MAX_BYTES = 8 * 1024 * 1024

    private val cache = object : LruCache<String, Bitmap>(MAX_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "vod-continue-blur").apply { isDaemon = true }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val inFlight = ConcurrentHashMap<String, MutableList<(Bitmap?) -> Unit>>()

    @Volatile
    private var registered = false

    private val memoryCallbacks = object : ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) {
            when {
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> cache.evictAll()
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ->
                    cache.trimToSize(cache.size() / 2)
            }
        }

        override fun onLowMemory() {
            cache.evictAll()
        }

        override fun onConfigurationChanged(newConfig: android.content.res.Configuration) = Unit
    }

    fun ensureRegistered(context: Context) {
        if (registered) return
        synchronized(this) {
            if (registered) return
            context.applicationContext.registerComponentCallbacks(memoryCallbacks)
            registered = true
        }
    }

    fun get(key: String): Bitmap? = cache.get(key)

    /**
     * [onReady] 始终在主线程回调；调用方负责校验 ViewHolder 仍绑定同一作品。
     * 源图在入队前复制像素，避免 RecyclerView 复用后 Bitmap 变化影响后台任务。
     */
    fun request(
        key: String,
        source: Bitmap,
        onReady: (Bitmap?) -> Unit,
    ) {
        val cached = cache.get(key)
        if (cached != null) {
            onReady(cached)
            return
        }

        val shouldRun = synchronized(inFlight) {
            val pending = inFlight[key]
            if (pending != null) {
                pending.add(onReady)
                false
            } else {
                inFlight[key] = mutableListOf(onReady)
                true
            }
        }
        if (!shouldRun) return

        val width = source.width
        val height = source.height
        if (width <= 0 || height <= 0) {
            finish(key, null)
            return
        }
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)

        executor.execute {
            val frame = HeroAmbientBlurPolicy.ambientBlur(
                width = width,
                height = height,
                getPixel = { x, y -> pixels[y * width + x] },
            )
            val blurred = frame?.let {
                Bitmap.createBitmap(
                    it.pixels,
                    it.width,
                    it.height,
                    Bitmap.Config.ARGB_8888,
                )
            }
            if (blurred != null) cache.put(key, blurred)
            finish(key, blurred)
        }
    }

    private fun finish(key: String, bitmap: Bitmap?) {
        val callbacks = synchronized(inFlight) { inFlight.remove(key) } ?: return
        mainHandler.post { callbacks.forEach { it(bitmap) } }
    }
}
