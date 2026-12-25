package com.livetv.android.ui.shared

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Phase B2 接线守卫单测：验证自定义进度条、预览浮窗默认隐藏、极简底轨 400ms 收起、
 * TV D-Pad 按键拦截边界以及零硬编码 hex/sp。
 */
class VodCachedSeekBarWiringTest {

    @Test
    fun layout_uses_vod_cached_seek_bar_and_preview_default_gone_without_hardcoded_hex_or_sp() {
        val xml = File("src/main/res/layout/view_mobile_player_chrome.xml").readText(Charsets.UTF_8)
        assertTrue(xml.contains("<com.livetv.android.ui.shared.VodCachedSeekBar"))
        assertTrue(xml.contains("android:id=\"@+id/chrome_vod_seek_preview\""))
        assertTrue(xml.contains("android:id=\"@+id/chrome_vod_seek_cached_dot\""))
        val previewBlock = xml.substringAfter("@+id/chrome_vod_seek_preview").substringBefore("chrome_vod_seek_panel")
        assertTrue("预览浮窗必须默认 gone", previewBlock.contains("android:visibility=\"gone\""))
        assertFalse("预览浮窗禁止硬编码 hex", Regex("#[0-9a-fA-F]{6,8}").containsMatchIn(previewBlock))
        assertFalse("预览浮窗禁止硬编码 sp", Regex("\\d+sp").containsMatchIn(previewBlock))
    }

    @Test
    fun chrome_controller_supports_minimal_seek_rail_with_400ms_hide() {
        val src = File("src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt")
            .readText(Charsets.UTF_8)
        assertTrue(src.contains("MINIMAL_SEEK_RAIL_HIDE_DELAY_MS = 400L"))
        assertTrue(src.contains("showMinimalSeekRail()"))
        assertTrue(src.contains("previewDpadSeek("))
        assertTrue(src.contains("setVodDiskCachedRanges("))
        assertTrue(src.contains("setVodBufferedPosition("))
    }

    @Test
    fun vod_player_activity_wires_dpad_seek_with_overlay_guard_and_back_cancel() {
        val src = File("src/main/java/com/livetv/android/ui/vod/VodPlayerActivity.kt")
            .readText(Charsets.UTF_8)
        assertTrue(src.contains("VodDpadSeekPolicy()"))
        assertTrue(src.contains("chrome.isDrawerOpen || chrome.isMorePanelOpen"))
        assertTrue(src.contains("KeyEvent.KEYCODE_BACK"))
        assertTrue(src.contains("dpadSeekPolicy.onCancel()"))
        assertTrue(src.contains("snapshotVodCacheProjection()"))
    }
}
