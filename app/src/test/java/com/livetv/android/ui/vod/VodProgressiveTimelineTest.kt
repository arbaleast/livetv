package com.livetv.android.ui.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 播放页导航上下文补充点击时间戳：用于四段 TTFF 阶段 A/B 的点击基准，
 * 纯数据字段不影响既有 token 一次性语义。
 */
class VodProgressiveTimelineTest {

    @Test
    fun `player token preserves click timestamp and season number`() {
        val work = com.livetv.android.domain.vod.VodWorkSummary(
            siteKey = "xingfan",
            workId = "w-ttff",
            categoryId = "tv",
            title = "计时测试",
            posterUrl = "",
            detailPageUrl = "",
        )
        val ref = com.livetv.android.domain.vod.VodEpisodeRef("xingfan", "w-ttff", "s1", "ep-3", null, "p1")
        val episode = com.livetv.android.domain.vod.VodEpisode("第3集", ref)
        val token = VodNavigationHolder.storePlayer(
            work = work,
            ordered = listOf(episode),
            selectedRef = ref,
            seasonNumber = 2,
            clickAtMs = 123456L,
        )
        val ctx = VodNavigationHolder.takePlayer(token)
        assertEquals(2, ctx?.seasonNumber)
        assertEquals(123456L, ctx?.clickAtMs)
        assertEquals(ref, ctx?.selectedRef)
        assertNotEquals(123456L, 0L)
        assertTrue(ctx?.ordered?.size == 1)
    }
}
