package com.livetv.android.ui.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** P2-9：取消后的同 View/同 URL 必须可重载；三张 VOD 页面生命周期暂停/恢复对称。 */
class VodPosterLifecycleWiringTest {

    private fun read(path: String): String = File(path).readText(Charsets.UTF_8)

    @Test
    fun `cancelled same target is reloaded with keep existing rather than skipped`() {
        val state = VodPosterTargetState(
            siteKey = "tmdb",
            url = "https://img.example/a.jpg",
            targetWidthPx = 300,
            targetHeightPx = 450,
            displayed = false,
        )
        assertEquals(
            VodPosterReuseAction.LOAD_KEEP_EXISTING,
            VodPosterReusePolicy.decide(
                state = state,
                siteKey = "tmdb",
                url = "https://img.example/a.jpg",
                targetWidthPx = 300,
                targetHeightPx = 450,
            ),
        )
    }

    @Test
    fun `loader cancel clears token and only active tokens can retain in flight request`() {
        val source = read("src/main/java/com/livetv/android/ui/vod/VodPosterLoader.kt")
        val cancelStart = source.indexOf("fun cancel(view: ImageView)")
        val cancelBlock = source.substring(cancelStart, cancelStart + 900)
        assertTrue(cancelBlock.contains("state?.tokenId = 0L"))
        val loadStart = source.indexOf("    fun load(\n        siteKey: String,")
        val loadBlock = source.substring(loadStart, loadStart + 2200)
        assertTrue(loadBlock.contains("previous != null && previous.tokenId != 0L"))
        assertTrue(loadBlock.contains("shouldRetainPosterInFlight("))
    }

    @Test
    fun `catalog search and detail pages pause on stop and resume visible posters on start`() {
        val catalog = read("src/main/java/com/livetv/android/ui/vod/VodCatalogActivity.kt")
        assertTrue(catalog.contains("override fun onStop()"))
        assertTrue(catalog.contains("paneController?.pausePosterLoads(keepUrl = null)"))
        assertTrue(catalog.contains("paneController?.resumeVisiblePosterLoads()"))

        val search = read("src/main/java/com/livetv/android/ui/vod/VodSearchActivity.kt")
        assertTrue(search.contains("posterLoader.cancelScope(keepUrl = null)"))
        assertTrue(search.contains("override fun onStart()"))
        assertTrue(search.contains("resumeVisiblePosterLoads()"))

        val detail = read("src/main/java/com/livetv/android/ui/vod/VodDetailActivity.kt")
        assertTrue(detail.contains("posterLoader.cancelScope(keepUrl = null)"))
        assertTrue(detail.contains("override fun onStart()"))
        assertTrue(detail.contains("resumeVisiblePosterLoads()"))
        assertTrue(detail.contains("bindPoster(siteKey, url, forceReload = true)"))
    }
}
