package com.livetv.android.ui.vod

import com.livetv.android.domain.vod.VodFailoverDecision
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * N1/N2/N3 协调器接线守卫：failover 世代、UI 终态去重、恢复重取必须保持分离。
 * 纯 JVM，只读取生产源码与纯策略 helper，不加载 Android 播放器。
 */
class VodPlaybackCoordinatorFailoverWiringTest {

    private val coordinator: String by lazy {
        File("src/main/java/com/livetv/android/ui/vod/VodPlaybackCoordinator.kt")
            .readText(Charsets.UTF_8)
    }

    private fun functionBlock(signature: String): String {
        val start = coordinator.indexOf(signature)
        assertTrue("missing $signature", start >= 0)
        val lineStart = coordinator.lastIndexOf('\n', start) + 1
        val indent = coordinator.substring(lineStart, start)
        val next = Regex(
            "\\n" + Regex.escape(indent) + "(?:override |private |internal |public )?(?:suspend )?fun ",
        ).find(coordinator, start + signature.length)
        return coordinator.substring(start, next?.range?.first ?: coordinator.length)
    }

    @Test
    fun `handlePlaybackError passes failover generation and suppresses already handled fatal`() {
        val body = functionBlock("fun handlePlaybackError(")
        assertTrue("错误上下文必须携带 failover currentGeneration", body.contains("failoverController.currentGeneration()"))
        assertTrue("必须使用独立的重取布尔标记", body.contains("alreadyRefetched = alreadyRefetchedSinceRecovery"))
        assertFalse("不得再用 refetchGeneration > 0 判断本集已重取", body.contains("alreadyRefetched = refetchGeneration > 0L"))
        assertTrue("终态已通知后不得重复派发 Fatal", body.contains("if (terminalFailure != null) return true"))
        assertTrue("必须通过决策 helper 决定是否抑制宿主 Fatal", body.contains("shouldSuppressHostFatal(decision, terminalNotified = terminalFailure != null)"))
    }

    @Test
    fun `refetch generation stays monotonic while recovery flag resets`() {
        val start = functionBlock("fun startEpisode(")
        assertTrue("新集必须重置恢复标记", start.contains("alreadyRefetchedSinceRecovery = false"))
        assertFalse("refetchGeneration 必须跨恢复单调递增，不得在 startEpisode 归零", start.contains("refetchGeneration = 0L"))

        val refetch = functionBlock("override fun refetchCurrentSource(")
        assertTrue(refetch.contains("return ++refetchGeneration"))
        assertTrue(refetch.contains("alreadyRefetchedSinceRecovery = true"))

        val playing = functionBlock("fun onPlayingChanged(\n        isPlaying: Boolean,")
        assertTrue(playing.contains("onPlaybackRecovered()"))
        assertTrue(playing.contains("alreadyRefetchedSinceRecovery = false"))
        assertTrue("恢复回调必须受当前 session 门禁保护", playing.contains("sessionPlanner.isCurrent(generation)"))
        assertTrue("恢复回调必须等新尝试已渲染首帧", playing.contains("hasRenderedFirstFrame"))

        val firstFrame = functionBlock("fun onFirstFrameRendered(")
        assertTrue(firstFrame.contains("onPlaybackRecovered()"))
        assertTrue(firstFrame.contains("alreadyRefetchedSinceRecovery = false"))
        assertTrue("首帧恢复必须受当前 session 门禁保护", firstFrame.contains("sessionPlanner.isCurrent(generation)"))
    }

    @Test
    fun `watchdog uses current failover generation and pool initialization does not reset on append`() {
        assertTrue(
            "首帧超时必须使用 failover currentGeneration",
            coordinator.contains("failoverController.onFirstFrameFailed(\n                    generation = failoverController.currentGeneration(),"),
        )
        val sync = functionBlock("private fun syncFailoverPool(")
        assertTrue(sync.contains("if (!failoverController.hasActivePlayback())"))
        assertTrue(sync.contains("appendCandidates(candidates)"))
    }

    @Test
    fun `failover decision helper suppresses only handled or notified terminal paths`() {
        assertTrue(
            VodPlaybackCoordinator.shouldSuppressHostFatal(
                VodFailoverDecision.RefetchedSameSource(42L),
                terminalNotified = false,
            ),
        )
        assertTrue(
            VodPlaybackCoordinator.shouldSuppressHostFatal(
                VodFailoverDecision.Switched("p2", com.livetv.android.domain.vod.VodTimelineContinuityAction.RESUME_AT_POSITION_WITH_NOTICE, 1L),
                terminalNotified = false,
            ),
        )
        assertTrue(
            VodPlaybackCoordinator.shouldSuppressHostFatal(
                VodFailoverDecision.RetryWithBackoff(1_000L, 1),
                terminalNotified = false,
            ),
        )
        assertTrue(
            VodPlaybackCoordinator.shouldSuppressHostFatal(
                VodFailoverDecision.KeepCurrent,
                terminalNotified = false,
            ),
        )
        assertTrue(
            "controller 已通过 surface 通知终态时不再二次派发",
            VodPlaybackCoordinator.shouldSuppressHostFatal(
                VodFailoverDecision.Failed("terminal"),
                terminalNotified = true,
            ),
        )
        assertFalse(
            "未通知终态的 Failed 交回宿主派发一次 Fatal",
            VodPlaybackCoordinator.shouldSuppressHostFatal(
                VodFailoverDecision.Failed("no_active"),
                terminalNotified = false,
            ),
        )
        assertTrue(
            VodPlaybackCoordinator.shouldSuppressHostFatal(
                VodFailoverDecision.AwaitingUserConfirm("confirm"),
                terminalNotified = true,
            ),
        )
        assertTrue(
            "过期错误必须由 failover 静默吞掉，禁止宿主误派发 Fatal",
            VodPlaybackCoordinator.shouldSuppressHostFatal(
                VodFailoverDecision.StaleGenerationIgnored(1L, 2L),
                terminalNotified = true,
            ),
        )
    }
}
