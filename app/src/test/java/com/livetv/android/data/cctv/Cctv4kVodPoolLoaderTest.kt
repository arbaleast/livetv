package com.livetv.android.data.cctv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

/**
 * [Cctv4kVodPoolLoader] 纯 JVM 单测：JSON 解析、官方域白名单、去重、fail-closed 与内置资产合法性。
 * 洗牌选集逻辑已迁至 domain/stream 的 VodShuffleBagTest；本测试只覆盖资产读取与过滤。
 */
class Cctv4kVodPoolLoaderTest {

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

        val items = Cctv4kVodPoolLoader.parse(raw)
        assertEquals(2, items.size)
        assertEquals("《味道》 保山篇", items[0].title)
        assertEquals("https://tv.cctv.com/2022/11/11/VIDE1.shtml", items[0].url)
        assertEquals("第二条合法", items[1].title)
        assertEquals("https://tv.cctv.com/2023/01/01/VIDE3.shtml", items[1].url)
    }

    @Test
    fun `fails closed on empty or broken json`() {
        assertTrue(Cctv4kVodPoolLoader.parse(null).isEmpty())
        assertTrue(Cctv4kVodPoolLoader.parse("").isEmpty())
        assertTrue(Cctv4kVodPoolLoader.parse("{broken").isEmpty())
    }

    @Test
    fun `bundled cctv_4k_vod_pool asset contains diverse valid official urls`() {
        val asset = File("src/main/assets/${Cctv4kVodPoolLoader.ASSET_FILE_NAME}")
        assertTrue("应存在内置 4K 节目池资产: ${asset.absolutePath}", asset.isFile)
        val parsed = Cctv4kVodPoolLoader.parse(asset.readText(Charsets.UTF_8))
        assertTrue("内置 4K 池应含多条官方专辑（实际 ${parsed.size} 条）", parsed.size >= 15)
        assertTrue(
            "应内置已验证的首条 4K 专辑链接",
            parsed.any { it.url == "https://tv.cctv.com/2022/11/11/VIDEahPnuXyrQIaPTl2Gb9Ku221111.shtml" },
        )
        val first = com.livetv.android.domain.stream.VodShuffleBag.pickNext(
            parsed, currentUrl = null, random = Random(1),
        )!!
        val second = com.livetv.android.domain.stream.VodShuffleBag.pickNext(
            parsed, currentUrl = first.url, random = Random(1),
        )!!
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
}
