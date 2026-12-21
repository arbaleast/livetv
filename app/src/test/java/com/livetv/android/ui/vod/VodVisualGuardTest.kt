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
    fun `catalog and detail layouts follow cinematic broadcast canvas radius and ratio spec`() {
        val catalogLayout = readFile("src/main/res/layout/activity_vod_catalog.xml")
        assertTrue("L1 根画布应使用 cb_canvas", catalogLayout.contains("@color/cb_canvas"))
        assertTrue("L1 返回钮应复用圆形暗玻璃按钮", catalogLayout.contains("@drawable/bg_home_icon_button"))
        assertTrue("L1 返回图标应使用 ic_player_back", catalogLayout.contains("@drawable/ic_player_back"))
        assertTrue("L1 应包含顶部氛围融黑层", catalogLayout.contains("@drawable/bg_home_ambient_fade"))

        val workItem = readFile("src/main/res/layout/item_vod_work.xml")
        assertTrue("L1 卡片应使用 2:3 竖版海报容器", workItem.contains("VodPosterFrameLayout"))
        assertFalse("L1 卡片不得写死固定高度 180dp", workItem.contains("180dp"))
        assertTrue("L1 卡片应分离弱化副信息与状态角标", workItem.contains("vodWorkBadge") && workItem.contains("vodWorkSubtitle"))

        val detailLayout = readFile("src/main/res/layout/activity_vod_detail.xml")
        assertTrue("L2 根画布应使用 cb_canvas", detailLayout.contains("@color/cb_canvas"))
        assertTrue("L2 应包含氛围融黑渐变", detailLayout.contains("@drawable/bg_home_ambient_fade"))
        assertTrue("L2 应使用 2:3 竖版海报分栏而非通栏横裁", detailLayout.contains("VodPosterFrameLayout"))
        assertTrue("L2 应有独立反色立即播放按钮", detailLayout.contains("vodDetailPlayPrimary") && detailLayout.contains("@drawable/bg_cb_inverse_button"))
        assertTrue("L2 播放源区块默认隐藏防空白标题", detailLayout.contains("vodSourceSection"))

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
        assertTrue("L2 单源时必须隐藏 vodSourceSection", detailKt.contains("binding.vodSourceSection.visibility = View.GONE"))
        assertTrue("L2 多源时必须映射可读 sourceNames", detailKt.contains("detail?.sourceNames") || detailKt.contains("sourceNames[sourceId]"))

        val catalogKt = readFile("src/main/java/com/livetv/android/ui/vod/VodCatalogActivity.kt")
        assertTrue("L1 手机竖屏应为 3 列网格", catalogKt.contains("SPAN_COMPACT = 3"))
        assertTrue("L1 宽屏应为 5 列网格", catalogKt.contains("SPAN_WIDE = 5"))
        assertTrue("L1 网格应附加均匀间距装饰器", catalogKt.contains("VodGridSpacingDecoration"))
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
