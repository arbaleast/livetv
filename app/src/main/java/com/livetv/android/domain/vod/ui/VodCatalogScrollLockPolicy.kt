package com.livetv.android.domain.vod.ui

/**
 * 手机影视页继续观看横幅与海报墙的滚动锁步规则。
 *
 * 横幅自身不允许被 AppBarLayout.Behavior 直接拖拽；纵向手势只通过海报 RecyclerView 的
 * 嵌套滚动驱动。向上推先让 AppBar 预滚动收拢，向下拉则先滚海报墙、回顶后再展开 AppBar，
 * 避免横幅在列表未同步让位前盖住海报。
 */
object VodCatalogScrollLockPolicy {
    /** AppBarLayout 禁止脱离海报列表直接响应触摸拖拽。 */
    const val APP_BAR_DIRECT_DRAG_ALLOWED: Boolean = false

    /** 手指上推（dy > 0）时先由 AppBar 预滚动消费，列表随后滚动。 */
    fun preScrollAppBarFirst(dy: Int): Boolean = dy > 0
}
