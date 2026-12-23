package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodCrossSiteCandidate
import com.livetv.android.domain.vod.VodCrossSiteMatcher
import com.livetv.android.domain.vod.VodCrossSiteMediaType
import com.livetv.android.domain.vod.VodCrossSiteRequest
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeKey
import com.livetv.android.domain.vod.VodEpisodePlayableIndex
import com.livetv.android.domain.vod.VodMatchStatus
import com.livetv.android.domain.vod.VodPlayCandidate
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodWorkSummary

/** L3 后台按需反查三站的输入请求（纯逻辑元数据，不含流地址或凭据）。 */
data class VodWorkLookupRequest(
    val titleZh: String,
    val originalTitle: String? = null,
    val year: Int? = null,
    val mediaType: String = "movie",
    val seasonNumber: Int = 1,
    val episodeNumber: Int = 1,
)

/** L3 后台反查三站结果。 */
sealed interface VodWorkLookupResult {
    data class Success(
        val playableIndex: VodEpisodePlayableIndex,
        val candidates: List<VodPlayCandidate>,
    ) : VodWorkLookupResult

    data class NotFound(val reason: String) : VodWorkLookupResult
}

/**
 * L3 后台按需三站反查桥接（`data/vod/`）。
 *
 * 当 L3 起播请求来自元数据发现（`siteKey == "tmdb"`）时，按优先级顺序
 * （`ikanbot → ncat22 → xingfan`）向已启用站点执行按需搜索与 `EXACT_MATCH` 门禁匹配，
 * 将真实播放源组装为 [VodEpisodePlayableIndex] 与 [VodPlayCandidate] 列表，
 * 且向 UI 仅透出脱敏可读来源展示名（严禁暴露 `"tmdb"` 或裸 siteKey/providerId/sourceId）。
 */
class VodWorkCandidateResolver(
    private val sitePriority: List<String> = DEFAULT_SITE_PRIORITY,
    private val catalogLoaderProvider: (String) -> VodCatalogLoader?,
) {

    fun resolve(request: VodWorkLookupRequest): VodWorkLookupResult {
        val queries = listOfNotNull(
            request.titleZh.trim().takeIf { it.isNotEmpty() },
            request.originalTitle?.trim()?.takeIf { it.isNotEmpty() },
        ).distinct()
        if (queries.isEmpty()) {
            return VodWorkLookupResult.NotFound(NO_PLAYABLE_SOURCE_REASON)
        }

        val mediaType = when (request.mediaType.trim().lowercase()) {
            "movie" -> VodCrossSiteMediaType.MOVIE
            "tv", "anime", "variety" -> VodCrossSiteMediaType.SERIES
            else -> VodCrossSiteMediaType.UNKNOWN
        }
        val entries = ArrayList<Pair<VodEpisodeKey, VodPlayCandidate>>()

        for ((siteIdx, siteKey) in sitePriority.withIndex()) {
            val loader = catalogLoaderProvider(siteKey) ?: continue
            val matchedWork = findExactWork(loader, queries, request, mediaType) ?: continue
            val detailResult = runCatching {
                loader.loadDetail(matchedWork.workId, matchedWork.detailPageUrl)
            }.getOrNull() as? VodDetailResult.Success ?: continue

            val detail = detailResult.detail
            val groups = (detail.sourcesState as? VodAsyncSourcesState.Loaded)
                ?.groups
                ?.filter { it.availability != VodSourceAvailability.UNAVAILABLE }
                .orEmpty()

            if (groups.isNotEmpty()) {
                groups.forEachIndexed { groupIdx, group ->
                    val displayName = readableSourceDisplayName(siteKey, group.displayName)
                    val priority = (sitePriority.size - siteIdx) * 100 - groupIdx
                    group.episodes.forEachIndexed { epIdx, episode ->
                        val key = VodEpisodeKey(request.seasonNumber.coerceAtLeast(1), epIdx + 1)
                        entries += key to VodPlayCandidate(
                            siteKey = siteKey,
                            providerId = group.providerId.trim().ifBlank { siteKey },
                            sourceId = group.sourceId.trim().ifBlank { "src-${groupIdx + 1}" },
                            episodeRef = episode.ref,
                            displayName = displayName,
                            priority = priority,
                        )
                    }
                }
            } else {
                val seasonEpisodes: List<VodEpisode> =
                    detail.seasons.firstOrNull { it.seasonNumber == request.seasonNumber }?.episodes
                        ?: detail.seasons.firstOrNull()?.episodes
                        ?: emptyList()
                val displayName = readableSourceDisplayName(siteKey, null)
                val priority = (sitePriority.size - siteIdx) * 100
                seasonEpisodes.forEachIndexed { epIdx, episode ->
                    val key = VodEpisodeKey(request.seasonNumber.coerceAtLeast(1), epIdx + 1)
                    entries += key to VodPlayCandidate(
                        siteKey = siteKey,
                        providerId = episode.ref.providerId.trim().ifBlank { siteKey },
                        sourceId = episode.ref.sourceId.trim().ifBlank { "default" },
                        episodeRef = episode.ref,
                        displayName = displayName,
                        priority = priority,
                    )
                }
            }
        }

        if (entries.isEmpty()) {
            return VodWorkLookupResult.NotFound(NO_PLAYABLE_SOURCE_REASON)
        }

        val index = VodEpisodePlayableIndex.build(entries, sitePriority)
        val targetKey = VodEpisodeKey(
            seasonNumber = request.seasonNumber.coerceAtLeast(1),
            episodeNumber = request.episodeNumber.coerceAtLeast(1),
        )
        val candidates = index.candidatesFor(targetKey).ifEmpty {
            if (mediaType == VodCrossSiteMediaType.MOVIE) {
                index.candidatesFor(VodEpisodeKey(1, 1))
            } else {
                emptyList()
            }
        }
        return if (candidates.isEmpty()) {
            VodWorkLookupResult.NotFound(NO_PLAYABLE_SOURCE_REASON)
        } else {
            VodWorkLookupResult.Success(playableIndex = index, candidates = candidates)
        }
    }

    private fun findExactWork(
        loader: VodCatalogLoader,
        queries: List<String>,
        request: VodWorkLookupRequest,
        mediaType: VodCrossSiteMediaType,
    ): VodWorkSummary? {
        for (query in queries) {
            val searchResult = runCatching { loader.searchPage(query, 1) }.getOrNull()
            val works = (searchResult as? VodSearchPageResult.Success)?.works.orEmpty()
            if (works.isEmpty()) continue

            val candidates = works.map { work ->
                VodCrossSiteCandidate(
                    siteKey = work.siteKey,
                    workId = work.workId,
                    title = work.title,
                    year = work.year,
                    area = work.area,
                    genres = work.genres,
                    posterUrl = work.posterUrl.takeIf { it.isNotBlank() },
                    payload = work,
                )
            }
            val decision = VodCrossSiteMatcher.match(
                request = VodCrossSiteRequest(
                    title = query,
                    year = request.year,
                    mediaType = mediaType,
                ),
                candidates = candidates,
            )
            if (decision.status == VodMatchStatus.EXACT_MATCH && decision.selected != null) {
                return decision.selected.payload
            }
        }
        return null
    }

    companion object {
        val DEFAULT_SITE_PRIORITY: List<String> = listOf("ikanbot", "ncat22", "xingfan")
        const val NO_PLAYABLE_SOURCE_REASON: String = "暂无可用播放源，请稍后重试"

        /** 将底层站点与线路名归一为面向用户的脱敏可读展示名（绝不透出 siteKey/tmdb/URL）。 */
        fun readableSourceDisplayName(siteKey: String, rawGroupName: String?): String {
            val siteLabel = when (siteKey.trim().lowercase()) {
                "ikanbot" -> "优选线路"
                "ncat22" -> "高速线路"
                "xingfan" -> "星帆线路"
                else -> "自动线路"
            }
            val cleanedGroup = rawGroupName?.trim().orEmpty()
            val groupSafe = cleanedGroup.isNotEmpty() &&
                !cleanedGroup.contains("://") &&
                !cleanedGroup.contains('?') &&
                !cleanedGroup.contains('&') &&
                !cleanedGroup.equals(siteKey, ignoreCase = true) &&
                !cleanedGroup.contains("tmdb", ignoreCase = true) &&
                !cleanedGroup.contains(siteKey, ignoreCase = true) &&
                cleanedGroup.length <= 12
            return if (groupSafe) "$siteLabel · $cleanedGroup" else siteLabel
        }
    }
}
