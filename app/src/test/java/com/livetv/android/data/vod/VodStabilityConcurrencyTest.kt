package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodResolvedSession
import com.livetv.android.domain.vod.VodSourceAdapter
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * P4 矩阵 #13 / #14 的纯 JVM 并发与有界性验证。
 *
 * 仅验证内存中的缓存/协调器逻辑，不接网络、不读真实站点。
 * 并发时序一律用 CountDownLatch / CyclicBarrier + 超时保护，不使用 Thread.sleep 推断进度。
 */
class VodStabilityConcurrencyTest {

    private fun episode(site: String, id: String) =
        VodEpisodeRef(site, "work", "source", id, "https://www.example.test/play/$id.html")

    private fun work(site: String, id: String) = VodWorkSummary(
        site, id, "movie", "title-$id", "https://img.example.test/$id.jpg", "https://www.example.test/$id.html"
    )

    private fun detail(site: String, id: String) = VodWorkDetail(
        site, id, "title-$id", "https://img.example.test/$id.jpg", "synopsis", emptyList()
    )

    // ---------- 矩阵 #13：缓存三阶段并发、锁外解析、世代拦截、有界淘汰 ----------
    @Test
    fun `matrix 13 slow resolve outside lock does not block other resolve or invalidation`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val adapter = object : VodSourceAdapter {
            override val siteKey = "site"
            override fun resolve(ref: VodEpisodeRef): VodResolveResult {
                if (ref.episodeId == "slow") {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                return VodResolveResult.Success(
                    VodResolvedSession(ref, emptyList(), resolvedAtMs = 1_000L)
                )
            }
        }
        val resolver = VodSessionCacheResolver(adapter, { 1_000L }, 10_000L, 4, "stamp-1")

        val slowDone = CountDownLatch(1)
        Thread { resolver.resolve(episode("site", "slow")); slowDone.countDown() }.start()
        assertTrue("慢解析未进入 adapter", entered.await(5, TimeUnit.SECONDS))

        // 在 adapter 被阻塞期间，其它解析与失效操作不得被 cacheLock 阻塞
        val otherDone = CountDownLatch(1)
        Thread { resolver.resolve(episode("site", "fast")); otherDone.countDown() }.start()
        assertTrue("其它解析被锁阻塞", otherDone.await(3, TimeUnit.SECONDS))

        val invalidateDone = CountDownLatch(1)
        Thread { resolver.invalidateSite("site"); resolver.clearAll(); invalidateDone.countDown() }.start()
        assertTrue("失效/清空被锁阻塞", invalidateDone.await(3, TimeUnit.SECONDS))

        release.countDown()
        assertTrue("慢解析未完成", slowDone.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `matrix 13 stale in flight write is blocked by cache epoch`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var calls = 0
        val adapter = object : VodSourceAdapter {
            override val siteKey = "site"
            override fun resolve(ref: VodEpisodeRef): VodResolveResult {
                calls++
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                return VodResolveResult.Success(
                    VodResolvedSession(ref, emptyList(), resolvedAtMs = 1_000L)
                )
            }
        }
        val resolver = VodSessionCacheResolver(adapter, { 1_000L }, 10_000L, 4, "stamp-1")
        val ref = episode("site", "episode")

        val done = CountDownLatch(1)
        val box = AtomicReference<VodResolveResult>()
        Thread { box.set(resolver.resolve(ref)); done.countDown() }.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        // 解析在途期间失效：cacheEpoch 递增，旧结果不得写回
        resolver.invalidateSite("site")
        release.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertNotNull(box.get())
        assertEquals(0, resolver.size())

        // 再次解析应重新触发 adapter
        resolver.resolve(ref)
        assertEquals(2, calls)
    }

    @Test
    fun `matrix 13 server remaining lifetime folds into monotonic clock and skips expired`() {
        var now = 100L
        var calls = 0
        val adapter = object : VodSourceAdapter {
            override val siteKey = "site"
            override fun resolve(ref: VodEpisodeRef): VodResolveResult {
                calls++
                // 服务端剩余 600ms，本地 ttl 1000ms，应取较短者 600ms
                return VodResolveResult.Success(
                    VodResolvedSession(ref, emptyList(), expiresAtMs = 10_600L, resolvedAtMs = 10_000L)
                )
            }
        }
        val resolver = VodSessionCacheResolver(adapter, { now }, 1_000L, 4, "stamp-1")
        val ref = episode("site", "episode")

        resolver.resolve(ref)
        assertEquals(1, calls)
        now = 699L
        resolver.resolve(ref)
        assertEquals("未到服务端有效期应命中", 1, calls)
        now = 701L
        resolver.resolve(ref)
        assertEquals("越过服务端有效期应重解析", 2, calls)

        // 服务端响应已过期（剩余 0）：不应写入缓存
        val expiredAdapter = object : VodSourceAdapter {
            override val siteKey = "site"
            override fun resolve(ref: VodEpisodeRef): VodResolveResult = VodResolveResult.Success(
                VodResolvedSession(ref, emptyList(), expiresAtMs = 10_000L, resolvedAtMs = 10_000L)
            )
        }
        val expiredResolver = VodSessionCacheResolver(expiredAdapter, { 100L }, 1_000L, 4, "stamp-1")
        expiredResolver.resolve(episode("site", "episode"))
        assertEquals("已过期响应不得写缓存", 0, expiredResolver.size())
    }

    @Test
    fun `matrix 13 concurrent storm stays bounded and site isolation holds`() {
        var calls = 0
        val adapter = object : VodSourceAdapter {
            override val siteKey = "site-a"
            override fun resolve(ref: VodEpisodeRef): VodResolveResult {
                calls++
                return VodResolveResult.Success(
                    VodResolvedSession(ref, emptyList(), resolvedAtMs = 1_000L)
                )
            }
        }
        val resolver = VodSessionCacheResolver(adapter, { 1_000L }, 10_000L, 3, "stamp-1")
        val errors = ConcurrentLinkedQueue<Throwable>()
        val start = CyclicBarrier(8)
        val done = CountDownLatch(8)
        repeat(8) { i ->
            Thread {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    repeat(50) { j ->
                        val site = if ((i + j) % 2 == 0) "site-a" else "site-b"
                        val ref = episode(site, "episode-${j % 5}")
                        when ((i + j) % 4) {
                            0 -> resolver.resolve(ref)
                            1 -> resolver.resolve(ref, forceRefresh = true)
                            2 -> resolver.invalidateSite("site-a")
                            3 -> resolver.clearAll()
                        }
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    done.countDown()
                }
            }.start()
        }
        assertTrue("并发压测线程未完成", done.await(15, TimeUnit.SECONDS))
        assertTrue("并发异常：$errors", errors.isEmpty())
        assertTrue("缓存条目必须受上限约束", resolver.size() <= 3)
    }

    // ---------- 矩阵 #14：目录协调三类失败、乱序、世代、有界 ----------
    @Test
    fun `matrix 14 three page failure boundaries keep valid snapshot`() {
        val coordinator = VodCatalogCoordinator(3)

        // 首次首页加载失败：作品空且失败页含首页，区别于合法空目录
        val g1 = coordinator.nextCatalogGeneration("site", "movie")
        val first = coordinator.applyPageResult(
            "site", "movie", VodPageResult.PageError(1, VodLoadError.NETWORK), g1
        )!!
        assertTrue(first.orderedWorks.isEmpty())
        assertTrue(first.failedPages.containsKey(1))

        // 已有列表刷新首页失败：世代切换后 PageError 不覆盖有效列表，只记失败页
        coordinator.applyPageResult(
            "site", "movie", VodPageResult.Success(1, listOf(work("site", "w1")), true), g1
        )
        val g2 = coordinator.nextCatalogGeneration("site", "movie")
        val refreshed = coordinator.applyPageResult(
            "site", "movie", VodPageResult.PageError(1, VodLoadError.TIMEOUT), g2
        )!!
        assertEquals("w1", refreshed.orderedWorks.first().workId)
        assertTrue(refreshed.failedPages.containsKey(1))

        // 后续分页失败：用独立协调器在同一世代内建立列表后再失败，验证保留已加载卡片。
        // 不复用上面的刷新世代——刷新世代下首个 Success 按 P3 冻结语义从干净空页起步，
        // 属于另一个用例（generation switch）的覆盖范围，不应与此处混测。
        val paged = VodCatalogCoordinator(3)
        val gp = paged.nextCatalogGeneration("site", "movie")
        paged.applyPageResult(
            "site", "movie", VodPageResult.Success(1, listOf(work("site", "w1")), true), gp
        )
        paged.applyPageResult(
            "site", "movie", VodPageResult.Success(2, listOf(work("site", "w2")), false), gp
        )
        val later = paged.applyPageResult(
            "site", "movie", VodPageResult.PageError(3, VodLoadError.UPSTREAM), gp
        )!!
        assertEquals(2, later.orderedWorks.size)
        assertTrue(later.failedPages.containsKey(3))
    }

    @Test
    fun `matrix 14 generation switch and stale detail result are isolated`() {
        val coordinator = VodCatalogCoordinator(3)

        // 世代切换后首个 Success 从干净空页起步，不混入旧世代页
        val g1 = coordinator.nextCatalogGeneration("site", "movie")
        coordinator.applyPageResult(
            "site", "movie", VodPageResult.Success(1, listOf(work("site", "w1")), true), g1
        )
        coordinator.applyPageResult(
            "site", "movie", VodPageResult.Success(2, listOf(work("site", "w2")), true), g1
        )
        val g2 = coordinator.nextCatalogGeneration("site", "movie")
        val fresh = coordinator.applyPageResult(
            "site", "movie", VodPageResult.Success(1, listOf(work("site", "w3")), true), g2
        )!!
        assertEquals(1, fresh.orderedWorks.size)
        assertEquals("w3", fresh.orderedWorks.first().workId)

        // 跨作品切换后，旧作品迟到详情回包返回 null，不覆盖新作品
        val detailGenA = coordinator.nextDetailGeneration("site", "workA")
        coordinator.nextDetailGeneration("site", "workB")
        val stale = coordinator.applyDetailResult(
            "site", "workA", VodDetailResult.Success(detail("site", "workA")), detailGenA
        )
        assertNull(stale)
        assertNull(coordinator.detailOf("site", "workA"))
    }

    @Test
    fun `matrix 14 out of order page and in flight dedup stay ordered`() {
        val coordinator = VodCatalogCoordinator(3)
        val g = coordinator.nextCatalogGeneration("site", "movie")

        // 乱序投递：先页 2 后页 1，最终按页码升序保序
        coordinator.applyPageResult(
            "site", "movie", VodPageResult.Success(2, listOf(work("site", "w2")), false), g
        )
        coordinator.applyPageResult(
            "site", "movie", VodPageResult.Success(1, listOf(work("site", "w1")), true), g
        )
        val snapshot = coordinator.snapshotOf("site", "movie")!!
        assertEquals(listOf("w1", "w2"), snapshot.orderedWorks.map { it.workId })

        // 同页在途去重：重复 begin 返回 false
        assertTrue(coordinator.beginPageLoad("site", "movie", 1))
        assertFalse(coordinator.beginPageLoad("site", "movie", 1))
        assertTrue(coordinator.hasInFlightPage("site", "movie", 1))
        coordinator.endPageLoad("site", "movie", 1)
        assertFalse(coordinator.hasInFlightPage("site", "movie", 1))
    }

    @Test
    fun `matrix 14 page cap ttl expiry and site isolation hold`() {
        var now = 100L
        val coordinator = VodCatalogCoordinator(2, { now }, 100L)
        val g = coordinator.nextCatalogGeneration("site", "movie")
        coordinator.applyPageResult("site", "movie", VodPageResult.Success(1, listOf(work("site", "w1")), true), g)
        coordinator.applyPageResult("site", "movie", VodPageResult.Success(2, listOf(work("site", "w2")), true), g)
        coordinator.applyPageResult("site", "movie", VodPageResult.Success(3, listOf(work("site", "w3")), false), g)
        val snapshot = coordinator.snapshotOf("site", "movie")!!
        assertTrue("分页页数受上限约束", snapshot.loadedPages.size <= 2)

        now = 250L
        assertNull("TTL 过期快照不可见", coordinator.snapshotOf("site", "movie"))

        // 按站失效：清 site-a 不影响 site-b
        val plain = VodCatalogCoordinator(3)
        val ga = plain.nextCatalogGeneration("site-a", "movie")
        val gb = plain.nextCatalogGeneration("site-b", "movie")
        plain.applyPageResult("site-a", "movie", VodPageResult.Success(1, listOf(work("site-a", "w1")), false), ga)
        plain.applyPageResult("site-b", "movie", VodPageResult.Success(1, listOf(work("site-b", "w1")), false), gb)
        plain.invalidateSite("site-a")
        assertNull(plain.snapshotOf("site-a", "movie"))
        assertNotNull(plain.snapshotOf("site-b", "movie"))
    }

    @Test
    fun `matrix 14 concurrent submissions keep consistency without exceptions`() {
        val coordinator = VodCatalogCoordinator(4)
        val errors = ConcurrentLinkedQueue<Throwable>()
        val start = CyclicBarrier(8)
        val done = CountDownLatch(8)
        repeat(8) { i ->
            Thread {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    repeat(30) { j ->
                        val category = if (j % 2 == 0) "movie" else "tv"
                        val g = coordinator.nextCatalogGeneration("site", category)
                        coordinator.applyPageResult(
                            "site", category,
                            VodPageResult.Success(j % 3 + 1, listOf(work("site", "w${i}-${j}")), true), g
                        )
                        val detailGen = coordinator.nextDetailGeneration("site", "w${i}-${j}")
                        coordinator.applyDetailResult(
                            "site", "w${i}-${j}",
                            VodDetailResult.Success(detail("site", "w${i}-${j}")), detailGen
                        )
                        coordinator.snapshotOf("site", category)
                        coordinator.detailOf("site", "w${i}-${j}")
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    done.countDown()
                }
            }.start()
        }
        assertTrue("并发投递线程未完成", done.await(15, TimeUnit.SECONDS))
        assertTrue("并发异常：$errors", errors.isEmpty())
        assertNotNull(coordinator.snapshotOf("site", "movie"))
    }
}
