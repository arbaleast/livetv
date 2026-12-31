package com.livetv.android.ui.vod

/**
 * 手机端影视极简文字顶栏的纯几何计算（JVM 可测，不依赖 Android 资源）。
 *
 * 顶栏位于状态栏下方；列表与 AppBar 的上下衔接由 ScrollingViewBehavior 负责，
 * 这里只保留指示条与外层顶栏收起位移等仍有效的纯几何。
 */
object VodMinimalTopBarMetrics {
    /** 选中态字重（Medium/SemiBold 600），未选中 Regular 400。 */
    const val TAB_TEXT_WEIGHT_SELECTED = 600
    const val TAB_TEXT_WEIGHT_UNSELECTED = 400

    /** 指示条位移时长 200ms，位于 180ms~220ms 区间。 */
    const val INDICATOR_ANIMATION_MS = 200L

    /**
     * 指示条水平位移：使 18dp 指示条在选中 Tab 文字下方居中。
     */
    fun indicatorTranslationX(
        tabLeftPx: Int,
        tabWidthPx: Int,
        indicatorWidthPx: Int,
    ): Float = tabLeftPx + (tabWidthPx - indicatorWidthPx) / 2f

    /**
     * 外层顶栏（横屏 / 平板竖屏）收起时整页上移量：分类栏吸顶在状态栏下方
     * （可见时再保留 [barTopGapPx] 的紧贴上间距）。
     */
    fun collapsedTranslationForOuterHeader(
        barTopOffsetPx: Int,
        safeTopPx: Int,
        barTopGapPx: Int,
        inlineBarVisible: Boolean,
    ): Float {
        val pinnedTop = safeTopPx + if (inlineBarVisible) barTopGapPx else 0
        return -(barTopOffsetPx - pinnedTop).coerceAtLeast(0).toFloat()
    }
}
