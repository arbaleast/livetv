package com.livetv.android.ui.shared

import com.livetv.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeModeSwitchPolicyTest {

    @Test
    fun `live state shows live label with switch icon and targets vod`() {
        val state = HomeModeSwitchPolicy.resolveState(vodEnabled = true, isVodActive = false)
        val visual = HomeModeSwitchPolicy.visual(state)

        assertEquals(HomeModeSwitchState.LIVE, state)
        assertEquals(R.string.mobile_home_tab_live, visual.labelRes)
        assertEquals(R.string.mobile_mode_switch_to_vod, visual.contentDescriptionRes)
        assertTrue(visual.showSwitchIcon)
        assertEquals(HomeModeSwitchState.VOD, visual.clickTarget)
        assertEquals(HomeModeSwitchState.VOD, HomeModeSwitchPolicy.toggle(state))
    }

    @Test
    fun `vod state shows vod label with switch icon and targets live`() {
        val state = HomeModeSwitchPolicy.resolveState(vodEnabled = true, isVodActive = true)
        val visual = HomeModeSwitchPolicy.visual(state)

        assertEquals(HomeModeSwitchState.VOD, state)
        assertEquals(R.string.mobile_home_tab_vod, visual.labelRes)
        assertEquals(R.string.mobile_mode_switch_to_live, visual.contentDescriptionRes)
        assertTrue(visual.showSwitchIcon)
        assertEquals(HomeModeSwitchState.LIVE, visual.clickTarget)
        assertEquals(HomeModeSwitchState.LIVE, HomeModeSwitchPolicy.toggle(state))
    }

    @Test
    fun `hidden unconfigured state shows static live and ignores click`() {
        val state = HomeModeSwitchPolicy.resolveState(vodEnabled = false, isVodActive = true)
        val visual = HomeModeSwitchPolicy.visual(state)

        assertEquals(HomeModeSwitchState.HIDDEN_UNCONFIGURED, state)
        assertEquals(R.string.mobile_home_tab_live, visual.labelRes)
        assertFalse(visual.showSwitchIcon)
        assertNull(visual.clickTarget)
        assertNull(HomeModeSwitchPolicy.toggle(state))
    }

    @Test
    fun `single pill click directly toggles live and vod`() {
        assertEquals(
            HomeModeSwitchAction.TOGGLE_TO_VOD,
            HomeModeSwitchPolicy.onPillClick(HomeModeSwitchState.LIVE),
        )
        assertEquals(
            HomeModeSwitchAction.TOGGLE_TO_LIVE,
            HomeModeSwitchPolicy.onPillClick(HomeModeSwitchState.VOD),
        )
        assertEquals(
            HomeModeSwitchAction.NONE,
            HomeModeSwitchPolicy.onPillClick(HomeModeSwitchState.HIDDEN_UNCONFIGURED),
        )
    }

    @Test
    fun `animation duration degrades to zero when animations are disabled`() {
        assertEquals(HomeModeSwitchPolicy.ANIMATION_DURATION_MS, HomeModeSwitchPolicy.animationDurationMs(true))
        assertEquals(0L, HomeModeSwitchPolicy.animationDurationMs(false))
    }

    @Test
    fun `pill minimum widths stay single-row for summary states`() {
        assertEquals(88, HomeModeSwitchPolicy.visual(HomeModeSwitchState.LIVE).pillMinWidthDp)
        assertEquals(96, HomeModeSwitchPolicy.visual(HomeModeSwitchState.VOD).pillMinWidthDp)
        assertEquals(88, HomeModeSwitchPolicy.visual(HomeModeSwitchState.HIDDEN_UNCONFIGURED).pillMinWidthDp)
    }
}
