package com.livetv.android.util

/**
 * L1 沉浸式导航顶栏滚动收起与状态保底纯策略（零 Android 依赖，可纯 JVM 单测）。
 *
 * 在 [HeaderAutoHidePolicy] 的防抖/反向清零基础上叠加方案 A 的常驻保底约束：
 * - 空态、加载中、加载失败、内容不足一屏不可滚动或搜索态下，强制展开并锁定顶栏常驻可见；
 * - 切换分类或切换顶层模式时立即复位展开顶栏并清零累计位移。
 */
object HomeHeaderScrollPolicy {

    data class LockContext(
        val isEmptyOrLoadingOrError: Boolean,
        val canScrollVertically: Boolean,
        val isSearchMode: Boolean = false,
    )

    fun isHeaderLockedVisible(context: LockContext): Boolean =
        context.isEmptyOrLoadingOrError || !context.canScrollVertically || context.isSearchMode

    fun onScroll(
        accumulatedDy: Int,
        dy: Int,
        headerHidden: Boolean,
        thresholdPx: Int,
        lockContext: LockContext,
    ): HeaderAutoHidePolicy.ScrollResult {
        if (isHeaderLockedVisible(lockContext)) {
            return HeaderAutoHidePolicy.ScrollResult(
                accumulatedDy = 0,
                action = if (headerHidden) HeaderAutoHidePolicy.Action.SHOW else HeaderAutoHidePolicy.Action.NONE,
            )
        }
        return HeaderAutoHidePolicy.onScroll(
            accumulatedDy = accumulatedDy,
            dy = dy,
            headerHidden = headerHidden,
            thresholdPx = thresholdPx,
        )
    }

    fun onCategoryOrPageChanged(headerHidden: Boolean): HeaderAutoHidePolicy.ScrollResult =
        HeaderAutoHidePolicy.ScrollResult(
            accumulatedDy = 0,
            action = if (headerHidden) HeaderAutoHidePolicy.Action.SHOW else HeaderAutoHidePolicy.Action.NONE,
        )
}
