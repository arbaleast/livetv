package com.livetv.android.ui.vod

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Batch3 回归守卫：Hero 底图身份、局部刷新、选中态与 L1 离屏预渲染。 */
class VodContinueHeroAndEpisodeGuardTest {

    private fun read(path: String): String {
        val file = File(path)
        assertTrue("缺少文件：$path", file.isFile)
        return file.readText()
    }

    @Test
    fun `hero keeps artwork for same work and invalidates async callbacks by generation`() {
        val source = read(
            "src/main/java/com/livetv/android/ui/vod/VodContinueHeroAdapter.kt",
        )
        assertTrue(source.contains("val sameWork = boundKey == workKey"))
        assertTrue(source.contains("val sameArtwork = sameWork &&"))
        assertTrue(source.contains("if (!sameArtwork) resetArtwork()"))
        assertTrue(source.contains("if (!sameWork || !sameArtwork) applyInitialMask("))
        assertTrue(source.contains("if (!isCurrentArtwork(entry.workKey, generation)) return@load"))
        assertTrue(
            source.contains(
                "if (isCurrentArtwork(entry.workKey, generation) && blurred != null)",
            ),
        )
        assertTrue(source.contains("if (isCurrentArtwork(key, generation)) applyMaskState"))

        val recycleStart = source.indexOf("fun recycle()")
        val recycleEnd = source.indexOf("companion object", recycleStart)
        assertTrue("缺少 recycle()", recycleStart >= 0)
        assertTrue("缺少 companion object", recycleEnd > recycleStart)
        val recycle = source.substring(recycleStart, recycleEnd)
        assertTrue(recycle.contains("artworkGeneration += 1L"))
        assertTrue(recycle.contains("logoGeneration += 1L"))
        assertTrue(recycle.contains("posterLoader.cancel(backdrop)"))
        assertTrue(recycle.contains("posterLoader.cancel(blurredBackdrop)"))
        assertTrue(recycle.contains("posterLoader.cancel(fallbackPoster)"))
        assertTrue(recycle.contains("posterLoader.cancel(titleLogo)"))
    }

    @Test
    fun `hero initial mask never starts from a zero rect and defers until measured`() {
        val source = read(
            "src/main/java/com/livetv/android/ui/vod/VodContinueHeroAdapter.kt",
        )
        val start = source.indexOf("private fun applyInitialMask(")
        val end = source.indexOf("fun bindProgress(", start)
        assertTrue("缺少 applyInitialMask", start >= 0)
        assertTrue("缺少 bindProgress", end > start)
        val body = source.substring(start, end)

        assertTrue(body.contains("if (card.width > 0 && card.height > 0)"))
        assertTrue(
            "未测量时只延后到下一帧并校验 workKey/generation",
            body.contains("if (isCurrentArtwork(key, generation)) applyMaskState(card.maskRectF)"),
        )
        assertFalse("不得用空 RectF 先以零宽度错误状态闪烁", body.contains("RectF()"))
    }

    @Test
    fun `hero payload refreshes content without rebinding artwork`() {
        val source = read(
            "src/main/java/com/livetv/android/ui/vod/VodContinueHeroAdapter.kt",
        )
        assertTrue(
            source.contains(
                "payloads.contains(PAYLOAD_CONTENT) -> holder.bindContent(getItem(position))",
            ),
        )
        assertTrue(source.contains("oldEntry.title != newEntry.title -> PAYLOAD_CONTENT"))
        val start = source.indexOf("fun bindContent(")
        val end = source.indexOf("private fun bindTitleLogo(", start)
        assertTrue(start >= 0)
        assertTrue(end > start)
        val body = source.substring(start, end)
        assertFalse("文案局部刷新不得重置底图", body.contains("resetArtwork"))
        assertFalse("文案局部刷新不得重新加载底图", body.contains("posterLoader.load"))
        assertFalse("文案局部刷新不得重播初始遮罩", body.contains("applyInitialMask"))
    }

    @Test
    fun `hero outline uses the same hero card radius resource`() {
        val xml = read(
            "src/main/res/drawable/bg_vod_continue_hero_border.xml",
        )
        val dimens = read("src/main/res/values/dimens.xml")
        assertTrue(xml.contains("<corners"))
        assertTrue(xml.contains("android:radius=\"@dimen/vod_continue_hero_card_radius\""))
        assertTrue(dimens.contains("name=\"vod_continue_hero_card_radius\""))
    }

    @Test
    fun `episode selection short-circuits equal ref and never notifies whole data set`() {
        val source = read(
            "src/main/java/com/livetv/android/ui/vod/VodEpisodeAdapter.kt",
        )
        val start = source.indexOf("fun setSelected(")
        val end = source.indexOf("fun updateSourceStatuses(", start)
        assertTrue(start >= 0)
        assertTrue(end > start)
        val body = source.substring(start, end)
        assertTrue(body.contains("if (previous == ref) return"))
        assertTrue(body.contains("if (prevIdx in 0 until itemCount)"))
        assertTrue(body.contains("if (idx in 0 until itemCount)"))
        assertFalse(body.contains("notifyDataSetChanged"))
    }

    @Test
    fun `offscreen category page pre-render cannot autofill or issue network`() {
        val source = read(
            "src/main/java/com/livetv/android/ui/vod/VodCatalogPaneController.kt",
        )
        val bindStart = source.indexOf(
            "override fun onBindViewHolder(holder: CategoryPageViewHolder, position: Int)",
        )
        val recycleStart = source.indexOf("override fun onViewRecycled", bindStart)
        assertTrue(bindStart >= 0)
        assertTrue(recycleStart > bindStart)
        val bindBody = source.substring(bindStart, recycleStart)
        assertTrue(bindBody.contains("pageHolder.adapter.postersEnabled = false"))
        assertTrue(
            bindBody.contains("renderPage(categories[position].categoryId, allowAutoFill = false)"),
        )
        assertFalse(bindBody.contains("loadPage("))
        assertFalse(bindBody.contains("runNetworkLoad("))

        val renderStart = source.indexOf("private fun renderPage(")
        val renderEnd = source.indexOf("private fun onWorksCommitted(", renderStart)
        assertTrue(renderStart >= 0)
        assertTrue(renderEnd > renderStart)
        val renderBody = source.substring(renderStart, renderEnd)
        val guardIndex = renderBody.indexOf("if (!allowAutoFill && snapshot == null)")
        assertTrue(guardIndex >= 0)
        assertTrue(
            renderBody.indexOf("return", guardIndex) > guardIndex,
        )
        assertTrue(renderBody.contains("if (allowAutoFill)"))
        assertTrue(
            "只有活跃页列表提交才允许回调 auto-fill",
            renderBody.contains("holder.adapter.submitList(state.works) { onWorksCommitted(holder, categoryId) }"),
        )
        assertTrue(
            "离屏预渲染不得绑定 auto-fill 回调",
            renderBody.contains("holder.adapter.submitList(state.works)\n        }"),
        )
    }
}
