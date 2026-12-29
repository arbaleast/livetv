package com.livetv.android.ui.vod

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** PR1 守卫：追踪会话随 release 结束，诊断事件必须显式归因，L2 不得开启或污染 L3 会话。 */
class VodTraceSessionLifecycleGuardTest {

    private fun read(path: String) = File(path).readText(Charsets.UTF_8)

    private fun functionBlock(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("missing $signature", start >= 0)
        val lineStart = source.lastIndexOf('\n', start) + 1
        val indent = source.substring(lineStart, start)
        val next = Regex(
            "\\n" + Regex.escape(indent) + "(?:override |private |internal |public )?(?:suspend )?fun ",
        ).find(source, start + signature.length)
        return source.substring(start, next?.range?.first ?: source.length)
    }

    @Test
    fun `release ends trace session and clears coordinator session id`() {
        val coordinator = read("src/main/java/com/livetv/android/ui/vod/VodPlaybackCoordinator.kt")
        val release = functionBlock(coordinator, "fun release()")
        val recordIndex = release.indexOf("droppedReason = \"session_released\"")
        val endIndex = release.indexOf("VodTraceRecorder.endSession(traceSessionId)")
        val clearIndex = release.indexOf("traceSessionId = null")
        assertTrue(recordIndex >= 0)
        assertTrue(endIndex > recordIndex)
        assertTrue(clearIndex > endIndex)
    }

    @Test
    fun `failover and resolver diagnostics carry explicit session attribution`() {
        val failover = read("src/main/java/com/livetv/android/domain/vod/VodPlaybackFailoverController.kt")
        assertTrue(failover.contains("trace: VodTraceContext? = null"))
        assertTrue(failover.contains("recordStageE(current, cached, context.userCancelled, classified, trace)"))

        val coordinator = read("src/main/java/com/livetv/android/ui/vod/VodPlaybackCoordinator.kt")
        assertTrue(coordinator.contains("trace = currentTraceContext()"))
        assertTrue(coordinator.contains("commitObservation(VodQualityOutcome.SUCCESS, currentTraceContext())"))

        val resolver = read("src/main/java/com/livetv/android/data/vod/VodWorkCandidateResolver.kt")
        val skippedIndex = resolver.indexOf("droppedReason = \"site_skipped\"")
        assertTrue(skippedIndex >= 0)
        val skipped = resolver.substring(
            (skippedIndex - 300).coerceAtLeast(0),
            (skippedIndex + 100).coerceAtMost(resolver.length),
        )
        assertTrue(skipped.contains("sessionId = trace?.sessionId"))

        val dataSource = read("src/main/java/com/livetv/android/media/ScopedHeaderDataSourceFactory.kt")
        val dStageIndex = dataSource.indexOf("VodTraceStage.D,")
        assertTrue(dStageIndex >= 0)
        val dEvent = dataSource.substring(
            (dStageIndex - 120).coerceAtLeast(0),
            (dStageIndex + 320).coerceAtMost(dataSource.length),
        )
        assertTrue(dEvent.contains("sessionId = traceSessionId"))
        assertTrue(dEvent.contains("generation = traceGeneration"))
    }

    @Test
    fun `player manager forwards trace identity to scoped header data source`() {
        val manager = read("src/main/java/com/livetv/android/player/PlayerManager.kt")
        assertTrue(manager.contains("traceSessionId = if (isVod) vodTraceContext?.sessionId else null"))
        assertTrue(manager.contains("traceGeneration = if (isVod) vodTraceContext?.generation else null"))
    }

    @Test
    fun `L2 background checks never open an L3 trace session`() {
        val detail = read("src/main/java/com/livetv/android/ui/vod/VodDetailActivity.kt")
        val discovery = read("src/main/java/com/livetv/android/data/vod/VodDiscoveryProvider.kt")
        assertFalse(detail.contains("VodTraceRecorder.beginSession("))
        assertFalse(discovery.contains("VodTraceRecorder.beginSession("))
    }
}
