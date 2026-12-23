package com.livetv.android.ui.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class VodCategoryCutoutGeometryTest {

    private val chips = listOf(
        VodCategoryCutoutGeometry.ChipMetrics(widthPx = 200, marginEndPx = 20),
        VodCategoryCutoutGeometry.ChipMetrics(widthPx = 200, marginEndPx = 20),
        VodCategoryCutoutGeometry.ChipMetrics(widthPx = 200, marginEndPx = 20),
    )
    private val centerCutout = listOf(
        VodCategoryCutoutGeometry.CutoutBand(left = 200, top = 0, right = 300, bottom = 140),
    )

    @Test
    fun categoryCapsulesClearOfCutoutNeedNoSpacer() {
        val placement = VodCategoryCutoutGeometry.requiredSpacer(
            chips = chips,
            tabsOriginXInWindowPx = 500,
            scrollXPx = 0,
            chipTopInWindowPx = 28,
            chipBottomInWindowPx = 196,
            bands = centerCutout,
            clearancePx = 20,
        )
        assertNull(placement)
    }

    @Test
    fun horizontalScrollSlidingCapsuleIntoCutoutInsertsSpacer() {
        val placement = VodCategoryCutoutGeometry.requiredSpacer(
            chips = chips,
            tabsOriginXInWindowPx = 500,
            scrollXPx = 200,
            chipTopInWindowPx = 28,
            chipBottomInWindowPx = 196,
            bands = centerCutout,
            clearancePx = 20,
        )
        assertNotNull(placement)
        assertEquals(0, placement!!.anchorIndex)
        assertEquals(20, placement.widthPx)
    }

    @Test
    fun deeperHorizontalScrollGrowsTheSpacerInsteadOfOverlappingCutout() {
        val placement = VodCategoryCutoutGeometry.requiredSpacer(
            chips = chips,
            tabsOriginXInWindowPx = 500,
            scrollXPx = 300,
            chipTopInWindowPx = 28,
            chipBottomInWindowPx = 196,
            bands = centerCutout,
            clearancePx = 20,
        )
        assertNotNull(placement)
        assertEquals(0, placement!!.anchorIndex)
        assertEquals(120, placement.widthPx)
    }

    @Test
    fun cutoutBandOutsideCapsuleVerticalRangeIsIgnored() {
        val placement = VodCategoryCutoutGeometry.requiredSpacer(
            chips = chips,
            tabsOriginXInWindowPx = 500,
            scrollXPx = 300,
            chipTopInWindowPx = 300,
            chipBottomInWindowPx = 468,
            bands = centerCutout,
            clearancePx = 20,
        )
        assertNull(placement)
    }

    @Test
    fun invalidChipMetricsOrEmptyBandsNeedNoSpacer() {
        assertNull(
            VodCategoryCutoutGeometry.requiredSpacer(
                chips = emptyList(),
                tabsOriginXInWindowPx = 0,
                scrollXPx = 0,
                chipTopInWindowPx = 28,
                chipBottomInWindowPx = 196,
                bands = centerCutout,
                clearancePx = 20,
            ),
        )
        assertNull(
            VodCategoryCutoutGeometry.requiredSpacer(
                chips = listOf(VodCategoryCutoutGeometry.ChipMetrics(widthPx = 0)),
                tabsOriginXInWindowPx = 500,
                scrollXPx = 0,
                chipTopInWindowPx = 28,
                chipBottomInWindowPx = 196,
                bands = centerCutout,
                clearancePx = 20,
            ),
        )
    }
}
