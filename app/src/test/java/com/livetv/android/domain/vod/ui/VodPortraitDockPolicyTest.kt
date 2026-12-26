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
    fun `expand state snaps and retargets from current progress for interruption`() {
        val state = VodPortraitDockExpandState()
        assertEquals(0f, state.progress)

        state.snapTo(true)
        assertEquals(1f, state.progress)
        assertEquals(1f, state.targetProgress)
        assertTrue(state.targetIsVod)
        assertTrue(state.isAtTarget)

        val fromExpanded = state.retarget(false)
        assertEquals(1f, fromExpanded)
        assertEquals(0f, state.targetProgress)
        state.applyProgress(0.4f)
        assertEquals(0.4f, state.progress)

        val fromCollapsing = state.retarget(true)
        assertEquals(0.4f, fromCollapsing)
        assertEquals(1f, state.targetProgress)
        assertEquals(0.4f, state.progress)
        assertTrue(state.targetIsVod)
        assertFalse(state.isAtTarget)

        state.snapTo(false)
        assertEquals(0f, state.progress)
        assertEquals(0f, state.targetProgress)
        assertFalse(state.targetIsVod)
        assertTrue(state.isAtTarget)
    }

    @Test
    fun `action width interpolates between collapsed circle and expanded pill`() {
        assertEquals(54, VodPortraitDockPolicy.computeActionWidthPx(54, 102, 0f))
        assertEquals(78, VodPortraitDockPolicy.computeActionWidthPx(54, 102, 0.5f))
        assertEquals(102, VodPortraitDockPolicy.computeActionWidthPx(54, 102, 1f))
        assertEquals(54, VodPortraitDockPolicy.computeActionWidthPx(54, 102, -1f))
        assertEquals(102, VodPortraitDockPolicy.computeActionWidthPx(54, 102, 2f))
    }

    @Test
    fun `search interactivity requires vod target and half progress threshold`() {
        assertFalse(VodPortraitDockPolicy.shouldSearchBeInteractive(isVodTarget = true, progress = 0.49f))
        assertTrue(VodPortraitDockPolicy.shouldSearchBeInteractive(isVodTarget = true, progress = 0.5f))
        assertFalse(VodPortraitDockPolicy.shouldSearchBeInteractive(isVodTarget = false, progress = 1f))
        assertFalse(VodPortraitDockPolicy.shouldSearchBeInteractive(isVodTarget = false, progress = 0f))
    }

    @Test
    fun `search visual progress maps continuously to alpha translation and scale`() {
        assertEquals(0f, VodPortraitDockPolicy.searchAlpha(0f), 0f)
        assertEquals(0.4f, VodPortraitDockPolicy.searchAlpha(0.4f), 0.0001f)
        assertEquals(1f, VodPortraitDockPolicy.searchAlpha(1f), 0f)
        assertEquals(0f, VodPortraitDockPolicy.searchAlpha(-1f), 0f)
        assertEquals(1f, VodPortraitDockPolicy.searchAlpha(2f), 0f)
        assertEquals(10, VodPortraitDockPolicy.searchTranslationXPx(0f, 10))
        assertEquals(5, VodPortraitDockPolicy.searchTranslationXPx(0.5f, 10))
        assertEquals(0, VodPortraitDockPolicy.searchTranslationXPx(1f, 10))
        assertEquals(0, VodPortraitDockPolicy.searchTranslationXPx(0f, 0))
        assertEquals(0.85f, VodPortraitDockPolicy.searchScale(0f), 0.0001f)
        assertEquals(0.925f, VodPortraitDockPolicy.searchScale(0.5f), 0.0001f)
        assertEquals(1f, VodPortraitDockPolicy.searchScale(1f), 0.0001f)
        assertEquals(50L, VodPortraitDockPolicy.searchRevealStartDelayMs())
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
