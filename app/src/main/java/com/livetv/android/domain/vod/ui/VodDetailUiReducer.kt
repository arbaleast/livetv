package com.livetv.android.domain.vod.ui

import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkSummary

/**
 * L2 作品详情与分季选集页归约器（纯 Kotlin，零 Android 依赖）。
 *
 * 作品身份与视图严格同步，绝不把上一作品详情当作当前作品展示。
 * 以 `VodSeason` 统一剧集为主轴，不再向界面暴露多源切换或来源待验证状态。
 */

/** L2 作品详情展示态。 */
enum class VodDetailViewState {
    /** 详情加载中。 */
    LOADING,

    /** 已有摘要或本地缓存，远端详情仍在补全；不得用全屏加载遮挡已有内容。 */
    PROGRESSIVE_LOADING,

    /** 详情内容已就绪。 */
    CONTENT,

    /** 同一作品刷新失败，保留已加载视图并展示非阻断提示。 */
    REFRESH_FAILED,

    /** 当前作品详情加载失败，无有效视图。 */
    FAILURE,
}

/** L2 归约状态。 */
data class VodDetailUiState(
    val workId: String?,
    val detail: VodWorkDetail?,
    val view: VodDetailViewState,
    val detailGeneration: Long,
    val activeSeasonNumber: Int?,
    val selectedRef: VodEpisodeRef?,
    val summary: VodWorkSummary? = null,
    val refreshing: Boolean = false,
)

/** L2 事件。 */
sealed interface VodDetailEvent {
    /** 切换到另一作品：立即切身份、清旧视图。 */
    data class SwitchWork(
        val workId: String,
        val generation: Long,
        val summary: VodWorkSummary? = null,
    ) : VodDetailEvent

    /** 阶段一摘要到达：已有可渲染内容的渐进加载态。 */
    data class SummaryReady(
        val workId: String,
        val generation: Long,
        val summary: VodWorkSummary,
        val refreshing: Boolean = true,
    ) : VodDetailEvent

    /** 详情请求回包，带作品身份与活跃详情世代。 */
    data class DetailResult(
        val workId: String,
        val generation: Long,
        val result: VodDetailResult,
        val refreshing: Boolean = false,
    ) : VodDetailEvent

    /** 切换分季：只切换剧集列表的分季维度，不清空有效详情。 */
    data class SelectSeason(val seasonNumber: Int) : VodDetailEvent

    /** 按需加载的分季剧集回包（带作品身份与详情世代防串台）。 */
    data class SeasonLoaded(
        val workId: String,
        val generation: Long,
        val season: VodSeason,
    ) : VodDetailEvent

    /** 选中某一集，ref 承载定位。 */
    data class SelectEpisode(val ref: VodEpisodeRef) : VodDetailEvent
}

object VodDetailUiReducer {

    /** L2 乐观可点剧集视图统一由 [VodMultiSiteUiPolicy] 归约。 */
    fun sourcesView(
        detail: VodWorkDetail?,
        activeSeasonNumber: Int?,
    ): VodMultiSiteUiPolicy.SourcesView =
        VodMultiSiteUiPolicy.sourcesView(detail, activeSeasonNumber)

    fun initial(): VodDetailUiState = VodDetailUiState(
        workId = null,
        detail = null,
        view = VodDetailViewState.LOADING,
        detailGeneration = Long.MIN_VALUE,
        activeSeasonNumber = null,
        selectedRef = null,
        summary = null,
        refreshing = false,
    )

    /** 归约 L2 事件。 */
    fun reduce(state: VodDetailUiState, event: VodDetailEvent): VodDetailUiState = when (event) {
        is VodDetailEvent.SwitchWork -> state.copy(
            workId = event.workId,
            detail = null,
            view = if (hasUsableSummary(event.summary)) {
                VodDetailViewState.PROGRESSIVE_LOADING
            } else {
                VodDetailViewState.LOADING
            },
            detailGeneration = event.generation,
            activeSeasonNumber = null,
            selectedRef = null,
            summary = event.summary,
            refreshing = hasUsableSummary(event.summary),
        )

        is VodDetailEvent.SummaryReady -> {
            if (event.workId != state.workId || event.generation != state.detailGeneration) {
                state
            } else {
                val hasContent = state.detail != null || hasUsableSummary(event.summary)
                val view = when {
                    state.detail != null -> if (event.refreshing) {
                        VodDetailViewState.PROGRESSIVE_LOADING
                    } else {
                        VodDetailViewState.CONTENT
                    }
                    !hasContent -> VodDetailViewState.LOADING
                    event.refreshing -> VodDetailViewState.PROGRESSIVE_LOADING
                    else -> VodDetailViewState.CONTENT
                }
                state.copy(
                    summary = event.summary,
                    view = view,
                    refreshing = event.refreshing,
                )
            }
        }

        is VodDetailEvent.DetailResult -> {
            if (event.workId != state.workId || event.generation != state.detailGeneration) {
                state
            } else {
                when (val result = event.result) {
                    is VodDetailResult.Success -> state.copy(
                        detail = result.detail,
                        view = if (event.refreshing) {
                            VodDetailViewState.PROGRESSIVE_LOADING
                        } else {
                            VodDetailViewState.CONTENT
                        },
                        activeSeasonNumber = state.activeSeasonNumber
                            ?: result.detail.seasons.firstOrNull { !it.isSpecial }?.seasonNumber
                            ?: result.detail.seasons.firstOrNull()?.seasonNumber,
                        refreshing = event.refreshing,
                    )
                    is VodDetailResult.Failure -> state.copy(
                        view = if (state.detail != null || hasUsableSummary(state.summary)) {
                            VodDetailViewState.REFRESH_FAILED
                        } else {
                            VodDetailViewState.FAILURE
                        },
                        refreshing = false,
                    )
                }
            }
        }

        is VodDetailEvent.SelectSeason -> state.copy(
            activeSeasonNumber = event.seasonNumber,
            selectedRef = null,
        )

        is VodDetailEvent.SeasonLoaded -> {
            val currentDetail = state.detail
            if (currentDetail == null || event.workId != state.workId || event.generation != state.detailGeneration) {
                state
            } else {
                val updatedSeasons = currentDetail.seasons.map { existing ->
                    if (existing.seasonNumber == event.season.seasonNumber) event.season else existing
                }
                state.copy(detail = currentDetail.copy(seasons = updatedSeasons))
            }
        }

        is VodDetailEvent.SelectEpisode -> state.copy(selectedRef = event.ref)
    }

    private fun hasUsableSummary(summary: VodWorkSummary?): Boolean =
        summary != null && (summary.title.isNotBlank() || summary.posterUrl.isNotBlank())

    /** 按当前选中分季返回统一剧集列表（无分季时兼容消费已加载 sourcesState）。 */
    fun visibleEpisodes(state: VodDetailUiState): List<VodEpisode> {
        val detail = state.detail ?: return emptyList()
        if (detail.seasons.isNotEmpty()) {
            val season = state.activeSeasonNumber?.let { num ->
                detail.seasons.firstOrNull { it.seasonNumber == num }
            } ?: detail.seasons.first()
            return season.episodes
        }
        val groups = (detail.sourcesState as? VodAsyncSourcesState.Loaded)?.groups.orEmpty()
        return groups.firstOrNull { it.availability != VodSourceAvailability.UNAVAILABLE }
            ?.episodes.orEmpty()
    }
}
