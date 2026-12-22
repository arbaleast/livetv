package com.livetv.android.ui.vod

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 多站 UI 静态守卫：入口、聚合、六态详情、L3 选线模式与零新增依赖。纯 JVM 读源码。 */
class VodMultiSiteUiGuardTest {

    private fun read(path: String) = File(path).readText(Charsets.UTF_8)

    @Test
    fun `vod entry gates consume enabled sites instead of single valid profile`() {
        listOf(
            "src/main/java/com/livetv/android/ui/mobile/MobileMainActivity.kt",
            "src/main/java/com/livetv/android/ui/MainBrowseFragment.kt",
            "src/main/java/com/livetv/android/ui/vod/VodCatalogActivity.kt",
        ).forEach { path ->
            val text = read(path)
            assertTrue("$path 必须读取 enabledSiteKeys", text.contains("VodHostWiring.enabledSiteKeys()"))
            assertFalse("$path 不得再按单站 profile 门禁", text.contains("VodHostWiring.hasValidatedProfile()"))
        }
    }

    @Test
    fun `catalog pane has no hardcoded single site and obeys paging capability`() {
        val pane = read("src/main/java/com/livetv/android/ui/vod/VodCatalogPaneController.kt")
        assertFalse(pane.contains("XingfanSiteProfile"))
        assertTrue(pane.contains("VodHostWiring.primaryCatalogSiteKey()"))
        assertTrue(pane.contains("capabilities?.paging"))
        val activity = read("src/main/java/com/livetv/android/ui/mobile/MobileMainActivity.kt")
        assertTrue(activity.contains("override fun onPageSelected(position: Int)"))
        assertTrue(activity.contains("PAGE_VOD"))
    }

    @Test
    fun `cross site search only queries capable sites and never auto plays ambiguous works`() {
        val search = read("src/main/java/com/livetv/android/ui/vod/VodSearchActivity.kt")
        assertTrue(search.contains("VodHostWiring.searchSiteKeys()"))
        assertTrue(search.contains("VodMultiSiteUiPolicy.mergeSearchWorks"))
        assertFalse(search.contains("VodHostWiring.catalogLoader.searchPage("))
        val policy = read("src/main/java/com/livetv/android/domain/vod/ui/VodMultiSiteUiPolicy.kt")
        assertTrue(policy.contains("capabilities.search"))
        assertTrue(policy.contains("EXACT_MATCH"))
        assertTrue(policy.contains("AMBIGUOUS"))
    }

    @Test
    fun `detail view consumes six state sources and hides site names`() {
        val detail = read("src/main/java/com/livetv/android/ui/vod/VodDetailActivity.kt")
        assertTrue(detail.contains("VodDetailUiReducer.sourcesView("))
        assertTrue(detail.contains("canPlayImmediately"))
        assertTrue(detail.contains("该来源已下线"))
        assertFalse(detail.contains("detail.sourceNames"))
        assertFalse(detail.contains("VodDetailUiReducer.visibleEpisodes("))
        assertFalse(detail.contains("VodSiteProfile.SITE_KEY"))
    }

    @Test
    fun `disabled site detail intent and loader degrade without throwing or requesting`() {
        val detail = read("src/main/java/com/livetv/android/ui/vod/VodDetailActivity.kt")
        assertFalse(detail.contains("checkNotNull(VodHostWiring.catalogLoader"))
        assertTrue(detail.contains("getStringExtra(EXTRA_SITE_KEY)"))
        assertTrue(detail.contains("EXTRA_SITE_KEY = \"siteKey\""))
        assertTrue(detail.contains("VodHostWiring.catalogLoader(requestedSiteKey) == null"))
        val loaderGuard = detail.substringAfter("private fun loadDetail").substringBefore("loadJob = lifecycleScope.launch")
        assertTrue(loaderGuard.contains("val loader = VodHostWiring.catalogLoader(work.siteKey)"))
        assertTrue(loaderGuard.contains("if (loader == null)"))
        assertTrue(loaderGuard.contains("showHint(\"该来源已下线\")"))
        assertTrue(loaderGuard.contains("return"))
    }

    @Test
    fun `player exposes automatic mode label and manual line takeover without persistent line wall`() {
        val chrome = read("src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt")
        assertTrue(chrome.contains("fun onVodModeClick()"))
        assertTrue(chrome.contains("fun setVodModeLabel(label: String)"))
        assertTrue(chrome.contains("binding.chromeVodMode"))
        val player = read("src/main/java/com/livetv/android/ui/vod/VodPlayerActivity.kt")
        assertTrue(player.contains("override fun onVodModeClick()"))
        assertTrue(player.contains("player_vod_mode_auto_quality"))
        assertTrue(player.contains("sourceModeAuto = true"))
        assertFalse(player.contains("activeDrawerTab = VodDrawerTab.LINES"))
    }

    @Test
    fun `mobile pager only attaches vod pane on page selected`() {
        val activity = read("src/main/java/com/livetv/android/ui/mobile/MobileMainActivity.kt")
        val scrolled = activity.substringAfter("override fun onPageScrolled").substringBefore("override fun onPageSelected")
        assertFalse("onPageScrolled 不得提前挂载 VOD 页", scrolled.contains("ensureVodPaneAttached()"))
        val selected = activity.substringAfter("override fun onPageSelected").substringBefore("override fun onPageScrollStateChanged")
        assertTrue("onPageSelected 必须挂载 VOD 页", selected.contains("ensureVodPaneAttached()"))
    }

    @Test
    fun `tv vod player shares mobile chrome and exposes l3 mode control`() {
        val tvLayout = read("src/main/res/layout/activity_vod_player.xml")
        assertTrue("TV VOD 布局复用手机 chrome", tvLayout.contains("view_mobile_player_chrome"))
        val chrome = read("src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt")
        assertTrue(chrome.contains("chromeVodMode"))
        assertTrue(chrome.contains("setVodModeLabel(label: String)"))
        assertTrue(chrome.contains("onVodModeClick()"))
        val strings = read("src/main/res/values/strings.xml")
        assertTrue(strings.contains("player_vod_mode_auto_quality"))
        assertTrue(strings.contains("player_vod_mode_manual"))
        val player = read("src/main/java/com/livetv/android/ui/vod/VodPlayerActivity.kt")
        assertTrue(player.contains("R.string.player_vod_mode_auto_quality"))
        assertTrue(player.contains("R.string.player_vod_mode_manual"))
    }

    @Test
    fun `no viewpager2 no parse endpoint and no frozen docs edit in generated sources`() {
        assertFalse(read("build.gradle.kts").contains("ViewPager2"))
        val vodSources = File("src/main/java/com/livetv/android")
            .walkTopDown()
            .filter { it.extension == "kt" }
            .map { it.readText(Charsets.UTF_8) }
        assertFalse(vodSources.any { it.contains("api.php?type=parse") })
    }
}
