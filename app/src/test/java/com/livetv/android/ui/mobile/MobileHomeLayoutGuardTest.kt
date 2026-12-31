package com.livetv.android.ui.mobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Phase 3A 手机首页（暗黑影院风）资源与布局源码守卫：
 * 根层氛围背板、Hero 文案行、横向分类胶囊、频道砖与无硬编码视觉值。
 */
class MobileHomeLayoutGuardTest {

    private fun res(path: String): String =
        File("src/main/res/$path").also { assertTrue("缺少 $path", it.isFile) }.readText(Charsets.UTF_8)

    private fun source(name: String): String =
        File("src/main/java/com/livetv/android/ui/mobile/$name")
            .also { assertTrue("缺少 $name", it.isFile) }
            .readText(Charsets.UTF_8)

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
        assertFalse("频道砖主标题不应启用 tnum 造成连字符过宽", card.contains("fontFeatureSettings=\"tnum\""))
        assertTrue("频道砖内容应左对齐", card.contains("android:gravity=\"start"))
        assertTrue("频道砖标题应走大号字阶", card.contains("@dimen/mobile_home_brick_title"))
        val bg = res("drawable/bg_mobile_channel_card.xml")
        assertTrue("首帧兜底圆角应使用 12dp token", bg.contains("@dimen/stage_radius_md"))
        assertTrue("频道砖首帧必须来自双色渐变 token", bg.contains("@color/cb_card_default_start"))
        assertTrue(bg.contains("@color/cb_card_default_end"))
        assertTrue("频道砖兜底底仍为双色渐变", bg.contains("@color/cb_card_default_start"))
        val glint = res("drawable/bg_mobile_channel_glint.xml")
        assertTrue("顶部微高光必须使用语义 Token", glint.contains("@color/cb_card_glint_top"))
        assertTrue(glint.contains("@color/cb_card_glint_bottom"))
        assertTrue("微高光 Drawable 必须声明圆角避免外露 90° 灰角", glint.contains("@dimen/stage_radius_md"))
        assertTrue(
            "频道砖根容器背景必须透明，防止纯黑画布下露出深灰直角",
            card.contains("android:background=\"@android:color/transparent\""),
        )
        assertFalse(
            "频道砖根容器不应直接叠加直角 foreground 微高光",
            card.contains("android:foreground=\"@drawable/bg_mobile_channel_glint\""),
        )
        val adapter = source("MobileChannelAdapter.kt")
        assertTrue("频道砖微高光与焦点描边必须使用 drawRoundRect 贴合圆角", adapter.contains("canvas.drawRoundRect("))

        val vodPane = File("src/main/java/com/livetv/android/ui/vod/VodCatalogPaneController.kt").readText(Charsets.UTF_8)
        assertFalse(
            "列表顶部间距不得再按分类栏可见性动态叠加 headerInsetPx",
            vodPane.contains("if (inlineCategoryBarVisible) baseTopPx else baseTopPx + lastTopInsetPx"),
        )
        assertFalse(
            "旧 AppBar/Hero 手算 paddingTop 路径必须移除",
            vodPane.contains("mobileRecyclerTopPadding"),
        )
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
            assertTrue("$path 缺少根层氛围背板", layout.contains("home_ambient_backdrop"))
            listOf(
                "home_ambient_gradient",
                "home_ambient_frame",
                "home_ambient_dim",
                "home_ambient_top_scrim",
                "home_ambient_left_scrim",
                "home_ambient_fade",
            ).forEach { id ->
                assertTrue("$path 缺少氛围层 $id", layout.contains(id))
            }
            assertTrue("$path RV 背景必须透明以露出氛围背板", layout.contains("android:background=\"@android:color/transparent\""))
            assertTrue("$path 根容器应使用纯黑画布背景", layout.contains("android:background=\"@color/cb_canvas\""))
            assertTrue("$path 氛围背板须硬裁剪子 View", layout.contains("android:clipChildren=\"true\""))
            assertTrue("$path 氛围背板须裁剪到 padding 边界", layout.contains("android:clipToPadding=\"true\""))
        }
        listOf(
            "layout/item_mobile_home_hero.xml",
            "layout-w600dp/item_mobile_home_hero.xml",
        ).forEach { path ->
            val hero = res(path)
            assertTrue("$path 缺少 Hero 容器", hero.contains("home_hero_container"))
            assertTrue("$path Hero 必须硬裁剪子 View", hero.contains("android:clipChildren=\"true\""))
            assertTrue("$path Hero 必须裁剪到 padding 边界", hero.contains("android:clipToPadding=\"true\""))
            listOf(
                "home_hero_frame",
                "home_hero_dim",
                "home_hero_fade",
                "home_hero_top_scrim",
                "home_hero_left_scrim",
            ).forEach { id ->
                assertFalse("$path Hero item 不应再承担视觉层 $id", hero.contains(id))
            }
            assertTrue("$path 缺少 Hero 文案区", hero.contains("home_hero_info"))
            assertTrue("$path 缺少 Hero 徽章", hero.contains("home_hero_badge"))
            assertTrue("$path 缺少 Hero 标题", hero.contains("home_hero_title"))
            assertTrue("$path 缺少 Hero 副标题", hero.contains("home_hero_subtitle"))
            assertTrue("$path 缺少 Hero 观看按钮", hero.contains("home_hero_watch"))
            assertTrue("$path 缺少继续观看胶囊红点", hero.contains("bg_home_hero_badge_dot"))
            assertFalse("$path 继续观看标签不应再带胶囊底", hero.contains("android:background=\"@drawable/bg_home_hero_badge\""))
            assertFalse("$path 主标题不应启用 tnum", hero.contains("android:fontFeatureSettings=\"tnum\""))
            assertTrue("$path 观看按钮应使用内缩视觉底", hero.contains("@drawable/bg_home_hero_watch_inset"))
            assertTrue("$path 观看按钮应保持 48dp 触控", hero.contains("@dimen/mobile_home_touch_target_min"))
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
        val horizontal = res("layout/item_mobile_category_pill_horizontal.xml")
        assertTrue("分类胶囊触控区应保持 48dp", horizontal.contains("android:layout_height=\"48dp\""))
        assertTrue("分类胶囊视觉高度应走 34dp token", horizontal.contains("@dimen/mobile_home_category_pill_visual_height"))
        assertTrue("分类胶囊垂直留白应走 token", horizontal.contains("@dimen/mobile_home_category_pill_vertical_padding"))
    }

    @Test
    fun `wide hero uses horizontal compact row`() {
        val wide = res("layout-w600dp/item_mobile_home_hero.xml")
        assertTrue("宽屏 Hero 应横向并排文案与按钮", wide.contains("android:orientation=\"horizontal\""))
        assertTrue("宽屏 Hero 不得允许内容溢出", wide.contains("android:clipChildren=\"true\""))
        val activity = source("MobileMainActivity.kt")
        assertTrue("顶栏安全区与测量高度由列表 paddingTop 统一注入", activity.contains("headerInsetPx()"))
        val adapter = source("MobileChannelAdapter.kt")
        assertTrue("宽屏主体须低于顶栏 12dp", adapter.contains("top + dp(context, 12)"))
        assertTrue("宽屏主体不得拉高 Hero", adapter.contains("coerceAtMost(heightPx - dp(context, 48))"))
        val list = source("MobileChannelList.kt")
        assertTrue("宽屏 Hero 高度应按屏高 38% 计算以保首排 4 卡露出", list.contains("0.38f"))
        assertTrue("宽屏 Hero 高度应夹在 144..240dp", list.contains("coerceIn(144, 240)"))
        assertTrue("窄屏 Hero 高度应夹在 176..480dp", list.contains("coerceIn(176, 480)"))
        assertTrue("宽屏 Hero 标题应走 Display 大字阶", wide.contains("@dimen/mobile_home_hero_title_wide"))
        assertTrue("宽屏 Hero 副标题应走 14sp stage_text_subtitle", wide.contains("@dimen/stage_text_subtitle"))
        assertTrue(
            "宽屏立即观看按钮应保留 48dp 触控并用内缩视觉底",
            wide.contains("@dimen/mobile_home_touch_target_min") &&
                wide.contains("@drawable/bg_home_hero_watch_inset"),
        )
    }

    @Test
    fun `ambient scrims use semantic darkening tokens`() {
        val colors = res("values/colors.xml")
        assertTrue(colors.contains("palette_hero_dim"))
        assertTrue(colors.contains("palette_hero_scrim_strong"))
        assertTrue(colors.contains("cb_hero_dim"))
        assertTrue(colors.contains("cb_hero_scrim_strong"))

        assertTrue(res("drawable/bg_home_hero_dim.xml").contains("@color/cb_hero_dim"))
        assertTrue(res("drawable/bg_home_hero_top_scrim.xml").contains("@color/cb_hero_scrim_strong"))
        assertTrue(res("drawable/bg_home_hero_left_scrim.xml").contains("@color/cb_hero_scrim_strong"))
        val fade = res("drawable/bg_home_ambient_fade.xml")
        assertTrue("氛围底板融黑应使用语义压暗色", fade.contains("@color/cb_hero_dim"))
        assertTrue("底部融黑应到纯黑画布", fade.contains("@color/cb_canvas"))
        assertTrue("融黑应从中段提前开始", fade.contains("android:centerY=\"0.45\""))

        assertTrue(
            "Hero 主标题应走大字阶 token",
            res("layout/item_mobile_home_hero.xml").contains("@dimen/mobile_home_hero_title"),
        )
        val dimens = res("values/dimens.xml")
        assertTrue("竖屏 Hero 主标题应为 34sp", dimens.contains("mobile_home_hero_title\">34sp"))
        assertTrue("宽屏 Hero 主标题应为 34sp Display 字阶", dimens.contains("mobile_home_hero_title_wide\">34sp"))
        assertTrue("观看按钮视觉内缩应为 7dp", dimens.contains("mobile_home_hero_watch_visual_inset\">7dp"))
        val narrow = res("layout/item_mobile_home_hero.xml")
        assertTrue("竖屏 Hero 外层应 wrap_content", narrow.contains("android:layout_height=\"wrap_content\""))
        assertTrue("竖屏 Hero 应有最小高度兜底", narrow.contains("android:minHeight=\"@dimen/mobile_home_hero_height\""))
        assertTrue("竖屏 Hero 不得允许位图溢出", narrow.contains("android:clipChildren=\"true\""))
        val adapter = source("MobileChannelAdapter.kt")
        assertTrue("Hero 容器应与按钮共享点击", adapter.contains("binding.homeHeroContainer.setOnClickListener { onHeroClick() }"))
        assertTrue("Hero 副标题空/重复时应 GONE", adapter.contains("binding.homeHeroSubtitle.visibility = if (showSubtitle) View.VISIBLE else View.GONE"))
        val activity = source("MobileMainActivity.kt")
        assertTrue("顶栏安全区之上应加 8dp 呼吸留白", activity.contains("R.dimen.mobile_home_top_header_breathing"))
    }

    @Test
    fun `ambient backdrop is wired at activity root and hero row carries text only`() {
        val activity = source("MobileMainActivity.kt")
        listOf(
            "HomeAmbientBackdrop",
            "applyBoundsClip",
            "refreshAmbientBackdrop",
            "applyAmbientScrollTransform",
            "resetAmbientScrollState",
        ).forEach { token ->
            assertTrue("MobileMainActivity 缺少 $token", activity.contains(token))
        }
        val ambient = source("HomeAmbientBackdrop.kt")
        assertTrue("氛围背板应使用 BOUNDS 轮廓硬裁剪", ambient.contains("ViewOutlineProvider.BOUNDS"))
        assertTrue("氛围背板应启用 clipToOutline", ambient.contains("view.clipToOutline = true"))
        assertTrue("氛围背板应关闭子 View 溢出", ambient.contains("root.clipChildren = true"))
        assertTrue("氛围背板应裁剪到 padding 边界", ambient.contains("root.clipToPadding = true"))

        val adapter = source("MobileChannelAdapter.kt")
        assertFalse("MobileChannelAdapter 不应再持有 heroFrameCache", adapter.contains("heroFrameCache"))
        val heroHolder = adapter
            .substringAfter("class HomeHeroViewHolder(")
            .substringBefore("class CategoryRailViewHolder(")
        listOf("homeHeroFrame", "heroFrameScope", "HERO_FADE_FRACTION", "HeroFrameVisualPolicy").forEach { token ->
            assertFalse("HomeHeroViewHolder 不应再引用 $token", heroHolder.contains(token))
        }
    }

    @Test
    fun `wide home uses four column grid and no cinema shelf rail`() {
        val list = source("MobileChannelList.kt")
        assertTrue("宽屏应为 4 列", list.contains("if (screenWidthDp >= LEFT_RAIL_MIN_WIDTH_DP) 4 else 2"))
        assertFalse("不应保留横轨行类型", list.contains("CinemaShelfRow"))
        val adapter = source("MobileChannelAdapter.kt")
        assertFalse("不应保留横轨 ViewHolder", adapter.contains("CinemaShelfViewHolder"))
        assertFalse("首页布局不应引用横轨", res("layout-w600dp/activity_mobile_main.xml").contains("rv_cinema_shelf"))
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
