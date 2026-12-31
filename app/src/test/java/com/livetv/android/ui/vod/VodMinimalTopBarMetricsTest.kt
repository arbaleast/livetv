package com.livetv.android.ui.vod

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 手机端影视极简文字顶栏纯几何：指示条居中与外层顶栏收起位移。
 * 列表让位已交给 AppBar + ScrollingViewBehavior，不再有手算 paddingTop 公式。
 */
class VodMinimalTopBarMetricsTest {

    @Test
    fun `indicator is centered under selected tab`() {
        // Tab 左 17、宽 34，指示条 18 → 17 + (34 - 18) / 2 = 25。
        assertEquals(
            25f,
            VodMinimalTopBarMetrics.indicatorTranslationX(
                tabLeftPx = 17,
                tabWidthPx = 34,
                indicatorWidthPx = 18,
            ),
            0.001f,
        )
        // 宽指示条大于 Tab 时居中仍成立。
        assertEquals(
            1f,
            VodMinimalTopBarMetrics.indicatorTranslationX(
                tabLeftPx = 0,
                tabWidthPx = 20,
                indicatorWidthPx = 18,
            ),
            0.001f,
        )
    }

    @Test
    fun `outer header collapse pins tab bar just below status bar gap`() {
        // 顶栏展开偏移 120，状态栏 24，贴顶间距 6：上移 90 后 Tab 栏落在 30。
        assertEquals(
            -90f,
            VodMinimalTopBarMetrics.collapsedTranslationForOuterHeader(
                barTopOffsetPx = 120,
                safeTopPx = 24,
                barTopGapPx = 6,
                inlineBarVisible = true,
            ),
            0.001f,
        )
        // 分类栏隐藏（手机横屏）时贴到状态栏下沿：上移 96。
        assertEquals(
            -96f,
            VodMinimalTopBarMetrics.collapsedTranslationForOuterHeader(
                barTopOffsetPx = 120,
                safeTopPx = 24,
                barTopGapPx = 6,
                inlineBarVisible = false,
            ),
            0.001f,
        )
        // 偏移已不大于贴顶位置时不产生反向位移。
        assertEquals(
            0f,
            VodMinimalTopBarMetrics.collapsedTranslationForOuterHeader(
                barTopOffsetPx = 20,
                safeTopPx = 24,
                barTopGapPx = 6,
                inlineBarVisible = true,
            ),
            0.001f,
        )
    }
}
