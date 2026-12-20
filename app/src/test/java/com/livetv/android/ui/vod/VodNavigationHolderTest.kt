package com.livetv.android.ui.vod

import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodWorkSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 进程内导航 holder 的纯 JVM 单测。
 *
 * holder 只负责“Intent 携带 token、上下文一次取出即消费”的语义，不涉及任何 Android
 * 组件；这里验证 token 唯一、一次性、跨条目隔离与剧集列表快照不被外部后续修改污染。
 */
class VodNavigationHolderTest {

    private fun work(id: String) = VodWorkSummary(
        siteKey = "xingfan",
        workId = id,
        categoryId = "tv",
        title = "作品$id",
        posterUrl = "https://img.example.com/$id.jpg",
        detailPageUrl = "https://www.example.com/vod/$id.html",
    )

    private fun episode(id: String) = VodEpisode(
        title = "第${id}集",
        ref = VodEpisodeRef(
            siteKey = "xingfan",
            workId = "w1",
            sourceId = "s1",
            episodeId = id,
            playPageUrl = "https://www.example.com/play/$id.html",
        ),
    )

    @Test
    fun detailToken_uniqueAndSingleConsume() {
        val t1 = VodNavigationHolder.storeDetail(work("a"))
        val t2 = VodNavigationHolder.storeDetail(work("b"))
        assertNotEquals(t1, t2)
        assertEquals("作品a", VodNavigationHolder.takeDetail(t1)?.title)
        assertEquals("作品b", VodNavigationHolder.takeDetail(t2)?.title)
        assertNull(VodNavigationHolder.takeDetail(t1))
        assertNull(VodNavigationHolder.takeDetail(t2))
    }

    @Test
    fun playerToken_carriesOrderedEpisodesAndSelectedRef() {
        val episodes = listOf(episode("1"), episode("2"), episode("3"))
        val selected = episodes[1].ref
        val token = VodNavigationHolder.storePlayer(work("w1"), episodes, selected)
        val ctx = VodNavigationHolder.takePlayer(token)
        assertEquals("w1", ctx?.work?.workId)
        assertEquals(3, ctx?.ordered?.size)
        assertEquals(selected, ctx?.selectedRef)
        assertNull(VodNavigationHolder.takePlayer(token))
    }

    @Test
    fun playerToken_unknownTokenReturnsNull() {
        assertNull(VodNavigationHolder.takePlayer(Long.MAX_VALUE))
        assertNull(VodNavigationHolder.takeDetail(Long.MAX_VALUE))
    }

    @Test
    fun playerToken_snapshotsEpisodeList() {
        val mutable = mutableListOf(episode("1"), episode("2"))
        val token = VodNavigationHolder.storePlayer(work("w1"), mutable, null)
        mutable.add(episode("3"))
        assertEquals(2, VodNavigationHolder.takePlayer(token)?.ordered?.size)
    }
}
