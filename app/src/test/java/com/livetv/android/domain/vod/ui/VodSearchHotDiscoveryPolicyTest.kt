package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VodSearchHotDiscoveryPolicyTest {

    private fun items(count: Int): List<VodSearchHotItem> =
        (1..count).map { VodSearchHotItem(title = "作品$it", year = 2024, mediaType = "movie") }

    @Test
    fun `batch count and change visibility follow six item batches`() {
        assertEquals(0, VodSearchHotDiscoveryPolicy.batchCount(0))
        assertEquals(1, VodSearchHotDiscoveryPolicy.batchCount(6))
        assertEquals(2, VodSearchHotDiscoveryPolicy.batchCount(7))
        assertEquals(3, VodSearchHotDiscoveryPolicy.batchCount(13))
        assertFalse(VodSearchHotDiscoveryPolicy.showsChange(0))
        assertFalse(VodSearchHotDiscoveryPolicy.showsChange(6))
        assertTrue(VodSearchHotDiscoveryPolicy.showsChange(7))
    }

    @Test
    fun `batch slices locally and keeps global rank starting at one`() {
        val source = items(14)
        val first = VodSearchHotDiscoveryPolicy.batch(source, 0)
        assertEquals((1..6).toList(), first.map { it.rank })
        assertEquals("作品1", first.first().value.title)

        val second = VodSearchHotDiscoveryPolicy.batch(source, 1)
        assertEquals((7..12).toList(), second.map { it.rank })

        val third = VodSearchHotDiscoveryPolicy.batch(source, 2)
        assertEquals(listOf(13, 14), third.map { it.rank })

        assertEquals(first, VodSearchHotDiscoveryPolicy.batch(source, 3))
        assertEquals(third, VodSearchHotDiscoveryPolicy.batch(source, -1))
        assertTrue(VodSearchHotDiscoveryPolicy.batch(emptyList<VodSearchHotItem>(), 0).isEmpty())
    }

    @Test
    fun `next batch cycles and stays zero when a single batch fits`() {
        assertEquals(0, VodSearchHotDiscoveryPolicy.nextBatch(0, 6))
        assertEquals(1, VodSearchHotDiscoveryPolicy.nextBatch(0, 13))
        assertEquals(2, VodSearchHotDiscoveryPolicy.nextBatch(1, 13))
        assertEquals(0, VodSearchHotDiscoveryPolicy.nextBatch(2, 13))
        assertEquals(0, VodSearchHotDiscoveryPolicy.nextBatch(7, 7))
        assertEquals(0, VodSearchHotDiscoveryPolicy.nextBatch(-1, 7))
    }

    @Test
    fun `from discovery forces media type per tab and sanitizes titles`() {
        val raw = listOf(
            VodSearchHotItem(title = "  狂飙  ", mediaType = ""),
            VodSearchHotItem(title = "狂飙", mediaType = "tv"),
            VodSearchHotItem(title = "   ", mediaType = "tv"),
            VodSearchHotItem(title = "三体\n动画", mediaType = "movie"),
        )

        val zh = VodSearchHotDiscoveryPolicy.fromDiscovery(VodSearchHotTab.ZH_HOT, raw)
        assertEquals(2, zh.size)
        assertEquals("狂飙", zh[0].title)
        assertEquals("tv", zh[0].mediaType)
        assertEquals("三体 动画", zh[1].title)

        val anime = VodSearchHotDiscoveryPolicy.fromDiscovery(
            VodSearchHotTab.ANIME,
            listOf(VodSearchHotItem(title = "灵笼", mediaType = "tv")),
        )
        assertEquals("anime", anime.single().mediaType)
    }

    @Test
    fun `snapshot fallback follows tab category mapping and dedupes across categories`() {
        val snapshots = mapOf(
            "movie" to listOf(
                VodSearchHotItem(title = "流浪地球", year = 2019),
                VodSearchHotItem(title = "  流浪地球  "),
            ),
            "tv" to listOf(
                VodSearchHotItem(title = "流浪地球", year = 2027),
                VodSearchHotItem(title = "三体", year = 2023),
            ),
            "anime" to listOf(VodSearchHotItem(title = "灵笼", year = 2019)),
        )

        val trending = VodSearchHotDiscoveryPolicy.fromSnapshots(VodSearchHotTab.TRENDING, snapshots)
        assertEquals(listOf("流浪地球", "三体"), trending.map { it.title })
        assertEquals(listOf("movie", "tv"), trending.map { it.mediaType })
        assertEquals(2019, trending.first().year)

        val zhHot = VodSearchHotDiscoveryPolicy.fromSnapshots(VodSearchHotTab.ZH_HOT, snapshots)
        assertEquals(listOf("流浪地球", "三体"), zhHot.map { it.title })
        assertEquals(listOf("tv", "tv"), zhHot.map { it.mediaType })

        val anime = VodSearchHotDiscoveryPolicy.fromSnapshots(VodSearchHotTab.ANIME, snapshots)
        assertEquals("灵笼", anime.single().title)
        assertEquals("anime", anime.single().mediaType)
    }

    @Test
    fun `subtitle combines valid year and media type label`() {
        assertEquals("2024 · 电影", VodSearchHotItem("片", 2024, "movie").subtitle)
        assertEquals("剧集", VodSearchHotItem("剧", 1800, "TV").subtitle)
        assertEquals("动漫", VodSearchHotItem("番", null, "anime").subtitle)
        assertEquals("影视", VodSearchHotItem("未知", null, "").subtitle)
    }
}
