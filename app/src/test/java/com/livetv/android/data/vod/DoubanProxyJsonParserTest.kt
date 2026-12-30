package com.livetv.android.data.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 3 豆瓣代理 JSON 契约解析：成功、清洗、错误映射与缓存头。 */
class DoubanProxyJsonParserTest {

    @Test
    fun `search parses items and skips invalid entries`() {
        val body = """
            {
              "schema_version": 1,
              "items": [
                {
                  "douban_id": "1292052",
                  "media_type": "movie",
                  "title": "肖申克的救赎",
                  "original_title": "The Shawshank Redemption",
                  "year": 1994,
                  "directors": ["弗兰克·德拉邦特"],
                  "actors": ["蒂姆·罗宾斯"],
                  "imdb_id": "TT0111161",
                  "rating": 9.7,
                  "rating_count": 2900000,
                  "aka": ["刺激1995"]
                },
                {"douban_id": "12", "title": "短 ID 跳过"},
                {"douban_id": "123456", "title": null},
                {"douban_id": "654321", "media_type": "tv", "title": "无评分"}
              ]
            }
        """.trimIndent()
        val result = DoubanProxyJsonParser.parseSearchResponse(body, "private, max-age=3600")
        assertTrue(result is DoubanTransportResult.SearchSuccess)
        val success = result as DoubanTransportResult.SearchSuccess
        assertEquals(2, success.items.size)
        assertEquals("1292052", success.items[0].doubanId)
        assertEquals("tt0111161", success.items[0].imdbId)
        assertEquals(9.7, success.items[0].rating ?: 0.0, 0.0)
        assertEquals(listOf("刺激1995"), success.items[0].aka)
        assertEquals(3600L, success.maxAgeSeconds)
    }

    @Test
    fun `search empty list and invalid schema are handled`() {
        val empty = DoubanProxyJsonParser.parseSearchResponse("""{"schema_version":1,"items":[]}""")
        assertTrue(empty is DoubanTransportResult.SearchSuccess)
        assertEquals(0, (empty as DoubanTransportResult.SearchSuccess).items.size)

        assertTrue(
            DoubanProxyJsonParser.parseSearchResponse("""{"schema_version":2,"items":[]}""") is
                DoubanTransportResult.ParseError,
        )
        assertTrue(
            DoubanProxyJsonParser.parseSearchResponse("not-json") is
                DoubanTransportResult.ParseError,
        )
    }

    @Test
    fun `subject cleans nulls ratings years imdb and positive counters`() {
        val body = """
            {
              "schema_version": 1,
              "douban_id": "1292052",
              "media_type": "movie",
              "title": "肖申克的救赎",
              "original_title": null,
              "summary": null,
              "year": 1800,
              "rating": 11.0,
              "rating_count": 0,
              "episode_count": -1,
              "season_number": 0,
              "fetched_at": 0,
              "imdb_id": "bad",
              "countries": ["美国"],
              "directors": ["弗兰克·德拉邦特"]
            }
        """.trimIndent()
        val result = DoubanProxyJsonParser.parseSubjectResponse(body)
        assertTrue(result is DoubanTransportResult.SubjectSuccess)
        val subject = (result as DoubanTransportResult.SubjectSuccess).subject
        assertNull("JSON null 不得变成字面量 null", subject.originalTitle)
        assertNull(subject.summary)
        assertNull(subject.year)
        assertNull(subject.rating)
        assertNull(subject.ratingCount)
        assertNull(subject.episodeCount)
        assertNull(subject.seasonNumber)
        assertNull(subject.fetchedAt)
        assertNull(subject.imdbId)
        assertEquals(listOf("美国"), subject.countries)
    }

    @Test
    fun `subject keeps valid boundaries and normalizes imdb`() {
        val body = """
            {
              "schema_version": 1,
              "douban_id": "1292052",
              "media_type": "movie",
              "title": "边界片名",
              "year": 1888,
              "rating": 10.0,
              "rating_count": 12,
              "episode_count": 3,
              "season_number": 1,
              "fetched_at": 123456,
              "imdb_id": "TT0111161"
            }
        """.trimIndent()
        val result = DoubanProxyJsonParser.parseSubjectResponse(body)
        val subject = (result as DoubanTransportResult.SubjectSuccess).subject
        assertEquals(1888, subject.year)
        assertEquals(10.0, subject.rating ?: 0.0, 0.0)
        assertEquals("tt0111161", subject.imdbId)
        assertEquals(12, subject.ratingCount)
        assertEquals(3, subject.episodeCount)
        assertEquals(1, subject.seasonNumber)
        assertEquals(123456L, subject.fetchedAt)
    }

    @Test
    fun `error mapping covers auth not found bad request rate limit block parse and timeouts`() {
        assertTrue(
            DoubanProxyJsonParser.parseErrorResponse(
                401,
                """{"schema_version":1,"error":{"code":"PROXY_AUTH_FAILED"}}""",
            ) is DoubanTransportResult.AuthError,
        )
        assertTrue(
            DoubanProxyJsonParser.parseErrorResponse(
                403,
                """{"error":{"code":"PROXY_AUTH_FAILED"}}""",
            ) is DoubanTransportResult.AuthError,
        )
        assertTrue(
            DoubanProxyJsonParser.parseErrorResponse(
                404,
                """{"error":{"code":"SUBJECT_NOT_FOUND"}}""",
            ) == DoubanTransportResult.NotFound,
        )
        assertTrue(
            DoubanProxyJsonParser.parseErrorResponse(
                400,
                """{"error":{"code":"INVALID_PARAM"}}""",
            ) == DoubanTransportResult.InvalidRequest,
        )

        val rateByHeader = DoubanProxyJsonParser.parseErrorResponse(
            429,
            """{"error":{"code":"UPSTREAM_RATE_LIMITED","retry_after_sec":30}}""",
            retryAfterHeader = "120",
        )
        assertTrue(rateByHeader is DoubanTransportResult.RateLimited)
        assertEquals(120L, (rateByHeader as DoubanTransportResult.RateLimited).retryAfterSec)

        assertTrue(
            DoubanProxyJsonParser.parseErrorResponse(
                503,
                """{"error":{"code":"UPSTREAM_BLOCKED"}}""",
            ) is DoubanTransportResult.Blocked,
        )
        assertTrue(
            DoubanProxyJsonParser.parseErrorResponse(403, "<html>blocked</html>") is
                DoubanTransportResult.Blocked,
        )
        assertTrue(
            DoubanProxyJsonParser.parseErrorResponse(
                502,
                """{"error":{"code":"UPSTREAM_PARSE_ERROR"}}""",
            ) == DoubanTransportResult.ParseError,
        )
        val timeout = DoubanProxyJsonParser.parseErrorResponse(504, "")
        assertTrue(timeout is DoubanTransportResult.TransientError)
        assertEquals(
            DoubanProxyErrorCode.UPSTREAM_TIMEOUT,
            (timeout as DoubanTransportResult.TransientError).code,
        )
        val unavailable = DoubanProxyJsonParser.parseErrorResponse(
            503,
            """{"error":{"code":"UPSTREAM_UNAVAILABLE"}}""",
        )
        assertTrue(unavailable is DoubanTransportResult.TransientError)
    }

    @Test
    fun `cache control parses max age and rejects no-store`() {
        assertEquals(1800L, DoubanProxyJsonParser.parseMaxAgeSeconds("private, max-age=1800"))
        assertNull(DoubanProxyJsonParser.parseMaxAgeSeconds("no-store, max-age=1800"))
        assertNull(DoubanProxyJsonParser.parseMaxAgeSeconds(null))
        assertEquals(120L, DoubanProxyJsonParser.parseRetryAfterSeconds("120"))
    }
}
