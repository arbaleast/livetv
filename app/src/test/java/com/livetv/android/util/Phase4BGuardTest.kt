package com.livetv.android.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Phase 4B 零蓝封板守卫：纯 JVM 静态契约，锁定主题、升级弹窗、错误按钮与死资源删除结果。
 * 不启动 Android，不解析布局，不执行 git 写操作。
 */
class Phase4BGuardTest {

    private fun source(path: String): String {
        val file = File(path)
        assertTrue("缺少 $path", file.isFile)
        return file.readText(Charsets.UTF_8)
    }

    private fun styleBlock(text: String, name: String): String {
        val marker = "<style name=\"$name\""
        val start = text.indexOf(marker)
        assertTrue("缺少 style $name", start >= 0)
        val end = text.indexOf("</style>", start)
        assertTrue("style $name 未闭合", end > start)
        return text.substring(start, end)
    }

    @Test
    fun `mobile themes use neutral tokens and never borrow tv tokens`() {
        val themes = source("src/main/res/values/themes.xml")
        listOf("Theme.LiveTv.Mobile", "Theme.LiveTv.Player").forEach { name ->
            val block = styleBlock(themes, name)
            listOf("@color/mobile_accent", "@color/stage_accent", "@color/palette_accent", "@color/tv_").forEach {
                assertFalse("$name 仍引用蓝系或 TV Token：$it", block.contains(it))
            }
            assertFalse("$name 存在硬编码色值", HEX.containsMatchIn(block))
            assertTrue("$name colorAccent 未中性化", block.contains("@color/cb_focus_outline"))
            assertTrue("$name colorControlActivated 未中性化", block.contains("@color/cb_progress_fill"))
            assertTrue("$name colorControlNormal 未中性化", block.contains("@color/cb_progress_track"))
        }
    }

    @Test
    fun `error retry button has neutral high contrast focus ring`() {
        val button = source("src/main/res/drawable/bg_player_error_primary_button.xml")
        assertFalse("错误按钮仍引用 stage_accent 蓝焦点环", button.contains("stage_accent"))
        assertFalse("错误按钮仍引用 mobile_accent 蓝焦点环", button.contains("mobile_accent"))
        assertFalse("错误按钮存在硬编码色值", HEX.containsMatchIn(button))
        assertTrue("错误按钮焦点态应复用中性反色环", button.contains("@drawable/bg_cb_inverse_button_focused"))
        val focus = source("src/main/res/drawable/bg_cb_inverse_button_focused.xml")
        assertTrue("中性反色环外层应为纯白", focus.contains("@color/cb_inverse_surface"))
        assertTrue("中性反色环分隔层应为深炭", focus.contains("@color/cb_surface_deep"))
    }

    @Test
    fun `mobile update dialog uses tokenized layout without system blue`() {
        val kotlin = source("src/main/java/com/livetv/android/ui/mobile/MobileUpdateDialog.kt")
        listOf(
            "@color/mobile_accent", "@color/stage_accent", "palette_accent", "@color/tv_",
            "progressTint", "progressBackgroundTint", "setBackgroundColor(", "textSize =",
        ).forEach { assertFalse("MobileUpdateDialog 仍含蓝系/硬编码：$it", kotlin.contains(it)) }
        assertFalse("Kotlin 存在硬编码色值", HEX.containsMatchIn(kotlin))
        assertTrue("升级弹窗必须复用中性布局", kotlin.contains("R.layout.dialog_mobile_update"))
        listOf(
            "onStartDownload()", "onCancelDownload()", "onIgnoreVersion(manifest.versionCode)",
            "onReadyToInstall(state.apkFile)", "onExitApp()", "setCancelable(!manifest.forceUpdate)",
        ).forEach { assertTrue("升级回调契约被改动：$it", kotlin.contains(it)) }

        val layout = source("src/main/res/layout/dialog_mobile_update.xml")
        assertTrue("进度条必须使用中性 progressDrawable", layout.contains("@drawable/bg_mobile_update_progress"))
        assertTrue("主按钮必须使用中性反色背景", layout.contains("@drawable/bg_mobile_update_primary_button"))
        assertTrue("次按钮必须使用中性深炭背景", layout.contains("@drawable/bg_mobile_update_secondary_button"))
        assertTrue("BottomSheet 必须保留高容积三段结构", layout.contains("@+id/mobile_update_header")
            && layout.contains("@+id/mobile_update_changelog_scroll")
            && layout.contains("@+id/mobile_update_changelog_container")
            && layout.contains("@+id/mobile_update_actions"))
        assertTrue("BottomSheet 必须包含展开按钮与日志暗角", layout.contains("@+id/mobile_update_expand")
            && layout.contains("@+id/mobile_update_changelog_fade"))
        assertTrue("BottomSheet 必须包含版本演进、就绪标签与进度详情",
            layout.contains("@+id/mobile_update_version_pill")
                && layout.contains("@+id/mobile_update_ready_tag")
                && layout.contains("@+id/mobile_update_progress_detail")
                && layout.contains("@+id/mobile_update_progress_speed"))
        assertTrue("BottomSheet 必须使用同源暗炭背景", layout.contains("@drawable/bg_mobile_update_dialog"))
        assertTrue("升级弹窗必须使用 BottomSheetDialog", kotlin.contains("BottomSheetDialog"))
        assertTrue("升级弹窗必须渲染结构化更新日志", kotlin.contains("AppUpdateChangelogParser.parse"))
        assertTrue("升级弹窗必须禁止点击外部取消", kotlin.contains("setCanceledOnTouchOutside(false)"))
        assertTrue("升级弹窗必须保留后台下载与签名冲突导出入口",
            kotlin.contains("update_action_background_download")
                && kotlin.contains("update_action_share_package")
                && kotlin.contains("update_action_export_package"))

        (UPDATE_RESOURCES + listOf("src/main/res/layout/dialog_mobile_update.xml")).forEach { path ->
            val text = source(path)
            assertFalse("$path 存在硬编码色值", HEX.containsMatchIn(text))
            assertFalse(
                "$path 存在硬编码 sp 字号",
                Regex("""android:textSize="[0-9.]+sp"""").containsMatchIn(text),
            )
            BLUE_TOKENS.forEach { token ->
                assertFalse("$path 仍引用蓝系 Token $token", text.contains(token))
            }
            assertFalse("$path 借用 TV Token", Regex("""@color/tv_|@drawable/tv_""").containsMatchIn(text))
        }
    }

    @Test
    fun `point fixed dead blue resources stay deleted`() {
        DELETED_RESOURCES.forEach { path ->
            assertFalse("死资源回流：$path", File(path).exists())
        }
        val main = File("src/main")
        assertTrue("源码根目录缺失", main.isDirectory)
        val references = mutableListOf<String>()
        main.walkTopDown().filter { it.isFile }.forEach { file ->
            val text = file.readText(Charsets.UTF_8)
            DELETED_NAMES.forEach { name ->
                if (text.contains(name)) references += "${file.path}:$name"
            }
        }
        assertTrue("删除资源仍被引用：$references", references.isEmpty())
    }

    private companion object {
        val HEX = Regex("""#[0-9a-fA-F]{3,8}\b""")
        val BLUE_TOKENS = listOf(
            "stage_accent", "mobile_accent", "palette_accent", "@color/tv_accent", "#3B82F6", "#2196F3",
        )
        val UPDATE_RESOURCES = listOf(
            "src/main/res/drawable/bg_mobile_update_dialog.xml",
            "src/main/res/drawable/bg_mobile_update_primary_button.xml",
            "src/main/res/drawable/bg_mobile_update_progress.xml",
            "src/main/res/drawable/bg_mobile_update_secondary_button.xml",
            "src/main/res/drawable/bg_mobile_update_tag.xml",
            "src/main/res/drawable/bg_mobile_update_scroll_fade.xml",
            "src/main/res/color/color_mobile_update_primary_text.xml",
            "src/main/res/color/color_mobile_update_secondary_text.xml",
        )
        val DELETED_RESOURCES = listOf(
            "src/main/res/drawable/bg_player_circle_button.xml",
            "src/main/res/drawable/bg_mobile_epg_progress_fill.xml",
            "src/main/res/drawable/bg_mobile_playing_dot.xml",
            "src/main/res/drawable/bg_mobile_action_button.xml",
        )
        val DELETED_NAMES = listOf(
            "bg_player_circle_button", "bg_mobile_epg_progress_fill", "bg_mobile_playing_dot",
            "bg_mobile_action_button",
        )
    }
}
