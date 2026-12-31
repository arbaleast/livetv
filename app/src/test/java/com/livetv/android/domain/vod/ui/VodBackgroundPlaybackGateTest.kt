package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VodBackgroundPlaybackGateTest {

    @Test
    fun `stop captures resume plan and gate blocks foreground checks`() {
        val gate = VodBackgroundPlaybackGate()
        assertTrue(gate.isForeground())
        assertTrue(gate.onHostStopped(positionMs = 12_345L, playWhenReady = true, hasVodSession = true))
        assertFalse(gate.isForeground())
        val result = gate.onHostStarted()!!
        assertEquals(VodBackgroundPlaybackGate.ResumePlan(12_345L, true), result.resumePlan)
        assertNull(result.deferredPrepare)
        assertTrue(gate.isForeground())
    }

    @Test
    fun `duplicate stop is idempotent and start without background returns null`() {
        val gate = VodBackgroundPlaybackGate()
        assertNull(gate.onHostStarted())
        assertTrue(gate.onHostStopped(positionMs = 0L, playWhenReady = false, hasVodSession = false))
        assertFalse(gate.onHostStopped(positionMs = 999L, playWhenReady = true, hasVodSession = true))
        val result = gate.onHostStarted()!!
        assertNull(result.resumePlan)
        assertNull(result.deferredPrepare)
    }

    @Test
    fun `deferred prepare survives stop and is consumed once on foreground`() {
        val gate = VodBackgroundPlaybackGate()
        gate.onHostStopped(positionMs = 5_000L, playWhenReady = true, hasVodSession = true)
        gate.deferPrepare(url = "https://example.invalid/line.m3u8", startPositionMs = 5_000L, isRetry = false)
        val first = gate.onHostStarted()!!
        assertEquals(
            VodBackgroundPlaybackGate.DeferredPrepare("https://example.invalid/line.m3u8", 5_000L, false),
            first.deferredPrepare,
        )
        assertNull(gate.onHostStarted())
    }

    @Test
    fun `reset clears both background state and deferred prepare`() {
        val gate = VodBackgroundPlaybackGate()
        gate.onHostStopped(positionMs = 1L, playWhenReady = true, hasVodSession = true)
        gate.deferPrepare("https://example.invalid/a.m3u8", 1L, true)
        gate.reset()
        assertTrue(gate.isForeground())
        assertNull(gate.onHostStarted())
    }
}
