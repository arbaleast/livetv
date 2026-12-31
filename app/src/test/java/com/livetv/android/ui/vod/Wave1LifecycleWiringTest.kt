package com.livetv.android.ui.vod

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Wave 1 生命周期收口守卫：确保纯策略类真正接入 UI/协调器/播放器调用链，
 * 而不只是新增了未被引用的测试友好函数。
 */
class Wave1LifecycleWiringTest {

    private fun read(path: String): String = File(path).readText(Charsets.UTF_8)

    @Test
    fun `mobile EPG stale generation is dropped before Chrome binding`() {
        val mobile = read("src/main/java/com/livetv/android/ui/mobile/MobileNativePlayerActivity.kt")
        val start = mobile.indexOf("private fun refreshProgramInfo")
        val end = mobile.indexOf("// ---------------- 触控状态渲染", start)
        assertTrue("refreshProgramInfo 区块必须存在", start > 0 && end > start)
        val block = mobile.substring(start, end)
        assertTrue(block.contains("if (barGeneration != epgBarGeneration) return"))
        assertTrue(block.contains("generationCurrent = true"))
        assertTrue(!block.contains("generationCurrent = barGeneration == epgBarGeneration"))

        val chrome = read("src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt")
        val bindStart = chrome.indexOf("fun bindEpgGuide(")
        val bindEnd = chrome.indexOf("/** 应用前后台切换", bindStart)
        val bindBlock = chrome.substring(bindStart, bindEnd)
        assertTrue(bindBlock.contains("CctvEpgPresentation.applyGuideBinding"))
        assertTrue(bindBlock.contains("if (updated === current) return"))
    }

    @Test
    fun `vod player activity gates rendering and progress by foreground lifecycle`() {
        val source = read("src/main/java/com/livetv/android/ui/vod/VodPlayerActivity.kt")
        val onStartStart = source.indexOf("override fun onStart()")
        val onPauseStart = source.indexOf("override fun onPause()", onStartStart)
        val onStartBlock = source.substring(onStartStart, onPauseStart)
        assertTrue(onStartBlock.contains("hostForeground = true"))
        assertTrue(onStartBlock.contains("coordinator.onHostStarted()"))
        assertTrue(!onStartBlock.contains("startProgressLoop()"))

        val onStopStart = source.indexOf("override fun onStop()")
        val onStopEnd = source.indexOf("private fun handleStartupEvent", onStopStart)
        val onStopBlock = source.substring(onStopStart, onStopEnd)
        assertTrue(onStopBlock.contains("VodHostLifecyclePolicy.shouldRunBackgroundStop"))
        assertTrue(onStopBlock.contains("hostForeground = false"))
        assertTrue(!onStopBlock.contains("progressJob?.cancel()"))
        assertTrue(onStopBlock.contains("coordinator.onHostStopped()"))

        val renderStart = source.indexOf("private fun render()")
        val renderBlock = source.substring(renderStart, renderStart + 700)
        assertTrue(renderBlock.contains("VodHostLifecyclePolicy.shouldRender"))

        assertTrue(source.contains("registerProgressLoop()"))
        assertTrue(source.contains("VodProgressLoop.start("))
        assertTrue(source.contains("onStarted = { render() }"))
        val loop = read("src/main/java/com/livetv/android/ui/vod/VodProgressLoop.kt")
        assertTrue(loop.contains("lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED)"))
        assertTrue(loop.contains("onStarted()"))
        assertTrue(loop.contains("while (isActive)"))
        assertTrue(!loop.contains("shouldRunProgressTicks"))
        assertTrue(!loop.contains("break"))
    }

    @Test
    fun `vod coordinator and player manager expose symmetrical background resume`() {
        val coordinator = read("src/main/java/com/livetv/android/ui/vod/VodPlaybackCoordinator.kt")
        assertTrue(coordinator.contains("playerManager.onVodHostStopped()"))
        assertTrue(coordinator.contains("playerManager.onVodHostStarted("))
        assertTrue(coordinator.contains("VodHostLifecyclePolicy.shouldInterruptMetadataLookup"))
        assertTrue(coordinator.contains("VodHostLifecyclePolicy.decideForegroundResume"))
        assertTrue(coordinator.contains("VodHostLifecyclePolicy.shouldAcceptPreparationOutcome"))
        assertTrue(coordinator.contains("clearInterruptedLookupState()"))
        assertTrue(coordinator.contains("activePreparationToken === preparationToken"))

        val manager = read("src/main/java/com/livetv/android/player/PlayerManager.kt")
        assertTrue(manager.contains("VodBackgroundPlaybackGate"))
        assertTrue(manager.contains("fun onVodHostStopped()"))
        assertTrue(manager.contains("fun onVodHostStarted(resumePreparedPlayback: Boolean = true): Boolean"))
        assertTrue(manager.contains("vodBackgroundGate.deferPrepare("))
        assertTrue(manager.contains("if (!vodBackgroundGate.isForeground())"))
        assertTrue(manager.contains("vodBackgroundGate.reset()"))
    }
}
