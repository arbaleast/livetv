package com.livetv.android.ui.vod

import com.livetv.android.domain.vod.ui.VodCatalogPosterLoadPolicy
import com.livetv.android.domain.vod.ui.VodCatalogScrollPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** L1 单分类首屏加载预算与切页暂停/恢复接线守卫。 */
class VodCatalogTabLoadBudgetGuardTest {

    // 与 RecyclerView.SCROLL_STATE_{IDLE,DRAGGING,SETTLING} 的稳定常量值一致，保持纯 JVM 单测不加载 Android 类。
    private val scrollStateIdle = 0
    private val scrollStateDragging = 1
    private val scrollStateSettling = 2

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
    fun `releaseRequest never re-submits the current list to trigger auto fill`() {
        val controller = read(controllerPath)
        val start = controller.indexOf("private fun releaseRequest(")
        assertTrue("缺少 releaseRequest", start >= 0)
        val end = controller.indexOf("private fun toPageResult(", start)
        assertTrue("缺少 toPageResult", end > start)
        val releaseBody = controller.substring(start, end)
        assertFalse(
            "releaseRequest 不得再次 submitList：每次 submitList 都递增 AsyncListDiffer generation，" +
                "可能作废尚未落地的列表 diff，导致列表停留在空态",
            releaseBody.contains("adapter.submitList("),
        )
        assertTrue(
            "releaseRequest 应直接调用 onWorksCommitted 做布局后 auto-fill 校验",
            releaseBody.contains("onWorksCommitted(holder, categoryId)"),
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
            "可见区补齐必须是携带海报 payload 的局部 notifyItemRangeChanged",
            controller.contains(
                "notifyItemRangeChanged(range.first, refreshedCount, VodWorkAdapter.PAYLOAD_REFRESH_POSTER)",
            ),
        )
        assertTrue(
            "局部刷新必须关闭 change animation，避免声明期亮度跳变",
            controller.contains(
                "(pageBinding.vodWorkRecycler.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false",
            ),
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

    @Test
    fun `settling keeps poster loads memory only when resuming or activating a category`() {
        assertEquals(
            VodCatalogScrollPhase.SETTLING,
            resolveScrollPhase(scrollStateSettling, VodCatalogScrollPhase.IDLE),
        )
        assertTrue(resolvePosterMemoryOnly(VodCatalogScrollPhase.SETTLING))
    }

    @Test
    fun `real idle scroll state overrides stale settling fallback`() {
        val resolved = resolveScrollPhase(
            scrollState = scrollStateIdle,
            fallbackPhase = VodCatalogScrollPhase.SETTLING,
        )
        assertEquals(VodCatalogScrollPhase.IDLE, resolved)
        assertFalse(resolvePosterMemoryOnly(resolved))
    }

    @Test
    fun `dragging and unknown scroll states keep the existing policy contract`() {
        val resolved = resolveScrollPhase(
            scrollState = scrollStateDragging,
            fallbackPhase = VodCatalogScrollPhase.SETTLING,
        )
        assertEquals(VodCatalogScrollPhase.DRAGGING, resolved)
        assertEquals(
            VodCatalogPosterLoadPolicy.allowsUncachedPosterLoad(VodCatalogScrollPhase.DRAGGING),
            !resolvePosterMemoryOnly(VodCatalogScrollPhase.DRAGGING),
        )
        assertFalse(resolvePosterMemoryOnly(VodCatalogScrollPhase.DRAGGING))
        assertEquals(
            VodCatalogScrollPhase.SETTLING,
            resolveScrollPhase(scrollState = null, fallbackPhase = VodCatalogScrollPhase.SETTLING),
        )
    }

    @Test
    fun `activation and resume never unconditionally clear memory only poster loads`() {
        val controller = read(controllerPath)

        val updateStart = controller.indexOf("private fun updatePosterLoadingForHolders(")
        val updateEnd = controller.indexOf("private fun cancelBoundPosterLoads(", updateStart)
        assertTrue("缺少 updatePosterLoadingForHolders", updateStart >= 0)
        assertTrue("缺少 cancelBoundPosterLoads", updateEnd > updateStart)
        val updateBody = controller.substring(updateStart, updateEnd)
        assertFalse(
            "激活分类不得无条件关闭 memoryOnlyPosterLoads",
            updateBody.contains("memoryOnlyPosterLoads = false"),
        )
        assertTrue(updateBody.contains("scrollState"))
        assertTrue(updateBody.contains("resolvePosterMemoryOnly(phase)"))
        assertTrue(updateBody.contains("holder.posterScrollPhase = phase"))
        assertTrue(updateBody.contains("holder.adapter.postersEnabled = shouldLoad"))
        assertTrue(updateBody.contains("cancelBoundPosterLoads(holder)"))

        val resumeStart = controller.indexOf("fun resumeVisiblePosterLoads()")
        val resumeEnd = controller.indexOf("private fun openDetail(", resumeStart)
        assertTrue("缺少 resumeVisiblePosterLoads", resumeStart >= 0)
        assertTrue("缺少 openDetail", resumeEnd > resumeStart)
        val resumeBody = controller.substring(resumeStart, resumeEnd)
        assertFalse(
            "恢复海报加载不得无条件关闭 memoryOnlyPosterLoads",
            resumeBody.contains("memoryOnlyPosterLoads = false"),
        )
        assertTrue(resumeBody.contains("scrollState"))
        assertTrue(resumeBody.contains("resolvePosterMemoryOnly(phase)"))
        assertTrue(resumeBody.contains("holder.posterScrollPhase = phase"))
    }
}
