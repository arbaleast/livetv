package com.livetv.android.ui.vod

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 继续观看横幅纵向手势的静态守卫：
 * - AppBarLayout.Behavior 不得绕过海报列表直接拖拽；
 * - 横幅纵向接力必须通过海报 RecyclerView 的嵌套滚动完成，并保留锁步预滚动方向规则。
 */
class VodContinueWatchingScrollGuardTest {

    private fun read(path: String): String {
        val file = File(path)
        assertTrue("缺少文件：$path", file.isFile)
        return file.readText(Charsets.UTF_8)
    }

    @Test
    fun `appbar direct drag is disabled and banner relay uses nested scrolling`() {
        val controller = read("src/main/java/com/livetv/android/ui/vod/VodCatalogPaneController.kt")
        assertTrue(controller.contains("setupAppBarDragLock()"))
        assertTrue(controller.contains("setDragCallback("))
        assertTrue(controller.contains("VodCatalogScrollLockPolicy.APP_BAR_DIRECT_DRAG_ALLOWED"))
        assertTrue(controller.contains("override fun canDrag(appBarLayout: AppBarLayout): Boolean ="))
        assertTrue(controller.contains("startNestedScroll("))
        assertTrue(controller.contains("dispatchNestedPreScroll("))
        assertTrue(controller.contains("stopNestedScroll("))
        assertTrue(controller.contains("recycler.scrollBy(0, remaining)"))
        assertTrue(controller.contains("VodCatalogScrollLockPolicy.preScrollAppBarFirst(dy)"))

        val relay = controller.substringAfter("private fun setupContinueVerticalDragRelay")
            .substringBefore("private fun renderContinueWatching")
        assertTrue(relay.contains("onVerticalDragStart = ::beginContinueVerticalDrag"))
        assertTrue(relay.contains("onVerticalDrag = ::scrollCurrentPageBy"))
        assertTrue(relay.contains("onVerticalDragEnd = ::endContinueVerticalDrag"))

        val scroll = controller.substringAfter("private fun scrollCurrentPageBy(dy: Int)")
            .substringBefore("private fun renderContinueWatching")
        assertFalse(scroll.contains("setExpanded("))
        assertFalse(scroll.contains("setTopAndBottomOffset("))
    }

    @Test
    fun `continue recycler disallows parent intercept and signals drag lifecycle`() {
        val recycler = read("src/main/java/com/livetv/android/ui/vod/ContinueWatchingRecyclerView.kt")
        assertTrue(recycler.contains("onVerticalDragStart"))
        assertTrue(recycler.contains("onVerticalDragEnd"))
        assertTrue(recycler.contains("override fun onInterceptTouchEvent"))
        assertTrue(recycler.contains("override fun onTouchEvent"))
        // 必须只在父级禁止拦截，不能给 RecyclerView 自身设置 disallow，否则会跳过自身的横滑拦截。
        assertTrue(recycler.contains("parent?.requestDisallowInterceptTouchEvent(true)"))
        assertTrue(recycler.contains("parent?.requestDisallowInterceptTouchEvent(false)"))
    }
}
