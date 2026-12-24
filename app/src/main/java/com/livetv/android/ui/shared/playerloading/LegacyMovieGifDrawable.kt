package com.livetv.android.ui.shared.playerloading

import android.animation.ValueAnimator
import android.animation.ValueAnimator.INFINITE
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Movie
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.Animatable
import android.os.SystemClock
import android.view.animation.LinearInterpolator
import android.content.res.Resources
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * API < 28 的 GIF 逐帧解码兜底。
 *
 * [Movie] 自 API 28 起标记为废弃，此处仅在 `Build.VERSION.SDK_INT < 28` 分支使用，
 * 不引入额外图片库；Animated WebP 无法经该路径解码，返回空并交给原生简约转圈。
 */
@Suppress("DEPRECATION")
internal class LegacyMovieGifDrawable private constructor(
    private val movie: Movie,
    @Suppress("UNUSED_PRIVATE_PROPERTY") // 保持 GIF 原始字节与 Movie 解码缓冲同生命周期
    private val assetBytes: ByteArray,
) : Drawable(), Animatable {

    private var animator: ValueAnimator? = null
    private var running = false
    private var alpha = 255
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

    override fun getIntrinsicWidth(): Int = movie.width().coerceAtLeast(1)

    override fun getIntrinsicHeight(): Int = movie.height().coerceAtLeast(1)

    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun setAlpha(alpha: Int) {
        this.alpha = alpha.coerceIn(0, 255)
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    override fun start() {
        if (running) return
        running = true
        val durationMs = movie.duration().coerceAtLeast(MIN_FRAME_DURATION_MS)
        animator = ValueAnimator.ofInt(0, durationMs).apply {
            this.duration = durationMs.toLong()
            repeatCount = INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { invalidateSelf() }
            start()
        }
        invalidateSelf()
    }

    override fun stop() {
        running = false
        animator?.cancel()
        animator = null
        callback = null
    }

    override fun isRunning(): Boolean = running

    override fun draw(canvas: Canvas) {
        val durationMs = movie.duration().coerceAtLeast(MIN_FRAME_DURATION_MS)
        val elapsedMs = if (running) (SystemClock.uptimeMillis() % durationMs).toInt() else 0
        movie.setTime(elapsedMs)
        val scaleX = bounds.width().toFloat() / intrinsicWidth
        val scaleY = bounds.height().toFloat() / intrinsicHeight
        val saved = canvas.save()
        canvas.scale(scaleX, scaleY)
        paint.alpha = alpha
        movie.draw(canvas, 0f, 0f, paint)
        canvas.restoreToCount(saved)
    }

    fun release() {
        stop()
    }

    companion object {
        private const val MIN_FRAME_DURATION_MS = 100
        private const val READ_BUFFER_SIZE = 8 * 1024

        fun fromResources(resources: Resources, resId: Int): LegacyMovieGifDrawable? {
            val bytes = resources.openRawResource(resId).use { readAll(it) }
            val movie = Movie.decodeStream(ByteArrayInputStream(bytes)) ?: return null
            if (movie.width() <= 0 || movie.height() <= 0) return null
            return LegacyMovieGifDrawable(movie, bytes)
        }

        private fun readAll(input: InputStream): ByteArray {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(READ_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }
}
