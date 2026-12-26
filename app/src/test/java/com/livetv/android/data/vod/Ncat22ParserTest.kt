package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Ncat22ParserTest {

    private fun fixture(name: String): String =
        File("src/test/resources/vod/ncat22/$name").readText(Charsets.UTF_8)

    @Test
    fun `catalog parses three channels and skips duplicate or invalid card paths`() {
        val cases = listOf(
            Triple("catalog_movie_hot.html", "movie", "ncat_movie_1001"),
            Triple("catalog_tv_hot.html", "tv", "ncat_tv_2001"),
            Triple("catalog_anime_hot.html", "anime", "ncat_anime_3001"),
        )
        for ((file, categoryId, expectedWorkId) in cases) {
            val page = Ncat22Parser.parseCatalogPage(
                html = fixture(file),
                siteKey = Ncat22SiteProfile.SITE_KEY,
                categoryId = categoryId,
                baseUrl = Ncat22SiteProfile.BASE_URL,
            )
            assertTrue(page.works.isNotEmpty())
            assertEquals(expectedWorkId, page.works.first().workId)
            assertEquals(categoryId, page.works.first().categoryId)
            assertEquals("ncat22", page.works.first().siteKey)
            assertTrue(page.works.first().detailPageUrl.startsWith("https://www.ncat22.com/detail/"))
            assertFalse(page.works.any { it.workId.contains('/') || it.workId.contains('%') })
            assertFalse(page.works.any { it.workId == "bad%2Fid" })
            assertFalse(page.hasMore)
            assertEquals(null, page.nextPageCursor)
        }

        val movie = Ncat22Parser.parseCatalogPage(
            html = fixture("catalog_movie_hot.html"),
            siteKey = Ncat22SiteProfile.SITE_KEY,
            categoryId = "movie",
            baseUrl = Ncat22SiteProfile.BASE_URL,
        )
        assertEquals(2, movie.works.size)
        assertEquals(listOf("ncat_movie_1001", "ncat_movie_1002"), movie.works.map { it.workId })
        assertTrue(movie.works[0].posterUrl.startsWith("https://img.example.invalid/"))
        assertTrue("reserved IPv4 poster must not survive", movie.works[1].posterUrl.isEmpty())
        assertEquals("合成电影一", movie.works[0].title)
        assertEquals(2, movie.skippedCardCount)
        assertEquals(1, movie.rejectedPosterCount)
    }

    @Test
    fun `detail extracts source and episode ids from paths and stays stable on reorder`() {
        val first = Ncat22Parser.parseDetailPage(
            html = fixture("detail_multi_source.html"),
            requestedVodId = "ncat_movie_1001",
            baseUrl = Ncat22SiteProfile.BASE_URL,
        )
        assertTrue(first is Ncat22DetailResult.Success)
        val detail = (first as Ncat22DetailResult.Success).detail
        assertEquals("ncat_movie_1001", detail.vodId)
        assertEquals("合成多线路影片", detail.title)
        assertEquals("这是合成剧情简介，仅用于离线解析夹具。", detail.synopsis)
        assertTrue(detail.posterUrl.startsWith("https://img.example.invalid/poster/"))
        assertEquals(listOf("src_main", "src_backup"), detail.sources.map { it.sourceId })
        assertEquals(listOf("prov_main", "prov_backup"), detail.sources.map { it.providerId })
        assertEquals(listOf("主线A", "备用B"), detail.sources.map { it.displayName })
        assertEquals("合成清晰度", detail.sources[0].subLabel)
        assertEquals("2集", detail.sources[0].episodeCountLabel)

        val mainEpisodes = detail.sources[0].episodes
        assertEquals(listOf("ep_01", "ep_02"), mainEpisodes.map { it.ref.episodeId })
        assertEquals(listOf("第01集", "第02集"), mainEpisodes.map { it.title })
        assertTrue(mainEpisodes.all { it.ref.sourceId == "src_main" })
        assertTrue(mainEpisodes.all { it.ref.workId == "ncat_movie_1001" })
        assertTrue(mainEpisodes.all { it.ref.providerId == "prov_main" })
        assertTrue(mainEpisodes.all { it.ref.playPageUrl == "/play/ncat_movie_1001-src_main-ep_01.html" || it.ref.playPageUrl == "/play/ncat_movie_1001-src_main-ep_02.html" })
        assertEquals(listOf("ep_02"), detail.sources[1].episodes.map { it.ref.episodeId })

        val reordered = Ncat22Parser.parseDetailPage(
            html = fixture("detail_reordered.html"),
            requestedVodId = "ncat_movie_1001",
            baseUrl = Ncat22SiteProfile.BASE_URL,
        )
        assertTrue(reordered is Ncat22DetailResult.Success)
        val second = (reordered as Ncat22DetailResult.Success).detail
        assertEquals(listOf("src_backup", "src_main"), second.sources.map { it.sourceId })
        assertEquals(
            mapOf("src_backup" to listOf("ep_02"), "src_main" to listOf("ep_02")),
            second.sources.associate { it.sourceId to it.episodes.map { ep -> ep.ref.episodeId } },
        )
        val originalMain02 = detail.sources.first { it.sourceId == "src_main" }.episodes.last()
        val reorderedMain02 = second.sources.first { it.sourceId == "src_main" }.episodes.single()
        assertEquals(originalMain02.ref, reorderedMain02.ref)
    }

    @Test
    fun `detail rejects missing title and mismatched source episode paths`() {
        val missingTitle = Ncat22Parser.parseDetailPage(
            html = "<html><body><a class=\"source-item\">x</a></body></html>",
            requestedVodId = "ncat_movie_1001",
            baseUrl = Ncat22SiteProfile.BASE_URL,
        )
        assertEquals(
            Ncat22DetailResult.Failure(VodSiteError.ContractMismatch(com.livetv.android.domain.vod.VodRequestStage.DETAIL, "title")),
            missingTitle,
        )

        val wrongVodPath = Ncat22Parser.parseDetailPage(
            html = """
                <html><body><h1>x</h1>
                <a class="source-item" data-source-id="src_a" data-provider-id="prov_a" href="/play/ncat_movie_1001-src_a-ep_01.html">
                <span class="label">A</span></a>
                <a class="episode-item" href="/play/other_vod-src_a-ep_01.html">x</a>
                </body></html>
            """.trimIndent(),
            requestedVodId = "ncat_movie_1001",
            baseUrl = Ncat22SiteProfile.BASE_URL,
        )
        assertEquals(
            Ncat22DetailResult.Failure(VodSiteError.ContractMismatch(com.livetv.android.domain.vod.VodRequestStage.DETAIL, "episode.vodId")),
            wrongVodPath,
        )
    }

    @Test
    fun `playback page accepts inline playSource and rejects missing or malformed source`() {
        val parsed = Ncat22Parser.parsePlaybackPage(
            html = fixture("play_inline.html"),
            vodId = "ncat_movie_1001",
            sourceId = "src_main",
            episodeId = "ep_01",
        )
        assertTrue(parsed is Ncat22PlaybackParseResult.Success)
        val page = (parsed as Ncat22PlaybackParseResult.Success).page
        assertEquals("ncat_movie_1001", page.vodId)
        assertEquals("src_main", page.sourceId)
        assertEquals("ep_01", page.episodeId)
        assertTrue(page.src.endsWith(".m3u8?token=fixture-token-0001&expires=0"))
        assertEquals("application/x-mpegURL", page.contentType)
        assertTrue(VodUrlSafetyPolicy.isAllowed(page.src))

        val missing = Ncat22Parser.parsePlaybackPage(
            html = fixture("play_missing_source.html"),
            vodId = "ncat_movie_1001",
            sourceId = "src_main",
            episodeId = "ep_01",
        )
        assertEquals(
            Ncat22PlaybackParseResult.Failure(
                VodSiteError.ContractMismatch(com.livetv.android.domain.vod.VodRequestStage.PLAYBACK_PAGE, "playSource"),
            ),
            missing,
        )
        val malformed = Ncat22Parser.parsePlaybackPage(
            html = fixture("play_malformed_source.html"),
            vodId = "ncat_movie_1001",
            sourceId = "src_main",
            episodeId = "ep_01",
        )
        assertEquals(
            Ncat22PlaybackParseResult.Failure(
                VodSiteError.ContractMismatch(com.livetv.android.domain.vod.VodRequestStage.PLAYBACK_PAGE, "playSource.src"),
            ),
            malformed,
        )
    }

    @Test
    fun `playback page never executes obfuscated script or bypasses geo block`() {
        val obfuscated = Ncat22Parser.parsePlaybackPage(
            html = fixture("play_obfuscated.html"),
            vodId = "ncat_movie_1001",
            sourceId = "src_main",
            episodeId = "ep_01",
        )
        assertTrue(obfuscated is Ncat22PlaybackParseResult.Success)
        val page = (obfuscated as Ncat22PlaybackParseResult.Success).page
        assertEquals("https://media.example.invalid/live/ncat22/obfuscated.m3u8?token=fixture-token-0002", page.src)
        assertEquals("application/x-mpegURL", page.contentType)
        assertFalse(page.src.contains("debugger"))
        assertFalse(page.src.contains("atob"))

        val blocked = Ncat22Parser.parsePlaybackPage(
            html = fixture("play_geo_blocked.html"),
            vodId = "ncat_movie_1001",
            sourceId = "src_main",
            episodeId = "ep_01",
        )
        assertEquals(Ncat22PlaybackParseResult.Failure(VodSiteError.GeoOrRoleBlocked), blocked)
    }

    @Test
    fun `search page extracts token and parses cards but rejects missing token`() {
        val parsed = Ncat22Parser.parseSearchPage(
            html = fixture("search_with_token.html"),
            baseUrl = Ncat22SiteProfile.BASE_URL,
        )
        assertTrue(parsed is Ncat22SearchParseResult.Success)
        val page = (parsed as Ncat22SearchParseResult.Success).page
        assertEquals("fixture-token-0001", page.token)
        assertEquals("fixture-token-0001", page.tToken)
        assertEquals(listOf("ncat_search_3001", "ncat_search_3002"), page.works.map { it.workId })
        assertEquals("search", page.works.first().categoryId)
        assertEquals("ncat22", page.works.first().siteKey)
        assertFalse(page.hasMore)
        assertTrue(page.works.first().detailPageUrl.startsWith("https://www.ncat22.com/detail/"))

        val missing = Ncat22Parser.parseSearchPage(
            html = fixture("search_missing_token.html"),
            baseUrl = Ncat22SiteProfile.BASE_URL,
        )
        // Wave 1: 有搜索卡片但缺 token 时放行卡片；无卡片且缺 token 仍拒绝
        assertTrue(missing is Ncat22SearchParseResult.Success)
        assertTrue((missing as Ncat22SearchParseResult.Success).page.works.isNotEmpty())
        assertEquals("", missing.page.token)

        val emptyMissing = Ncat22Parser.parseSearchPage(
            html = "<html><body><div>no cards</div></body></html>",
            baseUrl = Ncat22SiteProfile.BASE_URL,
        )
        assertEquals(
            Ncat22SearchParseResult.Failure(
                VodSiteError.ContractMismatch(com.livetv.android.domain.vod.VodRequestStage.CATALOG, "t"),
            ),
            emptyMissing,
        )
    }

    @Test
    fun `playlist resolves relative and absolute safe URLs and preserves key map discontinuity`() {
        val clean = Ncat22Parser.parsePlaylist(
            playlistText = fixture("playlist_clean.m3u8"),
            finalPlaylistUrl = "https://media.example.invalid/live/ncat22/index.m3u8",
        )
        assertEquals(
            listOf(
                "https://media.example.invalid/live/ncat22/segment_0001.ts",
                "https://media.example.invalid/live/ncat22/segment_0002.ts?token=fixture-token-0001",
            ),
            clean.segmentUrls,
        )
        assertFalse(clean.segments[0].discontinuityBefore)
        assertTrue(clean.segments[1].discontinuityBefore)
        assertFalse(clean.hasUnsupportedEncryption)
        assertFalse(clean.hasRejected)
        assertTrue(clean.keyUrls.isEmpty())

        val mixed = Ncat22Parser.parsePlaylist(
            playlistText = fixture("playlist_mixed.m3u8"),
            finalPlaylistUrl = "https://media.example.invalid/live/ncat22/index.m3u8",
        )
        assertEquals(
            listOf(
                "https://media.example.invalid/live/ncat22/segment_0001.ts",
                "https://media.example.invalid/live/ncat22/segment_relative_ok.ts",
            ),
            mixed.segmentUrls,
        )
        assertEquals(listOf("https://keys.example.invalid/ncat22/fixture.key"), mixed.keyUrls)
        assertEquals(listOf("https://media.example.invalid/live/ncat22/init.mp4"), mixed.mapUrls)
        assertTrue(mixed.hasUnsupportedEncryption)
        assertTrue(mixed.hasRejected)
        assertTrue(mixed.errors.any { it is VodSiteError.ContractMismatch })
        assertEquals(3, mixed.errors.count { it is VodSiteError.TlsOrSafetyReject })
        assertTrue(mixed.errors.any { it is VodSiteError.TlsOrSafetyReject && it.reason == "playlist URI rejected" })
        assertFalse(mixed.allUrls.any { it.startsWith("http://") || it.contains("127.0.0.1") || it.contains("192.0.2.") })
    }

    @Test
    fun `parseDetailPage supports live detail-title and panel-aligned source-item tabs`() {
        val html = """
            <html><body>
              <div class="detail-title">死神</div>
              <div class="source-list-box-main">
                <a href="#" class="source-item">
                  <span class="source-item-label">高速蓝光</span>
                  <span class="source-item-sublabel">无广告</span>
                  <span class="source-item-num">2集</span>
                </a>
                <a href="#" class="source-item">
                  <span class="source-item-label">备用线路</span>
                  <span class="source-item-num">1集</span>
                </a>
              </div>
              <div class="episode-list-box-main">
                <div class="episode-list">
                  <a class="episode-item" href="/play/10001-41-1.html">第01集</a>
                  <a class="episode-item" href="/play/10001-41-2.html">第02集</a>
                </div>
                <div class="episode-list">
                  <a class="episode-item" href="/play/10001-35-1.html">第01集</a>
                </div>
              </div>
            </body></html>
        """.trimIndent()

        val result = Ncat22Parser.parseDetailPage(html, requestedVodId = "10001")
        assertTrue(result is Ncat22DetailResult.Success)
        val detail = (result as Ncat22DetailResult.Success).detail
        assertEquals("死神", detail.title)
        assertEquals(2, detail.sources.size)
        assertEquals("41", detail.sources[0].sourceId)
        assertEquals("高速蓝光", detail.sources[0].displayName)
        assertEquals(2, detail.sources[0].episodes.size)
        assertEquals("35", detail.sources[1].sourceId)
        assertEquals("备用线路", detail.sources[1].displayName)
        assertEquals(1, detail.sources[1].episodes.size)
    }

    @Test
    fun `parseDetailPage skips empty panels and deduplicates repeated sourceIds`() {
        val html = """
            <html><body>
              <div class="detail-title">死神</div>
              <a href="#" class="source-item"><span class="source-item-label">空面板</span></a>
              <a href="#" class="source-item"><span class="source-item-label">主线</span></a>
              <a href="#" class="source-item"><span class="source-item-label">重复主线</span></a>
              <div class="episode-list"></div>
              <div class="episode-list">
                <a class="episode-item" href="/play/10001-41-1.html">第01集</a>
              </div>
              <div class="episode-list">
                <a class="episode-item" href="/play/10001-41-1.html">第01集</a>
              </div>
            </body></html>
        """.trimIndent()

        val result = Ncat22Parser.parseDetailPage(html, requestedVodId = "10001")
        assertTrue(result is Ncat22DetailResult.Success)
        val detail = (result as Ncat22DetailResult.Success).detail
        assertEquals(1, detail.sources.size)
        assertEquals("41", detail.sources[0].sourceId)
        assertEquals("主线", detail.sources[0].displayName)
        assertEquals(1, detail.sources[0].episodes.size)
    }

    @Test
    fun `parseDetailPage falls back to stripped document title when heading is absent`() {
        val html = """
            <html>
              <head><title>死神在线观看 - 某站点</title></head>
              <body>
                <a href="#" class="source-item"><span class="source-item-label">主线</span></a>
                <div class="episode-list">
                  <a class="episode-item" href="/play/10001-41-1.html">第01集</a>
                </div>
              </body>
            </html>
        """.trimIndent()

        val result = Ncat22Parser.parseDetailPage(html, requestedVodId = "10001")
        assertTrue(result is Ncat22DetailResult.Success)
        assertEquals("死神", (result as Ncat22DetailResult.Success).detail.title)
    }

    @Test
    fun `cleanTitleWatermark strips spaced and attached Unicode math domain watermarks`() {
        assertEquals(
            "哆啦A梦第一季",
            Ncat22Parser.cleanTitleWatermark("𝕜𝕜𝕪𝕤𝟘𝟙.𝕔𝕠𝕞 哆啦A梦第一季 𝕜𝕜𝕪𝕤𝟘𝟙.𝕔𝕠𝕞"),
        )
        assertEquals(
            "哆啦A梦第一季",
            Ncat22Parser.cleanTitleWatermark("𝕜𝕜𝕪𝕤𝟘𝟙.𝕔𝕠𝕞哆啦A梦第一季"),
        )
        assertEquals(
            "哆啦A梦第一季",
            Ncat22Parser.cleanTitleWatermark("ℂℍℕ.𝕔𝕠𝕞 哆啦A梦第一季"),
        )
    }

    @Test
    fun `cleanTitleWatermark preserves normal titles with punctuation and digits`() {
        listOf("Dr. Stone", "Re:Zero", "S.H.I.E.L.D.", "Fate/stay night", "2001太空漫游").forEach { title ->
            assertEquals(title, Ncat22Parser.cleanTitleWatermark(title))
        }
    }

    @Test
    fun `cleaned watermarked detail title matches TMDB Doraemon season 1 in VodCrossSiteMatcher`() {
        val html = """
            <html><body>
              <div class="detail-title">𝕜𝕜𝕪𝕤𝟘𝟙.𝕔𝕠𝕞
                哆啦A梦第一季
                𝕜𝕜𝕪𝕤𝟘𝟙.𝕔𝕠𝕞</div>
              <a href="#" class="source-item"><span class="source-item-label">主线</span></a>
              <div class="episode-list">
                <a class="episode-item" href="/play/132928-41-1.html">第01集</a>
              </div>
            </body></html>
        """.trimIndent()
        val parsed = Ncat22Parser.parseDetailPage(html, requestedVodId = "132928")
        assertTrue(parsed is Ncat22DetailResult.Success)
        val detail = (parsed as Ncat22DetailResult.Success).detail
        assertEquals("哆啦A梦第一季", detail.title)

        val match = com.livetv.android.domain.vod.VodCrossSiteMatcher.match(
            request = com.livetv.android.domain.vod.VodCrossSiteRequest(
                title = "哆啦A梦",
                year = 2005,
                mediaType = com.livetv.android.domain.vod.VodCrossSiteMediaType.SERIES,
                season = 1,
            ),
            candidates = listOf(
                com.livetv.android.domain.vod.VodCrossSiteCandidate(
                    siteKey = "ncat22",
                    workId = "132928",
                    title = detail.title,
                    year = 2005,
                    mediaType = com.livetv.android.domain.vod.VodCrossSiteMediaType.SERIES,
                    payload = detail.vodId,
                ),
            ),
        )
        assertEquals(com.livetv.android.domain.vod.VodMatchStatus.EXACT_MATCH, match.status)
        assertEquals("132928", match.selected?.payload)
    }

    @Test
    fun `parseDetailPage scopes episode panels to episode-list-box-main ignoring stray panels`() {
        val html = """
            <html><body>
              <div class="detail-title">校园之外第一季</div>
              <div class="episode-list"><a class="episode-item" href="/play/999-1-1.html">干扰前置</a></div>
              <div class="source-list-box-main">
                <a href="#" class="source-item"><span class="source-item-label">线路A</span></a>
                <a href="#" class="source-item"><span class="source-item-label">线路B</span></a>
              </div>
              <div class="episode-list-box-main">
                <div class="episode-list">
                  <a class="episode-item" href="/play/10002-11-1.html">第01集</a>
                </div>
                <div class="episode-list">
                  <a class="episode-item" href="/play/10002-22-1.html">第01集</a>
                </div>
              </div>
              <div class="episode-list"><a class="episode-item" href="/play/999-2-1.html">干扰后置</a></div>
            </body></html>
        """.trimIndent()

        val result = Ncat22Parser.parseDetailPage(html, requestedVodId = "10002")
        assertTrue(result is Ncat22DetailResult.Success)
        val detail = (result as Ncat22DetailResult.Success).detail
        assertEquals(2, detail.sources.size)
        assertEquals("11", detail.sources[0].sourceId)
        assertEquals("线路A", detail.sources[0].displayName)
        assertEquals("22", detail.sources[1].sourceId)
        assertEquals("线路B", detail.sources[1].displayName)
    }

    @Test
    fun `parseDetailPage falls back to root when episode-list-box-main is absent`() {
        val html = """
            <html><body>
              <div class="detail-title">旧结构剧</div>
              <a href="#" class="source-item"><span class="source-item-label">旧线路</span></a>
              <div class="episode-list">
                <a class="episode-item" href="/play/10003-33-1.html">第01集</a>
              </div>
            </body></html>
        """.trimIndent()

        val result = Ncat22Parser.parseDetailPage(html, requestedVodId = "10003")
        assertTrue(result is Ncat22DetailResult.Success)
        val detail = (result as Ncat22DetailResult.Success).detail
        assertEquals(1, detail.sources.size)
        assertEquals("33", detail.sources[0].sourceId)
        assertEquals("旧线路", detail.sources[0].displayName)
    }

    @Test
    fun `parseSearchPage extracts movie and series badges to disambiguate same-year works`() {
        val html = """
            <html><body>
              <a href="/search?k=test&t=tok123">next</a>
              <a class="search-result-item" href="/detail/33234.html">
                <span class="badge">剧集</span>
                <div class="title">微微一笑很倾城</div>
                <div class="tags">2016 / 中国大陆 / 剧情,爱情</div>
              </a>
              <a class="search-result-item" href="/detail/14806.html">
                <span class="badge">电影</span>
                <div class="title">微微一笑很倾城</div>
                <div class="tags">2016 / 中国大陆 / 爱情</div>
              </a>
              <a class="search-result-item" href="/detail/99999.html">
                <span class="badge">动漫</span>
                <div class="title">某动画</div>
                <div class="tags">2020 / 日本 / 动画</div>
              </a>
            </body></html>
        """.trimIndent()

        val parsed = Ncat22Parser.parseSearchPage(html, Ncat22SiteProfile.BASE_URL)
        assertTrue(parsed is Ncat22SearchParseResult.Success)
        val works = (parsed as Ncat22SearchParseResult.Success).page.works
        assertEquals(3, works.size)
        assertEquals("tv", works[0].categoryId)
        assertEquals("movie", works[1].categoryId)
        assertEquals("search", works[2].categoryId)

        val candidates = works.map { w ->
            val mt = when (w.categoryId) {
                "movie" -> com.livetv.android.domain.vod.VodCrossSiteMediaType.MOVIE
                "tv" -> com.livetv.android.domain.vod.VodCrossSiteMediaType.SERIES
                else -> com.livetv.android.domain.vod.VodCrossSiteMediaType.UNKNOWN
            }
            com.livetv.android.domain.vod.VodCrossSiteCandidate(
                siteKey = w.siteKey,
                workId = w.workId,
                title = w.title,
                year = w.year,
                mediaType = mt,
                payload = w.workId,
            )
        }

        val tvMatch = com.livetv.android.domain.vod.VodCrossSiteMatcher.match(
            com.livetv.android.domain.vod.VodCrossSiteRequest(
                title = "微微一笑很倾城",
                year = 2016,
                mediaType = com.livetv.android.domain.vod.VodCrossSiteMediaType.SERIES,
                season = 1,
            ),
            candidates,
        )
        assertEquals(com.livetv.android.domain.vod.VodMatchStatus.EXACT_MATCH, tvMatch.status)
        assertEquals("33234", tvMatch.selected?.payload)

        val movieMatch = com.livetv.android.domain.vod.VodCrossSiteMatcher.match(
            com.livetv.android.domain.vod.VodCrossSiteRequest(
                title = "微微一笑很倾城",
                year = 2016,
                mediaType = com.livetv.android.domain.vod.VodCrossSiteMediaType.MOVIE,
                season = null,
            ),
            candidates,
        )
        assertEquals(com.livetv.android.domain.vod.VodMatchStatus.EXACT_MATCH, movieMatch.status)
        assertEquals("14806", movieMatch.selected?.payload)
    }
}
