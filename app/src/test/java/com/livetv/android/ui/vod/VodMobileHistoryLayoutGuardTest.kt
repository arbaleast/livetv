package com.livetv.android.ui.vod

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 锁定移动端影视历史布局与 TV / 独立页的边界：
 * 手机端继续观看使用独立 AppBarLayout 布局，TV 共享布局不承受历史模块。
 */
class VodMobileHistoryLayoutGuardTest {

    private fun read(path: String): String {
        val file = File(path)
        assertTrue("缺少文件：$path", file.isFile)
        return file.readText(Charsets.UTF_8)
    }

    @Test
    fun `mobile vod layout hosts scroll collapsing continue row and sticky category bar`() {
        val layout = read("src/main/res/layout/view_mobile_vod_catalog_pane.xml")
        assertTrue(layout.contains("androidx.coordinatorlayout.widget.CoordinatorLayout"))
        assertTrue(layout.contains("com.google.android.material.appbar.AppBarLayout"))
        assertTrue(layout.contains("android:id=\"@+id/vodContinueContainer\""))
        assertTrue(layout.contains("app:layout_scrollFlags=\"scroll|exitUntilCollapsed\""))
        assertTrue(layout.contains("android:id=\"@+id/vodCategoryPager\""))
        // 方案 B：分类页全出血铺满至屏幕顶端，不再由 ScrollingViewBehavior 压到顶栏下方。
        assertFalse(layout.contains("appbar_scrolling_view_behavior"))
        assertTrue(layout.contains("android:id=\"@+id/vodStatusBarMask\""))
        assertTrue(layout.contains("android:id=\"@+id/vodCategoryIndicator\""))
        assertTrue(layout.contains("@drawable/bg_mobile_vod_top_scrim"))
        assertTrue(layout.contains("@dimen/mobile_home_grid_content_edge"))
        assertTrue(
            "继续观看无记录时必须默认 GONE",
            Regex("""android:id="@\+id/vodContinueContainer"[\s\S]*?android:visibility="gone"""")
                .containsMatchIn(layout),
        )
        val pagerIndex = layout.indexOf("android:id=\"@+id/vodCategoryPager\"")
        val scrimIndex = layout.indexOf("android:id=\"@+id/vodPaneTopScrim\"")
        val appBarIndex = layout.indexOf("android:id=\"@+id/vodAppBar\"")
        assertTrue("图层顺序：海报网格 → 顶部渐隐遮罩 → 文字 Tab 容器", pagerIndex in 0 until scrimIndex)
        assertTrue("顶部渐隐遮罩必须压在 Tab 容器之下", scrimIndex in 0 until appBarIndex)
    }

    @Test
    fun `mobile vod tab item uses text tokens without capsule background`() {
        val tab = read("src/main/res/layout/item_mobile_vod_tab.xml")
        assertTrue(tab.contains("@dimen/mobile_vod_top_tab_text_size"))
        assertTrue(tab.contains("@dimen/mobile_vod_top_tab_touch_height"))
        assertTrue(tab.contains("@color/color_mobile_vod_top_tab_text"))
        assertFalse("极简文字 Tab 不得复用胶囊背景", tab.contains("bg_cb_category_chip"))
        assertFalse("极简文字 Tab 不得复用分类胶囊布局", tab.contains("item_vod_chip"))
    }

    @Test
    fun `shared tv layout keeps no mobile continue watching dependency`() {
        val shared = read("src/main/res/layout/view_vod_catalog_pane.xml")
        assertFalse(shared.contains("vodContinueContainer"))
        assertFalse(shared.contains("AppBarLayout"))
        assertFalse(shared.contains("layout_scrollFlags"))
        assertFalse(shared.contains("CoordinatorLayout"))
        assertTrue(shared.contains("vodCategoryScroll"))
        assertTrue(shared.contains("vodCategoryPager"))
    }

    @Test
    fun `mobile host opts into continue watching while standalone vod keeps default off`() {
        val mobileActivity = read("src/main/java/com/livetv/android/ui/mobile/MobileMainActivity.kt")
        assertTrue(mobileActivity.contains("ViewMobileVodCatalogPaneBinding"))
        assertTrue(mobileActivity.contains("enableContinueWatching = true"))
        assertFalse(mobileActivity.contains("ViewVodCatalogPaneBinding.inflate"))

        val standalone = read("src/main/java/com/livetv/android/ui/vod/VodCatalogActivity.kt")
        assertTrue(standalone.contains("SharedVodCatalogPaneViews"))
        assertFalse(standalone.contains("enableContinueWatching = true"))

        val controller = read("src/main/java/com/livetv/android/ui/vod/VodCatalogPaneController.kt")
        assertTrue(
            controller.contains(
                "enableContinueWatching && inlineCategoryBarVisible && continueHistoryVisible",
            ),
        )
    }
}
