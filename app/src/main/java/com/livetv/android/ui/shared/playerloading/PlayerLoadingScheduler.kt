package com.livetv.android.ui.shared.playerloading

/** 取消一次已投递的延迟任务。 */
fun interface PlayerLoadingCancelToken {
    fun cancel()
}

/**
 * 防抖控制器所需的单调时钟与延时调度门面。
 *
 * 生产环境由宿主线程 [android.os.Handler] 实现，单元测试可注入可控虚拟时钟，
 * 让 250 ms / 300 ms 计时完全可确定地重放。
 */
interface PlayerLoadingScheduler {
    fun nowMs(): Long

    fun postDelayed(delayMs: Long, action: () -> Unit): PlayerLoadingCancelToken
}
