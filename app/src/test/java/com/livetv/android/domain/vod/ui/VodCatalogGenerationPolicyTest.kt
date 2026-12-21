package com.livetv.android.domain.vod.ui

import com.livetv.android.data.vod.VodCatalogCoordinator
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodWorkSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** P5-2A-2 世代顺序缺陷回归：纯 JVM，用真实协调器覆盖完整重载序列。全合成数据，无真实站点。 */
class VodCatalogGenerationPolicyTest {

    private fun work(id: String) = VodWorkSummary(
        siteKey = "site", workId = id, categoryId = "movie", title = "T-$id",
        posterUrl = "https://img.example.test/$id.jpg",
        detailPageUrl = "https://www.example.test/detail/$id.html",
    )

    private fun opsFor(c: VodCatalogCoordinator) = object : VodCatalogGenerationPolicy.GenerationOps {
        override fun nextCatalogGeneration(siteKey: String, categoryId: String): Long =
            c.nextCatalogGeneration(siteKey, categoryId)
    }

    @Test
    fun `reload stays correct across first load switch refresh and stale reply`() {
        val c = VodCatalogCoordinator(maxPagesPerCategory = 3)
        val ops = opsFor(c)

        // 1) 首载：推进 g1，回包被接受
        val g1 = VodCatalogGenerationPolicy.beginReload(ops, "site", "movie")
        assertNotNull(c.applyPageResult("site", "movie", VodPageResult.Success(1, listOf(work("w1")), true), g1))
        assertEquals(listOf("w1"), c.snapshotOf("site", "movie")!!.orderedWorks.map { it.workId })

        // 2) 切分类：不清整站缓存，只推进单调世代 g2，回包仍被接受，movie 快照保留
        val g2 = VodCatalogGenerationPolicy.beginReload(ops, "site", "tv")
        assertTrue(g2 > g1)
        assertNotNull(c.snapshotOf("site", "movie"))
        assertNotNull(c.applyPageResult("site", "tv", VodPageResult.Success(1, listOf(work("t1")), false), g2))
        assertEquals(listOf("t1"), c.snapshotOf("site", "tv")!!.orderedWorks.map { it.workId })

        // 3) 刷新：只推进世代 g3，回包从空页重建并被接受（不永久 loading）
        val g3 = VodCatalogGenerationPolicy.beginReload(ops, "site", "tv")
        assertTrue(g3 > g2)
        assertNotNull(c.applyPageResult("site", "tv", VodPageResult.Success(1, listOf(work("t2")), false), g3))
        assertEquals(listOf("t2"), c.snapshotOf("site", "tv")!!.orderedWorks.map { it.workId })

        // 4) 迟到响应：旧世代 g1 回包被丢弃，且不覆盖当前快照
        assertNull(c.applyPageResult("site", "tv", VodPageResult.Success(1, listOf(work("late")), false), g1))
        assertEquals(listOf("t2"), c.snapshotOf("site", "tv")!!.orderedWorks.map { it.workId })
    }

    @Test
    fun `switch away and back advances generation monotonically and drops stale first reply`() {
        // 核心回归：A(g1 在途) → 切 B → 切回 A(新世代) → 迟到 g1 必须被丢弃。
        val c = VodCatalogCoordinator(maxPagesPerCategory = 3)
        val ops = opsFor(c)

        // 1) A 首载推进 gA1，回包被接受，A 有快照 a1
        val gA1 = VodCatalogGenerationPolicy.beginReload(ops, "site", "A")
        assertNotNull(c.applyPageResult("site", "A", VodPageResult.Success(1, listOf(work("a1")), false), gA1))
        assertEquals(listOf("a1"), c.snapshotOf("site", "A")!!.orderedWorks.map { it.workId })

        // 2) 切 B：只推进单调世代 gB，不清 A 缓存
        val gB = VodCatalogGenerationPolicy.beginReload(ops, "site", "B")
        assertTrue(gB > gA1)
        assertNotNull(c.snapshotOf("site", "A"))
        assertNotNull(c.applyPageResult("site", "B", VodPageResult.Success(1, listOf(work("b1")), false), gB))

        // 3) 切回 A：新世代 gA2 必须大于第一次 A 的 gA1，不撞号
        val gA2 = VodCatalogGenerationPolicy.beginReload(ops, "site", "A")
        assertTrue(gA2 > gA1)
        assertTrue(gA2 > gB)

        // 4) 即便站点被显式失效（异常恢复路径），游标仍单调不归零；旧实现在此撞号。
        c.invalidateSite("site")
        val gA3 = VodCatalogGenerationPolicy.beginReload(ops, "site", "A")
        assertTrue(gA3 > gA2)

        // 5) 迟到的第一次 A（gA1）与第二次 A（gA2）回包都必须被丢弃，不覆盖当前快照
        assertNull(c.applyPageResult("site", "A", VodPageResult.Success(1, listOf(work("a-late")), false), gA1))
        assertNull(c.applyPageResult("site", "A", VodPageResult.Success(1, listOf(work("a2-late")), false), gA2))

        // 6) 最新世代 gA3 回包被接受
        assertNotNull(c.applyPageResult("site", "A", VodPageResult.Success(1, listOf(work("a3")), false), gA3))
        assertEquals(listOf("a3"), c.snapshotOf("site", "A")!!.orderedWorks.map { it.workId })
    }

    @Test
    fun `invalidateSite still drops in-flight generation at coordinator level`() {
        // 协调器层行为记录：显式 invalidateSite 仍清空该站世代表，在途回包因世代不匹配被丢弃。
        // 生产路径的 beginReload 不再调用它，但能力本身保持不变。
        val c = VodCatalogCoordinator(maxPagesPerCategory = 3)
        val gWrong = c.nextCatalogGeneration("site", "movie")
        c.invalidateSite("site")
        assertNull(c.applyPageResult("site", "movie", VodPageResult.Success(1, listOf(work("w1")), true), gWrong))
        assertNull(c.snapshotOf("site", "movie"))
    }
}
