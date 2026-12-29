package com.livetv.android.ui.vod

import android.content.Context
import com.livetv.android.data.vod.VodDiscoveryDetail
import com.livetv.android.data.vod.VodDiscoveryProvider
import com.livetv.android.data.vod.VodDiscoveryResult
import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodCategory
import com.livetv.android.domain.vod.VodCrossSiteMediaType
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodResumeDecision
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodWatchHistoryEntry
import com.livetv.android.domain.vod.VodWatchHistoryPolicy
import com.livetv.android.domain.vod.VodWorkSummary
import java.text.Normalizer
import java.util.Locale

sealed interface VodHistoryResumeOutcome {
    data class Play(
        val work: VodWorkSummary,
        val ordered: List<VodEpisode>,
        val selectedRef: VodEpisodeRef,
        val seasonNumber: Int,
        val seasonAirYear: Int?,
        val seasonTitle: String? = null,
        val startPositionMs: Long,
        val switchedSource: Boolean,
        val verifiedAliases: List<String>,
    ) : VodHistoryResumeOutcome

    data class OpenDetail(
        val work: VodWorkSummary,
        val notice: String,
    ) : VodHistoryResumeOutcome
}

/** 用于从历史记录直达作品详情页的最小作品模型。 */
fun VodWatchHistoryEntry.toDetailWorkSummary(): VodWorkSummary = VodWorkSummary(
    siteKey = originSiteKey?.takeIf { it.isNotBlank() } ?: "tmdb",
    workId = originWorkId.orEmpty(),
    categoryId = categoryId?.takeIf { it.isNotBlank() } ?: if (VodWatchHistoryPolicy.isMovie(this)) "movie" else "tv",
    title = VodWatchHistoryPolicy.displayTitle(this),
    posterUrl = posterUrl.orEmpty(),
    detailPageUrl = "",
    titleLogoUrl = titleLogoUrl,
    backdropUrl = backdropUrl,
    year = year,
    area = area,
    genres = genres,
)

/**
 * 观看历史点击续播的解析器。
 *
 * 原站点已关闭/移除或详情解析失败时，优先通过 TMDB 严格匹配同名、同年、同类型作品后重建选集；
 * 匹配失败返回详情页降级目标，避免点击后静默卡住。
 */
class VodWatchHistoryTargetResolver(
    private val discoveryProvider: VodDiscoveryProvider,
    private val catalogLoaderFor: (String) -> VodCatalogLoader?,
    private val isSiteEnabled: (String) -> Boolean,
) {

    constructor(context: Context) : this(
        discoveryProvider = VodHostWiring.discoveryProvider(context),
        catalogLoaderFor = { siteKey -> VodHostWiring.catalogLoader(siteKey) },
        isSiteEnabled = { siteKey -> VodHostWiring.siteRegistry.isEnabled(siteKey) },
    )

    fun resolve(entry: VodWatchHistoryEntry): VodHistoryResumeOutcome {
        val decision = VodWatchHistoryPolicy.resumeDecision(entry)
        val isMovie = VodWatchHistoryPolicy.isMovie(entry)
        val originSite = entry.originSiteKey
        val originWorkId = entry.originWorkId
        val fallbackWork = entry.toDetailWorkSummary()

        var sourceUnavailable = originSite.isNullOrBlank() ||
            originSite.equals("tmdb", ignoreCase = true).not() &&
            (!isSiteEnabled(originSite) || catalogLoaderFor(originSite) == null)

        if (!sourceUnavailable && !originSite.isNullOrBlank() && !originSite.equals("tmdb", ignoreCase = true)) {
            val loader = catalogLoaderFor(originSite)
            if (loader != null && !originWorkId.isNullOrBlank()) {
                when (val result = loader.loadDetail(originWorkId, "")) {
                    is VodDetailResult.Success -> {
                        resolveFromDirectSite(entry, result.detail.seasons, decision, isMovie)?.let { return it }
                        sourceUnavailable = true
                    }
                    is VodDetailResult.Failure -> sourceUnavailable = true
                }
            } else {
                sourceUnavailable = true
            }
        }

        // 迁移/旧记录可能缺少 originSiteKey，只带 TMDB 数字 workId；这类记录也直接按 TMDB 数字 id 解析。
        val tmdbId = entry.originWorkId?.trim()?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.takeIf {
            entry.originSiteKey.isNullOrBlank() || entry.originSiteKey.equals("tmdb", ignoreCase = true)
        }
        val detail = if (tmdbId != null) {
            loadTmdbDetail(entry, tmdbId)
        } else {
            null
        } ?: findStrictTmdbMatch(entry)

        if (detail != null) {
            return resolveFromDiscovery(entry, detail, decision, isMovie, sourceUnavailable)
        }
        return VodHistoryResumeOutcome.OpenDetail(fallbackWork, NOTICE_FALLBACK)
    }

    private fun loadTmdbDetail(entry: VodWatchHistoryEntry, tmdbId: String): VodDiscoveryDetail? {
        val mediaType = if (VodWatchHistoryPolicy.isMovie(entry)) "movie" else "tv"
        return when (val result = discoveryProvider.loadDetail(mediaType, tmdbId)) {
            is VodDiscoveryResult.Success -> result.data
            is VodDiscoveryResult.Failure -> null
        }
    }

    private fun findStrictTmdbMatch(entry: VodWatchHistoryEntry): VodDiscoveryDetail? {
        val mediaType = if (VodWatchHistoryPolicy.isMovie(entry)) "movie" else "tv"
        val queries = buildList {
            if (VodWatchHistoryPolicy.hasDisplayableTitle(entry)) {
                add(VodWatchHistoryPolicy.displayTitle(entry))
            }
            entry.verifiedAliases.forEach { alias -> if (alias.isNotBlank()) add(alias) }
        }.distinct().take(3)
        for (query in queries) {
            val items = when (val result = discoveryProvider.search(query, 1)) {
                is VodDiscoveryResult.Success -> result.data
                is VodDiscoveryResult.Failure -> continue
            }
            val matched = items.firstOrNull { item ->
                item.mediaType == mediaType &&
                    item.tmdbId != null &&
                    yearMatches(entry.year, item.metadata.releaseDate) &&
                    titleMatches(entry, item.metadata.titleZh, item.metadata.originalTitle)
            } ?: continue
            val id = matched.tmdbId ?: continue
            loadTmdbDetail(entry, id)?.let { return it }
        }
        return null
    }

    private fun resolveFromDiscovery(
        entry: VodWatchHistoryEntry,
        detail: VodDiscoveryDetail,
        decision: VodResumeDecision,
        isMovie: Boolean,
        switchedSource: Boolean,
    ): VodHistoryResumeOutcome {
        val tmdbId = detail.tmdbId ?: entry.originWorkId ?: detail.canonicalId
        val categoryId = if (isMovie) "movie" else entry.categoryId ?: "tv"
        val metadata = detail.metadata
        val work = VodWorkSummary(
            siteKey = "tmdb",
            workId = tmdbId,
            categoryId = categoryId,
            title = metadata.titleZh.ifBlank { metadata.originalTitle.orEmpty() }
                .ifBlank { VodWatchHistoryPolicy.displayTitle(entry) },
            posterUrl = metadata.posterUrl.orEmpty().ifBlank { entry.posterUrl.orEmpty() },
            detailPageUrl = "",
            year = metadata.releaseDate?.take(4)?.toIntOrNull() ?: entry.year,
            area = metadata.region ?: entry.area,
            genres = entry.genres,
            tmdbRating = metadata.tmdbRating,
            doubanRating = metadata.doubanRating,
            titleLogoUrl = metadata.titleLogoUrl,
            backdropUrl = metadata.backdropUrl,
        )
        val seasons = if (isMovie) {
            normalizedSeasons(detail.seasons, true, work)
        } else {
            loadDiscoverySeasons(entry, detail, work, decision)
                ?: return VodHistoryResumeOutcome.OpenDetail(work, NOTICE_FALLBACK)
        }
        val target = selectTarget(entry, seasons, decision, isMovie)
            ?: return VodHistoryResumeOutcome.OpenDetail(work, NOTICE_FALLBACK)
        return VodHistoryResumeOutcome.Play(
            work = work,
            ordered = target.ordered,
            selectedRef = target.selectedRef,
            seasonNumber = target.seasonNumber,
            seasonAirYear = target.seasonAirYear,
            seasonTitle = target.seasonTitle,
            startPositionMs = target.startPositionMs,
            switchedSource = switchedSource,
            verifiedAliases = detail.verifiedAliases,
        )
    }

    private fun resolveFromDirectSite(
        entry: VodWatchHistoryEntry,
        rawSeasons: List<VodSeason>,
        decision: VodResumeDecision,
        isMovie: Boolean,
    ): VodHistoryResumeOutcome.Play? {
        val siteKey = entry.originSiteKey ?: return null
        val workId = entry.originWorkId ?: return null
        val work = entry.toDetailWorkSummary()
        val seasons = normalizedSeasons(rawSeasons, isMovie, work)
        val target = selectTarget(entry, seasons, decision, isMovie) ?: return null
        if (target.ordered.isEmpty() || target.selectedRef.siteKey.isBlank()) return null
        return VodHistoryResumeOutcome.Play(
            work = work.copy(siteKey = siteKey, workId = workId),
            ordered = target.ordered,
            selectedRef = target.selectedRef,
            seasonNumber = target.seasonNumber,
            seasonAirYear = target.seasonAirYear,
            seasonTitle = target.seasonTitle,
            startPositionMs = target.startPositionMs,
            switchedSource = false,
            verifiedAliases = entry.verifiedAliases,
        )
    }

    /**
     * TMDB 的 loadDetail 只返回季元数据，剧集列表需要按季再调用 loadSeason 获取；
     * 完播续播在目标集为当季最后一集时预取下一季，保证下一集与跨季衔接可用。
     */
    private fun loadDiscoverySeasons(
        entry: VodWatchHistoryEntry,
        detail: VodDiscoveryDetail,
        work: VodWorkSummary,
        decision: VodResumeDecision,
    ): List<VodSeason>? {
        val tmdbId = detail.tmdbId
            ?: entry.originWorkId?.takeIf { entry.originSiteKey.equals("tmdb", ignoreCase = true) }
            ?: return null
        val normalSeasons = detail.seasons
            .filter { it.seasonNumber > 0 }
            .sortedBy { it.seasonNumber }
        val requestedSeason = entry.seasonNumber.takeIf { it > 0 }
            ?: normalSeasons.firstOrNull()?.seasonNumber
            ?: 1
        val current = loadDiscoverySeason(tmdbId, requestedSeason, detail, work) ?: return null
        val result = mutableListOf(current)
        if (decision.playNextEpisode) {
            val currentIndex = indexForEpisode(current.episodes, current.seasonNumber, entry.episodeNumber)
                ?: entry.episodeNumber.minus(1).coerceIn(0, current.episodes.lastIndex)
            if (currentIndex >= current.episodes.lastIndex) {
                val nextSeasonNumber = normalSeasons
                    .firstOrNull { it.seasonNumber > current.seasonNumber }
                    ?.seasonNumber
                if (nextSeasonNumber != null) {
                    loadDiscoverySeason(tmdbId, nextSeasonNumber, detail, work)?.let(result::add)
                }
            }
        }
        return result
    }

    private fun loadDiscoverySeason(
        tmdbId: String,
        seasonNumber: Int,
        detail: VodDiscoveryDetail,
        work: VodWorkSummary,
    ): VodSeason? {
        val loaded = when (val result = discoveryProvider.loadSeason(tmdbId, seasonNumber)) {
            is VodDiscoveryResult.Success -> result.data
            is VodDiscoveryResult.Failure -> return null
        }
        if (loaded.episodes.isEmpty()) return null
        val meta = detail.seasons.firstOrNull { it.seasonNumber == seasonNumber }
        return loaded.copy(
            seasonNumber = seasonNumber,
            title = loaded.title.ifBlank { meta?.title ?: work.title },
            posterUrl = loaded.posterUrl.ifBlank { meta?.posterUrl.orEmpty() },
            airYear = loaded.airYear ?: meta?.airYear,
        )
    }

    private fun normalizedSeasons(
        seasons: List<VodSeason>,
        isMovie: Boolean,
        work: VodWorkSummary,
    ): List<VodSeason> {
        if (isMovie) {
            val first = seasons.firstOrNull { it.episodes.isNotEmpty() }
            return if (first != null) listOf(first) else listOf(movieFallbackSeason(work))
        }
        val normal = seasons.filter { it.seasonNumber > 0 && it.episodes.isNotEmpty() }
            .sortedBy { it.seasonNumber }
        if (normal.isNotEmpty()) return normal
        val special = seasons.filter { it.episodes.isNotEmpty() }.sortedBy { it.seasonNumber }
        return special.ifEmpty { listOf(movieFallbackSeason(work)) }
    }

    private fun movieFallbackSeason(work: VodWorkSummary): VodSeason = VodSeason(
        seasonNumber = 1,
        title = "正片",
        episodes = listOf(
            VodEpisode(
                title = "正片",
                ref = VodEpisodeRef(
                    siteKey = work.siteKey,
                    workId = work.workId,
                    sourceId = "s1",
                    episodeId = "s1e1",
                    playPageUrl = null,
                    providerId = work.siteKey,
                ),
            ),
        ),
    )

    private data class SelectedEpisode(
        val ordered: List<VodEpisode>,
        val selectedRef: VodEpisodeRef,
        val seasonNumber: Int,
        val seasonAirYear: Int?,
        val seasonTitle: String?,
        val startPositionMs: Long,
    )

    private fun selectTarget(
        entry: VodWatchHistoryEntry,
        seasons: List<VodSeason>,
        decision: VodResumeDecision,
        isMovie: Boolean,
    ): SelectedEpisode? {
        if (isMovie) {
            val season = seasons.firstOrNull() ?: return null
            val index = 0.coerceAtMost(season.episodes.lastIndex)
            if (index < 0) return null
            return SelectedEpisode(
                ordered = season.episodes,
                selectedRef = season.episodes[index].ref,
                seasonNumber = season.seasonNumber,
                seasonAirYear = season.airYear,
                seasonTitle = season.title,
                startPositionMs = decision.startPositionMs,
            )
        }
        val currentSeason = seasons.firstOrNull { it.seasonNumber == entry.seasonNumber } ?: seasons.firstOrNull() ?: return null
        val ordered = currentSeason.episodes
        if (ordered.isEmpty()) return null
        val currentIndex = indexForEpisode(ordered, currentSeason.seasonNumber, entry.episodeNumber)
            ?: entry.episodeNumber.minus(1).coerceIn(0, ordered.lastIndex)
        if (decision.playNextEpisode) {
            if (currentIndex < ordered.lastIndex) {
                val next = ordered[currentIndex + 1]
                return SelectedEpisode(ordered, next.ref, currentSeason.seasonNumber, currentSeason.airYear, currentSeason.title, 0L)
            }
            val nextSeason = seasons.firstOrNull { it.seasonNumber > currentSeason.seasonNumber && it.episodes.isNotEmpty() }
            if (nextSeason != null) {
                return SelectedEpisode(
                    ordered = nextSeason.episodes,
                    selectedRef = nextSeason.episodes.first().ref,
                    seasonNumber = nextSeason.seasonNumber,
                    seasonAirYear = nextSeason.airYear,
                    seasonTitle = nextSeason.title,
                    startPositionMs = 0L,
                )
            }
            return SelectedEpisode(
                ordered = ordered,
                selectedRef = ordered[currentIndex].ref,
                seasonNumber = currentSeason.seasonNumber,
                seasonAirYear = currentSeason.airYear,
                seasonTitle = currentSeason.title,
                startPositionMs = 0L,
            )
        }
        return SelectedEpisode(
            ordered = ordered,
            selectedRef = ordered[currentIndex].ref,
            seasonNumber = currentSeason.seasonNumber,
            seasonAirYear = currentSeason.airYear,
            seasonTitle = currentSeason.title,
            startPositionMs = decision.startPositionMs,
        )
    }

    private fun indexForEpisode(
        ordered: List<VodEpisode>,
        seasonNumber: Int,
        episodeNumber: Int,
    ): Int? {
        ordered.indexOfFirst {
            com.livetv.android.domain.vod.VodEpisodeNumberMatcher.resolveEpisodeNumber(it.title, seasonNumber) == episodeNumber
        }.takeIf { it >= 0 }?.let { return it }
        return episodeNumber.minus(1).takeIf { it in ordered.indices }
    }

    private fun yearMatches(expectedYear: Int?, releaseDate: String?): Boolean {
        if (expectedYear == null) return true
        return releaseDate?.take(4)?.toIntOrNull() == expectedYear
    }

    private fun titleMatches(entry: VodWatchHistoryEntry, titleZh: String, originalTitle: String?): Boolean {
        val expected = buildSet {
            if (VodWatchHistoryPolicy.hasDisplayableTitle(entry)) {
                add(normalizeTitle(VodWatchHistoryPolicy.displayTitle(entry)))
            }
            entry.verifiedAliases.forEach { add(normalizeTitle(it)) }
        }.filter { it.isNotBlank() }.toSet()
        if (expected.isEmpty()) return false
        return normalizeTitle(titleZh) in expected || normalizeTitle(originalTitle.orEmpty()) in expected
    }

    private fun normalizeTitle(raw: String): String =
        Normalizer.normalize(raw, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .replace(Regex("""[\s\p{Punct}·・：:，,。.!！?？'\"“”‘’（）()《》【】\[\]—-]+"""), "")

    private companion object {
        const val NOTICE_FALLBACK = "原站点暂不可用，已返回作品详情"
    }
}
