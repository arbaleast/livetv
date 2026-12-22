package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodCategory
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeDraft
import com.livetv.android.domain.vod.VodEpisodeOrdering
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodResolvedSession
import com.livetv.android.domain.vod.VodSiteProfile
import com.livetv.android.domain.vod.VodSiteProfileValidator
import com.livetv.android.domain.vod.VodSourceAdapter
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2 内容模型与数据流的纯 JVM 单测（VOD 方案 B）。
 *
 * 全合成数据，域名使用保留的 `*.example.test`，不引用真实站点、抓包或第三方地址。
 */
class VodCatalogTest {

    private fun work(id: String) = VodWorkSummary(
        siteKey = "site-a",
        workId = id,
        categoryId = "movie",
        title = "Title-$id",
        posterUrl = "https://img.example.test/$id.jpg",
        detailPageUrl = "https://www.example.test/detail/$id.html",
    )

    private fun ref(episode: String) = VodEpisodeRef(
        siteKey = "site-a", workId = "w1", sourceId = "s1",
        episodeId = episode, playPageUrl = "https://www.example.test/play/w1/$episode.html",
    )

    private fun registry() = VodSiteProfileValidator.Registry(
        schemaVersions = setOf(1),
        parserVersions = setOf("v1"),
        pagingStrategies = setOf("page-n"),
        mediaUrlPolicies = setOf("media-strict"),
        headerPolicies = setOf("header-scoped"),
        imageUrlPolicies = setOf("image-redirect-check"),
        compatibleLegacySchemaVersions = setOf(0),
    )

    private fun profile(schema: Int = 1, parser: String = "v1") = VodSiteProfile(
        schemaVersion = schema,
        siteKey = "site-a",
        normalizedHost = "www.example.test",
        parserVersion = parser,
        categories = listOf(VodCategory("site-a", "movie", "电影")),
        pagingStrategyId = "page-n",
        mediaUrlPolicyId = "media-strict",
        headerPolicyId = "header-scoped",
        imageUrlPolicyId = "image-redirect-check",
    )

    // 1) 首页成功但空且有终页标记：得到空目录，hasMore=false，不报错
    @Test
    fun `first page empty with hasMore false yields empty directory`() {
        val coordinator = VodCatalogCoordinator(maxPagesPerCategory = 3)
        val generation = coordinator.nextCatalogGeneration("site-a", "movie")
        val snapshot = coordinator.applyPageResult(
            "site-a", "movie", VodPageResult.Success(page = 1, works = emptyList(), hasMore = false), generation
        )!!
        assertTrue(snapshot.orderedWorks.isEmpty())
        assertEquals(setOf(1), snapshot.loadedPages)
        assertFalse(snapshot.hasMore)
    }

    // 2) 后续页 hasMore=false 视为末页，保留已加载页绝不清空
    @Test
    fun `later last page keeps already loaded pages`() {
        val coordinator = VodCatalogCoordinator(maxPagesPerCategory = 3)
        val g = coordinator.nextCatalogGeneration("site-a", "movie")
        coordinator.applyPageResult("site-a", "movie", VodPageResult.Success(1, listOf(work("w1")), true), g)
        coordinator.applyPageResult("site-a", "movie", VodPageResult.Success(2, listOf(work("w2")), false), g)
        val snapshot = coordinator.snapshotOf("site-a", "movie")!!
        assertEquals(setOf(1, 2), snapshot.loadedPages)
        assertEquals(listOf("w1", "w2"), snapshot.orderedWorks.map { it.workId })
        assertFalse(snapshot.hasMore)
    }

    // 3) 单页失败只记 failedPages，绝不覆盖有效快照
    @Test
    fun `page error records failed page without wiping valid snapshot`() {
        val coordinator = VodCatalogCoordinator(maxPagesPerCategory = 3)
        val g = coordinator.nextCatalogGeneration("site-a", "movie")
        coordinator.applyPageResult("site-a", "movie", VodPageResult.Success(1, listOf(work("w1")), true), g)
        val snapshot = coordinator.applyPageResult(
            "site-a", "movie", VodPageResult.PageError(2, VodLoadError.NETWORK), g
        )!!
        assertEquals(listOf("w1"), snapshot.orderedWorks.map { it.workId })
        assertEquals(mapOf(2 to VodLoadError.NETWORK), snapshot.failedPages)
        assertTrue(snapshot.hasMore)
        // 该页随后成功会清除失败标记
        val retried = coordinator.applyPageResult(
            "site-a", "movie", VodPageResult.Success(2, listOf(work("w2")), false), g
        )!!
        assertTrue(retried.failedPages.isEmpty())
        assertEquals(listOf("w1", "w2"), retried.orderedWorks.map { it.workId })
    }

    // 4) L2 详情失败不覆盖既有有效详情缓存
    @Test
    fun `detail failure does not overwrite valid detail cache`() {
        val coordinator = VodCatalogCoordinator(maxPagesPerCategory = 3)
        val detail = VodWorkDetail("site-a", "w1", "Title", "https://img.example.test/w1.jpg", "简介", emptyList())
        val g1 = coordinator.nextDetailGeneration("site-a", "w1")
        coordinator.applyDetailResult("site-a", "w1", VodDetailResult.Success(detail), g1)
        assertNotNull(coordinator.detailOf("site-a", "w1"))
        val g2 = coordinator.nextDetailGeneration("site-a", "w1")
        coordinator.applyDetailResult("site-a", "w1", VodDetailResult.Failure(VodLoadError.TIMEOUT), g2)
        assertEquals(detail, coordinator.detailOf("site-a", "w1"))
    }

    // 5) 跨页去重键 siteKey+workId，保留首次出现顺序
    @Test
    fun `cross page dedup keeps first occurrence order`() {
        val coordinator = VodCatalogCoordinator(maxPagesPerCategory = 3)
        val g = coordinator.nextCatalogGeneration("site-a", "movie")
        coordinator.applyPageResult("site-a", "movie", VodPageResult.Success(1, listOf(work("w1"), work("w2")), true), g)
        coordinator.applyPageResult("site-a", "movie", VodPageResult.Success(2, listOf(work("w2"), work("w3")), false), g)
        val snapshot = coordinator.snapshotOf("site-a", "movie")!!
        assertEquals(listOf("w1", "w2", "w3"), snapshot.orderedWorks.map { it.workId })
    }

    // 6) 世代隔离：过期目录回包与过期详情回包都被丢弃
    @Test
    fun `stale generation replies are discarded`() {
        val coordinator = VodCatalogCoordinator(maxPagesPerCategory = 3)
        val g1 = coordinator.nextCatalogGeneration("site-a", "movie")
        coordinator.nextCatalogGeneration("site-a", "movie") // g2 当前
        assertNull(coordinator.applyPageResult("site-a", "movie", VodPageResult.Success(1, listOf(work("w1")), true), g1))
        assertNull(coordinator.snapshotOf("site-a", "movie"))

        val dg1 = coordinator.nextDetailGeneration("site-a", "w1")
        coordinator.nextDetailGeneration("site-a", "w1")
        val detail = VodWorkDetail("site-a", "w1", "T", "https://img.example.test/w1.jpg", "", emptyList())
        // 过期世代的 Success 仍被原样返回但不会写入缓存
        coordinator.applyDetailResult("site-a", "w1", VodDetailResult.Success(detail), dg1)
        assertNull(coordinator.detailOf("site-a", "w1"))
    }

    // 7) 版本与策略 ID 解耦：未知版本/未知策略拒绝，已知旧版本显式兼容
    @Test
    fun `schema and parser versions are validated against registry`() {
        val reg = registry()
        assertTrue(VodSiteProfileValidator.validate(profile(), reg) is VodSiteProfileValidator.Result.Accepted)
        assertTrue(VodSiteProfileValidator.validate(profile(schema = 0), reg) is VodSiteProfileValidator.Result.Accepted)
        val badSchema = VodSiteProfileValidator.validate(profile(schema = 99), reg)
        assertTrue(badSchema is VodSiteProfileValidator.Result.Rejected)
        assertTrue(VodSiteProfileValidator.validate(profile(parser = "v9"), reg) is VodSiteProfileValidator.Result.Rejected)
    }

    // 8) 剧集排序：全有键升序稳定同键保序，任一空值整批保序，实体不含 sortKey
    @Test
    fun `episode ordering uses sort keys only when all present`() {
        val a = VodEpisodeDraft("A", ref("1"), 2)
        val b = VodEpisodeDraft("B", ref("2"), 1)
        val c = VodEpisodeDraft("C", ref("3"), 2)
        assertEquals(
            listOf("B", "A", "C"),
            VodEpisodeOrdering.sorted(listOf(a, b, c)).map { it.title },
        )
        val withNull = VodEpisodeDraft("D", ref("4"), null)
        assertEquals(
            listOf("A", "B", "C", "D"),
            VodEpisodeOrdering.sorted(listOf(a, b, c, withNull)).map { it.title },
        )
        // 产出为 VodEpisode，只含 title 与 ref
        val first: VodEpisode = VodEpisodeOrdering.sorted(listOf(a, b))[0]
        assertEquals("B", first.title)
        assertEquals(ref("2"), first.ref)
    }

    // 9) 会话缓存命中/TTL 过期/forceRefresh/LRU 淘汰/按站失效
    @Test
    fun `session cache honors ttl force refresh lru and site invalidation`() {
        var now = 1_000L
        var resolveCount = 0
        val adapter = object : VodSourceAdapter {
            override val siteKey = "site-a"
            override fun resolve(ref: VodEpisodeRef): VodResolveResult {
                resolveCount++
                return VodResolveResult.Success(
                    VodResolvedSession(ref, emptyList(), resolvedAtMs = now),
                )
            }
        }
        val resolver = VodSessionCacheResolver(
            adapter, { now }, ttlMs = 100L, maxEntries = 1, policyStamp = "stamp-1",
        )
        val r1 = ref("1")
        val r2 = ref("2")

        resolver.resolve(r1)
        resolver.resolve(r1) // 命中
        assertEquals(1, resolveCount)

        now += 150L // TTL 过期
        resolver.resolve(r1)
        assertEquals(2, resolveCount)

        resolver.resolve(r1, forceRefresh = true) // 主动失效
        assertEquals(3, resolveCount)

        resolver.resolve(r2) // LRU 容量 1，淘汰 r1；本次未命中也会触发解析
        assertEquals(4, resolveCount)
        assertEquals(1, resolver.size())
        now += 5L
        resolver.resolve(r1) // r1 已被淘汰，重新解析
        assertEquals(5, resolveCount)

        resolver.invalidateSite("site-a")
        assertEquals(0, resolver.size())
    }

    // 10) 配置必填字段与四类策略 ID 校验，空 siteKey 拒绝
    @Test
    fun `profile validator rejects blank identity and unknown policies`() {
        val reg = registry()
        val blank = profile().copy(siteKey = "")
        assertTrue(VodSiteProfileValidator.validate(blank, reg) is VodSiteProfileValidator.Result.Rejected)
        val unknownPolicy = profile().copy(imageUrlPolicyId = "no-such-policy")
        assertTrue(VodSiteProfileValidator.validate(unknownPolicy, reg) is VodSiteProfileValidator.Result.Rejected)
        val blankHost = profile().copy(normalizedHost = "")
        assertTrue(VodSiteProfileValidator.validate(blankHost, reg) is VodSiteProfileValidator.Result.Rejected)
    }

    // 11) 跨站相同 workId 互不覆盖；按站失效不影响另一站点
    @Test
    fun `cross site same work id stays isolated and invalidate affects only target site`() {
        val coordinator = VodCatalogCoordinator(maxPagesPerCategory = 3)
        val gA = coordinator.nextCatalogGeneration("site-a", "movie")
        val gB = coordinator.nextCatalogGeneration("site-b", "movie")
        val a = work("w1")
        val b = work("w1").copy(siteKey = "site-b", title = "B-Title-w1")
        coordinator.applyPageResult("site-a", "movie", VodPageResult.Success(1, listOf(a), false), gA)
        coordinator.applyPageResult("site-b", "movie", VodPageResult.Success(1, listOf(b), false), gB)
        assertEquals("Title-w1", coordinator.snapshotOf("site-a", "movie")!!.orderedWorks[0].title)
        assertEquals("B-Title-w1", coordinator.snapshotOf("site-b", "movie")!!.orderedWorks[0].title)
        coordinator.invalidateSite("site-a")
        assertNull(coordinator.snapshotOf("site-a", "movie"))
        assertNotNull(coordinator.snapshotOf("site-b", "movie"))
    }

    // 12) 乱序重试页：先加第 3 页、第 2 页失败后重试成功，作品顺序按页码升序排列
    @Test
    fun `out of order retried page keeps ascending page order`() {
        val coordinator = VodCatalogCoordinator(maxPagesPerCategory = 3)
        val g = coordinator.nextCatalogGeneration("site-a", "movie")
        coordinator.applyPageResult("site-a", "movie", VodPageResult.Success(3, listOf(work("w3")), true), g)
        coordinator.applyPageResult("site-a", "movie", VodPageResult.PageError(2, VodLoadError.NETWORK), g)
        assertEquals(listOf("w3"), coordinator.snapshotOf("site-a", "movie")!!.orderedWorks.map { it.workId })
        coordinator.applyPageResult("site-a", "movie", VodPageResult.Success(2, listOf(work("w2")), false), g)
        val snapshot = coordinator.snapshotOf("site-a", "movie")!!
        assertEquals(listOf("w2", "w3"), snapshot.orderedWorks.map { it.workId })
        assertTrue(snapshot.failedPages.isEmpty())
    }

    // 13) 作品 A→B 后，A 的迟到详情回包返回 null 且不覆盖 B
    @Test
    fun `late detail reply for previous work is discarded after switching focus`() {
        val coordinator = VodCatalogCoordinator(maxPagesPerCategory = 3)
        val gA = coordinator.nextDetailGeneration("site-a", "wA")
        coordinator.nextDetailGeneration("site-a", "wB") // 焦点切到 B
        val detailB = VodWorkDetail("site-a", "wB", "B", "https://img.example.test/wB.jpg", "", emptyList())
        coordinator.applyDetailResult("site-a", "wB", VodDetailResult.Success(detailB), coordinator.currentDetailGeneration("site-a", "wB"))
        val detailA = VodWorkDetail("site-a", "wA", "A", "https://img.example.test/wA.jpg", "", emptyList())
        assertNull(coordinator.applyDetailResult("site-a", "wA", VodDetailResult.Success(detailA), gA))
        assertNull(coordinator.detailOf("site-a", "wA"))
        assertEquals(detailB, coordinator.detailOf("site-a", "wB"))
    }

    // 14) 同页在途请求去重与 TTL 过期淘汰
    @Test
    fun `in flight page dedup and ttl expiry eviction`() {
        var now = 1_000L
        val coordinator = VodCatalogCoordinator(maxPagesPerCategory = 3, clockMs = { now }, ttlMs = 100L)
        assertTrue(coordinator.beginPageLoad("site-a", "movie", 1))
        assertFalse(coordinator.beginPageLoad("site-a", "movie", 1)) // 同页重复占用被拒
        assertTrue(coordinator.hasInFlightPage("site-a", "movie", 1))
        coordinator.endPageLoad("site-a", "movie", 1)
        assertFalse(coordinator.hasInFlightPage("site-a", "movie", 1))

        val g = coordinator.nextCatalogGeneration("site-a", "movie")
        coordinator.applyPageResult("site-a", "movie", VodPageResult.Success(1, listOf(work("w1")), false), g)
        assertNotNull(coordinator.snapshotOf("site-a", "movie"))
        now += 150L // 超过 ttlMs
        assertNull(coordinator.snapshotOf("site-a", "movie")) // 过期淘汰
    }

    // 15) 会话键纳入 providerId 与策略戳；长度前缀键按站点元数据失效
    @Test
    fun `session cache key includes provider and policy stamp and invalidates by site metadata`() {
        var calls = 0
        val adapter = object : VodSourceAdapter {
            override val siteKey = "site-a"
            override fun resolve(ref: VodEpisodeRef): VodResolveResult {
                calls++
                return VodResolveResult.Success(VodResolvedSession(ref, emptyList(), resolvedAtMs = 1_000L))
            }
        }
        val base = ref("1")
        val otherProvider = base.copy(providerId = "provider-2")
        val otherSite = base.copy(siteKey = "site-b")

        val resolver = VodSessionCacheResolver(adapter, { 1_000L }, 10_000L, 8, "stamp-1")
        resolver.resolve(base)
        resolver.resolve(base) // 命中
        assertEquals(1, calls)

        resolver.resolve(otherProvider) // providerId 参与键，独立解析
        assertEquals(2, calls)
        resolver.resolve(otherSite) // 跨站独立：长度前缀键不能用 sitePrefix 匹配
        assertEquals(3, calls)
        assertEquals(3, resolver.size())

        // 另一策略戳的解析器不会复用本实例缓存；policyStamp 无静默默认值。
        val stamped = VodSessionCacheResolver(adapter, { 1_000L }, 10_000L, 8, "stamp-2")
        stamped.resolve(base)
        assertEquals(4, calls)

        resolver.invalidateSite("site-a") // 只清 site-a 两条，site-b 保留
        assertEquals(1, resolver.size())
        resolver.resolve(base)
        assertEquals(5, calls)
    }

    // 16) 不透明页游标进入目录快照，在途分页按游标去重，页码行为保持
    @Test
    fun `opaque page cursor is tracked in snapshot and dedups in flight pages`() {
        val coordinator = VodCatalogCoordinator(maxPagesPerCategory = 3)
        val g = coordinator.nextCatalogGeneration("site-a", "movie")
        val snap = coordinator.applyPageResult(
            "site-a", "movie",
            VodPageResult.Success(1, listOf(work("w1")), false, pageCursor = "cursor-1"),
            g,
        )!!
        assertEquals(setOf(1), snap.loadedPages)
        assertEquals(setOf("cursor-1"), snap.loadedCursors)

        assertTrue(coordinator.beginPageLoad("site-a", "movie", "cursor-2"))
        assertFalse(coordinator.beginPageLoad("site-a", "movie", "cursor-2"))
        assertTrue(coordinator.hasInFlightPage("site-a", "movie", "cursor-2"))
        coordinator.endPageLoad("site-a", "movie", "cursor-2")
        assertFalse(coordinator.hasInFlightPage("site-a", "movie", "cursor-2"))

        // 缺省游标退化为页码字符串，既有按页分页行为不变。
        val legacy = coordinator.applyPageResult(
            "site-a", "movie", VodPageResult.Success(2, listOf(work("w2")), false), g,
        )!!
        assertEquals(setOf("cursor-1", "2"), legacy.loadedCursors)
    }
}
