package com.livetv.android.ui.mobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MobileCacheManagementActivityTest {

    @Test
    fun `overview activity is registered, uses tokens only, shows 3 real categories without quota or updates`() {
        val manifest = File("src/main/AndroidManifest.xml").readText(Charsets.UTF_8)
        assertTrue(manifest.contains("android:name=\".ui.mobile.MobileCacheManagementActivity\""))

        val xml = File("src/main/res/layout/activity_mobile_cache_management.xml").readText(Charsets.UTF_8)
        assertFalse("布局禁止硬编码 hex", Regex("#[0-9a-fA-F]{6,8}").containsMatchIn(xml))
        assertFalse("布局禁止硬编码 sp", Regex("\\d+sp").containsMatchIn(xml))
        assertTrue(xml.contains("CacheUsageBarView"))
        assertTrue(xml.contains("@+id/btnCacheMgmtClearAll"))

        val src = File("src/main/java/com/livetv/android/ui/mobile/MobileCacheManagementActivity.kt").readText(Charsets.UTF_8)
        assertTrue(src.contains("totalCapacityBytes = null"))
        assertTrue(src.contains("R.string.mobile_cache_cat_vod"))
        assertTrue(src.contains("R.string.mobile_cache_cat_poster_hero"))
        assertTrue(src.contains("R.string.mobile_cache_cat_catalog_meta"))
        assertTrue(src.contains("MobileVodCacheDetailActivity.createIntent(this)"))
        assertTrue(src.contains("snapshot.reclaimableBytes > 0L"))
        assertFalse("总览页不得引用 updates 目录清理", src.contains("File(cacheDir, \"updates\")"))
    }
}
