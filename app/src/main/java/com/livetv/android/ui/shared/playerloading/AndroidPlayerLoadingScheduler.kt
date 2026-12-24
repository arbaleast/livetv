package com.livetv.android.ui.shared.playerloading

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/** 主线程防抖调度器，供 [WhaleLoadingView] 内置防抖控制器使用。 */
internal class AndroidPlayerLoadingScheduler : PlayerLoadingScheduler {

    private val handler = Handler(Looper.getMainLooper())

    override fun nowMs(): Long = SystemClock.uptimeMillis()

    override fun postDelayed(delayMs: Long, action: () -> Unit): PlayerLoadingCancelToken {
        val runnable = Runnable(action)
        handler.postDelayed(runnable, delayMs)
        return PlayerLoadingCancelToken { handler.removeCallbacks(runnable) }
    }
}
