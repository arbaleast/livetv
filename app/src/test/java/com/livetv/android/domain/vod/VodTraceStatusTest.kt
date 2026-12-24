package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Test

class VodTraceStatusTest {

    private fun event(
        stage: VodTraceStage = VodTraceStage.B,
        errorClass: String? = null,
        droppedReason: String? = null,
        attempt: Int? = null,
    ) = VodTraceEvent(
        sessionId = "s1",
        generation = 1,
        timestampMs = 0L,
        stage = stage,
        errorClass = errorClass,
        droppedReason = droppedReason,
        attempt = attempt,
    )

    @Test
    fun `lifecycle markers stay neutral while success and preparation are ok`() {
        assertEquals(
            VodTraceEventTone.NOTE,
            classifyVodTraceEvent(event(stage = VodTraceStage.A, droppedReason = "metadata_entry")),
        )
        assertEquals(
            VodTraceEventTone.NOTE,
            classifyVodTraceEvent(event(stage = VodTraceStage.A, droppedReason = "metadata_cache_hit")),
        )
        assertEquals(
            VodTraceEventTone.NOTE,
            classifyVodTraceEvent(event(stage = VodTraceStage.E, droppedReason = "session_released")),
        )
        assertEquals(
            VodTraceEventTone.NOTE,
            classifyVodTraceEvent(event(stage = VodTraceStage.E, droppedReason = "host_stopped")),
        )
        assertEquals(
            VodTraceEventTone.NOTE,
            classifyVodTraceEvent(event(stage = VodTraceStage.B)),
        )
        assertEquals(
            VodTraceEventTone.OK,
            classifyVodTraceEvent(event(stage = VodTraceStage.C, droppedReason = "prepared")),
        )
        assertEquals(
            VodTraceEventTone.OK,
            classifyVodTraceEvent(event(stage = VodTraceStage.C, droppedReason = "winner")),
        )
        assertEquals(
            VodTraceEventTone.OK,
            classifyVodTraceEvent(event(stage = VodTraceStage.B, droppedReason = "lookup_ok")),
        )
        assertEquals(
            VodTraceEventTone.OK,
            classifyVodTraceEvent(event(stage = VodTraceStage.B, droppedReason = "lookup_ok_cache_hit")),
        )
        assertEquals(
            VodTraceEventTone.OK,
            classifyVodTraceEvent(event(stage = VodTraceStage.E, droppedReason = "quality_written")),
        )
        assertEquals(
            VodTraceEventTone.NOTE,
            classifyVodTraceEvent(event(stage = VodTraceStage.B, droppedReason = "partial_unmapped")),
        )
    }

    @Test
    fun `genuine drops retries and failures remain distinct`() {
        assertEquals(
            VodTraceEventTone.DROPPED,
            classifyVodTraceEvent(event(droppedReason = "lookup_failed")),
        )
        assertEquals(
            VodTraceEventTone.DROPPED,
            classifyVodTraceEvent(
                event(stage = VodTraceStage.B, droppedReason = "title_year_mismatch_cache_hit"),
            ),
        )
        assertEquals(
            VodTraceEventTone.DROPPED,
            classifyVodTraceEvent(
                event(stage = VodTraceStage.A, droppedReason = "gate_closed"),
            ),
        )
        assertEquals(
            VodTraceEventTone.TIMEOUT_RETRY,
            classifyVodTraceEvent(event(errorClass = "timeout", attempt = 2)),
        )
        assertEquals(
            VodTraceEventTone.TIMEOUT_RETRY,
            classifyVodTraceEvent(event(stage = VodTraceStage.E, droppedReason = "retry_backoff")),
        )
        assertEquals(
            VodTraceEventTone.FAILED,
            classifyVodTraceEvent(
                event(
                    stage = VodTraceStage.D,
                    errorClass = "blocked",
                    droppedReason = "playback_error",
                ),
            ),
        )
        assertEquals(
            VodTraceEventTone.NOTE,
            classifyVodTraceEvent(
                event(
                    stage = VodTraceStage.E,
                    errorClass = "cancelled",
                    droppedReason = "quality_skip",
                ),
            ),
        )
    }

    @Test
    fun `report reason field marks only drops and failures as dropped`() {
        assertEquals(
            "event",
            vodTraceReasonFieldName(event(stage = VodTraceStage.A, droppedReason = "metadata_entry")),
        )
        assertEquals(
            "event",
            vodTraceReasonFieldName(event(stage = VodTraceStage.B, droppedReason = "lookup_ok")),
        )
        assertEquals(
            "event",
            vodTraceReasonFieldName(event(stage = VodTraceStage.B, droppedReason = "lookup_ok_cache_hit")),
        )
        assertEquals(
            "event",
            vodTraceReasonFieldName(
                event(stage = VodTraceStage.E, droppedReason = "retry_backoff"),
            ),
        )
        assertEquals(
            "dropped",
            vodTraceReasonFieldName(event(stage = VodTraceStage.B, droppedReason = "title_year_mismatch")),
        )
        assertEquals(
            "dropped",
            vodTraceReasonFieldName(
                event(
                    stage = VodTraceStage.D,
                    errorClass = "blocked",
                    droppedReason = "playback_error",
                ),
            ),
        )
    }
}
