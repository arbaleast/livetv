package com.livetv.android.domain.vod

import com.livetv.android.data.vod.VodSeasonAvailabilityRequest
import com.livetv.android.data.vod.VodWorkCandidateResolver
import com.livetv.android.data.vod.VodWorkLookupRequest
import com.livetv.android.data.vod.VodWorkLookupResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VodSeasonSubtitleMatchingTest {

    private fun candidate(
        title: String,
        year: Int?,
        workId: String = "w1",
        mediaType: VodCrossSiteMediaType = VodCrossSiteMediaType.SERIES,
    ): VodCrossSiteCandidate<String> = VodCrossSiteCandidate(
        siteKey = "xifang",
        workId = workId,
        title = title,
        year = year,
        mediaType = mediaType,
        payload = workId,
    )

    @Test
    fun `flat single-season subtitle matches S4 with space or punctuation variants`() {
        val request = VodCrossSiteRequest(
            title = "JOJO的奇妙冒险",
            year = 2018,
            seriesYear = 2012,
            mediaType = VodCrossSiteMediaType.SERIES,
            season = 4,
            seasonTitle = "黄金之风",
        )
        for (siteTitle in listOf("JOJO的奇妙冒险 黄金之风", "JOJO的奇妙冒险黄金之风", "JOJO的奇妙冒险：黄金之风")) {
            val result = VodCrossSiteMatcher.match(request, listOf(candidate(siteTitle, 2018)))
            assertEquals("Expected EXACT_MATCH for $siteTitle", VodMatchStatus.EXACT_MATCH, result.status)
            assertEquals("w1", result.selected?.payload)
        }
    }

    @Test
    fun `S1 with distinct arc subtitle matches flat candidate`() {
        val request = VodCrossSiteRequest(
            title = "JOJO的奇妙冒险",
            year = 2012,
            mediaType = VodCrossSiteMediaType.SERIES,
            season = 1,
            seasonTitle = "幻影之血",
        )
        val result = VodCrossSiteMatcher.match(request, listOf(candidate("JOJO的奇妙冒险 幻影之血", 2012)))
        assertEquals(VodMatchStatus.EXACT_MATCH, result.status)
    }

    @Test
    fun `wrong season subtitle is rejected as title_mismatch`() {
        val request = VodCrossSiteRequest(
            title = "JOJO的奇妙冒险",
            year = 2018,
            seriesYear = 2012,
            mediaType = VodCrossSiteMediaType.SERIES,
            season = 4,
            seasonTitle = "黄金之风",
        )
        val result = VodCrossSiteMatcher.match(request, listOf(candidate("JOJO的奇妙冒险 石之海", 2018)))
        assertEquals(VodMatchStatus.NOT_FOUND, result.status)
        assertEquals("title_mismatch", result.rejectReason)
    }

    @Test
    fun `wrong year does not fall back to seriesYear for subtitle match`() {
        val request = VodCrossSiteRequest(
            title = "JOJO的奇妙冒险",
            year = 2018,
            seriesYear = 2012,
            mediaType = VodCrossSiteMediaType.SERIES,
            season = 4,
            seasonTitle = "黄金之风",
        )
        val result = VodCrossSiteMatcher.match(request, listOf(candidate("JOJO的奇妙冒险 黄金之风", 2012)))
        assertEquals(VodMatchStatus.NOT_FOUND, result.status)
        assertEquals("year_mismatch", result.rejectReason)
    }

    @Test
    fun `conflicting season number and OVA SP recap theatrical markers are rejected`() {
        val request = VodCrossSiteRequest(
            title = "JOJO的奇妙冒险",
            year = 2018,
            seriesYear = 2012,
            mediaType = VodCrossSiteMediaType.SERIES,
            season = 4,
            seasonTitle = "黄金之风",
        )
        val conflict = VodCrossSiteMatcher.match(request, listOf(candidate("JOJO的奇妙冒险 黄金之风 第3季", 2018)))
        assertEquals(VodMatchStatus.NOT_FOUND, conflict.status)
        assertEquals("season_mismatch", conflict.rejectReason)

        for (specialTitle in listOf(
            "JOJO的奇妙冒险 黄金之风 OVA",
            "JOJO的奇妙冒险 黄金之风 SP",
            "JOJO的奇妙冒险 黄金之风 总集篇",
            "JOJO的奇妙冒险 黄金之风 剧场版",
        )) {
            val specialResult = VodCrossSiteMatcher.match(request, listOf(candidate(specialTitle, 2018)))
            assertEquals("Expected NOT_FOUND for $specialTitle", VodMatchStatus.NOT_FOUND, specialResult.status)
        }
    }

    @Test
    fun `generic season title never relaxes seasonCompatible for S2+`() {
        val request = VodCrossSiteRequest(
            title = "某剧",
            year = 2022,
            seriesYear = 2020,
            mediaType = VodCrossSiteMediaType.SERIES,
            season = 2,
            seasonTitle = "第 2 季",
        )
        val result = VodCrossSiteMatcher.match(request, listOf(candidate("某剧", 2022)))
        assertEquals(VodMatchStatus.NOT_FOUND, result.status)
        assertEquals("season_mismatch", result.rejectReason)
    }

    @Test
    fun `L2 availability and L3 lookup prioritize distinct season subtitle query and map flat single-season detail`() {
        val searchedQueries = mutableListOf<String>()
        val fakeLoader = object : VodCatalogLoader {
            override fun loadPage(categoryId: String, page: Int): VodPageResult =
                VodPageResult.Success(page, emptyList(), false)

            override fun searchPage(query: String, page: Int): VodSearchPageResult {
                searchedQueries += query
                val works = if (query == "黄金之风") {
                    listOf(
                        VodWorkSummary(
                            siteKey = "xifang",
                            workId = "jojo-gw",
                            categoryId = "anime",
                            title = "JOJO的奇妙冒险黄金之风",
                            posterUrl = "",
                            detailPageUrl = "https://www.xifanys.com/voddetail/jojo-gw.html",
                            year = 2018,
                        ),
                    )
                } else {
                    emptyList()
                }
                return VodSearchPageResult.Success(page, works, false)
            }

            override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult {
                val ep = VodEpisode(
                    title = "第01集",
                    ref = VodEpisodeRef(
                        siteKey = "xifang",
                        providerId = "xifang",
                        sourceId = "s1",
                        workId = workId,
                        episodeId = "ep1",
                        playPageUrl = "https://www.xifanys.com/vodplay/jojo-gw-1-1.html",
                    ),
                )
                return VodDetailResult.Success(
                    VodWorkDetail(
                        siteKey = "xifang",
                        workId = workId,
                        title = "JOJO的奇妙冒险黄金之风",
                        posterUrl = "",
                        synopsis = "",
                        year = 2018,
                        seasons = listOf(VodSeason(seasonNumber = 1, title = "第 1 季", episodes = listOf(ep))),
                        sourcesState = VodAsyncSourcesState.Idle,
                    ),
                )
            }
        }

        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("xifang"),
            catalogLoaderProvider = { if (it == "xifang") fakeLoader else null },
        )

        val l2 = resolver.inspectSeasonAvailability(
            VodSeasonAvailabilityRequest(
                workId = "tmdb-45790",
                titleZh = "JOJO的奇妙冒险",
                year = 2018,
                seriesYear = 2012,
                mediaType = "tv",
                seasonNumber = 4,
                expectedEpisodeNumbers = listOf(1),
                seasonTitle = "黄金之风",
                forceRefresh = true,
            ),
        )
        assertEquals(VodEpisodeSourceStatus.AVAILABLE, l2.episodeStatuses[1])
        assertEquals("黄金之风", searchedQueries.first())

        searchedQueries.clear()
        val l3 = resolver.resolve(
            VodWorkLookupRequest(
                titleZh = "JOJO的奇妙冒险",
                year = 2018,
                seriesYear = 2012,
                mediaType = "tv",
                seasonNumber = 4,
                episodeNumber = 1,
                workId = "tmdb-45790",
                seasonTitle = "黄金之风",
                forceRefresh = true,
            ),
        )
        assertTrue(l3 is VodWorkLookupResult.Success)
        assertEquals("黄金之风", searchedQueries.first())
    }

    @Test
    fun `exact mediaType anime candidate wins over UNKNOWN short-drama duplicate`() {
        val request = VodCrossSiteRequest(
            title = "JOJO的奇妙冒险",
            year = 2018,
            seriesYear = 2012,
            mediaType = VodCrossSiteMediaType.SERIES,
            season = 4,
            seasonTitle = "黄金之风",
        )
        val animeCard = candidate("JOJO的奇妙冒险 黄金之风", 2018, workId = "83982", mediaType = VodCrossSiteMediaType.SERIES)
        val shortCard = candidate("JOJO的奇妙冒险黄金之风", 2018, workId = "18092", mediaType = VodCrossSiteMediaType.UNKNOWN)
        val result = VodCrossSiteMatcher.match(request, listOf(animeCard, shortCard))
        assertEquals(VodMatchStatus.EXACT_MATCH, result.status)
        assertEquals("83982", result.selected?.payload)
    }

    @Test
    fun `generic Part Act 第N部 and short subtitles are excluded from standalone search queries`() {
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("xifang"),
            catalogLoaderProvider = { null },
        )
        assertEquals(listOf("某剧"), resolver.buildLookupQueries("某剧", null, "第2部"))
        assertEquals(listOf("某剧"), resolver.buildLookupQueries("某剧", null, "Part 2"))
        assertEquals(listOf("某剧"), resolver.buildLookupQueries("某剧", null, "Act 3"))
        assertEquals(listOf("某剧"), resolver.buildLookupQueries("某剧", null, "终章"))
        assertEquals(listOf("黄金之风", "JOJO的奇妙冒险"), resolver.buildLookupQueries("JOJO的奇妙冒险", null, "黄金之风"))
        assertEquals(
            listOf("海军罪案调查处: 洛杉矶", "海军罪案调查处：洛杉矶"),
            resolver.buildLookupQueries("海军罪案调查处: 洛杉矶", null, "第 4 季"),
        )
    }
}
