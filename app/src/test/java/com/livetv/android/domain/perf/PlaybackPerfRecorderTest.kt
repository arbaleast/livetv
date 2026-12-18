package com.livetv.android.domain.perf

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 采集器计算口径单测：冷启/同引擎热切/跨引擎按世代号拆段，旧世代迟到回调丢弃，
 * 时钟回拨钳零，首帧幂等，用户主动暂停不计二次缓冲。
 */
class PlaybackPerfRecorderTest {

    private class CaptureLogSink : LogSink {
        val messages = mutableListOf<String>()
        override fun d(tag: LogTag, msg: () -> String) = Unit
        override fun i(tag: LogTag, msg: () -> String) {
            messages += msg()
        }
        override fun w(tag: LogTag, throwable: Throwable?, msg: () -> String) = Unit
        override fun e(tag: LogTag, throwable: Throwable?, msg: () -> String) = Unit
    }

    @Test
    fun `cold start splits resolve prepare and ttff`() {
        var now = 100L
        val sink = CaptureLogSink()
        val recorder = PlaybackPerfRecorder(clockMs = { now }, logSink = sink)
        val trace = recorder.startSession(1L, PerfEngine.NATIVE, "mgtv:822501")

        recorder.markResolveStart(trace)
        now = 250L
        recorder.markStreamReady(trace, "https://cdn.example.com/live.m3u8?token=SECRET")
        now = 1000L
        recorder.markFirstFrame(trace)

        val snapshot = recorder.snapshot(trace)!!
        assertEquals(900L, snapshot.metrics.ttffTotalMs)
        assertEquals(150L, snapshot.metrics.tResolveMs)
        assertEquals(750L, snapshot.metrics.tPrepareMs)
        assertEquals(SessionStatus.COMPLETE, snapshot.status)
        assertEquals(PerfEngine.NATIVE, snapshot.engine)
        assertTrue(
            sink.messages.any { it.contains("event=first_frame") && it.contains("ttff_total_ms=900") },
        )
    }

    @Test
    fun `new session aborts previous and drops stale generation callbacks`() {
        var now = 100L
        val sink = CaptureLogSink()
        val recorder = PlaybackPerfRecorder(clockMs = { now }, logSink = sink)
        val old = recorder.startSession(1L, PerfEngine.NATIVE, "ch1")
        recorder.markResolveStart(old)
        now = 200L
        recorder.markStreamReady(old)

        val fresh = recorder.startSession(2L, PerfEngine.NATIVE, "ch2")
        assertEquals(2L, fresh)

        now = 900L
        recorder.markFirstFrame(old)
        recorder.addDroppedFrames(old, 999)
        recorder.addSelfHeal(old, SelfHealEvent.HTTP_403)

        assertNull("旧世代会话不应再可快照", recorder.snapshot(old))
        val snapshot = recorder.snapshot(fresh)!!
        assertEquals(0L, snapshot.metrics.ttffTotalMs)
        assertEquals(0, snapshot.metrics.droppedFrames)
        assertTrue(snapshot.metrics.selfHealEvents.isEmpty())
        assertTrue(
            sink.messages.any { it.contains("trace_id=1") && it.contains("status=aborted") },
        )
    }

    @Test
    fun `engine switch keeps separate sessions by generation`() {
        var now = 0L
        val recorder = PlaybackPerfRecorder(clockMs = { now })
        val native = recorder.startSession(10L, PerfEngine.NATIVE, "ch")
        recorder.markFirstFrame(native)

        val web = recorder.startSession(11L, PerfEngine.WEBVIEW, "ch")
        now = 500L
        recorder.markResolveStart(web)
        recorder.markStreamReady(web)
        recorder.markFirstFrame(web)

        assertEquals(PerfEngine.WEBVIEW, recorder.snapshot(web)!!.engine)
        assertNull("切引擎后旧世代号失效", recorder.snapshot(native))
        assertEquals(11L, recorder.currentTraceId())
    }

    @Test
    fun `clock rollback produces no negative durations`() {
        var now = 1000L
        val recorder = PlaybackPerfRecorder(clockMs = { now })
        val trace = recorder.startSession(1L, PerfEngine.NATIVE, "ch")
        recorder.markResolveStart(trace)
        now = 500L
        recorder.markStreamReady(trace)
        now = 300L
        recorder.markFirstFrame(trace)

        val snapshot = recorder.snapshot(trace)!!
        assertEquals(0L, snapshot.metrics.tResolveMs)
        assertEquals(0L, snapshot.metrics.tPrepareMs)
        assertEquals(0L, snapshot.metrics.ttffTotalMs)
    }

    @Test
    fun `duplicate first frame callback is idempotent`() {
        var now = 100L
        val sink = CaptureLogSink()
        val recorder = PlaybackPerfRecorder(clockMs = { now }, logSink = sink)
        val trace = recorder.startSession(1L, PerfEngine.NATIVE, "ch")
        recorder.markFirstFrame(trace)
        now = 500L
        recorder.markFirstFrame(trace)

        val snapshot = recorder.snapshot(trace)!!
        assertEquals(0L, snapshot.metrics.ttffTotalMs)
        assertEquals(100L, snapshot.firstFrameMs!!)
        assertEquals(1, sink.messages.count { it.contains("event=first_frame") })
    }

    @Test
    fun `user initiated pause is not counted as rebuffer in snapshot`() {
        var now = 0L
        val recorder = PlaybackPerfRecorder(clockMs = { now })
        val trace = recorder.startSession(1L, PerfEngine.NATIVE, "ch")
        recorder.markFirstFrame(trace)
        now = 100L
        recorder.markBufferingStart(trace, userInitiated = true)
        now = 200L
        recorder.markPlaying(trace)
        now = 300L
        recorder.markBufferingStart(trace, userInitiated = false)
        now = 350L
        recorder.markPlaying(trace)

        val snapshot = recorder.snapshot(trace)!!
        assertEquals(1, snapshot.metrics.rebufferCount)
        assertEquals(50L, snapshot.metrics.rebufferMs)
    }
}
