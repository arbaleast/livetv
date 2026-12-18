package com.livetv.android.domain.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

/**
 * [VodShuffleBag] 纯 JVM 单测：空池、单条、两条交替避重、重填换槽、交集剔除、
 * `avoidLast = false` 与不可变快照。资产读取与白名单已迁至 data/cctv，本测试只覆盖选集纯逻辑。
 */
class VodShuffleBagTest {

    private fun item(id: Int) = Cctv4kVodItem("第$id", "https://tv.cctv.com/2022/11/1$id/VIDE$id.shtml")

    @Test
    fun `pickNextWithBag handles empty pool and single item`() {
        val emptyState = VodShuffleState(remainingUrls = emptyList(), lastUrl = null)
        val none = VodShuffleBag.pickNextWithBag(
            items = emptyList(), state = emptyState, avoidLast = true, random = Random(0),
        )
        assertNull("空池必须返回 null", none.item)
        assertEquals("空池输入快照不得被改动", emptyState, none.state)

        val only = Cctv4kVodItem("唯一", "https://tv.cctv.com/2022/11/11/VIDE1.shtml")
        val one = VodShuffleBag.pickNextWithBag(
            items = listOf(only), state = emptyState, avoidLast = true, random = Random(0),
        )
        assertEquals("单条池必须返回唯一项", only, one.item)
        assertEquals("单条池抽完后袋空且 lastUrl 记账", VodShuffleState(emptyList(), only.url), one.state)
    }

    @Test
    fun `pickNextWithBag alternates strictly with two items across many cycles`() {
        val a = Cctv4kVodItem("A", "https://tv.cctv.com/2022/11/11/VIDE1.shtml")
        val b = Cctv4kVodItem("B", "https://tv.cctv.com/2022/11/12/VIDE2.shtml")
        val pool = listOf(a, b)
        var state = VodShuffleState(emptyList(), null)
        val seen = mutableListOf<String>()
        repeat(12) { seed ->
            val result = VodShuffleBag.pickNextWithBag(pool, state, avoidLast = true, random = Random(seed))
            state = result.state
            seen += result.item!!.url
        }
        repeat(seen.size - 1) { i ->
            assertNotEquals("两条池跨多轮必须严格交替，不得连续重复", seen[i], seen[i + 1])
        }
    }

    @Test
    fun `pickNextWithBag visits every item exactly once per shuffle cycle`() {
        val pool = (1..5).map { item(it) }
        var state = VodShuffleState(emptyList(), null)
        val cycle = mutableListOf<String>()
        repeat(5) {
            val result = VodShuffleBag.pickNextWithBag(pool, state, avoidLast = true, random = Random(9))
            state = result.state
            cycle += result.item!!.url
        }
        assertEquals("一个洗牌周期内每个节目恰好出现一次", pool.map { it.url }.toSet(), cycle.toSet())
        assertEquals(5, cycle.size)
    }

    @Test
    fun `pickNextWithBag intersects bag with current pool and drops stale urls`() {
        val item1 = item(1)
        val item2 = item(2)
        val stale = "https://tv.cctv.com/1999/01/01/STALE.shtml"
        val state = VodShuffleState(remainingUrls = listOf(stale, item2.url), lastUrl = null)
        val result = VodShuffleBag.pickNextWithBag(listOf(item1, item2), state, avoidLast = true, random = Random(0))
        assertEquals("袋内失效 URL 应被剔除，直接取仍有效的第一条", item2.url, result.item!!.url)
        assertEquals("推进后袋应为空并记 lastUrl", VodShuffleState(emptyList(), item2.url), result.state)
    }

    @Test
    fun `pickNextWithBag leaves input snapshot unchanged`() {
        val items = (1..3).map { item(it) }
        val original = VodShuffleState(remainingUrls = items.map { it.url }, lastUrl = null)
        val urlsBefore = original.remainingUrls.toList()
        VodShuffleBag.pickNextWithBag(items, original, avoidLast = true, random = Random(0))
        assertEquals("抽取不得修改输入快照的袋", urlsBefore, original.remainingUrls)
        assertNull("抽取不得修改输入快照的 lastUrl", original.lastUrl)
    }

    @Test
    fun `pickNext returns sole item for single pool and avoids current url for multi pool`() {
        val item1 = item(1)
        assertEquals(item1, VodShuffleBag.pickNext(listOf(item1), currentUrl = item1.url))

        val pool = (1..3).map { item(it) }
        val rng = Random(42)
        var current = item1.url
        repeat(20) {
            val next = VodShuffleBag.pickNext(pool, currentUrl = current, random = rng)
            assertNotEquals("多条节目池切下一期不得重复命中当前 URL", current, next?.url)
            current = next!!.url
        }
    }

    @Test
    fun `swapHeadIfLast keeps head when avoid disabled or head differs`() {
        val bag = listOf("u1", "u2", "u3")
        assertEquals("avoidLast=false 时不得交换袋首", bag, VodShuffleBag.swapHeadIfLast(bag, "u1", false, Random(7)))
        assertEquals("袋首不等于 lastUrl 时不得交换", bag, VodShuffleBag.swapHeadIfLast(bag, "u9", true, Random(7)))
        assertEquals("单元素袋不得交换", listOf("u1"), VodShuffleBag.swapHeadIfLast(listOf("u1"), "u1", true, Random(7)))
    }

    @Test
    fun `swapHeadIfLast swaps lastUrl into random slot never fixed at index one`() {
        val bag = listOf("u1", "u2", "u3", "u4", "u5")
        val landedSlots = mutableSetOf<Int>()
        for (seed in 0 until 200) {
            val out = VodShuffleBag.swapHeadIfLast(bag, lastUrl = "u1", avoidLast = true, random = Random(seed))
            assertNotEquals("避重后袋首不得仍是 lastUrl", "u1", out.first())
            val slot = out.indexOf("u1")
            assertTrue("lastUrl 交换下标必须落在 [1, size-1]，实际 $slot", slot in 1..bag.lastIndex)
            landedSlots += slot
        }
        assertTrue("禁止固定与下标 1 交换，应覆盖多个落位: $landedSlots", landedSlots.size > 1)
    }

    private fun assertTrue(message: String, condition: Boolean) {
        org.junit.Assert.assertTrue(message, condition)
    }
}
