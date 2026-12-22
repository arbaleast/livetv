package com.livetv.android.domain.vod.ui

import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodWorkDetail

/**
 * L2 作品详情与选集页归约器（P5-1 冻结稿，纯 Kotlin，零 Android 依赖）。
 *
 * 作品身份与视图严格同步，绝不把上一作品详情当作当前作品展示。详情失败按同作品刷新、
 * 切换作品与旧世代迟到回包三种场景区分处理。多来源以 sourceId 轻量分组切换，不清空有效详情。
 * 剧集列表只按上游已排好的顺序渲染，界面不自行重排或补序号。
 */

/** L2 作品详情展示态。 */
enum class VodDetailViewState {
    /** 详情加载中。 */
    LOADING,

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
    val activeSourceId: String?,
    val selectedRef: VodEpisodeRef?,
)

/** L2 事件。 */
sealed interface VodDetailEvent {
    /** 切换到另一作品：立即切身份、清旧视图。 */
    data class SwitchWork(val workId: String, val generation: Long) : VodDetailEvent

    /** 详情请求回包，带作品身份与活跃详情世代。 */
    data class DetailResult(
        val workId: String,
        val generation: Long,
        val result: com.livetv.android.domain.vod.VodDetailResult,
    ) : VodDetailEvent

    /** 多来源分组切换：只切换剧集列表的来源维度。 */
    data class SelectSource(val sourceId: String?) : VodDetailEvent

    /** 选中某一集，ref 承载站点/作品/源/集/播放页定位。 */
    data class SelectEpisode(val ref: VodEpisodeRef) : VodDetailEvent
}

object VodDetailUiReducer {

    /** L2 六态来源视图统一由 [VodMultiSiteUiPolicy] 归约，避免 Activity 读取过渡字段。 */
    fun sourcesView(
        detail: VodWorkDetail?,
        activeSourceId: String?,
    ): VodMultiSiteUiPolicy.SourcesView =
        VodMultiSiteUiPolicy.sourcesView(detail, activeSourceId)

    fun initial(): VodDetailUiState = VodDetailUiState(
        workId = null,
        detail = null,
        view = VodDetailViewState.LOADING,
        detailGeneration = Long.MIN_VALUE,
        activeSourceId = null,
        selectedRef = null,
    )

    /** 归约 L2 事件。 */
    fun reduce(state: VodDetailUiState, event: VodDetailEvent): VodDetailUiState = when (event) {
        is VodDetailEvent.SwitchWork -> state.copy(
            workId = event.workId,
            detail = null,
            view = VodDetailViewState.LOADING,
            detailGeneration = event.generation,
            activeSourceId = null,
            selectedRef = null,
        )

        is VodDetailEvent.DetailResult -> {
            // 身份不符或旧世代迟到回包直接丢弃，绝不覆盖当前作品视图。
            if (event.workId != state.workId || event.generation != state.detailGeneration) {
                state
            } else {
                when (val result = event.result) {
                    is VodDetailResult.Success -> state.copy(
                        detail = result.detail,
                        view = VodDetailViewState.CONTENT,
                    )
                    is VodDetailResult.Failure -> state.copy(
                        // 同作品已有有效视图时保留视图并给非阻断提示；否则进入失败态。
                        view = if (state.detail != null) VodDetailViewState.REFRESH_FAILED else VodDetailViewState.FAILURE,
                    )
                }
            }
        }

        is VodDetailEvent.SelectSource -> state.copy(
            activeSourceId = event.sourceId,
            selectedRef = state.selectedRef?.takeIf { event.sourceId == null || it.sourceId == event.sourceId },
        )

        is VodDetailEvent.SelectEpisode -> state.copy(selectedRef = event.ref)
    }

    /** 按当前来源分组返回可展示剧集，保持上游顺序，不重排不补序号。 */
    fun visibleEpisodes(state: VodDetailUiState): List<VodEpisode> {
        val detail = state.detail ?: return emptyList()
        val source = state.activeSourceId
        return if (source == null) detail.episodes else detail.episodes.filter { it.ref.sourceId == source }
    }

    /** L2 现行事实源：只为 `Loaded` 状态产出剧集，其余六态一律不读旧 `episodes`。 */
    fun visibleSourceEpisodes(state: VodDetailUiState): List<VodEpisode> {
        val groups = loadedGroups(state.detail) ?: return emptyList()
        val playable = groups.filter {
            it.availability == VodSourceAvailability.AVAILABLE ||
                it.availability == VodSourceAvailability.DEGRADED
        }
        val selected = state.activeSourceId?.let { id -> playable.firstOrNull { it.sourceId == id } }
        return (selected ?: playable.firstOrNull())?.episodes.orEmpty()
    }

    /** `Loaded` 时返回来源组，其余状态返回 null，避免非 Loaded 态读取旧 `sourceNames`。 */
    fun loadedGroups(detail: VodWorkDetail?): List<com.livetv.android.domain.vod.VodSourceGroup>? =
        (detail?.sourcesState as? VodAsyncSourcesState.Loaded)?.groups
}
