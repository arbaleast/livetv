package com.livetv.android.domain.vod.ui

/**
 * L1 分页 Footer 四态（纯 Kotlin，零 Android 依赖）。
 *
 * 首屏加载/失败继续由页面状态承载，Footer 只表达第 2 页起的分页与末尾状态：
 * IDLE 隐藏、LOADING 加载中、ERROR 失败可重试、EXHAUSTED 已加载全部。
 */
enum class VodCatalogFooterStatus {
    IDLE,
    LOADING,
    ERROR,
    EXHAUSTED,
}

data class VodCatalogFooterState(
    val status: VodCatalogFooterStatus = VodCatalogFooterStatus.IDLE,
    val failedPage: Int? = null,
)

/**
 * 网格分页阈值与 Span 分配策略（纯 Kotlin，零 Android 依赖）。
 *
 * 剩余行数按作品数（不含 Footer）与 GridLayoutManager 的 spanCount 计算；
 * 距底端剩余 1–2 行触发预加载。Footer 在 SpanSizeLookup 中始终占满 spanCount。
 */
object VodCatalogPaginationMath {

    const val PRELOAD_REMAINING_ROWS: Int = 2
    const val MAX_AUTO_FILL_PAGES: Int = 2
    const val DISCOVER_PAGE_SIZE: Int = 20

    /** TMDB Discover 每页返回数量基准；返回不足一整页即视为末页。 */
    fun hasMore(returnedWorkCount: Int, pageSize: Int = DISCOVER_PAGE_SIZE): Boolean =
        pageSize > 0 && returnedWorkCount >= pageSize

    fun remainingRows(
        workCount: Int,
        lastVisibleAdapterPosition: Int,
        spanCount: Int,
    ): Int {
        if (workCount <= 0 || spanCount <= 0) return Int.MAX_VALUE
        val totalRows = (workCount + spanCount - 1) / spanCount
        val clampedPosition = lastVisibleAdapterPosition.coerceIn(0, workCount - 1)
        val lastVisibleWorkRow = clampedPosition / spanCount
        return (totalRows - lastVisibleWorkRow - 1).coerceAtLeast(0)
    }

    fun shouldPreload(
        workCount: Int,
        lastVisibleAdapterPosition: Int,
        spanCount: Int,
        thresholdRows: Int = PRELOAD_REMAINING_ROWS,
    ): Boolean {
        if (workCount <= 0 || spanCount <= 0) return false
        if (lastVisibleAdapterPosition < 0) return false
        return remainingRows(workCount, lastVisibleAdapterPosition, spanCount) <= thresholdRows
    }

    /** 作品卡片各占 1 span；只有尾部可见 Footer 占满 spanCount。 */
    fun spanSize(
        position: Int,
        totalItemCount: Int,
        footerItemCount: Int,
        spanCount: Int,
    ): Int {
        val isFooter = footerItemCount > 0 && totalItemCount > 0 && position == totalItemCount - 1
        return if (isFooter) spanCount else 1
    }
}

/**
 * 单个分类分页状态机（每个分类独立持有，纯 Kotlin，零 Android 依赖）。
 *
 * - 加载中只由匹配请求 token 的 loading 标记驱动，旧请求 finally 不会清掉新请求状态；
 * - 第 2 页失败后 Footer 进入 ERROR 并记住精确失败页，retryFailedPage 只接受该页；
 * - 首屏数据不足时允许自动补充，最多 [maxAutoFillPages] 页，失败/无更多页/满屏即停。
 */
class VodCatalogPaginationState(
    private val maxAutoFillPages: Int = VodCatalogPaginationMath.MAX_AUTO_FILL_PAGES,
) {

    var footerState: VodCatalogFooterState = VodCatalogFooterState()
        private set

    private var loadingPage: Int? = null
    private var loadingToken: Long? = null
    private var autoFillCount: Int = 0

    val autoFillPages: Int
        get() = autoFillCount

    fun markLoading(page: Int, requestToken: Long) {
        if (page <= 1) return
        loadingPage = page
        loadingToken = requestToken
        footerState = VodCatalogFooterState(VodCatalogFooterStatus.LOADING)
    }

    fun finishLoading(page: Int, requestToken: Long) {
        if (loadingPage != page || loadingToken != requestToken) return
        loadingPage = null
        loadingToken = null
        if (footerState.status == VodCatalogFooterStatus.LOADING) {
            footerState = VodCatalogFooterState(VodCatalogFooterStatus.IDLE)
        }
    }

    fun beginReload() {
        loadingPage = null
        loadingToken = null
        autoFillCount = 0
        footerState = VodCatalogFooterState(VodCatalogFooterStatus.IDLE)
    }

    fun updateFromUi(
        view: VodCatalogViewState,
        hasMore: Boolean,
        retryPages: Set<Int>,
    ) {
        val failedPage = retryPages.filter { it > 1 }.minOrNull()
        footerState = when {
            view == VodCatalogViewState.PARTIAL_RETRY && failedPage != null ->
                VodCatalogFooterState(VodCatalogFooterStatus.ERROR, failedPage)
            view == VodCatalogViewState.LIST && !hasMore ->
                VodCatalogFooterState(VodCatalogFooterStatus.EXHAUSTED)
            loadingPage != null && loadingPage!! > 1 ->
                VodCatalogFooterState(VodCatalogFooterStatus.LOADING)
            else -> VodCatalogFooterState(VodCatalogFooterStatus.IDLE)
        }
    }

    /** 仅 Footer ERROR 记录的精确失败页可被显式重试，防止跳过原页或重复点击。 */
    fun retryFailedPage(page: Int): Int? {
        if (page <= 1) return null
        val state = footerState
        if (state.status != VodCatalogFooterStatus.ERROR || state.failedPage != page) return null
        return page
    }

    fun canAutoFill(view: VodCatalogViewState, hasMore: Boolean): Boolean =
        view == VodCatalogViewState.LIST &&
            hasMore &&
            loadingPage == null &&
            footerState.status != VodCatalogFooterStatus.ERROR &&
            footerState.status != VodCatalogFooterStatus.EXHAUSTED &&
            autoFillCount < maxAutoFillPages

    fun recordAutoFill() {
        autoFillCount += 1
    }
}
