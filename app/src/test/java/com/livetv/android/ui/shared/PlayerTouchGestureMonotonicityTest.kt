package com.livetv.android.ui.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 播放器横滑寻址单调性回归纯 JVM 单测：
 * 验证慢 → 快 → 慢（速度尖峰后回落）全过程中，向右滑严格非递减、向左滑严格非递增，
 * 且超长视频（> 2 小时）无 Int 溢出或倒跳。
 */
class PlayerTouchGestureMonotonicityTest {

    @Test
    fun `rightward slow-fast-slow swipe is strictly non-decreasing`() {
        val policy = PlayerTouchGestureStateMachine(
            capabilities = PlayerGestureCapabilities.VOD,
            touchSlopPx = 8f,
            edgeExclusionPx = 24f,
        )
        val width = 1000
        val height = 500
        val durationMs = 3_600_000L // 1 hour
        policy.onDown(
            xPx = 100f,
            yPx = 250f,
            viewWidthPx = width,
            isLocked = false,
            overlayBlocking = false,
            currentPositionMs = 600_000L,
            durationMs = durationMs,
            eventTimeMs = 1_000L,
        )

        // (xPx, eventTimeMs): 慢 -> 极快尖峰 -> 极慢回落
        val steps = listOf(
            120f to 1_100L,
            140f to 1_200L,
            260f to 1_240L, // fast spike
            420f to 1_280L, // fast spike
            430f to 1_500L, // slow down
            440f to 1_800L, // very slow
            450f to 2_200L, // almost stopped, still moving right
        )
        var prevTarget = 600_000L
        for ((x, t) in steps) {
            val action = policy.onMove(x, 250f, width, height, isLocked = false, overlayBlocking = false, eventTimeMs = t)
            assertTrue(action is PlayerGestureAction.SeekPreview)
            val target = (action as PlayerGestureAction.SeekPreview).targetPositionMs
            assertTrue("向右滑不得倒退: prev=$prevTarget, target=$target at x=$x", target >= prevTarget)
            prevTarget = target
        }
        assertTrue(prevTarget > 600_000L)
    }

    @Test
    fun `leftward slow-fast-slow swipe is strictly non-increasing`() {
        val policy = PlayerTouchGestureStateMachine(
            capabilities = PlayerGestureCapabilities.VOD,
            touchSlopPx = 8f,
            edgeExclusionPx = 24f,
        )
        val width = 1000
        val height = 500
        val durationMs = 3_600_000L
        policy.onDown(
            xPx = 900f,
            yPx = 250f,
            viewWidthPx = width,
            isLocked = false,
            overlayBlocking = false,
            currentPositionMs = 1_800_000L,
            durationMs = durationMs,
            eventTimeMs = 1_000L,
        )

        val steps = listOf(
            880f to 1_100L,
            860f to 1_200L,
            720f to 1_240L,
            560f to 1_280L,
            550f to 1_500L,
            540f to 1_800L,
            530f to 2_200L,
        )
        var prevTarget = 1_800_000L
        for ((x, t) in steps) {
            val action = policy.onMove(x, 250f, width, height, isLocked = false, overlayBlocking = false, eventTimeMs = t)
            assertTrue(action is PlayerGestureAction.SeekPreview)
            val target = (action as PlayerGestureAction.SeekPreview).targetPositionMs
            assertTrue("向左滑不得反增: prev=$prevTarget, target=$target at x=$x", target <= prevTarget)
            prevTarget = target
        }
        assertTrue(prevTarget < 1_800_000L)
    }

    @Test
    fun `ultra-long video over 2 hours clamps cleanly without overflow`() {
        val policy = PlayerTouchGestureStateMachine(
            capabilities = PlayerGestureCapabilities.VOD,
            touchSlopPx = 8f,
            edgeExclusionPx = 24f,
        )
        val durationMs = 9_000_000L // 2.5 hours
        policy.onDown(
            xPx = 100f,
            yPx = 250f,
            viewWidthPx = 1000,
            isLocked = false,
            overlayBlocking = false,
            currentPositionMs = durationMs - 10_000L,
            durationMs = durationMs,
            eventTimeMs = 1_000L,
        )
        val action = policy.onMove(900f, 250f, 1000, 500, isLocked = false, overlayBlocking = false, eventTimeMs = 1_100L)
        assertTrue(action is PlayerGestureAction.SeekPreview)
        assertEquals(durationMs, (action as PlayerGestureAction.SeekPreview).targetPositionMs)
    }

    @Test
    fun `slow volume fraction upward drag is strictly non-decreasing from 0 to 100`() {
        var prevPercent = -1
        for (step in 0..60) {
            val deltaY = -step * 10f
            val fraction = com.livetv.android.util.PlayerTouchGestureMath.adjustVolumeFraction(
                currentFraction = 0f,
                deltaY = deltaY,
                viewHeightPx = 1000,
            )
            val percent = com.livetv.android.util.PlayerTouchGestureMath.toPercent(fraction)
            assertTrue("慢滑音量百分比不得倒退: prev=$prevPercent, now=$percent", percent >= prevPercent)
            prevPercent = percent
        }
        assertEquals(100, prevPercent)
    }
}
