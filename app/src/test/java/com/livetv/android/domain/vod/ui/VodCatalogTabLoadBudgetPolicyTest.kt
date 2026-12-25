package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VodCatalogTabLoadBudgetPolicyTest {

    @Test
    fun `settling blocks uncached poster loads while idle and dragging allow them`() {
        assertFalse(VodCatalogPosterLoadPolicy.allowsUncachedPosterLoad(VodCatalogScrollPhase.SETTLING))
        assertTrue(VodCatalogPosterLoadPolicy.allowsUncachedPosterLoad(VodCatalogScrollPhase.IDLE))
        assertTrue(VodCatalogPosterLoadPolicy.allowsUncachedPosterLoad(VodCatalogScrollPhase.DRAGGING))
    }

    @Test
    fun `visible posters are refilled only when settling returns to idle`() {
        assertTrue(
            VodCatalogPosterLoadPolicy.shouldRefillVisible(
                VodCatalogScrollPhase.IDLE,
                VodCatalogScrollPhase.SETTLING,
            ),
        )
        assertFalse(
            VodCatalogPosterLoadPolicy.shouldRefillVisible(
                VodCatalogScrollPhase.IDLE,
                VodCatalogScrollPhase.DRAGGING,
            ),
        )
        assertFalse(
            VodCatalogPosterLoadPolicy.shouldRefillVisible(
                VodCatalogScrollPhase.SETTLING,
                VodCatalogScrollPhase.SETTLING,
            ),
        )
    }

    @Test
    fun `visible range clamps to item bounds and rejects empty lists`() {
        assertEquals(2..5, VodCatalogPosterLoadPolicy.visibleRange(2, 5, 10))
        assertNull(VodCatalogPosterLoadPolicy.visibleRange(-1, 12, 10))
        assertEquals(0..0, VodCatalogPosterLoadPolicy.visibleRange(0, 0, 1))
        assertNull(VodCatalogPosterLoadPolicy.visibleRange(0, 0, 0))
        assertNull(VodCatalogPosterLoadPolicy.visibleRange(3, 2, 10))
        assertNull(VodCatalogPosterLoadPolicy.visibleRange(-1, -1, 10))
    }

    @Test
    fun `poster column width subtracts container padding list padding and column gaps`() {
        // 1200 - 0(容器) - 64(列表左右 padding) - 20 * 2(两处列间距) = 1096，再按 3 列均分。
        assertEquals(
            365,
            VodCatalogPosterLoadPolicy.posterColumnWidthPx(
                viewportWidthPx = 1200,
                contentHorizontalPaddingPx = 0,
                listHorizontalPaddingPx = 64,
                horizontalSpacingPx = 20,
                spanCount = 3,
            ),
        )
        assertEquals(
            0,
            VodCatalogPosterLoadPolicy.posterColumnWidthPx(1200, 0, 0, 0, 0),
        )
        assertEquals(
            1,
            VodCatalogPosterLoadPolicy.posterColumnWidthPx(100, 100, 0, 0, 3),
        )
    }

    @Test
    fun `hasMore treats a short tmdb page as the last page`() {
        assertTrue(VodCatalogPaginationMath.hasMore(20))
        assertFalse(VodCatalogPaginationMath.hasMore(19))
        assertFalse(VodCatalogPaginationMath.hasMore(0))
        assertEquals(20, VodCatalogPaginationMath.DISCOVER_PAGE_SIZE)
        assertFalse(VodCatalogPaginationMath.hasMore(20, pageSize = 0))
    }
}
