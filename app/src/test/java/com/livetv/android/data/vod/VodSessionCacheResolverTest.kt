package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodResolvedSession
import com.livetv.android.domain.vod.VodSourceAdapter
import com.livetv.android.domain.vod.VodResolveResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A：forceRefresh 的 per-key generation 写回仲裁，纯 JVM、无网络、无 sleep。 */
class VodSessionCacheResolverTest {

    private fun episode(site: String, id: String) =
        VodEpisodeRef(site, "work", "source", id, "https://www.example.test/play/$id.html")

    private fun success(ref: VodEpisodeRef, resolvedAtMs: Long) = VodResolveResult.Success(
        VodResolvedSession(
            episodeRef = ref,
            candidates = emptyList(),
            resolvedAtMs = resolvedAtMs,
        ),
    )

    @Test
    fun `slow normal resolve cannot overwrite earlier forced refresh result`() {
        val normalEntered = CountDownLatch(1)
        val releaseNormal = CountDownLatch(1)
        val normalDone = CountDownLatch(1)
        val ref = episode("site-a", "ep-1")
        val adapter = object : VodSourceAdapter {
            override val siteKey = "site-a"
            override fun resolve(ref: VodEpisodeRef): VodResolveResult =
                resolve(ref, forceRefresh = false)
            override fun resolve(ref: VodEpisodeRef, forceRefresh: Boolean): VodResolveResult {
                if (!forceRefresh) {
                    normalEntered.countDown()
                    releaseNormal.await(5, TimeUnit.SECONDS)
                    return success(ref, resolvedAtMs = 100L)
                }
                return success(ref, resolvedAtMs = 200L)
            }
        }
        val resolver = VodSessionCacheResolver(adapter, { 1_000L }, 60_000L, 8, "stamp")

        val normalThread = Thread {
            resolver.resolve(ref, forceRefresh = false)
            normalDone.countDown()
        }.apply { start() }
        assertTrue(normalEntered.await(5, TimeUnit.SECONDS))

        val forced = resolver.resolve(ref, forceRefresh = true) as VodResolveResult.Success
        assertEquals(200L, forced.session.resolvedAtMs)

        releaseNormal.countDown()
        assertTrue(normalDone.await(5, TimeUnit.SECONDS))
        normalThread.join(5_000L)

        val cached = resolver.resolve(ref, forceRefresh = false) as VodResolveResult.Success
        assertEquals("慢普通请求不得覆盖先完成的强刷结果", 200L, cached.session.resolvedAtMs)
    }

    @Test
    fun `later concurrent forced refresh wins over an earlier slow forced refresh`() {
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val firstDone = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val ref = episode("site-a", "ep-2")
        val adapter = object : VodSourceAdapter {
            override val siteKey = "site-a"
            override fun resolve(ref: VodEpisodeRef): VodResolveResult =
                resolve(ref, forceRefresh = false)
            override fun resolve(ref: VodEpisodeRef, forceRefresh: Boolean): VodResolveResult {
                val call = calls.incrementAndGet()
                if (call == 1) {
                    firstEntered.countDown()
                    releaseFirst.await(5, TimeUnit.SECONDS)
                    return success(ref, resolvedAtMs = 100L)
                }
                return success(ref, resolvedAtMs = 200L)
            }
        }
        val resolver = VodSessionCacheResolver(adapter, { 1_000L }, 60_000L, 8, "stamp")

        val firstThread = Thread {
            resolver.resolve(ref, forceRefresh = true)
            firstDone.countDown()
        }.apply { start() }
        assertTrue(firstEntered.await(5, TimeUnit.SECONDS))

        val second = resolver.resolve(ref, forceRefresh = true) as VodResolveResult.Success
        assertEquals(200L, second.session.resolvedAtMs)

        releaseFirst.countDown()
        assertTrue(firstDone.await(5, TimeUnit.SECONDS))
        firstThread.join(5_000L)

        val cached = resolver.resolve(ref, forceRefresh = false) as VodResolveResult.Success
        assertEquals("后发强刷必须胜出", 200L, cached.session.resolvedAtMs)
    }

    @Test
    fun `force refresh of one key does not block normal writeback of another key`() {
        val key2Entered = CountDownLatch(1)
        val releaseKey2 = CountDownLatch(1)
        val key2Done = CountDownLatch(1)
        val key2Calls = AtomicInteger(0)
        val key1 = episode("site-a", "ep-1")
        val key2 = episode("site-a", "ep-2")
        val adapter = object : VodSourceAdapter {
            override val siteKey = "site-a"
            override fun resolve(ref: VodEpisodeRef): VodResolveResult =
                resolve(ref, forceRefresh = false)
            override fun resolve(ref: VodEpisodeRef, forceRefresh: Boolean): VodResolveResult {
                if (ref.episodeId == "ep-1") {
                    return success(ref, resolvedAtMs = if (forceRefresh) 200L else 100L)
                }
                key2Calls.incrementAndGet()
                key2Entered.countDown()
                releaseKey2.await(5, TimeUnit.SECONDS)
                return success(ref, resolvedAtMs = 300L)
            }
        }
        val resolver = VodSessionCacheResolver(adapter, { 1_000L }, 60_000L, 8, "stamp")

        val key2Thread = Thread {
            resolver.resolve(key2, forceRefresh = false)
            key2Done.countDown()
        }.apply { start() }
        assertTrue(key2Entered.await(5, TimeUnit.SECONDS))

        // key1 强刷不应递增全局 epoch，key2 的在途普通结果仍可写回。
        resolver.resolve(key1, forceRefresh = true)
        releaseKey2.countDown()
        assertTrue(key2Done.await(5, TimeUnit.SECONDS))
        key2Thread.join(5_000L)

        val cached = resolver.resolve(key2, forceRefresh = false) as VodResolveResult.Success
        assertEquals(300L, cached.session.resolvedAtMs)
        assertEquals("key2 应命中缓存，不得再次解析", 1, key2Calls.get())
    }
}
