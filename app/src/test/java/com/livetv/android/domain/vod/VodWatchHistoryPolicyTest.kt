package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class VodWatchHistoryPolicyTest {

    private fun episode(
        season: Int = 1,
        number: Int = 1,
        positionMs: Long? = null,
        durationMs: Long? = 2_400_000L,
        completed: Boolean = false,
        watchedAt: Long = 1_000L,
        name: String? = null,
    ) = VodEpisodeProgress(
        seasonNumber = season,
        episodeNumber = number,
        episodeName = name,
        positionMs = positionMs,
        durationMs = durationMs,
        completed = completed,
        lastWatchedAt = watchedAt,
    )

    private fun entry(
        workKey: String = "site:ikanbot:w1",
        title: String = "测试作品",
        mediaType: VodCrossSiteMediaType = VodCrossSiteMediaType.SERIES,
        categoryId: String? = "tv",
        season: Int = 1,
        episodeNumber: Int = 1,
        positionMs: Long? = 600_000L,
        durationMs: Long? = 2_400_000L,
        completed: Boolean = false,
        lastPlayedAt: Long = 10_000L,
        episodes: List<VodEpisodeProgress> = emptyList(),
    ) = VodWatchHistoryEntry(
        workKey = workKey,
        originSiteKey = "ikanbot",
        originWorkId = workKey.substringAfterLast(':'),
        title = title,
        posterUrl = null,
        categoryId = categoryId,
        mediaType = mediaType,
        year = 2024,
        area = null,
        genres = emptyList(),
        verifiedAliases = emptyList(),
        seasonNumber = season,
        episodeNumber = episodeNumber,
        episodeName = null,
        positionMs = positionMs,
        durationMs = durationMs,
        completed = completed,
        lastPlayedAt = lastPlayedAt,
        episodes = episodes,
    )

    private fun draft(
        workKey: String = "site:ikanbot:w1",
        title: String = "测试作品",
        mediaType: VodCrossSiteMediaType? = VodCrossSiteMediaType.SERIES,
        categoryId: String? = "tv",
        season: Int = 1,
        episodeNumber: Int = 1,
        positionMs: Long? = 600_000L,
        durationMs: Long? = 2_400_000L,
        completed: Boolean = false,
    ) = VodWatchHistoryDraft(
        workKey = workKey,
        originSiteKey = "ikanbot",
        originWorkId = workKey.substringAfterLast(':'),
        title = title,
        posterUrl = null,
        categoryId = categoryId,
        mediaType = mediaType,
        year = 2024,
        area = null,
        genres = emptyList(),
        verifiedAliases = emptyList(),
        seasonNumber = season,
        episodeNumber = episodeNumber,
        episodeName = null,
        positionMs = positionMs,
        durationMs = durationMs,
        completed = completed,
    )

    @Test
    fun `mergeEpisode aggregates by work and keeps latest episode first`() {
        val first = VodWatchHistoryPolicy.mergeEpisode(
            existing = null,
            draft = draft(episodeNumber = 1, positionMs = 300_000L),
            nowMs = 10_000L,
            actualPlayedMs = 20_000L,
        )
        assertNotNull(first)
        assertEquals(1, first!!.episodeNumber)

        val second = VodWatchHistoryPolicy.mergeEpisode(
            existing = first,
            draft = draft(episodeNumber = 2, positionMs = 500_000L),
            nowMs = 20_000L,
            actualPlayedMs = 30_000L,
        )
        assertNotNull(second)
        assertEquals(2, second!!.episodeNumber)
        assertEquals(500_000L, second.positionMs)
        assertEquals(2, second.episodes.size)
        assertEquals(2, second.episodes.first().episodeNumber)
        assertEquals(1, second.episodes.last().episodeNumber)
        assertEquals("测试作品", second.title)
    }

    @Test
    fun `continueWatchingItems sorts by lastPlayedAt and limits to eight`() {
        val entries = (1..10).map { index ->
            entry(
                workKey = "site:ikanbot:w$index",
                title = "作品$index",
                lastPlayedAt = index * 1_000L,
            )
        }
        val items = VodWatchHistoryPolicy.continueWatchingItems(entries)
        assertEquals(VodWatchHistoryPolicy.CONTINUE_LIMIT, items.size)
        assertEquals("site:ikanbot:w10", items.first().entry.workKey)
        assertEquals("site:ikanbot:w3", items.last().entry.workKey)
        assertTrue(items.zipWithNext().all { (a, b) -> a.entry.lastPlayedAt >= b.entry.lastPlayedAt })
    }

    @Test
    fun `groupByDay buckets today yesterday and earlier while dropping empty groups`() {
        val zone = ZoneId.of("UTC")
        val now = Instant.parse("2026-12-25T12:00:00Z").toEpochMilli()
        val today = entry(workKey = "today", lastPlayedAt = now - 60_000L)
        val yesterday = entry(workKey = "yesterday", lastPlayedAt = now - 24 * 3_600_000L)
        val earlier = entry(workKey = "earlier", lastPlayedAt = now - 72 * 3_600_000L)

        val groups = VodWatchHistoryPolicy.groupByDay(listOf(earlier, today, yesterday), now, zone)
        assertEquals(
            listOf(
                VodHistoryDayBucket.TODAY,
                VodHistoryDayBucket.YESTERDAY,
                VodHistoryDayBucket.EARLIER,
            ),
            groups.map { it.bucket },
        )
        assertEquals(listOf("today", "yesterday", "earlier"), groups.flatMap { g -> g.entries.map { it.workKey } })

        val withoutYesterday = VodWatchHistoryPolicy.groupByDay(listOf(today, earlier), now, zone)
        assertEquals(
            listOf(VodHistoryDayBucket.TODAY, VodHistoryDayBucket.EARLIER),
            withoutYesterday.map { it.bucket },
        )
    }

    @Test
    fun `short play below five seconds cannot overwrite an existing breakpoint`() {
        val existing = entry(
            positionMs = 600_000L,
            episodes = listOf(episode(number = 1, positionMs = 600_000L)),
        )
        assertTrue(VodWatchHistoryPolicy.shouldProtectShortPlay(existing.episodes.first(), 4_999L))
        assertFalse(VodWatchHistoryPolicy.shouldProtectShortPlay(existing.episodes.first(), 5_000L))

        val blocked = VodWatchHistoryPolicy.mergeEpisode(
            existing = existing,
            draft = draft(positionMs = 2_000L),
            nowMs = 20_000L,
            actualPlayedMs = 3_000L,
        )
        assertNull(blocked)

        val accepted = VodWatchHistoryPolicy.mergeEpisode(
            existing = existing,
            draft = draft(positionMs = 8_000L),
            nowMs = 30_000L,
            actualPlayedMs = 6_000L,
        )
        assertNotNull(accepted)
        assertEquals(8_000L, accepted!!.positionMs)
    }

    @Test
    fun `completed episode restarts or advances but keeps movie on first play`() {
        assertTrue(VodWatchHistoryPolicy.isEpisodeCompleted(950_000L, 1_000_000L))
        assertFalse(VodWatchHistoryPolicy.isEpisodeCompleted(949_999L, 1_000_000L))
        assertTrue(VodWatchHistoryPolicy.isEpisodeCompleted(70_000L, 100_000L))
        assertFalse(VodWatchHistoryPolicy.isEpisodeCompleted(69_999L, 100_000L))
        assertFalse(VodWatchHistoryPolicy.isEpisodeCompleted(null, 100_000L))

        val completedSeries = entry(completed = true, positionMs = null, durationMs = 1_000L)
        val seriesDecision = VodWatchHistoryPolicy.resumeDecision(completedSeries)
        assertEquals(VodResumeDecision(playNextEpisode = true, startPositionMs = 0L), seriesDecision)

        val completedMovie = entry(
            mediaType = VodCrossSiteMediaType.MOVIE,
            categoryId = "movie",
            completed = true,
            positionMs = null,
            durationMs = 1_000L,
        )
        assertEquals(
            VodResumeDecision(playNextEpisode = false, startPositionMs = 0L),
            VodWatchHistoryPolicy.resumeDecision(completedMovie),
        )

        val inProgress = entry(positionMs = 222_000L, durationMs = 1_000_000L)
        assertEquals(
            VodResumeDecision(playNextEpisode = false, startPositionMs = 222_000L),
            VodWatchHistoryPolicy.resumeDecision(inProgress),
        )
    }

    @Test
    fun `breakpoint summary differentiates movie and series states`() {
        val series = entry(episodeNumber = 12, positionMs = 1_344_000L, durationMs = 2_430_000L)
        assertTrue(VodWatchHistoryPolicy.breakpointSummary(series).startsWith("第 1 季 第 12 集 · 剩 "))

        val finished = entry(episodeNumber = 3, completed = true, positionMs = null)
        assertEquals("第 1 季 第 3 集 · 已看完", VodWatchHistoryPolicy.breakpointSummary(finished))

        val movieHere = entry(
            mediaType = VodCrossSiteMediaType.MOVIE,
            categoryId = "movie",
            positionMs = 600_000L,
            durationMs = 2_400_000L,
        )
        assertEquals("剩 30 分钟", VodWatchHistoryPolicy.breakpointSummary(movieHere))

        val movieUnknownDuration = entry(
            mediaType = VodCrossSiteMediaType.MOVIE,
            categoryId = "movie",
            positionMs = 600_000L,
            durationMs = null,
        )
        assertEquals("已看 10:00", VodWatchHistoryPolicy.breakpointSummary(movieUnknownDuration))
    }

    @Test
    fun `placeholder numeric titles never surface and season zero omits season label`() {
        val placeholder = entry(workKey = "legacy:41891", title = "41891")
        assertEquals("加载中…", VodWatchHistoryPolicy.displayTitle(placeholder))
        assertTrue(VodWatchHistoryPolicy.isPlaceholderEntryTitle(placeholder))
        assertEquals("", VodWatchHistoryPolicy.titleForStorage("41891", "41891"))
        assertEquals("死神", VodWatchHistoryPolicy.titleForStorage(" 死神 ", "41891"))

        val special = entry(season = 0, episodeNumber = 6)
        assertEquals("第 6 集 · 剩 30 分钟", VodWatchHistoryPolicy.breakpointSummary(special))
        val seasonThree = entry(season = 3, episodeNumber = 6)
        assertTrue(VodWatchHistoryPolicy.breakpointSummary(seasonThree).startsWith("第 3 季 第 6 集 · 剩 "))
        val movie = entry(
            mediaType = VodCrossSiteMediaType.MOVIE,
            categoryId = "movie",
            season = 2,
            episodeNumber = 5,
        )
        assertEquals("", VodWatchHistoryPolicy.episodeLabel(movie))
    }

    @Test
    fun `missing or zero duration hides progress and falls back to watched time`() {
        val shortLegacy = entry(
            episodeNumber = 6,
            positionMs = 4_978L,
            durationMs = null,
        )
        assertFalse(VodWatchHistoryPolicy.hasValidDuration(shortLegacy))
        assertEquals(0, VodWatchHistoryPolicy.progressPercent(shortLegacy))
        assertEquals("已看 00:04", VodWatchHistoryPolicy.exactTimeText(shortLegacy))
        assertEquals("第 1 季 第 6 集 · 已看 00:04", VodWatchHistoryPolicy.breakpointSummary(shortLegacy))

        val zeroDuration = shortLegacy.copy(durationMs = 0L)
        assertFalse(VodWatchHistoryPolicy.hasValidDuration(zeroDuration))
        assertEquals(0, VodWatchHistoryPolicy.progressPercent(zeroDuration))
        assertEquals("已看 00:04", VodWatchHistoryPolicy.exactTimeText(zeroDuration))

        val known = entry(
            season = 1,
            episodeNumber = 12,
            positionMs = 1_334_000L,
            durationMs = 2_430_000L,
        )
        assertTrue(VodWatchHistoryPolicy.hasValidDuration(known))
        assertEquals("22:14 / 40:30", VodWatchHistoryPolicy.exactTimeText(known))
        assertTrue(VodWatchHistoryPolicy.progressPercent(known) in 54..55)
    }

    @Test
    fun `explicit restart overrides short play protection and display uses latest episode`() {
        val existing = entry(
            episodeNumber = 1,
            positionMs = 600_000L,
            completed = true,
            episodes = listOf(episode(number = 1, positionMs = null, completed = true)),
        )
        val restarted = VodWatchHistoryPolicy.mergeEpisode(
            existing = existing,
            draft = draft(positionMs = 0L).copy(restartFromBeginning = true),
            nowMs = 20_000L,
            actualPlayedMs = 1_000L,
        )
        assertNotNull(restarted)
        assertFalse(restarted!!.completed)
        assertTrue(restarted.positionMs == null || restarted.positionMs == 0L)

        val latest = episode(season = 2, number = 5, positionMs = 100_000L, durationMs = null, name = "第五集")
        val display = VodWatchHistoryPolicy.displayEntry(
            VodContinueWatchingItem(entry = existing, episode = latest),
        )
        assertEquals(2, display.seasonNumber)
        assertEquals(5, display.episodeNumber)
        assertEquals(100_000L, display.positionMs)
        assertNull(display.durationMs)
        assertEquals("第五集", display.episodeName)
    }
}
