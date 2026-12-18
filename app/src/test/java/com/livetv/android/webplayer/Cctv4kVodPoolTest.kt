package com.livetv.android.webplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

/**
 * [Cctv4kVodPool] 纯 JVM 单元测试：
 * 验证 4K 专辑池 JSON 解析、白名单校验、单条/多条避重随机抽取及内置资产合法性。
 */
class Cctv4kVodPoolTest {

    @Test
    fun `parses valid official vod entries and rejects non-official or malformed entries`() {
        val raw = """
            [
              {"title": "《味道》 保山篇", "url": "https://tv.cctv.com/2022/11/11/VIDE1.shtml"},
              {"title": "重复项", "url": "https://tv.cctv.com/2022/11/11/VIDE1.shtml"},
              {"title": "非官方域", "url": "https://evil.example/video.shtml"},
              {"title": "", "url": "https://tv.cctv.com/2022/11/11/VIDE2.shtml"},
              {"title": "缺链接", "url": ""},
              {"title": "第二条合法", "url": "https://tv.cctv.com/2023/01/01/VIDE3.shtml"}
            ]
        """.trimIndent()

        val items = Cctv4kVodPool.parse(raw)
        assertEquals(2, items.size)
        assertEquals("《味道》 保山篇", items[0].title)
        assertEquals("https://tv.cctv.com/2022/11/11/VIDE1.shtml", items[0].url)
        assertEquals("第二条合法", items[1].title)
        assertEquals("https://tv.cctv.com/2023/01/01/VIDE3.shtml", items[1].url)
    }

    @Test
    fun `fails closed on empty or broken json`() {
        assertTrue(Cctv4kVodPool.parse(null).isEmpty())
        assertTrue(Cctv4kVodPool.parse("").isEmpty())
        assertTrue(Cctv4kVodPool.parse("{broken").isEmpty())
        assertNull(Cctv4kVodPool.pickNext(emptyList()))
    }

    @Test
    fun `pickNext returns sole item when pool size is 1 and avoids current url when pool size exceeds 1`() {
        val item1 = Cctv4kVodItem("第一期", "https://tv.cctv.com/2022/11/11/VIDE1.shtml")
        val item2 = Cctv4kVodItem("第二期", "https://tv.cctv.com/2022/11/12/VIDE2.shtml")
        val item3 = Cctv4kVodItem("第三期", "https://tv.cctv.com/2022/11/13/VIDE3.shtml")

        // 单条池直接返回唯一项
        assertEquals(item1, Cctv4kVodPool.pickNext(listOf(item1), currentUrl = item1.url))

        // 多条池在连续抽取中必须避开当前播放 URL
        val pool = listOf(item1, item2, item3)
        val rng = Random(42)
        var current = item1.url
        repeat(20) {
            val next = Cctv4kVodPool.pickNext(pool, currentUrl = current, random = rng)
            assertNotEquals("多条节目池切下一期不得重复命中当前 URL", current, next?.url)
            current = next!!.url
        }
    }

    @Test
    fun `bundled cctv_4k_vod_pool asset exists and contains diverse valid official 4k urls`() {
        val asset = File("src/main/assets/${Cctv4kVodPool.ASSET_FILE_NAME}")
        assertTrue("应存在内置 4K 节目池资产: ${asset.absolutePath}", asset.isFile)
        val parsed = Cctv4kVodPool.parse(asset.readText(Charsets.UTF_8))
        assertTrue("内置 4K 彩蛋节目池应包含多条官方专辑以保证随机不重复（实际 ${parsed.size} 条）", parsed.size >= 15)
        assertTrue(
            "应内置已验证的首条 4K 专辑链接",
            parsed.any { it.url == "https://tv.cctv.com/2022/11/11/VIDEahPnuXyrQIaPTl2Gb9Ku221111.shtml" },
        )
        val first = Cctv4kVodPool.pickNext(parsed, currentUrl = null, random = Random(1))!!
        val second = Cctv4kVodPool.pickNext(parsed, currentUrl = first.url, random = Random(1))!!
        assertNotEquals("连续两次抽签必须避开上一条视频", first.url, second.url)
    }

    @Test
    fun `bundled cctv_channels asset contains 18 channels without cctv8k`() {
        val asset = File("src/main/assets/cctv_channels.json")
        assertTrue(asset.isFile)
        val text = asset.readText(Charsets.UTF_8)
        assertTrue("应保留 cctv4k", text.contains("\"cctv4k\""))
        assertTrue("应已移除 cctv8k", !text.contains("\"cctv8k\""))
        val channelCount = Regex("\"epgId\"").findAll(text).count()
        assertEquals("央视静态目录应共含 18 路频道（17 路直播 + 1 路 4K 轮播）", 18, channelCount)
    }

    @Test
    fun `pickNextWithBag handles empty pool and single item`() {
        val emptyState = VodShuffleState(remainingUrls = emptyList(), lastUrl = null)
        val none = Cctv4kVodPool.pickNextWithBag(
            items = emptyList(), state = emptyState, avoidLast = true, random = Random(0),
        )
        assertNull("空池必须返回 null", none.item)
        assertEquals("空池输入快照不得被改动", emptyState, none.state)

        val only = Cctv4kVodItem("唯一", "https://tv.cctv.com/2022/11/11/VIDE1.shtml")
        val one = Cctv4kVodPool.pickNextWithBag(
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
            val result = Cctv4kVodPool.pickNextWithBag(pool, state, avoidLast = true, random = Random(seed))
            state = result.state
            seen += result.item!!.url
        }
        repeat(seen.size - 1) { i ->
            assertNotEquals("两条池跨多轮必须严格交替，不得连续重复", seen[i], seen[i + 1])
        }
    }

    @Test
    fun `pickNextWithBag visits every item exactly once per shuffle cycle`() {
        val pool = (1..5).map { Cctv4kVodItem("第$it", "https://tv.cctv.com/2022/11/1$it/VIDE$it.shtml") }
        var state = VodShuffleState(emptyList(), null)
        val cycle = mutableListOf<String>()
        repeat(5) {
            val result = Cctv4kVodPool.pickNextWithBag(pool, state, avoidLast = true, random = Random(9))
            state = result.state
            cycle += result.item!!.url
        }
        assertEquals("一个洗牌周期内每个节目恰好出现一次", pool.map { it.url }.toSet(), cycle.toSet())
        assertEquals(5, cycle.size)
    }

    @Test
    fun `pickNextWithBag intersects bag with current pool and drops stale urls`() {
        val item1 = Cctv4kVodItem("一", "https://tv.cctv.com/2022/11/11/VIDE1.shtml")
        val item2 = Cctv4kVodItem("二", "https://tv.cctv.com/2022/11/12/VIDE2.shtml")
        val stale = "https://tv.cctv.com/1999/01/01/STALE.shtml"
        val state = VodShuffleState(remainingUrls = listOf(stale, item2.url), lastUrl = null)
        val result = Cctv4kVodPool.pickNextWithBag(listOf(item1, item2), state, avoidLast = true, random = Random(0))
        assertEquals("袋内失效 URL 应被剔除，直接取仍有效的第一条", item2.url, result.item!!.url)
        assertEquals("推进后袋应为空并记 lastUrl", VodShuffleState(emptyList(), item2.url), result.state)
    }

    @Test
    fun `pickNextWithBag leaves input snapshot unchanged`() {
        val items = listOf(
            Cctv4kVodItem("一", "https://tv.cctv.com/2022/11/11/VIDE1.shtml"),
            Cctv4kVodItem("二", "https://tv.cctv.com/2022/11/12/VIDE2.shtml"),
            Cctv4kVodItem("三", "https://tv.cctv.com/2022/11/13/VIDE3.shtml"),
        )
        val original = VodShuffleState(remainingUrls = items.map { it.url }, lastUrl = null)
        val urlsBefore = original.remainingUrls.toList()
        Cctv4kVodPool.pickNextWithBag(items, original, avoidLast = true, random = Random(0))
        assertEquals("抽取不得修改输入快照的袋", urlsBefore, original.remainingUrls)
        assertNull("抽取不得修改输入快照的 lastUrl", original.lastUrl)
    }

    @Test
    fun `swapHeadIfLast keeps head when avoid disabled or head differs`() {
        val bag = listOf("u1", "u2", "u3")
        assertEquals("avoidLast=false 时不得交换袋首", bag, Cctv4kVodPool.swapHeadIfLast(bag, "u1", false, Random(7)))
        assertEquals("袋首不等于 lastUrl 时不得交换", bag, Cctv4kVodPool.swapHeadIfLast(bag, "u9", true, Random(7)))
        assertEquals("单元素袋不得交换", listOf("u1"), Cctv4kVodPool.swapHeadIfLast(listOf("u1"), "u1", true, Random(7)))
    }

    @Test
    fun `swapHeadIfLast swaps lastUrl into random slot never fixed at index one`() {
        val bag = listOf("u1", "u2", "u3", "u4", "u5")
        val landedSlots = mutableSetOf<Int>()
        for (seed in 0 until 200) {
            val out = Cctv4kVodPool.swapHeadIfLast(bag, lastUrl = "u1", avoidLast = true, random = Random(seed))
            assertNotEquals("避重后袋首不得仍是 lastUrl", "u1", out.first())
            val slot = out.indexOf("u1")
            assertTrue("lastUrl 交换下标必须落在 [1, size-1]，实际 $slot", slot in 1..bag.lastIndex)
            landedSlots += slot
        }
        assertTrue("禁止固定与下标 1 交换，应覆盖多个落位: $landedSlots", landedSlots.size > 1)
    }
}
