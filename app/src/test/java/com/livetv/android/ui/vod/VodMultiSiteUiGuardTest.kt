package com.livetv.android.ui.vod

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 新架构点播 UI 纯净度静态守卫（纯 JVM 读源码）：
 * - L1/L1.5 入口由元数据三态驱动，发现与搜索走 `discoveryProvider`，零底层播放站直连/探测；
 * - L2 无多源胶囊、无 `UNVERIFIED` / `4K UHD` 静态标签，以 `VodSeason` 与双独立评分为准；
 * - L3 无多源选择器 / `VodDrawerTab.LINES` / `sourceModeAuto` / `providerIdOf`，
 *   「换一条」仅收纳在「更多」面板，播放协调收口至 `VodPlaybackCoordinator`。
 */
class VodMultiSiteUiGuardTest {

    private fun read(path: String) = File(path).readText(Charsets.UTF_8)

    @Test
    fun `vod entry gates are driven by metadata three-state instead of debug or single site profile`() {
        listOf(
            "src/main/java/com/livetv/android/ui/mobile/MobileMainActivity.kt",
            "src/main/java/com/livetv/android/ui/MainBrowseFragment.kt",
            "src/main/java/com/livetv/android/ui/vod/VodCatalogActivity.kt",
        ).forEach { path ->
            val text = read(path)
            assertTrue("$path 必须使用元数据三态入口门控", text.contains("VodHostWiring.resolveEntryState("))
            assertTrue("$path 必须判定 VodDiscoveryEntryState.HIDDEN_UNCONFIGURED", text.contains("VodDiscoveryEntryState.HIDDEN_UNCONFIGURED"))
            assertFalse("$path 不得再按单站 profile 门禁", text.contains("VodHostWiring.hasValidatedProfile()"))
            assertFalse("$path 不得使用 Debug 专属门禁常量", text.contains("DEBUG_ENTRY_OPT_IN"))
        }
    }

    @Test
    fun `l1 catalog and l15 search use discovery provider without site gate or playback site probing`() {
        val pane = read("src/main/java/com/livetv/android/ui/vod/VodCatalogPaneController.kt")
        assertTrue(pane.contains("VodHostWiring.discoveryProvider("))
        assertFalse(pane.contains("XingfanSiteProfile"))
        assertFalse(pane.contains("VodSiteGate"))
        assertFalse(pane.contains("catalogLoader("))

        val search = read("src/main/java/com/livetv/android/ui/vod/VodSearchActivity.kt")
        assertTrue(search.contains("VodHostWiring.discoveryProvider("))
        assertFalse(search.contains("VodHostWiring.searchSiteKeys()"))
        assertFalse(search.contains("catalogLoader("))
        assertFalse(search.contains("VodSiteGate"))

        val activity = read("src/main/java/com/livetv/android/ui/mobile/MobileMainActivity.kt")
        assertTrue(activity.contains("override fun onPageSelected(position: Int)"))
        assertTrue(activity.contains("PAGE_VOD"))
    }

    @Test
    fun `l2 detail removes multi source capsules unverified badges and renders seasons with dual ratings`() {
        val detail = read("src/main/java/com/livetv/android/ui/vod/VodDetailActivity.kt")
        val layout = read("src/main/res/layout/activity_vod_detail.xml")
        assertTrue(detail.contains("VodHostWiring.discoveryProvider("))
        assertTrue(detail.contains("vodSeasonTabs"))
        assertTrue(detail.contains("TMDB %.1f"))
        assertTrue(detail.contains("豆瓣 %.1f"))
        assertFalse("L2 不得保留多源胶囊", detail.contains("vodSourceTabs"))
        assertFalse("L2 布局不得保留多源胶囊", layout.contains("vodSourceTabs"))
        assertFalse("L2 不得展示来源待验证", detail.contains("来源待验证") || detail.contains("UNVERIFIED"))
        assertFalse("L2 不得展示静态 4K UHD 标签", detail.contains("4K UHD"))
        assertFalse("L2 不得直接调用 VodSiteGate 或播放站 catalogLoader", detail.contains("VodSiteGate") || detail.contains("catalogLoader("))
        assertFalse("L2 不得读取废弃 sourceNames", detail.contains("sourceNames"))
    }

    @Test
    fun `l3 player delegates to coordinator hides multi source selector and puts skip line in more panel`() {
        val chrome = read("src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt")
        assertTrue(chrome.contains("fun onSkipCurrentLine()"))
        assertTrue(chrome.contains("binding.chromeVodMode"))
        assertTrue(chrome.contains("fun setVodDrawerTitle("))
        assertTrue(
            "点播抽屉单模式分控，chromeDrawerVodTabsContainer 必须保持隐藏",
            chrome.contains("binding.chromeDrawerVodTabsContainer.visibility = View.GONE"),
        )
        assertFalse("Chrome 控制器不得依赖 domain/vod", chrome.contains("com.livetv.android.domain.vod"))
        assertFalse("Chrome 控制器不得保留旧 onVodModeClick", chrome.contains("onVodModeClick"))

        val player = read("src/main/java/com/livetv/android/ui/vod/VodPlayerActivity.kt")
        assertTrue("L3 必须委托 VodPlaybackCoordinator", player.contains("VodPlaybackCoordinator("))
        assertTrue("L3 必须响应更多面板中的选源线路", player.contains("override fun onSkipCurrentLine()"))
        assertTrue(player.contains("chrome.openVodDrawerOnTab(TAB_LINES)"))
        assertTrue(player.contains("coordinator.selectCandidate("))
        assertTrue(player.contains("chrome.setVodDrawerTitle(getString(R.string.vod_action_episodes))"))
        assertTrue(player.contains("chrome.setVodDrawerTitle(getString(R.string.player_vod_skip_line))"))
        assertFalse("L3 不得保留 VodDrawerTab.LINES", player.contains("VodDrawerTab.LINES"))
        assertFalse("L3 不得保留 sourceModeAuto", player.contains("sourceModeAuto"))
        assertFalse("L3 不得保留旧人工模式文案", player.contains("player_vod_mode_manual"))
        assertFalse("L3 不得保留数组下标退化 providerIdOf", player.contains("fun providerIdOf("))
        assertFalse("L3 不得直接调用 VodSiteGate", player.contains("VodSiteGate"))

        val coordinator = read("src/main/java/com/livetv/android/ui/vod/VodPlaybackCoordinator.kt")
        assertTrue(coordinator.contains("failoverController.skipCurrentCandidate("))
        assertTrue(coordinator.contains("selectEpisodeCandidates("))
        assertTrue(coordinator.contains("VodLocalLibraryStore"))

        val strings = read("src/main/res/values/strings.xml")
        assertTrue(strings.contains("<string name=\"player_vod_skip_line\">选源线路</string>"))
        assertFalse(strings.contains("player_vod_mode_manual"))
    }

    @Test
    fun `mobile pager only attaches vod pane on page selected`() {
        val activity = read("src/main/java/com/livetv/android/ui/mobile/MobileMainActivity.kt")
        val scrolled = activity.substringAfter("override fun onPageScrolled").substringBefore("override fun onPageSelected")
        assertFalse("onPageScrolled 不得提前挂载 VOD 页", scrolled.contains("ensureVodPaneAttached()"))
        val selected = activity.substringAfter("override fun onPageSelected").substringBefore("override fun onPageScrollStateChanged")
        assertTrue("onPageSelected 必须同步目标页", selected.contains("syncTargetPageEntry("))
        val targetEntry = activity.substringAfter("private fun syncTargetPageEntry")
            .substringBefore("private fun resolveInitialHomePage")
        assertTrue("目标页同步必须挂载 VOD 页", targetEntry.contains("ensureVodPaneAttached()"))
    }

    @Test
    fun `tv vod player shares mobile chrome and has no parse endpoint`() {
        val tvLayout = read("src/main/res/layout/activity_vod_player.xml")
        assertTrue("TV VOD 布局复用手机 chrome", tvLayout.contains("view_mobile_player_chrome"))
        assertTrue("首页分页迁移到 ViewPager2", read("build.gradle.kts").contains("androidx.viewpager2:viewpager2"))
        val vodSources = File("src/main/java/com/livetv/android")
            .walkTopDown()
            .filter { it.extension == "kt" }
            .map { it.readText(Charsets.UTF_8) }
        assertFalse(vodSources.any { it.contains("api.php?type=parse") })
    }
}
