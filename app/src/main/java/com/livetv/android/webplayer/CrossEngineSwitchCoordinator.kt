package com.livetv.android.webplayer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.PixelCopy
import android.view.View
import android.view.Window
import android.webkit.WebView
import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.model.Channel
import com.livetv.android.ui.shared.PlayerTransitionHelper
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 跨引擎切台协调器：CCTV WebView → MGTV/IPTV 原生播放页的无感交接编排。
 *
 * 承接自 `CctvWebPlayerActivity` 的三段逻辑：
 * 1. [start]：代次递增 + 会话计时重置 + 预热槽/尾帧/轮询收口，判定能否捕获纯净尾帧；
 * 2. [captureCrossEngineLastFrameAndFinish]：2 个 Vsync 提交 → `PixelCopy` → 非黑校验 → 交接位图；
 * 3. [completeCrossEngineSwitchToNativePlayer]：`stashCrossEngineLastFrame` 暂存尾帧 → 彻底销毁 WebView →
 *    拉起 `MobileNativePlayerActivity` → `finish()`。
 *
 * 不持有任何 Activity 强引用：Activity 能力全部经 [Host] 回调取得（`finish`、启动 Intent、overlay 控制）。
 */
internal class CrossEngineSwitchCoordinator(
    private val applicationContext: Context,
    private val host: Host,
) {

    interface Host {
        fun nextGeneration(): Long

        fun isGenerationCurrent(generation: Long): Boolean

        fun isSwitchingEngine(): Boolean

        fun setSwitchingEngine(switching: Boolean)

        fun isPlaying(): Boolean

        fun currentView(): WebView?

        fun isSuspendedInBackground(): Boolean

        fun isHostInPipMode(): Boolean

        fun isHostFinishingOrDestroyed(): Boolean

        fun window(): Window?

        fun decorWidth(): Int

        fun decorHeight(): Int

        fun dismissAllImmediately()

        fun isChromeRootGone(): Boolean

        fun hideChromeRoot()

        fun restoreChromeVisibility()

        fun showOverlay(translucentForLastFrame: Boolean)

        fun applyLastFrameBitmap(bitmap: Bitmap)

        fun hasVisibleLastFrame(): Boolean

        fun copyCurrentLastFrame(): Bitmap?

        /** 会话计时重置 + 预热槽/轮询/尾帧收口 + 目标频道名同步。 */
        fun prepareSwitch(targetChannelName: String)

        /** 暂存尾帧之后的收尾：销毁 WebView、透传方向、拉起原生播放页并 finish。 */
        fun startNativePlayer(targetChannel: Channel, handoffBitmap: Bitmap?)
    }

    private val logSink: LogSink
        get() = (applicationContext as? com.livetv.android.LiveTvApplication)?.logSink ?: NoOpLogSink

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pixelCopyTimeoutRunnable: Runnable? = null
    private var pendingChoreographerCallback: Choreographer.FrameCallback? = null

    /** 跨引擎接管入口：切台抽屉点到 MGTV/IPTV 频道时调用。 */
    fun start(targetChannel: Channel) {
        if (host.isSwitchingEngine()) return
        val generation = host.nextGeneration()
        val wasPlaying = host.isPlaying()
        host.setSwitchingEngine(true)
        host.prepareSwitch(targetChannel.name)
        host.dismissAllImmediately()

        val view = host.currentView()
        val decor = host.window()?.decorView
        val canCapture = wasPlaying &&
            !host.isHostInPipMode() &&
            !host.isSuspendedInBackground() &&
            view != null &&
            view.visibility == View.VISIBLE &&
            view.width > 0 &&
            view.height > 0 &&
            decor != null &&
            decor.isAttachedToWindow

        if (!wasPlaying && host.hasVisibleLastFrame()) {
            val copy = host.copyCurrentLastFrame()
            host.showOverlay(translucentForLastFrame = true)
            completeCrossEngineSwitchToNativePlayer(targetChannel, copy)
            return
        }

        if (!canCapture) {
            host.showOverlay(translucentForLastFrame = false)
            completeCrossEngineSwitchToNativePlayer(targetChannel, null)
            return
        }

        host.hideChromeRoot()
        val secondVsync = Choreographer.FrameCallback {
            pendingChoreographerCallback = null
            if (!host.isGenerationCurrent(generation) || host.isHostFinishingOrDestroyed()) {
                host.restoreChromeVisibility()
                return@FrameCallback
            }
            captureCrossEngineLastFrameAndFinish(view!!, targetChannel, generation)
        }
        val firstVsync = Choreographer.FrameCallback {
            if (!host.isGenerationCurrent(generation) || host.isHostFinishingOrDestroyed()) {
                pendingChoreographerCallback = null
                host.restoreChromeVisibility()
                return@FrameCallback
            }
            pendingChoreographerCallback = secondVsync
            Choreographer.getInstance().postFrameCallback(secondVsync)
        }
        pendingChoreographerCallback = firstVsync
        Choreographer.getInstance().postFrameCallback(firstVsync)
    }

    /** 壳层销毁时收口：移除未完成的 Vsync / PixelCopy 超时回调。 */
    fun cancelPendingCapture() {
        pixelCopyTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pixelCopyTimeoutRunnable = null
        pendingChoreographerCallback?.let { cb ->
            runCatching { Choreographer.getInstance().removeFrameCallback(cb) }
        }
        pendingChoreographerCallback = null
    }

    private fun captureCrossEngineLastFrameAndFinish(
        view: WebView,
        targetChannel: Channel,
        generation: Long,
    ) {
        val window = host.window()
        val loc = IntArray(2)
        view.getLocationInWindow(loc)
        val decorW = host.decorWidth()
        val decorH = host.decorHeight()
        val left = loc[0].coerceIn(0, decorW)
        val top = loc[1].coerceIn(0, decorH)
        val right = (loc[0] + view.width).coerceIn(left, decorW)
        val bottom = (loc[1] + view.height).coerceIn(top, decorH)
        val rectW = right - left
        val rectH = bottom - top
        if (window == null || rectW <= 0 || rectH <= 0) {
            host.showOverlay(translucentForLastFrame = false)
            completeCrossEngineSwitchToNativePlayer(targetChannel, null)
            return
        }

        val scale = minOf(1f, MAX_LAST_FRAME_EDGE_PX.toFloat() / maxOf(rectW, rectH).toFloat())
        val dstW = maxOf(1, (rectW * scale).toInt())
        val dstH = maxOf(1, (rectH * scale).toInt())
        val bitmap = runCatching {
            Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        }.getOrNull()
        if (bitmap == null) {
            host.showOverlay(translucentForLastFrame = false)
            completeCrossEngineSwitchToNativePlayer(targetChannel, null)
            return
        }

        val completed = AtomicBoolean(false)
        val startNs = System.nanoTime()
        val timeoutTask = Runnable {
            if (!completed.compareAndSet(false, true)) return@Runnable
            pixelCopyTimeoutRunnable = null
            if (!host.isGenerationCurrent(generation) || host.isHostFinishingOrDestroyed()) return@Runnable
            logSink.w(LogTag.CCTV_WEB) { "cctv->mgtv pixelCopy timeout gen=$generation" }
            host.showOverlay(translucentForLastFrame = false)
            completeCrossEngineSwitchToNativePlayer(targetChannel, null)
        }
        pixelCopyTimeoutRunnable = timeoutTask
        mainHandler.postDelayed(timeoutTask, PIXEL_COPY_TIMEOUT_MS)

        val srcRect = Rect(left, top, right, bottom)
        val requested = runCatching {
            PixelCopy.request(
                window,
                srcRect,
                bitmap,
                { copyResult ->
                    if (!completed.compareAndSet(false, true)) {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        return@request
                    }
                    mainHandler.removeCallbacks(timeoutTask)
                    if (pixelCopyTimeoutRunnable === timeoutTask) {
                        pixelCopyTimeoutRunnable = null
                    }
                    if (!host.isGenerationCurrent(generation) || host.isHostFinishingOrDestroyed()) {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        return@request
                    }
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    val nonBlack = copyResult == PixelCopy.SUCCESS && isBitmapNonBlack(bitmap)
                    if (nonBlack) {
                        logSink.i(LogTag.CCTV_WEB) {
                            "cctv->mgtv pixelCopy ok gen=$generation w=${bitmap.width} h=${bitmap.height} ms=$elapsedMs nonBlack=true"
                        }
                        val handoffCopy = runCatching { bitmap.copy(Bitmap.Config.RGB_565, false) }.getOrNull()
                        host.applyLastFrameBitmap(bitmap)
                        host.showOverlay(translucentForLastFrame = true)
                        completeCrossEngineSwitchToNativePlayer(targetChannel, handoffCopy)
                    } else {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        host.showOverlay(translucentForLastFrame = false)
                        completeCrossEngineSwitchToNativePlayer(targetChannel, null)
                    }
                },
                mainHandler,
            )
            true
        }.getOrDefault(false)

        if (!requested && completed.compareAndSet(false, true)) {
            mainHandler.removeCallbacks(timeoutTask)
            if (pixelCopyTimeoutRunnable === timeoutTask) {
                pixelCopyTimeoutRunnable = null
            }
            if (!bitmap.isRecycled) bitmap.recycle()
            host.showOverlay(translucentForLastFrame = false)
            completeCrossEngineSwitchToNativePlayer(targetChannel, null)
        }
    }

    private fun completeCrossEngineSwitchToNativePlayer(
        targetChannel: Channel,
        handoffBitmap: Bitmap?,
    ) {
        if (host.isHostFinishingOrDestroyed()) {
            if (handoffBitmap != null && !handoffBitmap.isRecycled) handoffBitmap.recycle()
            return
        }
        PlayerTransitionHelper.stashCrossEngineLastFrame(handoffBitmap)
        host.startNativePlayer(targetChannel, handoffBitmap)
    }

    private fun isBitmapNonBlack(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return false
        val steps = 4
        for (iy in 0 until steps) {
            val y = ((0.18f + 0.64f * iy / (steps - 1)) * h).toInt().coerceIn(0, h - 1)
            for (ix in 0 until steps) {
                val x = ((0.18f + 0.64f * ix / (steps - 1)) * w).toInt().coerceIn(0, w - 1)
                val px = bitmap.getPixel(x, y)
                if (Color.red(px) >= 12 || Color.green(px) >= 12 || Color.blue(px) >= 12) {
                    return true
                }
            }
        }
        return false
    }

    private companion object {
        private const val PIXEL_COPY_TIMEOUT_MS = 180L
        private const val MAX_LAST_FRAME_EDGE_PX = 1280
    }
}
