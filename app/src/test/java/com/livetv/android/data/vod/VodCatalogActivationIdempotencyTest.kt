package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.ui.VodCatalogActivationPolicy
import com.livetv.android.domain.vod.ui.VodCatalogPageRequestState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0：activateCategory 幂等与在途占用所有权（请求身份 + 目录世代）纯 JVM 单测。
 */
class VodCatalogActivationIdempotencyTest {

    private fun work(id: String) = VodWorkSummary(
        siteKey = "site-a",
        workId = id,
        categoryId = "movie",
        title = "Title-$id",
        posterUrl = "https://img.example.test/$id.jpg",
        detailPageUrl = "https://www.example.test/detail/$id.html",
    )

    @Test
    fun `activation is idempotent while a request is in flight and starts no duplicate`() {
        val coordinator = VodCatalogCoordinator(maxPagesPerCategory = 3)
        val state = VodCatalogPageRequestState()
        val token = state.tryStart()!!
        val generation = coordinator.nextCatalogGeneration("site-a", "movie")
        assertTrue(coordinator.beginPageLoad("site-a", "movie", 1, token, generation))

        // 旧请求未结束时再次 activateCategory（内存未命中也会先看 inFlight）
        assertEquals(
            VodCatalogActivationPolicy.Action.NO_OP_IN_FLIGHT,
            VodCatalogActivationPolicy.decide(inFlight = state.inFlight, memoryFresh = false),
        )
        assertNull("重复激活不得创建新请求令牌", state.tryStart())
        assertTrue("在途占用不得被重复激活提前释放", coordinator.hasInFlightPage("site-a", "movie", 1))

        assertTrue("只有请求所有者能释放在途占用", coordinator.endPageLoad("site-a", "movie", 1, token))
        assertTrue(state.finish(token))
        assertFalse(coordinator.hasInFlightPage("site-a", "movie", 1))
    }

    @Test
    fun `activation policy distinguishes fresh memory and first load`() {
        assertEquals(
            VodCatalogActivationPolicy.Action.USE_MEMORY,
            VodCatalogActivationPolicy.decide(inFlight = false, memoryFresh = true),
        )
        assertEquals(
            VodCatalogActivationPolicy.Action.LOAD,
            VodCatalogActivationPolicy.decide(inFlight = false, memoryFresh = false),
        )
        assertEquals(
            VodCatalogActivationPolicy.Action.NO_OP_IN_FLIGHT,
            VodCatalogActivationPolicy.decide(inFlight = true, memoryFresh = true),
        )
    }

    @Test
    fun `expired generation old finish neither overwrites new data nor releases new owner`() {
        val coordinator = VodCatalogCoordinator(maxPagesPerCategory = 3)
        val state = VodCatalogPageRequestState()
        val oldToken = state.tryStart()!!
        val oldGeneration = coordinator.nextCatalogGeneration("site-a", "movie")
        assertTrue(coordinator.beginPageLoad("site-a", "movie", 1, oldToken, oldGeneration))

        // 刷新/切分类导致世代过期，新请求接管同一页槽位
        val newToken = state.beginNew()
        val newGeneration = coordinator.nextCatalogGeneration("site-a", "movie")
        assertTrue(coordinator.beginPageLoad("site-a", "movie", 1, newToken, newGeneration))
        val newResult = VodPageResult.Success(page = 1, works = listOf(work("new")), hasMore = true)
        assertEquals(
            listOf("new"),
            coordinator.applyPageResult("site-a", "movie", newResult, newGeneration)!!
                .orderedWorks.map { it.workId },
        )

        // 旧请求迟到：apply 被世代校验丢弃，释放因 token 不匹配被拒
        val staleResult = VodPageResult.Success(page = 1, works = listOf(work("old")), hasMore = false)
        assertNull(coordinator.applyPageResult("site-a", "movie", staleResult, oldGeneration))
        assertEquals(
            listOf("new"),
            coordinator.snapshotOf("site-a", "movie")!!.orderedWorks.map { it.workId },
        )
        assertFalse(state.finish(oldToken))
        assertTrue(state.isCurrent(newToken))
        assertFalse("旧请求 finally 不得释放新请求占用", coordinator.endPageLoad("site-a", "movie", 1, oldToken))
        assertTrue(coordinator.hasInFlightPage("site-a", "movie", 1))

        assertTrue(state.finish(newToken))
        assertTrue(coordinator.endPageLoad("site-a", "movie", 1, newToken))
        assertFalse(coordinator.hasInFlightPage("site-a", "movie", 1))
    }
}
