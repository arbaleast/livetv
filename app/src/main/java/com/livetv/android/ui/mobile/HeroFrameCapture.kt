package com.livetv.android.ui.mobile

import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import com.livetv.android.util.HeroFrameCachePolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 播放器纯视频层抓帧：只抓 SurfaceView / TextureView 自身，绝不抓 Window 或 HUD。
 *
 * PixelCopy 回调与磁盘写入都异步进行，调用方（onPause / 退场）不等待、不阻塞 finish。
 * 抓帧只保留 2 秒基准帧与退场补抓，不做定时轮询。
 */
class HeroFrameCapture(
    private val cache: HeroFrameCache,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lastAttemptRealtimeMs = 0L
    private var inFlight = false

    /** 由播放器在首帧稳定后或退场前调用；[isHealthy] 必须保证已在真实播放态。 */
    fun capture(channelId: String?, view: View?, isHealthy: () -> Boolean) {
        if (channelId.isNullOrBlank() || view == null || inFlight || !isHealthy()) return
        if (!view.isAttachedToWindow || view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) {
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastAttemptRealtimeMs < HeroFrameCachePolicy.CAPTURE_THROTTLE_MS) return
        lastAttemptRealtimeMs = now

        when (view) {
            is SurfaceView -> captureSurface(channelId, view)
            is TextureView -> captureTexture(channelId, view)
            else -> Unit
        }
    }

    private fun captureSurface(channelId: String, view: SurfaceView) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val surface = view.holder?.surface
        if (surface == null || !surface.isValid) return
        val bitmap = createTargetBitmap(view.width, view.height) ?: return
        inFlight = true
        val requested = runCatching {
            PixelCopy.request(view, bitmap, { result ->
                inFlight = false
                if (result == PixelCopy.SUCCESS) {
                    store(channelId, bitmap)
                }
            }, mainHandler)
        }.getOrDefault(PixelCopy.ERROR_UNKNOWN)
        if (requested != PixelCopy.SUCCESS) {
            inFlight = false
        }
    }

    private fun captureTexture(channelId: String, view: TextureView) {
        val bitmap = runCatching {
            val scale = minOf(
                1f,
                HeroFrameCachePolicy.MAX_FRAME_EDGE_PX.toFloat() / maxOf(view.width, view.height),
            )
            view.getBitmap(
                maxOf(1, (view.width * scale).toInt()),
                maxOf(1, (view.height * scale).toInt()),
            )
        }.getOrNull() ?: return
        inFlight = true
        ioScope.launch {
            try {
                cache.save(channelId, bitmap)
            } finally {
                inFlight = false
            }
        }
    }

    private fun createTargetBitmap(width: Int, height: Int): Bitmap? {
        val scale = minOf(
            1f,
            HeroFrameCachePolicy.MAX_FRAME_EDGE_PX.toFloat() / maxOf(width, height),
        )
        return runCatching {
            Bitmap.createBitmap(
                maxOf(1, (width * scale).toInt()),
                maxOf(1, (height * scale).toInt()),
                Bitmap.Config.ARGB_8888,
            )
        }.getOrNull()
    }

    private fun store(channelId: String, bitmap: Bitmap) {
        ioScope.launch {
            cache.save(channelId, bitmap)
        }
    }
}
