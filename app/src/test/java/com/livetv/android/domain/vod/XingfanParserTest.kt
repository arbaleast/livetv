package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 全部使用脱敏合成 HTML，不含任何真实抓包正文或第三方流地址。 */
class XingfanParserTest {

    private fun card(path: String, title: String, poster: String): String =
        """<div class="proto-rim group"><a href="$path" title="$title"><img src="$poster"/></a></div>"""

    @Test
    fun `category page parses four column cards and paging link`() {
        val html = listOf(
            card("/dianshiju/shanhe/", "山河", "https://post.example.test/a.jpg"),
            card("/xijupian/gongfu2026/", "功夫2026", "https://post.example.test/b.jpg"),
            card("/dongman/xingchen/", "星辰", "https://post.example.test/c.jpg"),
            card("/zongyi/huaxin/", "华心", "https://post.example.test/d.jpg"),
            """<a href="/dianshiju/index-2.html">下一页</a>""",
        ).joinToString("\n")
        val result = XingfanParser.parseCategoryPage(html, "xingfan", "dianshiju", 1)
        assertTrue(result is VodPageResult.Success)
        val success = result as VodPageResult.Success
        assertEquals(4, success.works.size)
        assertTrue(success.hasMore)
        val gongfu = success.works.first { it.workId == "gongfu2026" }
        assertEquals("功夫2026", gongfu.title)
        assertEquals("https://www.xingfan.cc/xijupian/gongfu2026/", gongfu.detailPageUrl)
        assertEquals("https://post.example.test/b.jpg", gongfu.posterUrl)
    }

    @Test
    fun `category page on last page has no more and dedupes slug`() {
        val html = card("/dianshiju/shanhe/", "山河", "https://post.example.test/a.jpg") +
            card("/dianshiju/shanhe/", "山河重复", "https://post.example.test/a2.jpg")
        val result = XingfanParser.parseCategoryPage(html, "xingfan", "dianshiju", 106) as VodPageResult.Success
        assertEquals(1, result.works.size)
        assertFalse(result.hasMore)
    }

    @Test
    fun `category page empty and malformed cards degrade without exception`() {
        val empty = XingfanParser.parseCategoryPage("<div class=\"empty\">暂无</div>", "xingfan", "dongman", 1)
        assertTrue(empty is VodPageResult.Success)
        assertTrue((empty as VodPageResult.Success).works.isEmpty())
        assertFalse(empty.hasMore)

        val malformed = """<div class="proto-rim group"><a href="/dongman/x/"></a></div>"""
        val result = XingfanParser.parseCategoryPage(malformed, "xingfan", "dongman", 1) as VodPageResult.Success
        assertTrue(result.works.isEmpty())
    }

    @Test
    fun `detail page extracts episodes with lossless ref and synopsis`() {
        val html = """
            <div class="desc">功夫2026是一部讲述武术传承与门派纷争的电视剧，主角历经磨砺终成一代宗师。</div>
            <div class="vod_play_list">
              <a href="/xijupian/gongfu2026/1-1.html">第1集</a>
              <a href="/xijupian/gongfu2026/1-2.html" title="第2集">第2集</a>
              <a href="/xijupian/gongfu2026/1-1.html">第1集重复</a>
            </div>
        """.trimIndent()
        val result = XingfanParser.parseDetailPage(
            html, "xingfan", "gongfu2026", "https://www.xingfan.cc/xijupian/gongfu2026/",
        )
        assertTrue(result is VodDetailResult.Success)
        val detail = (result as VodDetailResult.Success).detail
        assertEquals("gongfu2026", detail.workId)
        assertTrue(detail.synopsis.length >= 8)
        val loaded = detail.sourcesState as VodAsyncSourcesState.Loaded
        assertTrue(loaded.canPlayImmediately)
        val allEpisodes = loaded.groups.flatMap { it.episodes }
        assertEquals(2, allEpisodes.size)
        val first = allEpisodes.first { it.ref.episodeId == "1-1" }
        assertEquals("第1集", first.title)
        assertEquals("xingfan", first.ref.siteKey)
        assertEquals("gongfu2026", first.ref.workId)
        assertEquals("1", first.ref.sourceId)
        assertEquals("https://www.xingfan.cc/xijupian/gongfu2026/1-1.html", first.ref.playPageUrl)
        assertEquals(2, loaded.groups.sumOf { it.episodes.size })
        assertTrue(loaded.groups.all { it.providerId == "xingfan" })
    }

    @Test
    fun `detail page without desc fails parse and without episodes still succeeds`() {
        val noDesc = XingfanParser.parseDetailPage(
            """<a href="/x/1-1.html">第1集</a>""", "xingfan", "x", "https://www.xingfan.cc/x/",
        )
        assertTrue(noDesc is VodDetailResult.Failure)

        val noEpisodes = """<div class="desc">这是一部空有简介却没有任何选集链接的影视作品测试样本内容</div>"""
        val result = XingfanParser.parseDetailPage(
            noEpisodes, "xingfan", "x", "https://www.xingfan.cc/x/",
        ) as VodDetailResult.Success
        assertTrue(result.detail.seasons.isEmpty())
        assertTrue(result.detail.sourcesState is VodAsyncSourcesState.Failed)
    }

    @Test
    fun `play page extracts aggregate id and rejects malformed inline object`() {
        val valid = """
            <script>var zanpiancms_player={"player":"/","url":"CMjg0NjVfMG1hYw==",
            "next":"","name":"juhe","apiurl":"//new.playerla.com/parse?id="};</script>
        """.trimIndent()
        assertEquals("CMjg0NjVfMG1hYw==", XingfanParser.parseAggregateId(valid))
        assertNull(XingfanParser.parseAggregateId("<html>无播放器</html>"))
        assertNull(XingfanParser.parseAggregateId("var zanpiancms_player={bad;"))
    }

    private fun line(
        url: String,
        priority: Int,
        signed: Boolean = false,
        clean: String = "https://back.playerla.com/s/mjplay/api/clean.m3u8?url=x",
    ) = XingfanParser.XingfanLineEntry(
        url = url,
        cleanUrl = clean,
        smartUrl = "https://smart.example.test/x.m3u8",
        priority = priority,
        skipCleaner = false,
        groupCode = "lzm3u8",
        signed = signed,
    )

    @Test
    fun `selectLines filters signed and non https and keeps cleanUrl out of address`() {
        val entries = listOf(
            line("https://v1.example.test/a.m3u8", 20),
            line("https://v2.example.test/b.m3u8", 19, signed = true),
            line("http://v3.example.test/c.m3u8", 18),
            line("https://v4.example.test/d.m3u8", 17),
        )
        val selected = XingfanParser.selectLines(entries)
        assertEquals(2, selected.size)
        assertEquals("https://v1.example.test/a.m3u8", selected[0].url)
        assertEquals(20, selected[0].priority)
        assertEquals("https://v4.example.test/d.m3u8", selected[1].url)
        // cleanUrl 指回挑战主机却不影响直连选择；地址只取 url 字段
        assertFalse(selected.any { it.url.contains("back.playerla.com") })
        assertFalse(selected.any { it.url.contains("smart.example.test") })
        assertEquals(UrlSafetyState.VALIDATED_HTTPS, selected[0].urlSafety)
    }

    @Test
    fun `detail page parses real template shape h1 title anchored synopsis and cover poster`() {
        // 脱敏合成：复现真实模板的 DOM 结构特征（首个 img 是侧边栏缩略图、h1 标题、
        // 「剧情简介」h3 后接 p、og:image 主海报），正文与域名全部替换为保留样例。
        val html = """
            <meta property="og:image" content="https://post.example.test/main-cover.jpg" />
            <img src="https://post.example.test/side-thumb.jpg" alt="推荐" class="w-10 h-14 object-cover" />
            <h1 class="font-black leading-none">脱敏剧名2026</h1>
            <h3 class="text-xs font-800 text-white/30">剧情简介</h3>
            <p class="text-sm text-white/60 leading-relaxed">
              主角历经磨砺，<span>终成</span>一代宗师。&nbsp;影片讲述武术传承与门派纷争，
              包含多行文本与 HTML 实体。
            </p>
            <div class="vod_play_list">
              <a href="/xijupian/minxi2026/1-1.html" class="episode-link">HD高清</a>
            </div>
        """.trimIndent()
        val result = XingfanParser.parseDetailPage(
            html, "xingfan", "minxi2026", "https://www.xingfan.cc/xijupian/minxi2026/",
        )
        assertTrue(result is VodDetailResult.Success)
        val detail = (result as VodDetailResult.Success).detail
        assertEquals("脱敏剧名2026", detail.title)
        assertEquals("https://post.example.test/main-cover.jpg", detail.posterUrl)
        assertTrue(detail.synopsis.contains("主角历经磨砺"))
        assertTrue(detail.synopsis.contains("终成"))
        assertTrue(detail.synopsis.contains("一代宗师"))
        assertFalse(detail.synopsis.contains("<span>"))
        val episodes = detail.seasons.first().episodes
        assertEquals(1, episodes.size)
        assertEquals("1-1", episodes.first().ref.episodeId)
    }

    @Test
    fun `detail synopsis degrades gracefully on missing multiline and inline tags`() {
        // 缺省简介：无「剧情简介」锚点时回退旧模板 desc 容器，仍产出非空简介。
        val legacy = """<div class="desc">这是一段足够长度的旧模板简介回退样例文本内容</div>"""
        val legacyDetail = (XingfanParser.parseDetailPage(
            legacy, "xingfan", "x", "https://www.xingfan.cc/x/",
        ) as VodDetailResult.Success).detail
        assertTrue(legacyDetail.synopsis.length >= 8)

        // 多行 + 内联标签 + 实体：清洗后不保留任何标签与实体。
        val multiline = """
            <h1>换行剧名</h1>
            <h3>剧情简介</h3>
            <p class="text-sm">
              第一行 &ldquo;引用&rdquo;，
              <span>第二段</span>带内联标签，&nbsp;第三段含实体。
            </p>
        """.trimIndent()
        val detail = (XingfanParser.parseDetailPage(
            multiline, "xingfan", "x", "https://www.xingfan.cc/x/",
        ) as VodDetailResult.Success).detail
        assertTrue(detail.synopsis.contains("引用"))
        assertTrue(detail.synopsis.contains("第二段"))
        assertTrue(detail.synopsis.contains("带内联标签"))
        assertFalse(detail.synopsis.contains("<"))
        assertFalse(detail.synopsis.contains("&ldquo;"))

        // 完全无简介且无标题：维持既有 Failure(PARSE) 契约。
        val none = XingfanParser.parseDetailPage(
            """<a href="/x/1-1.html">第1集</a>""", "xingfan", "x", "https://www.xingfan.cc/x/",
        )
        assertTrue(none is VodDetailResult.Failure)
    }

    @Test
    fun `selectLines stable on equal priority and empty input`() {
        val entries = listOf(
            line("https://v1.example.test/a.m3u8", 10),
            line("https://v2.example.test/b.m3u8", 10),
        )
        val selected = XingfanParser.selectLines(entries)
        assertEquals(2, selected.size)
        assertEquals("https://v1.example.test/a.m3u8", selected[0].url)
        assertEquals("https://v2.example.test/b.m3u8", selected[1].url)
        assertTrue(XingfanParser.selectLines(emptyList()).isEmpty())
        assertTrue(XingfanParser.selectLines(listOf(line("ftp://v.example.test/x", 30))).isEmpty())
    }

    @Test
    fun `category page parses 24 real grid cards and isolates hidden list view`() {
        val gridCards = (1..24).joinToString("\n") { i ->
            val attrs = if (i % 2 == 0) {
                """class="proto-rim group" href="/guocanju/show$i/""""
            } else {
                """href="/guocanju/show$i/" class="proto-rim group""""
            }
            val imgSrc = if (i == 1) "" else "https://post.example.test/cover-$i.jpg"
            """
            <a $attrs>
              <div class="overflow-hidden mxu-ar-23 relative">
                <img src="$imgSrc" alt="样例剧$i" class="w-full h-full object-cover">
              </div>
              <div class="p-2.5">
                <p class="text-xs font-bold text-white/85 truncate mb-1">样例剧$i</p>
                <div class="flex items-center justify-between gap-2">
                  <span class="text-[11px] px-2 py-1 rounded-md bg-white/5 text-white/35">大陆</span>
                  <span class="text-xs text-white/40">2026</span>
                </div>
                <div class="flex items-center justify-between gap-2 mt-1">
                  <p class="text-[11px] text-white/55 truncate">全${i}集</p>
                </div>
              </div>
            </a>
            """.trimIndent()
        }
        // 紧随其后的隐藏 list 视图：拼入了地区/年份/类型/集数，不得污染网格卡片与海报。
        val hiddenList = """
            <div x-show="viewMode==='list'" x-cloak data-infinite-root>
              <a href="/guocanju/show1/" class="flex items-center gap-4">
                <img src="https://post.example.test/wrong-list.jpg" alt="样例剧1">
                <div>样例剧1 大陆 · 2026 · 国产剧 全24集</div>
              </a>
            </div>
            <a href="/dianshiju/index-2.html">下一页</a>
        """.trimIndent()
        // 顶部视图切换按钮同样包含 viewMode==='grid' / 'list'，不得误截断到按钮区。
        val viewToggleButtons = """
            <button :class="viewMode==='grid' ? 'on' : 'off'">网格</button>
            <button :class="viewMode==='list' ? 'on' : 'off'">列表</button>
        """.trimIndent()
        val html = """$viewToggleButtons<div x-show="viewMode==='grid'" data-infinite-root>$gridCards</div>$hiddenList"""

        val result = XingfanParser.parseCategoryPage(html, "xingfan", "dianshiju", 1) as VodPageResult.Success
        assertEquals(24, result.works.size)
        assertTrue(result.hasMore)

        val first = result.works[0]
        assertEquals("show1", first.workId)
        assertEquals("样例剧1", first.title)
        assertEquals("", first.posterUrl)
        assertEquals("全1集", first.badgeText)
        assertEquals("大陆 · 2026", first.subtitle)

        val last = result.works[23]
        assertEquals("show24", last.workId)
        assertEquals("样例剧24", last.title)
        assertEquals("https://post.example.test/cover-24.jpg", last.posterUrl)
        assertEquals("全24集", last.badgeText)
        assertEquals("大陆 · 2026", last.subtitle)
    }

    @Test
    fun `detail page prefers mxu-ar23-cover and never grabs navbar thumbnail`() {
        val html = """
            <header>
              <img src="https://post.example.test/nav-hot-thumb.jpg" alt="热门推荐" class="w-10 h-14 object-cover">
            </header>
            <meta property="og:image" content="https://post.example.test/og-backdrop.jpg" />
            <section id="hero-section">
              <div class="proto-rim relative z-10">
                <img src="https://post.example.test/poster-23.jpg" alt="规范片名" class="w-full block mxu-ar23-cover">
              </div>
              <h1>规范片名</h1>
              <span class="vtag">国产剧</span>
              <span class="vtag">悬疑</span>
              <span class="text-xs mxu-text-lavender">2026 · 大陆 · 24集 · 45</span>
              <span class="text-xs font-700 text-green-400">热播中</span>
            </section>
            <h3>剧情简介</h3>
            <p>这是一段满足长度要求的脱敏测试剧情简介正文内容。</p>
        """.trimIndent()

        val detail = (XingfanParser.parseDetailPage(
            html, "xingfan", "sample2026", "https://www.xingfan.cc/guocanju/sample2026/",
        ) as VodDetailResult.Success).detail
        assertEquals("规范片名", detail.title)
        assertEquals("https://post.example.test/poster-23.jpg", detail.posterUrl)
        assertTrue(detail.metaTags.containsAll(listOf("2026", "大陆", "24集", "国产剧", "悬疑", "热播中")))
        assertFalse(detail.metaTags.contains("45"))

        // 无 mxu-ar23-cover 且无 og:image 时，不得误抓顶部导航的 object-cover 缩略图，应优雅降级空串。
        val noCover = """
            <header><img src="https://post.example.test/nav-hot-thumb.jpg" class="w-10 h-14 object-cover"></header>
            <section id="hero-section"><h1>无图作品</h1></section>
        """.trimIndent()
        val noCoverDetail = (XingfanParser.parseDetailPage(
            noCover, "xingfan", "nocover", "https://www.xingfan.cc/guocanju/nocover/",
        ) as VodDetailResult.Success).detail
        assertEquals("", noCoverDetail.posterUrl)
    }

    @Test
    fun `detail page isolates hero play cta and parses multi source names and episodes`() {
        val html = """
            <section id="hero-section">
              <h1>双源样本</h1>
              <a href="/guocanju/dual2026/1-1.html" class="grad-btn btn-neon">立即播放</a>
            </section>
            <section id="playlist">
              <button type="button" data-tab-group="detail-lines" data-tab-target="detail_line_1">云播</button>
              <button type="button" data-tab-group="detail-lines" data-tab-target="detail_line_2">备用线</button>
              <a href="/guocanju/dual2026/1-1.html" class="glass">进入播放页</a>
              <div id="detail_line_1">
                <div id="detail_grid_1">
                  <a href="/guocanju/dual2026/1-1.html" class="episode-link">第01集</a>
                  <a href="/guocanju/dual2026/1-2.html" class="episode-link">第02集</a>
                </div>
              </div>
              <div id="detail_line_2">
                <div id="detail_grid_2">
                  <a href="/guocanju/dual2026/2-1.html" class="episode-link">第01集</a>
                </div>
              </div>
            </section>
        """.trimIndent()

        val detail = (XingfanParser.parseDetailPage(
            html, "xingfan", "dual2026", "https://www.xingfan.cc/guocanju/dual2026/",
        ) as VodDetailResult.Success).detail
        val loaded = detail.sourcesState as VodAsyncSourcesState.Loaded
        val sourceNames = loaded.groups.associate { it.sourceId to it.displayName }
        val allEpisodes = loaded.groups.flatMap { it.episodes }
        assertEquals(listOf("1", "2"), sourceNames.keys.toList())
        assertEquals("云播", sourceNames["1"])
        assertEquals("备用线", sourceNames["2"])
        assertEquals(3, allEpisodes.size)
        assertEquals("第01集", allEpisodes[0].title)
        assertEquals("1", allEpisodes[0].ref.sourceId)
        assertEquals("第02集", allEpisodes[1].title)
        assertEquals("第01集", allEpisodes[2].title)
        assertEquals("2", allEpisodes[2].ref.sourceId)
        assertFalse(allEpisodes.any { it.title == "立即播放" || it.title == "进入播放页" })
    }

    @Test
    fun `cleanText decodes middot and dash entities in title and synopsis`() {
        // 脱敏合成：标题与简介里的 &middot; / &mdash; / &hellip; 应还原为可读中文标点。
        val html = """
            <h1>脱敏剧名&amp;middot;特别篇</h1>
            <h3>剧情简介</h3>
            <p>主角历经磨砺&middot;终成宗师，前路漫漫&mdash;仍未止步，故事待续&hellip;</p>
            <div class="vod_play_list">
              <a href="/x/1-1.html" class="episode-link">第01集</a>
            </div>
        """.trimIndent()
        val detail = (XingfanParser.parseDetailPage(html, "xingfan", "mid", "https://www.xingfan.cc/x/")
            as VodDetailResult.Success).detail
        // &amp;middot; 先解成 &middot; 字面量不应残留；这里标题用双重转义验证解码顺序后仍可读。
        assertTrue(detail.synopsis.contains("·"))
        assertTrue(detail.synopsis.contains("—"))
        assertTrue(detail.synopsis.contains("…"))
        assertFalse(detail.synopsis.contains("&middot;"))
        assertFalse(detail.synopsis.contains("&mdash;"))
        assertFalse(detail.synopsis.contains("&hellip;"))
    }

    @Test
    fun `meta tags drop placeholder dash episode labels but keep meaningful tags`() {
        // 脱敏合成：元信息行混入 `--集` / `--` / `&middot;` 占位，须过滤；有效标签保留。
        val html = """
            <section id="hero-section">
              <h1>占位过滤样本</h1>
              <span class="vtag">国产剧</span>
              <span class="mxu-text-lavender">2026 &middot; 大陆 &middot; --集 &middot; -- &middot; 24集</span>
              <span class="text-green-400">热播中</span>
            </section>
            <h3>剧情简介</h3>
            <p>这是一段满足长度要求的脱敏测试剧情简介正文内容。</p>
        """.trimIndent()
        val detail = (XingfanParser.parseDetailPage(html, "xingfan", "tag", "https://www.xingfan.cc/x/")
            as VodDetailResult.Success).detail
        assertTrue(detail.metaTags.containsAll(listOf("2026", "大陆", "24集", "国产剧", "热播中")))
        assertFalse(detail.metaTags.any { it.isBlank() || it == "--集" || it == "--" || it == "集" })
        // &middot; 解码为分隔符后逐段 split，不应残留实体字面量
        assertFalse(detail.metaTags.any { it.contains("&middot;") })
    }

    @Test
    fun `search page parses 20 rim-card results strips highlight span handles empty poster and paging`() {
        val cards = (1..20).joinToString("\n") { i ->
            val src = if (i == 1) "" else "https://post.example.test/s-$i.jpg"
            val imgAlt = if (i == 2) "" else "指环王：测试片$i"
            """
            <a href="/dongman/ring$i/" class="rim-card cursor-pointer block fade-in-2 no-underline">
              <div class="relative mxu-ar-23">
                <img src="$src" alt="$imgAlt" class="w-full h-full object-cover" loading="lazy">
                <div class="absolute bottom-2 left-2">
                  <span class="vtag grad-btn text-white">动漫</span>
                </div>
              </div>
              <div class="p-2.5 relative z-10">
                <p class="text-sm font-semibold text-white/90 truncate"><span class="text-[#e879f9]">指环王</span>：测试片$i</p>
                <p class="text-xs text-white/35 font-medium">2024</p>
              </div>
            </a>
            """.trimIndent()
        }
        val html = """
            <div>搜索 "<span class="text-white/75">指环王</span>" · 找到 <span class="grad-text font-bold">35</span> 个结果</div>
            <main>
              <div class="flex items-center justify-between mb-4">
                <span class="sec-head">影视结果</span>
                <span class="text-xs">共 35 个</span>
              </div>
              <div class="grid">$cards</div>
              <div class="pagination-wrap mt-10">
                <li class="active"><span>1</span></li>
                <li><a href="/search/指环王-2.html" data="p-2">2</a></li>
                <li class="next"><a href="/search/指环王-2.html" data="p-2">下一页</a></li>
              </div>
            </main>
        """.trimIndent()

        val result = XingfanParser.parseSearchPage(html, "xingfan", 1) as VodSearchPageResult.Success
        assertEquals(20, result.works.size)
        assertEquals(35, result.totalCount)
        assertTrue(result.hasMore)

        val first = result.works[0]
        assertEquals("ring1", first.workId)
        assertEquals("指环王：测试片1", first.title)
        assertEquals("", first.posterUrl)
        assertEquals("动漫", first.badgeText)
        assertEquals("2024", first.subtitle)
        assertEquals("https://www.xingfan.cc/dongman/ring1/", first.detailPageUrl)

        // 第 2 张故意留空 img alt，验证从首段落剥离高亮 <span> 后仍还原无缝纯片名。
        val second = result.works[1]
        assertEquals("指环王：测试片2", second.title)
        assertEquals("https://post.example.test/s-2.jpg", second.posterUrl)
    }

    @Test
    fun `search page empty result returns empty list and hasMore false`() {
        val html = """
            <div>搜索 "<span>无此片名</span>" · 找到 <span class="grad-text font-bold">0</span> 个结果</div>
            <main>
              <div class="text-center">
                <p>没有找到相关内容</p>
                <button data-keyword="热门样例" class="trend-chip">热门样例</button>
              </div>
            </main>
            <div class="pagination-wrap mt-10"></div>
        """.trimIndent()

        val result = XingfanParser.parseSearchPage(html, "xingfan", 1) as VodSearchPageResult.Success
        assertTrue(result.works.isEmpty())
        assertEquals(0, result.totalCount)
        assertFalse(result.hasMore)
    }
}
