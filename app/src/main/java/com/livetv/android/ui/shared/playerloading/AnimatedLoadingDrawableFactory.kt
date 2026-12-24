package com.livetv.android.ui.shared.playerloading

import android.app.ActivityManager
import android.content.Context
import android.graphics.drawable.AnimationDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import androidx.core.content.ContextCompat
import com.livetv.android.R

/**
 * 在后台线程解码真 Alpha PNG 序列帧动图，不可用时返回 null 由视图降级为原生转圈。
 *
 * 解码线程为全应用共享的单例守护线程，避免反复创建线程与主线程大图解码卡顿。
 * 序列帧自带平滑 Alpha 边缘，不经过 GIF 调色板解码，因此不存在黑底噪点或帧缓冲残留。
 */
object AnimatedLoadingDrawableFactory {

    val WHALE_DRAWABLE_RES_ID = R.drawable.loading_whale_frames
    val HOODIE_DRAWABLE_RES_ID = R.drawable.loading_hoodie_frames

    fun resIdFor(characterStyle: LoadingCharacterStyle): Int = when (characterStyle) {
        LoadingCharacterStyle.MAID -> WHALE_DRAWABLE_RES_ID
        LoadingCharacterStyle.HOODIE -> HOODIE_DRAWABLE_RES_ID
    }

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
        resId: Int = WHALE_DRAWABLE_RES_ID,
        onDecoded: (Drawable?) -> Unit,
    ) {
        if (style == LoadingStyle.MINIMAL_SPINNER || isLowRamDevice(context)) {
            mainHandler.post { onDecoded(null) }
            return
        }
        val appContext = context.applicationContext
        decodeHandler.post {
            val drawable = runCatching {
                (ContextCompat.getDrawable(appContext, resId) as? AnimationDrawable)
                    ?.takeIf { it.numberOfFrames > 0 }
            }.getOrNull()
            mainHandler.post { onDecoded(drawable) }
        }
    }
}
