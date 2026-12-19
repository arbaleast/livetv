package com.livetv.android.ui.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 手机横屏播放器 HUD 纯 JVM 守卫：暗幕矮屏防崩 + 「更多」面板状态机与激活点。
 */
class MobilePlayerChromeHudPolicyTest {

    private fun visibleMgtv(): MobilePlayerChromeStateMachine =
        MobilePlayerChromeStateMachine(PlayerChromeCapabilities.MGTV).apply { showControls() }

    @Test
    fun `scrim height keeps safe bounds on 360dp short landscape`() {
        val top = MobilePlayerChromeHudPolicy.resolveScrimHeightPx(360, 112, 96, 0.18f)
        val bottom = MobilePlayerChromeHudPolicy.resolveScrimHeightPx(360, 152, 140, 0.26f)
        assertEquals(65, top)
        assertEquals(94, bottom)
        assertTrue(top + bottom < 360)
    }

    @Test
    fun `scrim height uses reference on 720dp viewport`() {
        assertEquals(112, MobilePlayerChromeHudPolicy.resolveScrimHeightPx(720, 112, 96, 0.18f))
        assertEquals(152, MobilePlayerChromeHudPolicy.resolveScrimHeightPx(720, 152, 140, 0.26f))
    }

    @Test
    fun `scrim height clamps to ratio cap on 412dp viewport without throwing`() {
        assertEquals(74, MobilePlayerChromeHudPolicy.resolveScrimHeightPx(412, 112, 96, 0.18f))
        assertEquals(107, MobilePlayerChromeHudPolicy.resolveScrimHeightPx(412, 152, 140, 0.26f))
    }

    @Test
    fun `scrim height returns zero for invalid viewport`() {
        assertEquals(0, MobilePlayerChromeHudPolicy.resolveScrimHeightPx(0, 112, 96, 0.18f))
        assertEquals(0, MobilePlayerChromeHudPolicy.resolveScrimHeightPx(-720, 152, 140, 0.26f))
        assertEquals(0, MobilePlayerChromeHudPolicy.resolveScrimHeightPx(720, 0, 96, 0.18f))
        assertEquals(0, MobilePlayerChromeHudPolicy.resolveScrimHeightPx(720, 112, 0, 0.18f))
    }

    @Test
    fun `more panel pauses auto hide and restores it on close`() {
        val policy = visibleMgtv()
        policy.setMorePanelOpen(true)
        assertTrue(policy.state.isMorePanelOpen)
        assertFalse(policy.shouldAutoHideControls())
        assertEquals(ChromeBackAction.CLOSE_MORE_PANEL, policy.onBackPressed())
        policy.setMorePanelOpen(false)
        assertFalse(policy.state.isMorePanelOpen)
        assertTrue(policy.shouldAutoHideControls())
    }

    @Test
    fun `lock drawer epg drawer error and pip mutually close more panel`() {
        visibleMgtv().run {
            setMorePanelOpen(true)
            toggleScreenLock()
            assertFalse(state.isMorePanelOpen)
            assertTrue(state.isScreenLocked)
        }
        visibleMgtv().run {
            setMorePanelOpen(true)
            setDrawerOpen(true)
            assertFalse(state.isMorePanelOpen)
        }
        visibleMgtv().run {
            setMorePanelOpen(true)
            setEpgDrawerOpen(true)
            assertFalse(state.isMorePanelOpen)
        }
        visibleMgtv().run {
            setMorePanelOpen(true)
            setErrorVisible(true)
            assertFalse(state.isMorePanelOpen)
        }
        visibleMgtv().run {
            setMorePanelOpen(true)
            setPictureInPictureMode(true)
            assertFalse(state.isMorePanelOpen)
        }
    }

    @Test
    fun `cctv engine without more entries cannot open panel`() {
        val policy = MobilePlayerChromeStateMachine(PlayerChromeCapabilities.CCTV).apply { showControls() }
        policy.setMorePanelOpen(true)
        assertFalse(policy.state.isMorePanelOpen)
    }

    @Test
    fun `more indicator lights for any active entry and respects capability mask`() {
        val mgtv = PlayerChromeCapabilities.MGTV
        assertFalse(
            MobilePlayerChromeActionPolicy.shouldShowMoreIndicator(
                MobilePlayerMoreIndicatorState(mgtv),
            ),
        )
        assertTrue(
            MobilePlayerChromeActionPolicy.shouldShowMoreIndicator(
                MobilePlayerMoreIndicatorState(mgtv, adAutoMuteEnabled = true),
            ),
        )
        assertTrue(
            MobilePlayerChromeActionPolicy.shouldShowMoreIndicator(
                MobilePlayerMoreIndicatorState(mgtv, videoEnhanceEnabled = true),
            ),
        )
        assertTrue(
            MobilePlayerChromeActionPolicy.shouldShowMoreIndicator(
                MobilePlayerMoreIndicatorState(mgtv, videoInfoVisible = true),
            ),
        )
        assertTrue(
            MobilePlayerChromeActionPolicy.shouldShowMoreIndicator(
                MobilePlayerMoreIndicatorState(mgtv, aspectRatioNonDefault = true),
            ),
        )
        assertFalse(
            MobilePlayerChromeActionPolicy.shouldShowMoreIndicator(
                MobilePlayerMoreIndicatorState(
                    capabilities = PlayerChromeCapabilities.CCTV,
                    adAutoMuteEnabled = true,
                    videoEnhanceEnabled = true,
                    videoInfoVisible = true,
                    aspectRatioNonDefault = true,
                ),
            ),
        )
    }
}
