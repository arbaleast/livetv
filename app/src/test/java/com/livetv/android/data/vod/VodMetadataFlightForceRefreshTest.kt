package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodMetadata
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodSiteError
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Method
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Wave 3 P2-6：TMDB 与豆瓣 fetch 单飞都必须把 forceRefresh 维度纳入 key，
 * 且旧 flight 结束清理不得误删后启动的强制刷新 flight。
 */
class VodMetadataFlightForceRefreshTest {

    private class FakeProvider : VodDiscoveryProvider {
        val loadDetailCalls = AtomicInteger(0)
        @Volatile var onLoad: (Boolean) -> VodDiscoveryResult<VodDiscoveryDetail> = {
            VodDiscoveryResult.Failure(VodSiteError.NetworkUnavailable)
        }

        override fun isConfigured(): Boolean = true

        override fun discover(
            mediaType: String,
            page: Int,
            forceRefresh: Boolean,
            onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)?,
        ): VodDiscoveryResult<List<VodDiscoveryItem>> = failure()

        override fun discoverZhHotTv(
            forceRefresh: Boolean,
            onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)?,
        ): VodDiscoveryResult<List<VodDiscoveryItem>> = failure()

        override fun discoverTrending(
            forceRefresh: Boolean,
            onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)?,
        ): VodDiscoveryResult<List<VodDiscoveryItem>> = failure()

        override fun search(
            query: String,
            page: Int,
            forceRefresh: Boolean,
            onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)?,
        ): VodDiscoveryResult<List<VodDiscoveryItem>> = failure()

        override fun loadDetail(
            mediaType: String,
            tmdbId: String,
            forceRefresh: Boolean,
            onBackgroundRefresh: ((VodDiscoveryResult<VodDiscoveryDetail>) -> Unit)?,
        ): VodDiscoveryResult<VodDiscoveryDetail> {
            loadDetailCalls.incrementAndGet()
            return onLoad(forceRefresh)
        }

        override fun loadSeason(
            tmdbId: String,
            seasonNumber: Int,
            forceRefresh: Boolean,
            onBackgroundRefresh: ((VodDiscoveryResult<VodSeason>) -> Unit)?,
        ): VodDiscoveryResult<VodSeason> = failure()

        override fun peekDetailCache(
            mediaType: String,
            tmdbId: String,
        ): VodDiscoveryResult<VodDiscoveryDetail>? = null

        private fun <T> failure(): VodDiscoveryResult<T> =
            VodDiscoveryResult.Failure(VodSiteError.NetworkUnavailable)
    }

    private fun detail(id: String, title: String): VodDiscoveryResult<VodDiscoveryDetail> =
        VodDiscoveryResult.Success(
            VodDiscoveryDetail(
                canonicalId = "tmdb:tv:$id",
                mediaType = "tv",
                metadata = VodMetadata(
                    titleZh = title,
                    originalTitle = null,
                    posterUrl = null,
                    backdropUrl = null,
                    releaseDate = null,
                    region = null,
                    castAndCrew = emptyList(),
                    synopsis = null,
                    tmdbRating = null,
                    doubanRating = null,
                ),
                tmdbId = id,
            ),
        )

    @Suppress("UNCHECKED_CAST")
    private fun invokeLoadDetail(
        coordinator: VodMetadataCoordinator,
        id: String,
        forceRefresh: Boolean,
    ): Deferred<VodDiscoveryResult<VodDiscoveryDetail>> {
        val method = VodMetadataCoordinator::class.java.getDeclaredMethod(
            "loadDetailDeferred",
            String::class.java,
            String::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        return method.invoke(coordinator, "tv", id, forceRefresh)
            as Deferred<VodDiscoveryResult<VodDiscoveryDetail>>
    }

    @Suppress("UNCHECKED_CAST")
    private fun invokeDoubanFetch(
        coordinator: VodMetadataCoordinator,
        key: String,
        forceRefresh: Boolean,
        block: () -> DoubanGatewayResult,
    ): Deferred<DoubanGatewayResult> {
        val sideEffect: (DoubanGatewayResult) -> Unit = {}
        val method: Method = VodMetadataCoordinator::class.java.getDeclaredMethod(
            "doubanFetchDeferred",
            String::class.java,
            Boolean::class.javaPrimitiveType,
            Class.forName("kotlin.jvm.functions.Function1"),
            Class.forName("kotlin.jvm.functions.Function0"),
        ).apply { isAccessible = true }
        return method.invoke(coordinator, key, forceRefresh, sideEffect, block)
            as Deferred<DoubanGatewayResult>
    }

    private fun privateMap(coordinator: VodMetadataCoordinator, name: String): Map<*, *> {
        val field = VodMetadataCoordinator::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(coordinator) as Map<*, *>
    }

    @Test
    fun `tmdb force refresh bypasses blocked non force flight`() {
        val provider = FakeProvider()
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        provider.onLoad = { forceRefresh ->
            if (!forceRefresh) {
                started.countDown()
                gate.await(5, TimeUnit.SECONDS)
                detail("100", "旧结果")
            } else {
                detail("100", "强制刷新结果")
            }
        }
        val coordinator = VodMetadataCoordinator(provider)
        try {
            val oldFlight = invokeLoadDetail(coordinator, "100", forceRefresh = false)
            assertTrue(started.await(2, TimeUnit.SECONDS))
            val forceFlight = invokeLoadDetail(coordinator, "100", forceRefresh = true)
            val forced = runBlocking { withTimeout(2_000) { forceFlight.await() } }
            assertEquals("强制刷新结果", (forced as VodDiscoveryResult.Success).data.metadata.titleZh)
            assertEquals(2, provider.loadDetailCalls.get())
            gate.countDown()
            runBlocking { withTimeout(2_000) { oldFlight.await() } }
        } finally {
            gate.countDown()
        }
    }

    @Test
    fun `tmdb old flight completion does not remove in flight force flight and new force joins it`() {
        val provider = FakeProvider()
        val oldStarted = CountDownLatch(1)
        val oldGate = CountDownLatch(1)
        val forceStarted = CountDownLatch(1)
        val forceGate = CountDownLatch(1)
        val forceCalls = AtomicInteger(0)
        provider.onLoad = { forceRefresh ->
            if (!forceRefresh) {
                oldStarted.countDown()
                oldGate.await(5, TimeUnit.SECONDS)
                detail("100", "旧结果")
            } else {
                if (forceCalls.getAndIncrement() == 0) {
                    forceStarted.countDown()
                    forceGate.await(5, TimeUnit.SECONDS)
                }
                detail("100", "强制结果")
            }
        }
        val coordinator = VodMetadataCoordinator(provider)
        try {
            val oldFlight = invokeLoadDetail(coordinator, "100", forceRefresh = false)
            assertTrue(oldStarted.await(2, TimeUnit.SECONDS))
            val forceFlight = invokeLoadDetail(coordinator, "100", forceRefresh = true)
            assertTrue(forceStarted.await(2, TimeUnit.SECONDS))

            oldGate.countDown()
            runBlocking { withTimeout(2_000) { oldFlight.await() } }
            val flights = privateMap(coordinator, "tmdbFlights")
            assertTrue("force flight must remain in map: ${flights.keys}", flights.containsKey("tv:100|force"))

            val thirdForce = invokeLoadDetail(coordinator, "100", forceRefresh = true)
            assertSame("并发 forceRefresh 应复用同一强制 flight", forceFlight, thirdForce)
            assertEquals(2, provider.loadDetailCalls.get())
            forceGate.countDown()
            runBlocking { withTimeout(2_000) { forceFlight.await() } }
            assertEquals(2, provider.loadDetailCalls.get())
        } finally {
            oldGate.countDown()
            forceGate.countDown()
        }
    }

    @Test
    fun `douban fetch force refresh bypasses blocked non force flight and preserves new flight`() {
        val provider = FakeProvider()
        val coordinator = VodMetadataCoordinator(provider)
        val oldStarted = CountDownLatch(1)
        val oldGate = CountDownLatch(1)
        val forceStarted = CountDownLatch(1)
        val forceGate = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val block: () -> DoubanGatewayResult = {
            when (calls.incrementAndGet()) {
                1 -> {
                    oldStarted.countDown()
                    oldGate.await(5, TimeUnit.SECONDS)
                    DoubanGatewayResult.TransientFailure
                }
                2 -> {
                    forceStarted.countDown()
                    forceGate.await(5, TimeUnit.SECONDS)
                    DoubanGatewayResult.NotFound
                }
                else -> DoubanGatewayResult.Disabled
            }
        }
        try {
            val oldFlight = invokeDoubanFetch(coordinator, "fetch:d1", forceRefresh = false, block = block)
            assertTrue(oldStarted.await(2, TimeUnit.SECONDS))
            val forceFlight = invokeDoubanFetch(coordinator, "fetch:d1", forceRefresh = true, block = block)
            assertTrue(forceStarted.await(2, TimeUnit.SECONDS))
            assertEquals(2, calls.get())

            oldGate.countDown()
            runBlocking { withTimeout(2_000) { oldFlight.await() } }
            val flights = privateMap(coordinator, "doubanFlights")
            assertTrue("force flight must remain in map: ${flights.keys}", flights.containsKey("fetch:d1|force"))

            val thirdForce = invokeDoubanFetch(coordinator, "fetch:d1", forceRefresh = true, block = block)
            assertSame("并发 forceRefresh 应复用同一强制 flight", forceFlight, thirdForce)
            assertEquals(2, calls.get())
            forceGate.countDown()
            val forced = runBlocking { withTimeout(2_000) { forceFlight.await() } }
            assertEquals(DoubanGatewayResult.NotFound, forced)
        } finally {
            oldGate.countDown()
            forceGate.countDown()
        }
    }

    @Test
    fun `coordinator passes force refresh into douban gateway calls`() {
        val source = File("src/main/java/com/livetv/android/data/vod/VodMetadataCoordinator.kt")
            .readText(Charsets.UTF_8)
        assertTrue(source.contains("forceRefresh = request.forceRefresh"))
        assertTrue(source.contains("forceRefresh = run.request.forceRefresh"))
        assertTrue(source.contains("doubanGateway.matchAndFetch(anchor, forceRefresh = run.request.forceRefresh)"))
    }
}
