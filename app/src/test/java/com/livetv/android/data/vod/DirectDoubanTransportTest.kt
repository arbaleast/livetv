package com.livetv.android.data.vod

import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 直连豆瓣传输：subject_suggest、Rexxar 详情、HTML 校验路径、风控红线与 Cookie 脱敏。 */
class DirectDoubanTransportTest {

    private class MemoryKv : VodKeyValueBackend {
        private val values = HashMap<String, String?>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }
    }

    private class RecordingExecutor : DoubanHttpExecutor {
        val requests = ArrayList<DoubanHttpRequest>()
        var responder: (DoubanHttpRequest) -> DoubanHttpResponse = {
            DoubanHttpResponse(status = 200, body = "[]")
        }

        override fun execute(request: DoubanHttpRequest): DoubanHttpResponse {
            requests += request
            return responder(request)
        }
    }

    private class CountingPacer : DirectRequestPacer(
        nowMs = { 0L },
        jitterFactor = { 1.0 },
        sleepMs = {},
    ) {
        val acquires = AtomicInteger(0)
        override fun acquire() {
            acquires.incrementAndGet()
        }
    }

    private fun fakePacer(): DirectRequestPacer = DirectRequestPacer(
        nowMs = { 0L },
        jitterFactor = { 1.0 },
        sleepMs = {},
    )

    private fun transport(
        executor: RecordingExecutor,
        cookie: () -> String? = { null },
        pacer: DirectRequestPacer = fakePacer(),
        logSink: ((String) -> Unit)? = null,
    ): DirectDoubanTransport = DirectDoubanTransport(
        cookieProvider = cookie,
        httpExecutor = executor,
        pacer = pacer,
        logSink = logSink,
    )

    private fun movieJson(id: String = "1292052"): String = """
        {
          "id": "$id",
          "type": "movie",
          "title": "肖申克的救赎",
          "original_title": "The Shawshank Redemption",
          "aka": ["刺激1995", "月黑高飞"],
          "year": "1994",
          "intro": "肖申克简介 ©豆瓣",
          "rating": {"value": 9.7, "count": 2900000},
          "genres": ["剧情", "犯罪"],
          "countries": ["美国"],
          "directors": [{"name": "弗兰克·德拉邦特"}],
          "actors": [{"name": "蒂姆·罗宾斯"}, {"name": "摩根·弗里曼"}],
          "episodes_count": 0,
          "pic": {"normal": "https://img.example.test/pic.jpg"},
          "cover": {"url": "https://img.example.test/cover.jpg"}
        }
    """.trimIndent()

    private fun tvJson(id: String = "1000001"): String = """
        {
          "id": "$id",
          "type": "tv",
          "title": "示例剧集",
          "original_title": "Example Series",
          "year": "2020",
          "intro": "剧集简介",
          "rating": {"value": 8.1, "count": 900},
          "genres": ["悬疑"],
          "countries": ["中国"],
          "directors": [{"name": "导演甲"}],
          "actors": [{"name": "演员乙"}],
          "episodes_count": 12
        }
    """.trimIndent()

    private val htmlFixture = """
        <html><head><script type="application/ld+json">
        {
          "@type": "Movie",
          "name": "肖申克的救赎",
          "description": "简介 ©豆瓣",
          "aggregateRating": {"ratingValue": "9.7", "ratingCount": "2900000"},
          "director": [{"name": "弗兰克·德拉邦特"}],
          "actor": [{"name": "蒂姆·罗宾斯"}],
          "genre": ["剧情"],
          "datePublished": "1994-09-10"
        }
        </script></head>
        <body><span>IMDb:</span> tt0111161</body></html>
    """.trimIndent()

    @Test
    fun `direct transport does not claim imdb query search`() {
        assertFalse(transport(RecordingExecutor()).supportsImdbQuerySearch)
    }

    @Test
    fun `direct cold path with imdb id skips imdb suggest and only searches title`() {
        val executor = RecordingExecutor()
        executor.responder = { request ->
            when {
                request.url.contains("subject_suggest") -> DoubanHttpResponse(
                    status = 200,
                    body = """[{"id":"1292052","title":"肖申克的救赎","type":"movie","year":"1994"}]""",
                )
                request.url.contains("/rexxar/api/v2/movie/1292052") ->
                    DoubanHttpResponse(status = 200, body = movieJson())
                else -> DoubanHttpResponse(status = 404)
            }
        }
        val store = VodMetadataConfigStore(MemoryKv()).apply {
            setDoubanTransportMode(DoubanTransportMode.DIRECT)
        }
        val client = DoubanMetadataClient(
            configStore = store,
            transport = transport(executor),
            circuitBreaker = DoubanCircuitBreaker(nowMs = { 0L }, jitterFactor = { 1.0 }),
        )
        val anchor = DoubanMatchAnchor(
            workKey = "movie:100",
            mediaType = "movie",
            tmdbId = "100",
            titleZh = "肖申克的救赎",
            originalTitle = null,
            year = 1994,
            imdbId = "tt0111161",
            tmdbFingerprint = "fp",
            matcherVersion = 1,
            zhTitles = listOf("肖申克的救赎"),
            casts = emptyList(),
        )

        val result = client.matchAndFetch(anchor)
        assertTrue(result is DoubanGatewayResult.Success)
        assertEquals("P2", (result as DoubanGatewayResult.Success).matchLevel)
        assertEquals(2, executor.requests.size)
        assertTrue(executor.requests[0].url.contains("subject_suggest"))
        assertFalse("直连冷路径不得再发 tt... 的 IMDb 空搜", executor.requests[0].url.contains("tt0111161"))
        assertTrue(executor.requests[1].url.contains("/rexxar/api/v2/movie/1292052"))
    }

    @Test
    fun `subject suggest corrects media type and drops images`() {
        val executor = RecordingExecutor()
        executor.responder = {
            DoubanHttpResponse(
                status = 200,
                body = """
                    [
                      {"id":"1000001","title":"剧集误标","type":"movie","episode":"10","year":"2020",
                       "sub_title":"Episode Show","img":"https://img.example.test/pic.jpg"},
                      {"id":"1000002","title":"纯电影","type":"movie","episode":"","year":2021,
                       "sub_title":"Pure Movie"},
                      {"id":"1000003","title":"某某 第二季","type":"movie","episode":"","year":"2022"},
                      {"id":"12","title":"非法 ID","type":"movie","episode":""},
                      {"id":"1000004","title":"","type":"tv","episode":""}
                    ]
                """.trimIndent(),
            )
        }
        val result = transport(executor).search("某 剧", DoubanMediaType.TV, year = 2020)
        assertTrue(result is DoubanTransportResult.SearchSuccess)
        val items = (result as DoubanTransportResult.SearchSuccess).items
        assertEquals(3, items.size)
        assertEquals("episode 为正整数必须判为 TV", DoubanMediaType.TV, items[0].mediaType)
        assertEquals("Episode Show", items[0].originalTitle)
        assertEquals(2020, items[0].year)
        assertEquals("episode 为空且 type=movie 判为 MOVIE", DoubanMediaType.MOVIE, items[1].mediaType)
        assertEquals("Pure Movie", items[1].originalTitle)
        assertEquals("标题含第二季判为 TV", DoubanMediaType.TV, items[2].mediaType)
        assertFalse("img 字段必须被丢弃", items.toString().contains("img.example.test"))

        val request = executor.requests.single()
        assertEquals(
            "https://movie.douban.com/j/subject_suggest?q=%E6%9F%90%20%E5%89%A7",
            request.url,
        )
        assertEquals(3_000, request.timeoutMs)
        assertEquals("https://movie.douban.com/", request.headers["Referer"])
        assertEquals("application/json", request.headers["Accept"])
        assertNotNull(request.headers["User-Agent"])
    }

    @Test
    fun `subject suggest empty array returns empty success`() {
        val executor = RecordingExecutor()
        executor.responder = { DoubanHttpResponse(status = 200, body = "[]") }
        val result = transport(executor).search("空", DoubanMediaType.MOVIE)
        assertTrue(result is DoubanTransportResult.SearchSuccess)
        assertTrue((result as DoubanTransportResult.SearchSuccess).items.isEmpty())
        assertEquals(1, executor.requests.size)
    }

    @Test
    fun `rexxar detail routes by media type with required headers and parses fields`() {
        val executor = RecordingExecutor()
        executor.responder = { request ->
            if (request.url.contains("/rexxar/api/v2/movie/1292052")) {
                DoubanHttpResponse(status = 200, body = movieJson())
            } else {
                DoubanHttpResponse(status = 404)
            }
        }
        val result = transport(executor).subject("1292052", DoubanMediaType.MOVIE)
        assertTrue(result is DoubanTransportResult.SubjectSuccess)
        val subject = (result as DoubanTransportResult.SubjectSuccess).subject
        assertEquals("1292052", subject.doubanId)
        assertEquals(DoubanMediaType.MOVIE, subject.mediaType)
        assertEquals("肖申克的救赎", subject.title)
        assertEquals("The Shawshank Redemption", subject.originalTitle)
        assertEquals(listOf("刺激1995", "月黑高飞"), subject.aka)
        assertEquals(1994, subject.year)
        assertEquals("肖申克简介", subject.summary)
        assertEquals(9.7, subject.rating ?: 0.0, 0.0)
        assertEquals(2900000, subject.ratingCount)
        assertEquals(listOf("剧情", "犯罪"), subject.genres)
        assertEquals(listOf("美国"), subject.countries)
        assertEquals(listOf("弗兰克·德拉邦特"), subject.directors)
        assertEquals(listOf("蒂姆·罗宾斯", "摩根·弗里曼"), subject.actors)
        assertNull(subject.episodeCount)
        assertFalse("严禁透出图片 URL", subject.toString().contains("img.example.test"))

        val request = executor.requests.single()
        assertEquals(
            "https://m.douban.com/rexxar/api/v2/movie/1292052?ck=&for_mobile=1",
            request.url,
        )
        assertEquals(3_000, request.timeoutMs)
        assertEquals("https://m.douban.com/movie/subject/1292052/", request.headers["Referer"])
        assertEquals("https://m.douban.com", request.headers["Origin"])
        assertEquals("application/json, text/plain, */*", request.headers["Accept"])
        assertTrue(request.headers["User-Agent"]!!.contains("iPhone"))

        val tvExecutor = RecordingExecutor()
        tvExecutor.responder = { DoubanHttpResponse(status = 200, body = tvJson()) }
        val tvResult = transport(tvExecutor).subject("1000001", DoubanMediaType.TV)
        assertTrue(tvResult is DoubanTransportResult.SubjectSuccess)
        val tv = (tvResult as DoubanTransportResult.SubjectSuccess).subject
        assertEquals(DoubanMediaType.TV, tv.mediaType)
        assertEquals(12, tv.episodeCount)
        assertEquals(
            "https://m.douban.com/rexxar/api/v2/tv/1000001?ck=&for_mobile=1",
            tvExecutor.requests.single().url,
        )
    }

    @Test
    fun `unknown media type probes movie then tv only on explicit 404`() {
        val executor = RecordingExecutor()
        executor.responder = { request ->
            when {
                request.url.contains("/movie/1000001") -> DoubanHttpResponse(status = 404)
                request.url.contains("/tv/1000001") ->
                    DoubanHttpResponse(status = 200, body = tvJson())
                else -> DoubanHttpResponse(status = 404)
            }
        }
        val pacer = CountingPacer()
        val result = transport(executor, pacer = pacer)
            .subject("1000001", DoubanMediaType.UNKNOWN)
        assertTrue(result is DoubanTransportResult.SubjectSuccess)
        assertEquals(
            DoubanMediaType.TV,
            (result as DoubanTransportResult.SubjectSuccess).subject.mediaType,
        )
        assertEquals(
            listOf(
                "https://m.douban.com/rexxar/api/v2/movie/1000001?ck=&for_mobile=1",
                "https://m.douban.com/rexxar/api/v2/tv/1000001?ck=&for_mobile=1",
            ),
            executor.requests.map { it.url },
        )
        assertEquals("404 后试探 tv 共消耗两次节流", 2, pacer.acquires.get())
    }

    @Test
    fun `require imdb id routes directly to html detail with single request`() {
        val executor = RecordingExecutor()
        executor.responder = { DoubanHttpResponse(status = 200, body = htmlFixture) }
        val result = transport(executor)
            .subject("1292052", DoubanMediaType.MOVIE, requireImdbId = true)
        assertTrue(result is DoubanTransportResult.SubjectSuccess)
        val subject = (result as DoubanTransportResult.SubjectSuccess).subject
        assertEquals("tt0111161", subject.imdbId)
        assertEquals("肖申克的救赎", subject.title)
        assertEquals(1, executor.requests.size)
        val request = executor.requests.single()
        assertEquals("https://movie.douban.com/subject/1292052/", request.url)
        assertEquals(4_000, request.timeoutMs)
        assertEquals(512 * 1024, request.maxResponseBytes)
        assertTrue(request.headers["User-Agent"]!!.contains("Windows NT"))
        assertFalse(executor.urlsContainRexxar())
    }

    @Test
    fun `rexxar risk control failures never fall back to html`() {
        val scenarios: List<Pair<DoubanHttpResponse, (DoubanTransportResult) -> Boolean>> = listOf(
            DoubanHttpResponse(status = 403, body = "blocked") to { it is DoubanTransportResult.Blocked },
            DoubanHttpResponse(status = 418, body = "teapot") to { it is DoubanTransportResult.Blocked },
            DoubanHttpResponse(status = 429, headers = mapOf("Retry-After" to "60")) to {
                it is DoubanTransportResult.RateLimited && it.retryAfterSec == 60L
            },
            DoubanHttpResponse(
                status = 302,
                headers = mapOf("Location" to "https://sec.douban.com/captcha"),
            ) to { it is DoubanTransportResult.Blocked },
            DoubanHttpResponse(failure = DoubanHttpFailure.TIMEOUT) to {
                it is DoubanTransportResult.TransientError &&
                    it.code == DoubanProxyErrorCode.UPSTREAM_TIMEOUT
            },
            DoubanHttpResponse(status = 200, body = "not-json") to {
                it == DoubanTransportResult.ParseError
            },
        )
        scenarios.forEach { (response, matcher) ->
            val executor = RecordingExecutor()
            executor.responder = { response }
            val result = transport(executor).subject("1292052", DoubanMediaType.MOVIE)
            assertTrue("场景 $response 映射错误：$result", matcher(result))
            assertEquals("风控/失败不得降级补刀", 1, executor.requests.size)
            assertTrue(executor.requests.single().url.contains("/rexxar/api/v2/movie/1292052"))
        }
    }

    @Test
    fun `unknown media type blocked on movie does not probe tv`() {
        val executor = RecordingExecutor()
        executor.responder = { DoubanHttpResponse(status = 403, body = "blocked") }
        val result = transport(executor).subject("1000001", DoubanMediaType.UNKNOWN)
        assertTrue(result is DoubanTransportResult.Blocked)
        assertEquals(1, executor.requests.size)
        assertTrue(executor.requests.single().url.contains("/movie/1000001"))
    }

    @Test
    fun `redirect to sec with empty body logs redirect reason instead of too large`() {
        val executor = RecordingExecutor()
        executor.responder = {
            DoubanHttpResponse(
                status = 302,
                headers = mapOf("Location" to "https://sec.douban.com/c?url=https%3A%2F%2Fexample.test"),
                body = "",
                failure = DoubanHttpFailure.TOO_LARGE,
            )
        }
        val logs = ArrayList<String>()
        val result = transport(executor, logSink = logs::add)
            .subject("1428365", DoubanMediaType.TV, requireImdbId = true)
        assertTrue(result is DoubanTransportResult.Blocked)
        val line = logs.single()
        assertTrue(line, line.contains("op=html id=1428365"))
        assertTrue(line, line.contains("http=302"))
        assertTrue(line, line.contains("loc=sec.douban.com/c"))
        assertTrue(line, line.contains("outcome=blocked"))
        assertTrue(line, line.contains("reason=redirect_sec"))
        assertTrue(line, line.contains("bodyBytes=0"))
        assertFalse("Location query 不得进入日志", line.contains("example.test"))
    }

    @Test
    fun `cookie is cleaned and trimmed and never leaks on failure`() {
        val executor = RecordingExecutor()
        executor.responder = { DoubanHttpResponse(status = 200, body = "[]") }
        val result = transport(executor, cookie = { " bid=secret;\r\n dbcl2=token \n" })
            .search("q", DoubanMediaType.MOVIE)
        assertTrue(result is DoubanTransportResult.SearchSuccess)
        val cookie = executor.requests.single().headers["Cookie"]
        assertEquals("bid=secret; dbcl2=token", cookie)
        assertFalse(cookie!!.contains("\r"))
        assertFalse(cookie.contains("\n"))

        val blank = RecordingExecutor()
        blank.responder = { DoubanHttpResponse(status = 200, body = "[]") }
        transport(blank, cookie = { "   " }).search("q", DoubanMediaType.MOVIE)
        assertNull(blank.requests.single().headers["Cookie"])

        val failing = RecordingExecutor()
        failing.responder = { throw IllegalStateException("boom cookie=bid=secret") }
        val failed = transport(failing, cookie = { "bid=secret" })
            .subject("1292052", DoubanMediaType.MOVIE)
        assertTrue(failed is DoubanTransportResult.TransientError)
        assertFalse("错误结果不得泄露 Cookie", failed.toString().contains("bid=secret"))
    }

    @Test
    fun `invalid douban id returns invalid request without http or pacing`() {
        val executor = RecordingExecutor()
        val pacer = CountingPacer()
        val transport = transport(executor, pacer = pacer)
        listOf("not-an-id", "123", "1234567890123").forEach { id ->
            assertTrue(
                transport.subject(id, DoubanMediaType.MOVIE) == DoubanTransportResult.InvalidRequest,
            )
            assertTrue(
                transport.subject(id, DoubanMediaType.MOVIE, requireImdbId = true) ==
                    DoubanTransportResult.InvalidRequest,
            )
        }
        assertTrue(
            transport.search("   ", DoubanMediaType.MOVIE) == DoubanTransportResult.InvalidRequest,
        )
        assertTrue(executor.requests.isEmpty())
        assertEquals("非法请求不得消耗节流器", 0, pacer.acquires.get())
    }

    private fun RecordingExecutor.urlsContainRexxar(): Boolean =
        requests.any { it.url.contains("/rexxar/") }
}
