package com.livetv.android.domain.vod.ui

/**
 * L1 列表渲染保护策略（纯 Kotlin，零 Android 依赖）。
 *
 * 内存快照因 TTL 过期被驱逐后，归约器会先给出 FIRST_LOADING（空 works）。
 * 若当前分类屏幕上已有渲染出的有效作品列表，必须原地保留列表与滚动位置，
 * 不得用空列表覆盖成全屏首屏加载态，待磁盘快照 / 网络结果返回后按 diff 回填。
 */
object VodCatalogRenderPolicy {

    fun shouldPreserveRenderedWorks(
        targetView: VodCatalogViewState,
        renderedWorkCount: Int,
    ): Boolean = targetView == VodCatalogViewState.FIRST_LOADING && renderedWorkCount > 0
}
