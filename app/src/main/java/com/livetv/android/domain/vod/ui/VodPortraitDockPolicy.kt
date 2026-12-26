package com.livetv.android.domain.vod.ui

import kotlin.math.roundToInt

/**
 * 手机竖屏分体双浮岛 Dock 响应式判定、底部留白、右岛展开几何与动效映射、滚动收起滞回状态机（纯 Kotlin）。
 */
object VodPortraitDockPolicy {

    const val PHONE_MAX_SMALLEST_WIDTH_DP: Int = 600
    const val EXPAND_DURATION_MS: Long = 200L
    const val SEARCH_REVEAL_START_RATIO: Float = 0.25f
    const val SEARCH_FADE_IN_DURATION_MS: Long = 150L
    const val SEARCH_FADE_OUT_DURATION_MS: Long = 80L
    const val SEARCH_INTERACTIVE_THRESHOLD: Float = 0.5f
    const val SEARCH_TRANSLATION_DP: Int = 10
    const val SEARCH_MIN_SCALE: Float = 0.85f

    fun shouldUsePortraitDock(
        isPortrait: Boolean,
        smallestScreenWidthDp: Int,
        vodEnabled: Boolean,
    ): Boolean = isPortrait && smallestScreenWidthDp < PHONE_MAX_SMALLEST_WIDTH_DP && vodEnabled

    fun computeContentBottomPaddingPx(
        dockHeightPx: Int,
        dockBottomMarginPx: Int,
        navBarInsetPx: Int,
        extraClearancePx: Int,
    ): Int = (dockHeightPx.coerceAtLeast(0) +
        dockBottomMarginPx.coerceAtLeast(0) +
        navBarInsetPx.coerceAtLeast(0) +
        extraClearancePx.coerceAtLeast(0))

    fun resolveExpandTarget(isVod: Boolean): Float = if (isVod) 1f else 0f

    fun clampDockProgress(progress: Float): Float = progress.coerceIn(0f, 1f)

    fun computeActionWidthPx(
        collapsedWidthPx: Int,
        expandedWidthPx: Int,
        progress: Float,
    ): Int {
        val clamped = clampDockProgress(progress)
        return (collapsedWidthPx + (expandedWidthPx - collapsedWidthPx) * clamped).roundToInt()
    }

    fun shouldSearchBeInteractive(isVodTarget: Boolean, progress: Float): Boolean =
        isVodTarget && clampDockProgress(progress) >= SEARCH_INTERACTIVE_THRESHOLD

    fun searchAlpha(progress: Float): Float = clampDockProgress(progress)

    fun searchTranslationXPx(progress: Float, maxTranslationPx: Int): Int =
        (maxTranslationPx.coerceAtLeast(0) * (1f - clampDockProgress(progress))).roundToInt()

    fun searchScale(progress: Float): Float {
        val clamped = clampDockProgress(progress)
        return SEARCH_MIN_SCALE + (1f - SEARCH_MIN_SCALE) * clamped
    }

    fun searchRevealStartDelayMs(): Long =
        (EXPAND_DURATION_MS * SEARCH_REVEAL_START_RATIO).toLong()
}

/** 右岛展开进度：保留当前进度供快速反向打断，目标只变化不重置起点。 */
class VodPortraitDockExpandState(initialProgress: Float = 0f) {
    var progress: Float = VodPortraitDockPolicy.clampDockProgress(initialProgress)
        private set

    var targetProgress: Float = progress
        private set

    fun snapTo(isVod: Boolean) {
        targetProgress = VodPortraitDockPolicy.resolveExpandTarget(isVod)
        progress = targetProgress
    }

    fun retarget(isVod: Boolean): Float {
        targetProgress = VodPortraitDockPolicy.resolveExpandTarget(isVod)
        return progress
    }

    fun applyProgress(value: Float) {
        progress = VodPortraitDockPolicy.clampDockProgress(value)
    }

    val targetIsVod: Boolean
        get() = targetProgress == 1f

    val isAtTarget: Boolean
        get() = progress == targetProgress
}

/** 竖屏底部双浮岛滚动收起/弹回滞回状态机（防止快滑抖动）。 */
class VodDockScrollStateMachine(
    private val hideThresholdPx: Int,
    private val showThresholdPx: Int,
) {
    var isHidden: Boolean = false
        private set

    private var accumulatedDy: Int = 0

    /**
     * @param dy 本次纵向滚动增量（> 0 向下滚，< 0 向上滚）
     * @param atTop 列表是否已回到顶部
     * @return 显隐状态是否发生变化
     */
    fun onScroll(dy: Int, atTop: Boolean): Boolean {
        if (atTop) {
            accumulatedDy = 0
            if (isHidden) {
                isHidden = false
                return true
            }
            return false
        }
        if (dy == 0) return false
        if ((dy > 0 && accumulatedDy < 0) || (dy < 0 && accumulatedDy > 0)) {
            accumulatedDy = 0
        }
        accumulatedDy += dy
        if (!isHidden && accumulatedDy >= hideThresholdPx) {
            isHidden = true
            accumulatedDy = 0
            return true
        }
        if (isHidden && -accumulatedDy >= showThresholdPx) {
            isHidden = false
            accumulatedDy = 0
            return true
        }
        return false
    }

    fun reset(): Boolean {
        accumulatedDy = 0
        if (isHidden) {
            isHidden = false
            return true
        }
        return false
    }
}
