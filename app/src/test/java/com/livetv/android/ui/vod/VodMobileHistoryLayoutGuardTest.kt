package com.livetv.android.ui.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 锁定手机端影视布局新的标准 AppBar + ScrollingViewBehavior 结构：
 * Hero/Tab 是 AppBar 内全局唯一结构，列表通过 Behavior 衔接，不再手算 paddingTop。
 */
class VodMobileHistoryLayoutGuardTest {

    private fun read(path: String): String {
        val file = File(path)
        assertTrue("缺少文件：$path", file.isFile)
        return file.readText(Charsets.UTF_8)
    }

    @Test
    fun `mobile vod layout uses appbar scrolling behavior with global continue and tabs`() {
        val layout = read("src/main/res/layout/view_mobile_vod_catalog_pane.xml")
        assertTrue(layout.contains("androidx.coordinatorlayout.widget.CoordinatorLayout"))
        assertTrue(layout.contains("com.google.android.material.appbar.AppBarLayout"))
        assertTrue(layout.contains("android:id=\"@+id/vodCategoryPager\""))
        assertTrue(
            "分类 ViewPager2 必须绑定 appbar_scrolling_view_behavior",
            layout.contains("app:layout_behavior=\"@string/appbar_scrolling_view_behavior\""),
        )
        assertTrue(layout.contains("android:id=\"@+id/vodContinueContainer\""))
        assertTrue(layout.contains("android:id=\"@+id/vodCategoryScroll\""))
        assertTrue(layout.contains("android:id=\"@+id/vodAppBar\""))
        assertTrue(layout.contains("android:id=\"@+id/vodStatusBarMask\""))
        assertTrue(layout.contains("android:id=\"@+id/vodCategoryIndicator\""))
        assertTrue(
            "继续观看区必须是可滚出的全局 AppBar 子项",
            layout.contains("app:layout_scrollFlags=\"scroll\""),
        )
        assertFalse("不得再使用旧 exitUntilCollapsed 折叠配置", layout.contains("exitUntilCollapsed"))
        assertEquals(
            "只有继续观看区设置 scroll flag，Tab 行不得滚动",
            1,
            layout.split("layout_scrollFlags").size - 1,
        )
        assertFalse("旧悬浮遮罩不得再覆盖海报", layout.contains("@drawable/bg_mobile_vod_top_scrim"))
        val appBarIndex = layout.indexOf("android:id=\"@+id/vodAppBar\"")
        val continueIndex = layout.indexOf("android:id=\"@+id/vodContinueContainer\"")
        val categoryIndex = layout.indexOf("android:id=\"@+id/vodCategoryScroll\"")
        assertTrue("继续观看区必须位于全局 vodAppBar 内", continueIndex > appBarIndex)
        assertTrue("Tab 行必须位于全局 vodAppBar 内", categoryIndex > appBarIndex)
        assertTrue(
            "Tab 行应位于继续观看区之后",
            categoryIndex > continueIndex,
        )
        assertTrue(
            "Header 默认隐藏，等待历史异步到达",
            Regex("""android:id="@\+id/vodContinueContainer"[\s\S]*?android:visibility="gone"""")
                .containsMatchIn(layout),
        )
        val page = read("src/main/res/layout/item_vod_catalog_page.xml")
        assertTrue("列表顶部间距必须是固定常量", page.contains("android:paddingTop=\"8dp\""))
    }

    @Test
    fun `controller has no dynamic paddingTop or appbar offset synchronization`() {
        val controller = read("src/main/java/com/livetv/android/ui/vod/VodCatalogPaneController.kt")
        assertFalse(controller.contains("appBarCollapsePx"))
        assertFalse(controller.contains("lastAppBarOffset"))
        assertFalse(controller.contains("mobileRecyclerTopPadding("))
        assertFalse(controller.contains("updateRecyclerTopPaddings("))
        assertFalse(controller.contains("listTopPaddingPx"))
        assertFalse(controller.contains("setupAppBarDragLock"))
        assertFalse(controller.contains("VodCatalogScrollLockPolicy"))
        assertTrue(controller.contains("VodCatalogHeaderExpansionPolicy"))
        assertTrue(controller.contains("appBarLayout?.setExpanded(true, false)"))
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
    fun `mobile host gates continue watching by narrow width and uses hero carousel`() {
        val mobileActivity = read("src/main/java/com/livetv/android/ui/mobile/MobileMainActivity.kt")
        assertTrue(mobileActivity.contains("ViewMobileVodCatalogPaneBinding"))
        assertTrue(
            mobileActivity.contains(
                "enableContinueWatching = resources.configuration.smallestScreenWidthDp < 600",
            ),
        )
        assertFalse(mobileActivity.contains("enableContinueWatching = true"))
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
        assertTrue(controller.contains("VodContinueHeroAdapter"))
        assertTrue(controller.contains("CarouselLayoutManager"))
        assertTrue(controller.contains("HeroCarouselStrategy"))
        assertTrue(controller.contains("CarouselSnapHelper"))
        assertFalse(controller.contains("VodContinueWatchingAdapter("))
    }

    @Test
    fun `mobile continue hero card uses mask-aware material carousel layout`() {
        val card = read("src/main/res/layout/item_vod_continue_hero_card.xml")
        assertTrue(card.contains("com.google.android.material.carousel.MaskableFrameLayout"))
        assertTrue(card.contains("app:shapeAppearance=\"@style/ShapeAppearanceLiveTvVodContinueHero\""))
        assertTrue(card.contains("android:id=\"@+id/vodHeroBackdrop\""))
        assertTrue(card.contains("android:id=\"@+id/vodHeroContentOverlay\""))
        assertTrue(card.contains("android:id=\"@+id/vodHeroTitleLogo\""))
        assertTrue(card.contains("android:id=\"@+id/vodHeroFallbackPoster\""))
        assertTrue(card.contains("@dimen/vod_continue_hero_title_text_size"))
        assertTrue(card.contains("@dimen/vod_continue_hero_meta_text_size"))
        assertTrue(card.contains("@dimen/vod_continue_hero_logo_max_height"))
        assertTrue(card.contains("@dimen/vod_continue_hero_content_padding_end"))

        val adapter = read("src/main/java/com/livetv/android/ui/vod/VodContinueHeroAdapter.kt")
        assertTrue(adapter.contains("setContentPaddingForPoster("))
        assertTrue(adapter.contains("vod_continue_hero_content_padding_end_with_poster"))
    }
}
