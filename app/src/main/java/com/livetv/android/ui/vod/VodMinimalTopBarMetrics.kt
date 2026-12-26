package com.livetv.android.ui.vod

/**
 * 手机端影视极简文字顶栏的纯几何计算（JVM 可测，不依赖 Android 资源）。
 *
 * 顶栏位于状态栏下方，Tab 栏悬浮在海报网格之上；列表 paddingTop 负责在静止态把第一排海报
 * 完整让到顶栏（与继续观看区）下方，上滑时由 [listTopPaddingPx] 与 AppBar 折叠量配合抵消，
 * 实现海报从顶部渐隐遮罩下方滑过。
 */
object VodMinimalTopBarMetrics {
    /** 选中态字重（Medium/SemiBold 600），未选中 Regular 400。 */
    const val TAB_TEXT_WEIGHT_SELECTED = 600
    const val TAB_TEXT_WEIGHT_UNSELECTED = 400

    /** 指示条位移时长 200ms，位于 180ms~220ms 区间。 */
    const val INDICATOR_ANIMATION_MS = 200L

    /**
     * 海报列表顶部内边距 = 顶栏上偏移 + 继续观看区预留 + Tab 栏高度 + 与顶栏的间距。
     */
    fun listTopPaddingPx(
        barTopOffsetPx: Int,
        barHeightPx: Int,
        continueHeightPx: Int,
        topGapPx: Int,
    ): Int = barTopOffsetPx + continueHeightPx + barHeightPx + topGapPx

    /**
     * 顶部渐隐遮罩高度：自屏幕最顶端向下延伸至顶栏下方 [bottomExtensionPx]。
     */
    fun scrimHeightPx(
        barTopOffsetPx: Int,
        barHeightPx: Int,
        continueHeightPx: Int,
        bottomExtensionPx: Int,
    ): Int = barTopOffsetPx + continueHeightPx + barHeightPx + bottomExtensionPx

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
