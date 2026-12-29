package com.livetv.android.domain.vod.ui

/**
 * 搜索框文本变化是否需要取消在途搜索并回到 IDLE。
 *
 * 自动回填等静默设值不触发；用户修改文本时，即使视图尚在 FIRST_LOADING，
 * 也要立即退出加载态，避免页面停留在转圈状态。
 */
object VodSearchTextEditPolicy {
    fun shouldResetToIdle(
        suppressed: Boolean,
        view: VodSearchViewState,
        hasActiveSearch: Boolean,
    ): Boolean = !suppressed && (view != VodSearchViewState.IDLE || hasActiveSearch)
}
