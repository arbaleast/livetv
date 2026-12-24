package com.livetv.android.ui.player

import com.livetv.android.R
import com.livetv.android.util.VideoEnhanceBypassReason
import com.livetv.android.util.VideoEnhanceMode
import com.livetv.android.util.VideoEnhanceRuntimeState
import org.junit.Assert.assertEquals
import org.junit.Test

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
}
