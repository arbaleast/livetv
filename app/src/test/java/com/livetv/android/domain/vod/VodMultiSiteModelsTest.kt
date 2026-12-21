package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VodMultiSiteModelsTest {

    private fun ref(providerId: String = "") = VodEpisodeRef(
        siteKey = "alpha",
        workId = "w1",
        sourceId = "s1",
        episodeId = "e1",
        playPageUrl = "https://alpha.example.test/play/1",
        providerId = providerId,
    )

    private fun group(availability: VodSourceAvailability) = VodSourceGroup(
        sourceId = "s1",
        providerId = "p1",
        displayName = "线路",
        availability = availability,
        episodes = emptyList(),
    )

    private fun candidate(
        title: String,
        year: Int?,
        area: String? = null,
        genres: List<String> = emptyList(),
    ) = VodMatchCandidate(
        title = title,
        year = year,
        area = area,
        genres = genres,
    )

    @Test
    fun `only loaded state with playable source can play immediately`() {
        assertTrue(VodAsyncSourcesState.Loaded(listOf(group(VodSourceAvailability.AVAILABLE))).canPlayImmediately)
        assertTrue(VodAsyncSourcesState.Loaded(listOf(group(VodSourceAvailability.DEGRADED))).canPlayImmediately)
        assertFalse(VodAsyncSourcesState.Loaded(listOf(group(VodSourceAvailability.UNAVAILABLE))).canPlayImmediately)
        assertFalse(VodAsyncSourcesState.Loaded(listOf(group(VodSourceAvailability.UNVERIFIED))).canPlayImmediately)
        assertFalse(VodAsyncSourcesState.Loaded(emptyList()).canPlayImmediately)
        assertFalse(VodAsyncSourcesState.Idle.canPlayImmediately)
        assertFalse(VodAsyncSourcesState.Loading.canPlayImmediately)
        assertFalse(VodAsyncSourcesState.Ambiguous(emptyList()).canPlayImmediately)
        assertFalse(VodAsyncSourcesState.NoMatch.canPlayImmediately)
        assertFalse(VodAsyncSourcesState.Failed(VodSiteError.NoTrustedMatch).canPlayImmediately)
    }

    @Test
    fun `compatibility models keep old positional construction`() {
        val detail = VodWorkDetail(
            "alpha",
            "w1",
            "标题",
            "https://alpha.example.test/poster.jpg",
            "简介",
            emptyList(),
        )
        assertNull(detail.year)
        assertNull(detail.area)
        assertTrue(detail.genres.isEmpty())
        assertEquals(VodAsyncSourcesState.Idle, detail.sourcesState)
        assertEquals(VodSourceAvailability.AVAILABLE.name, "AVAILABLE")

        val ref = VodEpisodeRef(
            "alpha",
            "w1",
            "s1",
            "e1",
            "https://alpha.example.test/play/1",
        )
        assertEquals("", ref.providerId)
        assertEquals("p1", VodEpisodeRef("alpha", "w1", "s1", "e1", "https://alpha.example.test/play/1", "p1").providerId)
    }

    @Test
    fun `reserved models default to empty playback headers`() {
        val request = VodCursorPageRequest(categoryId = "tv")
        assertNull(request.pageCursor)
        assertTrue(request.filterParams.isEmpty())

        val result = VodCursorPageResult(items = listOf("a"), nextCursor = "next", hasMore = true)
        assertEquals(listOf("a"), result.items)
        assertEquals("next", result.nextCursor)
        assertTrue(result.hasMore)

        val media = VodResolvedMedia(
            url = "https://cdn.example.test/1.m3u8",
            format = "hls",
            mimeType = "application/vnd.apple.mpegurl",
            ttlMillis = 60_000,
        )
        assertTrue(media.playbackMediaHeaders.isEmpty())
    }

    @Test
    fun `matching requires title and year before any disambiguation`() {
        val target = candidate("Same", year = null, area = "US", genres = listOf("Action"))
        assertEquals(
            VodMatchStatus.INSUFFICIENT_METADATA,
            VodMatchPolicy.match(target, listOf(candidate("Same", 2020, "US", listOf("Action")))).status,
        )
        assertEquals(
            VodMatchStatus.INSUFFICIENT_METADATA,
            VodMatchPolicy.match(candidate(" ", 2020), listOf(candidate("Same", 2020))).status,
        )
    }

    @Test
    fun `matching normalizes title and selects unique candidate`() {
        val selected = candidate("Spider Man", 2002, "US", listOf("Action"))
        val result = VodMatchPolicy.match(
            target = candidate("  Spider   Man  ", 2002),
            candidates = listOf(candidate("Spider Man", 2004), selected),
        )
        assertEquals(VodMatchStatus.EXACT_MATCH, result.status)
        assertEquals(selected, result.selected)
        assertEquals(VodMatchStatus.EXACT_MATCH, VodMatchPolicy.status(candidate("spider man", 2002), listOf(selected)))
    }

    @Test
    fun `matching reports ambiguous and uses optional metadata to disambiguate`() {
        val us = candidate("Same", 2020, "US", listOf("Action", "Drama"))
        val jp = candidate("Same", 2020, "JP", listOf("Drama"))
        val candidates = listOf(us, jp)

        val ambiguous = VodMatchPolicy.match(candidate("Same", 2020), candidates)
        assertEquals(VodMatchStatus.AMBIGUOUS, ambiguous.status)
        assertNull(ambiguous.selected)
        assertEquals(2, ambiguous.candidates.size)

        val byArea = VodMatchPolicy.match(candidate("Same", 2020, area = "jp"), candidates)
        assertEquals(VodMatchStatus.EXACT_MATCH, byArea.status)
        assertEquals(jp, byArea.selected)

        val byGenre = VodMatchPolicy.match(candidate("Same", 2020, genres = listOf("ACTION")), candidates)
        assertEquals(VodMatchStatus.EXACT_MATCH, byGenre.status)
        assertEquals(us, byGenre.selected)

        val noOptionalMatch = VodMatchPolicy.match(candidate("Same", 2020, area = "KR"), candidates)
        assertEquals(VodMatchStatus.AMBIGUOUS, noOptionalMatch.status)
        assertEquals(2, noOptionalMatch.candidates.size)
    }

    @Test
    fun `matching reports not found for missing title or year`() {
        val candidates = listOf(candidate("Other", 2020))
        assertEquals(VodMatchStatus.NOT_FOUND, VodMatchPolicy.match(candidate("Missing", 2020), candidates).status)
        assertEquals(VodMatchStatus.NOT_FOUND, VodMatchPolicy.match(candidate("Other", 2021), candidates).status)
        assertEquals(VodMatchStatus.EXACT_MATCH, VodMatchPolicy.match(candidate("Other", 2020), candidates).status)
    }
}
