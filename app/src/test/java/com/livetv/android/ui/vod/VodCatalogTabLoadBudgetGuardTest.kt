package com.livetv.android.ui.vod

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** L1 单分类首屏加载预算与切页暂停/恢复接线守卫。 */
class VodCatalogTabLoadBudgetGuardTest {

    private fun read(path: String): String {
        val file = File(path)
        assertTrue("缺少文件：$path", file.isFile)
        return file.readText()
    }

    private val controllerPath =
        "src/main/java/com/livetv/android/ui/vod/VodCatalogPaneController.kt"

    @Test
    fun `auto fill is scheduled after submitList commit and requires visible children`() {
        val controller = read(controllerPath)
        assertTrue(
            "releaseRequest 必须在 submitList 提交回调里进入布局后校验",
            controller.contains("submitList(holder.adapter.currentList) { onWorksCommitted(holder, categoryId) }"),
        )
        assertTrue(
            "renderPage 必须在 submitList 提交回调里进入布局后校验",
            controller.contains("submitList(state.works) { onWorksCommitted(holder, categoryId) }"),
        )
        assertTrue(
            "auto-fill 必须阻断无可见子项的空列表误判",
            controller.contains("findFirstVisibleItemPosition() == RecyclerView.NO_POSITION"),
        )
        assertTrue(
            "提交回调后需要等布局完成再读取视口高度",
            controller.contains("doOnNextLayout { action() }"),
        )
    }

    @Test
    fun `last page is detected by tmdb discover page size`() {
        val controller = read(controllerPath)
        assertTrue(
            "hasMore 必须按整页返回判定末页",
            controller.contains("VodCatalogPaginationMath.hasMore(works.size)"),
        )
        val math = read(
            "src/main/java/com/livetv/android/domain/vod/ui/VodCatalogPaginationState.kt",
        )
        assertTrue(math.contains("DISCOVER_PAGE_SIZE: Int = 20"))
        assertTrue(math.contains("returnedWorkCount >= pageSize"))
    }

    @Test
    fun `settling only allows memory hits and idle refills visible range only`() {
        val controller = read(controllerPath)
        assertTrue(controller.contains("override fun onScrollStateChanged"))
        assertTrue(controller.contains("VodCatalogScrollPhase.SETTLING"))
        assertTrue(controller.contains("VodCatalogScrollPhase.IDLE"))
        assertTrue(controller.contains("refreshVisiblePosters(holder, reason = \"idle_after_settling\")"))
        assertFalse(
            "RecyclerView 不存在 SCROLL_STATE_FLING",
            controller.contains("SCROLL_STATE_FLING"),
        )
        assertTrue(
            "可见区补齐必须是局部 notifyItemRangeChanged",
            controller.contains("notifyItemRangeChanged(range.first, refreshedCount)"),
        )
        assertFalse(
            "分类切页禁止全量 notifyItemRangeChanged(0, itemCount)",
            controller.contains("notifyItemRangeChanged(0, holder.adapter.itemCount)"),
        )
        assertTrue(
            "保留内层分类 ViewPager2 的相邻页预加载",
            controller.contains("offscreenPageLimit = 1"),
        )
    }

    @Test
    fun `adapter passes memory only flag and loader defers misses before coordinator submit`() {
        val adapter = read("src/main/java/com/livetv/android/ui/vod/VodWorkAdapter.kt")
        assertTrue(adapter.contains("memoryOnly = memoryOnlyPosterLoads"))
        val loader = read("src/main/java/com/livetv/android/ui/vod/VodPosterLoader.kt")
        assertTrue(loader.contains("memoryOnly: Boolean = false"))
        val memoryOnlyIndex = loader.indexOf("if (memoryOnly) {")
        assertTrue(memoryOnlyIndex >= 0)
        val submitIndex = loader.indexOf("coordinator.submit(", memoryOnlyIndex)
        assertTrue(
            "memoryOnly 未命中必须在提交 coordinator 之前返回",
            submitIndex > memoryOnlyIndex,
        )
    }

    @Test
    fun `mobile pauses poster loads when leaving vod and resumes when returning`() {
        val activity = read(
            "src/main/java/com/livetv/android/ui/mobile/MobileMainActivity.kt",
        )
        assertTrue(
            activity.contains(
                "if (currentHomePage == PAGE_VOD) {\n" +
                    "            vodPaneController?.resumeVisiblePosterLoads()",
            ),
        )
        assertTrue(
            activity.contains("vodPaneController?.pausePosterLoads(keepUrl = null)"),
        )
        assertTrue(activity.contains("vodPaneController?.resumeVisiblePosterLoads()"))
    }
}
