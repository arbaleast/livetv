package com.livetv.android.domain.vod

import com.livetv.android.domain.logging.LogTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 三源渐进式起播规划 + 四段 TTFF 纯 JVM 单测：竞速首候选即播、后台候选只追加备用池、
 * 首源失败接力等待、全源完成且候选池耗尽才报错、切集/退出世代隔离。
 */
class VodProgressivePlaybackPlannerTest {

    private fun candidate(site: String, episodeId: String = "ep-3") = VodPlayCandidate(
        siteKey = site,
        providerId = "$site-prov",
        sourceId = "$site-src",
        episodeRef = VodEpisodeRef(site, "w-1", "$site-src", episodeId, null, "$site-prov"),
        displayName = "$site 线路",
    )

    private fun summary(
        candidates: List<VodPlayCandidate>,
        completed: Set<String> = setOf("ikanbot", "ncat22", "xingfan"),
    ) = VodWorkLookupSummary(
        candidates = candidates,
        playableIndex = VodEpisodePlayableIndex.build(emptyList(), listOf("ikanbot", "ncat22", "xingfan")),
        completedSites = completed,
        failedSites = emptySet(),
        isComplete = true,
    )

    @Test
    fun `fast site starts playback immediately and slow sites only append backup pool`() {
        val planner = VodProgressivePlaybackPlanner()
        val session = planner.beginSession(VodEpisodeKey(1, 3))
        val fast = candidate("ikanbot")
        val slow = candidate("ncat22")
        val slowest = candidate("xingfan")

        assertEquals(VodProgressiveDecision.StartPlayback(fast), planner.onCandidateReady(session, fast))
        assertEquals(VodProgressiveDecision.AppendBackup(slow), planner.onCandidateReady(session, slow))
        assertEquals(VodProgressiveDecision.AppendBackup(slowest), planner.onCandidateReady(session, slowest))
        assertEquals(fast, planner.activeCandidate())
        assertEquals(3, planner.poolSize())
        // 同一候选重复到达必须忽略，不重复追加/不重启
        assertEquals(VodProgressiveDecision.Ignored, planner.onCandidateReady(session, slow))
        assertFalse(planner.isAwaitingRelay(session))
    }

    @Test
    fun `first candidate failure waits for slow site then relays without early fatal`() {
        val planner = VodProgressivePlaybackPlanner()
        val session = planner.beginSession(VodEpisodeKey(1, 3))
        val fast = candidate("ikanbot")
        val slow = candidate("ncat22")

        assertEquals(VodProgressiveDecision.StartPlayback(fast), planner.onCandidateReady(session, fast))
        assertEquals(VodProgressiveDecision.AwaitMoreSources, planner.onPlaybackAttemptFailed(session, fast))
        assertNull(planner.activeCandidate())
        assertTrue(planner.isAwaitingRelay(session))
        assertFalse(planner.allSourcesFinished(session))

        // 慢源随后到达：立即接力起播
        assertEquals(VodProgressiveDecision.StartPlayback(slow), planner.onCandidateReady(session, slow))
        assertEquals(slow, planner.activeCandidate())
        assertTrue(planner.failedCandidateKeys().isNotEmpty())
    }

    @Test
    fun `all sites completed with exhausted pool is the only fatal point`() {
        val planner = VodProgressivePlaybackPlanner()
        val session = planner.beginSession(VodEpisodeKey(1, 3))
        val fast = candidate("ikanbot")

        assertEquals(VodProgressiveDecision.StartPlayback(fast), planner.onCandidateReady(session, fast))
        assertEquals(VodProgressiveDecision.AwaitMoreSources, planner.onPlaybackAttemptFailed(session, fast))
        // 尚未全部完成时即使当前无候选也不可报错
        assertEquals(VodProgressiveDecision.AwaitMoreSources, planner.onPlaybackAttemptFailed(session, fast))
        val decision = planner.onSourcesCompleted(session, summary(listOf(fast)))
        assertTrue(decision is VodProgressiveDecision.NoPlayableSource)
        // 终态后迟到候选全部丢弃
        assertEquals(VodProgressiveDecision.Ignored, planner.onCandidateReady(session, candidate("ncat22")))
    }

    @Test
    fun `switch episode or exit increments generation and drops stale callbacks`() {
        val planner = VodProgressivePlaybackPlanner()
        val oldSession = planner.beginSession(VodEpisodeKey(1, 3))
        val oldFirst = candidate("ikanbot")
        assertEquals(VodProgressiveDecision.StartPlayback(oldFirst), planner.onCandidateReady(oldSession, oldFirst))

        val newSession = planner.beginSession(VodEpisodeKey(1, 4))
        assertTrue(newSession > oldSession)
        assertFalse(planner.isCurrent(oldSession))
        assertTrue(planner.isCurrent(newSession))
        // 旧会话迟到的候选与完成回调都被彻底丢弃
        assertEquals(VodProgressiveDecision.Ignored, planner.onCandidateReady(oldSession, candidate("ncat22")))
        assertEquals(VodProgressiveDecision.Ignored, planner.onSourcesCompleted(oldSession, summary(emptyList())))
        assertNull(planner.activeCandidate())

        planner.cancelSession()
        assertFalse(planner.isCurrent(newSession))
        assertEquals(VodProgressiveDecision.Ignored, planner.onCandidateReady(newSession, candidate("xingfan")))
    }

    @Test
    fun `completed summary can relay unattempted candidate if sources finish while waiting`() {
        val planner = VodProgressivePlaybackPlanner()
        val session = planner.beginSession(VodEpisodeKey(1, 3))
        val fast = candidate("ikanbot")
        val slow = candidate("ncat22")
        assertEquals(VodProgressiveDecision.StartPlayback(fast), planner.onCandidateReady(session, fast))
        assertEquals(VodProgressiveDecision.AwaitMoreSources, planner.onPlaybackAttemptFailed(session, fast))
        // 完成摘要携带尚未回调的候选（例如先失败后完成竞态）：完成时立即接力，不误报无源
        val decision = planner.onSourcesCompleted(session, summary(listOf(slow)))
        assertEquals(VodProgressiveDecision.StartPlayback(slow), decision)
    }

    private class RecordingLogSink : com.livetv.android.domain.logging.LogSink {
        val info = mutableListOf<String>()
        override fun d(tag: LogTag, msg: () -> String) = Unit
        override fun i(tag: LogTag, msg: () -> String) { info += msg() }
        override fun w(tag: LogTag, throwable: Throwable?, msg: () -> String) = Unit
        override fun e(tag: LogTag, throwable: Throwable?, msg: () -> String) = Unit
    }

    @Test
    fun `ttff recorder logs four sanitized stages and never leaks urls or tokens`() {
        val sink = RecordingLogSink()
        val recorder = VodTtffRecorder(logSink = sink, clockMs = { 1_000L }, clickAtMs = 1_000L)
        recorder.onPlayerPageShown(1_100L)
        recorder.onFirstCandidate("ikanbot 线路", fromCache = false, nowMs = 1_150L)
        recorder.onMediaUrlResolved(1_250L)
        recorder.onFirstFrameRendered(1_300L)

        val snap = recorder.snapshot()
        assertEquals(100L, snap.stageAMs)
        assertEquals(150L, snap.stageBMs)
        assertEquals(100L, snap.stageCMs)
        assertEquals(50L, snap.stageDMs)
        assertEquals(300L, snap.totalMs)
        assertEquals(4, sink.info.size)
        assertTrue(sink.info[0].contains("stage=A") && sink.info[0].contains("pageShownMs=100"))
        assertTrue(sink.info[1].contains("stage=B") && sink.info[1].contains("firstCandidateMs=150"))
        assertTrue(sink.info[1].contains("source=ikanbot 线路") && sink.info[1].contains("cacheHit=false"))
        assertTrue(sink.info[2].contains("stage=C") && sink.info[2].contains("mediaResolveMs=100"))
        assertTrue(sink.info[3].contains("stage=D") && sink.info[3].contains("firstFrameMs=50"))
        assertTrue(sink.info[3].contains("totalMs=300"))
        sink.info.forEach { line ->
            assertFalse(line.contains("://"))
            assertFalse(line.contains("token", ignoreCase = true))
            assertFalse(line.contains(".com"))
        }

        val unsafeSink = RecordingLogSink()
        val unsafe = VodTtffRecorder(logSink = unsafeSink, clockMs = { 0L }, clickAtMs = 0L)
        unsafe.onFirstCandidate("https://secret.example.test/x?token=abc", fromCache = true, nowMs = 20L)
        unsafe.onFirstFrameRendered(50L)
        unsafeSink.info.forEach { line ->
            assertFalse(line.contains("secret"))
            assertFalse(line.contains("abc"))
            assertTrue(line.contains("自动线路"))
            assertTrue(line.contains("cacheHit=true"))
        }
    }

    private class NoopSurface : VodPlaybackSurface {
        var appliedTarget: String? = null
        var fatalReason: String? = null
        override fun currentPositionMs(): Long = 0L
        override fun currentDurationMs(): Long? = null
        override fun cancelPendingPreparations() = Unit
        override fun refetchCurrentSource(): Long = 1L
        override fun applyContinuity(
            action: VodTimelineContinuityAction,
            target: VodAutoSourceCandidate,
            startPositionMs: Long,
        ) { appliedTarget = target.providerId }
        override fun requireUserConfirm(reason: String) = Unit
        override fun reportFatal(reason: String) { fatalReason = reason }
    }

    @Test
    fun `failover appendCandidates merges backups without disturbing active playback ordering`() {
        val store = InMemoryVodSourceQualityStore(clockMs = { 0L })
        val surface = NoopSurface()
        val controller = VodPlaybackFailoverController(
            selector = VodAutoSourceSelector(store),
            qualityStore = store,
            surface = surface,
            clockMs = { 0L },
        )
        fun auto(site: String, display: String) = VodAutoSourceCandidate(
            siteKey = site,
            providerId = "$site-prov",
            sourceId = "$site-src",
            mediaUrl = "https://media.example.test/$site/index.m3u8",
            displayName = display,
            episodeId = "s1e3",
        )
        val first = auto("ikanbot", "优选线路")
        val backup = auto("ncat22", "高速线路")
        val third = auto("xingfan", "云播线路")
        controller.beginPlayback(first, listOf(first))
        val added = controller.appendCandidates(listOf(backup, third, backup))
        assertEquals(listOf(backup, third), added)
        assertEquals("优选线路", controller.currentStatus().currentSourceDisplayName)
        // 追加后用户换一条按原优先级顺延到新增备用源，未重启当前播放
        val decision = controller.skipCurrentCandidate()
        assertTrue(decision is VodFailoverDecision.Switched)
        assertEquals("ncat22-prov", (decision as VodFailoverDecision.Switched).targetProviderId)
        assertEquals("高速线路", controller.currentStatus().currentSourceDisplayName)
    }
}
