package com.livetv.android.ui.shared.playerloading

import com.livetv.android.domain.vod.ui.VodBufferLoadKind
import com.livetv.android.domain.vod.ui.VodDiagnosticLine
import com.livetv.android.domain.vod.ui.VodDiagnosticTone
import com.livetv.android.domain.vod.ui.VodMediaTrackKind
import com.livetv.android.domain.vod.ui.VodStartupDiagnosticBuffer
import com.livetv.android.domain.vod.ui.VodStartupDiagnosticFormatter
import com.livetv.android.domain.vod.ui.VodStartupEvent
import com.livetv.android.domain.vod.ui.VodTransferSpeedMeter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 共享点播过程状态控制层 v2：归属校验、同轮 2 行合并、80ms 缓存防闪、600ms Seek 复位、慢网兜底与终态清理。 */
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

    private class FakeScheduler : PlayerLoadingScheduler {
        private data class Task(val runAtMs: Long, val block: () -> Unit, var cancelled: Boolean = false)

        var currentTimeMs: Long = 0L
        private val tasks = mutableListOf<Task>()

        override fun nowMs(): Long = currentTimeMs

        override fun postDelayed(delayMs: Long, action: () -> Unit): PlayerLoadingCancelToken {
            val task = Task(currentTimeMs + delayMs, action)
            tasks += task
            return PlayerLoadingCancelToken { task.cancelled = true }
        }

        fun advanceBy(deltaMs: Long) {
            currentTimeMs += deltaMs
            while (true) {
                val next = tasks
                    .filter { !it.cancelled && it.runAtMs <= currentTimeMs }
                    .minByOrNull { it.runAtMs }
                    ?: break
                tasks.remove(next)
                next.block()
            }
        }

        fun activeTaskCount(): Int = tasks.count { !it.cancelled }
    }

    private fun controller(
        target: RecordingTarget,
        scheduler: FakeScheduler? = null,
        speedProvider: () -> Long = { 0L },
    ): PlayerDiagnosticLogController = PlayerDiagnosticLogController(
        target = target,
        startupBuffer = VodStartupDiagnosticBuffer(),
        scheduler = scheduler,
        clockMs = { scheduler?.currentTimeMs ?: 0L },
        speedBytesPerSecProvider = speedProvider,
    )

    @Test
    fun `1 old generation failover never clears or pollutes active session`() {
        val target = RecordingTarget()
        val scheduler = FakeScheduler()
        val logs = controller(target, scheduler)
        logs.onSessionReset(2L)
        logs.onStartupEvent(VodStartupEvent.DirectParseStarted(2L, 5))
        val clearsBefore = target.clears

        logs.onStartupEvent(VodStartupEvent.FailoverTriggered(1L, "http_5xx", "备用线路", attemptId = 1))

        assertEquals(clearsBefore, target.clears)
        assertEquals(listOf("正在解析第 5 集…"), target.shown.last().map { it.text })
    }

    @Test
    fun `2 stale attemptId events are rejected and never pollute new attempt`() {
        val target = RecordingTarget()
        val scheduler = FakeScheduler()
        val logs = controller(target, scheduler)
        logs.onSessionReset(1L)
        logs.onStartupEvent(VodStartupEvent.LineConnecting(1L, "优选线路", attemptId = 0))
        logs.onStartupEvent(VodStartupEvent.FailoverTriggered(1L, "http_5xx", "稀饭线路", attemptId = 1))
        val countAfterFailover = target.shown.size

        logs.onStartupEvent(VodStartupEvent.MediaPrepareStarted(1L, attemptId = 0))
        logs.onStartupEvent(VodStartupEvent.HlsManifestLoaded(1L, 120L, attemptId = 0))
        logs.onStartupEvent(VodStartupEvent.MediaDataLoaded(1L, VodMediaTrackKind.VIDEO, 1024L, 80L, attemptId = 0))
        logs.onStartupEvent(VodStartupEvent.DecoderInitialized(1L, "c2.avc", 50L, attemptId = 0))
        assertEquals(countAfterFailover, target.shown.size)
    }

    @Test
    fun `3 cold lookup candidate and connecting merge in place and double failover stays within 4 lines`() {
        val target = RecordingTarget()
        val scheduler = FakeScheduler()
        val logs = controller(target, scheduler)
        logs.onSessionReset(1L)

        logs.onStartupEvent(VodStartupEvent.LookupStarted(1L, listOf("优选", "稀饭")))
        scheduler.advanceBy(80L)
        assertEquals(listOf("正在检索 2 个片源…"), target.shown.last().map { it.text })

        logs.onStartupEvent(VodStartupEvent.CandidateFound(1L, "稀饭", "稀饭", 120L, candidateCacheHit = false))
        logs.onStartupEvent(VodStartupEvent.LineConnecting(1L, "优质", attemptId = 0))
        logs.onStartupEvent(VodStartupEvent.MediaPrepareStarted(1L, attemptId = 0))
        logs.onStartupEvent(VodStartupEvent.MediaPrepareStarted(1L, attemptId = 0))
        assertEquals(
            listOf("正在检索 2 个片源…", "正在连接：稀饭 · 优质…", "正在加载视频画面…"),
            target.shown.last().map { it.text },
        )

        logs.onStartupEvent(VodStartupEvent.FailoverTriggered(1L, "http_5xx", "星帆", attemptId = 1))
        logs.onStartupEvent(VodStartupEvent.MediaPrepareStarted(1L, attemptId = 1))
        logs.onStartupEvent(VodStartupEvent.FailoverTriggered(1L, "timeout", null, attemptId = 2))
        logs.onStartupEvent(VodStartupEvent.MediaPrepareStarted(1L, attemptId = 2))

        val finalLines = target.shown.last().map { it.text }
        assertEquals(4, finalLines.size)
        assertEquals(
            listOf(
                "线路波动，切换至 星帆…",
                "正在加载视频画面…",
                "线路波动，切换备用线路…",
                "正在加载视频画面…",
            ),
            finalLines,
        )
    }

    @Test
    fun `4 cache hit within 80ms suppresses lookup flash while cold lookup past 80ms displays`() {
        val target = RecordingTarget()
        val scheduler = FakeScheduler()
        val logs = controller(target, scheduler)
        logs.onSessionReset(1L)

        logs.onStartupEvent(VodStartupEvent.LookupStarted(1L, listOf("优选", "稀饭")))
        scheduler.advanceBy(40L)
        logs.onStartupEvent(VodStartupEvent.CandidateFound(1L, "稀饭", "稀饭线路", 40L, candidateCacheHit = true))
        assertEquals(listOf("已命中缓存：稀饭线路"), target.shown.single().map { it.text })

        scheduler.advanceBy(100L)
        assertEquals(1, target.shown.size)
    }

    @Test
    fun `5 first frame is idempotent appends no text and cancels all timers immediately`() {
        val target = RecordingTarget()
        val scheduler = FakeScheduler()
        val logs = controller(target, scheduler)
        logs.onSessionReset(1L)
        logs.onStartupEvent(VodStartupEvent.DirectParseStarted(1L, 1))
        val countBefore = target.shown.size

        logs.onStartupEvent(VodStartupEvent.FirstFrameRendered(1L))
        logs.onFirstFrameRendered()
        assertEquals(countBefore, target.shown.size)
        assertEquals(1, target.fadeOuts)
        assertEquals(0, scheduler.activeTaskCount())

        scheduler.advanceBy(5_000L)
        assertEquals(countBefore, target.shown.size)
    }

    @Test
    fun `6 out-of-buffer seek shows immediately and in-buffer seek auto-resets after 600ms`() {
        val target = RecordingTarget()
        val scheduler = FakeScheduler()
        val logs = controller(target, scheduler)
        logs.onSessionReset(1L)
        logs.onStartupEvent(VodStartupEvent.DirectParseStarted(1L, 1))
        logs.onStartupEvent(VodStartupEvent.FirstFrameRendered(1L))
        assertEquals(1, target.fadeOuts)

        // 缓冲外 Seek：立即展示「正在定位播放位置…」，不需等 3500ms
        logs.onSeekStarted()
        logs.onPlaybackStateChanged(PlayerDiagnosticPlaybackState.BUFFERING)
        assertEquals(listOf("正在定位播放位置…"), target.shown.last().map { it.text })
        logs.onPlaybackStateChanged(PlayerDiagnosticPlaybackState.READY)
        assertFalse(logs.isSeekingActiveForTest())

        // 缓冲内 Seek（未进入 STATE_BUFFERING）：600ms 到期自动复位
        logs.onSeekStarted()
        assertTrue(logs.isSeekingActiveForTest())
        scheduler.advanceBy(600L)
        assertFalse(logs.isSeekingActiveForTest())

        // 后续真实播中卡顿正常显示「正在缓冲视频数据…」
        logs.onPlaybackStateChanged(PlayerDiagnosticPlaybackState.BUFFERING)
        assertEquals(listOf("正在缓冲视频数据…"), target.shown.last().map { it.text })
    }

    @Test
    fun `7 live speed 500ms in-place refresh and 4000ms timeout guidance stop cleanly on ready`() {
        val target = RecordingTarget()
        val scheduler = FakeScheduler()
        var currentSpeed = 0L
        val logs = controller(target, scheduler, speedProvider = { currentSpeed })
        logs.onFirstFrameRendered()

        // 缓冲外 Seek：立即展示目标时间，500ms 原地刷新网速且保持单行
        logs.onSeekStarted(28 * 60_000L + 32_000L)
        logs.onPlaybackStateChanged(PlayerDiagnosticPlaybackState.BUFFERING)
        assertEquals(listOf("正在跳转 28:32…"), target.shown.last().map { it.text })

        currentSpeed = 1_887_437L // ~1.8 MB/s
        scheduler.advanceBy(500L)
        assertEquals(listOf("正在跳转 28:32 · 1.8 MB/s"), target.shown.last().map { it.text })
        assertEquals(1, target.shown.last().size)

        // 单分片 onLoadCompleted 不取消 4000ms 超时
        logs.onLoadStarted(VodBufferLoadKind.MEDIA, 10L)
        logs.onLoadCompleted(VodBufferLoadKind.MEDIA, 2_048L, 320L, 10L)

        // 低速持续至 4000ms → 缓冲较慢引导
        currentSpeed = 50 * 1_024L
        scheduler.advanceBy(3_500L)
        assertEquals(listOf("缓冲较慢，可右上角换一条"), target.shown.last().map { it.text })

        logs.onPlaybackStateChanged(PlayerDiagnosticPlaybackState.READY)
        assertEquals(0, scheduler.activeTaskCount())

        // 零速持续 4000ms → 线路无响应引导
        currentSpeed = 0L
        logs.onPlaybackStateChanged(PlayerDiagnosticPlaybackState.BUFFERING)
        assertEquals(listOf("正在缓冲视频数据…"), target.shown.last().map { it.text })
        scheduler.advanceBy(4_000L)
        assertEquals(listOf("线路无响应，可右上角换一条"), target.shown.last().map { it.text })

        val allTexts = target.shown.flatten().map { it.text }
        assertTrue(allTexts.none { it.contains("请求中：媒体") || it.contains("最近完成") || it.contains("KB/s") && it.contains("请求") })
    }

    @Test
    fun `11 transfer speed meter sliding window and target time formatting`() {
        var now = 0L
        val meter = VodTransferSpeedMeter(windowMs = 1_500L, clockMs = { now })
        assertEquals("0 B/s", VodTransferSpeedMeter.formatSpeed(meter.bytesPerSecond()))

        meter.onBytesTransferred(512 * 1_024)
        now = 500L
        meter.onBytesTransferred(512 * 1_024)
        assertEquals("2.0 MB/s", VodTransferSpeedMeter.formatSpeed(meter.bytesPerSecond()))

        // 超过 1500ms 窗口归零
        now = 2_500L
        assertEquals(0L, meter.bytesPerSecond())

        assertEquals("28:32", VodTransferSpeedMeter.formatSeekTarget(28 * 60_000L + 32_000L))
        assertEquals("1:02:15", VodTransferSpeedMeter.formatSeekTarget(3_735_000L))
        val longLine = VodTransferSpeedMeter.formatBufferingLine(
            isSeeking = true,
            targetPositionMs = 3_735_000L,
            speedBytesPerSec = 1_887_437L,
        )
        assertEquals("跳转 1:02:15 · 1.8MB/s", longLine)
        assertEquals("512 KB/s", VodTransferSpeedMeter.formatSpeed(512 * 1_024L))
    }

    @Test
    fun `8 onPlaybackFailed and release cancel all timers and ignore late callbacks`() {
        val target = RecordingTarget()
        val scheduler = FakeScheduler()
        val logs = controller(target, scheduler)
        logs.onSessionReset(1L)
        logs.onStartupEvent(VodStartupEvent.DirectParseStarted(1L, 1))
        val countBeforeFail = target.shown.size

        logs.onPlaybackFailed()
        assertEquals(0, scheduler.activeTaskCount())
        scheduler.advanceBy(5_000L)
        logs.onStartupEvent(VodStartupEvent.LineConnecting(1L, "稀饭线路"))
        assertEquals(countBeforeFail, target.shown.size)

        logs.release()
        assertEquals(0, scheduler.activeTaskCount())
        logs.onPlaybackStateChanged(PlayerDiagnosticPlaybackState.BUFFERING)
        assertEquals(countBeforeFail, target.shown.size)
    }

    @Test
    fun `9 failover and retry use normal tone instead of error red`() {
        val target = RecordingTarget()
        val scheduler = FakeScheduler()
        val logs = controller(target, scheduler)
        logs.onSessionReset(1L)

        logs.onStartupEvent(VodStartupEvent.FailoverTriggered(1L, "http_5xx", "稀饭", attemptId = 1))
        logs.onStartupEvent(VodStartupEvent.RetryScheduled(1L, 1000L, 2, attemptId = 2))

        val tones = target.shown.last().map { it.tone }
        assertTrue(tones.all { it == VodDiagnosticTone.NORMAL })
    }

    @Test
    fun `10 hostile or long source names are sanitized without leaking siteKey or URLs`() {
        val longConnecting = VodStartupDiagnosticFormatter.formatUserStatus(
            VodStartupEvent.LineConnecting(1L, "超长线路名称测试一二三四五"),
        )!!
        assertTrue(longConnecting.length <= 15)

        val hostile = VodStartupDiagnosticFormatter.formatUserStatus(
            VodStartupEvent.CandidateFound(
                1L,
                "xifang",
                "https://cdn.example.com/xifang/sid-1/nid-2",
                10L,
                candidateCacheHit = false,
            ),
        )!!
        assertEquals("已命中：播放源", hostile)
        assertFalse(hostile.contains("xifang"))
        assertFalse(hostile.contains("http"))
        assertFalse(hostile.contains("sid-"))
    }
}
