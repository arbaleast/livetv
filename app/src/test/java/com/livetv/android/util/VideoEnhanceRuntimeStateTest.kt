package com.livetv.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class VideoEnhanceRuntimeStateTest {

    @Test
    fun `mode selection drives OFF to INITIALIZING to ACTIVE and back to OFF`() {
        val tracker = VideoEnhanceRuntimeTracker()

        tracker.onModeSelected(VideoEnhanceMode.STANDARD)
        assertEquals(VideoEnhanceRuntimeStatus.INITIALIZING, tracker.state.status)

        val active = VideoEnhanceRuntimeState.active(
            inputWidth = 1280,
            inputHeight = 720,
            outputWidth = 2560,
            outputHeight = 1440,
            scale = 2,
        )
        tracker.onEffectState(active)
        assertEquals(active, tracker.state)
        assertFalse(tracker.state.status == VideoEnhanceRuntimeStatus.OFF)

        tracker.onModeSelected(VideoEnhanceMode.OFF)
        assertEquals(VideoEnhanceRuntimeStatus.OFF, tracker.state.status)
    }

    @Test
    fun `late GL callback after OFF does not revive active state`() {
        val tracker = VideoEnhanceRuntimeTracker()
        tracker.onModeSelected(VideoEnhanceMode.STRONG)
        tracker.onModeSelected(VideoEnhanceMode.OFF)

        tracker.onEffectState(
            VideoEnhanceRuntimeState.active(640, 360, 2560, 1440, 4)
        )

        assertEquals(VideoEnhanceRuntimeStatus.OFF, tracker.state.status)
    }

    @Test
    fun `HDR skip is reported as bypassed with reason`() {
        val tracker = VideoEnhanceRuntimeTracker()
        tracker.onModeSelected(VideoEnhanceMode.STANDARD)

        tracker.onEffectState(
            VideoEnhanceRuntimeState.bypassed(
                reason = VideoEnhanceBypassReason.HDR_UNSUPPORTED,
                inputWidth = 1280,
                inputHeight = 720,
            )
        )

        assertEquals(VideoEnhanceRuntimeStatus.BYPASSED, tracker.state.status)
        assertEquals(VideoEnhanceBypassReason.HDR_UNSUPPORTED, tracker.state.reason)
        assertEquals(1280, tracker.state.inputWidth)
        assertEquals(720, tracker.state.outputHeight)
    }

    @Test
    fun `FILM mode keeps HDR bypass and render failure fallback contract`() {
        val tracker = VideoEnhanceRuntimeTracker()
        tracker.onModeSelected(VideoEnhanceMode.FILM)
        assertEquals(VideoEnhanceRuntimeStatus.INITIALIZING, tracker.state.status)

        tracker.onEffectState(
            VideoEnhanceRuntimeState.bypassed(
                reason = VideoEnhanceBypassReason.HDR_UNSUPPORTED,
                inputWidth = 1280,
                inputHeight = 720,
            )
        )
        assertEquals(VideoEnhanceRuntimeStatus.BYPASSED, tracker.state.status)
        assertEquals(VideoEnhanceBypassReason.HDR_UNSUPPORTED, tracker.state.reason)

        tracker.onEffectState(
            VideoEnhanceRuntimeState.failedFallback(
                reason = VideoEnhanceBypassReason.GL_RENDER_FAILED,
                inputWidth = 1280,
                inputHeight = 720,
                outputWidth = 1280,
                outputHeight = 720,
            )
        )
        assertEquals(VideoEnhanceRuntimeStatus.FAILED_FALLBACK, tracker.state.status)
        assertEquals(VideoEnhanceBypassReason.GL_RENDER_FAILED, tracker.state.reason)
    }

    @Test
    fun `high resolution skip reports bypassed without activating`() {
        val tracker = VideoEnhanceRuntimeTracker()
        tracker.onModeSelected(VideoEnhanceMode.STANDARD)

        tracker.onBypassed(
            reason = VideoEnhanceBypassReason.HIGH_RESOLUTION,
            inputWidth = 1920,
            inputHeight = 1080,
        )

        assertEquals(VideoEnhanceRuntimeStatus.BYPASSED, tracker.state.status)
        assertEquals(VideoEnhanceBypassReason.HIGH_RESOLUTION, tracker.state.reason)
        assertEquals(1920, tracker.state.inputWidth)
        assertEquals(1080, tracker.state.outputHeight)
    }

    @Test
    fun `new frame init resets fallback to initializing`() {
        val tracker = VideoEnhanceRuntimeTracker()
        tracker.onModeSelected(VideoEnhanceMode.STRONG)
        tracker.onEffectState(VideoEnhanceRuntimeState.active(640, 360, 1280, 720, 2))

        tracker.onEffectState(
            VideoEnhanceRuntimeState.failedFallback(
                reason = VideoEnhanceBypassReason.GL_RENDER_FAILED,
                inputWidth = 640,
                inputHeight = 360,
                outputWidth = 1280,
                outputHeight = 720,
            )
        )
        assertEquals(VideoEnhanceRuntimeStatus.FAILED_FALLBACK, tracker.state.status)
        assertEquals(VideoEnhanceBypassReason.GL_RENDER_FAILED, tracker.state.reason)

        tracker.onInitialize()
        assertEquals(VideoEnhanceRuntimeStatus.INITIALIZING, tracker.state.status)
    }

    @Test
    fun `1080p HDR OFF to ON attributes bypass to HDR before resolution`() {
        val tracker = VideoEnhanceRuntimeTracker()
        tracker.onModeSelected(VideoEnhanceMode.OFF)
        tracker.onModeSelected(VideoEnhanceMode.STANDARD)

        val resolved = tracker.state.resolveInitializingBypass(
            inputWidth = 1920,
            inputHeight = 1080,
            inputIsHdr = true,
        )

        assertEquals(VideoEnhanceRuntimeStatus.BYPASSED, resolved.status)
        assertEquals(VideoEnhanceBypassReason.HDR_UNSUPPORTED, resolved.reason)
        assertEquals(1920, resolved.inputWidth)
        assertEquals(1080, resolved.inputHeight)
    }

    @Test
    fun `SDR 1080p initializing still attributes bypass to high resolution`() {
        val pending = VideoEnhanceRuntimeState.INITIALIZING.resolveInitializingBypass(
            inputWidth = 1920,
            inputHeight = 1080,
            inputIsHdr = false,
        )

        assertEquals(VideoEnhanceRuntimeStatus.BYPASSED, pending.status)
        assertEquals(VideoEnhanceBypassReason.HIGH_RESOLUTION, pending.reason)
    }

    @Test
    fun `SDR 1080p film stays pending while HDR still wins`() {
        val pending = VideoEnhanceRuntimeState.INITIALIZING.resolveInitializingBypass(
            inputWidth = 1920,
            inputHeight = 1080,
            inputIsHdr = false,
            mode = VideoEnhanceMode.FILM,
        )
        assertEquals(VideoEnhanceRuntimeStatus.INITIALIZING, pending.status)

        val hdr = VideoEnhanceRuntimeState.INITIALIZING.resolveInitializingBypass(
            inputWidth = 1920,
            inputHeight = 1080,
            inputIsHdr = true,
            mode = VideoEnhanceMode.FILM,
        )
        assertEquals(VideoEnhanceRuntimeStatus.BYPASSED, hdr.status)
        assertEquals(VideoEnhanceBypassReason.HDR_UNSUPPORTED, hdr.reason)
    }

    @Test
    fun `4K film initializing attributes bypass to high resolution`() {
        val pending = VideoEnhanceRuntimeState.INITIALIZING.resolveInitializingBypass(
            inputWidth = 3840,
            inputHeight = 2160,
            inputIsHdr = false,
            mode = VideoEnhanceMode.FILM,
        )
        assertEquals(VideoEnhanceRuntimeStatus.BYPASSED, pending.status)
        assertEquals(VideoEnhanceBypassReason.HIGH_RESOLUTION, pending.reason)
    }

    @Test
    fun `SDR 720p initializing remains pending for the real effect pipeline`() {
        val pending = VideoEnhanceRuntimeState.INITIALIZING.resolveInitializingBypass(
            inputWidth = 720,
            inputHeight = 1280,
            inputIsHdr = false,
        )

        assertEquals(VideoEnhanceRuntimeStatus.INITIALIZING, pending.status)
        assertEquals(null, pending.reason)
    }
}
