package com.livetv.android.domain.vod.ui

/** 右下角「接下来」片尾倒计时浮卡状态（纯 Kotlin，零 Android 依赖）。 */
data class VodUpNextState(
    val visible: Boolean,
    val progress: Float,
    val shouldAutoAdvance: Boolean,
)

/**
 * 片尾「接下来」倒计时与自动连播策略。
 *
 * - 仅在有下一集、总时长 >= 60s 且本集未被用户点击 `×` 取消时启用；
 * - 剩余时间在 `(0, 15_000L]` 毫秒窗口内显示浮卡，进度按 `(15_000 - remaining) / 15_000` 推进；
 * - 暂停时冻结进度不推进；往回 seek 使剩余 > 15s 自动隐藏；
 * - 未取消状态下到达 `STATE_ENDED` 触发自动切下一集。
 */
object VodUpNextCountdownPolicy {
    const val MIN_DURATION_MS: Long = 60_000L
    const val WINDOW_MS: Long = 15_000L

    fun evaluate(
        hasNextEpisode: Boolean,
        durationMs: Long?,
        positionMs: Long,
        isPlaying: Boolean,
        isEnded: Boolean,
        dismissedForEpisode: Boolean,
        previousProgress: Float = 0f,
    ): VodUpNextState {
        if (!hasNextEpisode || durationMs == null || durationMs < MIN_DURATION_MS || dismissedForEpisode) {
            return VodUpNextState(visible = false, progress = 0f, shouldAutoAdvance = false)
        }
        if (isEnded) {
            return VodUpNextState(visible = false, progress = 1f, shouldAutoAdvance = true)
        }
        val remainingMs = (durationMs - positionMs.coerceAtLeast(0L)).coerceAtLeast(0L)
        if (remainingMs <= 0L || remainingMs > WINDOW_MS) {
            return VodUpNextState(visible = false, progress = 0f, shouldAutoAdvance = false)
        }
        val computedProgress = ((WINDOW_MS - remainingMs).coerceIn(0L, WINDOW_MS)) / WINDOW_MS.toFloat()
        val effectiveProgress = if (isPlaying) {
            computedProgress
        } else {
            if (previousProgress > 0f) previousProgress.coerceIn(0f, 1f) else computedProgress
        }
        return VodUpNextState(
            visible = true,
            progress = effectiveProgress,
            shouldAutoAdvance = false,
        )
    }

    /** 仅当策略允许展示且当前未被抽屉/面板/锁屏遮挡时才显示浮卡。 */
    fun shouldDisplayCard(state: VodUpNextState, obstructed: Boolean): Boolean =
        state.visible && !obstructed

    /** 底部播控条展开时计算向上避让位移（px），隐藏后回落 0f。 */
    fun computeLiftTranslationY(bottomControlsVisible: Boolean, bottomControlsHeightPx: Int): Float =
        if (bottomControlsVisible && bottomControlsHeightPx > 0) -bottomControlsHeightPx.toFloat() else 0f

    fun formatNextEpisodeTitle(
        seasonNumber: Int,
        nextEpisodeNumber: Int,
        rawTitle: String?,
    ): String {
        val cleaned = rawTitle?.trim().orEmpty()
        val code = if (seasonNumber > 0) "S${seasonNumber}E${nextEpisodeNumber}" else "第 ${nextEpisodeNumber} 集"
        return if (cleaned.isNotEmpty() && cleaned != code) {
            "$code：$cleaned"
        } else {
            code
        }
    }
}
