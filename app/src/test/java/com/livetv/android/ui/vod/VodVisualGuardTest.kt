package com.livetv.android.ui.vod

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * VOD Cinematic Broadcast 纯 JVM 静态视觉与布局守卫。
 *
 * 锁定 L1/L2/L3 布局、VOD 专属 Drawable/Color 与 `ui/vod/` 源码：
 * - 无硬编码十六进制色值与 sp 字号；
 * - 无蓝系 Token 与旧 `stage_bg` / `stage_surface` 灰块退化；
 * - 无跨端 `tv_*` Token 引用；
 * - 画布使用 `cb_canvas`，卡片与选集使用 `stage_radius_*` 圆角与 2:3 竖版比例；
 * - L2 详情返回回写规范标题与海报，单源时隐藏播放源区块。
 */
class VodVisualGuardTest {

    private fun readFile(path: String): String {
        val file = File(path)
        assertTrue("缺少文件：$path", file.isFile)
        return file.readText(Charsets.UTF_8)
    }

    private fun vodXmlFiles(): List<File> {
        val resRoot = File("src/main/res")
        assertTrue("缺少 res 目录", resRoot.isDirectory)
        return resRoot.walkTopDown()
            .filter { file ->
                file.isFile && file.extension == "xml" &&
                    !file.name.startsWith("ic_") &&
                    (file.name.contains("_vod_") || file.name.startsWith("vod_"))
            }
            .sortedBy { it.path }
            .toList()
    }

    private fun vodKotlinFiles(): List<File> {
        val dir = File("src/main/java/com/livetv/android/ui/vod")
        assertTrue("缺少 ui/vod 目录", dir.isDirectory)
        return dir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .toList()
    }

    @Test
    fun `all vod xml resources forbid hardcoded hex sp blue legacy gray and tv tokens`() {
        val files = vodXmlFiles()
        assertTrue("应存在 VOD XML 资源", files.size >= 10)
        for (file in files) {
            val text = file.readText(Charsets.UTF_8)
            assertFalse("${file.path} 存在硬编码十六进制色值", HEX_RE.containsMatchIn(text))
            assertFalse("${file.path} 存在硬编码 sp 字号", SP_ATTR_RE.containsMatchIn(text))
            FORBIDDEN_TOKENS.forEach { token ->
                assertFalse("${file.path} 禁止引用 $token", text.contains(token))
            }
            assertFalse("${file.path} 不得跨端引用 tv_* Token", TV_TOKEN_RE.containsMatchIn(text))
        }
    }

    @Test
    fun `all ui vod kotlin sources forbid hardcoded colors text sizes blue and tv tokens`() {
        val files = vodKotlinFiles()
        assertTrue("应存在 ui/vod Kotlin 源码", files.size >= 6)
        for (file in files) {
            val text = file.readText(Charsets.UTF_8)
            assertFalse("${file.path} 存在硬编码十六进制色值", HEX_RE.containsMatchIn(text))
            assertFalse("${file.path} 存在 Color.parseColor 硬编码", text.contains("Color.parseColor"))
            assertFalse("${file.path} 存在 setBackgroundColor 硬编码灰块", text.contains("setBackgroundColor("))
            assertFalse("${file.path} 存在 textSize 字面量硬编码", KOTLIN_TEXT_SIZE_RE.containsMatchIn(text))
            FORBIDDEN_KOTLIN_TOKENS.forEach { token ->
                assertFalse("${file.path} 禁止引用 $token", text.contains(token))
            }
        }
    }

    @Test
    fun `catalog search and detail layouts follow cinematic broadcast canvas radius and ratio spec`() {
        val catalogLayout = readFile("src/main/res/layout/activity_vod_catalog.xml")
        assertTrue("L1 根画布应使用 cb_canvas", catalogLayout.contains("@color/cb_canvas"))
        assertFalse("L1 作为一级并列页不应保留次级返回钮", catalogLayout.contains("vodCatalogBack"))
        assertTrue("L1 顶栏应与首页同构包含「直播 | 影视」标签", catalogLayout.contains("vodTabLive") && catalogLayout.contains("vodTabVod") && catalogLayout.contains("@drawable/bg_vod_tab_indicator"))
        assertTrue("L1 顶栏右侧应提供圆形暗玻璃搜索钮", catalogLayout.contains("vodCatalogSearch") && catalogLayout.contains("@drawable/bg_home_icon_button") && catalogLayout.contains("@drawable/ic_home_search"))
        assertTrue("L1 应包含顶部氛围融黑层", catalogLayout.contains("@drawable/bg_home_ambient_fade"))
        assertTrue("L1 独立目录页应复用 view_vod_catalog_pane", catalogLayout.contains("@layout/view_vod_catalog_pane"))

        val paneLayout = readFile("src/main/res/layout/view_vod_catalog_pane.xml")
        val pageLayout = readFile("src/main/res/layout/item_vod_catalog_page.xml")
        assertTrue("L1 分页视图应包含顶部轻量暗幕、分类栏与横向可滑分类分页器",
            paneLayout.contains("@drawable/bg_home_hero_top_scrim") &&
                paneLayout.contains("vodCategoryTabs") &&
                paneLayout.contains("vodCategoryPager") &&
                pageLayout.contains("vodWorkRecycler"))

        val searchLayout = readFile("src/main/res/layout/activity_vod_search.xml")
        assertTrue("L1.5 根画布应使用 cb_canvas", searchLayout.contains("@color/cb_canvas"))
        assertTrue("L1.5 应包含圆形返回钮与暗玻璃胶囊搜索框", searchLayout.contains("vodSearchBack") && searchLayout.contains("@drawable/bg_vod_search_pill"))
        assertTrue("L1.5 应包含搜索历史区与结果网格", searchLayout.contains("vodSearchHistorySection") && searchLayout.contains("vodSearchRecycler"))
        val searchPill = readFile("src/main/res/drawable/bg_vod_search_pill.xml")
        assertTrue("搜索胶囊应使用 cb_surface_regular、cb_drawer_glass_edge 与 stage_radius_pill",
            searchPill.contains("@color/cb_surface_regular") && searchPill.contains("@color/cb_drawer_glass_edge") && searchPill.contains("@dimen/stage_radius_pill"))

        val workItem = readFile("src/main/res/layout/item_vod_work.xml")
        assertTrue("L1 卡片应使用 2:3 竖版海报容器", workItem.contains("VodPosterFrameLayout"))
        assertFalse("L1 卡片不得写死固定高度 180dp", workItem.contains("180dp"))
        assertTrue("L1 卡片应分离弱化副信息与状态角标", workItem.contains("vodWorkBadge") && workItem.contains("vodWorkSubtitle"))

        val detailLayout = readFile("src/main/res/layout/activity_vod_detail.xml")
        assertTrue("L2 根画布应使用 cb_canvas", detailLayout.contains("@color/cb_canvas"))
        assertTrue("L2 应包含氛围融黑渐变", detailLayout.contains("@drawable/bg_home_ambient_fade"))
        assertTrue("L2 应使用 2:3 竖版海报分栏而非通栏横裁", detailLayout.contains("VodPosterFrameLayout"))
        assertTrue("L2 应有独立反色立即播放按钮", detailLayout.contains("vodDetailPlayPrimary") && detailLayout.contains("@drawable/bg_cb_inverse_button"))
        assertTrue("L2 分季区块默认隐藏防空白标题", detailLayout.contains("vodSeasonSection"))

        val episodeItem = readFile("src/main/res/layout/item_vod_episode.xml")
        assertTrue("L2 选集格应使用圆角暗玻璃背景", episodeItem.contains("@drawable/bg_vod_episode_cell"))
        val episodeDrawable = readFile("src/main/res/drawable/bg_vod_episode_cell.xml")
        assertTrue("选集格圆角应使用 stage_radius_sm", episodeDrawable.contains("@dimen/stage_radius_sm"))
        val posterCardDrawable = readFile("src/main/res/drawable/bg_vod_poster_card.xml")
        assertTrue("海报卡片圆角应使用 stage_radius_md", posterCardDrawable.contains("@dimen/stage_radius_md"))
    }

    @Test
    fun `detail activity writes back canonical title poster and hides single source section`() {
        val detailKt = readFile("src/main/java/com/livetv/android/ui/vod/VodDetailActivity.kt")
        assertTrue("L2 render 必须回写详情规范 title", detailKt.contains("detail.title"))
        assertTrue("L2 render 必须回写详情规范 posterUrl", detailKt.contains("detail.posterUrl"))
        assertTrue("L2 render 必须渲染元信息胶囊", detailKt.contains("detail.metaTags"))
        assertTrue("L2 单季时必须隐藏 vodSeasonSection", detailKt.contains("binding.vodSeasonSection.visibility = View.GONE"))
        assertTrue("L2 必须渲染 VodSeason 分季", detailKt.contains("seasons.forEach"))

        val paneKt = readFile("src/main/java/com/livetv/android/ui/vod/VodCatalogPaneController.kt")
        assertTrue("L1 手机竖屏应为 3 列网格", paneKt.contains("SPAN_COMPACT = 3"))
        assertTrue("L1 宽屏应为 5 列网格", paneKt.contains("SPAN_WIDE = 5"))
        assertTrue("L1 网格应附加均匀间距装饰器", paneKt.contains("VodGridSpacingDecoration"))
        assertTrue("L1 控制器应暴露刷新当前栏目能力", paneKt.contains("fun refreshCurrentCategory("))

        val catalogKt = readFile("src/main/java/com/livetv/android/ui/vod/VodCatalogActivity.kt")
        assertTrue("L1 独立页应委托 VodCatalogPaneController", catalogKt.contains("VodCatalogPaneController("))
    }

    @Test
    fun `player layout reuses shared mobile player chrome in vod mode without transitional drawables`() {
        val playerLayout = readFile("src/main/res/layout/activity_vod_player.xml")
        assertTrue("L3 根画布应使用 cb_canvas", playerLayout.contains("@color/cb_canvas"))
        assertTrue("L3 PlayerView 应关闭自带 controller", playerLayout.contains("app:use_controller=\"false\""))
        assertTrue(
            "L3 必须直接 <include> 共享 view_mobile_player_chrome",
            playerLayout.contains("layout=\"@layout/view_mobile_player_chrome\""),
        )
        assertFalse("L3 严禁保留底部大灰框 bg_vod_control_bar", playerLayout.contains("bg_vod_control_bar"))
        assertFalse("废弃的 bg_vod_control_bar.xml 应已删除", File("src/main/res/drawable/bg_vod_control_bar.xml").exists())
        assertFalse("过渡的 bg_vod_drawer_panel.xml 应已删除", File("src/main/res/drawable/bg_vod_drawer_panel.xml").exists())
        assertFalse("过渡的 bg_vod_hud_progress.xml 应已删除", File("src/main/res/drawable/bg_vod_hud_progress.xml").exists())
        assertTrue("L3 首帧后缓冲应为轻量暗玻璃胶囊", playerLayout.contains("vodBufferCapsule") && playerLayout.contains("@drawable/bg_vod_buffer_capsule"))
        assertTrue("L3 缓冲胶囊应靠上避开字幕区", playerLayout.contains("vodBufferCapsule") && playerLayout.contains("android:layout_gravity=\"top|center_horizontal\""))

        val drawerItemLayout = readFile("src/main/res/layout/item_vod_drawer_episode.xml")
        assertTrue("VOD 选集抽屉项应复用直播暗玻璃材质 bg_cb_drawer_item", drawerItemLayout.contains("@drawable/bg_cb_drawer_item"))
        assertTrue("VOD 选集抽屉项应保持 >=48dp 触控高度", drawerItemLayout.contains("@dimen/cb_drawer_item_height"))
        assertTrue("VOD 选集抽屉项应使用中性左侧竖白条与右侧白点",
            drawerItemLayout.contains("@drawable/bg_vod_drawer_accent_bar") &&
                drawerItemLayout.contains("@drawable/bg_vod_drawer_playing_dot"))
        assertFalse("VOD 选集抽屉项不得触碰 bg_player_drawer_item", drawerItemLayout.contains("bg_player_drawer_item"))

        val chromeLayout = readFile("src/main/res/layout/view_mobile_player_chrome.xml")
        assertTrue("共享外框应包含独立上下渐变暗幕", chromeLayout.contains("@drawable/scrim_cb_top") && chromeLayout.contains("@drawable/scrim_cb_bottom"))
        assertTrue("共享外框应提供 VOD 同行时间轴、抽屉选集/线路主切换、分段与条件下一集槽位",
            chromeLayout.contains("@+id/chrome_drawer_vod_tabs_container") &&
                chromeLayout.contains("@+id/chrome_drawer_vod_segments") &&
                chromeLayout.contains("@+id/chrome_vod_seek_panel") &&
                chromeLayout.contains("@+id/chrome_vod_next_episode"))
        assertFalse("状态已合入右上角胶囊，进度条下方不应保留 chrome_vod_status_info", chromeLayout.contains("@+id/chrome_vod_status_info"))
        assertFalse("VOD 线路已并入右侧抽屉，不应保留独立 chrome_vod_more_panel", chromeLayout.contains("@+id/chrome_vod_more_panel"))
        val seekBlock = chromeLayout.substringAfter("@+id/chrome_vod_seek_panel").substringBefore("<!-- 底栏")
        assertTrue("VOD 时间轴应采用横向同行排布并启用 tnum 防秒数跳动",
            seekBlock.contains("android:orientation=\"horizontal\"") &&
                seekBlock.contains("android:fontFeatureSettings=\"tnum\""))
        val pillLabelBlock = chromeLayout.substringAfter("@+id/chrome_channels_label").substringBefore("/>")
        assertTrue("右上角状态胶囊应限制单行与最大宽度防止竖屏被挤压",
            pillLabelBlock.contains("android:singleLine=\"true\"") &&
                pillLabelBlock.contains("android:maxWidth="))

        val playerKt = readFile("src/main/java/com/livetv/android/ui/vod/VodPlayerActivity.kt")
        assertTrue("L3 宿主应以 ChromeMode.VOD 驱动共享 MobilePlayerChromeController",
            playerKt.contains("MobilePlayerChromeController(") &&
                playerKt.contains("ChromeMode.VOD") &&
                playerKt.contains("PlayerChromeCapabilities.VOD"))
        assertTrue("L3 宿主应默认按传感器横屏进场", playerKt.contains("ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE"))
        assertTrue("L3 宿主应复用 VodDrawerChunkPolicy 与 VodDrawerEpisodeAdapter",
            playerKt.contains("VodDrawerChunkPolicy") && playerKt.contains("VodDrawerEpisodeAdapter"))
        assertTrue("L3 宿主应合并状态至右上角胶囊并条件显隐下一集",
            playerKt.contains("formatTopCapsuleLabel(") && playerKt.contains("setVodNextEpisodeVisible("))
        assertTrue("L3 宿主应委托 VodPlaybackCoordinator 调度播放",
            playerKt.contains("VodPlaybackCoordinator("))
        assertTrue("L3 宿主应复用 PlayerTouchGestureMath 处理亮度与音量手势", playerKt.contains("PlayerTouchGestureMath"))
        assertTrue("L3 宿主应处理 WindowInsets 与横竖屏配置变更",
            playerKt.contains("chrome.applyCutoutInsets(") && playerKt.contains("override fun onConfigurationChanged"))
        assertTrue("L3 宿主返回应走 VodBackStackPolicy 先拦截锁屏再关抽屉与更多面板",
            playerKt.contains("fun handleBack") && playerKt.contains("VodBackStackPolicy.resolve"))
    }

    private companion object {
        val HEX_RE = Regex("""#[0-9a-fA-F]{3,8}\b""")
        val SP_ATTR_RE = Regex("""android:textSize="[0-9.]+sp"""")
        val TV_TOKEN_RE = Regex("""@(?:color|dimen|drawable)/tv_""")
        val KOTLIN_TEXT_SIZE_RE = Regex("""\btextSize\s*=\s*[0-9.]+f?\b""")

        val FORBIDDEN_TOKENS = listOf(
            "@color/stage_accent",
            "@color/mobile_accent",
            "@color/palette_accent",
            "@color/stage_bg",
            "@color/stage_surface",
            "@color/cb_live_red",
            "ic_menu_revert",
        )

        val FORBIDDEN_KOTLIN_TOKENS = listOf(
            "R.color.stage_accent",
            "R.color.mobile_accent",
            "R.color.palette_accent",
            "R.color.stage_bg",
            "R.color.stage_surface",
            "R.color.cb_live_red",
            "R.color.tv_",
            "R.dimen.tv_",
            "R.drawable.tv_",
        )
    }
}
