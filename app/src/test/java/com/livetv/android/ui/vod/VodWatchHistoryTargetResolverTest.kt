package com.livetv.android.ui.vod

import com.livetv.android.data.vod.VodDiscoveryDetail
import com.livetv.android.data.vod.VodDiscoveryItem
import com.livetv.android.data.vod.VodDiscoveryProvider
import com.livetv.android.data.vod.VodDiscoveryResult
import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodCrossSiteMediaType
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodMetadata
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodWatchHistoryEntry
import com.livetv.android.domain.vod.VodWorkDetail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VodWatchHistoryTargetResolverTest {

    private val episodes = listOf(
        VodEpisode(
            title = "第1集",
            ref = VodEpisodeRef(
                siteKey = "ikanbot",
                workId = "w1",
                sourceId = "s1",
                episodeId = "e1",
                playPageUrl = "https://example.test/play/1",
                providerId = "ikanbot",
            ),
        ),
        VodEpisode(
            title = "第2集",
            ref = VodEpisodeRef(
                siteKey = "ikanbot",
                workId = "w1",
                sourceId = "s1",
                episodeId = "e2",
                playPageUrl = "https://example.test/play/2",
                providerId = "ikanbot",
            ),
        ),
    )

    private fun entry(
        siteKey: String? = "ikanbot",
        originWorkId: String? = "w1",
        episodeNumber: Int = 1,
        positionMs: Long? = 500_000L,
        completed: Boolean = false,
        mediaType: VodCrossSiteMediaType = VodCrossSiteMediaType.SERIES,
        categoryId: String = "tv",
    ) = VodWatchHistoryEntry(
        workKey = if (siteKey == "tmdb") "tmdb:tv:$originWorkId" else "site:$siteKey:$originWorkId",
        originSiteKey = siteKey,
        originWorkId = originWorkId,
        title = "测试作品",
        posterUrl = null,
        categoryId = categoryId,
        mediaType = mediaType,
        year = 2024,
        area = null,
        genres = emptyList(),
        verifiedAliases = emptyList(),
        seasonNumber = 1,
        episodeNumber = episodeNumber,
        episodeName = null,
        positionMs = positionMs,
        durationMs = 2_400_000L,
        completed = completed,
        lastPlayedAt = 1_000L,
        episodes = emptyList(),
    )

    private fun loader(seasons: List<VodSeason>): VodCatalogLoader = object : VodCatalogLoader {
        override fun loadPage(categoryId: String, page: Int): VodPageResult = error("unused")
        override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult =
            VodDetailResult.Success(
                VodWorkDetail(
                    siteKey = "ikanbot",
                    workId = workId,
                    title = "测试作品",
                    posterUrl = "",
                    synopsis = "",
                    seasons = seasons,
                ),
            )

        override fun searchPage(query: String, page: Int): VodSearchPageResult = error("unused")
    }

    private class FakeDiscoveryProvider(
        private val detail: VodDiscoveryDetail? = null,
        private val seasons: Map<Pair<String, Int>, VodSeason> = emptyMap(),
        private val searchItems: List<VodDiscoveryItem> = emptyList(),
    ) : VodDiscoveryProvider {
        val seasonRequests = mutableListOf<Pair<String, Int>>()

        override fun isConfigured(): Boolean = detail != null
        override fun discover(
            mediaType: String,
            page: Int,
            forceRefresh: Boolean,
            onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)?,
        ): VodDiscoveryResult<List<VodDiscoveryItem>> = failure()

        override fun discoverZhHotTv(
            forceRefresh: Boolean,
            onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)?,
        ): VodDiscoveryResult<List<VodDiscoveryItem>> = failure()

        override fun discoverTrending(
            forceRefresh: Boolean,
            onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)?,
        ): VodDiscoveryResult<List<VodDiscoveryItem>> = failure()

        override fun search(
            query: String,
            page: Int,
            forceRefresh: Boolean,
            onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)?,
        ): VodDiscoveryResult<List<VodDiscoveryItem>> =
            if (searchItems.isEmpty()) failure() else VodDiscoveryResult.Success(searchItems)

        override fun loadDetail(
            mediaType: String,
            tmdbId: String,
            forceRefresh: Boolean,
            onBackgroundRefresh: ((VodDiscoveryResult<VodDiscoveryDetail>) -> Unit)?,
        ): VodDiscoveryResult<VodDiscoveryDetail> =
            detail?.let { VodDiscoveryResult.Success(it) }
                ?: VodDiscoveryResult.Failure(VodSiteError.NetworkUnavailable)

        override fun loadSeason(
            tmdbId: String,
            seasonNumber: Int,
            forceRefresh: Boolean,
            onBackgroundRefresh: ((VodDiscoveryResult<VodSeason>) -> Unit)?,
        ): VodDiscoveryResult<VodSeason> {
            seasonRequests += tmdbId to seasonNumber
            return seasons[tmdbId to seasonNumber]?.let { VodDiscoveryResult.Success(it) }
                ?: VodDiscoveryResult.Failure(VodSiteError.NetworkUnavailable)
        }

        private fun failure(): VodDiscoveryResult.Failure =
            VodDiscoveryResult.Failure(VodSiteError.NetworkUnavailable)
    }

    private val unavailableDiscovery = FakeDiscoveryProvider()

    private fun resolver(
        seasons: List<VodSeason>,
        siteEnabled: Boolean = true,
    ) = VodWatchHistoryTargetResolver(
        discoveryProvider = unavailableDiscovery,
        catalogLoaderFor = { siteKey -> if (siteKey == "ikanbot") loader(seasons) else null },
        isSiteEnabled = { siteEnabled },
    )

    private fun season(vararg list: VodEpisode) = listOf(
        VodSeason(seasonNumber = 1, title = "第 1 季", episodes = list.toList()),
    )

    private fun tmdbSeason(seasonNumber: Int, episodeCount: Int) = VodSeason(
        seasonNumber = seasonNumber,
        title = "第 $seasonNumber 季",
        episodes = (1..episodeCount).map { number ->
            VodEpisode(
                title = "第$number 集",
                ref = VodEpisodeRef(
                    siteKey = "tmdb",
                    workId = "123",
                    sourceId = "s$seasonNumber",
                    episodeId = "s${seasonNumber}e$number",
                    playPageUrl = null,
                    providerId = "tmdb",
                ),
            )
        },
    )

    private fun discoveryDetail(
        tmdbId: String = "123",
        seasonNumbers: List<Int> = listOf(1, 2),
    ) = VodDiscoveryDetail(
        canonicalId = "tmdb:tv:$tmdbId",
        mediaType = "tv",
        metadata = VodMetadata(
            titleZh = "测试作品",
            originalTitle = "Test Work",
            posterUrl = null,
            backdropUrl = null,
            releaseDate = "2024-01-01",
            region = null,
            castAndCrew = emptyList(),
            synopsis = null,
            tmdbRating = 8.0,
            doubanRating = null,
        ),
        seasons = seasonNumbers.map { number ->
            VodSeason(seasonNumber = number, title = "第 $number 季")
        },
        tmdbId = tmdbId,
    )

    private fun discoveryResolver(provider: VodDiscoveryProvider) = VodWatchHistoryTargetResolver(
        discoveryProvider = provider,
        catalogLoaderFor = { null },
        isSiteEnabled = { false },
    )

    @Test
    fun `completed series resumes next episode from zero`() {
        val outcome = resolver(season(*episodes.toTypedArray())).resolve(
            entry(episodeNumber = 1, positionMs = null, completed = true),
        )
        assertTrue(outcome is VodHistoryResumeOutcome.Play)
        val play = outcome as VodHistoryResumeOutcome.Play
        assertEquals("e2", play.selectedRef.episodeId)
        assertEquals(0L, play.startPositionMs)
        assertEquals(2, play.ordered.size)
    }

    @Test
    fun `completed final episode restarts same episode from zero`() {
        val outcome = resolver(season(episodes.first())).resolve(
            entry(episodeNumber = 1, positionMs = null, completed = true),
        )
        assertTrue(outcome is VodHistoryResumeOutcome.Play)
        val play = outcome as VodHistoryResumeOutcome.Play
        assertEquals("e1", play.selectedRef.episodeId)
        assertEquals(0L, play.startPositionMs)
    }

    @Test
    fun `in-progress series resumes same episode at saved position`() {
        val outcome = resolver(season(*episodes.toTypedArray())).resolve(
            entry(episodeNumber = 2, positionMs = 500_000L),
        )
        assertTrue(outcome is VodHistoryResumeOutcome.Play)
        val play = outcome as VodHistoryResumeOutcome.Play
        assertEquals("e2", play.selectedRef.episodeId)
        assertEquals(500_000L, play.startPositionMs)
    }

    @Test
    fun `completed movie restarts from zero`() {
        val movieSeason = listOf(
            VodSeason(
                seasonNumber = 1,
                title = "正片",
                episodes = listOf(
                    VodEpisode(
                        title = "正片",
                        ref = episodes.first().ref.copy(episodeId = "movie-1"),
                    ),
                ),
            ),
        )
        val outcome = resolver(movieSeason).resolve(
            entry(
                mediaType = VodCrossSiteMediaType.MOVIE,
                categoryId = "movie",
                positionMs = null,
                completed = true,
            ),
        )
        assertTrue(outcome is VodHistoryResumeOutcome.Play)
        val play = outcome as VodHistoryResumeOutcome.Play
        assertEquals("movie-1", play.selectedRef.episodeId)
        assertEquals(0L, play.startPositionMs)
    }

    @Test
    fun `disabled source without strict match falls back to detail page`() {
        val outcome = resolver(season(*episodes.toTypedArray()), siteEnabled = false).resolve(
            entry(episodeNumber = 1),
        )
        assertTrue(outcome is VodHistoryResumeOutcome.OpenDetail)
        val open = outcome as VodHistoryResumeOutcome.OpenDetail
        assertEquals("测试作品", open.work.title)
        assertTrue(open.notice.isNotBlank())
    }

    @Test
    fun `tmdb series loads season episodes and resumes saved episode`() {
        val provider = FakeDiscoveryProvider(
            detail = discoveryDetail(),
            seasons = mapOf(("123" to 1) to tmdbSeason(1, 2)),
        )
        val outcome = discoveryResolver(provider).resolve(
            entry(
                siteKey = "tmdb",
                originWorkId = "123",
                episodeNumber = 2,
                positionMs = 500_000L,
            ),
        )
        assertTrue(outcome is VodHistoryResumeOutcome.Play)
        val play = outcome as VodHistoryResumeOutcome.Play
        assertEquals("tmdb", play.selectedRef.siteKey)
        assertEquals("s1e2", play.selectedRef.episodeId)
        assertEquals(2, play.ordered.size)
        assertEquals(500_000L, play.startPositionMs)
        assertEquals(listOf("123" to 1), provider.seasonRequests)
    }

    @Test
    fun `tmdb completed middle episode advances within loaded season`() {
        val provider = FakeDiscoveryProvider(
            detail = discoveryDetail(),
            seasons = mapOf(("123" to 1) to tmdbSeason(1, 2)),
        )
        val outcome = discoveryResolver(provider).resolve(
            entry(
                siteKey = "tmdb",
                originWorkId = "123",
                episodeNumber = 1,
                positionMs = null,
                completed = true,
            ),
        )
        assertTrue(outcome is VodHistoryResumeOutcome.Play)
        val play = outcome as VodHistoryResumeOutcome.Play
        assertEquals("s1e2", play.selectedRef.episodeId)
        assertEquals(0L, play.startPositionMs)
        assertEquals(listOf("123" to 1), provider.seasonRequests)
    }

    @Test
    fun `tmdb completed final episode loads next season and starts episode one`() {
        val provider = FakeDiscoveryProvider(
            detail = discoveryDetail(),
            seasons = mapOf(
                ("123" to 1) to tmdbSeason(1, 2),
                ("123" to 2) to tmdbSeason(2, 1),
            ),
        )
        val outcome = discoveryResolver(provider).resolve(
            entry(
                siteKey = "tmdb",
                originWorkId = "123",
                episodeNumber = 2,
                positionMs = null,
                completed = true,
            ),
        )
        assertTrue(outcome is VodHistoryResumeOutcome.Play)
        val play = outcome as VodHistoryResumeOutcome.Play
        assertEquals("s2e1", play.selectedRef.episodeId)
        assertEquals(2, play.seasonNumber)
        assertEquals(0L, play.startPositionMs)
        assertEquals(listOf("123" to 1, "123" to 2), provider.seasonRequests)
    }

    @Test
    fun `legacy numeric work id without origin site loads tmdb detail and resumes`() {
        val provider = FakeDiscoveryProvider(
            detail = discoveryDetail(),
            seasons = mapOf(("123" to 1) to tmdbSeason(1, 2)),
        )
        val legacyEntry = entry(
            siteKey = null,
            originWorkId = "123",
            episodeNumber = 2,
            positionMs = 500_000L,
        ).copy(
            workKey = "legacy:123",
            title = "加载中…",
        )

        val outcome = discoveryResolver(provider).resolve(legacyEntry)
        assertTrue(outcome is VodHistoryResumeOutcome.Play)
        val play = outcome as VodHistoryResumeOutcome.Play
        assertEquals("tmdb", play.selectedRef.siteKey)
        assertEquals("s1e2", play.selectedRef.episodeId)
        assertEquals(500_000L, play.startPositionMs)
        assertEquals(listOf("123" to 1), provider.seasonRequests)
    }

    @Test
    fun `disabled source strict tmdb match resumes series and reports source switch`() {
        val provider = FakeDiscoveryProvider(
            detail = discoveryDetail(),
            seasons = mapOf(("123" to 1) to tmdbSeason(1, 2)),
            searchItems = listOf(
                VodDiscoveryItem(
                    canonicalId = "tmdb:tv:123",
                    mediaType = "tv",
                    metadata = discoveryDetail().metadata,
                    tmdbId = "123",
                ),
            ),
        )
        val outcome = discoveryResolver(provider).resolve(
            entry(siteKey = "ikanbot", episodeNumber = 1, positionMs = 500_000L),
        )
        assertTrue(outcome is VodHistoryResumeOutcome.Play)
        val play = outcome as VodHistoryResumeOutcome.Play
        assertEquals("tmdb", play.work.siteKey)
        assertEquals("s1e1", play.selectedRef.episodeId)
        assertEquals(500_000L, play.startPositionMs)
        assertTrue(play.switchedSource)
    }
}
