package com.livetv.android.ui.shared.playerloading

import com.livetv.android.domain.vod.ui.VodBufferLoadKind
import com.livetv.android.domain.vod.ui.VodDiagnosticLine
import com.livetv.android.domain.vod.ui.VodStartupDiagnosticBuffer
import com.livetv.android.domain.vod.ui.VodStartupEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 共享播放诊断控制层：起播时间轴、首帧后缓冲、READY/seek/销毁清理。 */
class PlayerDiagnosticLogControllerTest {

    private class RecordingTarget : PlayerDiagnosticLogTarget {
        val shown = mutableListOf<List<VodDiagnosticLine>>()
        var fadeOuts = 0
        var clears = 0

        override fun showDebugLogs(lines: List<VodDiagnosticLine>) {
            shown += lines
        }

        override fun fadeOutDebugLogs() {
            fadeOuts++
        }

        override fun clearDebugLogs() {
            clears++
        }
    }

    private fun controller(target: RecordingTarget): PlayerDiagnosticLogController =
        PlayerDiagnosticLogController(
            target = target,
            startupBuffer = VodStartupDiagnosticBuffer(),
        )

    @Test
    fun `startup timeline renders and fades only after first frame`() {
        val target = RecordingTarget()
        val logs = controller(target)
        logs.onSessionReset(1L)
        logs.onStartupEvent(VodStartupEvent.DirectParseStarted(1L, 2))
        assertEquals(
            listOf("正在解析第 2 集"),
            target.shown.last().map { it.text },
        )
        assertEquals(0, target.fadeOuts)

        logs.onStartupEvent(VodStartupEvent.FirstFrameRendered(1L))
        assertEquals(
            listOf("正在解析第 2 集", "首帧渲染完成"),
            target.shown.last().map { it.text },
        )
        assertEquals(1, target.fadeOuts)
    }

    @Test
    fun `old generation startup events are ignored and session reset clears display`() {
        val target = RecordingTarget()
        val logs = controller(target)
        logs.onSessionReset(1L)
        logs.onStartupEvent(VodStartupEvent.DirectParseStarted(1L, 2))
        logs.onSessionReset(2L)
        logs.onStartupEvent(VodStartupEvent.DirectParseStarted(1L, 3))

        val shownAfterOldGeneration = target.shown.size
        assertEquals(
            listOf("正在解析第 2 集"),
            target.shown.single().map { it.text },
        )
        assertTrue(target.shown.last().map { it.text } == listOf("正在解析第 2 集"))
        assertEquals(shownAfterOldGeneration, target.shown.size)
    }

    @Test
    fun `first frame opens buffer mode and ready clears before ignoring later loads`() {
        val target = RecordingTarget()
        val logs = controller(target)
        logs.onFirstFrameRendered()
        logs.onPlaybackStateChanged(PlayerDiagnosticPlaybackState.BUFFERING)

        logs.onLoadStarted(VodBufferLoadKind.VIDEO, 10L)
        logs.onLoadCompleted(VodBufferLoadKind.VIDEO, 2_048L, 320L, 10L)
        assertEquals(
            listOf("最近完成：视频分片 (2KB, 320ms)"),
            target.shown.last().map { it.text },
        )

        logs.onPlaybackStateChanged(PlayerDiagnosticPlaybackState.READY)
        val shownBeforeStaleLoad = target.shown.size
        logs.onLoadStarted(VodBufferLoadKind.AUDIO, 11L)
        assertEquals(shownBeforeStaleLoad, target.shown.size)
    }

    @Test
    fun `ready during startup does not clear and duplicate buffer rows are not re-emitted`() {
        val target = RecordingTarget()
        val logs = controller(target)
        logs.onSessionReset(1L)
        logs.onStartupEvent(VodStartupEvent.DirectParseStarted(1L, 2))
        val shown = target.shown.size
        logs.onPlaybackStateChanged(PlayerDiagnosticPlaybackState.READY)
        assertEquals(shown, target.shown.size)

        logs.onPlaybackStateChanged(PlayerDiagnosticPlaybackState.BUFFERING)
        logs.onLoadStarted(VodBufferLoadKind.VIDEO, 20L)
        val afterFirst = target.shown.size
        logs.onLoadStarted(VodBufferLoadKind.VIDEO, 20L)
        assertEquals(afterFirst, target.shown.size)
    }

    @Test
    fun `seek commit clears old rows but keeps collecting into the same buffering window`() {
        val target = RecordingTarget()
        val logs = controller(target)
        logs.onFirstFrameRendered()
        logs.onPlaybackStateChanged(PlayerDiagnosticPlaybackState.BUFFERING)
        logs.onLoadStarted(VodBufferLoadKind.VIDEO, 30L)

        logs.onSeekCommitted()
        val clearsAfterSeek = target.clears
        logs.onLoadStarted(VodBufferLoadKind.VIDEO, 31L)
        assertEquals(clearsAfterSeek, target.clears)
        assertEquals(
            listOf("请求中：视频 1"),
            target.shown.last().map { it.text },
        )
    }

    @Test
    fun `release ignores all later startup and load callbacks`() {
        val target = RecordingTarget()
        val logs = controller(target)
        logs.release()
        logs.onSessionReset(2L)
        logs.onStartupEvent(VodStartupEvent.DirectParseStarted(2L, 1))
        logs.onPlaybackStateChanged(PlayerDiagnosticPlaybackState.BUFFERING)
        logs.onLoadStarted(VodBufferLoadKind.VIDEO, 40L)
        assertEquals(0, target.shown.size)
    }
}
