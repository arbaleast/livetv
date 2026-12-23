package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 1 领域底座纯 Kotlin 单测：外部身份防误合、元数据归并、分季按集索引、负缓存稳定逻辑键。 */
class VodPhase1FoundationTest {

    @Test
    fun `external id merger rejects unverified mappings and prevents single id pointing to conflicting works`() {
        val unverified = VodExternalId(workId = "w1", tmdbId = "100", verified = false)
        val verifiedA = VodExternalId(workId = "w1", tmdbId = "200", verified = true)
        val verifiedComplement = VodExternalId(workId = "w1", tmdbId = "200", doubanId = "999", verified = true)
        val conflictingWork = VodExternalId(workId = "w2", tmdbId = "200", verified = true)

        val result = VodExternalIdMerger.mergeAll(
            listOf(unverified, verifiedA, verifiedComplement, conflictingWork),
        )

        assertEquals(1, result.acceptedByWorkId.size)
        val merged = result.acceptedByWorkId["w1"]
        assertNotNull(merged)
        assertEquals("200", merged?.tmdbId)
        assertEquals("999", merged?.doubanId)
        assertNull("冲突 workId 不得进入合法映射", result.acceptedByWorkId["w2"])

        val reasons = result.rejections.map { it.reason }
        assertTrue(VodExternalIdRejectReason.UNVERIFIED_MAPPING in reasons)
        assertTrue(VodExternalIdRejectReason.CONFLICTING_WORK_ID in reasons)
        assertFalse(VodExternalIdMerger.canMerge(verifiedA, conflictingWork))
    }

    @Test
    fun `metadata merger applies field priority and keeps tmdb and douban ratings strictly independent`() {
        val tmdb = VodMetadataSource(
            titleZh = "TMDB 中文名",
            originalTitle = "Original Name",
            posterUrl = "https://image.tmdb.org/t/p/w500/p.jpg",
            backdropUrl = "https://image.tmdb.org/t/p/w1280/b.jpg",
            releaseDate = "2024-05-16",
            region = "CN",
            castAndCrew = listOf("演员A", "演员B"),
            synopsis = "TMDB 简介",
            rating = 8.2,
        )
        val douban = VodMetadataSource(
            titleZh = "豆瓣中文名",
            originalTitle = "Douban Original",
            posterUrl = "https://img1.doubanio.com/view/p.jpg",
            backdropUrl = "https://img1.doubanio.com/view/b.jpg",
            releaseDate = "2024-05-01",
            region = "中国大陆",
            castAndCrew = listOf("演员B", "演员C"),
            synopsis = "豆瓣简介",
            rating = 7.4,
        )

        val merged = VodMetadataMerger.merge(tmdb = tmdb, douban = douban)
        assertNotNull(merged)
        assertEquals("中文标题豆瓣优先", "豆瓣中文名", merged?.titleZh)
        assertEquals("原名 TMDB 优先", "Original Name", merged?.originalTitle)
        assertEquals("海报 TMDB 优先", "https://image.tmdb.org/t/p/w500/p.jpg", merged?.posterUrl)
        assertEquals("背景图 TMDB 优先", "https://image.tmdb.org/t/p/w1280/b.jpg", merged?.backdropUrl)
        assertEquals("上映时间 TMDB 主", "2024-05-16", merged?.releaseDate)
        assertEquals("地区 TMDB 主", "CN", merged?.region)
        assertEquals("演职员 TMDB 主 + 豆瓣去重补充", listOf("演员A", "演员B", "演员C"), merged?.castAndCrew)
        assertEquals("TMDB 评分独立保存", 8.2, merged?.tmdbRating ?: 0.0, 0.0001)
        assertEquals("豆瓣评分独立保存", 7.4, merged?.doubanRating ?: 0.0, 0.0001)

        // 单方降级：TMDB 正常 + 豆瓣失败
        val tmdbOnly = VodMetadataMerger.merge(tmdb = tmdb, douban = null)
        assertEquals("TMDB 中文名", tmdbOnly?.titleZh)
        assertEquals(8.2, tmdbOnly?.tmdbRating ?: 0.0, 0.0001)
        assertNull(tmdbOnly?.doubanRating)

        // 单方降级：豆瓣正常 + TMDB 失败
        val doubanOnly = VodMetadataMerger.merge(tmdb = null, douban = douban)
        assertEquals("豆瓣中文名", doubanOnly?.titleZh)
        assertNull(doubanOnly?.tmdbRating)
        assertEquals(7.4, doubanOnly?.doubanRating ?: 0.0, 0.0001)
    }

    @Test
    fun `season and episode playable index isolates 40 vs 38 episodes without fabricating missing episodes`() {
        val entries = mutableListOf<Pair<VodEpisodeKey, VodPlayCandidate>>()
        for (ep in 1..40) {
            val key = VodEpisodeKey(seasonNumber = 1, episodeNumber = ep)
            entries += key to VodPlayCandidate(
                siteKey = "ikanbot",
                providerId = "ik-main",
                sourceId = "ik-src-1",
                episodeRef = VodEpisodeRef("ikanbot", "w1", "ik-src-1", "ep-$ep", "/play/w1", "ik-main"),
            )
            if (ep <= 38) {
                entries += key to VodPlayCandidate(
                    siteKey = "ncat22",
                    providerId = "nc-main",
                    sourceId = "nc-src-1",
                    episodeRef = VodEpisodeRef("ncat22", "w1", "nc-src-1", "$ep", "/play/w1-1-$ep.html", "nc-main"),
                )
            }
        }

        val season = VodSeason(seasonNumber = 1, title = "第一季", isSpecial = false)
        assertEquals(1, season.seasonNumber)
        assertFalse(season.isSpecial)

        val index = VodEpisodePlayableIndex.build(
            entries = entries,
            sitePriority = listOf("ikanbot", "ncat22", "xingfan"),
        )
        assertEquals(40, index.availableKeys().size)
        assertEquals(listOf("ikanbot", "ncat22"), index.candidatesFor(1, 38).map { it.siteKey })
        assertEquals("第 39 集仅命中来源 A，绝不补造来源 B", listOf("ikanbot"), index.candidatesFor(1, 39).map { it.siteKey })
        assertEquals(listOf("ikanbot"), index.candidatesFor(1, 40).map { it.siteKey })
        assertTrue("不存在的第 41 集返回空列表", index.candidatesFor(1, 41).isEmpty())
    }

    @Test
    fun `negative cache stable logical key rejects signed url blank providerId and pure index fallback`() {
        assertThrows(IllegalArgumentException::class.java) {
            VodLineNegativeKey("ikanbot", "https://cdn.example.test/stream.m3u8?token=abc")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VodLineNegativeKey("ikanbot", "0")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VodLineNegativeKey("ikanbot", "line-0")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VodLineNegativeKey("ikanbot", ":src1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VodLineNegativeKey.fromStableIdentity("ikanbot", "", "src1", "ep1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VodLineNegativeKey.fromStableIdentity("ikanbot", "line-2", "src1", "ep1")
        }

        val stable = VodLineNegativeKey.fromStableIdentity(
            siteKey = "ikanbot",
            providerId = "bfzym3u8",
            sourceId = "ik:w1:bfzym3u8:abcd",
            episodeId = "ep01",
            normalizedRouteKey = "hls-main",
        )
        assertEquals("ikanbot", stable.siteKey)
        assertEquals("bfzym3u8|ik:w1:bfzym3u8:abcd|ep01|hls-main", stable.lineId)
    }
}
