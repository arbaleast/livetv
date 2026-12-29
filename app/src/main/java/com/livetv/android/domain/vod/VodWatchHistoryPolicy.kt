package com.livetv.android.domain.vod

import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.ceil

/**
 * 移动端 VOD 观看历史的纯 Kotlin 规则：标识、聚合、完播、分组与展示文案。
 *
 * 不依赖 Android 与播放器；阈值与 `reference/parameters.md` 保持一致。
 */
object VodWatchHistoryPolicy {

    const val SCHEMA_VERSION: Int = 2
    const val KEY_V2: String = "vod_watch_history_v2"
    const val KEY_V1: String = "vod_watch_history_v1"
    const val KEY_V1_MIGRATED: String = "vod_watch_history_v1_migrated"

    const val MAX_WORKS: Int = 100
    const val MAX_EPISODES_PER_WORK: Int = 200
    const val CONTINUE_LIMIT: Int = 8

    const val PROGRESS_DEBOUNCE_MS: Long = 1_000L
    const val MIN_VALID_PLAYBACK_MS: Long = 5_000L
    const val COMPLETION_RATIO: Double = 0.95
    const val COMPLETION_REMAINING_MS: Long = 30_000L
    const val TITLE_LOADING: String = "加载中…"

    private val TMDB_MOVIE_PREFIX = "tmdb:movie:"
    private val TMDB_TV_PREFIX = "tmdb:tv:"
    private val MOVIE_CATEGORIES = setOf(
        "movie",
        "dianying",
        "donghuadadiany",
        "lengmenjiapian",
    )
    private val SERIES_CATEGORIES = setOf(
        "tv",
        "dianshiju",
        "jiating",
        "dongman",
        "anime",
    )

    private fun isMovieCategory(categoryId: String?): Boolean =
        categoryId?.trim()?.lowercase() in MOVIE_CATEGORIES

    private fun isSeriesCategory(categoryId: String?): Boolean =
        categoryId?.trim()?.lowercase() in SERIES_CATEGORIES

    fun workKeyFor(
        siteKey: String,
        workId: String,
        categoryId: String?,
    ): String {
        val site = siteKey.trim()
        val id = workId.trim()
        if (site.equals("tmdb", ignoreCase = true)) {
            val kind = if (isMovieCategory(categoryId)) "movie" else "tv"
            return "tmdb:$kind:$id"
        }
        return "site:$site:$id"
    }

    fun mediaTypeFor(
        siteKey: String,
        categoryId: String?,
    ): VodCrossSiteMediaType? {
        if (isMovieCategory(categoryId)) return VodCrossSiteMediaType.MOVIE
        if (isSeriesCategory(categoryId) || siteKey.equals("tmdb", ignoreCase = true)) {
            return VodCrossSiteMediaType.SERIES
        }
        return null
    }

    fun isMovie(entry: VodWatchHistoryEntry): Boolean =
        entry.mediaType == VodCrossSiteMediaType.MOVIE || entry.workKey.startsWith(TMDB_MOVIE_PREFIX)

    private fun numericWorkIdHint(workId: String?): String? {
        val raw = workId?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val suffix = raw.substringAfterLast(':').substringAfterLast('|').trim()
        return suffix.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    private fun entryWorkIdHint(entry: VodWatchHistoryEntry): String? =
        numericWorkIdHint(entry.originWorkId) ?: numericWorkIdHint(entry.workKey)

    /** 标题为空，或标题只是纯数字 workId 时视为占位标题，不能直接展示或当作真实片名落盘。 */
    fun isPlaceholderTitle(title: String?, workId: String?): Boolean {
        val trimmed = title?.trim().orEmpty()
        if (trimmed.isEmpty()) return true
        val rawWorkId = workId?.trim().orEmpty()
        if (rawWorkId.isNotEmpty() && trimmed == rawWorkId) return true
        val hint = numericWorkIdHint(workId)
        if (hint != null && trimmed == hint) return true
        return trimmed.startsWith("tmdb:") || trimmed.startsWith("site:") || trimmed.startsWith("legacy:")
    }

    fun titleForStorage(title: String?, workId: String?): String =
        if (isPlaceholderTitle(title, workId)) "" else title?.trim().orEmpty()

    fun isPlaceholderEntryTitle(entry: VodWatchHistoryEntry): Boolean =
        isPlaceholderTitle(entry.title, entryWorkIdHint(entry))

    fun hasDisplayableTitle(entry: VodWatchHistoryEntry): Boolean = !isPlaceholderEntryTitle(entry)

    fun displayTitle(entry: VodWatchHistoryEntry): String =
        if (hasDisplayableTitle(entry)) entry.title.trim() else TITLE_LOADING

    fun normalizeSeasonEpisodes(
        mediaType: VodCrossSiteMediaType?,
        workKey: String,
        seasonNumber: Int,
        episodeNumber: Int,
    ): Pair<Int, Int> {
        if (mediaType == VodCrossSiteMediaType.MOVIE || workKey.startsWith(TMDB_MOVIE_PREFIX)) {
            return 1 to 1
        }
        if (seasonNumber <= 0 && episodeNumber <= 0) return 1 to 1
        return seasonNumber.coerceAtLeast(0) to episodeNumber.coerceAtLeast(1)
    }

    fun episodeKey(seasonNumber: Int, episodeNumber: Int): String = "$seasonNumber:$episodeNumber"

    fun isEpisodeCompleted(positionMs: Long?, durationMs: Long?): Boolean {
        if (positionMs == null || positionMs < 0L || durationMs == null || durationMs <= 0L) return false
        if (positionMs.toDouble() >= durationMs.toDouble() * COMPLETION_RATIO) return true
        return durationMs - positionMs <= COMPLETION_REMAINING_MS
    }

    fun normalizePosition(
        positionMs: Long?,
        durationMs: Long?,
        completed: Boolean,
    ): Long? {
        if (completed) return null
        val position = positionMs?.takeIf { it > 0L } ?: return null
        return if (durationMs != null && durationMs > 0L) {
            minOf(position, durationMs)
        } else {
            position
        }
    }

    fun hasValidBreakpoint(episode: VodEpisodeProgress?): Boolean {
        if (episode == null) return false
        return episode.completed || (episode.positionMs != null && episode.positionMs > 0L)
    }

    fun shouldProtectShortPlay(
        existingEpisode: VodEpisodeProgress?,
        actualPlayedMs: Long,
    ): Boolean = actualPlayedMs < MIN_VALID_PLAYBACK_MS && hasValidBreakpoint(existingEpisode)

    fun findEpisode(
        entry: VodWatchHistoryEntry,
        seasonNumber: Int,
        episodeNumber: Int,
    ): VodEpisodeProgress? = entry.episodes.firstOrNull {
        it.seasonNumber == seasonNumber && it.episodeNumber == episodeNumber
    }

    fun mergeEpisode(
        existing: VodWatchHistoryEntry?,
        draft: VodWatchHistoryDraft,
        nowMs: Long,
        actualPlayedMs: Long,
        completedOverride: Boolean? = null,
    ): VodWatchHistoryEntry? {
        failIfInvalidDraft(draft)?.let { return null }
        val mediaType = draft.mediaType ?: existing?.mediaType
        val (season, episodeNumber) = normalizeSeasonEpisodes(
            mediaType = mediaType,
            workKey = draft.workKey,
            seasonNumber = draft.seasonNumber,
            episodeNumber = draft.episodeNumber,
        )
        val existingEpisode = existing?.let { findEpisode(it, season, episodeNumber) }
        if (completedOverride != true && !draft.restartFromBeginning &&
            shouldProtectShortPlay(existingEpisode, actualPlayedMs)
        ) {
            return null
        }
        val duration = draft.durationMs?.takeIf { it > 0L }
        val requestedCompleted = completedOverride == true || draft.completed ||
            isEpisodeCompleted(draft.positionMs, duration)
        val position = normalizePosition(
            positionMs = draft.positionMs,
            durationMs = duration,
            completed = requestedCompleted,
        )
        val episode = VodEpisodeProgress(
            seasonNumber = season,
            episodeNumber = episodeNumber,
            episodeName = draft.episodeName?.trim()?.takeIf { it.isNotEmpty() }
                ?: existingEpisode?.episodeName,
            positionMs = position,
            durationMs = duration ?: existingEpisode?.durationMs,
            completed = requestedCompleted,
            lastWatchedAt = nowMs,
        )
        val mergedEpisodes = (existing?.episodes.orEmpty().filterNot {
            it.seasonNumber == season && it.episodeNumber == episodeNumber
        } + episode)
            .sortedWith(compareByDescending<VodEpisodeProgress> { it.lastWatchedAt }
                .thenByDescending { it.seasonNumber }
                .thenByDescending { it.episodeNumber })
            .let { limitedEpisodes(it, season, episodeNumber) }
        return VodWatchHistoryEntry(
            workKey = draft.workKey,
            originSiteKey = draft.originSiteKey ?: existing?.originSiteKey,
            originWorkId = draft.originWorkId ?: existing?.originWorkId,
            title = titleForStorage(draft.title, draft.originWorkId ?: draft.workKey)
                .ifEmpty {
                    existing?.let { titleForStorage(it.title, it.originWorkId ?: it.workKey) }.orEmpty()
                },
            posterUrl = draft.posterUrl?.takeIf { it.isNotBlank() } ?: existing?.posterUrl,
            backdropUrl = draft.backdropUrl?.takeIf { it.isNotBlank() } ?: existing?.backdropUrl,
            titleLogoUrl = draft.titleLogoUrl?.takeIf { it.isNotBlank() } ?: existing?.titleLogoUrl,
            categoryId = draft.categoryId ?: existing?.categoryId,
            mediaType = mediaType,
            year = draft.year ?: existing?.year,
            area = draft.area ?: existing?.area,
            genres = draft.genres.ifEmpty { existing?.genres.orEmpty() },
            verifiedAliases = draft.verifiedAliases.ifEmpty { existing?.verifiedAliases.orEmpty() },
            seasonNumber = season,
            episodeNumber = episodeNumber,
            episodeName = episode.episodeName,
            positionMs = episode.positionMs,
            durationMs = episode.durationMs,
            completed = episode.completed,
            lastPlayedAt = nowMs,
            episodes = mergedEpisodes,
        )
    }

    private fun failIfInvalidDraft(draft: VodWatchHistoryDraft): Unit? = when {
        draft.workKey.isBlank() -> Unit
        draft.seasonNumber < 0 || draft.episodeNumber < 1 -> Unit
        draft.positionMs != null && draft.positionMs < 0L -> Unit
        draft.durationMs != null && draft.durationMs < 0L -> Unit
        else -> null
    }

    private fun limitedEpisodes(
        episodes: List<VodEpisodeProgress>,
        keepSeason: Int,
        keepEpisode: Int,
    ): List<VodEpisodeProgress> {
        if (episodes.size <= MAX_EPISODES_PER_WORK) return episodes
        val keep = episodes.filter { it.seasonNumber == keepSeason && it.episodeNumber == keepEpisode }
        val rest = episodes.filterNot { it.seasonNumber == keepSeason && it.episodeNumber == keepEpisode }
            .sortedWith(compareBy<VodEpisodeProgress> { it.lastWatchedAt }
                .thenBy { it.seasonNumber }
                .thenBy { it.episodeNumber })
            .take((MAX_EPISODES_PER_WORK - keep.size).coerceAtLeast(0))
        return (keep + rest).sortedWith(
            compareByDescending<VodEpisodeProgress> { it.lastWatchedAt }
                .thenByDescending { it.seasonNumber }
                .thenByDescending { it.episodeNumber },
        )
    }

    fun limitWorks(
        entries: List<VodWatchHistoryEntry>,
        keepWorkKey: String? = null,
    ): List<VodWatchHistoryEntry> {
        val sorted = entries.sortedWith(
            compareByDescending<VodWatchHistoryEntry> { it.lastPlayedAt }
                .thenBy { it.workKey },
        )
        if (sorted.size <= MAX_WORKS) return sorted
        val keep = sorted.filter { it.workKey == keepWorkKey }
        val rest = sorted.filterNot { it.workKey == keepWorkKey }
            .take((MAX_WORKS - keep.size).coerceAtLeast(0))
        return (keep + rest).sortedWith(
            compareByDescending<VodWatchHistoryEntry> { it.lastPlayedAt }
                .thenBy { it.workKey },
        )
    }

    fun continueWatchingItems(
        entries: List<VodWatchHistoryEntry>,
        limit: Int = CONTINUE_LIMIT,
    ): List<VodContinueWatchingItem> = entries
        .sortedWith(compareByDescending<VodWatchHistoryEntry> { it.lastPlayedAt }.thenBy { it.workKey })
        .take(limit)
        .map { entry ->
            val latest = findEpisode(entry, entry.seasonNumber, entry.episodeNumber)
                ?: VodEpisodeProgress(
                    seasonNumber = entry.seasonNumber,
                    episodeNumber = entry.episodeNumber,
                    episodeName = entry.episodeName,
                    positionMs = entry.positionMs,
                    durationMs = entry.durationMs,
                    completed = entry.completed,
                    lastWatchedAt = entry.lastPlayedAt,
                )
            VodContinueWatchingItem(entry, latest)
        }

    /** 继续观看卡片以最新一集的进度覆盖顶层字段，避免两者不一致时展示旧进度/旧时长。 */
    fun displayEntry(item: VodContinueWatchingItem): VodWatchHistoryEntry =
        item.entry.copy(
            seasonNumber = item.episode.seasonNumber,
            episodeNumber = item.episode.episodeNumber,
            episodeName = item.episode.episodeName,
            positionMs = item.episode.positionMs,
            durationMs = item.episode.durationMs,
            completed = item.episode.completed,
        )

    fun groupByDay(
        entries: List<VodWatchHistoryEntry>,
        nowMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): List<VodHistoryDayGroup> {
        val today = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
        val yesterday = today.minus(1, ChronoUnit.DAYS)
        val buckets = linkedMapOf(
            VodHistoryDayBucket.TODAY to mutableListOf<VodWatchHistoryEntry>(),
            VodHistoryDayBucket.YESTERDAY to mutableListOf<VodWatchHistoryEntry>(),
            VodHistoryDayBucket.EARLIER to mutableListOf<VodWatchHistoryEntry>(),
        )
        entries.sortedWith(compareByDescending<VodWatchHistoryEntry> { it.lastPlayedAt }.thenBy { it.workKey })
            .forEach { entry ->
                val date = Instant.ofEpochMilli(entry.lastPlayedAt).atZone(zoneId).toLocalDate()
                val bucket = when {
                    date == today -> VodHistoryDayBucket.TODAY
                    date == yesterday -> VodHistoryDayBucket.YESTERDAY
                    else -> VodHistoryDayBucket.EARLIER
                }
                buckets.getValue(bucket).add(entry)
            }
        return buckets.mapNotNull { (bucket, list) ->
            if (list.isEmpty()) null else VodHistoryDayGroup(bucket, list)
        }
    }

    fun progressPercent(entry: VodWatchHistoryEntry): Int {
        if (entry.completed) return 100
        val duration = entry.durationMs?.takeIf { it > 0L } ?: return 0
        val position = entry.positionMs?.coerceIn(0L, duration) ?: 0L
        return ((position.toDouble() * 100.0) / duration.toDouble()).toInt().coerceIn(0, 100)
    }

    fun progressPercent(episode: VodEpisodeProgress): Int {
        if (episode.completed) return 100
        val duration = episode.durationMs?.takeIf { it > 0L } ?: return 0
        val position = episode.positionMs?.coerceIn(0L, duration) ?: 0L
        return ((position.toDouble() * 100.0) / duration.toDouble()).toInt().coerceIn(0, 100)
    }

    fun hasValidDuration(entry: VodWatchHistoryEntry): Boolean =
        entry.durationMs != null && entry.durationMs > 0L

    fun episodeLabel(entry: VodWatchHistoryEntry): String {
        if (isMovie(entry)) return ""
        return if (entry.seasonNumber >= 1) {
            "第 ${entry.seasonNumber} 季 第 ${entry.episodeNumber} 集"
        } else {
            "第 ${entry.episodeNumber} 集"
        }
    }

    fun breakpointSummary(
        entry: VodWatchHistoryEntry,
        includeUndatedTime: Boolean = true,
    ): String {
        val completed = entry.completed || isEpisodeCompleted(entry.positionMs, entry.durationMs)
        val duration = entry.durationMs?.takeIf { it > 0L }
        if (isMovie(entry)) {
            if (completed) return "已看完"
            return if (duration != null) {
                "剩 ${remainingMinutes(entry.positionMs, duration)} 分钟"
            } else if (includeUndatedTime) {
                "已看 ${formatClock(entry.positionMs ?: 0L)}"
            } else {
                ""
            }
        }
        val episodeLabel = episodeLabel(entry)
        if (completed) return "$episodeLabel · 已看完"
        return if (duration != null) {
            "$episodeLabel · 剩 ${remainingMinutes(entry.positionMs, duration)} 分钟"
        } else if (includeUndatedTime) {
            "$episodeLabel · 已看 ${formatClock(entry.positionMs ?: 0L)}"
        } else {
            episodeLabel
        }
    }

    fun remainingMinutes(positionMs: Long?, durationMs: Long): Int {
        val position = (positionMs ?: 0L).coerceIn(0L, durationMs)
        val remaining = (durationMs - position).coerceAtLeast(0L)
        return ceil(remaining.toDouble() / 60_000.0).toInt()
    }

    fun exactTimeText(entry: VodWatchHistoryEntry): String {
        val duration = entry.durationMs?.takeIf { it > 0L }
        val completed = entry.completed || isEpisodeCompleted(entry.positionMs, duration)
        if (duration == null) {
            return if (completed) {
                "已看完"
            } else {
                "已看 ${formatClock(entry.positionMs ?: 0L)}"
            }
        }
        val position = if (completed) {
            duration
        } else {
            (entry.positionMs ?: 0L).coerceAtLeast(0L)
        }
        return "${formatClock(position)} / ${formatClock(duration)}"
    }

    fun formatClock(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%02d:%02d".format(minutes, seconds)
        }
    }

    fun sourceDisplayName(siteKey: String?): String? {
        val key = siteKey?.trim()?.lowercase().orEmpty()
        if (key.isEmpty() || key == "tmdb") return null
        return when (key) {
            "ikanbot" -> "优选线路"
            "ncat22" -> "高速线路"
            "xingfan" -> "星帆线路"
            "xifang" -> "稀饭线路"
            "jisuzhuiju" -> "极速线路"
            "lxyy" -> "洛雪线路"
            else -> siteKey?.trim()
        }
    }

    fun resumeStartPosition(positionMs: Long?, durationMs: Long?): Long {
        val position = positionMs?.takeIf { it > 0L } ?: return 0L
        if (isEpisodeCompleted(position, durationMs)) return 0L
        val duration = durationMs?.takeIf { it > 0L }
        return if (duration != null && position >= duration) 0L else position
    }

    fun resumeDecision(entry: VodWatchHistoryEntry): VodResumeDecision {
        if (isMovie(entry)) {
            return VodResumeDecision(
                playNextEpisode = false,
                startPositionMs = resumeStartPosition(entry.positionMs, entry.durationMs),
            )
        }
        val completed = entry.completed || isEpisodeCompleted(entry.positionMs, entry.durationMs)
        return VodResumeDecision(
            playNextEpisode = completed,
            startPositionMs = if (completed) 0L else resumeStartPosition(entry.positionMs, entry.durationMs),
        )
    }
}
