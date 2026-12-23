package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 手机竖屏分体双浮岛 Dock 响应式判定、底部留白与滚动滞回状态机纯 JVM 单测。 */
class VodPortraitDockPolicyTest {

    @Test
    fun `portrait dock only enables on portrait phones with vod enabled`() {
        assertTrue(VodPortraitDockPolicy.shouldUsePortraitDock(isPortrait = true, smallestScreenWidthDp = 411, vodEnabled = true))
        assertFalse(VodPortraitDockPolicy.shouldUsePortraitDock(isPortrait = false, smallestScreenWidthDp = 411, vodEnabled = true))
        assertFalse(VodPortraitDockPolicy.shouldUsePortraitDock(isPortrait = true, smallestScreenWidthDp = 600, vodEnabled = true))
        assertFalse(VodPortraitDockPolicy.shouldUsePortraitDock(isPortrait = true, smallestScreenWidthDp = 411, vodEnabled = false))
    }

    @Test
    fun `bottom padding sums dock height margin navBar inset and extra clearance`() {
        assertEquals(
            180,
            VodPortraitDockPolicy.computeContentBottomPaddingPx(
                dockHeightPx = 108,
                dockBottomMarginPx = 28,
                navBarInsetPx = 12,
                extraClearancePx = 32,
            ),
        )
    }

    @Test
    fun `scroll state machine enforces hysteresis and reveals immediately at top`() {
        val sm = VodDockScrollStateMachine(hideThresholdPx = 36, showThresholdPx = 20)
        assertFalse(sm.isHidden)

        // 小幅下滑不触发收起
        assertFalse(sm.onScroll(dy = 20, atTop = false))
        assertFalse(sm.isHidden)

        // 累计超过阈值触发收起
        assertTrue(sm.onScroll(dy = 20, atTop = false))
        assertTrue(sm.isHidden)

        // 小幅上滑不闪烁
        assertFalse(sm.onScroll(dy = -10, atTop = false))
        assertTrue(sm.isHidden)

        // 累计上滑超过显示阈值弹回
        assertTrue(sm.onScroll(dy = -12, atTop = false))
        assertFalse(sm.isHidden)

        // 再次收起后，回顶立即弹回
        assertTrue(sm.onScroll(dy = 40, atTop = false))
        assertTrue(sm.isHidden)
        assertTrue(sm.onScroll(dy = 0, atTop = true))
        assertFalse(sm.isHidden)
    }
}
