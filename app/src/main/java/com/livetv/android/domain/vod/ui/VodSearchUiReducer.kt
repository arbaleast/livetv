package com.livetv.android.domain.vod.ui

import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodWorkSummary

/**
 * L1.5 影视搜索纯 Kotlin 状态归约与搜索历史策略（零 Android / org.json 依赖）。
 *
 * 负责：
 * - 空白关键词拦截、搜索加载世代隔离（更换关键词丢弃旧世代迟到回包）；
 * - 首屏加载 / 有结果 / 无结果空态 / 首屏失败 / 后续分页局部重试五态推导；
 * - 跨页按 `siteKey + workId` 去重保序；
 * - 搜索历史规范化去重、最新置顶、最大条数裁剪、单条删除与一键清空。
 */
enum class VodSearchViewState {
    /** 初始或清空态：展示搜索历史，不发起请求。 */
    IDLE,

    /** 首屏搜索中。 */
    FIRST_LOADING,

    /** 有结果列表（含到达末页与继续翻页态）。 */
    RESULTS,

    /** 第 1 页成功但无结果（与首屏失败互斥）。 */
    EMPTY,

    /** 第 1 页加载失败，全页错误态 + 重试。 */
    FIRST_PAGE_ERROR,

    /** 已有结果基础上后续分页失败，保留列表并提供尾部局部重试。 */
    PARTIAL_RETRY,
}

data class VodSearchUiState(
    val query: String = "",
    val generation: Long = 0L,
    val view: VodSearchViewState = VodSearchViewState.IDLE,
    val works: List<VodWorkSummary> = emptyList(),
    val loadedPages: Set<Int> = emptySet(),
    val hasMore: Boolean = false,
    val totalCount: Int? = null,
    val loadError: VodLoadError? = null,
    val retryPage: Int? = null,
    val loadingMore: Boolean = false,
)

sealed interface VodSearchEvent {
    data class Submit(val rawQuery: String, val generation: Long) : VodSearchEvent
    data class LoadNextStarted(val generation: Long, val page: Int) : VodSearchEvent
    data class PageLoaded(val generation: Long, val result: VodSearchPageResult) : VodSearchEvent
    data object Clear : VodSearchEvent
}

object VodSearchUiReducer {

    fun initial(): VodSearchUiState = VodSearchUiState()

    fun reduce(state: VodSearchUiState, event: VodSearchEvent): VodSearchUiState = when (event) {
        is VodSearchEvent.Clear -> initial().copy(generation = state.generation + 1L)

        is VodSearchEvent.Submit -> {
            val normalized = VodSearchHistoryPolicy.normalize(event.rawQuery)
            if (normalized.isEmpty()) {
                state
            } else {
                VodSearchUiState(
                    query = normalized,
                    generation = event.generation,
                    view = VodSearchViewState.FIRST_LOADING,
                )
            }
        }

        is VodSearchEvent.LoadNextStarted -> {
            if (event.generation != state.generation || state.works.isEmpty()) {
                state
            } else {
                state.copy(
                    loadingMore = true,
                    retryPage = null,
                    loadError = null,
                    view = VodSearchViewState.RESULTS,
                )
            }
        }

        is VodSearchEvent.PageLoaded -> {
            if (event.generation != state.generation) {
                state
            } else {
                applyPage(state, event.result)
            }
        }
    }

    private fun applyPage(state: VodSearchUiState, result: VodSearchPageResult): VodSearchUiState = when (result) {
        is VodSearchPageResult.Success -> {
            val merged = mergeDeduped(if (result.page == 1) emptyList() else state.works, result.works)
            val pages = if (result.page == 1) setOf(1) else state.loadedPages + result.page
            val total = result.totalCount ?: state.totalCount
            val nextView = if (result.page == 1 && merged.isEmpty() && !result.hasMore) {
                VodSearchViewState.EMPTY
            } else {
                VodSearchViewState.RESULTS
            }
            state.copy(
                view = nextView,
                works = merged,
                loadedPages = pages,
                hasMore = result.hasMore,
                totalCount = total,
                loadError = null,
                retryPage = null,
                loadingMore = false,
            )
        }

        is VodSearchPageResult.PageError -> {
            if (state.works.isEmpty() || result.page == 1) {
                state.copy(
                    view = VodSearchViewState.FIRST_PAGE_ERROR,
                    loadError = result.error,
                    retryPage = 1,
                    loadingMore = false,
                )
            } else {
                state.copy(
                    view = VodSearchViewState.PARTIAL_RETRY,
                    loadError = result.error,
                    retryPage = result.page,
                    loadingMore = false,
                )
            }
        }
    }

    private fun mergeDeduped(
        existing: List<VodWorkSummary>,
        incoming: List<VodWorkSummary>,
    ): List<VodWorkSummary> {
        val seen = LinkedHashMap<String, VodWorkSummary>(existing.size + incoming.size)
        for (item in existing) {
            seen.putIfAbsent("${item.siteKey}:${item.workId}", item)
        }
        for (item in incoming) {
            seen.putIfAbsent("${item.siteKey}:${item.workId}", item)
        }
        return seen.values.toList()
    }

    /** 下一页页码：仅在有更多页、非加载中、无挂起失败页时推进。 */
    fun nextPageToLoad(state: VodSearchUiState): Int? {
        if (state.view != VodSearchViewState.RESULTS || !state.hasMore || state.loadingMore) return null
        val maxLoaded = state.loadedPages.maxOrNull() ?: return null
        return maxLoaded + 1
    }
}

/** 影视搜索历史纯策略（与直播偏好隔离，仅保留规范化关键词）。 */
object VodSearchHistoryPolicy {
    const val MAX_HISTORY_SIZE: Int = 10

    fun normalize(raw: String): String =
        raw.replace(Regex("\\s+"), " ").trim()

    fun record(
        current: List<String>,
        rawQuery: String,
        maxSize: Int = MAX_HISTORY_SIZE,
    ): List<String> {
        val normalized = normalize(rawQuery)
        if (normalized.isEmpty() || maxSize <= 0) return current
        val deduped = current.filterNot { it.equals(normalized, ignoreCase = true) }
        return (listOf(normalized) + deduped).take(maxSize)
    }

    fun remove(current: List<String>, target: String): List<String> {
        val normalized = normalize(target)
        return current.filterNot { it.equals(normalized, ignoreCase = true) }
    }

    fun clear(): List<String> = emptyList()
}
