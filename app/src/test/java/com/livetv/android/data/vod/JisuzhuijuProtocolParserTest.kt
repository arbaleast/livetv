package com.livetv.android.data.vod

import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuCatalogParser
import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuDetailParser
import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuProtocol
import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodSiteError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** jisuzhuiju 纯协议、目录、搜索与详情解析的离线合成夹具测试。 */
class JisuzhuijuProtocolParserTest {

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("vod/jisuzhuiju/$name")!!
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }

    private fun detailOf(html: String, workId: String = "301"): VodDetailResult =
        JisuzhuijuDetailParser.parseDetailPage(
            html = html,
            siteKey = "jisuzhuiju",
            workId = workId,
            detailPageUrl = "https://jisuzhuiju.com/detail/$workId.html",
        )

    @Test
    fun `protocol builds canonical urls and rejects unsafe paths`() {
        assertEquals(
            "https://jisuzhuiju.com/filter?channel=1&sort=hot&page=1",
            JisuzhuijuProtocol.categoryEntryUrl("dianshiju"),
        )
        assertEquals(
            "https://jisuzhuiju.com/filter?channel=5&sort=hot&page=7",
            JisuzhuijuProtocol.categoryPageUrl("duanju", 7),
        )
        assertNull(JisuzhuijuProtocol.categoryPageUrl("unknown", 1))
        assertNull(JisuzhuijuProtocol.categoryPageUrl("dianshiju", 0))
        assertEquals(
            "https://jisuzhuiju.com/search?keyword=%E5%90%88%E6%88%90%20%E5%89%A7&field=all&page=2&sort=hits",
            JisuzhuijuProtocol.searchPageUrl(" 合成 剧 ", 2),
        )
        assertEquals("%2F", JisuzhuijuProtocol.percentEncodeUtf8("/"))
        assertEquals(
            "https://jisuzhuiju.com/search?keyword=a%2Fb&field=all&page=1&sort=hits",
            JisuzhuijuProtocol.searchPageUrl("a/b", 1),
        )
        assertNull(JisuzhuijuProtocol.searchPageUrl("   ", 1))
        assertNull(JisuzhuijuProtocol.searchPageUrl("合成", 0))
        assertEquals("https://jisuzhuiju.com/detail/301.html", JisuzhuijuProtocol.detailPageUrl("301"))
        assertNull(JisuzhuijuProtocol.detailPageUrl("301/../1"))
        assertEquals(
            "https://jisuzhuiju.com/vodplay/301-qq-1.html",
            JisuzhuijuProtocol.playPageUrl("301", "qq", "1"),
        )
        assertNull(JisuzhuijuProtocol.playPageUrl("301", "QQ", "1"))
        assertNull(JisuzhuijuProtocol.playPageUrl("301", "qq", "0"))
        assertEquals(
            "https://jisuzhuiju.com/api/play-url?vodId=301&playFrom=qq&index=1",
            JisuzhuijuProtocol.apiUrl("301", "qq", "1"),
        )
        assertNull(JisuzhuijuProtocol.apiUrl("301", "qq", "x"))
        assertEquals("101", JisuzhuijuProtocol.parseDetailHref("/detail/101.html?from=test"))
        assertNull(JisuzhuijuProtocol.parseDetailHref("javascript:alert(1)"))
        assertNull(JisuzhuijuProtocol.parseDetailHref("https://other.example.invalid/detail/101.html"))
        assertEquals(
            JisuzhuijuProtocol.PlayLink("301", "qq", "1"),
            JisuzhuijuProtocol.parsePlayHref("https://jisuzhuiju.com/vodplay/301-qq-1.html#x"),
        )
        assertNull(
            JisuzhuijuProtocol.parsePlayHref(
                "https://other.example.invalid/vodplay/301-qq-1.html",
            ),
        )
        assertNull(JisuzhuijuProtocol.parsePlayHref("/vodplay/301-QQ-1.html"))
    }

    @Test
    fun `poster urls and challenge detection fail closed`() {
        assertEquals("", JisuzhuijuProtocol.normalizePosterUrl("http://img.example.invalid/a.jpg"))
        assertEquals(
            "https://cdn.example.invalid/a.jpg",
            JisuzhuijuProtocol.normalizePosterUrl("//cdn.example.invalid/a.jpg"),
        )
        assertEquals(
            "https://jisuzhuiju.com/upload/a.jpg",
            JisuzhuijuProtocol.normalizePosterUrl("/upload/a.jpg"),
        )
        assertEquals("", JisuzhuijuProtocol.normalizePosterUrl("https://127.0.0.1/a.jpg"))
        assertEquals(
            "https://cdn.example.invalid/poster.webp",
            JisuzhuijuProtocol.normalizePosterUrl("https://cdn.example.invalid/poster.webp"),
        )
        assertTrue(
            JisuzhuijuProtocol.isChallenge(
                mapOf("CF-Mitigated" to "challenge"),
                "<html></html>",
            ),
        )
        assertTrue(
            JisuzhuijuProtocol.isChallenge(
                emptyMap(),
                "<title>Just a moment...</title>",
            ),
        )
        assertFalse(JisuzhuijuProtocol.isChallenge(emptyMap(), "<html></html>"))
    }

    @Test
    fun `category parser dedupes cards and derives paging from pageData`() {
        val html = fixture("category.html")
        val first = JisuzhuijuCatalogParser.parseCategoryPage(html, "dianshiju", 2)
        assertEquals(listOf("101", "102"), first.works.map { it.workId })
        assertEquals("合成剧集", first.works.first().title)
        assertEquals("dianshiju", first.works.first().categoryId)
        assertEquals("更新至12集", first.works.first().badgeText)
        assertEquals("古装 · 2026", first.works.first().subtitle)
        assertEquals("", first.works.first().posterUrl)
        assertEquals(
            "https://jisuzhuiju.com/detail/101.html",
            first.works.first().detailPageUrl,
        )
        assertEquals("https://jisuzhuiju.com/upload/102.jpg", first.works[1].posterUrl)
        assertTrue(first.hasMore)
        assertFalse(JisuzhuijuCatalogParser.parseCategoryPage(html, "dianshiju", 5).hasMore)
    }

    @Test
    fun `search parser reads type meta and total count`() {
        val html = fixture("search.html")
        val page = JisuzhuijuCatalogParser.parseSearchPage(html, 1)
        assertEquals(listOf("201", "202"), page.works.map { it.workId })
        val movie = page.works.first()
        assertEquals("dianying", movie.categoryId)
        assertEquals(2025, movie.year)
        assertEquals("中国大陆", movie.area)
        assertEquals(listOf("科幻", "冒险"), movie.genres)
        assertEquals("https://img.example.invalid/201.jpg", movie.posterUrl)
        val series = page.works[1]
        assertEquals("dianshiju", series.categoryId)
        assertEquals(2026, series.year)
        assertEquals("内地剧", series.area)
        assertEquals(listOf("古装", "爱情"), series.genres)
        assertEquals("https://img.example.invalid/202.jpg", series.posterUrl)
        assertEquals(2, page.totalCount)
        assertTrue(page.hasMore)
        assertFalse(JisuzhuijuCatalogParser.parseSearchPage(html, 2).hasMore)
    }

    @Test
    fun `detail parser merges cross-panel sources and keeps first group seasons`() {
        val result = detailOf(fixture("detail-series.html"))
        val detail = (result as VodDetailResult.Success).detail
        assertEquals("jisuzhuiju", detail.siteKey)
        assertEquals("301", detail.workId)
        assertEquals("合成剧集", detail.title)
        assertEquals("https://jisuzhuiju.com/upload/poster.jpg", detail.posterUrl)
        assertEquals("这是合成剧集简介。", detail.synopsis)
        assertEquals(2026, detail.year)
        assertEquals("中国大陆", detail.area)
        assertEquals(listOf("古装", "爱情"), detail.genres)
        assertEquals(
            listOf("2026", "中国大陆", "古装", "爱情", "权谋"),
            detail.metaTags,
        )

        val loaded = detail.sourcesState as VodAsyncSourcesState.Loaded
        assertEquals(listOf("qq", "ali", "bili"), loaded.groups.map { it.sourceId })
        assertEquals(
            listOf("线路甲", "线路乙", "线路丙"),
            loaded.groups.map { it.displayName },
        )
        assertEquals(
            listOf("第1集", "第2集", "第3集"),
            loaded.groups[0].episodes.map { it.title },
        )
        assertEquals(
            listOf("1", "2", "3"),
            loaded.groups[0].episodes.map { it.ref.episodeId },
        )
        assertEquals(
            listOf("1", "2"),
            loaded.groups[1].episodes.map { it.ref.episodeId },
        )
        assertEquals(
            listOf("1"),
            loaded.groups[2].episodes.map { it.ref.episodeId },
        )
        assertEquals(
            "https://jisuzhuiju.com/vodplay/301-ali-2.html",
            loaded.groups[1].episodes[1].ref.playPageUrl,
        )
        assertEquals("jisuzhuiju", loaded.groups[0].episodes[0].ref.providerId)
        assertEquals(1, detail.seasons.size)
        assertEquals(
            loaded.groups[0].episodes.map { it.title },
            detail.seasons.single().episodes.map { it.title },
        )
        assertEquals(2026, detail.seasons.single().airYear)
    }

    @Test
    fun `detail parser keeps one episode per source for movies`() {
        val result = detailOf(fixture("detail-movie.html"), workId = "401")
        val detail = (result as VodDetailResult.Success).detail
        val loaded = detail.sourcesState as VodAsyncSourcesState.Loaded
        assertEquals(listOf("qq", "ali"), loaded.groups.map { it.sourceId })
        assertEquals(listOf("正片"), loaded.groups[0].episodes.map { it.title })
        assertEquals(listOf("正片"), loaded.groups[1].episodes.map { it.title })
        assertEquals(1, detail.seasons.single().episodes.size)
    }

    @Test
    fun `detail parser reports empty sources and contract mismatches`() {
        val emptyHtml = """
            <h1 class="detail-title">无线路作品</h1>
            <script type="application/ld+json">{"@type":"Movie"}</script>
        """.trimIndent()
        val empty = (detailOf(emptyHtml, workId = "501") as VodDetailResult.Success).detail
        val state = empty.sourcesState as VodAsyncSourcesState.Failed
        assertEquals(VodSiteError.EmptyPlayableSources, state.error)
        assertTrue(empty.seasons.isEmpty())

        val noTitle = detailOf("<script type=\"application/ld+json\">{\"@type\":\"Movie\"}</script>")
        val noTitleFailure = noTitle as VodDetailResult.Failure
        assertEquals(VodLoadError.PARSE, noTitleFailure.error)
        assertEquals("contract_mismatch", noTitleFailure.detailCode)

        val wrongType = detailOf(
            """
            <h1 class="detail-title">错误类型</h1>
            <script type="application/ld+json">{"@type":"Person"}</script>
            """.trimIndent(),
        ) as VodDetailResult.Failure
        assertEquals(VodLoadError.PARSE, wrongType.error)
        assertEquals("contract_mismatch", wrongType.detailCode)

        val invalidId = detailOf(
            """
            <h1 class="detail-title">错误编号</h1>
            <script type="application/ld+json">{"@type":"Movie"}</script>
            """.trimIndent(),
            workId = "301/../1",
        ) as VodDetailResult.Failure
        assertEquals(VodLoadError.PARSE, invalidId.error)
    }
}
