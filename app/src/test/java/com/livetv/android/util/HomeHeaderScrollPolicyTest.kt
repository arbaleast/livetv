package com.livetv.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * L1 沉浸式导航（方案 A）顶栏滚动收起/保底状态机与手势归属静态契约纯 JVM 单测。
 */
class HomeHeaderScrollPolicyTest {

    @Test
    fun `downward scroll collapses header and upward scroll immediately restores it`() {
        val scrollable = HomeHeaderScrollPolicy.LockContext(
            isEmptyOrLoadingOrError = false,
            canScrollVertically = true,
            isSearchMode = false,
        )
        assertFalse(HomeHeaderScrollPolicy.isHeaderLockedVisible(scrollable))

        // 未达阈值不收起
        val step1 = HomeHeaderScrollPolicy.onScroll(0, dy = 12, headerHidden = false, thresholdPx = 24, lockContext = scrollable)
        assertEquals(HeaderAutoHidePolicy.Action.NONE, step1.action)
        assertEquals(12, step1.accumulatedDy)

        // 达到阈值触发收起
        val step2 = HomeHeaderScrollPolicy.onScroll(step1.accumulatedDy, dy = 16, headerHidden = false, thresholdPx = 24, lockContext = scrollable)
        assertEquals(HeaderAutoHidePolicy.Action.HIDE, step2.action)
        assertEquals(0, step2.accumulatedDy)

        // 收起态继续向下滚清零累加器，随后轻向上滑立即浮现
        val keepDown = HomeHeaderScrollPolicy.onScroll(0, dy = 500, headerHidden = true, thresholdPx = 24, lockContext = scrollable)
        assertEquals(HeaderAutoHidePolicy.Action.NONE, keepDown.action)
        assertEquals(0, keepDown.accumulatedDy)

        val up = HomeHeaderScrollPolicy.onScroll(keepDown.accumulatedDy, dy = -28, headerHidden = true, thresholdPx = 24, lockContext = scrollable)
        assertEquals(HeaderAutoHidePolicy.Action.SHOW, up.action)
        assertEquals(0, up.accumulatedDy)
    }

    @Test
    fun `empty loading error or non scrollable state forces header visible and locks out hide`() {
        val emptyOrError = HomeHeaderScrollPolicy.LockContext(
            isEmptyOrLoadingOrError = true,
            canScrollVertically = true,
        )
        assertTrue(HomeHeaderScrollPolicy.isHeaderLockedVisible(emptyOrError))
        val forcedShow = HomeHeaderScrollPolicy.onScroll(0, dy = 100, headerHidden = true, thresholdPx = 24, lockContext = emptyOrError)
        assertEquals(HeaderAutoHidePolicy.Action.SHOW, forcedShow.action)
        val stayVisible = HomeHeaderScrollPolicy.onScroll(0, dy = 100, headerHidden = false, thresholdPx = 24, lockContext = emptyOrError)
        assertEquals(HeaderAutoHidePolicy.Action.NONE, stayVisible.action)

        val shortContent = HomeHeaderScrollPolicy.LockContext(
            isEmptyOrLoadingOrError = false,
            canScrollVertically = false,
        )
        assertTrue(HomeHeaderScrollPolicy.isHeaderLockedVisible(shortContent))
        assertEquals(
            HeaderAutoHidePolicy.Action.NONE,
            HomeHeaderScrollPolicy.onScroll(0, dy = 200, headerHidden = false, thresholdPx = 24, lockContext = shortContent).action,
        )
    }

    @Test
    fun `switching category or top mode resets scroll accumulator and expands hidden header`() {
        val fromHidden = HomeHeaderScrollPolicy.onCategoryOrPageChanged(headerHidden = true)
        assertEquals(HeaderAutoHidePolicy.Action.SHOW, fromHidden.action)
        assertEquals(0, fromHidden.accumulatedDy)

        val fromVisible = HomeHeaderScrollPolicy.onCategoryOrPageChanged(headerHidden = false)
        assertEquals(HeaderAutoHidePolicy.Action.NONE, fromVisible.action)
        assertEquals(0, fromVisible.accumulatedDy)
    }

    @Test
    fun `outer home pager disables user swipe while inner vod category pager enables swipe and landscape merged header`() {
        val mainActivity = File("src/main/java/com/livetv/android/ui/mobile/MobileMainActivity.kt").readText(Charsets.UTF_8)
        assertTrue(mainActivity.contains("binding.homePager.isUserInputEnabled = false"))
        assertTrue(mainActivity.contains("syncLandscapeHeaderCategories()"))
        assertTrue(mainActivity.contains("HomeHeaderScrollPolicy.onScroll"))

        val paneController = File("src/main/java/com/livetv/android/ui/vod/VodCatalogPaneController.kt").readText(Charsets.UTF_8)
        assertTrue(paneController.contains("binding.vodCategoryPager"))
        assertTrue(paneController.contains("androidx.viewpager2.widget.ViewPager2"))
        assertTrue(paneController.contains("fun setInlineCategoryBarVisible("))

        listOf(
            "src/main/res/layout/activity_mobile_main.xml",
            "src/main/res/layout-w600dp/activity_mobile_main.xml",
        ).forEach { path ->
            val xml = File(path).readText(Charsets.UTF_8)
            assertTrue("$path 必须包含横屏合并分类槽位", xml.contains("@+id/hsv_home_vod_subtabs"))
            val block = xml.substringAfter("@+id/hsv_home_vod_subtabs").substringBefore(">")
            assertTrue("$path 横屏合并分类槽位默认必须 gone", block.contains("android:visibility=\"gone\""))
            assertTrue("$path 必须包含横屏直播分类槽位", xml.contains("@+id/hsv_home_live_subtabs"))
            val liveBlock = xml.substringAfter("@+id/hsv_home_live_subtabs").substringBefore(">")
            assertTrue("$path 横屏直播分类槽位默认必须 gone", liveBlock.contains("android:visibility=\"gone\""))
        }
    }
}
