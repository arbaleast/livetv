package com.livetv.android.ui.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VodPlaybackStatsTrackerTest {

    @Test
    fun `played duration accumulates only playing intervals`() {
        val tracker = VodPlaybackStatsTracker()

        assertEquals(0L, tracker.onPlayingChanged(true, nowMs = 1_000L))
        assertEquals(3_000L, tracker.onPlayingChanged(false, nowMs = 4_000L))
        assertEquals(3_000L, tracker.flushPlayed(nowMs = 5_000L))

        tracker.onPlayingChanged(true, nowMs = 10_000L)
        assertEquals(4_000L, tracker.flushPlayed(nowMs = 11_000L))
    }

    @Test
    fun `new source flushes old interval and reset total only when requested`() {
        val tracker = VodPlaybackStatsTracker()
        tracker.onPlayingChanged(true, nowMs = 1_000L)

        assertEquals(2_000L, tracker.resetForNewPlayback(resetTotal = true, nowMs = 3_000L))
        assertEquals(0L, tracker.playedTotalMs)

        tracker.onPlayingChanged(true, nowMs = 4_000L)
        assertEquals(500L, tracker.resetForNewPlayback(resetTotal = false, nowMs = 4_500L))
        assertEquals(500L, tracker.playedTotalMs)
    }

    @Test
    fun `host stop flushes but keeps session total`() {
        val tracker = VodPlaybackStatsTracker()
        tracker.onPlayingChanged(true, nowMs = 1_000L)

        tracker.onHostStopped(nowMs = 4_000L)

        assertEquals(3_000L, tracker.playedTotalMs)
        assertEquals(3_000L, tracker.flushPlayed(nowMs = 9_000L))
    }

    @Test
    fun `rebuffer requires first frame playing state and is counted once per interval`() {
        val tracker = VodPlaybackStatsTracker()

        assertFalse(tracker.onBufferingStarted())
        tracker.onFirstFrame()
        assertFalse(tracker.onBufferingStarted())

        tracker.onPlayingChanged(true, nowMs = 1_000L)
        assertTrue(tracker.onBufferingStarted())
        assertFalse(tracker.onBufferingStarted())

        tracker.onPlaybackReady()
        assertTrue(tracker.onBufferingStarted())
    }

    @Test
    fun `rebuffer ignores seek offline and paused states`() {
        val tracker = VodPlaybackStatsTracker()
        tracker.onFirstFrame()
        tracker.onPlayingChanged(true, nowMs = 1_000L)

        tracker.onSeekStarted()
        assertFalse(tracker.onBufferingStarted())
        tracker.onPlaybackReady()
        tracker.onSeekCompleted()
        assertTrue(tracker.onBufferingStarted())

        tracker.onPlaybackReady()
        tracker.setOffline(true)
        assertFalse(tracker.onBufferingStarted())
        tracker.setOffline(false)
        assertTrue(tracker.onBufferingStarted())

        tracker.onPlaybackReady()
        tracker.onPlayingChanged(false, bufferingHint = false, nowMs = 2_000L)
        assertFalse(tracker.onBufferingStarted())
    }

    @Test
    fun `playback ready clears a stuck seek flag`() {
        val tracker = VodPlaybackStatsTracker()
        tracker.onFirstFrame()
        tracker.onPlayingChanged(true, nowMs = 1_000L)
        tracker.onSeekStarted()

        tracker.onPlaybackReady()

        assertTrue(tracker.onBufferingStarted())
    }

    @Test
    fun `playback error flushes total and clears seek and buffering flags`() {
        val tracker = VodPlaybackStatsTracker()
        tracker.onFirstFrame()
        tracker.onPlayingChanged(true, nowMs = 1_000L)
        tracker.onSeekStarted()

        assertEquals(2_500L, tracker.onPlaybackError(nowMs = 3_500L))
        assertEquals(2_500L, tracker.playedTotalMs)

        tracker.onPlayingChanged(true, nowMs = 4_000L)
        assertTrue(tracker.onBufferingStarted())
    }

    @Test
    fun `load duration is never written as ttfb`() {
        val source = File("src/main/java/com/livetv/android/ui/vod/VodPlayerActivity.kt")
            .readText(Charsets.UTF_8)

        assertFalse(source.contains("observeTimeToFirstByte(loadEventInfo.loadDurationMs)"))
        assertTrue(source.contains("ttfbMs = null"))
    }
}
