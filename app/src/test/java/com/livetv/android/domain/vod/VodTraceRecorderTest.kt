package com.livetv.android.domain.vod

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class VodTraceRecorderTest {

    @Before
    fun setUp() {
        VodTraceRecorder.clear()
    }

    @After
    fun cleanup() {
        VodTraceRecorder.clear()
    }

    @Test
    fun `records A to E events and formats sanitized fields`() {
        val sessionId = VodTraceRecorder.beginSession(generation = 7, startedAtMs = 1_000)
        assertNotNull(sessionId)
        assertTrue(sessionId.matches(Regex("s\\d+")))
        assertEquals(sessionId, VodTraceRecorder.activeSessionId())

        VodTraceRecorder.record(
            stage = VodTraceStage.A,
            sessionId = sessionId,
            generation = 7,
            siteKey = "xingfan",
            hostClass = "xingfan",
            httpCode = 200,
            errorClass = "ok",
            droppedReason = "metadata_entry",
            durationMs = 12,
            timestampMs = 1_000,
        )
        VodTraceRecorder.record(
            stage = VodTraceStage.B,
            sessionId = sessionId,
            siteKey = "xingfan",
            droppedReason = "title_mismatch",
            timestampMs = 1_010,
        )
        VodTraceRecorder.record(
            stage = VodTraceStage.C,
            sessionId = sessionId,
            siteKey = "xingfan",
            httpCode = 404,
            errorClass = "http_404",
            durationMs = 30,
            timestampMs = 1_020,
        )
        VodTraceRecorder.record(
            stage = VodTraceStage.D,
            sessionId = sessionId,
            hostClass = "xingfan",
            ipFamily = "ipv4",
            dnsV4 = 2,
            dnsV6 = 0,
            ipTier = "FRESH",
            attempt = 2,
            httpCode = 200,
            errorClass = "ok",
            droppedReason = "first_frame",
            redirect = "same",
            durationMs = 80,
            timestampMs = 1_100,
        )
        VodTraceRecorder.record(
            stage = VodTraceStage.E,
            sessionId = sessionId,
            siteKey = "xingfan",
            droppedReason = "winner",
            durationMs = 1,
            timestampMs = 1_101,
        )

        val snapshot = VodTraceRecorder.snapshot().single()
        assertEquals(7, snapshot.generation)
        assertEquals(5, snapshot.events.size)
        assertEquals(listOf("A", "B", "C", "D", "E"), snapshot.events.map { it.stage.name })
        assertEquals("ok", snapshot.outcomeSummary)
        assertEquals("-", snapshot.winningSiteKey)
        assertEquals(101, snapshot.totalDurationMs)

        val report = VodTraceRecorder.formatSanitizedReport()
        assertTrue(report.contains("会话总时长=101ms"))
        assertTrue(report.contains("胜出=-"))
        assertTrue(report.contains("A elapsedMs=0"))
        assertTrue(report.contains("E elapsedMs=101"))
        assertTrue(report.contains("dnsV4=2 dnsV6=0"))
        assertTrue(report.contains("ipTier=FRESH"))
        assertTrue(report.contains("attempt=2"))
        assertTrue(report.contains("redirect=same"))
        assertTrue(report.contains("event=metadata_entry"))
        assertTrue(report.contains("event=winner"))
        assertFalse(report.contains("dropped=winner"))

        val bLine = report.lineSequence().first { it.trimStart().startsWith("B ") }
        assertTrue(bLine.contains("elapsedMs=10"))
        assertTrue(bLine.contains("dropped=title_mismatch"))

        val dLine = report.lineSequence().first { it.trimStart().startsWith("D ") }
        assertTrue(dLine.contains("elapsedMs=100"))
        assertTrue(dLine.contains("event=first_frame"))
        assertTrue(dLine.contains("durationMs=80"))
        assertFalse(report.contains("耗时="))
    }

    @Test
    fun `host stopped is idempotent per session and resets for the next session`() {
        val first = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 10)
        VodTraceRecorder.record(
            stage = VodTraceStage.E,
            sessionId = first,
            droppedReason = "host_stopped",
            timestampMs = 11,
        )
        VodTraceRecorder.record(
            stage = VodTraceStage.E,
            sessionId = first,
            droppedReason = "host_stopped",
            timestampMs = 12,
        )
        VodTraceRecorder.record(
            stage = VodTraceStage.E,
            sessionId = first,
            droppedReason = "session_released",
            timestampMs = 13,
        )
        assertEquals(
            listOf("host_stopped", "session_released"),
            VodTraceRecorder.snapshot().single { it.sessionId == first }
                .events.map { it.droppedReason },
        )

        val second = VodTraceRecorder.beginSession(generation = 2, startedAtMs = 20)
        repeat(2) {
            VodTraceRecorder.record(
                stage = VodTraceStage.E,
                sessionId = second,
                droppedReason = "host_stopped",
                timestampMs = 21L + it,
            )
        }
        assertEquals(
            listOf("host_stopped"),
            VodTraceRecorder.snapshot().single { it.sessionId == second }
                .events.map { it.droppedReason },
        )
    }

    @Test
    fun `rejects unsafe identifiers and never emits URLs domains or secrets`() {
        val sessionId = VodTraceRecorder.beginSession()
        val unsafe =
            "https://api.example.test/vod?token=secret#cookie=sessionid"
        val report = run {
            VodTraceRecorder.record(
                stage = VodTraceStage.C,
                sessionId = sessionId,
                siteKey = unsafe,
                hostClass = "xingfan.example.test",
                ipFamily = "10.0.0.8",
                ipTier = "Bearer secret-token",
                errorClass = "token=abc123",
                droppedReason = unsafe,
                redirect = unsafe,
                timestampMs = 5,
            )
            VodTraceRecorder.record(
                stage = VodTraceStage.D,
                sessionId = "bad/session?x=1",
                errorClass = "ok",
                timestampMs = 6,
            )
            VodTraceRecorder.formatSanitizedReport()
        }

        assertNull(VodTraceRecorder.snapshot().single().events.single().siteKey)
        assertFalse(report.contains("example"))
        assertFalse(report.contains("secret"))
        assertFalse(report.contains("token"))
        assertFalse(report.contains("https"))
        assertFalse(report.contains("10.0.0.8"))
        assertFalse(report.contains("cookie"))
        assertTrue(report.contains(sessionId))
    }

    @Test
    fun `explicit unknown session does not fall back to active session`() {
        val active = VodTraceRecorder.beginSession(generation = 1)
        VodTraceRecorder.record(
            stage = VodTraceStage.A,
            sessionId = "missing-session",
            errorClass = "ok",
        )
        assertTrue(VodTraceRecorder.snapshot().single().events.isEmpty())
        VodTraceRecorder.record(stage = VodTraceStage.B, sessionId = active, droppedReason = "empty")
        assertEquals(1, VodTraceRecorder.snapshot().single().events.size)
    }

    @Test
    fun `endSession clears only the matching active session`() {
        val first = VodTraceRecorder.beginSession(generation = 1)
        VodTraceRecorder.record(
            stage = VodTraceStage.A,
            sessionId = first,
            droppedReason = "metadata_entry",
        )

        VodTraceRecorder.endSession(first)
        assertNull(VodTraceRecorder.activeSessionId())

        VodTraceRecorder.record(stage = VodTraceStage.B, droppedReason = "title_mismatch")
        VodTraceRecorder.recordControl(
            stage = VodTraceStage.C,
            hostClass = "xingfan",
            ipFamily = null,
            dnsV4 = 0,
            dnsV6 = 0,
            ipTier = null,
            attempt = 0,
            httpCode = 0,
            errorClass = null,
            durationMs = 0,
            redirect = "none",
            sessionId = null,
        )
        assertEquals(1, VodTraceRecorder.snapshot().single().events.size)

        val second = VodTraceRecorder.beginSession(generation = 2)
        VodTraceRecorder.endSession(first)
        assertEquals(second, VodTraceRecorder.activeSessionId())
        VodTraceRecorder.record(
            stage = VodTraceStage.B,
            sessionId = second,
            droppedReason = "title_mismatch",
        )
        assertEquals(1, VodTraceRecorder.snapshot().single { it.sessionId == second }.events.size)
    }

    @Test
    fun `sealed session rejects late record and control events without affecting the next session`() {
        val first = VodTraceRecorder.beginSession(generation = 1)
        VodTraceRecorder.record(
            stage = VodTraceStage.A,
            sessionId = first,
            droppedReason = "metadata_entry",
        )
        VodTraceRecorder.record(
            stage = VodTraceStage.E,
            sessionId = first,
            droppedReason = "session_released",
        )
        VodTraceRecorder.endSession(first)

        VodTraceRecorder.record(
            stage = VodTraceStage.B,
            sessionId = first,
            droppedReason = "title_mismatch",
        )
        VodTraceRecorder.recordControl(
            stage = VodTraceStage.C,
            hostClass = "xingfan",
            ipFamily = null,
            dnsV4 = 0,
            dnsV6 = 0,
            ipTier = null,
            attempt = 0,
            httpCode = 0,
            errorClass = "network",
            durationMs = 1,
            redirect = "none",
            sessionId = first,
        )
        assertEquals(
            listOf("metadata_entry", "session_released"),
            VodTraceRecorder.snapshot().single { it.sessionId == first }.events.map { it.droppedReason },
        )

        val second = VodTraceRecorder.beginSession(generation = 2)
        VodTraceRecorder.record(
            stage = VodTraceStage.B,
            sessionId = second,
            droppedReason = "lookup_ok",
        )
        assertEquals(1, VodTraceRecorder.snapshot().single { it.sessionId == second }.events.size)
    }

    @Test
    fun `released session without first frame reports stopped instead of running`() {
        val sessionId = VodTraceRecorder.beginSession(generation = 3, startedAtMs = 100)
        VodTraceRecorder.record(
            stage = VodTraceStage.A,
            sessionId = sessionId,
            droppedReason = "metadata_entry",
            timestampMs = 110,
        )
        VodTraceRecorder.record(
            stage = VodTraceStage.E,
            sessionId = sessionId,
            droppedReason = "session_released",
            timestampMs = 120,
        )

        val snapshot = VodTraceRecorder.snapshot().single()
        assertEquals("stopped", snapshot.outcomeSummary)
        assertEquals("-", snapshot.winningSiteKey)
    }

    @Test
    fun `bounds sessions and total event memory`() {
        repeat(VodTraceRecorder.MAX_SESSIONS + 5) { index ->
            val sessionId = VodTraceRecorder.beginSession(generation = index)
            repeat(VodTraceRecorder.MAX_EVENTS_PER_SESSION + 3) { event ->
                VodTraceRecorder.record(
                    stage = VodTraceStage.B,
                    sessionId = sessionId,
                    siteKey = "site",
                    droppedReason = "empty",
                    timestampMs = event.toLong(),
                )
            }
        }

        val snapshots = VodTraceRecorder.snapshot()
        assertEquals(VodTraceRecorder.MAX_SESSIONS, snapshots.size)
        assertTrue(snapshots.sumOf { it.events.size } <= VodTraceRecorder.MAX_TOTAL_EVENTS)
        assertTrue(snapshots.all { it.events.size <= VodTraceRecorder.MAX_EVENTS_PER_SESSION })
        assertTrue(snapshots.none { it.sessionId == "s1" })

        VodTraceRecorder.clear()
        assertTrue(VodTraceRecorder.snapshot().isEmpty())
        assertNull(VodTraceRecorder.activeSessionId())
        assertTrue(VodTraceRecorder.formatSanitizedReport().startsWith("LiveTV 播放诊断（脱敏）"))
    }

    @Test
    fun `concurrent writers keep snapshots consistent`() {
        val sessionId = VodTraceRecorder.beginSession()
        val threads = 4
        val perThread = 50
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) { thread ->
                pool.execute {
                    ready.countDown()
                    start.await()
                    repeat(perThread) { index ->
                        VodTraceRecorder.record(
                            stage = if ((thread + index) % 2 == 0) VodTraceStage.B else VodTraceStage.C,
                            sessionId = sessionId,
                            siteKey = "xingfan",
                            errorClass = "ok",
                            timestampMs = index.toLong(),
                        )
                    }
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }

        val snapshot = VodTraceRecorder.snapshot().single()
        assertEquals(VodTraceRecorder.MAX_EVENTS_PER_SESSION, snapshot.events.size)
        assertTrue(snapshot.events.all { it.sessionId == sessionId })
        assertTrue(VodTraceRecorder.formatSanitizedReport().contains("xingfan"))
    }

    @Test
    fun `stage B catalog 200 with all sites dropped and metadata_empty does not report ok or winner`() {
        val sid = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 100L)
        VodTraceRecorder.record(stage = VodTraceStage.A, sessionId = sid, siteKey = "tmdb", droppedReason = "metadata_entry", timestampMs = 100L)
        VodTraceRecorder.record(stage = VodTraceStage.B, sessionId = sid, siteKey = "ncat22", httpCode = 200, errorClass = "ok", timestampMs = 200L)
        VodTraceRecorder.record(stage = VodTraceStage.B, sessionId = sid, siteKey = "ncat22", droppedReason = "title_year_mismatch", timestampMs = 205L)
        VodTraceRecorder.record(stage = VodTraceStage.B, sessionId = sid, siteKey = "ikanbot", httpCode = 200, errorClass = "ok", timestampMs = 250L)
        VodTraceRecorder.record(stage = VodTraceStage.B, sessionId = sid, siteKey = "ikanbot", droppedReason = "title_year_mismatch", timestampMs = 255L)
        VodTraceRecorder.record(stage = VodTraceStage.A, sessionId = sid, siteKey = "tmdb", droppedReason = "metadata_empty", timestampMs = 300L)
        VodTraceRecorder.record(stage = VodTraceStage.E, sessionId = sid, droppedReason = "session_released", timestampMs = 350L)

        val snap = VodTraceRecorder.snapshot().single()
        assertEquals("metadata_empty", snap.outcomeSummary)
        assertEquals("-", snap.winningSiteKey)
    }

    @Test
    fun `successful playback with winner and stage D first_frame reports ok and winner site`() {
        val sid = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 100L)
        VodTraceRecorder.record(stage = VodTraceStage.B, sessionId = sid, siteKey = "xingfan", droppedReason = "winner", timestampMs = 200L)
        VodTraceRecorder.record(stage = VodTraceStage.D, sessionId = sid, siteKey = "xingfan", droppedReason = "first_frame", timestampMs = 500L)

        val snap = VodTraceRecorder.snapshot().single()
        assertEquals("ok", snap.outcomeSummary)
        assertEquals("xingfan", snap.winningSiteKey)
    }

    @Test
    fun `stage D playback_fatal overrides earlier stage B and C success`() {
        val sid = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 100L)
        VodTraceRecorder.record(stage = VodTraceStage.B, sessionId = sid, siteKey = "ikanbot", droppedReason = "winner", timestampMs = 200L)
        VodTraceRecorder.record(stage = VodTraceStage.C, sessionId = sid, siteKey = "ikanbot", errorClass = "ok", timestampMs = 300L)
        VodTraceRecorder.record(stage = VodTraceStage.D, sessionId = sid, siteKey = "ikanbot", droppedReason = "playback_fatal", timestampMs = 600L)

        val snap = VodTraceRecorder.snapshot().single()
        assertEquals("playback_fatal", snap.outcomeSummary)
        assertEquals("-", snap.winningSiteKey)
    }

    @Test
    fun `stage C ok and stage D playback fatal with terminal failure report no winner`() {
        val sid = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 100L)
        VodTraceRecorder.record(
            stage = VodTraceStage.C,
            sessionId = sid,
            siteKey = "other",
            httpCode = 200,
            errorClass = "ok",
            timestampMs = 200L,
        )
        VodTraceRecorder.record(
            stage = VodTraceStage.D,
            sessionId = sid,
            siteKey = "ikanbot",
            httpCode = 404,
            errorClass = "http_not_found",
            droppedReason = "playback_fatal",
            timestampMs = 300L,
        )
        VodTraceRecorder.record(
            stage = VodTraceStage.E,
            sessionId = sid,
            siteKey = "ikanbot",
            errorClass = "http_not_found",
            droppedReason = "terminal_failure",
            timestampMs = 400L,
        )

        val snap = VodTraceRecorder.snapshot().single()
        assertEquals("http_not_found", snap.outcomeSummary)
        assertEquals("-", snap.winningSiteKey)
        assertTrue(VodTraceRecorder.formatSanitizedReport().contains("胜出=-"))
    }

    @Test
    fun `stage C winner or ok without stage D first frame does not name a winning site`() {
        val sid = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 100L)
        VodTraceRecorder.record(
            stage = VodTraceStage.B,
            sessionId = sid,
            siteKey = "ncat22",
            droppedReason = "winner",
            timestampMs = 200L,
        )
        VodTraceRecorder.record(
            stage = VodTraceStage.C,
            sessionId = sid,
            siteKey = "ikanbot",
            httpCode = 200,
            errorClass = "ok",
            timestampMs = 300L,
        )

        val snap = VodTraceRecorder.snapshot().single()
        assertEquals("ok", snap.outcomeSummary)
        assertEquals("-", snap.winningSiteKey)
    }

    @Test
    fun `stage D first frame wins over later stage C ok`() {
        val sid = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 100L)
        VodTraceRecorder.record(
            stage = VodTraceStage.D,
            sessionId = sid,
            siteKey = "xifang",
            httpCode = 200,
            errorClass = "ok",
            droppedReason = "first_frame",
            timestampMs = 200L,
        )
        VodTraceRecorder.record(
            stage = VodTraceStage.C,
            sessionId = sid,
            siteKey = "ikanbot",
            httpCode = 200,
            errorClass = "ok",
            timestampMs = 300L,
        )

        val snap = VodTraceRecorder.snapshot().single()
        assertEquals("ok", snap.outcomeSummary)
        assertEquals("xifang", snap.winningSiteKey)
    }

    @Test
    fun `stage D first frame followed by terminal failure reports no winner`() {
        val sid = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 100L)
        VodTraceRecorder.record(
            stage = VodTraceStage.D,
            sessionId = sid,
            siteKey = "jisuzhuiju",
            httpCode = 200,
            errorClass = "ok",
            droppedReason = "first_frame",
            timestampMs = 200L,
        )
        VodTraceRecorder.record(
            stage = VodTraceStage.E,
            sessionId = sid,
            siteKey = "jisuzhuiju",
            errorClass = "network_error",
            droppedReason = "terminal_failure",
            timestampMs = 300L,
        )

        val snap = VodTraceRecorder.snapshot().single()
        assertEquals("network_error", snap.outcomeSummary)
        assertEquals("-", snap.winningSiteKey)
    }

    @Test
    fun `stage D ok without dropped reason falls back to its site`() {
        val sid = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 100L)
        VodTraceRecorder.record(
            stage = VodTraceStage.D,
            sessionId = sid,
            siteKey = "jisuzhuiju",
            httpCode = 200,
            errorClass = "ok",
            timestampMs = 200L,
        )

        val snap = VodTraceRecorder.snapshot().single()
        assertEquals("ok", snap.outcomeSummary)
        assertEquals("jisuzhuiju", snap.winningSiteKey)
    }
}
