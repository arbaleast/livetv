package com.livetv.android.domain.vod.ui

import com.livetv.android.data.vod.IkanbotSiteProfile
import com.livetv.android.data.vod.Ncat22SiteProfile
import com.livetv.android.data.vod.xifang.XifangSiteProfile
import com.livetv.android.data.vod.XingfanSiteProfile
import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodSiteCapabilities
import com.livetv.android.domain.vod.VodSiteEndpointConfig
import com.livetv.android.domain.vod.VodSiteRegistration
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodSourceGroup
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 新架构点播 UI 纯策略离线测试：乐观可点 L2 与纯自动 L3 文案契约。 */
class VodMultiSiteUiPolicyTest {

    private fun registration(
        siteKey: String,
        capabilities: VodSiteCapabilities,
    ): VodSiteRegistration = VodSiteRegistration(
        profile = when (siteKey) {
            "xingfan" -> XingfanSiteProfile.profile()
            "ikanbot" -> IkanbotSiteProfile.profile()
            "ncat22" -> Ncat22SiteProfile.profile()
            "xifang" -> XifangSiteProfile.profile()
            else -> error("unexpected test site: $siteKey")
        },
        endpoint = VodSiteEndpointConfig(baseUrl = "https://fixture.invalid"),
        capabilities = capabilities,
    )

    private fun work(site: String, id: String, title: String, year: Int) = VodWorkSummary(
        siteKey = site,
        workId = id,
        categoryId = "cat",
        title = title,
        posterUrl = "https://img.example.test/$site-$id.jpg",
        detailPageUrl = "https://site.example.test/detail/$site-$id.html",
        year = year,
    )

    private fun ref(site: String, source: String, ep: String = "e1") = VodEpisodeRef(
        siteKey = site,
        workId = "w1",
        sourceId = source,
        episodeId = ep,
        playPageUrl = null,
    )

    @Test
    fun `all gate closed yields no primary and no search sites`() {
        assertNull(VodMultiSiteUiPolicy.primaryCatalogSite(emptyList()))
        assertTrue(VodMultiSiteUiPolicy.searchSiteKeys(emptyList()).isEmpty())
    }

    @Test
    fun `primary catalog prefers xingfan and only capable sites enter search`() {
        val enabled = listOf(
            registration("xifang", VodSiteCapabilities(categories = true, search = true, paging = false)),
            registration("xingfan", VodSiteCapabilities(categories = true, paging = true)),
            registration("ikanbot", VodSiteCapabilities(search = true)),
            registration("ncat22", VodSiteCapabilities(categories = true, search = true)),
        )
        assertEquals("xingfan", VodMultiSiteUiPolicy.primaryCatalogSite(enabled)?.siteKey)
        assertEquals(
            listOf("xifang", "ikanbot", "ncat22"),
            VodMultiSiteUiPolicy.searchSiteKeys(enabled),
        )
        assertTrue(VodMultiSiteUiPolicy.pagingEnabled(enabled, "xingfan"))
        assertFalse(VodMultiSiteUiPolicy.pagingEnabled(enabled, "xifang"))
    }

    @Test
    fun `exact match merges cross site results while ambiguous stays separate`() {
        val works = listOf(
            work("xingfan", "a", "同一部作品", 2024),
            work("ncat22", "b", "同一部作品", 2024),
            work("ikanbot", "c", "另一部作品", 2023),
            work("xifang", "d", "另一部作品", 2023),
        )
        val merged = VodMultiSiteUiPolicy.mergeSearchWorks(works, listOf("xingfan", "ncat22", "ikanbot", "xifang"))
        val exact = merged.works.single { it.workId == "a" }
        assertEquals("多站可播", exact.badgeText)
        assertEquals(2, merged.works.size)
        assertTrue(merged.ambiguous.isEmpty())
    }

    @Test
    fun `l2 seasons are optimistically clickable without unverified badges or source groups`() {
        val detail = VodWorkDetail(
            siteKey = "tmdb",
            workId = "100",
            title = "测试剧集",
            posterUrl = "https://img.example.test/100.jpg",
            synopsis = "简介",
            seasons = listOf(
                VodSeason(
                    seasonNumber = 1,
                    title = "第 1 季",
                    episodes = listOf(VodEpisode("第 1 集", ref("tmdb", "s1", "s1e1"))),
                ),
                VodSeason(
                    seasonNumber = 2,
                    title = "第 2 季",
                    episodes = listOf(
                        VodEpisode("第 1 集", ref("tmdb", "s2", "s2e1")),
                        VodEpisode("第 2 集", ref("tmdb", "s2", "s2e2")),
                    ),
                ),
            ),
            tmdbRating = 8.4,
            doubanRating = 8.9,
        )

        val s1 = VodMultiSiteUiPolicy.sourcesView(detail, activeSeasonNumber = 1)
        assertTrue(s1.canPlayImmediately)
        assertEquals(1, s1.episodes.size)
        assertTrue("L2 不暴露多源分组", s1.groups.isEmpty())
        assertNull(s1.message)

        val s2 = VodMultiSiteUiPolicy.sourcesView(detail, activeSeasonNumber = 2)
        assertTrue(s2.canPlayImmediately)
        assertEquals(2, s2.episodes.size)
    }

    @Test
    fun `unverified source state never blocks optimistic playback or shows unverified copy`() {
        val detail = VodWorkDetail(
            siteKey = "tmdb",
            workId = "200",
            title = "测试电影",
            posterUrl = "",
            synopsis = "",
            sourcesState = VodAsyncSourcesState.Loaded(
                listOf(
                    VodSourceGroup(
                        sourceId = "s1",
                        providerId = "p1",
                        displayName = "线路",
                        availability = VodSourceAvailability.UNVERIFIED,
                        episodes = listOf(VodEpisode("正片", ref("tmdb", "s1"))),
                    ),
                ),
            ),
        )
        val view = VodMultiSiteUiPolicy.sourcesView(detail, activeSeasonNumber = null)
        assertTrue(view.canPlayImmediately)
        assertNull(view.message)
        assertEquals(1, view.episodes.size)
    }

    @Test
    fun `l3 skip label and readonly source summary expose no raw site identifiers`() {
        assertEquals("换一条", VodMultiSiteUiPolicy.SKIP_CURRENT_LINE_LABEL)
        assertEquals("当前来源：星帆 · 1080p", VodMultiSiteUiPolicy.readonlySourceSummary("星帆", "1080p"))
        assertEquals("当前来源：星帆", VodMultiSiteUiPolicy.readonlySourceSummary("星帆", null))
        assertNull(VodMultiSiteUiPolicy.readonlySourceSummary(null, null))
    }
}
