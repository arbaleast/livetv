package com.livetv.android.ui.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VodSeekTouchPolicyTest {

    @Test
    fun bottom_edge_guard_requires_touch_slop_before_dragging() {
        val policy = VodSeekTouchPolicy(touchSlopPx = 24f, snapRadiusPx = 20f, cancelPullUpPx = 160f)
        // 落在底缘排除带：ACTION_DOWN 不立即进入拖拽
        assertEquals(
            VodSeekTouchPolicy.Action.None,
            policy.onDown(xPx = 200f, yPx = 980f, trackLeftPx = 0f, trackWidthPx = 1000f, currentPositionMs = 50_000L, durationMs = 100_000L, startedInBottomEdge = true),
        )
        assertFalse(policy.isDragging)
        // 未达 touchSlop 不拖拽
        assertEquals(VodSeekTouchPolicy.Action.None, policy.onMove(xPx = 215f, yPx = 980f, nowMs = 100L))
        assertFalse(policy.isDragging)
        // 达到 touchSlop 正式进入拖拽并触发 GRAB
        val entered = policy.onMove(xPx = 230f, yPx = 980f, nowMs = 120L) as VodSeekTouchPolicy.Action.Preview
        assertTrue(policy.isDragging)
        assertEquals(VodSeekTouchPolicy.HapticEvent.GRAB, entered.haptic)
        assertEquals(VodSeekTouchPolicy.Action.Commit(23_000L), policy.onUpOrCancel(isSystemCancel = false))
    }

    @Test
    fun origin_snap_and_pull_up_cancel_emit_cancel_without_commit() {
        val policy = VodSeekTouchPolicy(touchSlopPx = 24f, snapRadiusPx = 20f, cancelPullUpPx = 160f)
        // origin = 50% (x = 500)
        val down = policy.onDown(xPx = 600f, yPx = 500f, trackLeftPx = 0f, trackWidthPx = 1000f, currentPositionMs = 50_000L, durationMs = 100_000L, startedInBottomEdge = false)
            as VodSeekTouchPolicy.Action.Preview
        assertFalse(down.isCancelled)
        assertEquals(VodSeekTouchPolicy.HapticEvent.GRAB, down.haptic)

        // 拖回原点 ±20px 内触发磁吸取消 + SNAP_ORIGIN
        val snapped = policy.onMove(xPx = 510f, yPx = 500f, nowMs = 200L) as VodSeekTouchPolicy.Action.Preview
        assertTrue(snapped.isCancelled)
        assertEquals(50_000L, snapped.targetMs)
        assertEquals(VodSeekTouchPolicy.HapticEvent.SNAP_ORIGIN, snapped.haptic)

        // 移出原点后向上拉 >= 160px 再次触发取消
        val resumed = policy.onMove(xPx = 700f, yPx = 500f, nowMs = 300L) as VodSeekTouchPolicy.Action.Preview
        assertFalse(resumed.isCancelled)
        val pulledUp = policy.onMove(xPx = 700f, yPx = 330f, nowMs = 400L) as VodSeekTouchPolicy.Action.Preview
        assertTrue(pulledUp.isCancelled)
        assertEquals(VodSeekTouchPolicy.HapticEvent.SNAP_ORIGIN, pulledUp.haptic)

        // 取消态松手发出 Cancel(originMs)
        assertEquals(VodSeekTouchPolicy.Action.Cancel(50_000L), policy.onUpOrCancel(isSystemCancel = false))
    }

    @Test
    fun disk_cache_entry_haptic_respects_300ms_cooldown() {
        val policy = VodSeekTouchPolicy(touchSlopPx = 24f, snapRadiusPx = 10f, cancelPullUpPx = 160f, diskCacheHapticCooldownMs = 300L)
        val diskRanges = floatArrayOf(0.2f, 0.4f, 0.6f, 0.8f)
        policy.onDown(xPx = 100f, yPx = 500f, trackLeftPx = 0f, trackWidthPx = 1000f, currentPositionMs = 10_000L, durationMs = 100_000L, startedInBottomEdge = false, diskCachedRanges = diskRanges)

        // 首次跨入 [0.2, 0.4] -> 触发 ENTER_DISK_CACHE
        val enter1 = policy.onMove(xPx = 250f, yPx = 500f, nowMs = 1_000L, diskCachedRanges = diskRanges) as VodSeekTouchPolicy.Action.Preview
        assertTrue(enter1.inDiskCache)
        assertEquals(VodSeekTouchPolicy.HapticEvent.ENTER_DISK_CACHE, enter1.haptic)

        // 离开并在 200ms (< 300ms) 内跨入第二段 -> 冷却静默
        policy.onMove(xPx = 500f, yPx = 500f, nowMs = 1_100L, diskCachedRanges = diskRanges)
        val enter2 = policy.onMove(xPx = 650f, yPx = 500f, nowMs = 1_200L, diskCachedRanges = diskRanges) as VodSeekTouchPolicy.Action.Preview
        assertTrue(enter2.inDiskCache)
        assertEquals(VodSeekTouchPolicy.HapticEvent.NONE, enter2.haptic)

        // 满 300ms 冷却后再次跨入 -> 恢复触发
        policy.onMove(xPx = 500f, yPx = 500f, nowMs = 1_310L, diskCachedRanges = diskRanges)
        val enter3 = policy.onMove(xPx = 650f, yPx = 500f, nowMs = 1_350L, diskCachedRanges = diskRanges) as VodSeekTouchPolicy.Action.Preview
        assertTrue(enter3.inDiskCache)
        assertEquals(VodSeekTouchPolicy.HapticEvent.ENTER_DISK_CACHE, enter3.haptic)
    }

    @Test
    fun direct_tap_far_and_near_origin_both_commit_without_false_cancel() {
        val policy = VodSeekTouchPolicy(touchSlopPx = 24f, snapRadiusPx = 20f, cancelPullUpPx = 160f)
        // 1) 直接点击远处位置（down -> up，无 move）：必发 Commit(75_000L)
        val farDown = policy.onDown(xPx = 750f, yPx = 500f, trackLeftPx = 0f, trackWidthPx = 1000f, currentPositionMs = 20_000L, durationMs = 100_000L, startedInBottomEdge = false)
            as VodSeekTouchPolicy.Action.Preview
        assertFalse(farDown.isCancelled)
        assertEquals(75_000L, farDown.targetMs)
        assertEquals(VodSeekTouchPolicy.Action.Commit(75_000L), policy.onUpOrCancel(isSystemCancel = false))

        // 2) 直接点击距离原播放点 <= 10dp 的近处位置（origin=500, tap=510，无拖拽）：正常 Commit 不被原点磁吸误杀
        val nearDown = policy.onDown(xPx = 510f, yPx = 500f, trackLeftPx = 0f, trackWidthPx = 1000f, currentPositionMs = 50_000L, durationMs = 100_000L, startedInBottomEdge = false)
            as VodSeekTouchPolicy.Action.Preview
        assertFalse(nearDown.isCancelled)
        assertEquals(51_000L, nearDown.targetMs)
        assertEquals(VodSeekTouchPolicy.Action.Commit(51_000L), policy.onUpOrCancel(isSystemCancel = false))

        // 3) 落在底缘排除区内的纯点击（down -> up，无 move）仍被防误触拦截
        assertEquals(
            VodSeekTouchPolicy.Action.None,
            policy.onDown(xPx = 750f, yPx = 500f, trackLeftPx = 0f, trackWidthPx = 1000f, currentPositionMs = 20_000L, durationMs = 100_000L, startedInBottomEdge = true),
        )
        assertEquals(VodSeekTouchPolicy.Action.None, policy.onUpOrCancel(isSystemCancel = false))
    }
}
