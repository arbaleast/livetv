package com.livetv.android.ui.vod

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 解析失败归因守卫：C trace 携带真实状态码，direct_entry 早失败不落 D 阶段 playlist。 */
class VodResolveFailureTraceWiringTest {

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
    fun `coordinator records resolve failure as C trace and skips D playlist error`() {
        val coordinator = read("src/main/java/com/livetv/android/ui/vod/VodPlaybackCoordinator.kt")
        assertTrue(coordinator.contains("playerManager.onVodResolveFailed = {"))
        assertTrue(coordinator.contains("recordResolveFailure(generation, failure, elapsedMs)"))
        assertTrue(coordinator.contains("private fun recordResolveFailure("))
        assertTrue(coordinator.contains("stage = VodTraceStage.C"))
        assertTrue(coordinator.contains("httpCode = failure.httpCodeOrNull()"))
        assertTrue(coordinator.contains("errorClass = failure.traceErrorClass()"))
        assertTrue(coordinator.contains("private fun traceSiteKey(): String? = activeEpisodeRef?.siteKey ?: entrySiteKey"))
        assertTrue(coordinator.contains("entrySiteKey = entrySite"))
        assertTrue(coordinator.contains("if (!isResolveFailure) {"))
        assertFalse(
            "D 阶段必须保留 playlist 归类逻辑，但由 isResolveFailure 门控",
            coordinator.contains("VodTraceStage.D,\n                sessionId = traceSessionId,\n                generation = generation"),
        )
    }

    @Test
    fun `player manager notifies resolve failure before dispatching fatal playback event`() {
        val manager = read("src/main/java/com/livetv/android/player/PlayerManager.kt")
        val notifyIndex = manager.indexOf("onVodResolveFailed?.invoke(startupGen, result, resolveElapsedMs)")
        val fatalIndex = manager.indexOf("dispatch(PlaybackEvent.Fatal(mapResolveError(", notifyIndex)
        assertTrue(notifyIndex > 0)
        assertTrue(fatalIndex > notifyIndex)
        assertTrue(manager.contains("var onVodResolveFailed: ((Long, VodResolveResult.Failure, Long) -> Unit)? = null"))
    }

    @Test
    fun `host wiring trace uses failure http code and refined class`() {
        val wiring = read("src/main/java/com/livetv/android/ui/vod/VodHostWiring.kt")
        assertTrue(wiring.contains("httpCode = resolved.httpCodeOrNull()"))
        assertTrue(wiring.contains("errorClass = resolved.traceErrorClass()"))
        assertFalse(wiring.contains("private fun StreamResolveError.traceErrorClass()"))
    }

    @Test
    fun `player activity delegates resolve error mapping to shared pure mapping`() {
        val player = read("src/main/java/com/livetv/android/ui/vod/VodPlayerActivity.kt")
        assertFalse(player.contains("private fun toStreamResolveError"))
        assertTrue(player.contains("toStreamResolveError(playback.error)"))
    }

    @Test
    fun `pending resolve failure is bound to generation and cleared before any D error path`() {
        val coordinator = read("src/main/java/com/livetv/android/ui/vod/VodPlaybackCoordinator.kt")
        assertTrue(coordinator.contains("private var pendingResolveFailureGeneration: Long = 0L"))
        assertFalse(coordinator.contains("pendingResolveFailure: Boolean"))

        val record = functionBlock(coordinator, "private fun recordResolveFailure(")
        assertTrue(record.contains("pendingResolveFailureGeneration = generation"))

        val errorHandler = functionBlock(coordinator, "fun handlePlaybackError(")
        assertTrue(errorHandler.contains("val pendingResolveGeneration = pendingResolveFailureGeneration"))
        assertTrue(errorHandler.contains("pendingResolveFailureGeneration = 0L"))
        assertTrue(errorHandler.contains("val isResolveFailure = pendingResolveGeneration == generation"))
        assertTrue(
            "世代判定必须先于 D 阶段记录",
            errorHandler.indexOf("val isResolveFailure = pendingResolveGeneration == generation") <
                errorHandler.indexOf("if (!isResolveFailure) {"),
        )
        assertTrue(
            "待办解析失败必须在任何分支返回前清空",
            errorHandler.indexOf("pendingResolveFailureGeneration = 0L") <
                errorHandler.indexOf("if (fatal && progressiveSessionActive && !hasRenderedFirstFrame) {"),
        )

        val transitions = listOf(
            "fun startEpisode(",
            "private fun startVodPlayback(",
            "override fun applyContinuity(",
            "fun release()",
            "fun skipCurrentLine()",
            "fun onHostStopped()",
            "private fun terminalCleanup(",
        )
        for (signature in transitions) {
            val body = functionBlock(coordinator, signature)
            assertTrue("$signature must clear pendingResolveFailureGeneration", body.contains("pendingResolveFailureGeneration = 0L"))
            assertTrue("$signature must clear entrySiteKey", body.contains("entrySiteKey = null"))
        }
    }

    @Test
    fun `playback error mapping keeps rate limit and server errors out of unsupported source`() {
        assertEquals(
            com.livetv.android.domain.stream.StreamResolveError.HTTP_RATE_LIMITED,
            toStreamResolveError(com.livetv.android.player.PlaybackError.HttpStatus(429)),
        )
        assertEquals(
            com.livetv.android.domain.stream.StreamResolveError.NETWORK_ERROR,
            toStreamResolveError(com.livetv.android.player.PlaybackError.HttpStatus(500)),
        )
        assertEquals(
            com.livetv.android.domain.stream.StreamResolveError.NETWORK_ERROR,
            toStreamResolveError(com.livetv.android.player.PlaybackError.HttpStatus(599)),
        )
        assertEquals(
            com.livetv.android.domain.stream.StreamResolveError.AUTH_UNAVAILABLE,
            toStreamResolveError(com.livetv.android.player.PlaybackError.HttpStatus(401)),
        )
        assertEquals(
            com.livetv.android.domain.stream.StreamResolveError.UNSUPPORTED_SOURCE,
            toStreamResolveError(com.livetv.android.player.PlaybackError.HttpStatus(416)),
        )
    }
}
