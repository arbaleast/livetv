package com.livetv.android.ui.mobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MobileVodCacheDetailActivityTest {

    @Test
    fun `detail activity is registered, uses tokens only, supports 4-tier quota and per-source clear`() {
        val manifest = File("src/main/AndroidManifest.xml").readText(Charsets.UTF_8)
        assertTrue(manifest.contains("android:name=\".ui.mobile.MobileVodCacheDetailActivity\""))

        val xml = File("src/main/res/layout/activity_mobile_vod_cache_detail.xml").readText(Charsets.UTF_8)
        assertFalse("布局禁止硬编码 hex", Regex("#[0-9a-fA-F]{6,8}").containsMatchIn(xml))
        assertFalse("布局禁止硬编码 sp", Regex("\\d+sp").containsMatchIn(xml))
        assertTrue(xml.contains("@+id/vodCacheUsedBytes"))
        assertTrue(xml.contains("@+id/vodCacheLimitText"))
        assertTrue(xml.contains("@+id/vodCacheLimitCard"))
        assertTrue(xml.contains("@+id/vodCacheSourcesCard"))
        assertTrue(xml.contains("@+id/btnVodCacheClear"))

        val src = File("src/main/java/com/livetv/android/ui/mobile/MobileVodCacheDetailActivity.kt").readText(Charsets.UTF_8)
        assertTrue(src.contains("PlayerUiPreferences.MOBILE_VOD_CACHE_QUOTA_OPTIONS"))
        assertTrue(src.contains("trimUnusedResourcesToMaxBytes(newLimitBytes)"))
        assertTrue(src.contains("clearUnusedResourcesBySource(siteKey)"))
        assertTrue(src.contains("R.string.mobile_cache_vod_sources_empty"))
        assertTrue(src.contains("snap.reclaimableBytes > 0L"))
        assertFalse("详情页严禁直接接触 SimpleCache", src.contains("SimpleCache"))
    }
}
