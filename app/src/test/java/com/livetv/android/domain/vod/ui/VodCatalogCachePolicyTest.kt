package com.livetv.android.domain.vod.ui

import com.livetv.android.data.vod.VodCatalogCoordinator
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodWorkSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** L1 缓存进入策略、内存 TTL、世代隔离与 L2 海报回写：纯 JVM，合成数据。 */
class VodCatalogCachePolicyTest {

    private fun work(id: String, poster: String = "https://img.example.test/$id.jpg") = VodWorkSummary(
        siteKey = "site", workId = id, categoryId = "tv", title = "T$id",
        posterUrl = poster, detailPageUrl = "https://www.example.test/detail/$id.html",
    )

    @Test
    fun `entry plan prefers memory then snapshot and force always refreshes`() {
        assertEquals(
            VodCatalogCachePolicy.EntryPlan.USE_MEMORY,
            VodCatalogCachePolicy.entryPlan(memoryFresh = true, forceRefresh = false),
        )
        assertEquals(
            VodCatalogCachePolicy.EntryPlan.SNAPSHOT_THEN_REFRESH,
            VodCatalogCachePolicy.entryPlan(memoryFresh = false, forceRefresh = false),
        )
        assertEquals(
            VodCatalogCachePolicy.EntryPlan.REFRESH_ONLY,
            VodCatalogCachePolicy.entryPlan(memoryFresh = true, forceRefresh = true),
        )
        assertTrue(VodCatalogCachePolicy.isMemoryFresh(setOf(1, 2)))
        assertFalse(VodCatalogCachePolicy.isMemoryFresh(setOf(2)))
        assertFalse(VodCatalogCachePolicy.isMemoryFresh(null))
    }

    @Test
    fun `memory ttl of five minutes expires the snapshot`() {
        var now = 0L
        val c = VodCatalogCoordinator(maxPagesPerCategory = 3, clockMs = { now }, ttlMs = 300_000L)
        val g = c.nextCatalogGeneration("site", "tv")
        c.applyPageResult("site", "tv", VodPageResult.Success(1, listOf(work("1")), true), g)
        now = 299_999
        assertNotNull(c.snapshotOf("site", "tv"))
        now = 300_000
        assertNull(c.snapshotOf("site", "tv"))
    }

    @Test
    fun `refresh generation overrides a seeded snapshot and stale reply is dropped`() {
        val c = VodCatalogCoordinator(maxPagesPerCategory = 3)
        val seedGen = c.nextCatalogGeneration("site", "tv")
        c.applyPageResult("site", "tv", VodPageResult.Success(1, listOf(work("old")), true), seedGen)
        val refreshGen = c.nextCatalogGeneration("site", "tv")
        // 旧世代迟到回包被丢弃，不改变当前快照。
        assertNull(c.applyPageResult("site", "tv", VodPageResult.Success(1, listOf(work("late")), true), seedGen))
        val fresh = c.applyPageResult("site", "tv", VodPageResult.Success(1, listOf(work("new")), false), refreshGen)
        assertEquals(listOf("new"), fresh!!.orderedWorks.map { it.workId })
    }

    @Test
    fun `refresh failure keeps seeded snapshot content`() {
        val c = VodCatalogCoordinator(maxPagesPerCategory = 3)
        val seedGen = c.nextCatalogGeneration("site", "tv")
        c.applyPageResult("site", "tv", VodPageResult.Success(1, listOf(work("1")), true), seedGen)
        val refreshGen = c.nextCatalogGeneration("site", "tv")
        c.applyPageResult(
            "site", "tv",
            VodPageResult.PageError(1, com.livetv.android.domain.vod.VodLoadError.NETWORK), refreshGen,
        )
        assertEquals(listOf("1"), c.snapshotOf("site", "tv")!!.orderedWorks.map { it.workId })
    }

    @Test
    fun `detail poster override rewrites cached summaries only for the matching work`() {
        val c = VodCatalogCoordinator(maxPagesPerCategory = 3)
        val g = c.nextCatalogGeneration("site", "tv")
        c.applyPageResult("site", "tv", VodPageResult.Success(1, listOf(work("1", "https://img.example.test/thumb.jpg"), work("2")), true), g)
        assertTrue(c.overrideWorkPoster("site", "1", "https://img.example.test/canonical.jpg"))
        val works = c.snapshotOf("site", "tv")!!.orderedWorks
        assertEquals("https://img.example.test/canonical.jpg", works.first { it.workId == "1" }.posterUrl)
        assertEquals("https://img.example.test/2.jpg", works.first { it.workId == "2" }.posterUrl)
        assertFalse(c.overrideWorkPoster("site", "1", "https://img.example.test/canonical.jpg"))
        assertFalse(c.overrideWorkPoster("site", "1", ""))
    }
}
