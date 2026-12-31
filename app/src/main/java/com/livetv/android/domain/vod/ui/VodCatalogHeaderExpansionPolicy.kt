package com.livetv.android.domain.vod.ui

/**
 * 继续观看 Hero 异步从 GONE 切到 VISIBLE 时的 AppBar 展开策略。
 *
 * - 列表仍在顶部：必须展开，保证 Hero 从完整高度开始展示；
 * - 列表已滚离顶部但 AppBar 仍有残留折叠偏移：也要清除残留偏移，避免 Hero 卡半截；
 * - 列表已滚离顶部且 AppBar 处于正常折叠位：不强制 setExpanded，避免把用户拉回顶部。
 */
object VodCatalogHeaderExpansionPolicy {
    fun shouldExpandWhenHistoryShown(
        recyclerAtTop: Boolean,
        appBarHasNonZeroOffset: Boolean,
    ): Boolean = recyclerAtTop || appBarHasNonZeroOffset
}
