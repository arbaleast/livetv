package com.livetv.android.player

import com.livetv.android.domain.model.Channel

/**
 * 播放器**一次性事件**（纯 Kotlin，零 Android / Media3 / 线程调度器依赖）。
 *
 * 与 [NativePlayerUiState]（可随时重放的**状态**）分工明确：
 * - **状态**走 `PlayerManagerListener.onStateChanged`，宿主按字段 diff 决定是否重绘；
 * - **事件**走 `PlayerManagerListener.onEvent`，只表达"刚刚发生了一次什么"，
 *   用于切台提示、重试文案、切源文案这类**瞬时**提示，不可重放。
 *
 * 事件里**不带** `ExoPlayer` 实例：实例由宿主通过 `PlayerManager.onPlayerChanged` 单独获取，
 * 保证本文件不引入 `androidx.media3.*`。
 */
sealed interface PlayerEvent {

    /** 已切到 [channel]（`PlayerManager.currentChannel` 已更新并已派发 `SwitchChannel`）。 */
    data class ChannelSwitched(val channel: Channel) : PlayerEvent

    /** 当前源第 [attempt] 次自动重试（每源上限 [max] 次）。 */
    data class Retrying(val attempt: Int, val max: Int) : PlayerEvent

    /** 已切到候选源列表的第 [index] 条源。 */
    data class SwitchingSource(val index: Int) : PlayerEvent

    /**
     * `ExoPlayer` 实例已创建或已释放。
     *
     * 仅作通知，不携带实例——宿主仍然从 `onPlayerChanged` 拿到实例做 Surface 绑定。
     */
    data object PlayerChanged : PlayerEvent

    /**
     * 一次新的播放错误已产生（[description] 为纯文本描述，不含本地化文案）。
     *
     * 当前错误 UI 完全由 [PlaybackState.Error] 状态驱动，`PlayerManager` **不派发**本事件；
     * 保留该类型是为了让宿主在需要"错误发生那一刻"做一次性提示时不必依赖状态 diff。
     */
    data class ErrorRaised(val description: String) : PlayerEvent
}
