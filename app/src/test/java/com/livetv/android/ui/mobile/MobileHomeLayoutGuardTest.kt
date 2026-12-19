package com.livetv.android.ui.mobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Phase 3A 手机首页（暗黑影院风）资源与布局源码守卫：
 * 全幅 Hero、横向分类胶囊、频道砖与无硬编码视觉值。
 */
class MobileHomeLayoutGuardTest {

    private fun res(path: String): String =
        File("src/main/res/$path").also { assertTrue("缺少 $path", it.isFile) }.readText(Charsets.UTF_8)

    @Test
    fun `home palette follows dark cinema spec`() {
        val colors = res("values/colors.xml")
        listOf(
            "#090B0E", "#0EFFFFFF", "#2EFFFFFF", "#59FFFFFF", "#12FFFFFF", "#14FFFFFF", "#99FFFFFF", "#FFFFFFFF",
        ).forEach { hex ->
            assertTrue("colors.xml 缺少 $hex", colors.contains(hex, ignoreCase = true))
        }
    }

    @Test
    fun `channel card has no badge no ordinal and uses two line typography`() {
        val card = res("layout/item_mobile_channel.xml")
        assertFalse("频道卡片不得再含彩色徽章", card.contains("channel_badge"))
        assertFalse("频道卡片不得再含递增序号", card.contains("channel_index"))
        assertTrue(card.contains("channel_name") && card.contains("channel_description"))
        assertTrue("频道砖数字应启用等宽数字特性", card.contains("fontFeatureSettings=\"tnum\""))
        val bg = res("drawable/bg_mobile_channel_card.xml")
        assertTrue("首帧兜底圆角应使用 12dp token", bg.contains("@dimen/stage_radius_md"))
        assertTrue("频道砖首帧必须来自双色渐变 token", bg.contains("@color/cb_card_default_start"))
        assertTrue(bg.contains("@color/cb_card_default_end"))
    }

    @Test
    fun `home layouts use full bleed hero horizontal categories and unified grid`() {
        listOf(
            "layout/activity_mobile_main.xml",
            "layout-w600dp/activity_mobile_main.xml",
        ).forEach { path ->
            val layout = res(path)
            assertTrue("$path 应只保留频道网格作为唯一滚动容器", layout.contains("rv_channels"))
            assertFalse("$path 不应再放置静态 Hero", layout.contains("home_hero_container"))
            assertFalse("$path 不应再放置独立分类条", layout.contains("rv_categories"))
            assertTrue("$path 顶栏搜索应为图标按钮", layout.contains("ic_home_search"))
            assertTrue("$path 顶栏刷新应为图标按钮", layout.contains("ic_home_refresh"))
            assertFalse("$path 不应保留旧继续观看主卡", layout.contains("home_continue_card"))
            assertFalse("$path 不应保留旧总数胶囊", layout.contains("mobile_total_count"))
            assertTrue("$path 应使用纯黑画布", layout.contains("@color/cb_canvas"))
        }
        listOf(
            "layout/item_mobile_home_hero.xml",
            "layout-w600dp/item_mobile_home_hero.xml",
        ).forEach { path ->
            val hero = res(path)
            assertTrue("$path 缺少 Hero 容器", hero.contains("home_hero_container"))
            assertTrue("$path 缺少 Hero 渐隐", hero.contains("home_hero_fade"))
            assertTrue("$path 缺少 Hero 徽章", hero.contains("home_hero_badge"))
            assertTrue("$path 缺少 Hero 标题", hero.contains("home_hero_title"))
            assertTrue("$path 缺少 Hero 副标题", hero.contains("home_hero_subtitle"))
            assertTrue("$path 缺少 Hero 观看按钮", hero.contains("home_hero_watch"))
        }
        val categories = res("layout/item_mobile_home_categories.xml")
        assertTrue("分类胶囊行缺少独立滚动条", categories.contains("rv_categories"))
    }

    @Test
    fun `home category pills show name only`() {
        listOf(
            "layout/item_mobile_category_pill_horizontal.xml",
            "layout/item_mobile_category_rail.xml",
        ).forEach { path ->
            assertTrue("$path 缺少 cb 分类胶囊背景", res(path).contains("bg_cb_category_chip"))
            assertFalse("$path 不应再显示台数角标", res(path).contains("rail_category_count"))
        }
    }

    @Test
    fun `wide hero uses horizontal compact row`() {
        val wide = res("layout-w600dp/item_mobile_home_hero.xml")
        assertTrue("宽屏 Hero 应为横向排布", wide.contains("android:orientation=\"horizontal\""))
        assertTrue("宽屏 Hero 高度应走 token", wide.contains("@dimen/mobile_home_hero_height_wide"))
        assertTrue(
            "宽屏立即观看按钮高度应收敛",
            wide.contains("@dimen/mobile_home_hero_watch_height"),
        )
    }

    @Test
    fun `touched home layouts contain no hardcoded colors or sp text sizes`() {
        val touchedLayouts = listOf(
            "layout/activity_mobile_main.xml",
            "layout-w600dp/activity_mobile_main.xml",
            "layout/item_mobile_home_hero.xml",
            "layout-w600dp/item_mobile_home_hero.xml",
            "layout/item_mobile_home_categories.xml",
            "layout/item_mobile_channel.xml",
            "layout/item_mobile_category_pill_horizontal.xml",
            "layout/item_mobile_category_rail.xml",
        )
        val colorPattern = Regex("#[0-9a-fA-F]{3,8}")
        val spPattern = Regex("android:textSize=\"[0-9.]+sp\"")
        touchedLayouts.forEach { path ->
            val layout = res(path)
            assertFalse("$path 不应写死 hex 色值", colorPattern.containsMatchIn(layout))
            assertFalse("$path 不应写死 sp 字号", spPattern.containsMatchIn(layout))
        }
    }
}
