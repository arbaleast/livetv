package com.livetv.android.data.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 桌面详情页零依赖解析：JSON-LD 清洗、#info 补充字段与反爬拦截映射。 */
class DoubanHtmlSubjectParserTest {

    private fun success(result: DoubanTransportResult): DoubanRawSubject {
        assertTrue("期望 SubjectSuccess，实际为 $result", result is DoubanTransportResult.SubjectSuccess)
        return (result as DoubanTransportResult.SubjectSuccess).subject
    }

    @Test
    fun `movie html parses json ld with raw control chars and info block`() {
        val html = """
            <html><head><title>肖申克的救赎</title>
            <script type="application/ld+json">
            {
              "@type": "Movie",
              "name": "肖申克的救赎",
              "description": "第一行简介
            第二行	结尾©豆瓣",
              "aggregateRating": {
                "ratingValue": "9.7",
                "ratingCount": "2900000"
              },
              "director": [{"@type": "Person", "name": "弗兰克·德拉邦特"}],
              "actor": [
                {"@type": "Person", "name": "蒂姆·罗宾斯 &amp; 摩根·弗里曼"},
                {"@type": "Person", "name": "鲍勃·冈顿"}
              ],
              "genre": ["剧情", "犯罪"],
              "datePublished": "1994-09-10",
              "image": "https://img.example.test/shawshank.jpg"
            }
            </script>
            </head>
            <body>
            <div id="info">
              <span>IMDb:</span> tt0111161
              <span>又名:</span> 刺激1995 / 月黑高飞 &amp; 高墙
            </div>
            </body></html>
        """.trimIndent()

        val subject = success(
            DoubanHtmlSubjectParser.parse("1292052", DoubanHttpResponse(status = 200, body = html)),
        )
        assertEquals("1292052", subject.doubanId)
        assertEquals(DoubanMediaType.MOVIE, subject.mediaType)
        assertEquals("肖申克的救赎", subject.title)
        assertEquals(9.7, subject.rating ?: 0.0, 0.0)
        assertEquals(2900000, subject.ratingCount)
        assertEquals("第一行简介 第二行 结尾", subject.summary)
        assertEquals(listOf("弗兰克·德拉邦特"), subject.directors)
        assertEquals(listOf("蒂姆·罗宾斯 & 摩根·弗里曼", "鲍勃·冈顿"), subject.actors)
        assertEquals(listOf("剧情", "犯罪"), subject.genres)
        assertEquals(1994, subject.year)
        assertEquals("tt0111161", subject.imdbId)
        assertEquals(listOf("刺激1995", "月黑高飞 & 高墙"), subject.aka)
        assertNull(subject.episodeCount)
        assertFalse("严禁透出图片 URL", subject.toString().contains("img.example"))
    }

    @Test
    fun `tv html parses type episode count and normalizes rating`() {
        val html = """
            <html><head><script type="application/ld+json">
            {
              "@type": "TVSeries",
              "name": "示例剧集",
              "description": "剧集简介",
              "aggregateRating": {"ratingValue": "8.5", "ratingCount": "1234"},
              "director": {"name": "导演甲"},
              "actor": {"name": "演员乙"},
              "genre": "悬疑",
              "datePublished": "2020-01-02"
            }
            </script></head>
            <body>
              <span>IMDb:</span> TT1234567
              <span>又名:</span> 别名甲 / 别名乙
              <span>集数:</span> 12
            </body></html>
        """.trimIndent()

        val subject = success(
            DoubanHtmlSubjectParser.parse("1000001", DoubanHttpResponse(status = 200, body = html)),
        )
        assertEquals(DoubanMediaType.TV, subject.mediaType)
        assertEquals("示例剧集", subject.title)
        assertEquals(8.5, subject.rating ?: 0.0, 0.0)
        assertEquals(1234, subject.ratingCount)
        assertEquals(listOf("导演甲"), subject.directors)
        assertEquals(listOf("演员乙"), subject.actors)
        assertEquals(listOf("悬疑"), subject.genres)
        assertEquals(2020, subject.year)
        assertEquals(12, subject.episodeCount)
        assertEquals("tt1234567", subject.imdbId)
        assertEquals(listOf("别名甲", "别名乙"), subject.aka)
    }

    @Test
    fun `unknown ld type with positive episode count becomes tv`() {
        val html = """
            <script type="application/ld+json">
            {"@type": "CreativeWork", "name": "未知类型", "datePublished": "2021"}
            </script>
            <span>集数:</span> 24
        """.trimIndent()
        val subject = success(DoubanHtmlSubjectParser.parse("1000002", html))
        assertEquals(DoubanMediaType.TV, subject.mediaType)
        assertEquals(24, subject.episodeCount)
    }

    @Test
    fun `missing rating fields become null and null string trap is rejected`() {
        val emptyRating = """
            <script type="application/ld+json">
            {
              "@type": "Movie",
              "name": "未开分电影",
              "description": "null",
              "aggregateRating": {"ratingValue": "", "ratingCount": "0"},
              "director": [{"name": "null"}],
              "actor": [],
              "datePublished": "1800-01-01"
            }
            </script>
        """.trimIndent()
        val first = success(DoubanHtmlSubjectParser.parse("1000003", emptyRating))
        assertNull(first.rating)
        assertNull(first.ratingCount)
        assertNull(first.summary)
        assertTrue(first.directors.isEmpty())
        assertNull("非法年份必须丢弃", first.year)

        val zeroRating = """
            <script type="application/ld+json">
            {
              "@type": "Movie",
              "name": "零分电影",
              "aggregateRating": {"ratingValue": "0", "ratingCount": "55"}
            }
            </script>
        """.trimIndent()
        val second = success(DoubanHtmlSubjectParser.parse("1000004", zeroRating))
        assertNull(second.rating)
        assertEquals(55, second.ratingCount)
    }

    @Test
    fun `missing json ld returns parse error`() {
        val result = DoubanHtmlSubjectParser.parse(
            "1000005",
            DoubanHttpResponse(status = 200, body = "<html><body>没有结构化数据</body></html>"),
        )
        assertTrue(result == DoubanTransportResult.ParseError)

        val invalid = DoubanHtmlSubjectParser.parse(
            "1000005",
            DoubanHttpResponse(
                status = 200,
                body = """<script type="application/ld+json">{not json}</script>""",
            ),
        )
        assertTrue(invalid == DoubanTransportResult.ParseError)
    }

    @Test
    fun `anti scraping redirects statuses and bodies map to blocked or limited`() {
        val blockedLocations = listOf(
            "https://sec.douban.com/captcha?x=1",
            "https://accounts.douban.com/passport/login",
            "https://movie.douban.com/misc/sorry?url=1",
        )
        blockedLocations.forEach { location ->
            val result = DoubanHtmlSubjectParser.parse(
                "1292052",
                DoubanHttpResponse(status = 302, headers = mapOf("Location" to location)),
            )
            assertTrue("302 -> $location 必须 Blocked", result is DoubanTransportResult.Blocked)
        }

        listOf(403, 418).forEach { status ->
            val result = DoubanHtmlSubjectParser.parse(
                "1292052",
                DoubanHttpResponse(status = status, body = "<html>whatever</html>"),
            )
            assertTrue("$status 必须 Blocked", result is DoubanTransportResult.Blocked)
        }

        val bodyBlocked = listOf(
            "<html><head><title>禁止访问</title></head><body>sec.douban.com</body></html>",
            "<html><body>检测到有异常请求，请稍后再试</body></html>",
            "<html><head><title>登录豆瓣</title></head></html>",
        )
        bodyBlocked.forEach { body ->
            val result = DoubanHtmlSubjectParser.parse(
                "1292052",
                DoubanHttpResponse(status = 200, body = body),
            )
            assertTrue("200 反爬正文必须 Blocked", result is DoubanTransportResult.Blocked)
        }

        val limited = DoubanHtmlSubjectParser.parse(
            "1292052",
            DoubanHttpResponse(
                status = 429,
                headers = mapOf("Retry-After" to "120"),
            ),
        )
        assertTrue(limited is DoubanTransportResult.RateLimited)
        assertEquals(120L, (limited as DoubanTransportResult.RateLimited).retryAfterSec)

        val notFound = DoubanHtmlSubjectParser.parse(
            "1292052",
            DoubanHttpResponse(status = 404),
        )
        assertTrue(notFound == DoubanTransportResult.NotFound)
    }
}
