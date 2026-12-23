package com.livetv.android.ui.vod

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** VOD 缓存静态守卫：纯度、落盘边界、门控与接线。纯 JVM 读源码。 */
class VodCacheGuardTest {

    private fun read(path: String) = File(path).readText(Charsets.UTF_8)

    private val dataFiles = listOf(
        "VodPosterCacheKey", "VodPosterDiskCache", "VodPosterMemoryCache",
        "VodPosterFailureCooldown", "VodCatalogSnapshotStore",
    ).map { "src/main/java/com/livetv/android/data/vod/$it.kt" }

    @Test
    fun `cache implementations in data vod stay free of android and org json`() {
        dataFiles.forEach { path ->
            val text = read(path)
            assertFalse("$path 不得依赖 android.*", text.contains("import android."))
            assertFalse("$path 不得依赖 androidx.*", text.contains("import androidx."))
            assertFalse("$path 不得依赖 org.json", text.contains("import org.json"))
        }
    }

    @Test
    fun `domain vod cache policy is pure kotlin`() {
        val text = read("src/main/java/com/livetv/android/domain/vod/ui/VodCatalogCachePolicy.kt")
        assertFalse(text.contains("import android"))
        assertFalse(text.contains("import androidx"))
    }

    @Test
    fun `cache directories and thresholds are centralized in host wiring`() {
        val wiring = read("src/main/java/com/livetv/android/ui/vod/VodHostWiring.kt")
        assertTrue(wiring.contains("CATALOG_MEMORY_TTL_MS: Long = 300_000L"))
        assertTrue(wiring.contains("POSTER_DISK_MAX_BYTES: Long = 64L"))
        assertTrue(wiring.contains("POSTER_DISK_LOW_WATER_BYTES: Long = 56L"))
        assertTrue(wiring.contains("POSTER_FAILURE_COOLDOWN_MS: Long = 60_000L"))
        assertTrue(wiring.contains("\"vod_posters\""))
        assertTrue(wiring.contains("\"vod_snapshots\""))
        assertTrue(wiring.contains("maxMemory") || read("src/main/java/com/livetv/android/ui/vod/VodPosterCaches.kt").contains("maxMemory() / 8L"))
    }

    @Test
    fun `pane controller wires snapshot fallback with generation guard and lifecycle redraw`() {
        val pane = read("src/main/java/com/livetv/android/ui/vod/VodCatalogPaneController.kt")
        assertTrue(pane.contains("VodCatalogCachePolicy"))
        assertTrue(pane.contains("snapshotStore"))
        assertTrue(pane.contains("snapshotGeneration != holder.activeGeneration"))
        assertTrue(pane.contains("generation != holder.activeGeneration"))
        assertTrue(pane.contains("generation == VodHostWiring.catalogCoordinator.currentCatalogGeneration(siteKey, categoryId)"))
        assertTrue(pane.contains("onResume"))
    }

    @Test
    fun `poster loader self heals on 403 410 and decode failure and never caches blanks`() {
        val loader = read("src/main/java/com/livetv/android/ui/vod/VodPosterLoader.kt")
        assertTrue(loader.contains("403") && loader.contains("410"))
        assertTrue(loader.contains("cooldown.markFailed"))
        assertTrue(loader.contains("disk.remove"))
        assertTrue(loader.contains("url.isBlank()"))
        assertTrue(loader.contains("VodUrlSafetyPolicy.isAllowed(url)"))
        assertTrue("海报加载器必须关闭自动重定向并复用 Keep-Alive", loader.contains("instanceFollowRedirects = false") && loader.contains("connection.inputStream.use"))
        val pane = read("src/main/java/com/livetv/android/ui/vod/VodCatalogPaneController.kt")
        assertFalse("L1 默认分类不得包含综艺 Tab", pane.contains("VodCategory(DISCOVERY_SITE_KEY, \"variety\""))
    }

    @Test
    fun `detail activity writes canonical poster back to the catalog coordinator`() {
        val detail = read("src/main/java/com/livetv/android/ui/vod/VodDetailActivity.kt")
        assertTrue(detail.contains("overrideWorkPoster"))
    }
}
