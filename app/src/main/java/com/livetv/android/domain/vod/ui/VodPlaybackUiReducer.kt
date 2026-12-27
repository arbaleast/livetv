package com.livetv.android.domain.vod.ui

import com.livetv.android.domain.stream.StreamResolveError

/**
 * L3 VOD 播放页归约器（P5-1 冻结稿，纯 Kotlin，零 Android 依赖）。
 *
 * 只消费底层播放事件与状态，不维护播放会话事实；会话世代、线路游标、重解析预算与播放器
 * 生命周期仍归属 P1/P3。播放就绪与首帧呈现分离，首帧或音频轨就绪事件必须关联当前会话世代，
 * 迟到事件直接丢弃。播完态不触发重试或切线。
 */

/** L3 播控展示态。 */
enum class VodPlaybackViewState {
    /** 起播或切集加载遮罩。 */
    LOADING,

    /** 正常播放。 */
    PLAYING,

    /** 首帧之后的轻量重缓冲提示。 */
    REBUFFERING,

    /** 后台重试或重解析期间的轻量弱提示。 */
    RETRYING,

    /** 致命错误，附手动重试。 */
    FATAL,

    /** 正常播完态操作区。 */
    ENDED,
}

/** L3 归约状态。 */
data class VodPlaybackUiState(
    val sessionGeneration: Long,
    val view: VodPlaybackViewState,
    /** 首帧或音频轨就绪是否已呈现，仅当前会话有效。 */
    val firstFrameShown: Boolean,
    /** 底层就绪是否已记录（与首帧分离）。 */
    val readyRecorded: Boolean,
    val fatalError: StreamResolveError?,
    /** 进度条是否可用（未知时长降级为不可拖动）。 */
    val seekEnabled: Boolean,
    /** 当前位置与总时长（未知时长以 null 表示）。 */
    val positionMs: Long?,
    val durationMs: Long?,
    /** 播中选集抽屉是否打开（与线路抽屉互斥）。 */
    val episodeDrawerOpen: Boolean = false,
    /** 播中线路抽屉是否打开（与选集抽屉互斥）。 */
    val lineDrawerOpen: Boolean = false,
    /** 当前高亮集在有序列表中的索引；-1 表示无高亮。 */
    val activeEpisodeIndex: Int = -1,
    /** 当前高亮线路在可用候选中的索引；-1 表示无高亮。 */
    val activeLineIndex: Int = -1,
    /** 控制层（顶栏 + 底栏）是否可见；由宿主的显隐状态同步进来。 */
    val controlsVisible: Boolean = true,
    /** 屏幕防误触锁屏状态；锁定期间隐藏顶底栏与浮层，拦截双击/滑屏/Seek/返回。 */
    val screenLocked: Boolean = false,
    /** 左侧锁屏/解锁按钮是否可见；非锁屏随控制层同步，锁屏态单击短时浮现。 */
    val lockButtonVisible: Boolean = true,
)

/** L3 播放事件（只消费状态，不触发重试决策）。 */
sealed interface VodPlaybackEvent {
    /** 起播或切集加载。 */
    data class LoadStarted(val sessionGeneration: Long) : VodPlaybackEvent

    /** 底层就绪态：只记录，不清除首屏遮罩。 */
    data class Ready(val sessionGeneration: Long) : VodPlaybackEvent

    /** 首帧呈现或音频轨就绪兜底：清除首屏遮罩。 */
    data class FirstFrame(val sessionGeneration: Long) : VodPlaybackEvent

    /** 首帧之后的缓冲。 */
    data class Buffering(val sessionGeneration: Long) : VodPlaybackEvent

    /** 后台单线退避或重解析与切线期间的弱提示。 */
    data class Retrying(val sessionGeneration: Long) : VodPlaybackEvent

    /** 致命错误。 */
    data class Fatal(val sessionGeneration: Long, val error: StreamResolveError) : VodPlaybackEvent

    /** 播放结束（仅 VOD 路径触发）。 */
    data class Ended(val sessionGeneration: Long) : VodPlaybackEvent

    /** 进度与时长更新（已知时长下 Seek 按当前时长夹紧）。 */
    data class Progress(val sessionGeneration: Long, val positionMs: Long, val durationMs: Long?) : VodPlaybackEvent

    /** 打开播中选集抽屉（与线路抽屉互斥），携带当前高亮集索引。 */
    data class OpenEpisodeDrawer(val sessionGeneration: Long, val activeEpisodeIndex: Int) : VodPlaybackEvent

    /** 打开播中线路抽屉（与选集抽屉互斥），携带当前高亮线路索引。 */
    data class OpenLineDrawer(val sessionGeneration: Long, val activeLineIndex: Int) : VodPlaybackEvent

    /** 关闭全部抽屉。 */
    data class CloseDrawers(val sessionGeneration: Long) : VodPlaybackEvent

    /** 更新控制层显隐；锁屏或抽屉打开时忽略展开。 */
    data class ControlsVisibility(val sessionGeneration: Long, val visible: Boolean) : VodPlaybackEvent

    /** 切换防误触锁屏；锁定时隐藏顶底栏与全部抽屉并保留解锁钮，解锁后恢复控制层。 */
    data class ToggleScreenLock(val sessionGeneration: Long) : VodPlaybackEvent

    /** 锁屏态下单击画面：仅切换解锁钮显隐，不唤出顶底栏。 */
    data class SingleTapWhileLocked(val sessionGeneration: Long) : VodPlaybackEvent

    /** 锁屏态下临时浮现解锁钮（例如返回键被拦截时）。 */
    data class ShowLockButtonTemporarily(val sessionGeneration: Long) : VodPlaybackEvent

    /** 锁屏态下解锁钮超时自动隐藏。 */
    data class HideLockButton(val sessionGeneration: Long) : VodPlaybackEvent
}

object VodPlaybackUiReducer {

    /** 未知时长以 null 表示，由宿主把 Media3 的未知时长常量归一后再传入。 */
    fun initial(sessionGeneration: Long): VodPlaybackUiState = VodPlaybackUiState(
        sessionGeneration = sessionGeneration,
        view = VodPlaybackViewState.LOADING,
        firstFrameShown = false,
        readyRecorded = false,
        fatalError = null,
        seekEnabled = false,
        positionMs = null,
        durationMs = null,
    )

    /** 丢判断言：事件世代与当前会话世代不一致时，除 LoadStarted 外一律丢弃。 */
    private fun isStale(state: VodPlaybackUiState, event: VodPlaybackEvent): Boolean =
        event !is VodPlaybackEvent.LoadStarted && event.sessionGenerationOf() != state.sessionGeneration

    private fun VodPlaybackEvent.sessionGenerationOf(): Long = when (this) {
        is VodPlaybackEvent.LoadStarted -> sessionGeneration
        is VodPlaybackEvent.Ready -> sessionGeneration
        is VodPlaybackEvent.FirstFrame -> sessionGeneration
        is VodPlaybackEvent.Buffering -> sessionGeneration
        is VodPlaybackEvent.Retrying -> sessionGeneration
        is VodPlaybackEvent.Fatal -> sessionGeneration
        is VodPlaybackEvent.Ended -> sessionGeneration
        is VodPlaybackEvent.Progress -> sessionGeneration
        is VodPlaybackEvent.OpenEpisodeDrawer -> sessionGeneration
        is VodPlaybackEvent.OpenLineDrawer -> sessionGeneration
        is VodPlaybackEvent.CloseDrawers -> sessionGeneration
        is VodPlaybackEvent.ControlsVisibility -> sessionGeneration
        is VodPlaybackEvent.ToggleScreenLock -> sessionGeneration
        is VodPlaybackEvent.SingleTapWhileLocked -> sessionGeneration
        is VodPlaybackEvent.ShowLockButtonTemporarily -> sessionGeneration
        is VodPlaybackEvent.HideLockButton -> sessionGeneration
    }

    /** 归约播放事件。切集或退出后上一会话的迟到事件一律丢弃，不提前清除新会话遮罩。 */
    fun reduce(state: VodPlaybackUiState, event: VodPlaybackEvent): VodPlaybackUiState {
        if (isStale(state, event)) return state
        // FATAL 为严格终态：仅新会话 LoadStarted 或明确 Ended 可离开；迟到 Ready / FirstFrame / Retrying 不得清除错误态。
        if (state.view == VodPlaybackViewState.FATAL &&
            event !is VodPlaybackEvent.LoadStarted &&
            event !is VodPlaybackEvent.Ended
        ) return state
        return when (event) {
            is VodPlaybackEvent.LoadStarted -> initial(event.sessionGeneration)

            is VodPlaybackEvent.Ready -> state.copy(
                readyRecorded = true,
                // 首帧前 Ready 不清除加载遮罩；首帧后缓冲/重试恢复就绪时回到 PLAYING，避免胶囊卡死。
                view = if (state.firstFrameShown &&
                    (state.view == VodPlaybackViewState.REBUFFERING || state.view == VodPlaybackViewState.RETRYING)
                ) {
                    VodPlaybackViewState.PLAYING
                } else {
                    state.view
                },
            )

            is VodPlaybackEvent.FirstFrame -> state.copy(
                firstFrameShown = true,
                view = if (state.view == VodPlaybackViewState.LOADING) VodPlaybackViewState.PLAYING else state.view,
            )

            is VodPlaybackEvent.Buffering -> state.copy(
                view = if (state.firstFrameShown) VodPlaybackViewState.REBUFFERING else state.view,
            )

            is VodPlaybackEvent.Retrying -> state.copy(view = VodPlaybackViewState.RETRYING)

            is VodPlaybackEvent.Fatal -> state.copy(
                view = VodPlaybackViewState.FATAL,
                fatalError = event.error,
            )

            is VodPlaybackEvent.Ended -> state.copy(view = VodPlaybackViewState.ENDED)

            is VodPlaybackEvent.Progress -> state.copy(
                positionMs = event.positionMs,
                durationMs = event.durationMs,
                seekEnabled = event.durationMs != null && event.durationMs > 0L,
            )

            // 抽屉互斥：锁屏期间禁止打开抽屉；打开任一抽屉时关闭另一抽屉并隐藏控制层与锁屏钮。
            is VodPlaybackEvent.OpenEpisodeDrawer -> if (state.screenLocked) state else state.copy(
                episodeDrawerOpen = true,
                lineDrawerOpen = false,
                activeEpisodeIndex = event.activeEpisodeIndex.coerceAtLeast(-1),
                controlsVisible = false,
                lockButtonVisible = false,
            )

            is VodPlaybackEvent.OpenLineDrawer -> if (state.screenLocked) state else state.copy(
                lineDrawerOpen = true,
                episodeDrawerOpen = false,
                activeLineIndex = event.activeLineIndex.coerceAtLeast(-1),
                controlsVisible = false,
                lockButtonVisible = false,
            )

            is VodPlaybackEvent.CloseDrawers -> state.copy(
                episodeDrawerOpen = false,
                lineDrawerOpen = false,
                controlsVisible = !state.screenLocked,
                lockButtonVisible = !state.screenLocked,
            )

            is VodPlaybackEvent.ControlsVisibility -> if (state.screenLocked) state else state.copy(
                controlsVisible = event.visible,
                lockButtonVisible = event.visible,
            )

            is VodPlaybackEvent.ToggleScreenLock -> if (!state.screenLocked) {
                state.copy(
                    screenLocked = true,
                    controlsVisible = false,
                    episodeDrawerOpen = false,
                    lineDrawerOpen = false,
                    lockButtonVisible = true,
                )
            } else {
                state.copy(
                    screenLocked = false,
                    controlsVisible = true,
                    lockButtonVisible = true,
                )
            }

            is VodPlaybackEvent.SingleTapWhileLocked -> if (!state.screenLocked) state else state.copy(
                lockButtonVisible = !state.lockButtonVisible,
            )

            is VodPlaybackEvent.ShowLockButtonTemporarily -> if (!state.screenLocked) state else state.copy(
                lockButtonVisible = true,
            )

            is VodPlaybackEvent.HideLockButton -> if (!state.screenLocked) state else state.copy(
                lockButtonVisible = false,
            )
        }
    }

    /** 任一抽屉是否打开（供手势互斥与 Back 分层退栈判定）。 */
    fun isDrawerOpen(state: VodPlaybackUiState): Boolean =
        state.episodeDrawerOpen || state.lineDrawerOpen

    /**
     * 快捷入口零死按钮判定：仅当可选集数大于 1 才显示选集入口，
     * 仅当可用线路数大于 1 才显示线路入口；单集电影与单线会话不得出现可点但无效果的按钮。
     */
    fun episodeEntryVisible(episodeCount: Int): Boolean = episodeCount > 1
    fun lineEntryVisible(lineCount: Int): Boolean = lineCount > 1

    /** 已知时长下把 Seek 目标位置夹紧到 [0, duration]，未知时长不产生有效位置。 */
    fun clampSeek(positionMs: Long, durationMs: Long?): Long? {
        if (durationMs == null || durationMs <= 0L) return null
        return positionMs.coerceIn(0L, durationMs)
    }
}

/** 播完态操作。 */
enum class VodEndedAction { NEXT_EPISODE, REPLAY, BACK }

object VodEndedPolicy {
    /** 有下一集提供下一集、重播、返回；末集只提供重播、返回。 */
    fun actions(hasNext: Boolean): List<VodEndedAction> =
        if (hasNext) {
            listOf(VodEndedAction.NEXT_EPISODE, VodEndedAction.REPLAY, VodEndedAction.BACK)
        } else {
            listOf(VodEndedAction.REPLAY, VodEndedAction.BACK)
        }

    /** 播完态绝不进入错误态，也不触发自动重试或切线。 */
    fun neverAutoAdvance(): Boolean = false
}

/** 用户可见重试文案映射：只做可读化呈现，不新增错误语义。 */
object VodRetryTextPolicy {
    fun textFor(error: StreamResolveError?): String = when (error) {
        StreamResolveError.HTTP_RATE_LIMITED -> "请求过于频繁，请稍后再试"
        StreamResolveError.HTTP_FORBIDDEN -> "当前线路不可用，可尝试切换线路"
        StreamResolveError.HTTP_NOT_FOUND -> "片源已失效，可尝试切换线路"
        StreamResolveError.NETWORK_ERROR -> "网络连接异常，请检查网络后重试"
        StreamResolveError.UNSUPPORTED_SOURCE -> "暂无可用线路，可尝试切换"
        StreamResolveError.NO_PLAYABLE_SOURCE -> "本季/本集暂无可用片源"
        StreamResolveError.PARSE_ERROR -> "片源解析失败，可尝试切换线路"
        StreamResolveError.AUTH_UNAVAILABLE -> "当前内容暂不可用"
        null -> "播放失败，请重试"
    }

    /** 后台重试期间的非阻断弱提示。 */
    fun retryingHint(): String = "正在尝试其他线路，可继续操作"
}
