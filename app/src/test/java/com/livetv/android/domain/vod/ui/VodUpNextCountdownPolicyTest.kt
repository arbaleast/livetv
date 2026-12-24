package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VodUpNextCountdownPolicyTest {

    @Test
    fun `short video under 60s or no next episode never triggers`() {
        val shortState = VodUpNextCountdownPolicy.evaluate(
            hasNextEpisode = true,
            durationMs = 59_000L,
            positionMs = 50_000L,
            isPlaying = true,
            isEnded = false,
            dismissedForEpisode = false,
        )
        assertFalse(shortState.visible)
        assertFalse(shortState.shouldAutoAdvance)

        val noNextState = VodUpNextCountdownPolicy.evaluate(
            hasNextEpisode = false,
            durationMs = 120_000L,
            positionMs = 110_000L,
            isPlaying = true,
            isEnded = false,
            dismissedForEpisode = false,
        )
        assertFalse(noNextState.visible)
        assertFalse(noNextState.shouldAutoAdvance)
    }

    @Test
    fun `progress maps 15s 10s 5s 0s to 0 33 67 100 percent and hides beyond 15s`() {
        val duration = 100_000L
        val hidden = VodUpNextCountdownPolicy.evaluate(true, duration, 84_000L, true, false, false)
        assertFalse(hidden.visible)

        val at15s = VodUpNextCountdownPolicy.evaluate(true, duration, 85_000L, true, false, false)
        assertTrue(at15s.visible)
        assertEquals(0f, at15s.progress, 0.001f)

        val at10s = VodUpNextCountdownPolicy.evaluate(true, duration, 90_000L, true, false, false)
        assertTrue(at10s.visible)
        assertEquals(1f / 3f, at10s.progress, 0.001f)

        val at5s = VodUpNextCountdownPolicy.evaluate(true, duration, 95_000L, true, false, false)
        assertTrue(at5s.visible)
        assertEquals(2f / 3f, at5s.progress, 0.001f)

        val ended = VodUpNextCountdownPolicy.evaluate(true, duration, 100_000L, true, true, false)
        assertFalse(ended.visible)
        assertEquals(1f, ended.progress, 0.001f)
        assertTrue(ended.shouldAutoAdvance)
    }

    @Test
    fun `seeking back beyond 15s hides card and pausing freezes progress`() {
        val duration = 120_000L
        val paused = VodUpNextCountdownPolicy.evaluate(
            hasNextEpisode = true,
            durationMs = duration,
            positionMs = 115_000L,
            isPlaying = false,
            isEnded = false,
            dismissedForEpisode = false,
            previousProgress = 0.25f,
        )
        assertTrue(paused.visible)
        assertEquals(0.25f, paused.progress, 0.001f)

        val soughtBack = VodUpNextCountdownPolicy.evaluate(
            hasNextEpisode = true,
            durationMs = duration,
            positionMs = 90_000L,
            isPlaying = true,
            isEnded = false,
            dismissedForEpisode = false,
        )
        assertFalse(soughtBack.visible)
    }

    @Test
    fun `dismissed episode stays hidden and does not auto advance on ended`() {
        val duration = 120_000L
        val dismissed = VodUpNextCountdownPolicy.evaluate(true, duration, 110_000L, true, false, true)
        assertFalse(dismissed.visible)
        assertFalse(dismissed.shouldAutoAdvance)

        val endedDismissed = VodUpNextCountdownPolicy.evaluate(true, duration, 120_000L, true, true, true)
        assertFalse(endedDismissed.visible)
        assertFalse(endedDismissed.shouldAutoAdvance)
    }

    @Test
    fun `formatNextEpisodeTitle formats season episode and fallback cleanly`() {
        assertEquals("S1E2：危机降临", VodUpNextCountdownPolicy.formatNextEpisodeTitle(1, 2, "危机降临"))
        assertEquals("S1E2", VodUpNextCountdownPolicy.formatNextEpisodeTitle(1, 2, ""))
        assertEquals("第 2 集：大结局", VodUpNextCountdownPolicy.formatNextEpisodeTitle(0, 2, "大结局"))
    }

    @Test
    fun `shouldDisplayCard hides when outer chrome or drawer or lock obstructs and shows when clear`() {
        val visibleState = VodUpNextCountdownPolicy.evaluate(true, 120_000L, 110_000L, true, false, false)
        assertTrue(VodUpNextCountdownPolicy.shouldDisplayCard(visibleState, obstructed = false))
        assertFalse(VodUpNextCountdownPolicy.shouldDisplayCard(visibleState, obstructed = true))
    }

    @Test
    fun `computeLiftTranslationY lifts card above bottom controls and resets when hidden`() {
        assertEquals(-160f, VodUpNextCountdownPolicy.computeLiftTranslationY(true, 160), 0.001f)
        assertEquals(0f, VodUpNextCountdownPolicy.computeLiftTranslationY(false, 160), 0.001f)
        assertEquals(0f, VodUpNextCountdownPolicy.computeLiftTranslationY(true, 0), 0.001f)
    }
}
