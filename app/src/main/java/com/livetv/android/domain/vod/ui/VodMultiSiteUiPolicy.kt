package com.livetv.android.domain.vod.ui

import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodCrossSiteCandidate
import com.livetv.android.domain.vod.VodCrossSiteMatcher
import com.livetv.android.domain.vod.VodCrossSiteMediaType
import com.livetv.android.domain.vod.VodCrossSiteRequest
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodMatchCandidate
import com.livetv.android.domain.vod.VodMatchStatus
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodSourceGroup
import com.livetv.android.domain.vod.VodSiteRegistration
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkSummary

/**
 * 简化版多站界面的纯策略集合（纯 Kotlin，零 Android 依赖）。
 *
 * 入口、单主目录、跨站搜索合并、L2 六态与 L3 菜单文案统一在这里归约，
 * 供 UI 层直接消费；不得在 Activity / Controller 内另写一套判定。
 */
object VodMultiSiteUiPolicy {

    /** 单一主目录源：优先支持分类的 xingfan 基线，否则取首个支持分类的启用站点。 */
    fun primaryCatalogSite(enabled: List<VodSiteRegistration>): VodSiteRegistration? =
        enabled.firstOrNull { it.siteKey == XINGFAN_SITE_KEY && it.capabilities.categories }
            ?: enabled.firstOrNull { it.capabilities.categories }

    /** 主目录是否允许翻页：能力位为 false 时界面不得发起下一页请求。 */
    fun pagingEnabled(enabled: List<VodSiteRegistration>, siteKey: String): Boolean =
        enabled.firstOrNull { it.siteKey == siteKey }?.capabilities?.paging == true

    /** 仅查询启用站点中明确声明搜索能力的源。 */
    fun searchSiteKeys(enabled: List<VodSiteRegistration>): List<String> =
        enabled.filter { it.capabilities.search }.map { it.siteKey }

    data class SearchMergeResult(
        val works: List<VodWorkSummary>,
        val ambiguous: List<VodMatchCandidate>,
    )

    /**
     * 跨站搜索合并：只有 `EXACT_MATCH` 才把同一作品的多个站点结果折叠为一张卡片。
     *
     * `AMBIGUOUS` 与元数据不足的结果原样保留，不自动合并、不自动起播。
     */
    fun mergeSearchWorks(
        works: List<VodWorkSummary>,
        sitePriority: List<String> = emptyList(),
    ): SearchMergeResult {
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
        val order = sitePriority.withIndex().associate { it.value to it.index }
        val merged = LinkedHashMap<String, VodWorkSummary>()
        val ambiguous = LinkedHashMap<String, VodMatchCandidate>()
        for (group in candidates.groupBy(::mergeGroupKey).values) {
            val first = group.first()
            val decision = VodCrossSiteMatcher.match(
                request = VodCrossSiteRequest(
                    title = first.title,
                    year = first.year,
                    mediaType = VodCrossSiteMediaType.UNKNOWN,
                    area = first.area,
                    genres = first.genres,
                ),
                candidates = group,
            )
            when (decision.status) {
                VodMatchStatus.EXACT_MATCH -> {
                    val sources = decision.selectedSources.ifEmpty { listOfNotNull(decision.selected) }
                    val key = sources.map { "${it.siteKey}:${it.workId}" }.sorted().joinToString("|")
                    val canonical = sources.minWith(
                        compareBy<VodCrossSiteCandidate<VodWorkSummary>> { order[it.siteKey] ?: Int.MAX_VALUE }
                            .thenBy { it.siteKey }
                            .thenBy { it.workId },
                    ).payload
                    merged.putIfAbsent(
                        key,
                        if (sources.size > 1) canonical.copy(badgeText = "多站可播") else canonical,
                    )
                }

                VodMatchStatus.AMBIGUOUS -> group.forEach {
                    val ambiguousCandidate = VodMatchCandidate(
                        title = it.title,
                        year = it.year,
                        area = it.area,
                        genres = it.genres,
                    )
                    ambiguous.putIfAbsent(ambiguityKey(ambiguousCandidate), ambiguousCandidate)
                    merged.putIfAbsent("${it.siteKey}:${it.workId}", it.payload)
                }

                else -> group.forEach {
                    merged.putIfAbsent("${it.siteKey}:${it.workId}", it.payload)
                }
            }
        }
        return SearchMergeResult(merged.values.toList(), ambiguous.values.toList())
    }

    enum class SourcesViewState {
        IDLE,
        LOADING,
        LOADED,
        AMBIGUOUS,
        NO_MATCH,
        FAILED,
    }

    data class SourcesView(
        val state: SourcesViewState,
        val canPlayImmediately: Boolean,
        val groups: List<VodSourceGroup>,
        val candidates: List<VodMatchCandidate>,
        val message: String?,
        val episodes: List<VodEpisode>,
    )

    /**
     * L2 乐观可点剧集视图：优先从 `seasons` 产出当前季剧集，不展示「来源待验证」或静态未验证标签；
     * 无 `seasons` 时兼容消费 `sourcesState` 的已加载剧集。
     */
    fun sourcesView(detail: VodWorkDetail?, activeSeasonNumber: Int?): SourcesView {
        if (detail == null) {
            return SourcesView(
                state = SourcesViewState.LOADING,
                canPlayImmediately = false,
                groups = emptyList(),
                candidates = emptyList(),
                message = null,
                episodes = emptyList(),
            )
        }
        if (detail.seasons.isNotEmpty()) {
            val selectedSeason = activeSeasonNumber?.let { num ->
                detail.seasons.firstOrNull { it.seasonNumber == num }
            } ?: detail.seasons.first()
            val episodes = selectedSeason.episodes
            return SourcesView(
                state = SourcesViewState.LOADED,
                canPlayImmediately = episodes.isNotEmpty(),
                groups = emptyList(),
                candidates = emptyList(),
                message = if (episodes.isEmpty()) "暂无剧集信息" else null,
                episodes = episodes,
            )
        }
        return when (val state = detail.sourcesState) {
            VodAsyncSourcesState.Idle -> SourcesView(
                state = SourcesViewState.IDLE,
                canPlayImmediately = false,
                groups = emptyList(),
                candidates = emptyList(),
                message = null,
                episodes = emptyList(),
            )

            VodAsyncSourcesState.Loading -> SourcesView(
                state = SourcesViewState.LOADING,
                canPlayImmediately = false,
                groups = emptyList(),
                candidates = emptyList(),
                message = null,
                episodes = emptyList(),
            )

            is VodAsyncSourcesState.Loaded -> {
                val playable = state.groups.filter {
                    it.availability != VodSourceAvailability.UNAVAILABLE
                }
                val episodes = playable.firstOrNull()?.episodes.orEmpty()
                SourcesView(
                    state = SourcesViewState.LOADED,
                    canPlayImmediately = episodes.isNotEmpty(),
                    groups = emptyList(),
                    candidates = emptyList(),
                    message = if (episodes.isEmpty()) "暂无可用剧集" else null,
                    episodes = episodes,
                )
            }

            is VodAsyncSourcesState.Ambiguous -> SourcesView(
                state = SourcesViewState.AMBIGUOUS,
                canPlayImmediately = false,
                groups = emptyList(),
                candidates = state.candidates,
                message = "存在多个匹配结果，请选择",
                episodes = emptyList(),
            )

            VodAsyncSourcesState.NoMatch -> SourcesView(
                state = SourcesViewState.NO_MATCH,
                canPlayImmediately = false,
                groups = emptyList(),
                candidates = emptyList(),
                message = "未找到匹配作品",
                episodes = emptyList(),
            )

            is VodAsyncSourcesState.Failed -> SourcesView(
                state = SourcesViewState.FAILED,
                canPlayImmediately = false,
                groups = emptyList(),
                candidates = emptyList(),
                message = "详情加载失败，请重试",
                episodes = emptyList(),
            )
        }
    }

    /** L3「更多」菜单中的换线操作文案。 */
    const val SKIP_CURRENT_LINE_LABEL: String = "换一条"

    /** L3 只读当前来源与真实轨道画质文案；严禁输出裸 siteKey / providerId / sourceId / URL。 */
    fun readonlySourceSummary(sourceDisplayName: String?, qualityLabel: String?): String? =
        VodDrawerChunkPolicy.formatReadonlySourceInfo(sourceDisplayName, qualityLabel)

    private const val XINGFAN_SITE_KEY: String = "xingfan"

    private fun ambiguityKey(candidate: VodMatchCandidate): String = listOf(
        candidate.title,
        candidate.year?.toString().orEmpty(),
        candidate.area.orEmpty(),
        candidate.genres.joinToString(","),
    ).joinToString("|")

    /** 先按题目与年份粗分组，再在组内交给匹配器做严格 EXACT/AMBIGUOUS 判定。 */
    private fun mergeGroupKey(candidate: VodCrossSiteCandidate<*>): String = listOf(
        candidate.title.trim(),
        candidate.year?.toString().orEmpty(),
        candidate.area.orEmpty(),
        candidate.genres.sorted().joinToString(","),
    ).joinToString("|")
}
