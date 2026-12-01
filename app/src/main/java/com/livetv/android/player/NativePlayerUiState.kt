package com.livetv.android.player

import com.livetv.android.domain.model.Channel
import com.livetv.android.util.VideoEnhanceMode

/**
 * 原生播放页的**不可变状态快照**（纯 Kotlin，可纯 JVM 单测）。
 *
 * `PlayerManager` 在每次状态变化时推一份完整快照给 [PlayerManagerListener]，
 * 宿主不再从 6 个散落回调里各自拼装视图状态：
 * - 整页重绘（状态胶囊、错误提示、进度、按钮图标）统一走 [playbackState] / [isPlaying]；
 * - 广告静音胶囊只关心 [isAdMuted]；
 * - 视频信息条只关心 [videoInfo]（带 `equals`，字段没变就不重绘）。
 *
 * [isPlaying] 的语义与既有 UI 判定严格等价：
 * `playWhenReady == true && playbackState != Paused`——旧代码的"暂停图标"条件是
 * `state == Paused || !isPlayWhenReady()`，两者互为取反。
 */
data class NativePlayerUiState(
    /** 当前频道（`stop()` 后为 `null`）。 */
    val channel: Channel? = null,
    /** 播放状态机状态。 */
    val playbackState: PlaybackState = PlaybackState.Idle,
    /** 重试/主备源状态。 */
    val retryState: RetryPolicy.RetryState = RetryPolicy.RetryState(),
    /** 广告语音自动静音状态机状态。 */
    val adMuteState: AdMuteStateMachine.State = AdMuteStateMachine.State(),
    /** 当前超分档位。 */
    val videoEnhanceMode: VideoEnhanceMode = VideoEnhanceMode.OFF,
    /** 是否处于"计划播放"且非暂停态（决定播放/暂停图标）。 */
    val isPlaying: Boolean = false,
    /** 实时视频信息条快照；播放器未创建时为 `null`。 */
    val videoInfo: VideoInfoSnapshot? = null,
) {

    /** 是否正被广告语音自动静音（对应旧回调里"广告静音中"的那个布尔判据）。 */
    val isAdMuted: Boolean
        get() = adMuteState.status == AdMuteStateMachine.Status.MUTED_BY_AD

    /** 是否处于错误态（含致命错误）。 */
    val isError: Boolean
        get() = playbackState is PlaybackState.Error

    /** 频道是否变化（按值比较；重复推送同一频道不会触发重绘）。 */
    fun channelChangedFrom(previous: NativePlayerUiState?): Boolean = previous?.channel != channel

    /** 播放状态或播放/暂停意图是否变化（首次推送一律视为变化）。 */
    fun playbackChangedFrom(previous: NativePlayerUiState?): Boolean =
        previous == null ||
            previous.playbackState != playbackState ||
            previous.isPlaying != isPlaying

    /** 广告静音判据是否翻转（`MUTED_BY_AD` ↔ 其它）。 */
    fun adMuteChangedFrom(previous: NativePlayerUiState?): Boolean =
        previous == null || previous.isAdMuted != isAdMuted

    /** 视频信息快照是否变化（用于避免无谓刷新信息条）。 */
    fun videoInfoChangedFrom(previous: NativePlayerUiState?): Boolean =
        previous == null || previous.videoInfo != videoInfo
}

/**
 * `PlayerManager` 的**单一观察口**（纯 Kotlin 接口）。
 *
 * 取代阶段二之前散落在 `PlayerManager` 上的 5 个状态/提示 lambda 回调与构造参数里的
 * 两个状态 lambda：频道、播放状态、重试计数、切源下标、广告静音、视频信息现在都从
 * [NativePlayerUiState] 快照里读，一次性提示改走 [PlayerEvent]。
 *
 * 唯一仍携带 Media3 类型的入口是 `PlayerManager.onPlayerChanged`（Surface 绑定必需）。
 */
interface PlayerManagerListener {

    /** 任意状态变化后的完整快照（调用线程 = 主线程）。 */
    fun onStateChanged(state: NativePlayerUiState)

    /** 一次性事件（调用线程 = 主线程）。 */
    fun onEvent(event: PlayerEvent)
}
