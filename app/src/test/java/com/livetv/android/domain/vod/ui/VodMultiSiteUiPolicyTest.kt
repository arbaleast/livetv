package com.livetv.android.domain.vod.ui

import com.livetv.android.data.vod.IkanbotSiteProfile
import com.livetv.android.data.vod.Ncat22SiteProfile
import com.livetv.android.data.vod.PomoSiteProfile
import com.livetv.android.data.vod.XingfanSiteProfile
import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodMatchCandidate
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteCapabilities
import com.livetv.android.domain.vod.VodSiteEndpointConfig
import com.livetv.android.domain.vod.VodSiteError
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

/** 简化版多站 UI 纯策略离线测试：零 Android、零网络、零真实站点标识泄漏。 */
class VodMultiSiteUiPolicyTest {

    private fun registration(
        siteKey: String,
        capabilities: VodSiteCapabilities,
    ): VodSiteRegistration = VodSiteRegistration(
        profile = when (siteKey) {
            "xingfan" -> XingfanSiteProfile.profile()
            "ikanbot" -> IkanbotSiteProfile.profile()
            "ncat22" -> Ncat22SiteProfile.profile()
            "pomo" -> PomoSiteProfile.profile()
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

    private fun ref(site: String, source: String) = VodEpisodeRef(
        siteKey = site,
        workId = "w1",
        sourceId = source,
        episodeId = "e1",
        playPageUrl = "https://site.example.test/play/$site-$source-e1.html",
    )

    private fun detail(sources: VodAsyncSourcesState) = VodWorkDetail(
        siteKey = "xingfan",
        workId = "w1",
        title = "同一部作品",
        posterUrl = "https://img.example.test/w1.jpg",
        synopsis = "",
        episodes = listOf(VodEpisode("第 1 集", ref("xingfan", "src-1"))),
        sourcesState = sources,
    )

    @Test
    fun `all gate closed yields no primary and no search sites`() {
        assertNull(VodMultiSiteUiPolicy.primaryCatalogSite(emptyList()))
        assertTrue(VodMultiSiteUiPolicy.searchSiteKeys(emptyList()).isEmpty())
        assertFalse(VodMultiSiteUiPolicy.SHOW_PERSISTENT_LINE_WALL)
    }

    @Test
    fun `primary catalog prefers xingfan and only capable sites enter search`() {
        val enabled = listOf(
            registration("pomo", VodSiteCapabilities(categories = true, search = true, paging = false)),
            registration("xingfan", VodSiteCapabilities(categories = true, paging = true)),
            registration("ikanbot", VodSiteCapabilities(search = true)),
            registration("ncat22", VodSiteCapabilities(categories = true, search = true)),
        )
        assertEquals("xingfan", VodMultiSiteUiPolicy.primaryCatalogSite(enabled)?.siteKey)
        assertEquals(
            listOf("pomo", "ikanbot", "ncat22"),
            VodMultiSiteUiPolicy.searchSiteKeys(enabled),
        )
        assertTrue(VodMultiSiteUiPolicy.pagingEnabled(enabled, "xingfan"))
        assertFalse(VodMultiSiteUiPolicy.pagingEnabled(enabled, "pomo"))
    }

    @Test
    fun `exact match merges cross site results while ambiguous stays separate`() {
        val works = listOf(
            work("xingfan", "a", "同一部作品", 2024),
            work("ncat22", "b", "同一部作品", 2024),
            work("ikanbot", "c", "另一部作品", 2023),
            work("pomo", "d", "另一部作品", 2023),
        )
        val merged = VodMultiSiteUiPolicy.mergeSearchWorks(works, listOf("xingfan", "ncat22", "ikanbot", "pomo"))
        val exact = merged.works.single { it.workId == "a" }
        assertEquals(
            merged.works.map { "${it.siteKey}:${it.workId}=${it.badgeText}" }.toString(),
            "多站可播",
            exact.badgeText,
        )
        assertEquals(2, merged.works.size)
        assertTrue(merged.ambiguous.isEmpty())
    }

    @Test
    fun `ambiguous candidates are never auto merged`() {
        val works = listOf(
            work("xingfan", "a", "同名电影", 2020),
            work("ncat22", "b", "同名电影 导演剪辑版", 2020),
        )
        val merged = VodMultiSiteUiPolicy.mergeSearchWorks(works)
        assertEquals(2, merged.works.size)
        assertTrue(merged.works.none { it.badgeText == "多站可播" })
    }

    @Test
    fun `six sources states gate immediate playback strictly`() {
        val loaded = VodMultiSiteUiPolicy.sourcesView(
            detail(
                VodAsyncSourcesState.Loaded(
                    listOf(
                        VodSourceGroup(
                            sourceId = "src-1",
                            providerId = "provider-1",
                            displayName = "线路 1",
                            availability = VodSourceAvailability.AVAILABLE,
                            episodes = listOf(VodEpisode("第 1 集", ref("xingfan", "src-1"))),
                        ),
                    ),
                ),
            ),
            null,
        )
        assertTrue(loaded.canPlayImmediately)
        assertEquals(1, loaded.episodes.size)

        listOf(
            VodAsyncSourcesState.Idle,
            VodAsyncSourcesState.Loading,
            VodAsyncSourcesState.Ambiguous(listOf(VodMatchCandidate("同名电影", 2020))),
            VodAsyncSourcesState.NoMatch,
            VodAsyncSourcesState.Failed(
            VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "sources"),
        ),
        ).forEach { state ->
            val view = VodMultiSiteUiPolicy.sourcesView(detail(state), null)
            assertFalse(view.canPlayImmediately)
            assertTrue(view.episodes.isEmpty())
        }
    }

    @Test
    fun `unavailable source keeps snapshot without silent cross site jump`() {
        val view = VodMultiSiteUiPolicy.sourcesView(
            detail(
                VodAsyncSourcesState.Loaded(
                    listOf(
                        VodSourceGroup(
                            sourceId = "src-offline",
                            providerId = "provider-offline",
                            displayName = "旧线路",
                            availability = VodSourceAvailability.UNAVAILABLE,
                            episodes = emptyList(),
                        ),
                    ),
                ),
            ),
            null,
        )
        assertFalse(view.canPlayImmediately)
        assertEquals("该来源已下线", view.message)
        assertEquals(1, view.groups.size)
    }

    @Test
    fun `playback menu label shows real quality without site identifiers`() {
        assertEquals("自动", VodMultiSiteUiPolicy.playbackMenuLabel(false, null))
        assertEquals("自动（当前：1080p）", VodMultiSiteUiPolicy.playbackMenuLabel(false, "1080p"))
        assertEquals("人工（当前：720p）", VodMultiSiteUiPolicy.playbackMenuLabel(true, "720p"))
    }
}
