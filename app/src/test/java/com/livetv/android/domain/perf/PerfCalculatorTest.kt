package com.livetv.android.domain.perf

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 指标计算口径纯 JVM 单测：单调时钟钳制与二次缓冲归集。
 */
class PerfCalculatorTest {

    @Test
    fun `non negative delta clamps clock rollback and tilt`() {
        assertEquals(500L, PerfCalculator.nonNegativeDelta(1000L, 1500L))
        assertEquals("时钟回拨须钳制为 0", 0L, PerfCalculator.nonNegativeDelta(1500L, 1000L))
        assertEquals(0L, PerfCalculator.nonNegativeDelta(1000L, 1000L))
    }

    @Test
    fun `first start buffering before first frame is not rebuffer`() {
        val events = listOf(
            BufferingEvent(BufferingEvent.Kind.BUFFERING_START, 100L),
            BufferingEvent(BufferingEvent.Kind.PLAYING, 200L),
            BufferingEvent(BufferingEvent.Kind.FIRST_FRAME, 300L),
            BufferingEvent(BufferingEvent.Kind.BUFFERING_START, 400L),
            BufferingEvent(BufferingEvent.Kind.PLAYING, 500L),
        )
        val result = PerfCalculator.rebuffer(events)
        assertEquals("只计首帧后的真实二次缓冲", 1L, result.count.toLong())
        assertEquals(100L, result.totalMs)
    }

    @Test
    fun `user initiated pause is excluded from rebuffer`() {
        val events = listOf(
            BufferingEvent(BufferingEvent.Kind.FIRST_FRAME, 100L),
            BufferingEvent(BufferingEvent.Kind.BUFFERING_START, 200L, userInitiated = true),
            BufferingEvent(BufferingEvent.Kind.PLAYING, 300L),
            BufferingEvent(BufferingEvent.Kind.BUFFERING_START, 400L),
            BufferingEvent(BufferingEvent.Kind.PLAYING, 520L),
        )
        val result = PerfCalculator.rebuffer(events)
        assertEquals("主动暂停不计，只有网络抖动缓冲计入", 1L, result.count.toLong())
        assertEquals(120L, result.totalMs)
    }

    @Test
    fun `dangling buffering without recovery is not counted`() {
        val events = listOf(
            BufferingEvent(BufferingEvent.Kind.FIRST_FRAME, 100L),
            BufferingEvent(BufferingEvent.Kind.BUFFERING_START, 200L),
        )
        val result = PerfCalculator.rebuffer(events)
        assertEquals(0, result.count)
        assertEquals(0L, result.totalMs)
    }

    @Test
    fun `multiple rebuffer windows are accumulated`() {
        val events = listOf(
            BufferingEvent(BufferingEvent.Kind.FIRST_FRAME, 100L),
            BufferingEvent(BufferingEvent.Kind.BUFFERING_START, 200L),
            BufferingEvent(BufferingEvent.Kind.PLAYING, 350L),
            BufferingEvent(BufferingEvent.Kind.BUFFERING_START, 500L),
            BufferingEvent(BufferingEvent.Kind.PLAYING, 560L),
        )
        val result = PerfCalculator.rebuffer(events)
        assertEquals(2, result.count)
        assertEquals(210L, result.totalMs)
    }
}
