package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VodCatalogScrollLockPolicyTest {

    @Test
    fun `appbar direct drag is always disabled`() {
        assertFalse(VodCatalogScrollLockPolicy.APP_BAR_DIRECT_DRAG_ALLOWED)
    }

    @Test
    fun `upward drag pre-scrolls appbar and downward drag scrolls poster first`() {
        assertTrue(VodCatalogScrollLockPolicy.preScrollAppBarFirst(1))
        assertTrue(VodCatalogScrollLockPolicy.preScrollAppBarFirst(240))
        assertFalse(VodCatalogScrollLockPolicy.preScrollAppBarFirst(0))
        assertFalse(VodCatalogScrollLockPolicy.preScrollAppBarFirst(-1))
        assertFalse(VodCatalogScrollLockPolicy.preScrollAppBarFirst(-240))
    }
}
