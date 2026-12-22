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
        val base = VodCrossSiteMatcher.cacheKey("pomo", "work-1", "v1")
        assertEquals(base, VodCrossSiteMatcher.cacheKey("pomo", "work-1", "v1"))
        assertNotEquals(base, VodCrossSiteMatcher.cacheKey("pomo", "work-1", "v2"))
        assertNotEquals(base, VodCrossSiteMatcher.cacheKey("pomo", "work-2", "v1"))
        assertNotEquals(base, VodCrossSiteMatcher.cacheKey("other", "work-1", "v1"))
        assertNotEquals(
            VodCrossSiteMatcher.cacheKey("pomo", "a|b", "c"),
            VodCrossSiteMatcher.cacheKey("pomo", "a", "b|c"),
        )
    }
}
