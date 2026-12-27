package com.livetv.android.data.vod

import com.livetv.android.data.vod.xifang.XifangCatalogParser
import com.livetv.android.data.vod.xifang.XifangDetailParser
import com.livetv.android.data.vod.xifang.XifangProtocol
import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSourceAvailability
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** xifang 纯协议、目录、搜索、详情与播放器 JSON 的离线合成夹具测试。 */
class XifangProtocolParserTest {

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("vod/xifang/$name")!!
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }

    private fun detailOf(html: String): VodDetailResult =
        XifangDetailParser.parseDetailPage(
            html = html,
            siteKey = "xifang",
            workId = "7206",
            detailPageUrl = "https://www.xifanys.com/voddetail/7206.html",
        )

    @Test
    fun `protocol builds canonical urls and rejects unsafe paths`() {
        assertEquals("https://www.xifanys.com/vodtype/1.html", XifangProtocol.categoryEntryUrl("dianying"))
        assertEquals("https://www.xifanys.com/vodtype/5.html", XifangProtocol.categoryEntryUrl("duanju"))
        assertNull(XifangProtocol.categoryEntryUrl("unknown"))
        assertEquals(
            "https://www.xifanys.com/vodshow/4--------88---.html",
            XifangProtocol.categoryPageUrl("dongman", 88),
        )
        assertNull(XifangProtocol.categoryPageUrl("dongman", 0))
        assertEquals(
            "https://www.xifanys.com/voddetail/7206.html",
            XifangProtocol.detailPageUrl("7206"),
        )
        assertNull(XifangProtocol.detailPageUrl("7206/../1"))
        assertEquals(
            "https://www.xifanys.com/vodplay/7206-11-101.html",
            XifangProtocol.playPageUrl("7206", "11", "101"),
        )
        assertEquals("7206", XifangProtocol.parseDetailHref("/voddetail/7206.html?from=test"))
        assertEquals(
            Triple("7206", "11", "101"),
            XifangProtocol.parsePlayHref("https://www.xifanys.com/vodplay/7206-11-101.html#x"),
        )
        assertNull(XifangProtocol.parsePlayHref("https://other.example.invalid/vodplay/7206-11-101.html"))
        assertNull(XifangProtocol.parseDetailHref("javascript:alert(1)"))
    }

    @Test
    fun `search query encoding normalizes percent escapes and rejects slashes`() {
        assertEquals(
            "https://www.xifanys.com/vodsearch/-%20%E5%90%88%E6%88%90----------2---.html",
            XifangProtocol.searchPageUrl("- 合成", 2),
        )
        assertEquals(XifangProtocol.searchPageUrl("-", 1), XifangProtocol.searchPageUrl("%2D", 1))
        assertEquals(
            XifangProtocol.searchPageUrl("合成", 1),
            XifangProtocol.searchPageUrl("%E5%90%88%E6%88%90", 1),
        )
        assertEquals("%2F", XifangProtocol.percentEncodeUtf8("/"))
        assertNull(XifangProtocol.searchPageUrl("a/b", 1))
        assertNull(XifangProtocol.searchPageUrl("a%2Fb", 1))
        assertNull(XifangProtocol.searchPageUrl("   ", 1))
        assertNull(XifangProtocol.searchPageUrl("test", 0))
    }

    @Test
    fun `poster normalization keeps only safe absolute https and ignores placeholders`() {
        assertEquals(
            "https://www.xifanys.com/upload/p.jpg",
            XifangProtocol.normalizePosterUrl("/upload/p.jpg"),
        )
        assertEquals(
            "https://www.xifanys.com/upload/p.jpg",
            XifangProtocol.normalizePosterUrl("//www.xifanys.com/upload/p.jpg"),
        )
        assertEquals("", XifangProtocol.normalizePosterUrl("/mxtheme/images/load.gif"))
        assertEquals("", XifangProtocol.normalizePosterUrl("/mxtheme/images/errorpic.png"))
        assertEquals("", XifangProtocol.normalizePosterUrl("http://www.xifanys.com/a.jpg"))
        assertEquals("", XifangProtocol.normalizePosterUrl("https://127.0.0.1/a.jpg"))
    }

    @Test
    fun `catalog parses cards, dedupes work ids and reports tail page hasMore false`() {
        val html = fixture("catalog_page1.html")
        val first = XifangCatalogParser.parseCategoryPage(html, "xifang", "dianying", 1)
        assertTrue(first is VodPageResult.Success)
        val page = first as VodPageResult.Success
        assertTrue(page.hasMore)
        assertEquals(listOf("101", "102", "103"), page.works.map { it.workId })
        val work = page.works[0]
        assertEquals("星际测试", work.title)
        assertEquals("https://www.xifanys.com/voddetail/101.html", work.detailPageUrl)
        assertEquals("https://img.example.invalid/upload/101.jpg", work.posterUrl)
        assertEquals("更新至05集", work.badgeText)
        assertEquals(8.7, work.doubanRating!!, 0.0001)
        assertEquals("https://www.xifanys.com/upload/102.jpg", page.works[1].posterUrl)
        assertEquals("", page.works[2].posterUrl)

        val tail = XifangCatalogParser.parseCategoryPage(html, "xifang", "dianying", 88)
        assertTrue(tail is VodPageResult.Success)
        assertFalse((tail as VodPageResult.Success).hasMore)
    }

    @Test
    fun `search parses metadata, category mapping and distinct cards`() {
        val result = XifangCatalogParser.parseSearchPage(fixture("search_page2.html"), "xifang", 2)
        assertTrue(result is VodSearchPageResult.Success)
        val page = result as VodSearchPageResult.Success
        assertFalse(page.hasMore)
        assertNull(page.totalCount)
        assertEquals(listOf("202", "203"), page.works.map { it.workId })
        val movie = page.works[0]
        assertEquals("dianying", movie.categoryId)
        assertEquals(2024, movie.year)
        assertEquals("中国大陆", movie.area)
        assertEquals(listOf("喜剧", "剧情"), movie.genres)
        assertEquals(7.5, movie.doubanRating!!, 0.0001)
        assertEquals("https://img.example.invalid/upload/202.jpg", movie.posterUrl)
        assertEquals("dongman", page.works[1].categoryId)
        assertEquals(2023, page.works[1].year)
        assertEquals("HD", page.works[0].badgeText)
        assertNull(page.works[1].badgeText.ifEmpty { null })
    }

    @Test
    fun `detail parses metadata, tab-list pairing, episode order and first season`() {
        val result = detailOf(fixture("detail.html"))
        assertTrue(result is VodDetailResult.Success)
        val detail = (result as VodDetailResult.Success).detail
        assertEquals("合成详情", detail.title)
        assertEquals("https://www.xifanys.com/upload/7206.jpg", detail.posterUrl)
        assertEquals("合成简介文本，仅用于离线解析测试。", detail.synopsis)
        assertEquals(1996, detail.year)
        assertEquals("日本", detail.area)
        assertEquals(listOf("动画", "冒险"), detail.genres)
        assertEquals(listOf("1996", "日本", "动画", "冒险"), detail.metaTags)
        assertNull(detail.doubanRating)
        assertNull(detail.tmdbRating)
        assertTrue(detail.verifiedAliases.isEmpty())

        val loaded = detail.sourcesState as VodAsyncSourcesState.Loaded
        assertEquals(2, loaded.groups.size)
        val first = loaded.groups[0]
        assertEquals("sid-11", first.sourceId)
        assertEquals("xifang", first.providerId)
        assertEquals("优质", first.displayName)
        assertEquals(VodSourceAvailability.AVAILABLE, first.availability)
        assertEquals(listOf("第01集", "第02集 特别篇"), first.episodes.map { it.title })
        assertEquals(listOf("nid-101", "nid-102"), first.episodes.map { it.ref.episodeId })
        assertEquals(
            listOf(
                "https://www.xifanys.com/vodplay/7206-11-101.html",
                "https://www.xifanys.com/vodplay/7206-11-102.html",
            ),
            first.episodes.map { it.ref.playPageUrl },
        )
        first.episodes.forEach {
            assertEquals("xifang", it.ref.siteKey)
            assertEquals("xifang", it.ref.providerId)
            assertEquals("7206", it.ref.workId)
        }
        val second = loaded.groups[1]
        assertEquals("sid-22", second.sourceId)
        assertEquals("极速", second.displayName)
        assertEquals(listOf("第 1 集", "正片"), second.episodes.map { it.title })
        assertEquals(listOf("nid-201", "nid-202"), second.episodes.map { it.ref.episodeId })

        assertEquals(1, detail.seasons.size)
        assertEquals(1, detail.seasons[0].seasonNumber)
        assertEquals("第 1 季", detail.seasons[0].title)
        assertEquals(1996, detail.seasons[0].airYear)
        assertEquals(first.episodes, detail.seasons[0].episodes)
    }

    @Test
    fun `detail clears all group names on tab-list mismatch and keeps page order`() {
        val html = """
            <div class="module-info-heading"><h1>错位详情</h1></div>
            <div class="module-tab-item tab-item" data-dropdown-value="来源甲"><span>来源甲</span></div>
            <div class="module-tab-item tab-item" data-dropdown-value="来源乙"><span>来源乙</span></div>
            <div class="module-play-list">
              <a class="module-play-list-link" href="/vodplay/7206-31-1.html">第1集</a>
            </div>
        """.trimIndent()
        val detail = (detailOf(html) as VodDetailResult.Success).detail
        val group = (detail.sourcesState as VodAsyncSourcesState.Loaded).groups.single()
        assertEquals("sid-31", group.sourceId)
        assertEquals("", group.displayName)
        assertEquals("第1集", group.episodes.single().title)
    }

    @Test
    fun `detail duplicate sid keeps first list and duplicate nid keeps first entry`() {
        val html = """
            <div class="module-info-heading"><h1>重复来源</h1></div>
            <div class="module-tab-item tab-item"><span>甲</span></div>
            <div class="module-tab-item tab-item"><span>乙</span></div>
            <div class="module-play-list">
              <a class="module-play-list-link" href="/vodplay/7206-41-1.html">一</a>
              <a class="module-play-list-link" href="/vodplay/7206-41-1.html">重复</a>
              <a class="module-play-list-link" href="/vodplay/7206-42-2.html">跨源</a>
            </div>
            <div class="module-play-list">
              <a class="module-play-list-link" href="/vodplay/7206-41-3.html">重复 sid</a>
            </div>
        """.trimIndent()
        val detail = (detailOf(html) as VodDetailResult.Success).detail
        val groups = (detail.sourcesState as VodAsyncSourcesState.Loaded).groups
        assertEquals(1, groups.size)
        assertEquals(listOf("一"), groups[0].episodes.map { it.title })
        assertEquals("甲", groups[0].displayName)
    }

    @Test
    fun `detail without playable groups succeeds with empty source error`() {
        val html = """
            <div class="module-info-heading"><h1>空来源</h1></div>
            <div class="module-play-list">
              <a class="module-play-list-link" href="/vodplay/7206-1-1.html">　</a>
            </div>
        """.trimIndent()
        val result = detailOf(html)
        assertTrue(result is VodDetailResult.Success)
        val detail = (result as VodDetailResult.Success).detail
        assertEquals(
            VodAsyncSourcesState.Failed(VodSiteError.EmptyPlayableSources),
            detail.sourcesState,
        )
        assertTrue(detail.seasons.isEmpty())
    }

    @Test
    fun `detail maps missing hint and missing title distinctly`() {
        val missing = detailOf("<html><body>错误提示：你要找的影片居然不在这个页面了</body></html>")
        assertTrue(missing is VodDetailResult.Failure)
        assertEquals(VodLoadError.UPSTREAM, (missing as VodDetailResult.Failure).error)
        assertEquals("not_found", missing.detailCode)

        val noTitle = detailOf("<html><body><div class=\"module-info-poster\"></div></body></html>")
        assertTrue(noTitle is VodDetailResult.Failure)
        assertEquals(VodLoadError.PARSE, (noTitle as VodDetailResult.Failure).error)
        assertEquals("contract_mismatch", noTitle.detailCode)
    }

    @Test
    fun `player object extracts nested json and accepts numeric or string fields`() {
        val html = """
            <script>
              var player_aaaa = {"id":7206,"sid":"11","nid":101,"encrypt":"0","url":"https://media.example.invalid/a.m3u8?x={}","note":"} not json end"};
            </script>
        """.trimIndent()
        val obj = XifangProtocol.extractPlayerObject(html)
        assertNotNull(obj)
        val fields = XifangProtocol.parsePlayerFields(obj!!)
        assertNotNull(fields)
        assertEquals("7206", fields!!.id)
        assertEquals("11", fields.sid)
        assertEquals("101", fields.nid)
        assertEquals("0", fields.encrypt)
        assertEquals("https://media.example.invalid/a.m3u8?x={}", fields.url)

        val missing = XifangProtocol.parsePlayerFields(JSONObject("""{"id":1,"sid":2,"nid":3,"encrypt":0}"""))
        assertNull(missing)
        val negative = XifangProtocol.parsePlayerFields(
            JSONObject("""{"id":-1,"sid":2,"nid":3,"encrypt":0,"url":"https://media.example.invalid/x.m3u8"}"""),
        )
        assertNull(negative)
        assertNull(XifangProtocol.extractPlayerObject("<html>no player</html>"))
    }

    @Test
    fun `poster filters logo placeholder and player rejects floating point fields`() {
        assertEquals("", XifangProtocol.normalizePosterUrl("https://cdn.example.invalid/logo1.png"))
        assertEquals(
            "https://cdn.example.invalid/poster.webp",
            XifangProtocol.normalizePosterUrl("https://cdn.example.invalid/poster.webp"),
        )
        val floatId = JSONObject()
            .put("id", 7206.0)
            .put("sid", "11")
            .put("nid", 101)
            .put("encrypt", 0)
            .put("url", "https://media.example.invalid/a.m3u8")
        assertNull(XifangProtocol.parsePlayerFields(floatId))
        val positiveShort = JSONObject()
            .put("id", 7206)
            .put("sid", 11.toShort())
            .put("nid", 101.toByte())
            .put("encrypt", 0)
            .put("url", "https://media.example.invalid/a.m3u8")
        assertNotNull(XifangProtocol.parsePlayerFields(positiveShort))
    }

    @Test
    fun `detail pairs repeated panel1 ids by document order`() {
        val tabs = (1..7).joinToString("\n") {
            """<div class="module-tab-item tab-item"><span>线路$it</span></div>"""
        }
        val panels = (1..7).joinToString("\n") { index ->
            val sid = 10 + index
            """<div class="module-play-list" id="panel1"><a class="module-play-list-link" href="/vodplay/7206-$sid-1.html"><span>第${index}集</span></a></div>"""
        }
        val html = """
            <div class="module-info-heading"><h1>重复面板</h1></div>
            <div class="module-tab-items-box">$tabs</div>
            $panels
        """.trimIndent()
        val groups = (detailOf(html) as VodDetailResult.Success).detail
        val sourceGroups = (groups.sourcesState as VodAsyncSourcesState.Loaded).groups
        assertEquals(7, sourceGroups.size)
        assertEquals((1..7).map { "线路$it" }, sourceGroups.map { it.displayName })
        assertEquals((11..17).map { "sid-$it" }, sourceGroups.map { it.sourceId })
    }

    @Test
    fun `detail poster is scoped to poster block`() {
        val html = """
            <div class="module-info-heading"><h1>无海报</h1></div>
            <div class="module-info-poster"><img data-original="/upload/load.gif"></div>
            <div class="recommend"><img data-original="https://cdn.example.invalid/other.jpg"></div>
            <div class="module-play-list"><a class="module-play-list-link" href="/vodplay/7206-1-1.html">第1集</a></div>
        """.trimIndent()
        val detail = (detailOf(html) as VodDetailResult.Success).detail
        assertEquals("", detail.posterUrl)
    }

    @Test
    fun `rejected data-original poster never falls back to src or later images`() {
        val catalogHtml = """
            <div class="module-poster-items">
              <a class="module-poster-item module-item" href="/voddetail/7301.html" title="HTTP 主海报">
                <div class="module-item-pic">
                  <img data-original="http://cdn.example.invalid/p.jpg" src="https://img.example.invalid/other-logo.png">
                  <img data-original="https://img.example.invalid/later.jpg" src="/xfyspic/logo1.png">
                </div>
              </a>
              <a class="module-poster-item module-item" href="/voddetail/7302.html" title="Logo 占位">
                <div class="module-item-pic">
                  <img data-original="http://cdn.example.invalid/p2.jpg" src="/xfyspic/logo1.png">
                </div>
              </a>
            </div>
        """.trimIndent()
        val page = XifangCatalogParser.parseCategoryPage(catalogHtml, "xifang", "dianying", 1)
        assertTrue(page is VodPageResult.Success)
        assertEquals(listOf("7301", "7302"), (page as VodPageResult.Success).works.map { it.workId })
        assertEquals(listOf("", ""), page.works.map { it.posterUrl })

        val detailHtml = """
            <div class="module-info-heading"><h1>HTTP 海报</h1></div>
            <div class="module-info-poster">
              <img data-original="http://cdn.example.invalid/p.jpg" src="https://img.example.invalid/other-logo.png">
              <img data-original="https://img.example.invalid/later.jpg" src="/xfyspic/logo1.png">
            </div>
            <div class="module-play-list">
              <a class="module-play-list-link" href="/vodplay/7206-11-101.html">第1集</a>
            </div>
        """.trimIndent()
        val detail = (detailOf(detailHtml) as VodDetailResult.Success).detail
        assertEquals("", detail.posterUrl)
    }
}
