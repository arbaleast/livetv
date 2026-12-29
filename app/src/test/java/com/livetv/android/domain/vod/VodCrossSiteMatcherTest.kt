package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VodCrossSiteMatcherTest {

    private fun request(
        title: String = "合成多季剧集",
        subtitle: String? = null,
        year: Int? = 2024,
        mediaType: VodCrossSiteMediaType = VodCrossSiteMediaType.SERIES,
        season: Int? = 1,
        episode: Int? = 2,
        area: String? = "大陆",
        genres: List<String> = listOf("剧情"),
    ): VodCrossSiteRequest = VodCrossSiteRequest(
        title = title,
        subtitle = subtitle,
        year = year,
        mediaType = mediaType,
        season = season,
        episode = episode,
        area = area,
        genres = genres,
    )

    private fun <T> candidate(
        title: String = "合成多季剧集",
        subtitle: String? = null,
        year: Int? = 2024,
        mediaType: VodCrossSiteMediaType = VodCrossSiteMediaType.SERIES,
        season: Int? = 1,
        episode: Int? = 2,
        area: String? = "大陆",
        genres: List<String> = listOf("剧情"),
        siteKey: String = "site-a",
        workId: String = "work-a",
        providerId: String = "provider-a",
        payload: T,
    ): VodCrossSiteCandidate<T> = VodCrossSiteCandidate(
        siteKey = siteKey,
        workId = workId,
        providerId = providerId,
        title = title,
        subtitle = subtitle,
        year = year,
        mediaType = mediaType,
        season = season,
        episode = episode,
        area = area,
        genres = genres,
        payload = payload,
    )

    @Test
    fun `normalized title year type season episode exact match allows multiple sites in auto pool`() {
        val result = VodCrossSiteMatcher.match(
            request(
                title = "  合成 多季剧集：第一季  ",
                season = 1,
                episode = 2,
            ),
            listOf(
                candidate(title = "合成多季剧集 S1", payload = "a"),
                candidate(
                    siteKey = "site-b",
                    workId = "work-b",
                    providerId = "provider-b",
                    title = "合成多季剧集 第1季",
                    payload = "b",
                ),
            ),
        )

        assertEquals(VodMatchStatus.EXACT_MATCH, result.status)
        assertNull(result.selected)
        assertEquals(2, result.selectedSources.size)
        assertEquals(setOf("a", "b"), result.selectedSources.map { it.payload }.toSet())
        assertEquals(2, result.candidates.size)
        assertTrue(result.candidates.all { it.title.contains("合成多季剧集") })
    }

    @Test
    fun `full width punctuation and whitespace are normalized without alias guessing`() {
        val result = VodCrossSiteMatcher.match(
            request(
                title = "ＡＢＣ　剧场！",
                year = 2024,
                mediaType = VodCrossSiteMediaType.UNKNOWN,
                season = null,
                episode = null,
            ),
            listOf(
                candidate(
                    title = "abc 剧场",
                    year = 2024,
                    mediaType = VodCrossSiteMediaType.UNKNOWN,
                    season = null,
                    episode = null,
                    payload = "a",
                ),
            ),
        )

        assertEquals(VodMatchStatus.EXACT_MATCH, result.status)
        assertNotNull(result.selected)
        assertEquals("a", result.selected?.payload)
    }

    @Test
    fun `missing title or trusted year is insufficient metadata`() {
        val candidates = listOf(candidate(payload = "a"))
        val missingYear = VodCrossSiteMatcher.match(request(year = null), candidates)
        val missingTitle = VodCrossSiteMatcher.match(request(title = "   "), candidates)
        val markerOnlyTitle = VodCrossSiteMatcher.match(request(title = "导演剪辑版"), candidates)

        assertEquals(VodMatchStatus.INSUFFICIENT_METADATA, missingYear.status)
        assertEquals(VodMatchStatus.INSUFFICIENT_METADATA, missingTitle.status)
        assertEquals(VodMatchStatus.INSUFFICIENT_METADATA, markerOnlyTitle.status)
    }

    @Test
    fun `movie and series mismatch is rejected`() {
        val seriesAgainstMovie = VodCrossSiteMatcher.match(
            request(mediaType = VodCrossSiteMediaType.SERIES),
            listOf(candidate(mediaType = VodCrossSiteMediaType.MOVIE, payload = "a")),
        )
        val movieAgainstSeries = VodCrossSiteMatcher.match(
            request(mediaType = VodCrossSiteMediaType.MOVIE, season = null, episode = null),
            listOf(candidate(mediaType = VodCrossSiteMediaType.SERIES, season = null, episode = null, payload = "a")),
        )

        assertEquals(VodMatchStatus.NOT_FOUND, seriesAgainstMovie.status)
        assertEquals(VodMatchStatus.NOT_FOUND, movieAgainstSeries.status)
    }

    @Test
    fun `structural rejection reasons outrank missing year`() {
        val baseRequest = request(
            title = "合成多季剧集",
            year = 2024,
            mediaType = VodCrossSiteMediaType.SERIES,
            season = 1,
            episode = 2,
        )
        val missingYear = candidate(year = null, payload = "missing-year")

        val seasonResult = VodCrossSiteMatcher.match(
            baseRequest,
            listOf(
                missingYear,
                candidate(season = 2, payload = "season-mismatch"),
            ),
        )
        assertEquals(VodMatchStatus.NOT_FOUND, seasonResult.status)
        assertEquals("season_mismatch", seasonResult.rejectReason)

        val episodeResult = VodCrossSiteMatcher.match(
            baseRequest,
            listOf(
                missingYear,
                candidate(episode = 4, payload = "episode-mismatch"),
            ),
        )
        assertEquals(VodMatchStatus.NOT_FOUND, episodeResult.status)
        assertEquals("episode_mismatch", episodeResult.rejectReason)

        val typeResult = VodCrossSiteMatcher.match(
            baseRequest,
            listOf(
                missingYear,
                candidate(mediaType = VodCrossSiteMediaType.MOVIE, payload = "type-mismatch"),
            ),
        )
        assertEquals(VodMatchStatus.NOT_FOUND, typeResult.status)
        assertEquals("type_mismatch", typeResult.rejectReason)

        val yearMissingResult = VodCrossSiteMatcher.match(baseRequest, listOf(missingYear))
        assertEquals(VodMatchStatus.NOT_FOUND, yearMissingResult.status)
        assertEquals("year_missing", yearMissingResult.rejectReason)
    }

    @Test
    fun `season and episode mismatch is rejected while equivalent season spellings match`() {
        val seasonMismatch = VodCrossSiteMatcher.match(
            request(season = 2, episode = 1),
            listOf(candidate(season = 1, episode = 1, payload = "a")),
        )
        val episodeMismatch = VodCrossSiteMatcher.match(
            request(season = 2, episode = 1),
            listOf(candidate(season = 2, episode = 2, payload = "a")),
        )
        val missingEpisode = VodCrossSiteMatcher.match(
            request(season = 2, episode = 1),
            listOf(candidate(season = 2, episode = null, payload = "a")),
        )
        val equivalentSeasonSpelling = VodCrossSiteMatcher.match(
            request(title = "合成多季剧集 S2", season = 2, episode = 1),
            listOf(candidate(title = "合成多季剧集 第二季", season = 2, episode = 1, payload = "a")),
        )

        assertEquals(VodMatchStatus.NOT_FOUND, seasonMismatch.status)
        assertEquals(VodMatchStatus.NOT_FOUND, episodeMismatch.status)
        assertEquals(VodMatchStatus.NOT_FOUND, missingEpisode.status)
        assertEquals(VodMatchStatus.EXACT_MATCH, equivalentSeasonSpelling.status)
    }

    @Test
    fun `special version and cut markers must match on both sides`() {
        val markers = listOf("导演剪辑版", "加长版", "未删减", "抢先版", "TC", "OVA", "SP")
        markers.forEach { marker ->
            val candidateWithMarker = VodCrossSiteMatcher.match(
                request(),
                listOf(candidate(title = "合成多季剧集 $marker", payload = "a")),
            )
            val requestWithMarker = VodCrossSiteMatcher.match(
                request(title = "合成多季剧集 $marker"),
                listOf(candidate(payload = "a")),
            )
            val matchingMarker = VodCrossSiteMatcher.match(
                request(title = "合成多季剧集 $marker"),
                listOf(candidate(title = "合成多季剧集 $marker", payload = "a")),
            )

            assertEquals("one-sided marker $marker", VodMatchStatus.NOT_FOUND, candidateWithMarker.status)
            assertEquals("missing marker $marker", VodMatchStatus.NOT_FOUND, requestWithMarker.status)
            assertEquals("matching marker $marker", VodMatchStatus.EXACT_MATCH, matchingMarker.status)
        }

        val differentMarker = VodCrossSiteMatcher.match(
            request(title = "合成多季剧集 导演剪辑版"),
            listOf(candidate(title = "合成多季剧集 加长版", payload = "a")),
        )
        assertEquals(VodMatchStatus.NOT_FOUND, differentMarker.status)
    }

    @Test
    fun `season marker on one side only is rejected`() {
        val result = VodCrossSiteMatcher.match(
            request(title = "合成多季剧集", season = null, episode = null),
            listOf(candidate(title = "合成多季剧集 S2", season = null, episode = null, payload = "a")),
        )

        assertEquals(VodMatchStatus.NOT_FOUND, result.status)
    }

    @Test
    fun `same title year different areas are ambiguous and never expose payload or select first`() {
        val result = VodCrossSiteMatcher.match(
            request(area = null, genres = emptyList()),
            listOf(
                candidate(siteKey = "site-a", workId = "work-a", area = "大陆", payload = "a"),
                candidate(siteKey = "site-b", workId = "work-b", area = "香港", payload = "b"),
            ),
        )

        assertEquals(VodMatchStatus.AMBIGUOUS, result.status)
        assertNull(result.selected)
        assertTrue(result.selectedSources.isEmpty())
        assertEquals(2, result.candidates.size)
        assertTrue(result.candidates.none { it.toString().contains("https://") })
    }

    @Test
    fun `area and genre narrow after strict identity checks`() {
        val result = VodCrossSiteMatcher.match(
            request(area = "大陆", genres = listOf("剧情")),
            listOf(
                candidate(area = "香港", genres = listOf("动作"), payload = "a"),
                candidate(area = "大陆", genres = listOf("剧情"), payload = "b"),
            ),
        )

        assertEquals(VodMatchStatus.EXACT_MATCH, result.status)
        assertEquals("b", result.selected?.payload)
    }

    @Test
    fun `no eligible candidate is not found`() {
        val result = VodCrossSiteMatcher.match(
            request(year = 2024),
            listOf(candidate(year = 2023, payload = "a")),
        )
        assertEquals(VodMatchStatus.NOT_FOUND, result.status)
    }

    @Test
    fun `cache key length prefix avoids delimiter collisions and includes policy stamp`() {
        val base = VodCrossSiteMatcher.cacheKey("source-a", "work-1", "v1")
        assertEquals(base, VodCrossSiteMatcher.cacheKey("source-a", "work-1", "v1"))
        assertNotEquals(base, VodCrossSiteMatcher.cacheKey("source-a", "work-1", "v2"))
        assertNotEquals(base, VodCrossSiteMatcher.cacheKey("source-a", "work-2", "v1"))
        assertNotEquals(base, VodCrossSiteMatcher.cacheKey("other", "work-1", "v1"))
        assertNotEquals(
            VodCrossSiteMatcher.cacheKey("source-a", "a|b", "c"),
            VodCrossSiteMatcher.cacheKey("source-a", "a", "b|c"),
        )
    }

    @Test
    fun `season 1 matches explicit first season card`() {
        val result = VodCrossSiteMatcher.match(
            VodCrossSiteRequest(
                title = "权力的游戏",
                year = 2011,
                mediaType = VodCrossSiteMediaType.SERIES,
                season = 1,
            ),
            listOf(
                VodCrossSiteCandidate(
                    siteKey = "xingfan",
                    workId = "quanlideyouxidiyiji",
                    title = "权力的游戏第一季",
                    year = 2011,
                    mediaType = VodCrossSiteMediaType.SERIES,
                    payload = "s1",
                ),
            ),
        )
        assertEquals(VodMatchStatus.EXACT_MATCH, result.status)
        assertEquals("s1", result.selected?.payload)
    }

    @Test
    fun `season 1 remains compatible with untagged single season series`() {
        val result = VodCrossSiteMatcher.match(
            VodCrossSiteRequest(
                title = "花千骨",
                year = 2015,
                mediaType = VodCrossSiteMediaType.SERIES,
                season = 1,
            ),
            listOf(
                VodCrossSiteCandidate(
                    siteKey = "xingfan",
                    workId = "huaqiangu",
                    title = "花千骨",
                    year = 2015,
                    mediaType = VodCrossSiteMediaType.SERIES,
                    payload = "single",
                ),
            ),
        )
        assertEquals(VodMatchStatus.EXACT_MATCH, result.status)
        assertEquals("single", result.selected?.payload)
    }

    @Test
    fun `season 1 prefers explicit first season over untagged candidate`() {
        val result = VodCrossSiteMatcher.match(
            VodCrossSiteRequest(
                title = "权力的游戏",
                year = 2011,
                mediaType = VodCrossSiteMediaType.SERIES,
                season = 1,
            ),
            listOf(
                VodCrossSiteCandidate(
                    siteKey = "xingfan",
                    workId = "untagged",
                    title = "权力的游戏",
                    year = 2011,
                    mediaType = VodCrossSiteMediaType.SERIES,
                    payload = "untagged",
                ),
                VodCrossSiteCandidate(
                    siteKey = "xingfan",
                    workId = "s1",
                    title = "权力的游戏第一季",
                    year = 2011,
                    mediaType = VodCrossSiteMediaType.SERIES,
                    payload = "explicit-s1",
                ),
            ),
        )
        assertEquals(VodMatchStatus.EXACT_MATCH, result.status)
        assertEquals("explicit-s1", result.selected?.payload)
    }

    @Test
    fun `season 2 rejects first season and untagged candidates`() {
        val result = VodCrossSiteMatcher.match(
            VodCrossSiteRequest(
                title = "权力的游戏",
                year = 2011,
                mediaType = VodCrossSiteMediaType.SERIES,
                season = 2,
            ),
            listOf(
                VodCrossSiteCandidate(
                    siteKey = "xingfan",
                    workId = "s1",
                    title = "权力的游戏第一季",
                    year = 2011,
                    mediaType = VodCrossSiteMediaType.SERIES,
                    payload = "s1",
                ),
                VodCrossSiteCandidate(
                    siteKey = "xingfan",
                    workId = "untagged",
                    title = "权力的游戏",
                    year = 2011,
                    mediaType = VodCrossSiteMediaType.SERIES,
                    payload = "untagged",
                ),
            ),
        )
        assertEquals(VodMatchStatus.NOT_FOUND, result.status)
    }

    @Test
    fun `movie request with null season rejects tagged season 1 series`() {
        val result = VodCrossSiteMatcher.match(
            VodCrossSiteRequest(
                title = "权力的游戏",
                year = 2011,
                mediaType = VodCrossSiteMediaType.MOVIE,
                season = null,
            ),
            listOf(
                VodCrossSiteCandidate(
                    siteKey = "xingfan",
                    workId = "s1",
                    title = "权力的游戏第一季",
                    year = 2011,
                    mediaType = VodCrossSiteMediaType.UNKNOWN,
                    payload = "s1",
                ),
            ),
        )
        assertEquals(VodMatchStatus.NOT_FOUND, result.status)
    }

    @Test
    fun `season 33 matches single season airYear and accepts seriesYear as secondary fallback`() {
        val exactAirYear = VodCrossSiteMatcher.match(
            VodCrossSiteRequest(
                title = "辛普森一家",
                year = 2021,
                mediaType = VodCrossSiteMediaType.SERIES,
                season = 33,
                seriesYear = 1989,
            ),
            listOf(
                VodCrossSiteCandidate(
                    siteKey = "xingfan",
                    workId = "s33-2021",
                    title = "辛普森一家第三十三季",
                    year = 2021,
                    mediaType = VodCrossSiteMediaType.SERIES,
                    payload = "s33-2021",
                ),
            ),
        )
        assertEquals(VodMatchStatus.EXACT_MATCH, exactAirYear.status)
        assertEquals("s33-2021", exactAirYear.selected?.payload)

        val fallbackSeriesYear = VodCrossSiteMatcher.match(
            VodCrossSiteRequest(
                title = "辛普森一家",
                year = 2021,
                mediaType = VodCrossSiteMediaType.SERIES,
                season = 33,
                seriesYear = 1989,
            ),
            listOf(
                VodCrossSiteCandidate(
                    siteKey = "xingfan",
                    workId = "s33-1989",
                    title = "辛普森一家第三十三季",
                    year = 1989,
                    mediaType = VodCrossSiteMediaType.SERIES,
                    payload = "s33-1989",
                ),
            ),
        )
        assertEquals(VodMatchStatus.EXACT_MATCH, fallbackSeriesYear.status)
        assertEquals("s33-1989", fallbackSeriesYear.selected?.payload)

        val prefersAirYear = VodCrossSiteMatcher.match(
            VodCrossSiteRequest(
                title = "辛普森一家",
                year = 2021,
                mediaType = VodCrossSiteMediaType.SERIES,
                season = 33,
                seriesYear = 1989,
            ),
            listOf(
                VodCrossSiteCandidate(
                    siteKey = "xingfan",
                    workId = "s33-1989",
                    title = "辛普森一家第三十三季",
                    year = 1989,
                    mediaType = VodCrossSiteMediaType.SERIES,
                    payload = "s33-1989",
                ),
                VodCrossSiteCandidate(
                    siteKey = "xingfan",
                    workId = "s33-2021",
                    title = "辛普森一家第三十三季",
                    year = 2021,
                    mediaType = VodCrossSiteMediaType.SERIES,
                    payload = "s33-2021",
                ),
            ),
        )
        assertEquals(VodMatchStatus.EXACT_MATCH, prefersAirYear.status)
        assertEquals("s33-2021", prefersAirYear.selected?.payload)
    }

    @Test
    fun `season 33 rejects wrong season, wrong year, and untagged candidates`() {
        val result = VodCrossSiteMatcher.match(
            VodCrossSiteRequest(
                title = "辛普森一家",
                year = 2021,
                mediaType = VodCrossSiteMediaType.SERIES,
                season = 33,
                seriesYear = 1989,
            ),
            listOf(
                VodCrossSiteCandidate(
                    siteKey = "xingfan",
                    workId = "s32",
                    title = "辛普森一家第三十二季",
                    year = 2020,
                    mediaType = VodCrossSiteMediaType.SERIES,
                    payload = "s32",
                ),
                VodCrossSiteCandidate(
                    siteKey = "xingfan",
                    workId = "s33-2015",
                    title = "辛普森一家第三十三季",
                    year = 2015,
                    mediaType = VodCrossSiteMediaType.SERIES,
                    payload = "s33-2015",
                ),
                VodCrossSiteCandidate(
                    siteKey = "xingfan",
                    workId = "untagged",
                    title = "辛普森一家",
                    year = 1989,
                    mediaType = VodCrossSiteMediaType.SERIES,
                    payload = "untagged",
                ),
            ),
        )
        assertEquals(VodMatchStatus.NOT_FOUND, result.status)
    }

    @Test
    fun `verifiedAliases matches exact Chinese alias while rejecting wrong year or unverified title`() {
        val hit = VodCrossSiteMatcher.match(
            VodCrossSiteRequest(
                title = "校外",
                year = 2026,
                mediaType = VodCrossSiteMediaType.SERIES,
                season = 1,
                verifiedAliases = listOf("校园之外", "校園戀曲"),
            ),
            listOf(
                VodCrossSiteCandidate(
                    siteKey = "ncat22",
                    workId = "oc-1",
                    title = "校园之外第一季",
                    year = 2026,
                    mediaType = VodCrossSiteMediaType.SERIES,
                    payload = "oc-1",
                ),
            ),
        )
        assertEquals(VodMatchStatus.EXACT_MATCH, hit.status)
        assertEquals("oc-1", hit.selected?.payload)

        val wrongYear = VodCrossSiteMatcher.match(
            VodCrossSiteRequest(
                title = "校外",
                year = 2026,
                mediaType = VodCrossSiteMediaType.SERIES,
                season = 1,
                verifiedAliases = listOf("校园之外"),
            ),
            listOf(
                VodCrossSiteCandidate(
                    siteKey = "ncat22",
                    workId = "oc-2025",
                    title = "校园之外第一季",
                    year = 2025,
                    mediaType = VodCrossSiteMediaType.SERIES,
                    payload = "oc-2025",
                ),
            ),
        )
        assertEquals(VodMatchStatus.NOT_FOUND, wrongYear.status)

        val unverifiedTitle = VodCrossSiteMatcher.match(
            VodCrossSiteRequest(
                title = "校外",
                year = 2026,
                mediaType = VodCrossSiteMediaType.SERIES,
                season = 1,
                verifiedAliases = listOf("校园之外"),
            ),
            listOf(
                VodCrossSiteCandidate(
                    siteKey = "ncat22",
                    workId = "other",
                    title = "校园大逃杀第一季",
                    year = 2026,
                    mediaType = VodCrossSiteMediaType.SERIES,
                    payload = "other",
                ),
            ),
        )
        assertEquals(VodMatchStatus.NOT_FOUND, unverifiedTitle.status)
    }
}
