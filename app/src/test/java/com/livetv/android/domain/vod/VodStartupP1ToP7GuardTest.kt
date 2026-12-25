package com.livetv.android.domain.vod

import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.ui.VodPlaybackEvent
import com.livetv.android.domain.vod.ui.VodPlaybackUiReducer
import com.livetv.android.domain.vod.ui.VodPlaybackViewState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1–P7 首帧看门狗、真实故障透传、严格终态、手动重试、世代隔离与诊断记账的纯 JVM 守卫单测。
 */
class VodStartupP1ToP7GuardTest {

    // ---- P1：首帧看门狗边界 ----

    @Test
    fun p1_watchdog_not_armed_during_bc_and_armed_only_at_prepareVod() {
        var currentEpisode = 0
        var currentGeneration = 1L
        var timedOut = 0L
        val watchdog = VodFirstFrameWatchdog(
            currentEpisodeIndex = { currentEpisode },
            isCurrentSession = { it == currentGeneration },
            onTimeout = { timedOut = it },
        )
        assertFalse(watchdog.isArmed)
        // B/C 耗时 12s 内不布防，15s 到点不会误杀。
        assertFalse(watchdog.fire())
        assertTrue(watchdog.start(0, 1L))
        assertTrue(watchdog.isArmed)
        // STATE_READY 不取消看门狗。
        watchdog.onReady()
        assertTrue(watchdog.isArmed)
        assertTrue(watchdog.fire())
        assertEquals(1L, timedOut)
    }

    @Test
    fun p1_watchdog_first_frame_and_terminal_cancel_and_stale_generation_discarded() {
        var currentGeneration = 1L
        val timeouts = mutableListOf<Long>()
        val watchdog = VodFirstFrameWatchdog(
            currentEpisodeIndex = { 0 },
            isCurrentSession = { it == currentGeneration },
            onTimeout = { timeouts += it },
        )
        assertTrue(watchdog.start(0, 1L))
        currentGeneration = 2L
        assertFalse(watchdog.fire())
        assertTrue(timeouts.isEmpty())

        watchdog.start(0, 2L)
        watchdog.onFirstFrame()
        assertFalse(watchdog.fire())
        assertTrue(timeouts.isEmpty())

        watchdog.start(0, 2L)
        watchdog.onTerminalFailure()
        assertFalse(watchdog.fire())
        assertTrue(timeouts.isEmpty())

        watchdog.start(0, 2L)
        watchdog.onSessionChanged()
        assertFalse(watchdog.fire())
        assertTrue(timeouts.isEmpty())
    }

    // ---- P2 / P3 / P4：真实主因透传、严格终态、手动重试 ----

    private class RecordingSurface(
        var nextGeneration: Long = 42L,
    ) : VodPlaybackSurface {
        var cancelCount = 0
        var confirmReason: String? = null
        var confirmFailure: VodFatalFailure? = null
        var fatalReason: String? = null
        var fatalFailure: VodFatalFailure? = null
        var applied: VodAutoSourceCandidate? = null

        override fun currentPositionMs(): Long = 0L
        override fun currentDurationMs(): Long? = null
        override fun cancelPendingPreparations() { cancelCount++ }
        override fun refetchCurrentSource(): Long = nextGeneration
        override fun applyContinuity(
            action: VodTimelineContinuityAction,
            target: VodAutoSourceCandidate,
            startPositionMs: Long,
        ) { applied = target }
        override fun requireUserConfirm(reason: String) { confirmReason = reason }
        override fun requireUserConfirm(reason: String, failure: VodFatalFailure) {
            confirmReason = reason
            confirmFailure = failure
        }
        override fun reportFatal(reason: String) { fatalReason = reason }
        override fun reportFatal(reason: String, failure: VodFatalFailure) {
            fatalReason = reason
            fatalFailure = failure
        }
    }

    private fun candidate(site: String, provider: String) = VodAutoSourceCandidate(
        siteKey = site,
        providerId = provider,
        sourceId = "$site-$provider",
        mediaUrl = "https://media.example.test/$site/$provider.m3u8",
        matchStatus = VodMatchStatus.EXACT_MATCH,
        qualityKey = VodQualityKey(site, provider),
    )

    private fun errorContext(
        error: VodSiteError = VodSiteError.Timeout(VodRequestStage.MEDIA),
        generation: Long = 1L,
    ) = VodPlaybackErrorContext(
        error = error,
        trigger = VodPlaybackSwitchTrigger.FIRST_FRAME_FAILED,
        positionMs = 0L,
        newDurationMs = null,
        timelineEvidenceVerified = true,
        nowMs = 0L,
        generation = generation,
    )

    @Test
    fun p2_p3_firstFrameFailed_without_alternative_passes_real_cause_and_cancels_preparations() {
        val store = InMemoryVodSourceQualityStore(clockMs = { 0L })
        val surface = RecordingSurface()
        val controller = VodPlaybackFailoverController(
            VodAutoSourceSelector(store), store, surface, clockMs = { 0L },
        )
        val only = candidate("ikanbot", "line-a")
        controller.beginPlayback(only, listOf(only))
        val decision = controller.onFirstFrameFailed(generation = controller.currentGeneration())
        assertTrue(decision is VodFailoverDecision.AwaitingUserConfirm)
        assertEquals(1, surface.cancelCount)
        assertEquals("media_timeout", surface.confirmFailure?.causeClass)
        assertEquals(StreamResolveError.NETWORK_ERROR, surface.confirmFailure?.error)
        assertTrue(surface.confirmFailure?.noAlternative == true)
        assertEquals("terminal_failure", surface.confirmFailure?.terminalReason)
        assertFalse(surface.confirmReason.orEmpty().contains("EXACT_MATCH"))
    }

    @Test
    fun p2_p3_stale_generation_error_is_ignored_without_cancelling_current_playback() {
        val store = InMemoryVodSourceQualityStore(clockMs = { 0L })
        val surface = RecordingSurface()
        val controller = VodPlaybackFailoverController(
            VodAutoSourceSelector(store), store, surface, clockMs = { 0L },
        )
        val only = candidate("ikanbot", "line-a")
        controller.beginPlayback(only, listOf(only))
        val stale = controller.onPlaybackError(errorContext(generation = controller.currentGeneration() - 1L))
        assertTrue(stale is VodFailoverDecision.StaleGenerationIgnored)
        assertEquals(0, surface.cancelCount)
        assertNull(surface.confirmFailure)
    }

    @Test
    fun p4_manual_retry_clears_negative_cache_and_skips_then_switches_to_backup() {
        val store = InMemoryVodSourceQualityStore(clockMs = { 0L })
        val surface = RecordingSurface(nextGeneration = 99L)
        val controller = VodPlaybackFailoverController(
            VodAutoSourceSelector(store), store, surface, clockMs = { 0L },
        )
        val primary = candidate("ikanbot", "line-a")
        val backup = candidate("ncat22", "line-b")
        controller.beginPlayback(primary, listOf(primary))
        assertTrue(controller.onFirstFrameFailed(generation = controller.currentGeneration())
            is VodFailoverDecision.AwaitingUserConfirm)
        controller.clearCurrentLineNegativeCache()
        controller.resetSessionAttempts()
        controller.beginPlayback(primary, listOf(primary, backup))
        val decision = controller.onFirstFrameFailed(generation = controller.currentGeneration())
        assertTrue(decision is VodFailoverDecision.Switched)
        assertEquals("line-b", (decision as VodFailoverDecision.Switched).targetProviderId)
        assertEquals("line-b", surface.applied?.providerId)
    }

    @Test
    fun p3_fatal_state_is_strict_until_loadStarted_or_ended() {
        var state = VodPlaybackUiReducer.initial(1L)
        state = VodPlaybackUiReducer.reduce(state, VodPlaybackEvent.Fatal(1L, StreamResolveError.NETWORK_ERROR))
        assertEquals(VodPlaybackViewState.FATAL, state.view)
        state = VodPlaybackUiReducer.reduce(state, VodPlaybackEvent.Ready(1L))
        state = VodPlaybackUiReducer.reduce(state, VodPlaybackEvent.FirstFrame(1L))
        state = VodPlaybackUiReducer.reduce(state, VodPlaybackEvent.Retrying(1L))
        assertEquals(VodPlaybackViewState.FATAL, state.view)
        state = VodPlaybackUiReducer.reduce(state, VodPlaybackEvent.LoadStarted(2L))
        assertEquals(VodPlaybackViewState.LOADING, state.view)
        assertEquals(2L, state.sessionGeneration)
    }

    // ---- P5 / P6 / P7：诊断事件归属、first_frame 幂等与终态汇总 ----

    @Test
    fun p6_stale_c_timeout_writes_back_to_original_session_not_active() {
        VodTraceRecorder.clear()
        val oldSession = VodTraceRecorder.beginSession(generation = 33)
        val newSession = VodTraceRecorder.beginSession(generation = 34)
        assertEquals(newSession, VodTraceRecorder.activeSessionId())
        VodTraceRecorder.record(
            stage = VodTraceStage.C,
            sessionId = oldSession,
            generation = 33,
            errorClass = "timeout",
            droppedReason = "cancelled",
            durationMs = 30_014L,
        )
        VodTraceRecorder.record(
            stage = VodTraceStage.D,
            sessionId = oldSession,
            generation = 33,
            errorClass = "timeout",
            droppedReason = "playback_fatal",
        )
        val snapshot = VodTraceRecorder.snapshot()
        val old = snapshot.first { it.sessionId == oldSession }
        val fresh = snapshot.first { it.sessionId == newSession }
        assertEquals(33, old.events[0].generation)
        assertEquals(30_014L, old.events[0].durationMs)
        assertTrue(old.events.any { it.stage == VodTraceStage.D })
        assertTrue(fresh.events.isEmpty())
    }

    @Test
    fun p6_evicted_original_session_is_silently_dropped() {
        VodTraceRecorder.clear()
        val oldSession = VodTraceRecorder.beginSession(generation = 1)
        repeat(VodTraceRecorder.MAX_SESSIONS) { VodTraceRecorder.beginSession(generation = it + 2) }
        VodTraceRecorder.record(
            stage = VodTraceStage.C,
            sessionId = oldSession,
            generation = 1,
            durationMs = 30_000L,
        )
        assertTrue(VodTraceRecorder.snapshot().none { it.sessionId == oldSession })
    }

    @Test
    fun p7_first_frame_recorded_once_per_session() {
        VodTraceRecorder.clear()
        val session = VodTraceRecorder.beginSession(generation = 1)
        repeat(28) {
            VodTraceRecorder.record(
                stage = VodTraceStage.D,
                sessionId = session,
                generation = 1,
                errorClass = "ok",
                droppedReason = "first_frame",
                durationMs = 100L + it,
            )
        }
        val events = VodTraceRecorder.snapshot().single { it.sessionId == session }.events
        assertEquals(1, events.count { it.droppedReason == "first_frame" })
        assertEquals("ok", VodTraceRecorder.snapshot().single { it.sessionId == session }.outcomeSummary)
    }

    @Test
    fun p7_outcome_summary_uses_real_terminal_error_instead_of_running_or_ok() {
        VodTraceRecorder.clear()
        val session = VodTraceRecorder.beginSession(generation = 1)
        VodTraceRecorder.record(
            stage = VodTraceStage.E,
            sessionId = session,
            generation = 1,
            errorClass = "timeout",
            droppedReason = "terminal_failure",
        )
        val snapshot = VodTraceRecorder.snapshot().single { it.sessionId == session }
        assertEquals("timeout", snapshot.outcomeSummary)
        assertFalse(VodTraceRecorder.formatSanitizedReport().contains("EXACT_MATCH"))
    }

    @Test
    fun p7_quality_skip_then_first_frame_summaries_as_ok() {
        VodTraceRecorder.clear()
        val session = VodTraceRecorder.beginSession(generation = 29)
        VodTraceRecorder.record(
            stage = VodTraceStage.E, sessionId = session, generation = 29,
            errorClass = "timeout", droppedReason = "quality_skip",
        )
        VodTraceRecorder.record(
            stage = VodTraceStage.D, sessionId = session, generation = 29,
            errorClass = "ok", droppedReason = "first_frame",
        )
        assertEquals("ok", VodTraceRecorder.snapshot().single { it.sessionId == session }.outcomeSummary)
    }
}
