package com.livetv.android.ui.player

import com.livetv.android.R
import com.livetv.android.util.VideoEnhanceBypassReason
import com.livetv.android.util.VideoEnhanceMode
import com.livetv.android.util.VideoEnhanceRuntimeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 手机点播/直播共用的超分运行态文案映射测试，无需 Robolectric。
 */
class VideoEnhanceUiTextTest {

    @Test
    fun `active status keeps selected mode label`() {
        val runtime = VideoEnhanceRuntimeState.active(
            inputWidth = 1280,
            inputHeight = 720,
            outputWidth = 2560,
            outputHeight = 1440,
            scale = 2,
        )
        assertEquals(
            R.string.player_video_info_status_standard,
            VideoEnhanceUiText.statusRes(VideoEnhanceMode.STANDARD, runtime),
        )
        assertEquals(
            R.string.player_video_info_status_strong,
            VideoEnhanceUiText.statusRes(VideoEnhanceMode.STRONG, runtime),
        )
        assertEquals(
            R.string.player_video_info_status_film_fsr1,
            VideoEnhanceUiText.statusRes(VideoEnhanceMode.FILM, runtime),
        )
        assertEquals(
            R.string.player_enhance_film,
            VideoEnhanceUiText.modeLabelRes(VideoEnhanceMode.FILM),
        )
    }

    @Test
    fun `film active status distinguishes 2x FSR1 from 1x RCAS`() {
        val rcas = VideoEnhanceRuntimeState.active(
            inputWidth = 1920,
            inputHeight = 1080,
            outputWidth = 1920,
            outputHeight = 1080,
            scale = 1,
        )
        assertEquals(
            R.string.player_video_info_status_film_rcas,
            VideoEnhanceUiText.statusRes(VideoEnhanceMode.FILM, rcas),
        )
        val fsr1 = VideoEnhanceRuntimeState.active(
            inputWidth = 1280,
            inputHeight = 720,
            outputWidth = 2560,
            outputHeight = 1440,
            scale = 2,
        )
        assertEquals(
            R.string.player_video_info_status_film_fsr1,
            VideoEnhanceUiText.statusRes(VideoEnhanceMode.FILM, fsr1),
        )
    }

    @Test
    fun `high resolution and HDR bypass map to explicit reasons`() {
        val highResolution = VideoEnhanceRuntimeState.bypassed(
            VideoEnhanceBypassReason.HIGH_RESOLUTION,
            inputWidth = 1920,
            inputHeight = 1080,
        )
        val hdr = VideoEnhanceRuntimeState.bypassed(VideoEnhanceBypassReason.HDR_UNSUPPORTED)

        assertEquals(
            R.string.player_video_info_status_bypass_reason,
            VideoEnhanceUiText.statusRes(VideoEnhanceMode.STANDARD, highResolution),
        )
        assertEquals(
            R.string.player_video_info_enhance_reason_high_res,
            VideoEnhanceUiText.reasonRes(highResolution.reason),
        )
        assertEquals(
            R.string.player_video_info_enhance_reason_hdr,
            VideoEnhanceUiText.reasonRes(hdr.reason),
        )
    }

    @Test
    fun `failed fallback keeps failure status and concrete reason`() {
        val failed = VideoEnhanceRuntimeState.failedFallback(
            VideoEnhanceBypassReason.GL_RENDER_FAILED,
            inputWidth = 1280,
            inputHeight = 720,
        )
        assertEquals(
            R.string.player_video_info_status_failed,
            VideoEnhanceUiText.statusRes(VideoEnhanceMode.STANDARD, failed),
        )
        assertEquals(
            R.string.player_video_info_enhance_reason_gl_render,
            VideoEnhanceUiText.reasonRes(failed.reason),
        )
    }

    @Test
    fun `live mobile HUD uses shared runtime status text`() {
        val source = File(
            "src/main/java/com/livetv/android/ui/mobile/MobileNativePlayerActivity.kt",
        ).readText(Charsets.UTF_8)

        assertTrue(source.contains("VideoEnhanceUiText.switchHudText(this, videoEnhanceMode, runtime)"))
        assertTrue(source.contains("VideoEnhanceUiText.statusText(this, snap.enhanceMode, runtime)"))
        assertFalse(source.contains("enhanceReasonLabel("))
        assertFalse(source.contains("player_enhance_hud_format, label"))
    }
}
