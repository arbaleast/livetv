package com.livetv.android.domain.vod.ui

import com.livetv.android.domain.vod.VodCatalogSnapshot
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodWorkSummary

/**
 * L1 分类浏览页展示态归约器（P5-1 冻结稿，纯 Kotlin，零 Android 依赖）。
 *
 * 只消费 [VodCatalogSnapshot] 的字段与在途页集合，不另设并行状态。首屏失败与空目录互斥；
 * 首屏失败必须有重试入口，空目录只给说明；已有列表的刷新首页失败保留旧列表并产出非阻断提示，
 * 绝不误落入列表尾部的分页重试入口。分页回填按页码升序合入并按站点与作品标识去重。
 */

/** L1 五种互斥视觉态。 */
enum class VodCatalogViewState {
    /** 首次加载中：尚无有效快照且首页在途。 */
    FIRST_LOADING,

    /** 首屏加载失败：已加载作品为空且首页在失败页集合中，需全页错误态与重试。 */
    FIRST_PAGE_ERROR,

    /** 空目录：首页加载成功、作品为空、无更多页且无失败页，只给空态说明。 */
    EMPTY,

    /** 正常列表：已加载作品非空且无失败页，按是否有更多页决定加载更多或收尾提示。 */
    LIST,

    /** 后续分页失败局部重试：已加载作品非空且有非首页失败页，保留全部卡片并给尾部局部重试。 */
    PARTIAL_RETRY,
}

/** L1 归约输入：目录快照加上当前的在途页集合。 */
data class VodCatalogUiInput(
    val snapshot: VodCatalogSnapshot?,
    val inFlightPages: Set<Int> = emptySet(),
)

/** L1 归约输出。 */
data class VodCatalogUiState(
    val view: VodCatalogViewState,
    val works: List<VodWorkSummary> = emptyList(),
    val hasMore: Boolean = false,
    /** 尾部需要局部重试的失败页码（只含非首页）。 */
    val retryPages: Set<Int> = emptySet(),
    /** 已有列表刷新首页失败的非阻断提示标记。 */
    val refreshFailed: Boolean = false,
    val loadError: VodLoadError? = null,
)

object VodCatalogUiReducer {

    const val HOME_PAGE: Int = 1

    /**
     * 按快照与在途页归纳 L1 视觉态。
     *
     * 判定优先级：先区分是否已有有效作品列表，再看失败页是否含首页，最后区分空目录与加载中。
     */
    fun reduce(input: VodCatalogUiInput): VodCatalogUiState {
        val snapshot = input.snapshot
        val works = snapshot?.orderedWorks.orEmpty()
        val failed = snapshot?.failedPages.orEmpty()
        val hasWorks = works.isNotEmpty()
        val homeFailed = failed.containsKey(HOME_PAGE)
        val partialFailures = failed.filterKeys { it != HOME_PAGE }

        if (!hasWorks) {
            return when {
                homeFailed -> VodCatalogUiState(
                    view = VodCatalogViewState.FIRST_PAGE_ERROR,
                    loadError = failed[HOME_PAGE],
                )
                snapshot != null && HOME_PAGE in snapshot.loadedPages && !snapshot.hasMore && failed.isEmpty() ->
                    VodCatalogUiState(view = VodCatalogViewState.EMPTY)
                else -> VodCatalogUiState(view = VodCatalogViewState.FIRST_LOADING)
            }
        }

        // 已有列表：首页刷新失败只产出非阻断提示，不进入尾部局部重试。
        if (homeFailed) {
            return VodCatalogUiState(
                view = VodCatalogViewState.LIST,
                works = works,
                hasMore = snapshot!!.hasMore,
                refreshFailed = true,
                loadError = failed[HOME_PAGE],
            )
        }

        if (partialFailures.isNotEmpty()) {
            return VodCatalogUiState(
                view = VodCatalogViewState.PARTIAL_RETRY,
                works = works,
                hasMore = snapshot!!.hasMore,
                retryPages = partialFailures.keys,
                loadError = partialFailures.values.firstOrNull(),
            )
        }

        return VodCatalogUiState(
            view = VodCatalogViewState.LIST,
            works = works,
            hasMore = snapshot!!.hasMore,
        )
    }
}
