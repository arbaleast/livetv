package com.livetv.android.ui.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 海报局部刷新与卡片复用判定：覆盖 payload 轻量绑定、同 URL 不回退占位与不同 URL 必重置。 */
class VodPosterRefreshReuseTest {

    private fun state(
        siteKey: String = "tmdb",
        url: String = "https://img.example/a.jpg",
        width: Int = 300,
        height: Int = 450,
        displayed: Boolean = true,
    ) = VodPosterTargetState(siteKey, url, width, height, displayed)

    @Test
    fun `poster payload only routes partial bind and other payloads route full bind`() {
        assertTrue(VodWorkAdapter.isPosterRefreshOnly(listOf(VodWorkAdapter.PAYLOAD_REFRESH_POSTER)))
        assertFalse("空 payload 必须走全量绑定", VodWorkAdapter.isPosterRefreshOnly(emptyList()))
        assertFalse(
            "混合 payload 不得只刷新海报",
            VodWorkAdapter.isPosterRefreshOnly(listOf(VodWorkAdapter.PAYLOAD_REFRESH_POSTER, "other")),
        )
    }

    @Test
    fun `same displayed target skips reload and keeps current drawable`() {
        assertEquals(
            VodPosterReuseAction.SKIP,
            VodPosterReusePolicy.decide(
                state(displayed = true),
                "tmdb",
                "https://img.example/a.jpg",
                300,
                450,
            ),
        )
    }

    @Test
    fun `same pending target keeps existing drawable without placeholder reset`() {
        assertEquals(
            VodPosterReuseAction.LOAD_KEEP_EXISTING,
            VodPosterReusePolicy.decide(
                state(displayed = false),
                "tmdb",
                "https://img.example/a.jpg",
                300,
                450,
            ),
        )
    }

    @Test
    fun `recycled view with new url or size must reset placeholder`() {
        assertEquals(
            "复用为新作品 URL 必须重置占位图",
            VodPosterReuseAction.LOAD_RESET,
            VodPosterReusePolicy.decide(state(), "tmdb", "https://img.example/b.jpg", 300, 450),
        )
        assertEquals(
            "跨站点即使 URL 相同也必须重置",
            VodPosterReuseAction.LOAD_RESET,
            VodPosterReusePolicy.decide(state(), "other", "https://img.example/a.jpg", 300, 450),
        )
        assertEquals(
            "目标尺寸变化需要按新尺寸重新取样",
            VodPosterReuseAction.LOAD_RESET,
            VodPosterReusePolicy.decide(state(), "tmdb", "https://img.example/a.jpg", 420, 630),
        )
        assertEquals(
            "没有目标标记的视图必须按新目标重置",
            VodPosterReuseAction.LOAD_RESET,
            VodPosterReusePolicy.decide(null, "tmdb", "https://img.example/a.jpg", 300, 450),
        )
    }

    @Test
    fun `adapter partial bind and recycled target reset are wired`() {
        val adapter = read("src/main/java/com/livetv/android/ui/vod/VodWorkAdapter.kt")
        assertTrue(
            "payload 分支必须走已知 payload 局部绑定，不得触发全量 bind",
            adapter.contains("isKnownVodWorkPayloadList(payloads)"),
        )
        assertTrue(
            "元数据 payload 只更新文本/角标",
            adapter.contains("holder.bindMetadata(work)"),
        )
        assertTrue(
            "海报 payload 只更新图片",
            adapter.contains("holder.bindPoster(work)"),
        )
        assertTrue(
            "回收时必须清空目标标记，避免占位图被误判为已展示",
            adapter.contains("posterLoader.reset(holder.binding.vodWorkPoster)"),
        )
        val loader = read("src/main/java/com/livetv/android/ui/vod/VodPosterLoader.kt")
        assertTrue("取消订阅需保留目标标记与当前 Drawable", loader.contains("fun cancel(view: ImageView)"))
        assertTrue("回收需提供清空目标标记入口", loader.contains("fun reset(view: ImageView)"))
    }

    private fun read(path: String): String {
        val file = File(path)
        assertTrue("缺少文件：$path", file.isFile)
        return file.readText(Charsets.UTF_8)
    }
}
