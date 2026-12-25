package com.livetv.android.ui.mobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MobileAppDialogsTest {

    @Test
    fun `mobile settings and cache activities use MobileAppDialogs without AlertDialog`() {
        for (file in listOf(
            "MobileSettingsActivity.kt",
            "MobileCacheManagementActivity.kt",
            "MobileVodCacheDetailActivity.kt",
        )) {
            val src = File("src/main/java/com/livetv/android/ui/mobile/$file").readText(Charsets.UTF_8)
            assertFalse("$file 不得再调用 AlertDialog.Builder", src.contains("AlertDialog.Builder"))
            assertTrue("$file 应使用 MobileAppDialogs", src.contains("MobileAppDialogs."))
        }
        val settingsSrc = File("src/main/java/com/livetv/android/ui/mobile/MobileSettingsActivity.kt").readText(Charsets.UTF_8)
        assertFalse("已移除死代码 showVodCacheClearDialog", settingsSrc.contains("showVodCacheClearDialog"))
    }

    @Test
    fun `diagnostics dialog strips frame and disables allCaps without touching TV branching`() {
        val diag = File("src/main/java/com/livetv/android/ui/vod/VodPlaybackDiagnosticsDialog.kt").readText(Charsets.UTF_8)
        assertTrue(diag.contains("copyButton.isAllCaps = false"))
        assertTrue(diag.contains("clearButton.isAllCaps = false"))
        assertTrue(diag.contains("closeButton.isAllCaps = false"))
        assertTrue(diag.contains("ColorDrawable(android.graphics.Color.TRANSPARENT)"))
        assertFalse("严禁在双端共用诊断弹窗引入 isTvDevice 分支", diag.contains("isTvDevice"))
    }

    @Test
    fun `switch row uses semantic trackTint and thumbTint`() {
        val xml = File("src/main/res/layout/item_settings_switch_row.xml").readText(Charsets.UTF_8)
        assertTrue(xml.contains("app:trackTint=\"@color/color_mobile_switch_track\""))
        assertTrue(xml.contains("app:thumbTint=\"@color/color_mobile_switch_thumb\""))
    }
}
