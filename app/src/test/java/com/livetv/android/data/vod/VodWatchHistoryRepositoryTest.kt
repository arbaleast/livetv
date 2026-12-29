package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodCrossSiteMediaType
import com.livetv.android.domain.vod.VodEpisodeProgress
import com.livetv.android.domain.vod.VodHistoryWriteResult
import com.livetv.android.domain.vod.VodLegacyHistoryMetadata
import com.livetv.android.domain.vod.VodWatchHistoryDraft
import com.livetv.android.domain.vod.VodWatchHistoryEntry
import com.livetv.android.domain.vod.VodWatchHistoryPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

class VodWatchHistoryRepositoryTest {

    private class FakeBackend : VodKeyValueBackend {
        val values = mutableMapOf<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }
    }

    private fun repository(
        backend: FakeBackend = FakeBackend(),
        clock: () -> Long = { 1_000L },
    ): VodWatchHistoryRepository = VodWatchHistoryRepository(
        backend = backend,
        legacyStore = null,
        clockMs = clock,
        metadataLookup = { null },
        ioExecutor = Executor { it.run() },
        onWarning = {},
    )

    private fun draft(
        workKey: String,
        workId: String = workKey.substringAfterLast(':'),
        title: String = "作品$workId",
        posterUrl: String? = null,
        episodeNumber: Int = 1,
        positionMs: Long = 600_000L,
        durationMs: Long = 2_400_000L,
        completed: Boolean = false,
        mediaType: VodCrossSiteMediaType = VodCrossSiteMediaType.SERIES,
        categoryId: String = if (mediaType == VodCrossSiteMediaType.MOVIE) "movie" else "tv",
        backdropUrl: String? = null,
        titleLogoUrl: String? = null,
    ) = VodWatchHistoryDraft(
        workKey = workKey,
        originSiteKey = "ikanbot",
        originWorkId = workId,
        title = title,
        posterUrl = posterUrl,
        backdropUrl = backdropUrl,
        titleLogoUrl = titleLogoUrl,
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
        durationMs = durationMs,
        completed = completed,
    )

    @Test
    fun `submitting same work twice keeps one aggregated entry with latest episode`() {
        var now = 10_000L
        val repository = repository(clock = { now })

        val token = repository.newPlaybackToken("site:ikanbot:w1")
        assertEquals(
            VodHistoryWriteResult.ACCEPTED,
            repository.submitProgress(draft("site:ikanbot:w1", episodeNumber = 1), token, 20_000L),
        )
        now = 20_000L
        assertEquals(
            VodHistoryWriteResult.ACCEPTED,
            repository.submitProgress(
                draft("site:ikanbot:w1", episodeNumber = 2, positionMs = 700_000L),
                token,
                20_000L,
            ),
        )

        val entries = repository.state.value.entries
        assertEquals(1, entries.size)
        assertEquals(2, entries.first().episodeNumber)
        assertEquals(700_000L, entries.first().positionMs)
        assertEquals(2, entries.first().episodes.size)
        assertEquals(20_000L, entries.first().lastPlayedAt)
        assertTrue(repository.state.value.hydrated)
    }

    @Test
    fun `state exposes works newest first and continue list caps at eight`() {
        var now = 100_000L
        val repository = repository(clock = { now })
        repeat(10) { index ->
            val key = "site:ikanbot:w$index"
            repository.submitProgress(
                draft(key, positionMs = 600_000L + index),
                repository.newPlaybackToken(key),
                20_000L,
            )
            now += 1_000L
        }
        val entries = repository.state.value.entries
        assertEquals(10, entries.size)
        assertEquals("site:ikanbot:w9", entries.first().workKey)
        val continueItems = VodWatchHistoryPolicy.continueWatchingItems(entries)
        assertEquals(8, continueItems.size)
        assertEquals("site:ikanbot:w9", continueItems.first().entry.workKey)
        assertFalse(continueItems.any { it.entry.workKey == "site:ikanbot:w0" })
    }

    @Test
    fun `short playback does not overwrite an existing breakpoint`() {
        var now = 10_000L
        val repository = repository(clock = { now })
        val key = "site:ikanbot:w1"
        val token = repository.newPlaybackToken(key)
        repository.submitProgress(draft(key, positionMs = 600_000L), token, 20_000L)

        now = 20_000L
        val result = repository.submitProgress(
            draft(key, positionMs = 2_000L),
            token,
            actualPlayedMs = 3_000L,
        )
        assertEquals(VodHistoryWriteResult.SHORT_PLAY_SKIPPED, result)
        val entry = repository.state.value.entries.single()
        assertEquals(600_000L, entry.positionMs)
        assertEquals(10_000L, entry.lastPlayedAt)

        val accepted = repository.submitProgress(
            draft(key, positionMs = 9_000L),
            token,
            actualPlayedMs = 6_000L,
        )
        assertEquals(VodHistoryWriteResult.ACCEPTED, accepted)
        assertEquals(9_000L, repository.state.value.entries.single().positionMs)
    }

    @Test
    fun `short new playback does not create a history record`() {
        val repository = repository()
        val key = "site:ikanbot:short"
        val token = repository.newPlaybackToken(key)
        val result = repository.submitProgress(draft(key), token, actualPlayedMs = 4_900L)
        assertEquals(VodHistoryWriteResult.SHORT_PLAY_SKIPPED, result)
        assertTrue(repository.state.value.entries.isEmpty())
    }

    @Test
    fun `non tmdb entry with poster does not chase hero metadata`() {
        var backfillCalls = 0
        val repository = VodWatchHistoryRepository(
            backend = FakeBackend(),
            legacyStore = null,
            clockMs = { 10_000L },
            metadataLookup = { null },
            metadataBackfill = { backfillCalls++; null },
            ioExecutor = Executor { it.run() },
            metadataExecutor = Executor { it.run() },
            onWarning = {},
        )
        val key = "site:ikanbot:w1"
        repository.submitProgress(
            draft(
                workKey = key,
                posterUrl = "https://img.test/w1.jpg",
            ),
            repository.newPlaybackToken(key),
            20_000L,
        )
        repository.requestMetadataBackfill()

        assertEquals(0, backfillCalls)
    }

    @Test
    fun `delete and clearAll update state immediately and reject late async writes`() {
        var now = 10_000L
        val repository = repository(clock = { now })
        val keyA = "site:ikanbot:a"
        val keyB = "site:ikanbot:b"
        val tokenA = repository.newPlaybackToken(keyA)
        val tokenB = repository.newPlaybackToken(keyB)
        repository.submitProgress(draft(keyA), tokenA, 20_000L)
        repository.submitProgress(draft(keyB), tokenB, 20_000L)

        assertTrue(repository.delete(keyA))
        assertFalse(repository.state.value.entries.any { it.workKey == keyA })
        now = 20_000L
        assertEquals(
            VodHistoryWriteResult.STALE_TOKEN,
            repository.submitProgress(draft(keyA, positionMs = 900_000L), tokenA, 20_000L),
        )
        assertFalse(repository.state.value.entries.any { it.workKey == keyA })

        assertTrue(repository.clearAll())
        assertTrue(repository.state.value.entries.isEmpty())
        now = 30_000L
        assertEquals(
            VodHistoryWriteResult.STALE_TOKEN,
            repository.submitProgress(draft(keyB, positionMs = 900_000L), tokenB, 20_000L),
        )
        assertTrue(repository.state.value.entries.isEmpty())

        val freshToken = repository.newPlaybackToken(keyB)
        assertEquals(
            VodHistoryWriteResult.ACCEPTED,
            repository.submitProgress(draft(keyB, positionMs = 900_000L), freshToken, 20_000L),
        )
        assertEquals(1, repository.state.value.entries.size)
    }

    @Test
    fun `persisted json round trips entries after repository restart`() {
        val backend = FakeBackend()
        val clock = { 50_000L }
        val first = repository(backend = backend, clock = clock)
        val key = "tmdb:tv:1396"
        first.submitProgress(
            draft(
                workKey = key,
                workId = "1396",
                title = "绝命毒师",
                episodeNumber = 4,
                positionMs = 1_100_000L,
                durationMs = 2_700_000L,
            ),
            first.newPlaybackToken(key),
            30_000L,
        )

        val restored = repository(backend = backend, clock = clock)
        val entry = restored.state.value.entries.single()
        assertEquals("绝命毒师", entry.title)
        assertEquals(4, entry.episodeNumber)
        assertEquals(1_100_000L, entry.positionMs)
        assertTrue(backend.values.getValue(VodWatchHistoryPolicy.KEY_V2).isNotBlank())
        assertEquals("1", backend.values[VodWatchHistoryPolicy.KEY_V1_MIGRATED])
    }

    @Test
    fun `v2 schema round trips hero metadata without bumping version`() {
        val backend = FakeBackend()
        val clock = { 50_000L }
        val repository = repository(backend = backend, clock = clock)
        val key = "tmdb:tv:1396"
        repository.submitProgress(
            draft(
                workKey = key,
                workId = "1396",
                title = "绝命毒师",
                backdropUrl = "https://image.tmdb.org/t/p/w1280/backdrop.jpg",
                titleLogoUrl = "https://image.tmdb.org/t/p/w500/logo.png",
            ),
            repository.newPlaybackToken(key),
            30_000L,
        )

        val restored = repository(backend = backend, clock = clock)
        val entry = restored.state.value.entries.single()
        assertEquals("https://image.tmdb.org/t/p/w1280/backdrop.jpg", entry.backdropUrl)
        assertEquals("https://image.tmdb.org/t/p/w500/logo.png", entry.titleLogoUrl)
        assertEquals(2, VodWatchHistoryPolicy.SCHEMA_VERSION)
        assertEquals("vod_watch_history_v2", VodWatchHistoryPolicy.KEY_V2)
    }

    @Test
    fun `v1 migration backfills metadata and canonical work key while keeping updated time`() {
        val backend = FakeBackend()
        val clock = { 123_456L }
        val legacy = VodLocalLibraryStore(backend, clock)
        legacy.recordWatchProgress("41891", 1, 6, 284_086L)

        val repository = VodWatchHistoryRepository(
            backend = backend,
            legacyStore = legacy,
            clockMs = clock,
            metadataLookup = { workId ->
                if (workId == "41891") {
                    VodLegacyHistoryMetadata(
                        title = "死神",
                        posterUrl = "https://img.test/41891.jpg",
                        mediaType = VodCrossSiteMediaType.SERIES,
                        year = 2020,
                        categoryId = "anime",
                        siteKey = "tmdb",
                    )
                } else {
                    null
                }
            },
            metadataBackfill = { null },
            ioExecutor = Executor { it.run() },
            metadataExecutor = Executor { it.run() },
            onWarning = {},
        )

        val entry = repository.state.value.entries.single()
        assertEquals("tmdb:tv:41891", entry.workKey)
        assertEquals("tmdb", entry.originSiteKey)
        assertEquals("41891", entry.originWorkId)
        assertEquals("死神", entry.title)
        assertEquals("https://img.test/41891.jpg", entry.posterUrl)
        assertEquals(VodCrossSiteMediaType.SERIES, entry.mediaType)
        assertEquals(2020, entry.year)
        assertEquals("anime", entry.categoryId)
        assertEquals(1, entry.seasonNumber)
        assertEquals(6, entry.episodeNumber)
        assertEquals(284_086L, entry.positionMs)
        assertEquals(123_456L, entry.lastPlayedAt)
        assertTrue(repository.state.value.hydrated)
    }

    @Test
    fun `legacy entry backfill fills metadata once and persists canonical entry`() {
        val backend = FakeBackend()
        val legacyEntry = VodWatchHistoryEntry(
            workKey = "legacy:41891",
            originSiteKey = null,
            originWorkId = "41891",
            title = "41891",
            posterUrl = null,
            categoryId = null,
            mediaType = null,
            year = null,
            area = null,
            genres = emptyList(),
            verifiedAliases = emptyList(),
            seasonNumber = 1,
            episodeNumber = 6,
            episodeName = null,
            positionMs = 284_086L,
            durationMs = null,
            completed = false,
            lastPlayedAt = 5_000L,
            episodes = listOf(
                VodEpisodeProgress(
                    seasonNumber = 1,
                    episodeNumber = 6,
                    episodeName = null,
                    positionMs = 284_086L,
                    durationMs = null,
                    completed = false,
                    lastWatchedAt = 5_000L,
                ),
            ),
        )
        backend.values[VodWatchHistoryPolicy.KEY_V2] =
            VodWatchHistoryJson.encode(listOf(legacyEntry))
        backend.values[VodWatchHistoryPolicy.KEY_V1_MIGRATED] = "1"
        var backfillCalls = 0

        val repository = VodWatchHistoryRepository(
            backend = backend,
            legacyStore = null,
            clockMs = { 9_000L },
            metadataLookup = { null },
            metadataBackfill = { entry ->
                backfillCalls++
                assertEquals("legacy:41891", entry.workKey)
                VodLegacyHistoryMetadata(
                    title = "死神",
                    posterUrl = "https://img.test/41891.jpg",
                    backdropUrl = "https://img.test/41891-backdrop.jpg",
                    titleLogoUrl = "https://img.test/41891-logo.png",
                    mediaType = VodCrossSiteMediaType.SERIES,
                    year = 2020,
                    categoryId = "anime",
                    siteKey = "tmdb",
                )
            },
            ioExecutor = Executor { it.run() },
            metadataExecutor = Executor { it.run() },
            onWarning = {},
        )
        repository.requestMetadataBackfill()

        val entry = repository.state.value.entries.single()
        assertEquals(1, backfillCalls)
        assertEquals("tmdb:tv:41891", entry.workKey)
        assertEquals("死神", entry.title)
        assertEquals("https://img.test/41891.jpg", entry.posterUrl)
        assertEquals("https://img.test/41891-backdrop.jpg", entry.backdropUrl)
        assertEquals("https://img.test/41891-logo.png", entry.titleLogoUrl)
        assertEquals(VodCrossSiteMediaType.SERIES, entry.mediaType)
        assertEquals(2020, entry.year)
        assertEquals("anime", entry.categoryId)
        assertEquals("tmdb", entry.originSiteKey)
        assertEquals(5_000L, entry.lastPlayedAt)
        assertEquals(284_086L, entry.positionMs)
        assertTrue(backend.values.getValue(VodWatchHistoryPolicy.KEY_V2).contains("死神"))

        val restored = VodWatchHistoryRepository(
            backend = backend,
            legacyStore = null,
            clockMs = { 9_000L },
            metadataLookup = { null },
            metadataBackfill = { error("should not re-fetch completed metadata") },
            ioExecutor = Executor { it.run() },
            metadataExecutor = Executor { it.run() },
            onWarning = {},
        )
        assertEquals("tmdb:tv:41891", restored.state.value.entries.single().workKey)
        assertEquals("死神", restored.state.value.entries.single().title)
    }

    @Test
    fun `metadata backfill failure leaves loading placeholder and does not loop`() {
        val backend = FakeBackend()
        backend.values[VodWatchHistoryPolicy.KEY_V2] = VodWatchHistoryJson.encode(
            listOf(
                VodWatchHistoryEntry(
                    workKey = "legacy:63011",
                    originSiteKey = null,
                    originWorkId = "63011",
                    title = "63011",
                    posterUrl = null,
                    categoryId = null,
                    mediaType = null,
                    year = null,
                    area = null,
                    genres = emptyList(),
                    verifiedAliases = emptyList(),
                    seasonNumber = 1,
                    episodeNumber = 4,
                    episodeName = null,
                    positionMs = 120_000L,
                    durationMs = 1_500_000L,
                    completed = false,
                    lastPlayedAt = 3_000L,
                    episodes = emptyList(),
                ),
            ),
        )
        backend.values[VodWatchHistoryPolicy.KEY_V1_MIGRATED] = "1"
        var calls = 0

        val repository = VodWatchHistoryRepository(
            backend = backend,
            legacyStore = null,
            clockMs = { 9_000L },
            metadataLookup = { null },
            metadataBackfill = {
                calls++
                null
            },
            ioExecutor = Executor { it.run() },
            metadataExecutor = Executor { it.run() },
            onWarning = {},
        )
        repository.requestMetadataBackfill()
        repository.requestMetadataBackfill()

        assertEquals(1, calls)
        val entry = repository.state.value.entries.single()
        assertEquals("legacy:63011", entry.workKey)
        assertEquals("加载中…", VodWatchHistoryPolicy.displayTitle(entry))
        assertEquals("第 1 季 第 4 集 · 剩 23 分钟", VodWatchHistoryPolicy.breakpointSummary(entry))
    }

    @Test
    fun `v1 migration skips legacy short records and preserves updated time`() {
        val backend = FakeBackend()
        var now = 50_000L
        val legacy = VodLocalLibraryStore(backend, { now })
        legacy.recordWatchProgress("41891", 1, 6, 4_978L)
        now = 60_000L
        legacy.recordWatchProgress("63011", 1, 4, 120_000L)

        val repository = VodWatchHistoryRepository(
            backend = backend,
            legacyStore = legacy,
            clockMs = { 70_000L },
            metadataLookup = { null },
            metadataBackfill = { null },
            ioExecutor = Executor { it.run() },
            metadataExecutor = Executor { it.run() },
            onWarning = {},
        )

        val entry = repository.state.value.entries.single()
        assertEquals("63011", entry.originWorkId)
        assertEquals(120_000L, entry.positionMs)
        assertEquals(60_000L, entry.lastPlayedAt)
        assertEquals("1", backend.values[VodWatchHistoryPolicy.KEY_V1_MIGRATED])
    }

    @Test
    fun `decoded numeric title stays hidden and never surfaces raw work id`() {
        val backend = FakeBackend()
        val raw = VodWatchHistoryEntry(
            workKey = "legacy:41891",
            originSiteKey = "tmdb",
            originWorkId = "41891",
            title = "41891",
            posterUrl = "https://img.test/41891.jpg",
            categoryId = "tv",
            mediaType = VodCrossSiteMediaType.SERIES,
            year = 2020,
            area = null,
            genres = emptyList(),
            verifiedAliases = emptyList(),
            seasonNumber = 1,
            episodeNumber = 6,
            episodeName = null,
            positionMs = 120_000L,
            durationMs = null,
            completed = false,
            lastPlayedAt = 5_000L,
            episodes = emptyList(),
        )
        backend.values[VodWatchHistoryPolicy.KEY_V2] = VodWatchHistoryJson.encode(listOf(raw))
        backend.values[VodWatchHistoryPolicy.KEY_V1_MIGRATED] = "1"

        val repository = VodWatchHistoryRepository(
            backend = backend,
            legacyStore = null,
            clockMs = { 9_000L },
            metadataLookup = { null },
            metadataBackfill = { null },
            ioExecutor = Executor { it.run() },
            metadataExecutor = Executor { it.run() },
            onWarning = {},
        )

        val entry = repository.state.value.entries.single()
        assertEquals("", entry.title)
        assertEquals("加载中…", VodWatchHistoryPolicy.displayTitle(entry))
    }

    @Test
    fun `explicit restart from zero clears completed episode even below short play threshold`() {
        val repository = repository()
        val workKey = "site:ikanbot:w1"
        val token = repository.newPlaybackToken(workKey)
        assertEquals(
            VodHistoryWriteResult.ACCEPTED,
            repository.submitProgress(draft(workKey, completed = true, positionMs = 0L), token, 60_000L),
        )
        assertTrue(repository.state.value.entries.single().completed)

        val restarted = draft(workKey, completed = false, positionMs = 0L)
            .copy(restartFromBeginning = true)
        assertEquals(
            VodHistoryWriteResult.ACCEPTED,
            repository.submitProgress(restarted, token, actualPlayedMs = 1_000L),
        )

        val entry = repository.state.value.entries.single()
        assertFalse(entry.completed)
        assertTrue(entry.positionMs == null || entry.positionMs == 0L)
    }

    @Test
    fun `failed metadata backfill retries after cooldown`() {
        val backend = FakeBackend()
        backend.values[VodWatchHistoryPolicy.KEY_V2] = VodWatchHistoryJson.encode(
            listOf(
                VodWatchHistoryEntry(
                    workKey = "legacy:63011",
                    originSiteKey = null,
                    originWorkId = "63011",
                    title = "",
                    posterUrl = null,
                    categoryId = null,
                    mediaType = null,
                    year = null,
                    area = null,
                    genres = emptyList(),
                    verifiedAliases = emptyList(),
                    seasonNumber = 1,
                    episodeNumber = 4,
                    episodeName = null,
                    positionMs = 120_000L,
                    durationMs = null,
                    completed = false,
                    lastPlayedAt = 3_000L,
                    episodes = emptyList(),
                ),
            ),
        )
        backend.values[VodWatchHistoryPolicy.KEY_V1_MIGRATED] = "1"
        var now = 9_000L
        var calls = 0
        val repository = VodWatchHistoryRepository(
            backend = backend,
            legacyStore = null,
            clockMs = { now },
            metadataLookup = { null },
            metadataBackfill = {
                calls++
                null
            },
            ioExecutor = Executor { it.run() },
            metadataExecutor = Executor { it.run() },
            onWarning = {},
        )

        repository.requestMetadataBackfill()
        repository.requestMetadataBackfill()
        assertEquals(1, calls)

        now += 30_000L
        repository.requestMetadataBackfill()
        assertEquals(2, calls)
    }

    @Test
    fun `already migrated legacy short record is hidden on load`() {
        val backend = FakeBackend()
        backend.values[VodWatchHistoryPolicy.KEY_V2] = VodWatchHistoryJson.encode(
            listOf(
                VodWatchHistoryEntry(
                    workKey = "legacy:41891",
                    originSiteKey = "tmdb",
                    originWorkId = "41891",
                    title = "",
                    posterUrl = null,
                    categoryId = "tv",
                    mediaType = VodCrossSiteMediaType.SERIES,
                    year = null,
                    area = null,
                    genres = emptyList(),
                    verifiedAliases = emptyList(),
                    seasonNumber = 1,
                    episodeNumber = 6,
                    episodeName = null,
                    positionMs = 4_978L,
                    durationMs = null,
                    completed = false,
                    lastPlayedAt = 1_000L,
                    episodes = emptyList(),
                ),
            ),
        )
        backend.values[VodWatchHistoryPolicy.KEY_V1_MIGRATED] = "1"
        val repository = VodWatchHistoryRepository(
            backend = backend,
            legacyStore = null,
            clockMs = { 9_000L },
            metadataLookup = { null },
            metadataBackfill = { null },
            ioExecutor = Executor { it.run() },
            metadataExecutor = Executor { it.run() },
            onWarning = {},
        )
        assertTrue(repository.state.value.entries.isEmpty())
    }
}
