package com.livetv.android.ui.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * VOD 进度条拖拽与松手乐观保持窗口（纯 JVM 状态机）单测：
 * 覆盖拖拽抑制、旧进度不回弹、追平/超时解锁、新拖拽/重置清除与控制器复位接线。
 */
class MobilePlayerVodSeekStateTest {

    @Test
    fun `dragging suppresses every player report`() {
        val state = MobilePlayerVodSeekState()
        assertTrue(state.shouldApplyReportedPosition(10_000L, 0L))

        state.beginUserSeek()
        assertTrue(state.userSeeking)
        assertFalse(state.shouldApplyReportedPosition(10_000L, 100L))
        assertFalse(state.shouldApplyReportedPosition(90_000L, 200L))
    }

    @Test
    fun `optimistic hold rejects stale progress then releases when caught up`() {
        val state = MobilePlayerVodSeekState()
        state.beginUserSeek()
        state.endUserSeek(targetMs = 60_000L, nowMs = 1_000L)
        assertFalse(state.userSeeking)

        // 松手前旧进度（12s）在窗口内不得回写
        assertFalse(state.shouldApplyReportedPosition(12_000L, 1_100L))
        assertEquals(60_000L, state.holdTargetOrNull(1_100L))

        // 进入目标 ±1500ms 容差即解除窗口
        assertTrue(state.shouldApplyReportedPosition(59_000L, 1_200L))
        assertTrue(state.shouldApplyReportedPosition(12_000L, 1_300L))
    }

    @Test
    fun `optimistic hold releases after timeout without catch up`() {
        val state = MobilePlayerVodSeekState()
        state.endUserSeek(targetMs = 60_000L, nowMs = 1_000L)

        assertFalse(state.shouldApplyReportedPosition(12_000L, 2_499L))
        assertNull(state.holdTargetOrNull(2_500L))
        assertTrue(state.shouldApplyReportedPosition(12_000L, 2_500L))
        assertNull(state.holdTargetOrNull(2_600L))
    }

    @Test
    fun `new drag and reset clear optimistic hold`() {
        val state = MobilePlayerVodSeekState()
        state.endUserSeek(60_000L, 1_000L)

        state.beginUserSeek()
        assertTrue(state.userSeeking)
        assertNull(state.holdTargetOrNull(1_100L))
        assertFalse(state.shouldApplyReportedPosition(12_000L, 1_100L))

        state.reset()
        assertFalse(state.userSeeking)
        assertTrue(state.shouldApplyReportedPosition(12_000L, 1_200L))
    }

    @Test
    fun `controller resets seek state on fade hide lock dismiss reset and release`() {
        val source = File("src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt")
            .readText(Charsets.UTF_8)
        assertTrue(source.contains("private fun abortVodSeeking()"))
        assertTrue(source.contains("if (view === binding.chromeVodSeekPanel) abortVodSeeking()"))
        assertFalse("不得回退到无法兜底复位的独立布尔标志", source.contains("vodSeekingByUser"))

        val fadeBlock = source
            .substringAfter("private fun fadeOutToGone(")
            .substringBefore("private fun setupPillTouchTargets(")
        assertTrue("淡出开始与结束都要复位拖拽状态", fadeBlock.contains("abortVodSeeking()"))

        val releaseBlock = source.substringAfter("fun release()").substringBefore("companion object")
        assertTrue("release 必须复位拖拽状态", releaseBlock.contains("abortVodSeeking()"))

        val dismissBlock = source
            .substringAfter("fun dismissAllImmediately()")
            .substringBefore("fun setCatalog(")
        assertTrue("dismissAllImmediately 必须复位拖拽状态", dismissBlock.contains("abortVodSeeking()"))

        val progressBlock = source
            .substringAfter("fun setVodProgress(")
            .substringBefore("private fun ensureVodSeekCanStart")
        assertTrue("未知时长/重置进度必须复位拖拽状态", progressBlock.contains("abortVodSeeking()"))

        val lockBlock = source
            .substringAfter("if (next.isScreenLocked) {")
            .substringBefore("hideEpgGuideViews")
        assertTrue("锁屏必须复位拖拽状态", lockBlock.contains("abortVodSeeking()"))
    }
}
