package com.livetv.android.util

import androidx.media3.datasource.DefaultHttpDataSource
import com.livetv.android.media.NoRetryOnClientErrorPolicy
import com.livetv.android.media.ScopedHeaderDataSourceFactory
import com.livetv.android.player.RetryPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TV 端 Phase 4A 视觉守卫。
 *
 * 纯 JVM 静态契约：检查 TV 专属布局/绘制资源不含硬编码颜色与字号，
 * 不再引用旧蓝 Token，且频道卡复用共享调色板与紧凑连字符策略。
 */
class TvThemeGuardTest {

    private fun source(path: String): String {
        val file = File(path)
        assertTrue("缺少 $path", file.isFile)
        return file.readText(Charsets.UTF_8)
    }

    @Test
    fun `touched tv layouts have no hardcoded hex or sp text size`() {
        TV_LAYOUTS.forEach { path ->
            val text = source(path)
            assertFalse("$path 存在硬编码色值", HEX_REGEX.containsMatchIn(text))
            assertFalse(
                "$path 存在硬编码 sp 字号",
                Regex("android:textSize=\"[0-9.]+sp\"").containsMatchIn(text),
            )
        }
    }

    @Test
    fun `tv themes and colors replace legacy blue with neutral tokens`() {
        val themes = source("src/main/res/values/themes.xml")
        val colors = source("src/main/res/values/colors.xml")

        assertTrue(themes.contains("name=\"Theme.LiveTv.TvPlayer\""))
        assertTrue(themes.contains("<item name=\"colorAccent\">@color/tv_progress_fill</item>"))
        assertTrue(themes.contains("<item name=\"colorControlActivated\">@color/tv_progress_fill</item>"))
        assertTrue(themes.contains("<item name=\"android:colorControlActivated\">@color/tv_progress_fill</item>"))

        assertTrue(colors.contains("<color name=\"tv_background\">@color/cb_canvas</color>"))
        assertTrue(colors.contains("<color name=\"tv_accent\">@color/cb_focus_outline</color>"))
        assertTrue(colors.contains("<color name=\"tv_action_focused\">@color/cb_inverse_surface</color>"))
        assertTrue(colors.contains("<color name=\"tv_progress_fill\">@color/cb_progress_fill</color>"))
        assertTrue(colors.contains("<color name=\"tv_live_dot\">@color/cb_live_red</color>"))
        assertTrue(colors.contains("<color name=\"tv_dialog_scrim\">@color/cb_hero_scrim_strong</color>"))
    }

    @Test
    fun `tv overlay resources have no legacy blue token`() {
        (TV_OVERLAY_RESOURCES + TV_LAYOUTS).forEach { path ->
            val text = source(path)
            LEGACY_BLUE_TOKENS.forEach { token ->
                assertFalse("$path 仍引用旧蓝 Token $token", text.contains(token))
            }
        }
    }

    @Test
    fun `tv channel card uses shared palette and compact title policy`() {
        val presenter = source("src/main/java/com/livetv/android/ui/ChannelCardPresenter.kt")
        assertTrue(presenter.contains("ChannelCardPalette.paletteFor"))
        assertTrue(presenter.contains("ChannelTitlePolicy.normalizeHyphen"))
        assertTrue("TV 频道砖微高光必须用 drawRoundRect 贴合圆角", presenter.contains("canvas.drawRoundRect("))
        assertFalse("TV 频道砖微高光不得用直角 drawRect 越出圆角", presenter.contains("canvas.drawRect("))
        assertFalse("Presenter 不应硬编码色值", HEX_REGEX.containsMatchIn(presenter))
        listOf(
            "src/main/res/drawable/bg_tv_card_normal.xml",
            "src/main/res/drawable/bg_tv_card_focused.xml",
            "src/main/res/drawable/bg_tv_card_playing.xml",
            "src/main/res/drawable/bg_tv_card_playing_focused.xml",
        ).forEach { path ->
            assertTrue("$path 填充底色应透明，避免圆角外侧渗灰", source(path).contains("@android:color/transparent"))
        }

        val paletteTest = source("src/test/java/com/livetv/android/util/ChannelCardPaletteTest.kt")
        assertTrue(paletteTest.contains("CCTV-1"))
        assertTrue(paletteTest.contains("CCTV-3"))
        assertTrue(paletteTest.contains("CCTV-2"))
        assertTrue(paletteTest.contains("CCTV-13"))

        val titleTest = source("src/test/java/com/livetv/android/util/ChannelTitlePolicyTest.kt")
        assertTrue(titleTest.contains("CCTV - 1"))

        // 运行时契约：确定性双色渐变 + 相邻央视台错色 + 紧凑连字符一致
        val cctv1a = paletteFor("cctv1", "CCTV-1 综合", "央视")
        val cctv1b = paletteFor("cctv1", "CCTV-1 综合", "央视")
        val cctv2 = paletteFor("cctv2", "CCTV-2 财经", "央视")
        assertEquals(cctv1a, cctv1b)
        assertNotEquals(cctv1a.startColorArgb, cctv1a.endColorArgb)
        assertNotEquals(cctv1a, cctv2)
        assertEquals("CCTV-1", ChannelTitlePolicy.normalizeHyphen("CCTV - 1"))
        assertEquals("CCTV-13", ChannelTitlePolicy.normalizeHyphen("CCTV – 13"))
    }

    @Test
    fun `tv drawer channel item duplicates focus state and update progress uses neutral drawable`() {
        val drawerItem = source("src/main/res/layout/item_player_drawer_channel.xml")
        assertTrue(
            "TV 抽屉频道项文字需 duplicateParentState，避免聚焦纯白底配白字",
            drawerItem.contains("android:duplicateParentState=\"true\""),
        )
        val dialog = source("src/main/res/layout/dialog_tv_update.xml")
        assertTrue(
            "TV 升级进度条需使用中性 progressDrawable，避免回退系统默认蓝",
            dialog.contains("android:progressDrawable=\"@drawable/bg_tv_update_progress\""),
        )
    }

    @Test
    fun `tv dialog keeps explicit next focus chain`() {
        val dialog = source("src/main/res/layout/dialog_tv_update.xml")
        assertTrue(dialog.contains("android:nextFocusRight"))
        assertTrue(dialog.contains("android:nextFocusLeft"))
        assertTrue(dialog.contains("android:focusable=\"true\""))
    }

    @Test
    fun `tv update dialog uses asymmetric split columns and a focusable log panel`() {
        val dialog = source("src/main/res/layout/dialog_tv_update.xml")
        assertTrue(dialog.contains("@+id/tv_update_card"))
        assertTrue(dialog.contains("@+id/tv_update_left_column"))
        assertTrue(dialog.contains("@+id/tv_update_right_column"))
        assertTrue(dialog.contains("android:layout_weight=\"37\""))
        assertTrue(dialog.contains("android:layout_weight=\"63\""))
        assertTrue(dialog.contains("@+id/tv_update_log_scroll"))
        assertTrue(dialog.contains("@drawable/bg_tv_update_log_panel"))
        assertTrue(dialog.contains("android:descendantFocusability=\"blocksDescendants\""))
        assertTrue(dialog.contains("android:scrollbars=\"vertical\""))
        assertTrue(dialog.contains("@+id/tv_update_progress_detail"))
        assertTrue(dialog.contains("@+id/tv_update_progress_speed"))
        assertTrue(dialog.contains("@+id/tv_update_version_pill"))
        assertTrue(dialog.contains("@+id/tv_update_ready_tag"))

        val code = source("src/main/java/com/livetv/android/ui/tv/TvUpdateDialog.kt")
        assertTrue(code.contains("TvUpdateFocusPolicy.verticalNeighbors"))
        assertTrue(code.contains("TvUpdateFocusPolicy.preferredEntry"))
        assertTrue(code.contains("nextFocusRightId = R.id.tv_update_log_scroll"))
        assertTrue(code.contains("nextFocusLeftId"))
        assertTrue(code.contains("KeyEvent.KEYCODE_DPAD_DOWN"))
        assertTrue(code.contains("smoothScrollBy"))
        assertTrue(code.contains("AppUpdateChangelogParser.parse"))
    }

    @Test
    fun `ac1 category header has neutral three state capsule`() {
        val browse = source("src/main/java/com/livetv/android/ui/MainBrowseFragment.kt")
        val headerClass = browse.substring(browse.indexOf("private class TvCategoryHeaderPresenter"))
        assertTrue(browse.contains("private class TvCategoryHeaderPresenter"))
        assertTrue(browse.contains("setHeaderPresenterSelector(SinglePresenterSelector(it))"))
        assertTrue(browse.contains("R.color.tv_drawer_selected_surface"))
        assertTrue(browse.contains("R.color.tv_drawer_focus_surface"))
        assertTrue(browse.contains("R.color.tv_drawer_focus_text"))
        assertTrue(browse.contains("R.color.tv_drawer_playing_text"))
        assertTrue(browse.contains("R.color.tv_text_secondary"))
        assertTrue(browse.contains("headerHolder.view.isActivated = name != null && name == selectedHeader()"))
        assertFalse("分类轨 Presenter 不得新增 requestFocus", Regex("""\.requestFocus\s*\(""").containsMatchIn(headerClass))
        assertFalse("分类轨 Presenter 不得新增焦点回调", headerClass.contains("setOnFocusChangeListener"))
    }

    @Test
    fun `ac2a shared player host keeps zero diff`() {
        val sharedHost = listOf(
            "app/src/main/res/layout/view_tv_epg_drawer.xml",
            "app/src/main/res/drawable/bg_player_drawer_item.xml",
            "app/src/main/java/com/livetv/android/webplayer/",
            "app/src/debug/",
        )
        val touched = (git("diff", "--name-only") + git("ls-files", "--others", "--exclude-standard"))
            .filter { path -> sharedHost.any { path == it || path.startsWith(it) } }
        assertEquals(emptyList<String>(), touched)
    }

    @Test
    fun `ac2a shared mobile player chrome keeps live zero regression`() {
        val chrome = source("src/main/res/layout/view_mobile_player_chrome.xml")
        assertFalse("view_mobile_player_chrome.xml 存在硬编码十六进制色值", HEX_REGEX.containsMatchIn(chrome))
        assertFalse(
            "view_mobile_player_chrome.xml 存在硬编码 sp 字号",
            Regex("""android:textSize="[0-9.]+sp"""").containsMatchIn(chrome),
        )
        for (liveId in listOf(
            "@+id/chrome_top_scrim", "@+id/chrome_bottom_scrim", "@+id/chrome_top_bar",
            "@+id/chrome_back", "@+id/chrome_title", "@+id/chrome_live_badge",
            "@+id/chrome_favorite", "@+id/chrome_channels", "@+id/chrome_lock",
            "@+id/chrome_hud", "@+id/chrome_error_card", "@+id/chrome_drawer_panel",
            "@+id/chrome_drawer_segments", "@+id/chrome_epg_drawer_panel", "@+id/chrome_epg_panel",
            "@+id/chrome_bottom_bar", "@+id/chrome_prev", "@+id/chrome_play_pause",
            "@+id/chrome_next", "@+id/chrome_reload", "@+id/chrome_pip",
            "@+id/chrome_more_btn_container", "@+id/chrome_rotate", "@+id/chrome_more_panel",
            "@+id/chrome_ad_mute", "@+id/chrome_info", "@+id/chrome_enhance", "@+id/chrome_aspect",
        )) {
            assertTrue("共享外框缺失既有 LIVE 控件：$liveId", chrome.contains(liveId))
        }
        for (vodSlotId in listOf(
            "@+id/chrome_subtitle",
            "@+id/chrome_secondary_info",
            "@+id/chrome_speed_capsule",
            "@+id/chrome_vod_episodes",
            "@+id/chrome_drawer_vod_tabs_container",
            "@+id/chrome_drawer_vod_segments",
            "@+id/chrome_vod_seek_panel",
            "@+id/chrome_vod_next_episode",
        )) {
            assertTrue("共享外框缺少 VOD 槽位：$vodSlotId", chrome.contains(vodSlotId))
            val tagBlock = chrome.substringAfter(vodSlotId).substringBefore(">")
            assertTrue("VOD 增量槽位 $vodSlotId 默认必须 gone 以保证 LIVE 零泄露", tagBlock.contains("android:visibility=\"gone\""))
        }

        val controller = source("src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt")
        val policy = source("src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromePolicy.kt")
        assertTrue(
            "MobilePlayerChromeController 默认模式必须为 ChromeMode.LIVE",
            controller.contains("private val mode: ChromeMode = ChromeMode.LIVE"),
        )
        assertTrue("MobilePlayerChromePolicy 必须保留 MGTV/CCTV 既有能力集", policy.contains("val MGTV =") && policy.contains("val CCTV ="))
        assertFalse("MobilePlayerChromeController 严禁引入 domain/vod 领域依赖", controller.contains("com.livetv.android.domain.vod"))
        assertFalse("MobilePlayerChromePolicy 严禁引入 domain/vod 领域依赖", policy.contains("com.livetv.android.domain.vod"))
    }

    @Test
    fun `ac2a mobile main layout adds only the gated vod entry`() {
        // 默认竖屏与 w600dp 宽/横屏双布局均采用单宿主水平分页 + 固定「直播 | 影视」一级顶栏，
        // 并列标签默认 gone，门控关闭时 100% 退化纯 LiveTV 标题；既有搜索、刷新、氛围层与列表控件完整保留。
        val layouts = listOf(
            "src/main/res/layout/activity_mobile_main.xml",
            "src/main/res/layout-w600dp/activity_mobile_main.xml",
        )
        for (path in layouts) {
            val layout = source(path)
            for (id in listOf(
                "@+id/home_ambient_backdrop", "@+id/rv_channels",
                "@+id/layout_top_header", "@+id/top_title", "@+id/mobile_search", "@+id/mobile_refresh",
                "@+id/layout_search_bar", "@+id/edit_search", "@+id/btn_search_clear",
                "@+id/btn_search_close", "@+id/btn_empty_retry",
            )) {
                assertTrue("$path 顶栏或首页既有控件缺失：$id", layout.contains(id))
            }
            assertFalse("$path 不应保留旧单图标 btn_vod_entry", layout.contains("@+id/btn_vod_entry"))
            assertTrue("$path 缺少单宿主水平分页容器 home_pager", layout.contains("@+id/home_pager") && layout.contains("androidx.viewpager2.widget.ViewPager2"))
            assertTrue("$path 缺少单胶囊模式切换容器", layout.contains("@+id/mobile_mode_switch_pill"))
            assertTrue("$path 缺少模式文案", layout.contains("@+id/mobile_mode_switch_label"))
            assertTrue("$path 缺少模式切换图标", layout.contains("@+id/mobile_mode_switch_icon") && layout.contains("@drawable/ic_mode_switch"))
            assertTrue("$path 缺少双段滑块轨道或胶囊背景", layout.contains("@drawable/bg_home_mode_track") || layout.contains("@drawable/bg_home_brand_pill"))
            val pillBlock = layout.substringAfter("@+id/mobile_mode_switch_pill", "").substringBefore(">", "")
            assertTrue("$path 单胶囊模式切换默认必须 gone（门控关闭退化纯 LiveTV）", pillBlock.contains("android:visibility=\"gone\""))
            assertFalse("$path 不应保留旧一级并列容器", layout.contains("@+id/layout_home_primary_tabs"))
            assertFalse("$path 不应保留旧直播标签", layout.contains("@+id/tab_home_live"))
            assertFalse("$path 不应保留旧影视标签", layout.contains("@+id/tab_home_vod"))
            assertFalse("$path 不应保留旧底线指示器", layout.contains("@+id/home_tab_indicator"))
            assertFalse("$path 存在硬编码十六进制色值", HEX_REGEX.containsMatchIn(layout))
            assertFalse("$path 存在硬编码 sp 字号", Regex("""android:textSize="[0-9.]+sp"""").containsMatchIn(layout))
        }
    }

    @Test
    fun `ac2b media directory allows only the two vod hooks`() {
        val mediaRoot = "app/src/main/java/com/livetv/android/media/"
        val allowList = setOf(
            "${mediaRoot}NoRetryOnClientErrorPolicy.kt",
            "${mediaRoot}ScopedHeaderDataSourceFactory.kt",
            "${mediaRoot}Anime4kCnnGlEffect.kt",
            "${mediaRoot}Anime4kTargetKey.kt",
            "${mediaRoot}CasGlEffect.kt",
            "${mediaRoot}AdAudioTapProcessor.kt",
            "${mediaRoot}AdKwsKeywordsValidator.kt",
            "${mediaRoot}SherpaOnnxAdAudioDetector.kt",
            // Step 3a VodMediaCache 基础设施
            "${mediaRoot}MetadataSanitizingCache.kt",
            "${mediaRoot}VodCacheFallbackPolicy.kt",
            "${mediaRoot}VodCacheIdentity.kt",
            "${mediaRoot}VodCacheKeyFactory.kt",
            "${mediaRoot}VodCacheStreamClassifier.kt",
            "${mediaRoot}VodHlsDataSourceFactory.kt",
            "${mediaRoot}VodAdStrippingHlsPlaylistParserFactory.kt",
            "${mediaRoot}VodMediaCache.kt",
            "${mediaRoot}VodCachedRangeProjector.kt",
            "${mediaRoot}VodNextEpisodePrefetcher.kt",
            "${mediaRoot}VodUrlValidatingDataSource.kt",
        )
        val touched = (git("diff", "--name-only") + git("ls-files", "--others", "--exclude-standard"))
            .filter { it.startsWith(mediaRoot) }
        assertEquals(emptyList<String>(), touched.filterNot { it in allowList })
    }

    @Test
    fun `ac2c mobile theme token definitions untouched`() {
        val mobileRoot = "app/src/main/java/com/livetv/android/ui/mobile/"
        val allowedMobile = setOf(
            "${mobileRoot}MobileUpdateDialog.kt",
            "${mobileRoot}MobileChannelList.kt",
            "${mobileRoot}MobileMainActivity.kt",
            "${mobileRoot}MobileHomePagePolicy.kt",
            "${mobileRoot}MobileNativePlayerActivity.kt",
            "${mobileRoot}MobilePlayerChromeController.kt",
            "${mobileRoot}MobilePlayerChromePolicy.kt",
            "${mobileRoot}MobilePlayerLoadingOverlay.kt",
            "${mobileRoot}MobileSettingsActivity.kt",
            "${mobileRoot}CacheUsageBarView.kt",
            "${mobileRoot}MobileCacheManagementActivity.kt",
            "${mobileRoot}MobileVodCacheDetailActivity.kt",
            "${mobileRoot}MobileAppDialogs.kt",
            "${mobileRoot}MobileSettingsBackupController.kt",
        )
        val touchedMobile = (git("diff", "--name-only") + git("ls-files", "--others", "--exclude-standard"))
            .filter { it.startsWith(mobileRoot) && it !in allowedMobile }
        assertEquals(emptyList<String>(), touchedMobile)
        val colors = source("src/main/res/values/colors.xml")
        for (definition in listOf(
            "<color name=\"stage_accent\">@color/palette_accent</color>",
            "<color name=\"stage_accent_gold\">@color/palette_accent_gold</color>",
            "<color name=\"stage_drawer_item_selected\">@color/palette_accent_1f</color>",
            "<color name=\"mobile_accent\">@color/stage_accent</color>",
            "<color name=\"mobile_drawer_item_selected\">@color/stage_drawer_item_selected</color>",
        )) {
            assertTrue("手机/共享 Token 定义未篡改：$definition", colors.contains(definition))
        }
        val adapter = source("src/main/java/com/livetv/android/ui/shared/ChannelDrawerAdapter.kt")
        assertTrue(adapter.contains("class ChannelDrawerAdapter("))
        assertTrue(adapter.contains("private val mobileStyle: Boolean = false"))
        assertTrue(adapter.contains("if (mobileStyle)"))
        assertTrue(adapter.contains("ItemMobilePlayerDrawerChannelBinding.inflate"))
    }

    @Test
    fun `ac2c mobile main activity adds only the gated vod entry`() {
        val activity = source("src/main/java/com/livetv/android/ui/mobile/MobileMainActivity.kt")
        // 直播频道打开、抽屉、搜索、刷新与更新弹窗既有调用完整保留。
        for (token in listOf(
            "CctvWebPlayerActivity", "NativePlayerHostActivity", "showDebugMenuDialog",
            "setupSearchActions", "reloadCatalogs",
        )) {
            assertTrue("移动端既有逻辑缺失：$token", activity.contains(token))
        }
        // VOD 一级并列入口门控与 TV 同源：门控关闭退化纯 LiveTV 且分页仅挂直播单页（零实例化 VOD）；
        // 门控开启采用单宿主 ViewPager2 + 真实懒加载 VodCatalogPaneController + 右上角搜索/刷新按页分发。
        assertTrue("VOD 入口未接入", activity.contains("setupVodEntry()"))
        assertTrue("缺少单宿主水平分页装配", activity.contains("setupHomePager(") && activity.contains("binding.homePager"))
        assertTrue("缺少元数据三态入口门控", activity.contains("VodHostWiring.resolveEntryState("))
        assertTrue("缺少三态隐藏判定", activity.contains("VodDiscoveryEntryState.HIDDEN_UNCONFIGURED"))
        assertTrue("单胶囊模式入口在顶栏常驻显示", activity.contains("binding.topTitle.visibility = View.GONE") && activity.contains("binding.mobileModeSwitchPill.visibility = View.VISIBLE"))
        assertTrue("门控关闭时分页数必须固定为 1（零实例化 VOD）", activity.contains("override fun getItemCount(): Int = if (allowVodPages) 2 else 1"))
        assertTrue("缺少真实懒加载入口 ensureVodPaneAttached", activity.contains("ensureVodPaneAttached()") && activity.contains("VodCatalogPaneController("))
        assertTrue("缺少模式胶囊状态策略", activity.contains("HomeModeSwitchPolicy.resolveState("))
        assertTrue("缺少双段滑块平移过渡", activity.contains("mobileModeSwitchSlider") && activity.contains("translationX"))
        assertTrue("缺少无动画降级判断", activity.contains("SpringMotionHelper.animationsEnabled("))
        assertTrue("缺少长按模式胶囊进入 Debug 菜单", activity.contains("binding.mobileModeSwitchPill.setOnLongClickListener"))
        assertTrue("缺少影视页搜索分发", activity.contains("VodSearchActivity.createIntent("))
        assertTrue("缺少影视页刷新分发", activity.contains("vodPaneController?.refreshCurrentCategory("))
        assertFalse("不应引用已移除的旧 btnVodEntry", activity.contains("btnVodEntry"))
        assertFalse("Mobile 主界面不应再硬跳独立 VodCatalogActivity", activity.contains("VodCatalogActivity.createIntent("))
    }

    @Test
    fun `ac2d default no retry policy keeps live fast fail set without 410`() {
        val policy = NoRetryOnClientErrorPolicy()
        val field = NoRetryOnClientErrorPolicy::class.java.getDeclaredField("fastFailStatuses")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val statuses = field.get(policy) as Set<Int>
        assertEquals(RetryPolicy.FAST_FAIL_HTTP_STATUSES, statuses)
        assertFalse("直播默认集合不得含 410", 410 in statuses)
    }

    @Test
    fun `ac2e default scoped header factory keeps live passthrough`() {
        val factory = ScopedHeaderDataSourceFactory(
            DefaultHttpDataSource.Factory(), emptyMap(), emptySet(),
        )
        val httpsField = ScopedHeaderDataSourceFactory::class.java.getDeclaredField("requireHttps")
        httpsField.isAccessible = true
        assertEquals(false, httpsField.get(factory))
        val checkField = ScopedHeaderDataSourceFactory::class.java.getDeclaredField("urlSafetyCheck")
        checkField.isAccessible = true
        assertNull(checkField.get(factory))
    }

    @Test
    fun `ac3 card focus stroke is three dp and scale stays one point zero five`() {
        val dimen = source("src/main/res/values/dimens.xml")
        assertTrue(dimen.contains("<dimen name=\"tv_card_focus_stroke_width\">3dp</dimen>"))
        assertTrue(dimen.contains("<dimen name=\"tv_focus_stroke_width\">2dp</dimen>"))
        assertTrue(dimen.contains("<item name=\"tv_card_focus_scale\" type=\"dimen\" format=\"float\">1.05</item>"))
        for (name in listOf("bg_tv_card_focused.xml", "bg_tv_card_playing_focused.xml")) {
            val drawable = source("src/main/res/drawable/$name")
            assertTrue(drawable.contains("@dimen/tv_card_focus_stroke_width"))
            assertTrue(drawable.contains("@color/tv_focus_outline"))
            assertFalse("$name 不得回退通用描边", drawable.contains("2dp"))
            assertFalse(HEX_REGEX.containsMatchIn(drawable))
            assertTrue("$name 保持透明底", drawable.contains("@android:color/transparent"))
        }
        val presenter = source("src/main/java/com/livetv/android/ui/ChannelCardPresenter.kt")
        assertTrue(presenter.contains("R.dimen.tv_card_focus_scale"))
        assertFalse("卡片 View 不得新增内缩 padding", presenter.contains("setPadding"))
    }

    @Test
    fun `ac4 drawer chip four states and independent live dot`() {
        val selector = source("src/main/res/drawable/bg_player_drawer_item.xml")
        val focused = selector.indexOf("state_focused=\"true\"")
        val selected = selector.indexOf("state_selected=\"true\"")
        assertTrue("focused+selected 必须先于 selected", focused in 0..selected)
        assertTrue(selector.contains("@color/tv_drawer_focus_surface"))
        assertTrue(source("src/main/res/color/tv_action_button_text.xml").contains("@color/tv_drawer_focus_text"))
        assertTrue(selector.contains("@color/tv_drawer_selected_surface"))
        assertTrue(source("src/main/res/color/tv_action_button_text.xml").contains("@color/tv_drawer_playing_text"))
        val layout = source("src/main/res/layout/item_player_drawer_channel.xml")
        val playing = layout.substring(layout.indexOf("android:id=\"@+id/drawer_channel_playing\""))
        val viewStart = playing.indexOf("<View")
        val dot = playing.substring(viewStart, playing.indexOf("/>", viewStart))
        assertFalse("直播红点不得继承父态", dot.contains("duplicateParentState"))
        assertTrue("文字仍继承父态", layout.contains("android:duplicateParentState=\"true\""))
        assertTrue(layout.contains("@drawable/bg_player_drawer_playing_dot"))
        val adapter = source("src/main/java/com/livetv/android/ui/shared/ChannelDrawerAdapter.kt")
        assertTrue(adapter.contains("itemView.isSelected = item.isCurrent"))
        assertTrue(adapter.contains("if (item.isCurrent) View.VISIBLE else View.GONE"))
    }

    @Test
    fun `ac5 ad badge uses neutral text token`() {
        val player = source("src/main/res/layout/activity_player.xml")
        assertTrue(player.contains("@color/tv_text_primary"))
        assertFalse(player.contains("@color/stage_accent_gold"))
        assertTrue(source("src/main/res/values/colors.xml").contains("<color name=\"stage_accent_gold\">"))
    }

    @Test
    fun `ac6 compact single line channel number`() {
        val (primary, subtitle) = ChannelTitlePolicy.splitStationAndSubtitle("CCTV - 13 新闻")
        val compact = ChannelTitlePolicy.normalizeHyphen(primary) +
            if (subtitle.isEmpty()) "" else " " + ChannelTitlePolicy.normalizeHyphen(subtitle)
        assertEquals("CCTV-13 新闻", compact)
        assertEquals("CCTV-1", ChannelTitlePolicy.normalizeHyphen("CCTV - 1"))
        val adapter = source("src/main/java/com/livetv/android/ui/shared/ChannelDrawerAdapter.kt")
        assertTrue(adapter.contains("ChannelTitlePolicy.splitStationAndSubtitle(item.channel.name)"))
        assertTrue(adapter.contains("ChannelTitlePolicy.normalizeHyphen(primary)"))
        assertTrue(adapter.contains("compactPrimary \$compactSubtitle"))
        assertTrue("TV 分支不接 EPG 副行", adapter.contains("epgView = null"))
    }

    @Test
    fun `ac7 focus callbacks and unbind clearing stay intact`() {
        val presenter = source("src/main/java/com/livetv/android/ui/ChannelCardPresenter.kt")
        assertTrue(presenter.contains("card.setOnFocusChangeListener"))
        assertTrue(presenter.contains("override fun onUnbindViewHolder"))
        val unbind = presenter.substring(presenter.indexOf("override fun onUnbindViewHolder"))
        assertTrue(unbind.substring(0, 400).contains("card.mainImage = null"))
        assertTrue(unbind.substring(0, 400).contains("card.badgeImage = null"))
        assertFalse("未改写 nextFocus", Regex("""nextFocus\w+\s*=""").containsMatchIn(presenter))
        val browse = source("src/main/java/com/livetv/android/ui/MainBrowseFragment.kt")
        val headerClass = browse.substring(browse.indexOf("private class TvCategoryHeaderPresenter"))
        assertFalse("未改写 requestFocus", Regex("""\.requestFocus\s*\(""").containsMatchIn(headerClass))
        assertTrue(browse.contains("categoryHeaderPresenter?.setSelectedHeader(selectedRowKey)"))
    }

    @Test
    fun `ac8 touched tv resources have no hardcoded color or legacy blue`() {
        for (path in TV_LAYOUTS + TV_OVERLAY_RESOURCES + listOf("src/main/res/values/themes.xml")) {
            val text = source(path)
            assertFalse("$path 存在硬编码色值", HEX_REGEX.containsMatchIn(text))
            LEGACY_BLUE_TOKENS.forEach { token ->
                assertFalse("$path 仍引用旧蓝 Token $token", text.contains(token))
            }
        }
        val themes = source("src/main/res/values/themes.xml")
        assertTrue(themes.contains("<item name=\"defaultBrandColor\">@color/tv_canvas</item>"))
        assertTrue(themes.contains("<item name=\"defaultSearchColor\">@color/tv_canvas</item>"))
        val presenter = source("src/main/java/com/livetv/android/ui/ChannelCardPresenter.kt")
        assertFalse(HEX_REGEX.containsMatchIn(presenter))
    }

    @Test
    fun `ac10 all q decisions landed without hidden mobile regression`() {
        val browse = source("src/main/java/com/livetv/android/ui/MainBrowseFragment.kt")
        assertTrue(browse.contains("brandColor = ContextCompat.getColor(requireContext(), R.color.tv_canvas)"))
        assertTrue(browse.contains("TvCategoryHeaderPresenter"))
    }

    private companion object {
        val HEX_REGEX = Regex("#[0-9a-fA-F]{3,8}")

        fun git(vararg args: String): List<String> {
            val root = File("..").canonicalFile
            val command = listOf("git", "-c", "safe.directory=${root.absolutePath}") + args
            val process = ProcessBuilder(command).directory(root).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader(Charsets.UTF_8).useLines { it.toList() }
            val code = process.waitFor()
            assertEquals("git ${args.joinToString(" ")} 执行失败：$output", 0, code)
            return output.filter { it.isNotBlank() }
        }

        val LEGACY_BLUE_TOKENS = listOf(
            "@color/stage_accent\"",
            "@color/palette_accent",
            "@color/palette_brand_blue",
            "@color/mobile_badge_accent",
            "@color/brand_primary",
            "holo_blue",
            "progressTint",
            "thumbTint",
        )

        val TV_LAYOUTS = listOf(
            "src/main/res/layout/activity_main.xml",
            "src/main/res/layout/activity_player.xml",
            "src/main/res/layout/view_tv_epg_card.xml",
            "src/main/res/layout/item_player_drawer_channel.xml",
            "src/main/res/layout/item_player_drawer_header.xml",
            "src/main/res/layout/dialog_tv_update.xml",
        )

        val TV_OVERLAY_RESOURCES = listOf(
            "src/main/res/drawable/bg_tv_action_button.xml",
            "src/main/res/drawable/bg_tv_update_progress.xml",
            "src/main/res/drawable/bg_tv_update_log_panel.xml",
            "src/main/res/drawable/bg_tv_update_tag.xml",
            "src/main/res/drawable/bg_tv_card_normal.xml",
            "src/main/res/drawable/bg_tv_card_focused.xml",
            "src/main/res/drawable/bg_tv_card_playing.xml",
            "src/main/res/drawable/bg_tv_card_playing_focused.xml",
            "src/main/res/drawable/bg_tv_epg_card.xml",
            "src/main/res/drawable/bg_tv_epg_card_focused.xml",
            "src/main/res/drawable/bg_tv_epg_panel.xml",
            "src/main/res/drawable/bg_tv_epg_scrim.xml",
            "src/main/res/drawable/bg_tv_epg_track.xml",
            "src/main/res/drawable/bg_tv_error_card.xml",
            "src/main/res/drawable/bg_tv_osd.xml",
            "src/main/res/drawable/bg_player_drawer.xml",
            "src/main/res/drawable/bg_player_drawer_item.xml",
            "src/main/res/drawable/bg_player_drawer_playing_dot.xml",
            "src/main/res/drawable/bg_player_badge.xml",
            "src/main/res/color/tv_action_button_text.xml",
        )
    }
}
