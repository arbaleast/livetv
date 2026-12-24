package com.livetv.android.domain.vod.ui

import kotlin.math.ceil

/** 片尾「下一集」胶囊阶段。 */
enum class VodUpNextPhase {
    HIDDEN,
    STATIC_ENTRY,
    COUNTDOWN,
}

/** 片尾「下一集」胶囊材质模式（纯 Kotlin，便于单测）。 */
enum class VodUpNextSurfaceMode {
    HARDWARE_BLUR,
    TRANSLUCENT_FALLBACK,
}

/** 片尾「下一集」紧凑胶囊状态（纯 Kotlin，零 Android 依赖）。 */
data class VodUpNextState(
    val phase: VodUpNextPhase,
    val remainingSeconds: Int = 0,
    val progress: Float = 0f,
    val shouldAutoAdvance: Boolean = false,
) {
    val visible: Boolean
        get() = phase != VodUpNextPhase.HIDDEN
}

/**
 * 方案 A：紧凑单条胶囊卡 + 分段静态露出 + 临尾 10s 倒计时策略。
 *
 * - 分段露出阈值（仅 hasNextEpisode == true 时生效）：
 *   * >= 35 分钟：剩余 <= 90s 露出
 *   * 15–35 分钟：剩余 <= 60s 露出
 *   * 3–15 分钟：剩余 <= 20s 露出
 *   * < 3 分钟：不露出、不自动连播
 * - 两阶段：
 *   * STATIC_ENTRY：进入露出窗口且 remainingMs > 10s，或 autoAdvanceCancelled == true 且 !entryDismissed
 *   * COUNTDOWN：0 < remainingMs <= 10s 且 !autoAdvanceCancelled；仅在 isNormalPlaying && !isScrubbing 时推进
 * - 取消与彩蛋保护：
 *   * 倒计时点 ×：autoAdvanceCancelled = true（退回 STATIC_ENTRY，本集不自动连播）
 *   * 静态点 ×：autoAdvanceCancelled = true && entryDismissed = true（隐藏且本集不自动连播）
 */
object VodUpNextCountdownPolicy {
    const val MIN_DURATION_MS: Long = 3 * 60_000L
    const val MID_DURATION_MS: Long = 15 * 60_000L
    const val LONG_DURATION_MS: Long = 35 * 60_000L

    const val SHORT_REVEAL_WINDOW_MS: Long = 20_000L
    const val MID_REVEAL_WINDOW_MS: Long = 60_000L
    const val LONG_REVEAL_WINDOW_MS: Long = 90_000L
    const val COUNTDOWN_WINDOW_MS: Long = 10_000L

    fun revealWindowMs(durationMs: Long?): Long {
        if (durationMs == null || durationMs < MIN_DURATION_MS) return 0L
        return when {
            durationMs >= LONG_DURATION_MS -> LONG_REVEAL_WINDOW_MS
            durationMs >= MID_DURATION_MS -> MID_REVEAL_WINDOW_MS
            else -> SHORT_REVEAL_WINDOW_MS
        }
    }

    fun evaluate(
        hasNextEpisode: Boolean,
        durationMs: Long?,
        positionMs: Long,
        isNormalPlaying: Boolean,
        isScrubbing: Boolean,
        isEnded: Boolean,
        autoAdvanceCancelled: Boolean,
        entryDismissed: Boolean,
        previousState: VodUpNextState? = null,
    ): VodUpNextState {
        val windowMs = revealWindowMs(durationMs)
        if (!hasNextEpisode || windowMs <= 0L || durationMs == null) {
            return VodUpNextState(phase = VodUpNextPhase.HIDDEN)
        }
        if (isEnded) {
            return VodUpNextState(
                phase = VodUpNextPhase.HIDDEN,
                progress = if (!autoAdvanceCancelled) 1f else 0f,
                shouldAutoAdvance = !autoAdvanceCancelled,
            )
        }
        if (entryDismissed) {
            return VodUpNextState(phase = VodUpNextPhase.HIDDEN)
        }
        val remainingMs = (durationMs - positionMs.coerceAtLeast(0L)).coerceAtLeast(0L)
        if (remainingMs <= 0L || remainingMs > windowMs) {
            return VodUpNextState(phase = VodUpNextPhase.HIDDEN)
        }
        if (autoAdvanceCancelled || remainingMs > COUNTDOWN_WINDOW_MS) {
            return VodUpNextState(
                phase = VodUpNextPhase.STATIC_ENTRY,
                remainingSeconds = 0,
                progress = 0f,
                shouldAutoAdvance = false,
            )
        }
        val computedSeconds = ceil(remainingMs / 1000.0).toInt().coerceIn(1, 10)
        val computedProgress = ((COUNTDOWN_WINDOW_MS - remainingMs).coerceIn(0L, COUNTDOWN_WINDOW_MS)) /
            COUNTDOWN_WINDOW_MS.toFloat()
        if ((!isNormalPlaying || isScrubbing) && previousState?.phase == VodUpNextPhase.COUNTDOWN) {
            return previousState.copy(shouldAutoAdvance = false)
        }
        return VodUpNextState(
            phase = VodUpNextPhase.COUNTDOWN,
            remainingSeconds = computedSeconds,
            progress = computedProgress,
            shouldAutoAdvance = false,
        )
    }

    /** 仅当策略允许展示且当前未被模态抽屉/面板/锁屏遮挡时才显示胶囊（呼出底栏播控条时不隐藏，改由位置上移避让）。 */
    fun shouldDisplayCard(state: VodUpNextState, obstructed: Boolean): Boolean =
        state.visible && !obstructed

    /** 计算胶囊距离底部的偏移量：底部播控条展开时上移至进度条/时间标签上方 gapPx 处，收起时回落 baseBottomMarginPx。 */
    fun computeBottomMarginPx(
        baseBottomMarginPx: Int,
        bottomControlsVisible: Boolean,
        bottomControlsHeightPx: Int,
        gapPx: Int,
    ): Int {
        if (!bottomControlsVisible || bottomControlsHeightPx <= 0) {
            return baseBottomMarginPx.coerceAtLeast(0)
        }
        return maxOf(baseBottomMarginPx, bottomControlsHeightPx + gapPx.coerceAtLeast(0))
    }

    /** API 31+ 且系统开启跨窗口模糊时启用硬件毛玻璃，否则自动降级为高质感半透明深灰。 */
    fun selectSurfaceMode(sdkInt: Int, crossWindowBlurEnabled: Boolean): VodUpNextSurfaceMode =
        if (sdkInt >= 31 && crossWindowBlurEnabled) {
            VodUpNextSurfaceMode.HARDWARE_BLUR
        } else {
            VodUpNextSurfaceMode.TRANSLUCENT_FALLBACK
        }

    fun formatHeaderLabel(state: VodUpNextState): String = when (state.phase) {
        VodUpNextPhase.COUNTDOWN -> "下一集 · ${state.remainingSeconds}s"
        VodUpNextPhase.STATIC_ENTRY -> "下一集"
        VodUpNextPhase.HIDDEN -> ""
    }

    fun formatNextEpisodeTitle(
        seasonNumber: Int,
        nextEpisodeNumber: Int,
        rawTitle: String?,
    ): String {
        val cleaned = rawTitle?.trim().orEmpty()
        val code = if (seasonNumber > 0) "S${seasonNumber}E${nextEpisodeNumber}" else "第 ${nextEpisodeNumber} 集"
        return if (cleaned.isNotEmpty() && cleaned != code) {
            "$code $cleaned"
        } else {
            code
        }
    }
}
