package com.livetv.android.ui.mobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 首页搜索入口显隐守卫：搜索只在影视页开放，直播页竖屏底栏与横屏顶栏均隐藏搜索按钮。
 */
class MobileHomeSearchEntryTest {

    private fun res(path: String): String =
        File("src/main/res/$path").also { assertTrue("缺少 $path", it.isFile) }.readText(Charsets.UTF_8)

    private fun source(relativePath: String): String =
        File("src/main/java/com/livetv/android/ui/mobile/$relativePath")
            .also { assertTrue("缺少 $relativePath", it.isFile) }
            .readText(Charsets.UTF_8)

    @Test
    fun `search button visibility follows active vod page in both orientations`() {
        val activity = source("MobileMainActivity.kt")
        assertTrue(activity.contains("private fun shouldShowSearchEntry(): Boolean ="))
        assertTrue(activity.contains("vodEnabled && currentHomePage == PAGE_VOD"))
        assertTrue(
            "竖屏底栏搜索按钮须按当前页显隐",
            activity.contains("binding.mobileDockSearch?.visibility =\n                if (shouldShowSearchEntry()) View.VISIBLE else View.GONE"),
        )
        assertTrue(
            "横屏与平板顶栏搜索按钮须按当前页显隐",
            activity.contains("binding.mobileSearch.visibility = if (shouldShowSearchEntry()) View.VISIBLE else View.GONE"),
        )
        assertTrue("直播态顶栏必须显式 GONE 搜索按钮", activity.contains("binding.mobileSearch.visibility = View.GONE"))
        assertTrue("关闭搜索态不得把焦点交给可能隐藏的搜索按钮", activity.contains("if (binding.mobileSearch.visibility == View.VISIBLE)"))
        val dockSync = activity.substringAfter("private fun syncPortraitDock(")
        assertTrue(
            "w600dp 横屏无竖屏 Dock，顶栏搜索显隐必须在 Dock 判空前同步",
            dockSync.substringBefore("?: return").contains("binding.mobileSearch.visibility = if (shouldShowSearchEntry())"),
        )
    }

    @Test
    fun `live page keeps no inline search state across rotation or tab switch`() {
        val activity = source("MobileMainActivity.kt")
        assertTrue(activity.contains("isSearchMode = false"))
        assertTrue(activity.contains("searchQuery = \"\""))
        assertFalse("旋转重建不得恢复内联搜台输入态", activity.contains("private fun restoreSearchUi()"))
        assertFalse("直播页不得再打开内联搜台输入", activity.contains("private fun openSearchMode()"))
        val clickBlock = activity
            .substringAfter("private fun setupSearchActions()")
            .substringBefore("binding.btnSearchClear")
        assertTrue("影视搜索链路必须保留", clickBlock.contains("startActivity(VodSearchActivity.createIntent(this))"))
        assertFalse("直播页不得再打开内联搜台输入", clickBlock.contains("openSearchMode()"))
        assertTrue(activity.contains("if (isSearchMode) closeSearchMode(restoreFocusToSearchButton = false)"))
    }

    @Test
    fun `portrait right dock shrinks to one circular settings button on live page`() {
        val portrait = res("layout/activity_mobile_main.xml")
        val leftPill = portrait
            .substringAfter("@+id/mobile_dock_mode_pill")
            .substringBefore("@+id/mobile_dock_live_label")
        val rightPill = portrait
            .substringAfter("@+id/mobile_dock_actions_pill")
            .substringBefore("@+id/mobile_dock_search")
        assertTrue(rightPill.contains("android:layout_width=\"wrap_content\""))
        assertTrue(rightPill.contains("android:layout_height=\"@dimen/vod_portrait_dock_height\""))
        assertTrue(leftPill.contains("android:layout_height=\"@dimen/vod_portrait_dock_height\""))
        assertFalse("右岛不得放占位 Space", rightPill.contains("<Space"))
        val search = Regex("""<ImageView[^>]*@\+id/mobile_dock_search[^>]*/>""").find(portrait)!!.value
        val settings = Regex("""<ImageView[^>]*@\+id/mobile_dock_settings[^>]*/>""").find(portrait)!!.value
        assertTrue(search.contains("@drawable/bg_home_icon_button"))
        assertTrue(settings.contains("@drawable/bg_home_icon_button"))
        assertTrue(settings.contains("@drawable/ic_home_settings"))
    }

    @Test
    fun `landscape top bar hides search without breaking refresh focus chain`() {
        listOf(
            "layout/activity_mobile_main.xml",
            "layout-w600dp/activity_mobile_main.xml",
        ).forEach { path ->
            val xml = res(path)
            assertTrue("$path 搜索按钮应排在刷新与设置之前", xml.indexOf("@+id/mobile_search") < xml.indexOf("@+id/mobile_refresh"))
            assertTrue("$path 刷新按钮应排在设置之前", xml.indexOf("@+id/mobile_refresh") < xml.indexOf("@+id/mobile_settings"))
            val refresh = Regex("""<ImageView[^>]*@\+id/mobile_refresh[^>]*/>""").find(xml)!!.value
            val settings = Regex("""<ImageView[^>]*@\+id/mobile_settings[^>]*/>""").find(xml)!!.value
            assertTrue("$path 刷新应为圆形图标按钮", refresh.contains("@drawable/bg_home_icon_button"))
            assertTrue("$path 设置应为圆形图标按钮", settings.contains("@drawable/bg_home_icon_button"))
            assertFalse(
                "$path 不得存在指向搜索按钮的显式焦点链",
                Regex("""nextFocus\w+="\+id/mobile_search"""").containsMatchIn(xml),
            )
        }
        val rail = source("MobileCategoryRailAdapter.kt")
        assertTrue("横向分类胶囊向上焦点应直达刷新按钮", rail.contains("root.nextFocusUpId = R.id.mobile_refresh"))
        assertFalse(rail.contains("R.id.mobile_search"))
    }

    @Test
    fun `landscape header uses compact dual segment pill with divider and direct tab clicks`() {
        val wide = res("layout-w600dp/activity_mobile_main.xml")
        val pill = wide
            .substringAfter("@+id/mobile_mode_switch_pill")
            .substringBefore("@+id/mobile_mode_divider")
        assertTrue("横屏一级胶囊高度须对齐 48dp 分类与圆形按钮", pill.contains("android:layout_height=\"@dimen/mobile_home_touch_target_min\""))
        assertTrue("横屏一级胶囊须使用深灰轨道", pill.contains("@drawable/bg_home_mode_track"))
        assertTrue("横屏一级胶囊须保留浅灰内嵌滑块", pill.contains("@+id/mobile_mode_switch_slider") && pill.contains("@drawable/bg_home_mode_slider"))
        assertTrue("横屏一级胶囊须包含直播与影视双段", pill.contains("@+id/mobile_mode_switch_label") && pill.contains("@+id/mobile_mode_switch_vod_label"))
        assertTrue("双段宽度均为 56dp", pill.contains("android:layout_width=\"56dp\""))
        val divider = wide
            .substringAfter("@+id/mobile_mode_divider")
            .substringBefore("android:visibility=\"gone\"")
        assertTrue("分隔线宽 1dp 高 16dp", divider.contains("android:layout_width=\"1dp\"") && divider.contains("android:layout_height=\"16dp\""))
        assertTrue("分隔线使用低透明度白", divider.contains("@color/cb_drawer_glass_edge"))
        assertTrue(
            "分隔线须位于一级胶囊与二级分类槽之间",
            wide.indexOf("@+id/mobile_mode_switch_pill") < wide.indexOf("@+id/mobile_mode_divider") &&
                wide.indexOf("@+id/mobile_mode_divider") < wide.indexOf("@+id/hsv_home_live_subtabs"),
        )
        val activity = source("MobileMainActivity.kt")
        val setup = activity.substringAfter("private fun setupVodEntry()").substringBefore("private fun switchHomePage(")
        assertTrue("直播段点击直达直播页", setup.contains("binding.mobileModeSwitchLabel.setOnClickListener") && setup.contains("switchHomePage(PAGE_LIVE)"))
        assertTrue("影视段点击直达影视页", setup.contains("binding.mobileModeSwitchVodLabel?.setOnClickListener") && setup.contains("switchHomePage(PAGE_VOD)"))
    }
}
