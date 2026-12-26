package com.livetv.android.data.vod

import com.livetv.android.domain.vod.DnsPinnedSocketConnector
import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodCrossSiteCandidate
import com.livetv.android.domain.vod.VodCrossSiteMatcher
import com.livetv.android.domain.vod.VodCrossSiteMediaType
import com.livetv.android.domain.vod.VodCrossSiteRequest
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodMatchStatus
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodRequestPolicy
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Wave 1 纯 JVM 回归单测：覆盖缺年份详情补全、拒单归因、Ncat22 无 token 放行与超时收敛。 */
class VodWave1MatchingAndParserFixTest {

    @Test
    fun `matcher classifies rejectReason and pre-screens missing-year candidates strictly`() {
        val req = VodCrossSiteRequest(
            title = "漫长的季节",
            year = 2023,
            mediaType = VodCrossSiteMediaType.SERIES,
            season = 1,
        )
        val missingYear = VodCrossSiteCandidate(
            siteKey = "xingfan",
            workId = "100",
            title = "漫长的季节",
            year = null,
            mediaType = VodCrossSiteMediaType.SERIES,
            payload = "100",
        )
        val wrongYear = missingYear.copy(workId = "101", year = 2020)

        val resMissing = VodCrossSiteMatcher.match(req, listOf(missingYear))
        assertEquals(VodMatchStatus.NOT_FOUND, resMissing.status)
        assertEquals("year_missing", resMissing.rejectReason)
        assertTrue(VodCrossSiteMatcher.isExactCandidateExceptMissingYear(req, missingYear))

        val resWrongYear = VodCrossSiteMatcher.match(req, listOf(wrongYear))
        assertEquals(VodMatchStatus.NOT_FOUND, resWrongYear.status)
        assertEquals("year_mismatch", resWrongYear.rejectReason)
        assertFalse(VodCrossSiteMatcher.isExactCandidateExceptMissingYear(req, wrongYear))
    }

    @Test
    fun `resolver hydrates missing year from detail once and reuses detail without second fetch`() {
        val detailCalls = AtomicInteger(0)
        val loader = object : VodCatalogLoader {
            override fun loadPage(categoryId: String, page: Int): VodPageResult =
                VodPageResult.PageError(page, VodLoadError.PARSE)

            override fun searchPage(query: String, page: Int): VodSearchPageResult =
                VodSearchPageResult.Success(
                    page = 1,
                    works = listOf(
                        VodWorkSummary(
                            siteKey = "xingfan",
                            workId = "w1",
                            categoryId = "tv",
                            title = "漫长的季节",
                            posterUrl = "",
                            detailPageUrl = "https://xingfan.example.test/tv/w1/",
                            year = null,
                        ),
                    ),
                    hasMore = false,
                )

            override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult {
                detailCalls.incrementAndGet()
                return VodDetailResult.Success(
                    VodWorkDetail(
                        siteKey = "xingfan",
                        workId = workId,
                        title = "漫长的季节",
                        posterUrl = "",
                        synopsis = "",
                        year = 2023,
                        seasons = listOf(
                            VodSeason(
                                seasonNumber = 1,
                                title = "第 1 季",
                                episodes = listOf(
                                    VodEpisode(
                                        title = "第 1 集",
                                        ref = VodEpisodeRef("xingfan", workId, "s1", "e1", "https://xingfan.example.test/p/1"),
                                    ),
                                ),
                            ),
                        ),
                    ),
                )
            }
        }

        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("xingfan"),
            catalogLoaderProvider = { loader },
        )
        val result = resolver.resolve(
            VodWorkLookupRequest(
                titleZh = "漫长的季节",
                year = 2023,
                mediaType = "tv",
                seasonNumber = 1,
                episodeNumber = 1,
                workId = "tmdb-1",
            ),
        )
        assertTrue("详情补全年份后必须命中", result is VodWorkLookupResult.Success)
        assertEquals("复核通过必须复用详情结果，严禁发第二次 loadDetail", 1, detailCalls.get())
    }

    @Test
    fun `resolver caps missing-year detail hydration at 2 candidates and rejects wrong year`() {
        val detailCalls = AtomicInteger(0)
        val loader = object : VodCatalogLoader {
            override fun loadPage(categoryId: String, page: Int): VodPageResult =
                VodPageResult.PageError(page, VodLoadError.PARSE)

            override fun searchPage(query: String, page: Int): VodSearchPageResult =
                VodSearchPageResult.Success(
                    page = 1,
                    works = (1..4).map { idx ->
                        VodWorkSummary(
                            siteKey = "xingfan",
                            workId = "w$idx",
                            categoryId = "tv",
                            title = "同名剧",
                            posterUrl = "",
                            detailPageUrl = "https://xingfan.example.test/tv/w$idx/",
                            year = null,
                        )
                    },
                    hasMore = false,
                )

            override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult {
                detailCalls.incrementAndGet()
                return VodDetailResult.Success(
                    VodWorkDetail(
                        siteKey = "xingfan",
                        workId = workId,
                        title = "同名剧",
                        posterUrl = "",
                        synopsis = "",
                        year = 2019, // 年份不符
                    ),
                )
            }
        }

        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("xingfan"),
            catalogLoaderProvider = { loader },
        )
        val result = resolver.resolve(
            VodWorkLookupRequest(
                titleZh = "同名剧",
                year = 2024,
                mediaType = "tv",
                seasonNumber = 1,
                episodeNumber = 1,
                workId = "tmdb-2",
            ),
        )
        assertTrue(result is VodWorkLookupResult.NotFound)
        assertEquals("最多查前 2 条详情补全年份", 2, detailCalls.get())
    }

    @Test
    fun `ncat22 parseSearchPage allows cards without token and rejects empty page without token`() {
        val htmlWithCardsNoToken = """
            <html><body>
              <a class="video-card" href="/detail/12345.html">
                <div class="title">测试电影</div>
                <div class="tags">中国大陆 / 2024 / 剧情</div>
              </a>
            </body></html>
        """.trimIndent()
        val ok = Ncat22Parser.parseSearchPage(htmlWithCardsNoToken, "https://ncat22.example.test")
        assertTrue(ok is Ncat22SearchParseResult.Success)
        val page = (ok as Ncat22SearchParseResult.Success).page
        assertEquals(1, page.works.size)
        assertEquals(2024, page.works.first().year)
        assertEquals("", page.token)

        val emptyNoToken = "<html><body><div>empty</div></body></html>"
        val fail = Ncat22Parser.parseSearchPage(emptyNoToken, "https://ncat22.example.test")
        assertTrue(fail is Ncat22SearchParseResult.Failure)
    }

    @Test
    fun `timeout and retry budget constants reflect Wave 1 tightening`() {
        assertEquals(3_800, DnsPinnedSocketConnector.DEFAULT_TIMEOUT_MS)
        assertEquals(8_000, VodRequestPolicy.DEFAULT_TIMEOUT_MS)
        assertEquals(3_800L, PinnedHttp1ControlClient.MAX_CONNECT_HANDSHAKE_TIMEOUT_MS)
        assertEquals(10_000L, PinnedHttp1ControlClient.MAX_RETRY_TOTAL_BUDGET_MS)
    }
}
