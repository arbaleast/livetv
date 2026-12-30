package com.livetv.android.data.vod

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 直连全局节流器：确定性等待计算、抖动边界与并发时间槽严格递增。 */
class DirectRequestPacerTest {

    @Test
    fun `first call is immediate and subsequent calls wait jittered interval`() {
        var now = 0L
        val sleeps = ArrayList<Long>()
        val pacer = DirectRequestPacer(
            baseIntervalMs = DirectRequestPacer.BASE_INTERVAL_MS,
            nowMs = { now },
            jitterFactor = { 1.0 },
            sleepMs = { sleeps += it },
        )

        pacer.acquire()
        assertTrue("首次调用必须立即放行", sleeps.isEmpty())

        pacer.acquire()
        assertEquals(listOf(2_000L), sleeps)

        // 模拟第二个请求在其槽位被放行之后，下一次调用仍需对齐下一槽位。
        now += 2_000L
        pacer.acquire()
        assertEquals(listOf(2_000L, 2_000L), sleeps)

        // 时钟推进到第三次槽位放行时刻（now=4000）后，下一槽位为 6000，等待仍恰好一个间隔。
        now += 2_000L
        pacer.acquire()
        assertEquals(listOf(2_000L, 2_000L, 2_000L), sleeps)

        // 时钟远超下一允许槽位后，不再产生多余等待。
        now += 10_000L
        pacer.acquire()
        assertEquals(listOf(2_000L, 2_000L, 2_000L), sleeps)
    }

    @Test
    fun `jitter factor is clamped to range and nan falls back to one`() {
        fun secondWait(factor: Double): Long {
            var now = 0L
            var waited = -1L
            val pacer = DirectRequestPacer(
                nowMs = { now },
                jitterFactor = { factor },
                sleepMs = { waited = it },
            )
            pacer.acquire()
            pacer.acquire()
            return waited
        }

        assertEquals(1_600L, secondWait(0.8))
        assertEquals(2_400L, secondWait(1.2))
        assertEquals("低于下限的因子必须夹到 0.8", 1_600L, secondWait(0.1))
        assertEquals("高于上限的因子必须夹到 1.2", 2_400L, secondWait(5.0))
        assertEquals("NaN 必须回退为 1.0", 2_000L, secondWait(Double.NaN))
        assertTrue(secondWait(1.0) in 1_600L..2_400L)
    }

    @Test
    fun `concurrent acquires reserve strictly increasing slots`() {
        val threads = 8
        val base = DirectRequestPacer.BASE_INTERVAL_MS
        val waits = Collections.synchronizedList(ArrayList<Long>())
        val pacer = DirectRequestPacer(
            baseIntervalMs = base,
            nowMs = { 0L },
            jitterFactor = { 1.0 },
            sleepMs = { waits += it },
        )
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures = (1..threads).map {
                pool.submit {
                    start.await()
                    pacer.acquire()
                }
            }
            start.countDown()
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        // 首个请求槽位为 0（等待 0，不调用 sleep）；其余请求拿到严格递增且互不重复的槽位。
        val sorted = waits.sorted()
        assertEquals(threads - 1, sorted.size)
        assertEquals(
            (1 until threads).map { it.toLong() * base },
            sorted,
        )
        assertEquals(
            "时间槽不得重复",
            sorted.size,
            sorted.toSet().size,
        )
    }
}
