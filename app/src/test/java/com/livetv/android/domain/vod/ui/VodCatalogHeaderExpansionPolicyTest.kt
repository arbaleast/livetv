package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VodCatalogHeaderExpansionPolicyTest {

    @Test
    fun `history shown at list top always expands appbar`() {
        assertTrue(
            VodCatalogHeaderExpansionPolicy.shouldExpandWhenHistoryShown(
                recyclerAtTop = true,
                appBarHasNonZeroOffset = false,
            ),
        )
        assertTrue(
            VodCatalogHeaderExpansionPolicy.shouldExpandWhenHistoryShown(
                recyclerAtTop = true,
                appBarHasNonZeroOffset = true,
            ),
        )
    }

    @Test
    fun `history shown with residual appbar offset expands even away from top`() {
        assertTrue(
            VodCatalogHeaderExpansionPolicy.shouldExpandWhenHistoryShown(
                recyclerAtTop = false,
                appBarHasNonZeroOffset = true,
            ),
        )
    }

    @Test
    fun `normal collapsed appbar away from top is not forced back to expanded`() {
        assertFalse(
            VodCatalogHeaderExpansionPolicy.shouldExpandWhenHistoryShown(
                recyclerAtTop = false,
                appBarHasNonZeroOffset = false,
            ),
        )
    }
}
