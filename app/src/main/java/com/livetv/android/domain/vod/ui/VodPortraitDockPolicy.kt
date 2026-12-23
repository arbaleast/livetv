package com.livetv.android.domain.vod.ui

/**
 * 手机竖屏分体双浮岛 Dock 响应式判定、底部留白计算与滚动收起滞回状态机（纯 Kotlin）。
 */
object VodPortraitDockPolicy {

    const val PHONE_MAX_SMALLEST_WIDTH_DP: Int = 600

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
