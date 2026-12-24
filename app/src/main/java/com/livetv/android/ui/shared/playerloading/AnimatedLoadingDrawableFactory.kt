package com.livetv.android.ui.shared.playerloading

import android.app.ActivityManager
import android.content.Context
import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import androidx.annotation.RequiresApi
import com.livetv.android.R
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 在后台线程按目标尺寸降采样解码动图，不可用时返回 null 由视图降级为原生转圈。
 *
 * 解码线程为全应用共享的单例守护线程，避免反复创建线程与主线程大图解码卡顿。
 */
object AnimatedLoadingDrawableFactory {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val decodeThread by lazy {
        HandlerThread("whale-loading-decode", Process.THREAD_PRIORITY_BACKGROUND).apply {
            isDaemon = true
            start()
        }
    }
    private val decodeHandler by lazy { Handler(decodeThread.looper) }

    fun isLowRamDevice(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE)
        (manager as? ActivityManager)?.isLowRamDevice == true
    }.getOrDefault(false)

    fun decodeAsync(
        context: Context,
        style: LoadingStyle,
        targetSizePx: Int,
        resId: Int = R.drawable.loading_whale,
        onDecoded: (Drawable?) -> Unit,
    ) {
        if (style == LoadingStyle.MINIMAL_SPINNER || isLowRamDevice(context)) {
            mainHandler.post { onDecoded(null) }
            return
        }
        val appContext = context.applicationContext
        decodeHandler.post {
            val drawable = runCatching { decodeSync(appContext, resId, targetSizePx) }.getOrNull()
            mainHandler.post { onDecoded(drawable) }
        }
    }

    private fun decodeSync(context: Context, resId: Int, targetSizePx: Int): Drawable? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            decodeWithImageDecoder(context, resId, targetSizePx)
        } else {
            LegacyMovieGifDrawable.fromResources(context.resources, resId)
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun decodeWithImageDecoder(context: Context, resId: Int, targetSizePx: Int): Drawable? {
        val source = ImageDecoder.createSource(context.resources, resId)
        val drawable = ImageDecoder.decodeDrawable(
            source,
            ImageDecoder.OnHeaderDecodedListener { decoder, info, _ ->
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE)
                val maxSide = max(info.size.width, info.size.height)
                if (targetSizePx > 0 && maxSide > targetSizePx) {
                    val scale = targetSizePx.toFloat() / maxSide
                    decoder.setTargetSize(
                        (info.size.width * scale).roundToInt().coerceAtLeast(1),
                        (info.size.height * scale).roundToInt().coerceAtLeast(1),
                    )
                }
            },
        )
        if (drawable is AnimatedImageDrawable) return drawable
        // 静态图片不构成动图，交由简约转圈兜底。
        (drawable as? Animatable)?.stop()
        return null
    }
}
