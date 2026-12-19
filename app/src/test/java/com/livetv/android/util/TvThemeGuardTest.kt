package com.livetv.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

    private companion object {
        val HEX_REGEX = Regex("#[0-9a-fA-F]{3,8}")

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
            "src/main/res/layout/item_player_drawer_filter_chip.xml",
            "src/main/res/layout/dialog_tv_update.xml",
        )

        val TV_OVERLAY_RESOURCES = listOf(
            "src/main/res/drawable/bg_tv_action_button.xml",
            "src/main/res/drawable/bg_tv_update_progress.xml",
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
