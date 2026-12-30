package com.livetv.android.ui.vod

import com.livetv.android.domain.vod.VodWorkSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** P1-7：目录卡片局部刷新 payload 判定，避免标题/评分变化触发整项海报重绑。 */
class VodWorkAdapterTest {

    private fun work(
        id: String = "w1",
        title: String = "标题",
        poster: String = "https://img.example.test/poster.jpg",
        doubanRating: Double? = null,
    ) = VodWorkSummary(
        siteKey = "tmdb",
        workId = id,
        categoryId = "tv",
        title = title,
        posterUrl = poster,
        detailPageUrl = "",
        subtitle = "2024",
        doubanRating = doubanRating,
    )

    @Test
    fun `title or rating change uses metadata payload when poster is unchanged`() {
        assertEquals(
            PAYLOAD_REFRESH_METADATA,
            vodWorkChangePayload(work(title = "旧标题"), work(title = "新标题")),
        )
        assertEquals(
            PAYLOAD_REFRESH_METADATA,
            vodWorkChangePayload(work(doubanRating = 8.0), work(doubanRating = 8.9)),
        )
        assertNull("完全相同不得返回 payload", vodWorkChangePayload(work(), work()))
    }

    @Test
    fun `poster address or identity change forces full bind`() {
        assertNull(
            vodWorkChangePayload(
                work(poster = "https://img.example.test/old.jpg"),
                work(poster = "https://img.example.test/new.jpg"),
            ),
        )
        assertNull(
            vodWorkChangePayload(
                work(id = "a"),
                work(id = "b"),
            ),
        )
    }

    @Test
    fun `combined metadata and poster payloads are both recognized`() {
        assertTrue(
            isKnownVodWorkPayloadList(
                listOf(
                    PAYLOAD_REFRESH_METADATA,
                    VodWorkAdapter.PAYLOAD_REFRESH_POSTER,
                ),
            ),
        )
        assertTrue(
            isKnownVodWorkPayloadList(
                listOf(VodWorkAdapter.PAYLOAD_REFRESH_POSTER),
            ),
        )
        assertTrue(
            !isKnownVodWorkPayloadList(listOf("unknown")),
        )
        assertTrue(!isKnownVodWorkPayloadList(emptyList<Any>()))
    }
}
