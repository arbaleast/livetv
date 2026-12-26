package com.livetv.android.ui.vod

import com.livetv.android.domain.vod.VodEpisodeKey
import com.livetv.android.domain.vod.VodProgressivePlaybackPlanner
import com.livetv.android.domain.vod.ui.VodStartupDiagnosticBuffer
import com.livetv.android.domain.vod.ui.VodStartupDiagnosticFormatter
import com.livetv.android.domain.vod.ui.VodStartupEvent
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 点播起播诊断的宿主/协调器接线守卫（纯 JVM）：
 * L3 起播、选集、上一集/下一集、自动连播都必须走同一会话世代入口，
 * Activity 不再自行递增世代，首帧后的换线/重试由显式 beginAttempt 解锁。
 */
class VodStartupSessionWiringTest {

    private fun read(path: String) = File(path).readText(Charsets.UTF_8)

    private fun coordinator() = read("src/main/java/com/livetv/android/ui/vod/VodPlaybackCoordinator.kt")

    private fun activity() = read("src/main/java/com/livetv/android/ui/vod/VodPlayerActivity.kt")

    private fun startEpisodeBody(coordinator: String): String =
        coordinator.substringAfter("fun startEpisode(").substringBefore("    private fun startVodPlayback(")

    @Test
    fun `direct site startEpisode binds a fresh generation before branches and emits direct phase`() {
        val coordinator = coordinator()
        val start = startEpisodeBody(coordinator)
        val beginSession = start.indexOf("sessionPlanner.beginSession(")
        val bind = start.indexOf("playerManager.setVodStartupGeneration(session)")
        val resetHost = start.indexOf("callbacks.onPlaybackSessionStarted(session)")
        val metadataBranch = start.indexOf("if (resolvedRef.siteKey.equals(\"tmdb\"")

        assertTrue(beginSession >= 0)
        assertTrue("真实站点与 tmdb 分支之前必须绑定 generation", bind in (beginSession + 1) until metadataBranch)
        assertTrue("Activity 必须在任何起播事件之前重置", resetHost in (beginSession + 1) until metadataBranch)
        assertFalse(start.substring(0, metadataBranch).contains("playerManager.playVod("))

        val directParse = start.indexOf("VodStartupEvent.DirectParseStarted(")
        val play = start.indexOf("startVodPlayback(")
        assertTrue("真实站点直达分支必须立即发射解析阶段", directParse in 0 until play)

        val helper = coordinator
            .substringAfter("private fun startVodPlayback(")
            .substringBefore("    private fun resolveMetadataCandidates(")
        val lineEvent = helper.indexOf("VodStartupEvent.LineConnecting(")
        val playVod = helper.indexOf("playerManager.playVod(")
        assertTrue("线路连接事件必须在 playVod 之前发射", lineEvent >= 0 && playVod > lineEvent)

        val planner = VodProgressivePlaybackPlanner()
        val first = planner.beginSession(VodEpisodeKey(1, 1))
        val second = planner.beginSession(VodEpisodeKey(1, 2))
        assertEquals(first + 1, second)
        assertFalse(planner.isCurrent(first))
        assertTrue(planner.isCurrent(second))
    }

    @Test
    fun `episode switch clears old logs unlocks diagnostics and rejects the old generation`() {
        val planner = VodProgressivePlaybackPlanner()
        val oldGeneration = planner.beginSession(VodEpisodeKey(1, 1))
        val newGeneration = planner.beginSession(VodEpisodeKey(1, 2))
        val buffer = VodStartupDiagnosticBuffer(maxLines = 4)
        buffer.startSession(oldGeneration)
        assertTrue(buffer.append(VodStartupEvent.DirectParseStarted(oldGeneration, 1)))
        assertTrue(buffer.append(VodStartupEvent.FirstFrameRendered(oldGeneration)))
        assertTrue(buffer.firstFrameLocked)

        buffer.startSession(newGeneration)

        assertTrue(buffer.lines().isEmpty())
        assertFalse(buffer.firstFrameLocked)
        assertFalse(buffer.append(VodStartupEvent.LineConnecting(oldGeneration, "高速线路")))
        assertTrue(buffer.append(VodStartupEvent.DirectParseStarted(newGeneration, 2)))
        assertEquals("正在解析第 2 集", buffer.lines().single())

        val activity = activity()
        val reset = activity
            .substringAfter("private fun resetPlaybackSession(")
            .substringBefore("    private fun syncHeaderAndTransport(")
        assertTrue(reset.contains("sessionGeneration = generation"))
        assertTrue(reset.contains("diagnosticLogs.onSessionReset(generation)"))
        assertTrue(activity.contains("override fun onPlaybackSessionStarted(generation: Long)"))
        assertFalse("Activity 不得再自行递增世代", activity.contains("sessionGeneration++"))
        assertFalse("旧的回写回调必须移除", activity.contains("onRefetchGeneration"))
    }

    @Test
    fun `advanceToNextEpisode reuses startEpisode so host and coordinator generations stay aligned`() {
        val coordinator = coordinator()
        val advance = coordinator
            .substringAfter("fun advanceToNextEpisode(): Boolean")
            .substringBefore("/** 「换一条」")
        assertTrue(advance.contains("startEpisode(nextIndex, startPositionMs = 0L)"))
        assertFalse("连播不得绕过统一世代入口", advance.contains("sessionGeneration"))

        val start = startEpisodeBody(coordinator)
        assertTrue(start.contains("playerManager.setVodStartupGeneration(session)"))
        assertTrue(start.contains("callbacks.onPlaybackSessionStarted(session)"))
        val activity = activity()
        assertTrue(activity.contains("moveToEpisode(currentIndex + 1)"))
        assertTrue(activity.contains("coordinator.startEpisode(currentIndex)"))

        val planner = VodProgressivePlaybackPlanner()
        val first = planner.beginSession(VodEpisodeKey(1, 1))
        val next = planner.beginSession(VodEpisodeKey(1, 2))
        val buffer = VodStartupDiagnosticBuffer(maxLines = 4)
        buffer.startSession(first)
        assertTrue(buffer.append(VodStartupEvent.FirstFrameRendered(first)))
        buffer.startSession(next)
        assertTrue(buffer.lines().isEmpty())
        assertFalse(buffer.firstFrameLocked)
        assertTrue(buffer.append(VodStartupEvent.DirectParseStarted(next, 2)))
    }

    @Test
    fun `direct branch emits a sanitized parse phase before playback without duplicate lookup event`() {
        val start = startEpisodeBody(coordinator())
        val directParse = start.indexOf("VodStartupEvent.DirectParseStarted(")
        assertTrue(directParse >= 0)
        assertFalse(
            "直达分支不得再补发 LookupStarted 挤占 4 行诊断",
            start.substring(0, directParse).contains("VodStartupEvent.LookupStarted("),
        )

        val buffer = VodStartupDiagnosticBuffer(maxLines = 4)
        buffer.startSession(7L)
        assertTrue(buffer.append(VodStartupEvent.DirectParseStarted(7L, 12)))
        assertEquals("正在解析第 12 集", buffer.lines().single())
        assertEquals(
            "正在解析第 12 集",
            VodStartupDiagnosticFormatter.format(VodStartupEvent.DirectParseStarted(7L, 12)),
        )
    }

    @Test
    fun `same generation replay and line switch reset the per-attempt first frame flag`() {
        val playerManager = read("src/main/java/com/livetv/android/player/PlayerManager.kt")
        val playVod = playerManager
            .substringAfter("fun playVod(")
            .substringBefore("        activeVodResolveFuture = vodResolutionExecutor.submit")
        assertTrue(playVod.contains("vodFirstMediaDataEmitted = false"))
        assertEquals(
            "每次 playVod 都必须重置单次尝试的首帧状态",
            1,
            Regex("vodFirstMediaDataEmitted = false").findAll(playVod).count(),
        )
        val switchLine = playerManager
            .substringAfter("fun switchVodLine(")
            .substringBefore("    private fun applyVodDecision(")
        assertTrue(switchLine.contains("vodFirstMediaDataEmitted = false"))
    }

    @Test
    fun `first frame fade is cancel safe and never hides a newly revealed diagnostic view`() {
        val activity = activity()
        val overlay = read("src/main/java/com/livetv/android/ui/shared/playerloading/UniversalPlayerLoadingOverlay.kt")
        val controller = read("src/main/java/com/livetv/android/ui/shared/playerloading/PlayerDiagnosticLogController.kt")
        val layout = read("src/main/res/layout/activity_vod_player.xml")
        val fade = overlay
            .substringAfter("fun fadeOutDebugLogs(")
            .substringBefore("    /** 取消淡出动画")
        assertFalse("Activity 不得另建重复诊断日志视图", activity.contains("vodStartupDiagnostics"))
        assertFalse("布局不得再保留重复诊断日志视图", layout.contains("vodStartupDiagnostics"))
        assertFalse("withEndAction 在 cancel 后仍可能把新显示的视图设为 GONE", overlay.contains("withEndAction"))
        assertTrue(fade.contains("AnimatorListenerAdapter"))
        assertTrue(fade.contains("onAnimationCancel"))
        assertTrue(fade.contains("if (cancelled) return"))
        assertTrue(overlay.contains("debugLogsView.animate().setListener(null).cancel()"))
        assertFalse("Activity 不得再自行拼装并写入起播日志", activity.contains("renderDiagnosticLines("))
        assertTrue(activity.contains("diagnosticLogs.onStartupEvent(event)"))
        assertTrue(controller.contains("target.fadeOutDebugLogs()"))
        assertTrue(controller.contains("event.generation != buffer.activeGeneration"))
        assertTrue(controller.contains("if (event.beginsNewAttempt) buffer.beginAttempt()"))
    }

    @Test
    fun `buffer diagnostics use aggregator controller and clear on ready`() {
        val activity = activity()
        val strings = read("src/main/res/values/strings.xml")
        val overlay = read("src/main/java/com/livetv/android/ui/shared/playerloading/UniversalPlayerLoadingOverlay.kt")
        val buffering = activity
            .substringAfter("Player.STATE_BUFFERING -> {")
            .substringBefore("Player.STATE_READY -> {")
        val ready = activity
            .substringAfter("Player.STATE_READY -> {")
            .substringBefore("else -> Unit")
        assertFalse("缓冲态不得写入静态占位文案", buffering.contains("setDebugLogs("))
        assertFalse("静态占位字符串应已移除", strings.contains("name=\"vod_seek_buffering_log\""))
        assertTrue(activity.contains("diagnosticLogs = PlayerDiagnosticLogController("))
        assertTrue(activity.contains("target = binding.universalLoadingOverlay"))
        assertTrue(activity.contains("override fun onLoadStarted("))
        assertTrue(activity.contains("override fun onLoadCompleted("))
        assertTrue(activity.contains("override fun onLoadCanceled("))
        assertTrue(activity.contains("override fun onLoadError("))
        assertTrue(activity.contains("override fun onVideoDecoderInitialized("))
        assertTrue(activity.contains("diagnosticLogs.onLoadStarted("))
        assertTrue(activity.contains("loadEventInfo.loadTaskId"))
        assertTrue(activity.contains("diagnosticLogs.onLoadCompleted("))
        assertTrue(activity.contains("diagnosticLogs.onLoadCanceled("))
        assertTrue(activity.contains("diagnosticLogs.onLoadError("))
        assertTrue(activity.contains("diagnosticLogs.onDecoderInitialized(decoderName, initializationDurationMs)"))
        assertTrue(activity.contains("diagnosticLogs.onSeekCommitted()"))
        assertTrue(buffering.contains("PlayerDiagnosticPlaybackState.BUFFERING"))
        assertTrue(ready.contains("PlayerDiagnosticPlaybackState.READY"))
        assertFalse(activity.contains("seekDiagnosticBuffer"))
        assertTrue(overlay.contains("override fun showDebugLogs(lines: List<VodDiagnosticLine>)"))
        assertTrue(overlay.contains("override fun clearDebugLogs()"))
    }
}
