package com.livetv.android.ui.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 顶部居中磨砂胶囊 HUD 的纯 JVM 策略测试：安全区偏移、图标分档、互斥与边界震动防抖。
 */
class MobilePlayerChromeHudCapsulePolicyTest {

    @Test
    fun `hud top follows safe area plus fixed margin`() {
        assertEquals(40, MobilePlayerChromePolicy.resolveHudTopMarginPx(0, 2.5f))
        assertEquals(120, MobilePlayerChromePolicy.resolveHudTopMarginPx(72, 3f))
        assertEquals(24, MobilePlayerChromePolicy.resolveHudTopMarginPx(-10, 1.5f))
        assertEquals(0, MobilePlayerChromePolicy.resolveHudTopMarginPx(0, -1f))
    }

    @Test
    fun `volume icon tiers split mute low and high`() {
        assertEquals(HudVolumeTier.MUTE, MobilePlayerChromePolicy.hudVolumeTier(0))
        assertEquals(HudVolumeTier.LOW, MobilePlayerChromePolicy.hudVolumeTier(1))
        assertEquals(HudVolumeTier.LOW, MobilePlayerChromePolicy.hudVolumeTier(50))
        assertEquals(HudVolumeTier.HIGH, MobilePlayerChromePolicy.hudVolumeTier(51))
        assertEquals(HudVolumeTier.HIGH, MobilePlayerChromePolicy.hudVolumeTier(100))
        assertEquals(HudVolumeTier.MUTE, MobilePlayerChromePolicy.hudVolumeTier(-10))
        assertEquals(HudVolumeTier.HIGH, MobilePlayerChromePolicy.hudVolumeTier(120))
    }

    @Test
    fun `brightness icon dims only at zero`() {
        assertEquals(0.65f, MobilePlayerChromePolicy.hudBrightnessAlpha(0), 0.0001f)
        assertEquals(1f, MobilePlayerChromePolicy.hudBrightnessAlpha(1), 0.0001f)
        assertEquals(1f, MobilePlayerChromePolicy.hudBrightnessAlpha(100), 0.0001f)
    }

    @Test
    fun `meter and text hide speed capsule while speed and error clear hud`() {
        assertEquals(
            PlayerHudConflict.HIDE_SPEED_CAPSULE,
            MobilePlayerChromePolicy.resolveHudConflict(PlayerHudRequest.METER),
        )
        assertEquals(
            PlayerHudConflict.HIDE_SPEED_CAPSULE,
            MobilePlayerChromePolicy.resolveHudConflict(PlayerHudRequest.TEXT),
        )
        assertEquals(
            PlayerHudConflict.HIDE_HUD,
            MobilePlayerChromePolicy.resolveHudConflict(PlayerHudRequest.SPEED),
        )
        assertEquals(
            PlayerHudConflict.HIDE_HUD,
            MobilePlayerChromePolicy.resolveHudConflict(PlayerHudRequest.ERROR),
        )
    }

    @Test
    fun `hud timing constants stay aligned with spec`() {
        assertEquals(16, MobilePlayerChromePolicy.HUD_TOP_MARGIN_DP)
        assertEquals(600L, MobilePlayerChromePolicy.HUD_METER_FADE_DELAY_MS)
        assertEquals(180L, MobilePlayerChromePolicy.HUD_FADE_MS)
        assertEquals(80L, MobilePlayerChromePolicy.HUD_RESUME_DURATION_MS)
        assertEquals(100L, MobilePlayerChromePolicy.HUD_ENTER_DURATION_MS)
        assertEquals(4, MobilePlayerChromePolicy.HUD_ENTER_TRANSLATION_DP)
    }

    @Test
    fun `boundary haptic fires once while staying at low edge`() {
        val gate = HudBoundaryHapticGate()
        assertTrue(gate.observe(0))
        assertFalse(gate.observe(0))
        assertFalse(gate.observe(40))
        assertTrue(gate.observe(0))
        gate.reset()
        assertTrue(gate.observe(0))
    }

    @Test
    fun `boundary haptic fires once while staying at high edge`() {
        val gate = HudBoundaryHapticGate()
        assertTrue(gate.observe(100))
        assertFalse(gate.observe(100))
        assertFalse(gate.observe(60))
        assertTrue(gate.observe(100))
        gate.reset()
        assertTrue(gate.observe(100))
    }

    @Test
    fun `moving directly between both boundaries re-arms each edge`() {
        val gate = HudBoundaryHapticGate()
        assertTrue(gate.observe(0))
        assertTrue(gate.observe(100))
        assertTrue(gate.observe(0))
        assertFalse(gate.observe(0))
    }
}
