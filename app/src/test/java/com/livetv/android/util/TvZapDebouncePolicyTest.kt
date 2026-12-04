package com.livetv.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TvZapDebouncePolicy] 纯 JVM 单元测试：覆盖环绕步进、跳过不可路由频道、防抖窗口判定。
 */
class TvZapDebouncePolicyTest {

    @Test
    fun `step index wraps forward and backward at list boundaries`() {
        assertEquals(1, TvZapDebouncePolicy.stepIndex(anchorIndex = 0, direction = 1, size = 3))
        assertEquals(0, TvZapDebouncePolicy.stepIndex(anchorIndex = 2, direction = 1, size = 3))
        assertEquals(2, TvZapDebouncePolicy.stepIndex(anchorIndex = 0, direction = -1, size = 3))
        assertEquals(1, TvZapDebouncePolicy.stepIndex(anchorIndex = 2, direction = -1, size = 3))
    }

    @Test
    fun `unlocated anchor enters the list from the matching end`() {
        // 未定位（-1）时：向下从首台开始，向上从末台开始
        assertEquals(0, TvZapDebouncePolicy.stepIndex(anchorIndex = -1, direction = 1, size = 4))
        assertEquals(3, TvZapDebouncePolicy.stepIndex(anchorIndex = -1, direction = -1, size = 4))
    }

    @Test
    fun `empty list and zero direction produce no target`() {
        assertEquals(-1, TvZapDebouncePolicy.stepIndex(anchorIndex = 0, direction = 1, size = 0))
        assertNull(TvZapDebouncePolicy.resolveTargetIndex(0, 1, 0) { true })
        assertNull(TvZapDebouncePolicy.resolveTargetIndex(0, 0, 3) { true })
    }

    @Test
    fun `repeated presses walk forward from the pending target`() {
        var index = TvZapDebouncePolicy.resolveTargetIndex(0, 1, 4) { true }
        assertEquals(1, index)
        index = TvZapDebouncePolicy.resolveTargetIndex(index!!, 1, 4) { true }
        assertEquals(2, index)
        index = TvZapDebouncePolicy.resolveTargetIndex(index!!, 1, 4) { true }
        assertEquals(3, index)
    }

    @Test
    fun `unplayable channels are skipped in the press direction`() {
        // 下标 1、2 为 CCTV（TV 端不可路由），从 0 向下应直接落到 3
        val playable = setOf(0, 3, 4)
        assertEquals(
            3,
            TvZapDebouncePolicy.resolveTargetIndex(0, 1, 5) { it in playable },
        )
        assertEquals(
            4,
            TvZapDebouncePolicy.resolveTargetIndex(0, -1, 5) { it in playable },
        )
    }

    @Test
    fun `all channels unplayable yields null instead of looping forever`() {
        assertNull(TvZapDebouncePolicy.resolveTargetIndex(0, 1, 3) { false })
    }

    @Test
    fun `debounce window commits only after three hundred milliseconds`() {
        assertFalse(TvZapDebouncePolicy.shouldCommit(elapsedMs = 0))
        assertFalse(TvZapDebouncePolicy.shouldCommit(elapsedMs = 299))
        assertTrue(TvZapDebouncePolicy.shouldCommit(elapsedMs = 300))
        assertTrue(TvZapDebouncePolicy.shouldCommit(elapsedMs = 900))
    }

    @Test
    fun `remaining delay counts down to zero`() {
        assertEquals(300L, TvZapDebouncePolicy.remainingDelay(elapsedMs = 0))
        assertEquals(120L, TvZapDebouncePolicy.remainingDelay(elapsedMs = 180))
        assertEquals(0L, TvZapDebouncePolicy.remainingDelay(elapsedMs = 300))
        assertEquals(0L, TvZapDebouncePolicy.remainingDelay(elapsedMs = 5_000))
    }
}
