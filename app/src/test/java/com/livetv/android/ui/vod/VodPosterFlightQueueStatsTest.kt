package com.livetv.android.ui.vod

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class VodPosterFlightQueueStatsTest {

    @Test
    fun `queueStats reports queued and in flight flights`() {
        val executor = Executors.newFixedThreadPool(1)
        val firstStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val coordinator = VodPosterFlightCoordinator<String>(
            executor = executor,
            fetchBytes = { _, _, _ ->
                firstStarted.countDown()
                release.await(5, TimeUnit.SECONDS)
                "x".toByteArray() to 200
            },
            diskGet = { null },
            diskPut = { _, _ -> },
            diskRemove = {},
            isCoolingDown = { false },
            markCooldown = {},
            decode = { bytes, _, _ -> String(bytes) },
            memoryPut = { _, _, _ -> },
            deliver = { sub, value, source -> sub.callback(value, source) },
        )

        coordinator.submit(1L, scopeId = 10L, "k1", "https://img/a.jpg", 300, 450) { _, _ -> }
        firstStarted.await(5, TimeUnit.SECONDS)
        coordinator.submit(2L, scopeId = 10L, "k2", "https://img/b.jpg", 300, 450) { _, _ -> }

        val stats = coordinator.queueStats()
        assertEquals(1, stats.inFlight)
        assertEquals(1, stats.queued)

        release.countDown()
        executor.shutdownNow()
    }
}
