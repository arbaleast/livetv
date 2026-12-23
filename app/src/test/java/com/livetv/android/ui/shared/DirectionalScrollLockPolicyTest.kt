package com.livetv.android.ui.shared

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [DirectionalScrollLockPolicy] 纯 JVM 单元测试。
 */
class DirectionalScrollLockPolicyTest {

    @Test
    fun `explicit horizontal swipe allows ViewPager2 intercept`() {
        val lock = DirectionalScrollLockPolicy.resolveNextLock(
            current = ScrollAxisLock.UNDECIDED,
            dx = 60f,
            dy = 20f, // |dx| = 60 > 20 * 1.5 = 30
            touchSlopPx = 16f,
        )
        assertEquals(ScrollAxisLock.HORIZONTAL, lock)
    }

    @Test
    fun `vertical or slightly diagonal swipe locks to vertical even at list boundary`() {
        val vertical = DirectionalScrollLockPolicy.resolveNextLock(
            current = ScrollAxisLock.UNDECIDED,
            dx = 10f,
            dy = 50f,
            touchSlopPx = 16f,
        )
        assertEquals(ScrollAxisLock.VERTICAL, vertical)

        val diagonal = DirectionalScrollLockPolicy.resolveNextLock(
            current = ScrollAxisLock.UNDECIDED,
            dx = 30f,
            dy = 25f, // 30 <= 25 * 1.5 = 37.5 -> 不放行横滑
            touchSlopPx = 16f,
        )
        assertEquals(ScrollAxisLock.VERTICAL, diagonal)
    }

    @Test
    fun `once locked axis never flips mid-gesture`() {
        val lockedVertical = DirectionalScrollLockPolicy.resolveNextLock(
            current = ScrollAxisLock.VERTICAL,
            dx = 500f,
            dy = 0f,
            touchSlopPx = 16f,
        )
        assertEquals(ScrollAxisLock.VERTICAL, lockedVertical)

        val lockedHorizontal = DirectionalScrollLockPolicy.resolveNextLock(
            current = ScrollAxisLock.HORIZONTAL,
            dx = 0f,
            dy = 500f,
            touchSlopPx = 16f,
        )
        assertEquals(ScrollAxisLock.HORIZONTAL, lockedHorizontal)
    }
}
