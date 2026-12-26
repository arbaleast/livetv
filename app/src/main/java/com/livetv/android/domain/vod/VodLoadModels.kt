package com.livetv.android.domain.vod

/**
 * 三级懒加载的显式结果态（P2 冻结稿，纯 Kotlin）。
 *
 * 直播协调器「空列表忽略」无法区分部分分页失败与真实空目录，VOD 把单次请求结果
 * [VodPageResult] 与目录当前快照 [VodCatalogSnapshot] 拆成两个模型。
 */

/** 列表与详情抓取的加载期错误，独立于 P1 的 StreamResolveError。 */
enum class VodLoadError { NETWORK, TIMEOUT, PARSE, UPSTREAM }

/**
 * 单次分页请求结果，只描述一次请求。
 *
 * [pageCursor] 是站点画像的不透明分页游标；页码型站点把页码编码为游标串，缺省时由
 * [page] 推导，保证既有按页码分页的站点行为不变。
 */
sealed interface VodPageResult {
    data class Success(
        val page: Int,
        val works: List<VodWorkSummary>,
        val hasMore: Boolean,
        val pageCursor: String? = null,
    ) : VodPageResult

    data class PageError(
        val page: Int,
        val error: VodLoadError,
        val pageCursor: String? = null,
    ) : VodPageResult
}

/** 目录当前累积状态，归属目录协调器。 */
data class VodCatalogSnapshot(
    val siteKey: String,
    val categoryId: String,
    val loadedPages: Set<Int>,
    val orderedWorks: List<VodWorkSummary>,
    val hasMore: Boolean,
    val failedPages: Map<Int, VodLoadError>,
    val loadGeneration: Long,
    /** 已加载页的不透明游标；非页码型站点也用它定位页面，loadedPages 保留为页码视图。 */
    val loadedCursors: Set<String> = emptySet(),
)

/** L2 详情请求结果；Failure 不覆盖既有有效详情缓存。 */
sealed interface VodDetailResult {
    data class Success(val detail: VodWorkDetail) : VodDetailResult
    data class Failure(
        val error: VodLoadError,
        val detailCode: String? = null,
    ) : VodDetailResult
}

/** L1.5 站内搜索单页请求结果；复用 VodWorkSummary，不另起平行作品模型。 */
sealed interface VodSearchPageResult {
    data class Success(
        val page: Int,
        val works: List<VodWorkSummary>,
        val hasMore: Boolean,
        val totalCount: Int? = null,
    ) : VodSearchPageResult

    data class PageError(
        val page: Int,
        val error: VodLoadError,
    ) : VodSearchPageResult
}
