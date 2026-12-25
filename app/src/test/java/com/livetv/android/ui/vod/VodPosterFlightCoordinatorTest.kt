package com.livetv.android.ui.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class VodPosterFlightCoordinatorTest {

    @Test
    fun `dual subscribers across scopes coalesce into single network fetch and single disk write`() {
        val executor = Executors.newFixedThreadPool(2)
        val fetchStarted = CountDownLatch(1)
        val releaseFetch = CountDownLatch(1)
        val delivered = CountDownLatch(2)
        val fetchCount = AtomicInteger(0)
        val diskPutCount = AtomicInteger(0)
        val sources = ArrayList<VodPosterSource>()

        val coordinator = VodPosterFlightCoordinator<String>(
            executor = executor,
            fetchBytes = { _, _, _ ->
                fetchCount.incrementAndGet()
                fetchStarted.countDown()
                releaseFetch.await(5, TimeUnit.SECONDS)
                "img-bytes".toByteArray() to 200
            },
            diskGet = { null },
            diskPut = { _, _ -> diskPutCount.incrementAndGet() },
            diskRemove = {},
            isCoolingDown = { false },
            markCooldown = {},
            decode = { bytes, tw, _ -> "${String(bytes)}@$tw" },
            memoryPut = { _, _, _ -> },
            deliver = { sub, value, source ->
                sub.callback(value, source)
            },
        )

        val c1 = coordinator.submit(1L, scopeId = 10L, "k1", "https://img/a.jpg", 300, 450) { v, s ->
            synchronized(sources) { sources.add(s) }
            assertEquals("img-bytes@300", v)
            delivered.countDown()
        }
        assertFalse(c1)
        assertTrue(fetchStarted.await(5, TimeUnit.SECONDS))

        val c2 = coordinator.submit(2L, scopeId = 20L, "k1", "https://img/a.jpg", 500, 750) { v, s ->
            synchronized(sources) { sources.add(s) }
            assertEquals("img-bytes@500", v)
            delivered.countDown()
        }
        assertTrue(c2)
        releaseFetch.countDown()

        assertTrue(delivered.await(5, TimeUnit.SECONDS))
        assertEquals(1, fetchCount.get())
        assertEquals(1, diskPutCount.get())
        assertTrue(sources.contains(VodPosterSource.NET))
        assertTrue(sources.contains(VodPosterSource.COALESCED))
        executor.shutdownNow()
    }

    @Test
    fun `cancelling one subscriber does not interrupt remaining subscriber`() {
        val executor = Executors.newFixedThreadPool(2)
        val fetchStarted = CountDownLatch(1)
        val releaseFetch = CountDownLatch(1)
        val sub2Delivered = CountDownLatch(1)
        val aborted = AtomicBoolean(false)

        val coordinator = VodPosterFlightCoordinator<String>(
            executor = executor,
            fetchBytes = { _, _, onCancelHook ->
                onCancelHook { aborted.set(true) }
                fetchStarted.countDown()
                releaseFetch.await(5, TimeUnit.SECONDS)
                "ok".toByteArray() to 200
            },
            diskGet = { null },
            diskPut = { _, _ -> },
            diskRemove = {},
            isCoolingDown = { false },
            markCooldown = {},
            decode = { bytes, _, _ -> String(bytes) },
            memoryPut = { _, _, _ -> },
            deliver = { sub, v, s -> sub.callback(v, s) },
        )

        coordinator.submit(1L, 10L, "k1", "https://img/a.jpg", 300, 450) { _, _ -> }
        assertTrue(fetchStarted.await(5, TimeUnit.SECONDS))
        coordinator.submit(2L, 20L, "k1", "https://img/a.jpg", 500, 750) { v, _ ->
            assertEquals("ok", v)
            sub2Delivered.countDown()
        }

        val cancelStats = coordinator.cancelToken(1L)
        assertEquals(0, cancelStats.totalCancelled)
        assertFalse(aborted.get())

        releaseFetch.countDown()
        assertTrue(sub2Delivered.await(5, TimeUnit.SECONDS))
        executor.shutdownNow()
    }

    @Test
    fun `cancelling all subscribers aborts connection immediately and never marks cooldown`() {
        val executor = Executors.newSingleThreadExecutor()
        val fetchStarted = CountDownLatch(1)
        val aborted = CountDownLatch(1)
        val cooldownMarked = AtomicBoolean(false)

        val coordinator = VodPosterFlightCoordinator<String>(
            executor = executor,
            fetchBytes = { _, isCancelled, onCancelHook ->
                onCancelHook { aborted.countDown() }
                fetchStarted.countDown()
                while (!isCancelled()) {
                    try {
                        Thread.sleep(50L)
                    } catch (_: InterruptedException) {
                        return@VodPosterFlightCoordinator null to -1
                    }
                }
                null to -1
            },
            diskGet = { null },
            diskPut = { _, _ -> },
            diskRemove = {},
            isCoolingDown = { false },
            markCooldown = { cooldownMarked.set(true) },
            decode = { _, _, _ -> null },
            memoryPut = { _, _, _ -> },
            deliver = { sub, v, s -> sub.callback(v, s) },
        )

        coordinator.submit(1L, 10L, "k1", "https://img/slow.jpg", 300, 450) { _, _ -> }
        assertTrue(fetchStarted.await(5, TimeUnit.SECONDS))

        val stats = coordinator.cancelToken(1L)
        assertEquals(1, stats.cancelledInFlightCount)
        assertTrue(aborted.await(5, TimeUnit.SECONDS))
        assertFalse("主动取消严禁写入失败冷却", cooldownMarked.get())
        executor.shutdownNow()
    }

    @Test
    fun `memory size bucket separates small and large poster keys`() {
        val smallBucket = VodPosterCaches.sizeBucket(200)
        val mediumBucket = VodPosterCaches.sizeBucket(360)
        val largeBucket = VodPosterCaches.sizeBucket(540)
        val autoBucket = VodPosterCaches.sizeBucket(0)

        assertNotEquals(smallBucket, largeBucket)
        assertNotEquals(mediumBucket, largeBucket)
        assertNotEquals(autoBucket, mediumBucket)
    }

    @Test
    fun `cancelScope with keepUrl preserves target flight and cancels others`() {
        val executor = Executors.newSingleThreadExecutor()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val keptDelivered = CountDownLatch(1)

        val coordinator = VodPosterFlightCoordinator<String>(
            executor = executor,
            fetchBytes = { url, _, _ ->
                if (url.endsWith("keep.jpg")) {
                    firstStarted.countDown()
                    releaseFirst.await(5, TimeUnit.SECONDS)
                }
                url.toByteArray() to 200
            },
            diskGet = { null },
            diskPut = { _, _ -> },
            diskRemove = {},
            isCoolingDown = { false },
            markCooldown = {},
            decode = { bytes, _, _ -> String(bytes) },
            memoryPut = { _, _, _ -> },
            deliver = { sub, v, s -> sub.callback(v, s) },
        )

        coordinator.submit(1L, 10L, "k_keep", "https://img/keep.jpg", 300, 450) { v, _ ->
            assertEquals("https://img/keep.jpg", v)
            keptDelivered.countDown()
        }
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
        coordinator.submit(2L, 10L, "k_drop", "https://img/drop.jpg", 300, 450) { _, _ -> }

        val stats = coordinator.cancelScope(scopeId = 10L, keepUrl = "https://img/keep.jpg")
        assertEquals(1, stats.cancelledQueuedCount)
        assertEquals(0, stats.cancelledInFlightCount)

        releaseFirst.countDown()
        assertTrue(keptDelivered.await(5, TimeUnit.SECONDS))
        executor.shutdownNow()
    }

    @Test
    fun `scenario B slow poster does not block independent text delivery and completes cleanly`() {
        val executor = Executors.newSingleThreadExecutor()
        val posterDelivered = CountDownLatch(1)
        val textStartNs = System.nanoTime()
        val textCompletedMs = (System.nanoTime() - textStartNs) / 1_000_000L

        val coordinator = VodPosterFlightCoordinator<String>(
            executor = executor,
            fetchBytes = { _, _, _ ->
                Thread.sleep(250L)
                "slow-img".toByteArray() to 200
            },
            diskGet = { null },
            diskPut = { _, _ -> },
            diskRemove = {},
            isCoolingDown = { false },
            markCooldown = {},
            decode = { bytes, _, _ -> String(bytes) },
            memoryPut = { _, _, _ -> },
            deliver = { sub, v, s -> sub.callback(v, s) },
        )

        var deliveredSource: VodPosterSource? = null
        coordinator.submit(1L, 10L, "k_slow", "https://img/slow.jpg", 400, 600) { v, s ->
            assertEquals("slow-img", v)
            deliveredSource = s
            posterDelivered.countDown()
        }
        assertTrue("文字路径不被慢图阻塞", textCompletedMs < 50L)
        assertTrue(posterDelivered.await(5, TimeUnit.SECONDS))
        assertEquals(VodPosterSource.NET, deliveredSource)
        executor.shutdownNow()
    }

    @Test
    fun `scenario C poster timeout delivers failure without poisoning cooldown`() {
        val executor = Executors.newSingleThreadExecutor()
        val delivered = CountDownLatch(1)
        val cooldownMarked = AtomicBoolean(false)

        val coordinator = VodPosterFlightCoordinator<String>(
            executor = executor,
            fetchBytes = { _, _, _ ->
                throw java.net.SocketTimeoutException("simulated read timed out")
            },
            diskGet = { null },
            diskPut = { _, _ -> },
            diskRemove = {},
            isCoolingDown = { false },
            markCooldown = { cooldownMarked.set(true) },
            decode = { _, _, _ -> null },
            memoryPut = { _, _, _ -> },
            deliver = { sub, v, s -> sub.callback(v, s) },
        )

        var resultSource: VodPosterSource? = null
        coordinator.submit(1L, 10L, "k_timeout", "https://img/timeout.jpg", 400, 600) { v, s ->
            assertEquals(null, v)
            resultSource = s
            delivered.countDown()
        }

        assertTrue(delivered.await(5, TimeUnit.SECONDS))
        assertEquals(VodPosterSource.NONE, resultSource)
        assertFalse("超时严禁误伤失败冷却表", cooldownMarked.get())
        executor.shutdownNow()
    }
}
