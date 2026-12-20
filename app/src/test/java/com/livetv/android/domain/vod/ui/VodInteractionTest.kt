package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P5-1 纯 JVM 双端交互策略测试（返回键分层栈 / 手机手势互斥 / TV D-Pad 焦点）。
 * 只验证纯归约与仲裁逻辑，零 Android、零真机。
 */
class VodInteractionTest {

    // ------------------------------------------------------------------
    // 6. 返回键分层栈与焦点归还
    // ------------------------------------------------------------------
    @Test
    fun `back dismisses episode panel then control layer then exits player`() {
        val panel = VodBackStackPolicy.resolve(VodBackLayer.L3_PLAYER, true, true, false)
        assertEquals(VodBackAction.DISMISS_EPISODE_PANEL, panel.action)
        val control = VodBackStackPolicy.resolve(VodBackLayer.L3_PLAYER, false, true, false)
        assertEquals(VodBackAction.DISMISS_CONTROL_LAYER, control.action)
        val exit = VodBackStackPolicy.resolve(VodBackLayer.L3_PLAYER, false, false, false, "card-7")
        assertEquals(VodBackAction.EXIT_PLAYER_TO_DETAIL, exit.action)
        assertEquals("card-7", exit.focusTarget)
    }

    @Test
    fun `back on ended state exits player directly without staying in ended area`() {
        val ended = VodBackStackPolicy.resolve(VodBackLayer.L3_PLAYER, false, true, true, "ep-3")
        assertEquals(VodBackAction.EXIT_PLAYER_TO_DETAIL, ended.action)
    }

    @Test
    fun `back steps through detail to catalog then leaves vod never exits app at once`() {
        val detail = VodBackStackPolicy.resolve(VodBackLayer.L2_DETAIL, false, false, false, "card-2")
        assertEquals(VodBackAction.BACK_TO_CATALOG, detail.action)
        assertEquals("card-2", detail.focusTarget)
        val catalog = VodBackStackPolicy.resolve(VodBackLayer.L1_CATALOG, false, false, false)
        assertEquals(VodBackAction.LEAVE_VOD, catalog.action)
        assertNull(catalog.focusTarget)
    }

    // ------------------------------------------------------------------
    // 8. 手机手势互斥
    // ------------------------------------------------------------------
    @Test
    fun `double tap cancels pending single and never fires extra single`() {
        assertEquals(
            VodGestureDecision.CANCEL_PENDING_SINGLE,
            VodMobileGesturePolicy.arbitrate(true, VodMobileGesture.DOUBLE_TAP),
        )
        assertEquals(
            VodGestureDecision.ALLOW,
            VodMobileGesturePolicy.arbitrate(false, VodMobileGesture.DOUBLE_TAP),
        )
        assertEquals(
            VodGestureDecision.IGNORE,
            VodMobileGesturePolicy.arbitrate(true, VodMobileGesture.SINGLE_TAP),
        )
    }

    @Test
    fun `seek drag pauses control auto hide and panel blocks underlying gestures`() {
        assertTrue(VodMobileGesturePolicy.controlAutoHidePaused(VodMobileGesture.SEEK_DRAG))
        assertFalse(VodMobileGesturePolicy.controlAutoHidePaused(VodMobileGesture.SINGLE_TAP))
        assertTrue(VodMobileGesturePolicy.isBlockedByPanel(true, VodMobileGesture.SINGLE_TAP))
        assertTrue(VodMobileGesturePolicy.isBlockedByPanel(true, VodMobileGesture.SEEK_DRAG))
        assertFalse(VodMobileGesturePolicy.isBlockedByPanel(true, VodMobileGesture.PANEL_SCROLL))
        assertFalse(VodMobileGesturePolicy.isBlockedByPanel(false, VodMobileGesture.SINGLE_TAP))
    }

    @Test
    fun `stale gesture session callbacks are invalid`() {
        assertTrue(VodMobileGesturePolicy.isCallbackCurrent(5L, 5L))
        assertFalse(VodMobileGesturePolicy.isCallbackCurrent(4L, 5L))
    }

    // ------------------------------------------------------------------
    // 9. TV D-Pad 焦点区转移
    // ------------------------------------------------------------------
    @Test
    fun `category bar edges stop without wrap`() {
        assertEquals(0, VodTvFocusPolicy.moveLinear(0, VodDpadDirection.LEFT, 4))
        assertEquals(3, VodTvFocusPolicy.moveLinear(3, VodDpadDirection.RIGHT, 4))
        assertEquals(1, VodTvFocusPolicy.moveLinear(0, VodDpadDirection.RIGHT, 4))
    }

    @Test
    fun `grid four direction move stops at edges`() {
        assertEquals(0, VodTvFocusPolicy.moveGrid(0, VodDpadDirection.LEFT, 3, 9))
        assertEquals(8, VodTvFocusPolicy.moveGrid(8, VodDpadDirection.RIGHT, 3, 9))
        assertEquals(0, VodTvFocusPolicy.moveGrid(1, VodDpadDirection.UP, 3, 9))
        assertEquals(8, VodTvFocusPolicy.moveGrid(7, VodDpadDirection.DOWN, 3, 9))
        assertEquals(7, VodTvFocusPolicy.moveGrid(4, VodDpadDirection.DOWN, 3, 9))
    }

    @Test
    fun `cross zone transfers only along defined boundaries`() {
        val toGrid = VodTvFocusPolicy.crossZone(VodTvFocusZone.CATEGORY_BAR, VodDpadDirection.DOWN, 6)
        assertEquals(VodTvFocusZone.POSTER_GRID, toGrid?.zone)
        assertEquals(6, toGrid?.index)
        assertNull(VodTvFocusPolicy.crossZone(VodTvFocusZone.CATEGORY_BAR, VodDpadDirection.UP))
        val toMain = VodTvFocusPolicy.crossZone(VodTvFocusZone.DETAIL_SOURCE_GROUP, VodDpadDirection.UP)
        assertEquals(VodTvFocusZone.DETAIL_MAIN, toMain?.zone)
    }

    @Test
    fun `focus anchors to previous work or nearest neighbor after refresh`() {
        assertEquals(2, VodTvFocusPolicy.anchorAfterRefresh(2, 5, 5, true))
        assertEquals(2, VodTvFocusPolicy.anchorAfterRefresh(2, 5, 4, false))
        assertEquals(3, VodTvFocusPolicy.anchorAfterRefresh(8, 9, 4, false))
        assertEquals(0, VodTvFocusPolicy.anchorAfterRefresh(0, 5, 0, false))
    }
}
