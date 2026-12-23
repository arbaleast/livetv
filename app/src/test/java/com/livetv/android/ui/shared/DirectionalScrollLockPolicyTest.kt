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

    @Test
    fun `touchSlop boundary stays undecided and cross-axis lock remains monotonic`() {
        assertEquals(
            ScrollAxisLock.UNDECIDED,
            DirectionalScrollLockPolicy.resolveNextLock(
                current = ScrollAxisLock.UNDECIDED,
                dx = 16f,
                dy = 0f,
                touchSlopPx = 16f,
            ),
        )
        assertEquals(
            ScrollAxisLock.HORIZONTAL,
            DirectionalScrollLockPolicy.resolveNextLock(
                current = ScrollAxisLock.UNDECIDED,
                dx = 17f,
                dy = 0f,
                touchSlopPx = 16f,
            ),
        )
        assertEquals(
            ScrollAxisLock.UNDECIDED,
            DirectionalScrollLockPolicy.resolveNextLock(
                current = ScrollAxisLock.UNDECIDED,
                dx = 12f,
                dy = 12f,
                touchSlopPx = 16f,
            ),
        )
        assertEquals(
            ScrollAxisLock.VERTICAL,
            DirectionalScrollLockPolicy.resolveNextLock(
                current = ScrollAxisLock.VERTICAL,
                dx = 90f,
                dy = -20f,
                touchSlopPx = 16f,
            ),
        )
    }

    @Test
    fun `active pointer reassignment and cancel reset gesture lock state`() {
        val gesture = DirectionalScrollLockGesture(16f)
        gesture.begin(pointerId = 0, x = 0f, y = 0f)
        assertEquals(ScrollAxisLock.HORIZONTAL, gesture.move(x = 80f, y = 10f))

        gesture.reassignPointer(pointerId = 1, x = 100f, y = 100f)
        assertEquals(1, gesture.activePointerId)
        assertEquals(ScrollAxisLock.UNDECIDED, gesture.lock)
        assertEquals(ScrollAxisLock.VERTICAL, gesture.move(x = 100f, y = 160f))

        gesture.cancel()
        assertEquals(DirectionalScrollLockGesture.NO_POINTER_ID, gesture.activePointerId)
        assertEquals(ScrollAxisLock.UNDECIDED, gesture.lock)

        gesture.begin(pointerId = 2, x = 0f, y = 0f)
        assertEquals(ScrollAxisLock.VERTICAL, gesture.move(x = 8f, y = 48f))
        assertEquals(2, gesture.activePointerId)
    }
}
