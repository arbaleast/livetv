package com.livetv.android.ui.vod

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 继续观看 Hero 的 AppBar/手势守卫：
 * - 使用标准 AppBarLayout 直接拖拽，不再禁用 canDrag；
 * - 不保留旧的纵向 nested-scroll relay；
 * - Hero 显隐不再触发列表 paddingTop 同步。
 */
class VodContinueWatchingScrollGuardTest {

    private fun read(path: String): String {
        val file = File(path)
        assertTrue("缺少文件：$path", file.isFile)
        return file.readText(Charsets.UTF_8)
    }

    @Test
    fun `appbar uses standard drag and has no padding sync path`() {
        val controller = read("src/main/java/com/livetv/android/ui/vod/VodCatalogPaneController.kt")
        assertFalse(controller.contains("setupAppBarDragLock"))
        assertFalse(controller.contains("setDragCallback("))
        assertFalse(controller.contains("APP_BAR_DIRECT_DRAG_ALLOWED"))
        assertFalse(controller.contains("appBarCollapsePx"))
        assertFalse(controller.contains("lastAppBarOffset"))
        assertFalse(controller.contains("updateRecyclerTopPaddings("))
        assertFalse(controller.contains("mobileRecyclerTopPadding("))
        assertFalse(controller.contains("dispatchNestedPreScroll("))
        assertFalse(controller.contains("startNestedScroll("))
        assertFalse(controller.contains("recycler.scrollBy(0, remaining)"))
        assertTrue(controller.contains("setupAppBarHeaderSync()"))
        assertTrue(controller.contains("VodCatalogHeaderExpansionPolicy"))
    }

    @Test
    fun `continue recycler no longer consumes vertical drag for relay`() {
        val recycler = read("src/main/java/com/livetv/android/ui/vod/ContinueWatchingRecyclerView.kt")
        assertTrue(recycler.contains("class ContinueWatchingRecyclerView"))
        assertFalse(recycler.contains("onVerticalDrag"))
        assertFalse(recycler.contains("onVerticalDragStart"))
        assertFalse(recycler.contains("onVerticalDragEnd"))
        assertFalse(recycler.contains("dispatchTouchEvent"))
        assertFalse(recycler.contains("onInterceptTouchEvent"))
        assertFalse(recycler.contains("onTouchEvent"))
    }

    @Test
    fun `history visibility expansion policy is wired`() {
        val controller = read("src/main/java/com/livetv/android/ui/vod/VodCatalogPaneController.kt")
        assertTrue(controller.contains("maybeExpandAppBarForHistory()"))
        assertTrue(controller.contains("appBarLayout?.setExpanded(true, false)"))
    }
}
