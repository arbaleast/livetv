package com.livetv.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [VideoEnhancePolicy] 与 [VideoEnhanceMode] 的纯 JVM 单元测试。
 */
class VideoEnhancePolicyTest {

    @Test
    fun `cycle wraps OFF to STANDARD to STRONG to FILM back to OFF`() {
        assertEquals(VideoEnhanceMode.STANDARD, VideoEnhanceMode.OFF.next())
        assertEquals(VideoEnhanceMode.STRONG, VideoEnhanceMode.STANDARD.next())
        assertEquals(VideoEnhanceMode.FILM, VideoEnhanceMode.STRONG.next())
        assertEquals(VideoEnhanceMode.OFF, VideoEnhanceMode.FILM.next())
    }

    @Test
    fun `storage round-trip falls back to OFF on unknown values`() {
        assertEquals(VideoEnhanceMode.OFF, VideoEnhanceMode.fromStorageValue(null))
        assertEquals(VideoEnhanceMode.OFF, VideoEnhanceMode.fromStorageValue(""))
        assertEquals(VideoEnhanceMode.OFF, VideoEnhanceMode.fromStorageValue("unknown_mode"))
        assertEquals(VideoEnhanceMode.STANDARD, VideoEnhanceMode.fromStorageValue(VideoEnhanceMode.STANDARD.storageValue))
        assertEquals(VideoEnhanceMode.STRONG, VideoEnhanceMode.fromStorageValue(VideoEnhanceMode.STRONG.storageValue))
        assertEquals(VideoEnhanceMode.FILM, VideoEnhanceMode.fromStorageValue(VideoEnhanceMode.FILM.storageValue))
        assertEquals(VideoEnhanceMode.OFF, VideoEnhanceMode.fromStorageValue(VideoEnhanceMode.OFF.storageValue))
    }

    @Test
    fun `OFF mode never applies effects on player startup`() {
        assertFalse(VideoEnhancePolicy.shouldApplyOnPlayerStart(VideoEnhanceMode.OFF))
        assertTrue(VideoEnhancePolicy.shouldApplyOnPlayerStart(VideoEnhanceMode.STANDARD))
        assertTrue(VideoEnhancePolicy.shouldApplyOnPlayerStart(VideoEnhanceMode.STRONG))
        assertTrue(VideoEnhancePolicy.shouldApplyOnPlayerStart(VideoEnhanceMode.FILM))
    }

    @Test
    fun `bypass skips 1080p and invalid dimensions while enhancing SD and 720p`() {
        assertTrue(VideoEnhancePolicy.shouldBypassForSource(0, 0))
        assertTrue(VideoEnhancePolicy.shouldBypassForSource(-1, 360))
        assertFalse(VideoEnhancePolicy.shouldBypassForSource(640, 360))
        assertFalse(VideoEnhancePolicy.shouldBypassForSource(960, 540))
        assertFalse(VideoEnhancePolicy.shouldBypassForSource(1280, 720))
        assertFalse(VideoEnhancePolicy.shouldBypassForSource(720, 1280))
        assertTrue(VideoEnhancePolicy.shouldBypassForSource(1920, 1080))
        assertTrue(VideoEnhancePolicy.shouldBypassForSource(1080, 1920))
        assertTrue(VideoEnhancePolicy.shouldBypassForSource(3840, 2160))
        assertTrue(VideoEnhancePolicy.shouldBypassForSource(1440, 1080))
    }

    @Test
    fun `film bypass only skips above 1080p so 1080p can run RCAS`() {
        assertTrue(VideoEnhancePolicy.shouldBypassForFilmSource(0, 0))
        assertFalse(VideoEnhancePolicy.shouldBypassForFilmSource(1920, 1080))
        assertFalse(VideoEnhancePolicy.shouldBypassForFilmSource(1080, 1920))
        assertFalse(VideoEnhancePolicy.shouldBypassForFilmSource(1280, 720))
        assertFalse(VideoEnhancePolicy.shouldBypassForFilmSource(1440, 1080))
        assertTrue(VideoEnhancePolicy.shouldBypassForFilmSource(3840, 2160))
        assertTrue(VideoEnhancePolicy.shouldBypassForFilmSource(1920, 1081))
    }

    @Test
    fun `asset shader paths map deterministically per active mode`() {
        assertEquals(null, VideoEnhancePolicy.shaderAssetPath(VideoEnhanceMode.OFF))
        assertEquals("shaders/a4k_standard.passes", VideoEnhancePolicy.shaderAssetPath(VideoEnhanceMode.STANDARD))
        assertEquals("shaders/a4k_strong.passes", VideoEnhancePolicy.shaderAssetPath(VideoEnhanceMode.STRONG))
        assertEquals(null, VideoEnhancePolicy.shaderAssetPath(VideoEnhanceMode.FILM))
        assertEquals(null, VideoEnhancePolicy.shader4xAssetPath(VideoEnhanceMode.OFF))
        assertEquals("shaders/a4k_standard_4x.passes", VideoEnhancePolicy.shader4xAssetPath(VideoEnhanceMode.STANDARD))
        assertEquals("shaders/a4k_strong_4x.passes", VideoEnhancePolicy.shader4xAssetPath(VideoEnhanceMode.STRONG))
        assertEquals(null, VideoEnhancePolicy.shader4xAssetPath(VideoEnhanceMode.FILM))
    }

    @Test
    fun `scale factor selects 4x for 360p-480p, 2x for 540p-720p, and 1x for 1080p or OFF`() {
        assertEquals(4, VideoEnhancePolicy.scaleFactorForSource(VideoEnhanceMode.STANDARD, 640, 360))
        assertEquals(4, VideoEnhancePolicy.scaleFactorForSource(VideoEnhanceMode.STRONG, 854, 480))
        assertEquals(4, VideoEnhancePolicy.scaleFactorForSource(VideoEnhanceMode.STANDARD, 480, 854))
        assertEquals(2, VideoEnhancePolicy.scaleFactorForSource(VideoEnhanceMode.STANDARD, 960, 540))
        assertEquals(2, VideoEnhancePolicy.scaleFactorForSource(VideoEnhanceMode.STRONG, 1280, 720))
        assertEquals(2, VideoEnhancePolicy.scaleFactorForSource(VideoEnhanceMode.STANDARD, 720, 1280))
        assertEquals(1, VideoEnhancePolicy.scaleFactorForSource(VideoEnhanceMode.STANDARD, 1920, 1080))
        assertEquals(2, VideoEnhancePolicy.scaleFactorForSource(VideoEnhanceMode.FILM, 1280, 720))
        assertEquals(1, VideoEnhancePolicy.scaleFactorForSource(VideoEnhanceMode.FILM, 1920, 1080))
        assertEquals(1, VideoEnhancePolicy.scaleFactorForSource(VideoEnhanceMode.OFF, 640, 360))
    }

    @Test
    fun `film 2x requires source at most 720p and display caps that hold both output edges`() {
        assertTrue(VideoEnhancePolicy.shouldUseFilm2xForSource(1280, 720))
        assertTrue(VideoEnhancePolicy.shouldUseFilm2xForSource(960, 540, 2560, 1440))
        assertFalse(VideoEnhancePolicy.shouldUseFilm2xForSource(1280, 720, 1920, 1080))
        assertFalse(VideoEnhancePolicy.shouldUseFilm2xForSource(1920, 1080))
        assertFalse(VideoEnhancePolicy.shouldUseFilm2xForSource(1440, 1080))
    }

    @Test
    fun `orientation does not change resolution class or 4x eligibility`() {
        assertFalse(VideoEnhancePolicy.shouldUse4xForSource(720, 1280))
        assertTrue(VideoEnhancePolicy.shouldUse4xForSource(480, 854))
        assertFalse(VideoEnhancePolicy.shouldUse4xForSource(540, 960))
    }

    @Test
    fun `1080p display cap turns 480p and 360p 4x into 2x`() {
        assertFalse(VideoEnhancePolicy.shouldUse4xForSource(854, 480, 1920, 1080))
        assertFalse(VideoEnhancePolicy.shouldUse4xForSource(640, 360, 1920, 1080))
        assertEquals(
            2,
            VideoEnhancePolicy.scaleFactorForSource(
                VideoEnhanceMode.STANDARD,
                854,
                480,
                displayLongEdgePx = 1920,
                displayShortEdgePx = 1080,
            ),
        )
    }

    @Test
    fun `high density display allows 4x only when both output edges fit`() {
        assertTrue(VideoEnhancePolicy.shouldUse4xForSource(640, 360, 3200, 1440))
        assertFalse(VideoEnhancePolicy.shouldUse4xForSource(854, 480, 3200, 1440))
        assertEquals(
            4,
            VideoEnhancePolicy.scaleFactorForSource(
                VideoEnhanceMode.STANDARD,
                640,
                360,
                displayLongEdgePx = 3200,
                displayShortEdgePx = 1440,
            ),
        )
        assertEquals(
            2,
            VideoEnhancePolicy.scaleFactorForSource(
                VideoEnhanceMode.STANDARD,
                854,
                480,
                displayLongEdgePx = 3200,
                displayShortEdgePx = 1440,
            ),
        )
    }

    @Test
    fun `unset display cap keeps existing 4x behavior`() {
        assertTrue(VideoEnhancePolicy.shouldUse4xForSource(854, 480))
        assertEquals(4, VideoEnhancePolicy.scaleFactorForSource(VideoEnhanceMode.STANDARD, 854, 480))
    }

    @Test
    fun `display cap boundary uses greater than`() {
        assertEquals(
            4,
            VideoEnhancePolicy.scaleFactorForSource(
                VideoEnhanceMode.STANDARD,
                640,
                360,
                displayLongEdgePx = 2560,
                displayShortEdgePx = 1440,
            ),
        )
        assertEquals(
            2,
            VideoEnhancePolicy.scaleFactorForSource(
                VideoEnhanceMode.STANDARD,
                640,
                360,
                displayLongEdgePx = 2559,
                displayShortEdgePx = 1440,
            ),
        )
    }

    @Test
    fun `resolveStatus distinguishes OFF, active 2x, and 1080p bypass`() {
        assertEquals(
            VideoEnhanceStatus.OFF,
            VideoEnhancePolicy.resolveStatus(VideoEnhanceMode.OFF, 640, 360),
        )
        assertEquals(
            VideoEnhanceStatus.ACTIVE_STANDARD,
            VideoEnhancePolicy.resolveStatus(VideoEnhanceMode.STANDARD, 640, 360),
        )
        assertEquals(
            VideoEnhanceStatus.ACTIVE_STRONG,
            VideoEnhancePolicy.resolveStatus(VideoEnhanceMode.STRONG, 960, 540),
        )
        assertEquals(
            VideoEnhanceStatus.ACTIVE_STANDARD,
            VideoEnhancePolicy.resolveStatus(VideoEnhanceMode.STANDARD, 720, 1280),
        )
        assertEquals(
            VideoEnhanceStatus.ACTIVE_FILM,
            VideoEnhancePolicy.resolveStatus(VideoEnhanceMode.FILM, 1280, 720),
        )
        assertEquals(
            VideoEnhanceStatus.BYPASSED_HIGH_RES,
            VideoEnhancePolicy.resolveStatus(VideoEnhanceMode.STANDARD, 1920, 1080),
        )
        assertEquals(
            VideoEnhanceStatus.ACTIVE_FILM,
            VideoEnhancePolicy.resolveStatus(VideoEnhanceMode.FILM, 1920, 1080),
        )
        assertEquals(
            VideoEnhanceStatus.BYPASSED_HIGH_RES,
            VideoEnhancePolicy.resolveStatus(VideoEnhanceMode.FILM, 3840, 2160),
        )
    }

    @Test
    fun `formatCodecLabel maps common MIME types cleanly`() {
        assertEquals("H.264", VideoEnhancePolicy.formatCodecLabel("video/avc"))
        assertEquals("H.265", VideoEnhancePolicy.formatCodecLabel("video/hevc"))
        assertEquals("AV1", VideoEnhancePolicy.formatCodecLabel("video/av01"))
        assertEquals("未知", VideoEnhancePolicy.formatCodecLabel(null))
    }
}
