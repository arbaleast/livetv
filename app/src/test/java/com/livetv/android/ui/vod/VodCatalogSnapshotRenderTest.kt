package com.livetv.android.ui.vod

import com.livetv.android.data.vod.VodCatalogCoordinator
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodWorkSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** P0-1：快照应用后先渲染，且过期世代不得覆盖更新结果。 */
class VodCatalogSnapshotRenderTest {

    private fun read(path: String): String {
        val file = File(path)
        assertTrue("缺少文件：$path", file.isFile)
        return file.readText()
    }

    private fun work(id: String) = VodWorkSummary(
        siteKey = "tmdb",
        workId = id,
        categoryId = "tv",
        title = "快照作品-$id",
        posterUrl = "",
        detailPageUrl = "",
    )

    @Test
    fun `snapshot render gate requires applied and still-current generations`() {
        assertTrue(
            shouldRenderAppliedSnapshot(
                applied = true,
                currentCatalogGeneration = 7L,
                snapshotGeneration = 7L,
                activeGeneration = 7L,
            ),
        )
        assertFalse(
            shouldRenderAppliedSnapshot(
                applied = false,
                currentCatalogGeneration = 7L,
                snapshotGeneration = 7L,
                activeGeneration = 7L,
            ),
        )
        assertFalse(
            shouldRenderAppliedSnapshot(
                applied = true,
                currentCatalogGeneration = 8L,
                snapshotGeneration = 7L,
                activeGeneration = 7L,
            ),
        )
        assertFalse(
            shouldRenderAppliedSnapshot(
                applied = true,
                currentCatalogGeneration = 7L,
                snapshotGeneration = 7L,
                activeGeneration = 8L,
            ),
        )
    }

    @Test
    fun `stale snapshot generation does not overwrite current catalog`() {
        val coordinator = VodCatalogCoordinator(maxPagesPerCategory = 2)
        val generation = coordinator.nextCatalogGeneration("tmdb", "tv")
        val snapshot = work("kept")

        val applied = coordinator.applyPageResult(
            siteKey = "tmdb",
            categoryId = "tv",
            result = VodPageResult.Success(page = 1, works = listOf(snapshot), hasMore = true),
            generation = generation,
        )
        assertNotNull(applied)

        val stale = coordinator.applyPageResult(
            siteKey = "tmdb",
            categoryId = "tv",
            result = VodPageResult.Success(page = 1, works = listOf(work("stale")), hasMore = false),
            generation = generation - 1L,
        )
        assertNull(stale)
        assertEquals(
            listOf("kept"),
            coordinator.snapshotOf("tmdb", "tv")?.orderedWorks?.map { it.workId },
        )
    }

    @Test
    fun `snapshot render is invoked after apply and before network refresh`() {
        val source = read(
            "src/main/java/com/livetv/android/ui/vod/VodCatalogPaneController.kt",
        )
        val start = source.indexOf("private fun loadFromSnapshotThenRefresh(")
        val end = source.indexOf("private fun loadPage(", start)
        assertTrue("缺少 loadFromSnapshotThenRefresh", start >= 0)
        assertTrue("缺少 loadPage 边界", end > start)
        val body = source.substring(start, end)

        val applyIndex = body.indexOf("applyPageResult(")
        val renderIndex = body.indexOf("renderPage(categoryId)", applyIndex)
        val networkIndex = body.indexOf("runNetworkLoad(", renderIndex)
        assertTrue("快照必须通过 applyPageResult 应用", applyIndex >= 0)
        assertTrue("快照应用后必须先 renderPage", renderIndex > applyIndex)
        assertTrue("renderPage 必须在 runNetworkLoad 之前", networkIndex > renderIndex)
        assertTrue(
            "快照渲染必须受 shouldRenderAppliedSnapshot 世代门禁保护",
            body.contains("shouldRenderAppliedSnapshot("),
        )
    }
}
