package com.livetv.android.domain.vod.ui

/**
 * L1 列表滚动阶段（纯 Kotlin，零 Android 依赖）。
 *
 * 对应 RecyclerView 的三种滚动状态：用户拖拽、惯性滑动（fling）与静止。
 */
enum class VodCatalogScrollPhase {
    IDLE,
    DRAGGING,
    SETTLING,
}

/**
 * L1 海报加载预算策略（纯 Kotlin，零 Android 依赖）。
 *
 * 列表惯性滑动期间只允许同步展示命中内存缓存的海报，
 * 未命中内存的海报延后到滚动静止后仅针对可见区间补齐，避免一次绑定把整屏卡片同时压进队列。
 */
object VodCatalogPosterLoadPolicy {

    /** 内存未命中的海报是否允许发起磁盘/网络加载。 */
    fun allowsUncachedPosterLoad(phase: VodCatalogScrollPhase): Boolean =
        phase != VodCatalogScrollPhase.SETTLING

    /** 仅当从惯性滑动回到静止时，才对可见区间执行补齐。 */
    fun shouldRefillVisible(
        phase: VodCatalogScrollPhase,
        previousPhase: VodCatalogScrollPhase,
    ): Boolean = phase == VodCatalogScrollPhase.IDLE && previousPhase == VodCatalogScrollPhase.SETTLING

    /** 当前可见区间（按适配器位置，含 Footer）；无可见子项时返回 null。 */
    fun visibleRange(firstVisible: Int, lastVisible: Int, itemCount: Int): IntRange? {
        if (itemCount <= 0 || firstVisible < 0 || lastVisible < firstVisible) return null
        val first = firstVisible.coerceIn(0, itemCount - 1)
        val last = lastVisible.coerceIn(first, itemCount - 1)
        return first..last
    }

    /** 按真实列宽计算 L1 海报目标宽度，扣除容器与列表横向 padding 及列间距。 */
    fun posterColumnWidthPx(
        viewportWidthPx: Int,
        contentHorizontalPaddingPx: Int,
        listHorizontalPaddingPx: Int,
        horizontalSpacingPx: Int,
        spanCount: Int,
    ): Int {
        if (spanCount <= 0) return 0
        val gaps = horizontalSpacingPx.coerceAtLeast(0) * (spanCount - 1)
        val available = viewportWidthPx - contentHorizontalPaddingPx - listHorizontalPaddingPx - gaps
        return (available / spanCount).coerceAtLeast(1)
    }
}
