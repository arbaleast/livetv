package com.livetv.android.media

import com.livetv.android.util.VideoEnhanceBypassReason
import com.livetv.android.util.VideoEnhanceMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CasGlEffectTest {

    @Test
    fun `FSR1 film mode runs 1080p and below and bypasses above 1080p`() {
        val effect = CasGlEffect(mode = VideoEnhanceMode.FILM)

        assertFalse(effect.isNoOp(1920, 1080))
        assertFalse(effect.isNoOp(1080, 1920))
        assertFalse(effect.isNoOp(1280, 720))
        assertFalse(effect.isNoOp(720, 1280))
        assertFalse(effect.isNoOp(1440, 1080))
        assertTrue(effect.isNoOp(3840, 2160))
    }

    @Test
    fun `non FILM mode never runs CAS`() {
        val effect = CasGlEffect(mode = VideoEnhanceMode.STANDARD)

        assertTrue(effect.isNoOp(1280, 720))
    }

    @Test
    fun `HDR selects bypass before shader execution`() {
        assertEquals(
            VideoEnhanceBypassReason.HDR_UNSUPPORTED,
            CasGlEffect.bypassReasonForHdr(useHdr = true),
        )
        assertNull(CasGlEffect.bypassReasonForHdr(useHdr = false))
    }
}
