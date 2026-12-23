package com.livetv.android.ui.shared

import org.junit.Assert.assertEquals
import org.junit.Test

class TopRoundedCornerGeometryTest {

    @Test
    fun largeCornerAtFlushHeaderRowRequiresHorizontalAvoidance() {
        assertEquals(40, TopRoundedCornerGeometry.insetForRadius(radiusPx = 115, contentTopPx = 28))
    }

    @Test
    fun contentAtOrBelowCornerRadiusNeedsNoExtraInset() {
        assertEquals(0, TopRoundedCornerGeometry.insetForRadius(radiusPx = 115, contentTopPx = 115))
        assertEquals(0, TopRoundedCornerGeometry.insetForRadius(radiusPx = 115, contentTopPx = 196))
    }

    @Test
    fun zeroRadiusDeviceNeedsNoExtraInset() {
        val insets = TopRoundedCornerGeometry.horizontalInsets(
            topLeftRadiusPx = 0,
            topRightRadiusPx = 0,
            contentTopPx = 28,
        )
        assertEquals(0, insets.leftPx)
        assertEquals(0, insets.rightPx)
        assertEquals(0, TopRoundedCornerGeometry.insetForRadius(radiusPx = -1, contentTopPx = 0))
    }

    @Test
    fun leftAndRightCornersAreComputedIndependently() {
        val insets = TopRoundedCornerGeometry.horizontalInsets(
            topLeftRadiusPx = 115,
            topRightRadiusPx = 75,
            contentTopPx = 28,
        )
        assertEquals(40, insets.leftPx)
        assertEquals(17, insets.rightPx)
    }

    @Test
    fun flushRowAtScreenTopRequiresFullRadiusInset() {
        val insets = TopRoundedCornerGeometry.horizontalInsets(
            topLeftRadiusPx = 115,
            topRightRadiusPx = 115,
            contentTopPx = 0,
        )
        assertEquals(115, insets.leftPx)
        assertEquals(115, insets.rightPx)
    }
}
