package com.livetv.android.domain.vod

/**
 * 首帧看门狗的纯 JVM 状态机，供 `VodPlaybackCoordinator` 与主线程 `Handler` 配合使用。
 *
 * 只在播放源完成解析并进入 `PlayerManager.prepareVod()` 后 [start]；`STATE_READY` 不取消，
 * 首帧渲染、终态清理、切集或世代变化时 [cancel]。触发回调前重新校验世代号与终态，
 * 过期任务静默丢弃。
 */
class VodFirstFrameWatchdog(
    private val currentEpisodeIndex: () -> Int,
    private val isCurrentSession: (Long) -> Boolean,
    private val hasTerminalFailure: () -> Boolean = { false },
    private val onTimeout: (Long) -> Unit = {},
) {
    private var episodeIndex: Int? = null
    private var generation: Long = 0L
    private var armed: Boolean = false

    val isArmed: Boolean get() = armed

    /** 仅在 [generation] 有效且当前无终态时布防；返回是否真正布防。 */
    fun start(episodeIndex: Int, generation: Long): Boolean {
        cancel()
        if (generation <= 0L || hasTerminalFailure() || !isCurrentSession(generation)) return false
        this.episodeIndex = episodeIndex
        this.generation = generation
        armed = true
        return true
    }

    fun cancel() {
        armed = false
        episodeIndex = null
        generation = 0L
    }

    /** Media3 `STATE_READY` 不是首帧，不取消看门狗。 */
    fun onReady() = Unit

    fun onFirstFrame() = cancel()

    fun onTerminalFailure() = cancel()

    fun onSessionChanged() = cancel()

    /** 看门狗到点：仅当前集、当前世代、无终态时执行 [onTimeout]。返回是否真正触发。 */
    fun fire(): Boolean {
        if (!armed) return false
        val index = episodeIndex ?: return false
        val gen = generation
        cancel()
        if (currentEpisodeIndex() != index || !isCurrentSession(gen) || hasTerminalFailure()) return false
        onTimeout(gen)
        return true
    }
}
