package com.livetv.android.data.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Wave 3 P2-6 边界补强：协调器把 forceRefresh 透传到豆瓣网关后，
 * DoubanMetadataClient 自身的 singleFlight 也必须隔离旧的在途请求。
 */
class DoubanMetadataClientForceRefreshTest {

    private class MapBackend : VodKeyValueBackend {
        private val values = HashMap<String, String?>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }
    }

    private fun store(): VodMetadataConfigStore = VodMetadataConfigStore(MapBackend()).apply {
        setDoubanTransportMode(DoubanTransportMode.DIRECT)
    }

    private class BlockingTransport : DoubanTransport {
        val subjectCalls = AtomicInteger(0)
        val searchCalls = AtomicInteger(0)
        val firstSubjectStarted = CountDownLatch(1)
        val firstSubjectGate = CountDownLatch(1)
        val firstSearchStarted = CountDownLatch(1)
        val firstSearchGate = CountDownLatch(1)

        override fun search(
            query: String,
            mediaType: DoubanMediaType,
            year: Int?,
            limit: Int,
        ): DoubanTransportResult {
            if (searchCalls.incrementAndGet() == 1) {
                firstSearchStarted.countDown()
                firstSearchGate.await(5, TimeUnit.SECONDS)
            }
            return DoubanTransportResult.SearchSuccess(emptyList())
        }

        override fun subject(
            doubanId: String,
            mediaType: DoubanMediaType,
        ): DoubanTransportResult {
            if (subjectCalls.incrementAndGet() == 1) {
                firstSubjectStarted.countDown()
                firstSubjectGate.await(5, TimeUnit.SECONDS)
                return DoubanTransportResult.TransientError()
            }
            return DoubanTransportResult.NotFound
        }
    }

    @Test
    fun `fetchByDoubanId force refresh bypasses client single flight`() {
        val transport = BlockingTransport()
        val client = DoubanMetadataClient(store(), transport)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val oldFuture = executor.submit<DoubanGatewayResult> {
                client.fetchByDoubanId(
                    doubanId = "1292052",
                    mediaType = DoubanMediaType.MOVIE,
                    forceRefresh = false,
                )
            }
            assertTrue(transport.firstSubjectStarted.await(2, TimeUnit.SECONDS))
            val forced = client.fetchByDoubanId(
                doubanId = "1292052",
                mediaType = DoubanMediaType.MOVIE,
                forceRefresh = true,
            )
            assertEquals(DoubanGatewayResult.SubjectRemoved, forced)
            assertEquals(2, transport.subjectCalls.get())
            transport.firstSubjectGate.countDown()
            oldFuture.get(3, TimeUnit.SECONDS)
        } finally {
            transport.firstSubjectGate.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `matchAndFetch force refresh bypasses client single flight`() {
        val transport = BlockingTransport()
        val client = DoubanMetadataClient(store(), transport)
        val anchor = DoubanMatchAnchor(
            workKey = "tv:force",
            mediaType = "tv",
            tmdbId = "force",
            titleZh = "强制刷新作品",
            originalTitle = null,
            year = 2024,
            imdbId = null,
            tmdbFingerprint = "fingerprint",
            matcherVersion = DoubanLinkIndex.CURRENT_MATCHER_VERSION,
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val oldFuture = executor.submit<DoubanGatewayResult> {
                client.matchAndFetch(anchor, forceRefresh = false)
            }
            assertTrue(transport.firstSearchStarted.await(2, TimeUnit.SECONDS))
            val forced = client.matchAndFetch(anchor, forceRefresh = true)
            assertEquals(DoubanGatewayResult.NotFound, forced)
            assertEquals(2, transport.searchCalls.get())
            transport.firstSearchGate.countDown()
            oldFuture.get(3, TimeUnit.SECONDS)
        } finally {
            transport.firstSearchGate.countDown()
            executor.shutdownNow()
        }
    }
}
