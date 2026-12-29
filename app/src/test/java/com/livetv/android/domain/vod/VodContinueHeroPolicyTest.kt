package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VodContinueHeroPolicyTest {

    @Test
    fun `overlay fades linearly between 055 and 082`() {
        assertEquals(0f, VodContinueHeroPolicy.overlayAlpha(0f), 0.0001f)
        assertEquals(0f, VodContinueHeroPolicy.overlayAlpha(0.55f), 0.0001f)
        assertEquals(0.5f, VodContinueHeroPolicy.overlayAlpha(0.685f), 0.0001f)
        assertEquals(1f, VodContinueHeroPolicy.overlayAlpha(0.82f), 0.0001f)
        assertEquals(1f, VodContinueHeroPolicy.overlayAlpha(1f), 0.0001f)
    }

    @Test
    fun `expanded click threshold is 075 inclusive`() {
        assertFalse(VodContinueHeroPolicy.isExpandedCard(0.749f))
        assertTrue(VodContinueHeroPolicy.isExpandedCard(0.75f))
        assertTrue(VodContinueHeroPolicy.isExpandedCard(1f))
    }

    @Test
    fun `backdrop wins then blurred poster then none`() {
        assertEquals(
            VodHeroBackdropKind.BACKDROP,
            VodContinueHeroPolicy.backdropKind("backdrop", "poster"),
        )
        assertEquals(
            VodHeroBackdropKind.BLURRED_POSTER,
            VodContinueHeroPolicy.backdropKind(null, "poster"),
        )
        assertEquals(
            VodHeroBackdropKind.NONE,
            VodContinueHeroPolicy.backdropKind(" ", null),
        )
    }
}
