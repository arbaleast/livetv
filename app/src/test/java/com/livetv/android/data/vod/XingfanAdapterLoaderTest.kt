package com.livetv.android.data.vod

import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodSearchPageResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 全部使用脱敏合成响应，不含任何真实抓包正文或第三方流地址。 */
class XingfanAdapterLoaderTest {

    private fun playPageHtml(aggregateId: String) =
        """<script>var zanpiancms_player={"url":"$aggregateId"};</script>"""

    private fun resolveJson(vararg lines: String, extra: String = ""): String =
        """{"region":"CN"$extra,"lines":[${lines.joinToString(",")}]}"""

    private fun line(url: String, priority: Int, signed: Boolean = false) =
        """{"url":"$url","cleanUrl":"https://back.playerla.com/clean.m3u8?url=x","smartUrl":"","priority":$priority,"skipCleaner":false,"groupCode":"lzm3u8","signed":$signed}"""

    private fun ref() = VodEpisodeRef(
        siteKey = "xingfan",
        workId = "gongfu2026",
        sourceId = "1",
        episodeId = "1-1",
        playPageUrl = "https://www.xingfan.cc/xijupian/gongfu2026/1-1.html",
        providerId = "xingfan",
    )

    private fun fetcherOf(vararg responses: Pair<String, XingfanHttpResult>) =
        XingfanHttpFetcher { url ->
            responses.firstOrNull { it.first == url }?.second
                ?: XingfanHttpResult(404, "", emptyMap())
        }

    private fun ok(body: String) = XingfanHttpResult(200, body, emptyMap())

    private fun adapter(fetcher: XingfanHttpFetcher) = XingfanSourceAdapter(
        fetcher = fetcher,
        clockMs = { 1_000L },
        fallbackTtlMs = 60_000L,
    )

    @Test
    fun `adapter resolves play page to direct https lines in priority order`() {
        val ref = ref()
        val pageUrl = ref.playPageUrl!!
        val resolveUrl = XingfanSiteProfile.RESOLVE_ENDPOINT + "?id=AGG001"
        val fetcher = fetcherOf(
            pageUrl to ok(playPageHtml("AGG001")),
            resolveUrl to ok(
                resolveJson(
                    line("https://v1.example.test/a.m3u8", 20),
                    line("https://v2.example.test/b.m3u8", 19, signed = true),
                    line("https://v3.example.test/c.m3u8", 18),
                ),
            ),
        )
        val result = adapter(fetcher).resolve(ref)
        assertTrue(result is VodResolveResult.Success)
        val session = (result as VodResolveResult.Success).session
        assertEquals(2, session.candidates.size)
        assertEquals("https://v1.example.test/a.m3u8", session.candidates[0].url)
        assertEquals("https://v3.example.test/c.m3u8", session.candidates[1].url)
        assertEquals(ref, session.episodeRef)
        assertEquals(61_000L, session.expiresAtMs)
    }

    @Test
    fun `adapter uses server explicit expiry when present`() {
        val ref = ref()
        val resolveUrl = XingfanSiteProfile.RESOLVE_ENDPOINT + "?id=AGG002"
        val fetcher = fetcherOf(
            ref.playPageUrl!! to ok(playPageHtml("AGG002")),
            resolveUrl to ok(
                resolveJson(
                    line("https://v1.example.test/a.m3u8", 20),
                    extra = ",\"expireAt\":999000",
                ),
            ),
        )
        val session = (adapter(fetcher).resolve(ref) as VodResolveResult.Success).session
        assertEquals(999_000L, session.expiresAtMs)
    }

    @Test
    fun `adapter rejects challenge and html fake 200 without leaking`() {
        val ref = ref()
        val challenge = XingfanHttpResult(200, "Just a moment...", mapOf("cf-mitigated" to "challenge"))
        val fetcher = fetcherOf(ref.playPageUrl!! to challenge)
        val result = adapter(fetcher).resolve(ref)
        assertTrue(result is VodResolveResult.Failure)
        assertEquals(StreamResolveError.HTTP_FORBIDDEN, (result as VodResolveResult.Failure).error)
    }

    @Test
    fun `adapter rejects missing aggregate id and empty direct lines`() {
        val ref = ref()
        val noId = adapter(fetcherOf(ref.playPageUrl!! to ok("<html>无播放器</html>"))).resolve(ref)
        assertTrue(noId is VodResolveResult.Failure)
        assertEquals(StreamResolveError.PARSE_ERROR, (noId as VodResolveResult.Failure).error)

        val resolveUrl = XingfanSiteProfile.RESOLVE_ENDPOINT + "?id=AGG003"
        val allSigned = adapter(
            fetcherOf(
                ref.playPageUrl!! to ok(playPageHtml("AGG003")),
                resolveUrl to ok(resolveJson(line("https://v.example.test/a.m3u8", 20, signed = true))),
            ),
        ).resolve(ref)
        assertTrue(allSigned is VodResolveResult.Failure)
        assertEquals(StreamResolveError.UNSUPPORTED_SOURCE, (allSigned as VodResolveResult.Failure).error)
    }

    @Test
    fun `parseResolveLines skips malformed items and parses expiry`() {
        val a = adapter(fetcherOf())
        val json = """{"lines":[{"url":"https://a.example.test/x.m3u8","priority":5,"signed":false},"bad",{"priority":3}],"expiresIn":120}"""
        val lines = a.parseResolveLines(json)!!
        assertEquals(2, lines.size)
        assertEquals("https://a.example.test/x.m3u8", lines[0].url)
        assertEquals(5, lines[0].priority)
        assertEquals(121_000L, a.parseExpiresAtMs(json))
        assertEquals(null, a.parseResolveLines("not-json"))
    }

    @Test
    fun `parseResolveLines reads nested episode lines from real hub shape`() {
        val a = adapter(fetcherOf())
        // 真实 hub 结构：lines 嵌在 episode 内，顶层无 lines（合成占位地址）。
        val json = """{"ok":true,"episode":{"id":"AGG","lines":[{"url":"https://v1.example.test/a.m3u8","priority":20,"skipCleaner":false,"viaJsonParser":false},{"url":"https://v2.example.test/b.m3u8","priority":19,"signed":true}]}}"""
        val lines = a.parseResolveLines(json)!!
        assertEquals(2, lines.size)
        assertEquals("https://v1.example.test/a.m3u8", lines[0].url)
        assertEquals(20, lines[0].priority)
        assertEquals(false, lines[0].signed)
        assertEquals(true, lines[1].signed)
    }

    @Test
    fun `parseResolveLines falls back to top level lines and reads nested expiry`() {
        val a = adapter(fetcherOf())
        // 顶层 lines 兼容回退（旧版/合成 fixture）。
        val topLevel = """{"lines":[{"url":"https://a.example.test/x.m3u8","priority":5}]}"""
        assertEquals(1, a.parseResolveLines(topLevel)!!.size)
        // 过期字段嵌在 episode 内时也识别。
        assertEquals(222_000L, a.parseExpiresAtMs("""{"episode":{"expiresIn":221}}"""))
    }

    @Test
    fun `parseResolveLines returns null when lines missing at both levels`() {
        val a = adapter(fetcherOf())
        // ok=false 或双层都无 lines：无法解析，返回 null（→ PARSE_ERROR）。
        assertEquals(null, a.parseResolveLines("""{"ok":false,"episode":{"id":"AGG"}}"""))
        assertEquals(null, a.parseResolveLines("""{"ok":true,"episode":{}}"""))
        assertEquals(null, a.parseResolveLines("""{}"""))
    }

    @Test
    fun `adapter maps http statuses into graded failures with diagnostic codes`() {
        val expectations = listOf(
            Triple(401, StreamResolveError.AUTH_UNAVAILABLE, "auth_unavailable"),
            Triple(403, StreamResolveError.HTTP_FORBIDDEN, "http_forbidden"),
            Triple(404, StreamResolveError.HTTP_NOT_FOUND, "http_not_found"),
            Triple(429, StreamResolveError.HTTP_RATE_LIMITED, "http_429"),
            Triple(500, StreamResolveError.NETWORK_ERROR, "http_5xx"),
            Triple(502, StreamResolveError.NETWORK_ERROR, "http_5xx"),
            Triple(503, StreamResolveError.NETWORK_ERROR, "http_5xx"),
        )
        for ((status, expectedError, expectedDetail) in expectations) {
            val result = adapter(
                fetcherOf(ref().playPageUrl!! to XingfanHttpResult(status, "", emptyMap())),
            ).resolve(ref())
            assertTrue("status=$status", result is VodResolveResult.Failure)
            result as VodResolveResult.Failure
            assertEquals("status=$status", expectedError, result.error)
            assertEquals("status=$status", expectedDetail, result.detailCode)
            assertEquals("status=$status", status, result.httpCode)
        }
    }

    @Test
    fun `adapter maps challenge and transport failures without leaking`() {
        val ref = ref()
        val challenge = adapter(
            fetcherOf(ref.playPageUrl!! to XingfanHttpResult(200, "Just a moment", emptyMap())),
        ).resolve(ref) as VodResolveResult.Failure
        assertEquals(StreamResolveError.HTTP_FORBIDDEN, challenge.error)
        assertEquals("safety_rejected", challenge.detailCode)

        val rejected = adapter(
            XingfanHttpFetcher { throw XingfanControlRejectedException("blocked") },
        ).resolve(ref) as VodResolveResult.Failure
        assertEquals(StreamResolveError.HTTP_FORBIDDEN, rejected.error)
        assertEquals("safety_rejected", rejected.detailCode)
        assertEquals(null, rejected.httpCode)
        assertFalse(rejected.message.contains("blocked"))

        val tooLarge = adapter(
            XingfanHttpFetcher { throw XingfanBodyTooLargeException() },
        ).resolve(ref) as VodResolveResult.Failure
        assertEquals(StreamResolveError.PARSE_ERROR, tooLarge.error)
        assertEquals("body_too_large", tooLarge.detailCode)

        val timeout = adapter(
            XingfanHttpFetcher { throw java.net.SocketTimeoutException() },
        ).resolve(ref) as VodResolveResult.Failure
        assertEquals(StreamResolveError.NETWORK_ERROR, timeout.error)
        assertEquals("timeout", timeout.detailCode)

        val io = adapter(
            XingfanHttpFetcher { throw java.io.IOException() },
        ).resolve(ref) as VodResolveResult.Failure
        assertEquals(StreamResolveError.NETWORK_ERROR, io.error)
        assertEquals("network_error", io.detailCode)
    }

    @Test
    fun `concurrent resolves with different statuses never cross contaminate`() {
        val refA = ref().copy(workId = "a", playPageUrl = "https://www.xingfan.cc/xijupian/a/1-1.html")
        val refB = ref().copy(workId = "b", playPageUrl = "https://www.xingfan.cc/xijupian/b/1-1.html")
        val started = java.util.concurrent.CountDownLatch(2)
        val release = java.util.concurrent.CountDownLatch(1)
        val fetcher = XingfanHttpFetcher { url ->
            started.countDown()
            release.await(2, java.util.concurrent.TimeUnit.SECONDS)
            if (url.contains("/a/")) XingfanHttpResult(404, "", emptyMap())
            else XingfanHttpResult(500, "", emptyMap())
        }
        val shared = adapter(fetcher)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val futureA = pool.submit(java.util.concurrent.Callable { shared.resolve(refA) })
            val futureB = pool.submit(java.util.concurrent.Callable { shared.resolve(refB) })
            assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS))
            release.countDown()
            val a = futureA.get(2, java.util.concurrent.TimeUnit.SECONDS) as VodResolveResult.Failure
            val b = futureB.get(2, java.util.concurrent.TimeUnit.SECONDS) as VodResolveResult.Failure
            assertEquals(StreamResolveError.HTTP_NOT_FOUND, a.error)
            assertEquals(404, a.httpCode)
            assertEquals("http_not_found", a.detailCode)
            assertEquals(StreamResolveError.NETWORK_ERROR, b.error)
            assertEquals(500, b.httpCode)
            assertEquals("http_5xx", b.detailCode)
        } finally {
            pool.shutdownNow()
        }
    }

    private fun categoryCard(path: String, title: String) =
        """<div class="proto-rim group"><a href="$path" title="$title"><img src="https://post.example.test/a.jpg"/></a></div>"""

    @Test
    fun `loader maps http, unknown category and challenge into graded failures`() {
        val loader = XingfanCatalogLoader(fetcher = fetcherOf())
        val unknown = loader.loadPage("not-a-category", 1)
        assertTrue(unknown is VodPageResult.PageError)
        assertEquals(VodLoadError.PARSE, (unknown as VodPageResult.PageError).error)

        val forbidden = XingfanCatalogLoader(
            fetcher = fetcherOf(
                XingfanSiteProfile.pageUrl("dianshiju", 1) to XingfanHttpResult(403, "", emptyMap()),
            ),
        ).loadPage("dianshiju", 1)
        assertTrue(forbidden is VodPageResult.PageError)
        assertEquals(VodLoadError.UPSTREAM, (forbidden as VodPageResult.PageError).error)

        val html = categoryCard("/dianshiju/shanhe/", "山河") +
            """<a href="/dianshiju/index-2.html">下一页</a>"""
        val success = XingfanCatalogLoader(
            fetcher = fetcherOf(XingfanSiteProfile.pageUrl("dianshiju", 1) to ok(html)),
        ).loadPage("dianshiju", 1) as VodPageResult.Success
        assertEquals(1, success.works.size)
        assertTrue(success.hasMore)
    }

    @Test
    fun `site profile validates against its own registry`() {
        val validator = com.livetv.android.domain.vod.VodSiteProfileValidator
        assertTrue(
            validator.validate(
                XingfanSiteProfile.profile(),
                XingfanSiteProfile.registry(),
            ) is com.livetv.android.domain.vod.VodSiteProfileValidator.Result.Accepted,
        )
        assertEquals("https://www.xingfan.cc/dianshiju/index-2.html", XingfanSiteProfile.pageUrl("dianshiju", 2))
        assertEquals("https://www.xingfan.cc/dianshiju/", XingfanSiteProfile.pageUrl("dianshiju", 1))
        assertEquals("dianying", XingfanSiteProfile.CATEGORY_MOVIE)
        assertEquals("https://www.xingfan.cc/dianying/", XingfanSiteProfile.pageUrl(XingfanSiteProfile.CATEGORY_MOVIE, 1))
        assertEquals("https://www.xingfan.cc/dianying/index-2.html", XingfanSiteProfile.pageUrl(XingfanSiteProfile.CATEGORY_MOVIE, 2))
    }

    @Test
    fun `search url uses query param on page 1 and path paging with escaped slash and hyphen on page 2+`() {
        assertEquals(
            "https://www.xingfan.cc/search/?wd=%E6%8C%87%E7%8E%AF%E7%8E%8B",
            XingfanSiteProfile.searchPageUrl("指环王", 1),
        )
        assertEquals(
            "https://www.xingfan.cc/search/%E4%BA%BA-2.html",
            XingfanSiteProfile.searchPageUrl("人", 2),
        )
        // 含空格、斜杠与连字符的关键词在第 2 页路径段必须百分号转义，避免破坏 -2.html 分隔符。
        assertEquals(
            "https://www.xingfan.cc/search/A%20B%2FC%2DD-3.html",
            XingfanSiteProfile.searchPageUrl(" A B/C-D ", 3),
        )
    }

    @Test
    fun `loader searchPage maps blank query challenge and valid search html`() {
        val blank = XingfanCatalogLoader(fetcher = fetcherOf()).searchPage("   ", 1)
        assertTrue(blank is VodSearchPageResult.PageError)
        assertEquals(VodLoadError.PARSE, (blank as VodSearchPageResult.PageError).error)

        val p1Url = XingfanSiteProfile.searchPageUrl("人", 1)
        val p2Url = XingfanSiteProfile.searchPageUrl("人", 2)
        val challenge = XingfanCatalogLoader(
            fetcher = fetcherOf(p1Url to XingfanHttpResult(403, "", mapOf("cf-mitigated" to "challenge"))),
        ).searchPage("人", 1)
        assertTrue(challenge is VodSearchPageResult.PageError)
        assertEquals(VodLoadError.UPSTREAM, (challenge as VodSearchPageResult.PageError).error)

        val p2Html = """
            <main>
              <span class="text-xs">共 25 个</span>
              <a href="/juqingpian/sample2/" class="rim-card">
                <img src="https://post.example.test/s2.jpg" alt="测试第二页">
                <span class="vtag">剧情片</span>
                <p>测试第二页</p><p>2025</p>
              </a>
              <div class="pagination-wrap"></div>
            </main>
        """.trimIndent()
        val p2Res = XingfanCatalogLoader(fetcher = fetcherOf(p2Url to ok(p2Html)))
            .searchPage("人", 2) as VodSearchPageResult.Success
        assertEquals(2, p2Res.page)
        assertEquals(1, p2Res.works.size)
        assertEquals("测试第二页", p2Res.works[0].title)
        assertEquals(25, p2Res.totalCount)
        assertFalse(p2Res.hasMore)
    }
}
