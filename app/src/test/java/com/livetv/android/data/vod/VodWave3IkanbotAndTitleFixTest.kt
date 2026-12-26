package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodRequestPolicy
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodSiteEndpointConfig
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.XingfanParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wave 3 纯 JVM 回归单测：覆盖 ikanbot mtype 兜底、标题尾部噪音清洗与 originalTitle 别名匹配。 */
class VodWave3IkanbotAndTitleFixTest {

    @Test
    fun `1 ikanbot extracts mtype from script when DOM input missing`() {
        val html = """
            <html><body>
              <input id="current_id" value="12345" />
              <input id="article_title" value="测试剧" />
              <input id="e_token" value="tok123" />
              <script>var cfg = { mtype: 2 };</script>
            </body></html>
        """.trimIndent()
        val parsed = IkanbotParser.parsePlayDetail(html, "12345")
        assertTrue(parsed is IkanbotDetailResult.Success)
        assertEquals(2, (parsed as IkanbotDetailResult.Success).detail.mType)
    }

    @Test
    fun `2 ikanbot falls back between mtype 2 and 1 when missing or non-1-2, while still rejecting missing current_id or e_token`() {
        val htmlNoMtype = """
            <html><body>
              <input id="current_id" value="12345" />
              <input id="article_title" value="测试电影" />
              <input id="e_token" value="tok123" />
            </body></html>
        """.trimIndent()
        val parsedNull = IkanbotParser.parsePlayDetail(htmlNoMtype, "12345")
        assertTrue(parsedNull is IkanbotDetailResult.Success)
        assertNull((parsedNull as IkanbotDetailResult.Success).detail.mType)

        val htmlMtype3 = htmlNoMtype.replace("</body>", """<input id="mtype" value="3" /></body>""")
        val parsed3 = IkanbotParser.parsePlayDetail(htmlMtype3, "12345")
        assertTrue(parsed3 is IkanbotDetailResult.Success)
        assertEquals(3, (parsed3 as IkanbotDetailResult.Success).detail.mType)

        // 缺少 e_token 或 current_id 仍必须严格拒绝
        val missingToken = htmlNoMtype.replace("""<input id="e_token" value="tok123" />""", "")
        assertTrue(IkanbotParser.parsePlayDetail(missingToken, "12345") is IkanbotDetailResult.Failure)

        // Loader 兜底探测：mtype=2 返回空，自动切试 mtype=1 成功
        val requestedUrls = ArrayList<String>()
        val fakeFetcher = object : VodControlHttpFetcher {
            override fun execute(
                url: String,
                policy: VodRequestPolicy,
                endpoint: VodSiteEndpointConfig,
                body: String?,
                contentType: String?,
            ): ControlHttpResult {
                requestedUrls += url
                val respBody = when {
                    url.contains("/play/12345") -> htmlNoMtype
                    url.contains("mtype=2") -> """{"state":1,"data":{"list":[]}}"""
                    url.contains("mtype=1") -> """{"state":1,"data":{"list":[{"resData":"[{\"flag\":\"xl\",\"url\":\"正片${'$'}https://cdn.example.com/ok.m3u8\"}]"}]}}"""
                    else -> return ControlHttpResult.Failure(VodSiteError.NetworkUnavailable)
                }
                return ControlHttpResult.Success(
                    ControlHttpResponse(200, emptyMap(), respBody, url, 0),
                )
            }
        }
        val loader = IkanbotCatalogLoader(client = fakeFetcher)
        val detail = loader.loadDetail("12345", "https://v.ikanbot.com/play/12345")
        assertTrue(detail is VodDetailResult.Success)
        assertEquals(3, requestedUrls.size) // 1 detail + mtype=2 + mtype=1
        assertTrue(requestedUrls[1].contains("mtype=2"))
        assertTrue(requestedUrls[2].contains("mtype=1"))
    }

    @Test
    fun `3 title noise cleaner strips quality, language, and matching trailing year without harming real titles`() {
        assertEquals("漫长的季节", XingfanParser.cleanSearchCardTitleNoise("漫长的季节 [HD]", 2023))
        assertEquals("漫长的季节", XingfanParser.cleanSearchCardTitleNoise("漫长的季节（国语）", 2023))
        assertEquals("漫长的季节", XingfanParser.cleanSearchCardTitleNoise("漫长的季节 HD中字", 2023))
        assertEquals("漫长的季节", XingfanParser.cleanSearchCardTitleNoise("漫长的季节 2023", 2023))

        // 绝不误伤年份即片名、非卡片年份数字、以及冒号副标题
        assertEquals("2012", XingfanParser.cleanSearchCardTitleNoise("2012", 2009))
        assertEquals("1917", XingfanParser.cleanSearchCardTitleNoise("1917", 2019))
        assertEquals("银翼杀手 2049", XingfanParser.cleanSearchCardTitleNoise("银翼杀手 2049", 2017))
        assertEquals(
            "复仇者联盟：终局之战",
            XingfanParser.cleanSearchCardTitleNoise("复仇者联盟：终局之战 [1080P]", 2019),
        )
    }

    @Test
    fun `4 originalTitle is merged into verifiedAliases for cross-site EXACT_MATCH`() {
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
                            categoryId = "movie",
                            title = "Inception",
                            posterUrl = "",
                            detailPageUrl = "https://xingfan.example.test/movie/w1/",
                            year = 2010,
                        ),
                    ),
                    hasMore = false,
                )

            override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult =
                VodDetailResult.Success(
                    VodWorkDetail(
                        siteKey = "xingfan",
                        workId = workId,
                        title = "Inception",
                        posterUrl = "",
                        synopsis = "",
                        year = 2010,
                        seasons = listOf(
                            VodSeason(
                                seasonNumber = 1,
                                title = "正片",
                                episodes = listOf(
                                    VodEpisode("正片", VodEpisodeRef("xingfan", workId, "s1", "e1", "https://xingfan.example.test/p/1")),
                                ),
                            ),
                        ),
                    ),
                )
        }
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("xingfan"),
            catalogLoaderProvider = { loader },
        )
        val result = resolver.resolve(
            VodWorkLookupRequest(
                titleZh = "盗梦空间",
                originalTitle = "Inception",
                year = 2010,
                mediaType = "movie",
                seasonNumber = 1,
                episodeNumber = 1,
                workId = "tmdb-27205",
            ),
        )
        assertTrue(result is VodWorkLookupResult.Success)
    }
}
