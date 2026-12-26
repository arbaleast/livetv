package com.livetv.android.ui.mobile

import com.livetv.android.ui.shared.DefaultHomePage
import org.junit.Assert.assertEquals
import org.junit.Test

class MobileHomePagePolicyTest {

    @Test
    fun `effective default page falls back to live when vod is unavailable`() {
        assertEquals(
            DefaultHomePage.VOD,
            MobileHomePagePolicy.resolveEffectiveDefaultPage(DefaultHomePage.VOD, vodEnabled = true),
        )
        assertEquals(
            DefaultHomePage.LIVE,
            MobileHomePagePolicy.resolveEffectiveDefaultPage(DefaultHomePage.VOD, vodEnabled = false),
        )
        assertEquals(
            DefaultHomePage.LIVE,
            MobileHomePagePolicy.resolveEffectiveDefaultPage(DefaultHomePage.LIVE, vodEnabled = true),
        )
    }

    @Test
    fun `initial page prefers explicit intent then saved page then effective default`() {
        assertEquals(
            DefaultHomePage.LIVE,
            MobileHomePagePolicy.resolveInitialPage(
                explicitStartPage = DefaultHomePage.LIVE,
                savedPage = DefaultHomePage.VOD,
                effectiveDefaultPage = DefaultHomePage.VOD,
                vodEnabled = true,
            ),
        )
        assertEquals(
            DefaultHomePage.VOD,
            MobileHomePagePolicy.resolveInitialPage(
                explicitStartPage = null,
                savedPage = DefaultHomePage.VOD,
                effectiveDefaultPage = DefaultHomePage.LIVE,
                vodEnabled = true,
            ),
        )
        assertEquals(
            DefaultHomePage.VOD,
            MobileHomePagePolicy.resolveInitialPage(
                explicitStartPage = null,
                savedPage = null,
                effectiveDefaultPage = DefaultHomePage.VOD,
                vodEnabled = true,
            ),
        )
    }

    @Test
    fun `vod initial page falls back to live when vod gate is disabled`() {
        assertEquals(
            DefaultHomePage.LIVE,
            MobileHomePagePolicy.resolveInitialPage(
                explicitStartPage = DefaultHomePage.VOD,
                savedPage = null,
                effectiveDefaultPage = DefaultHomePage.VOD,
                vodEnabled = false,
            ),
        )
        assertEquals(
            DefaultHomePage.LIVE,
            MobileHomePagePolicy.resolveInitialPage(
                explicitStartPage = null,
                savedPage = DefaultHomePage.VOD,
                effectiveDefaultPage = DefaultHomePage.VOD,
                vodEnabled = false,
            ),
        )
        assertEquals(
            DefaultHomePage.LIVE,
            MobileHomePagePolicy.resolveInitialPage(
                explicitStartPage = DefaultHomePage.VOD,
                savedPage = DefaultHomePage.VOD,
                effectiveDefaultPage = DefaultHomePage.VOD,
                vodEnabled = false,
            ),
        )
    }

    @Test
    fun `back action is symmetric around the effective default page`() {
        assertEquals(
            HomeBackAction.EXIT,
            MobileHomePagePolicy.resolveBackAction(DefaultHomePage.LIVE, DefaultHomePage.LIVE),
        )
        assertEquals(
            HomeBackAction.SWITCH_TO_LIVE,
            MobileHomePagePolicy.resolveBackAction(DefaultHomePage.VOD, DefaultHomePage.LIVE),
        )
        assertEquals(
            HomeBackAction.EXIT,
            MobileHomePagePolicy.resolveBackAction(DefaultHomePage.VOD, DefaultHomePage.VOD),
        )
        assertEquals(
            HomeBackAction.SWITCH_TO_VOD,
            MobileHomePagePolicy.resolveBackAction(DefaultHomePage.LIVE, DefaultHomePage.VOD),
        )
    }
}
