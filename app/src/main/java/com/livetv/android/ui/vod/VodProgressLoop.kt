package com.livetv.android.ui.vod

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 点播播放页进度循环的生命周期外壳。
 *
 * 外层协程只启动一次，由 [repeatOnLifecycle] 负责在 STARTED/STOPPED 之间挂起与恢复：
 * - 进入 STARTED 时先执行 [onStarted]（首帧 render），再进入 tick 循环；
 * - 退到 CREATED 时由 Lifecycle 取消内层块，但外层协程存活，回前台会自动重新进入 STARTED；
 * - 循环内部不再因瞬时生命周期判断而提前退出。
 */
object VodProgressLoop {
    fun start(
        scope: CoroutineScope,
        lifecycle: Lifecycle,
        dispatcher: CoroutineDispatcher,
        tickIntervalMs: () -> Long,
        onStarted: () -> Unit,
        onTick: () -> Unit,
    ): Job = scope.launch(dispatcher) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            onStarted()
            while (isActive) {
                delay(tickIntervalMs())
                onTick()
            }
        }
    }
}
