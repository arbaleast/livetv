package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VodUpNextCountdownPolicyTest {

    @Test
    fun `reveal windows follow four duration tiers accurately`() {
        assertEquals(0L, VodUpNextCountdownPolicy.revealWindowMs(2 * 60_000L + 59_000L))
        assertEquals(20_000L, VodUpNextCountdownPolicy.revealWindowMs(3 * 60_000L))
        assertEquals(20_000L, VodUpNextCountdownPolicy.revealWindowMs(14 * 60_000L))
        assertEquals(60_000L, VodUpNextCountdownPolicy.revealWindowMs(15 * 60_000L))
        assertEquals(60_000L, VodUpNextCountdownPolicy.revealWindowMs(34 * 60_000L))
        assertEquals(90_000L, VodUpNextCountdownPolicy.revealWindowMs(35 * 60_000L))
        assertEquals(90_000L, VodUpNextCountdownPolicy.revealWindowMs(50 * 60_000L))
    }

    @Test
    fun `static entry shows between 90s and 10s then countdown maps 10s 5s 0s`() {
        val duration = 40 * 60_000L // >= 35m -> 90s reveal

        val beforeWindow = VodUpNextCountdownPolicy.evaluate(
            hasNextEpisode = true, durationMs = duration, positionMs = duration - 91_000L,
            isNormalPlaying = true, isScrubbing = false, isEnded = false,
            autoAdvanceCancelled = false, entryDismissed = false,
        )
        assertEquals(VodUpNextPhase.HIDDEN, beforeWindow.phase)

        val staticState = VodUpNextCountdownPolicy.evaluate(
            hasNextEpisode = true, durationMs = duration, positionMs = duration - 45_000L,
            isNormalPlaying = true, isScrubbing = false, isEnded = false,
            autoAdvanceCancelled = false, entryDismissed = false,
        )
        assertEquals(VodUpNextPhase.STATIC_ENTRY, staticState.phase)
        assertEquals(0f, staticState.progress, 0.001f)
        assertEquals("下一集", VodUpNextCountdownPolicy.formatHeaderLabel(staticState))

        val at10s = VodUpNextCountdownPolicy.evaluate(
            hasNextEpisode = true, durationMs = duration, positionMs = duration - 10_000L,
            isNormalPlaying = true, isScrubbing = false, isEnded = false,
            autoAdvanceCancelled = false, entryDismissed = false,
        )
        assertEquals(VodUpNextPhase.COUNTDOWN, at10s.phase)
        assertEquals(10, at10s.remainingSeconds)
        assertEquals(0f, at10s.progress, 0.001f)
        assertEquals("下一集 · 10s", VodUpNextCountdownPolicy.formatHeaderLabel(at10s))

        val at5s = VodUpNextCountdownPolicy.evaluate(
            hasNextEpisode = true, durationMs = duration, positionMs = duration - 5_000L,
            isNormalPlaying = true, isScrubbing = false, isEnded = false,
            autoAdvanceCancelled = false, entryDismissed = false,
        )
        assertEquals(VodUpNextPhase.COUNTDOWN, at5s.phase)
        assertEquals(5, at5s.remainingSeconds)
        assertEquals(0.5f, at5s.progress, 0.001f)

        val ended = VodUpNextCountdownPolicy.evaluate(
            hasNextEpisode = true, durationMs = duration, positionMs = duration,
            isNormalPlaying = false, isScrubbing = false, isEnded = true,
            autoAdvanceCancelled = false, entryDismissed = false,
        )
        assertEquals(VodUpNextPhase.HIDDEN, ended.phase)
        assertEquals(1f, ended.progress, 0.001f)
        assertTrue(ended.shouldAutoAdvance)
    }

    @Test
    fun `pause buffering or scrubbing freezes countdown and resumes from real remainingMs`() {
        val duration = 20 * 60_000L
        val at7s = VodUpNextCountdownPolicy.evaluate(
            true, duration, duration - 7_000L, true, false, false, false, false,
        )
        assertEquals(7, at7s.remainingSeconds)

        val paused = VodUpNextCountdownPolicy.evaluate(
            true, duration, duration - 4_000L, false, false, false, false, false, previousState = at7s,
        )
        assertEquals(VodUpNextPhase.COUNTDOWN, paused.phase)
        assertEquals(7, paused.remainingSeconds)
        assertEquals(at7s.progress, paused.progress, 0.001f)

        val scrubbing = VodUpNextCountdownPolicy.evaluate(
            true, duration, duration - 3_000L, true, true, false, false, false, previousState = at7s,
        )
        assertEquals(7, scrubbing.remainingSeconds)

        val resumed = VodUpNextCountdownPolicy.evaluate(
            true, duration, duration - 3_000L, true, false, false, false, false, previousState = paused,
        )
        assertEquals(3, resumed.remainingSeconds)
        assertEquals(0.7f, resumed.progress, 0.001f)
    }

    @Test
    fun `cancel in countdown degrades to static entry and protects easter egg on ended`() {
        val duration = 20 * 60_000L
        val afterCancelInCountdown = VodUpNextCountdownPolicy.evaluate(
            true, duration, duration - 6_000L, true, false, false,
            autoAdvanceCancelled = true, entryDismissed = false,
        )
        assertEquals(VodUpNextPhase.STATIC_ENTRY, afterCancelInCountdown.phase)
        assertEquals(0f, afterCancelInCountdown.progress, 0.001f)

        val endedAfterCancel = VodUpNextCountdownPolicy.evaluate(
            true, duration, duration, false, false, true,
            autoAdvanceCancelled = true, entryDismissed = false,
        )
        assertFalse(endedAfterCancel.shouldAutoAdvance)

        val afterCancelInStatic = VodUpNextCountdownPolicy.evaluate(
            true, duration, duration - 30_000L, true, false, false,
            autoAdvanceCancelled = true, entryDismissed = true,
        )
        assertEquals(VodUpNextPhase.HIDDEN, afterCancelInStatic.phase)
    }

    @Test
    fun `short video under 3m never auto reveals or auto advances`() {
        val duration = 120_000L
        val nearEnd = VodUpNextCountdownPolicy.evaluate(
            true, duration, duration - 5_000L, true, false, false, false, false,
        )
        assertEquals(VodUpNextPhase.HIDDEN, nearEnd.phase)

        val ended = VodUpNextCountdownPolicy.evaluate(
            true, duration, duration, false, false, true, false, false,
        )
        assertFalse(ended.shouldAutoAdvance)
    }

    @Test
    fun `shouldDisplayCard respects chrome obstruction and formats episode title`() {
        val visibleState = VodUpNextState(VodUpNextPhase.STATIC_ENTRY)
        assertTrue(VodUpNextCountdownPolicy.shouldDisplayCard(visibleState, obstructed = false))
        assertFalse(VodUpNextCountdownPolicy.shouldDisplayCard(visibleState, obstructed = true))
        assertEquals("S1E2 危机降临", VodUpNextCountdownPolicy.formatNextEpisodeTitle(1, 2, "危机降临"))
        assertEquals("S1E2", VodUpNextCountdownPolicy.formatNextEpisodeTitle(1, 2, ""))
    }

    @Test
    fun `computeBottomMarginPx lifts above bottom controls when visible and restores base when hidden`() {
        assertEquals(
            72,
            VodUpNextCountdownPolicy.computeBottomMarginPx(
                baseBottomMarginPx = 72,
                bottomControlsVisible = false,
                bottomControlsHeightPx = 300,
                gapPx = 36,
            ),
        )
        assertEquals(
            336,
            VodUpNextCountdownPolicy.computeBottomMarginPx(
                baseBottomMarginPx = 72,
                bottomControlsVisible = true,
                bottomControlsHeightPx = 300,
                gapPx = 36,
            ),
        )
        assertEquals(
            72,
            VodUpNextCountdownPolicy.computeBottomMarginPx(
                baseBottomMarginPx = 72,
                bottomControlsVisible = true,
                bottomControlsHeightPx = 0,
                gapPx = 36,
            ),
        )
    }

    @Test
    fun `selectSurfaceMode enables hardware blur only on API 31+ with cross-window blur enabled`() {
        assertEquals(
            VodUpNextSurfaceMode.HARDWARE_BLUR,
            VodUpNextCountdownPolicy.selectSurfaceMode(sdkInt = 31, crossWindowBlurEnabled = true),
        )
        assertEquals(
            VodUpNextSurfaceMode.HARDWARE_BLUR,
            VodUpNextCountdownPolicy.selectSurfaceMode(sdkInt = 35, crossWindowBlurEnabled = true),
        )
        assertEquals(
            VodUpNextSurfaceMode.TRANSLUCENT_FALLBACK,
            VodUpNextCountdownPolicy.selectSurfaceMode(sdkInt = 35, crossWindowBlurEnabled = false),
        )
        assertEquals(
            VodUpNextSurfaceMode.TRANSLUCENT_FALLBACK,
            VodUpNextCountdownPolicy.selectSurfaceMode(sdkInt = 30, crossWindowBlurEnabled = true),
        )
    }
}
