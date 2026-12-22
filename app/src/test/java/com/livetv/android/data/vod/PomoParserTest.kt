package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodMatchStatus
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSourceAvailability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PomoParserTest {

    private fun resource(name: String): String =
        requireNotNull(javaClass.classLoader?.getResource("vod/pomo/$name")) {
            "missing fixture: $name"
        }.readText()

    private fun catalogSuccess(result: PomoCatalogParseResult): PomoCatalogPage =
        (result as PomoCatalogParseResult.Success).page

    private fun detailSuccess(result: PomoDetailParseResult): PomoDetailMetadata =
        (result as PomoDetailParseResult.Success).metadata

    private fun searchSuccess(result: PomoAutoSearchParseResult): PomoAutoSearchPage =
        (result as PomoAutoSearchParseResult.Success).page

    private fun autoDetailSuccess(result: PomoAutoDetailParseResult): PomoAutoDetailPage =
        (result as PomoAutoDetailParseResult.Success).page

    private fun playbackSuccess(result: PomoPlaybackParseResult): PomoPlaybackPage {
        require(result is PomoPlaybackParseResult.Success) { "unexpected playback result: $result" }
        return result.page
    }

    @Test
    fun `catalog parses works skips duplicates and invalid cards and builds page cursor`() {
        val page = catalogSuccess(
            PomoParser.parseCatalogPage(
                resource("catalog_movie_hot.html"),
                PomoSiteProfile.CATEGORY_DIANSHIJU,
            ),
        )
        assertEquals(listOf("1001", "1002"), page.works.map { it.workId })
        assertEquals("2", page.nextPageCursor)
        assertTrue(page.hasMore)
        assertEquals(2, page.skippedCardCount)
        assertEquals(0, page.rejectedPosterCount)
        assertEquals("https://img.pomo-fixture.example/posters/1001.jpg", page.works.first().posterUrl)
        assertEquals("https://pomo.mom/1001", page.works.first().detailPageUrl)

        val tv = catalogSuccess(
            PomoParser.parseCatalogPage(
                resource("catalog_tv_hot.html"),
                PomoSiteProfile.CATEGORY_HUAYURM,
                currentCursor = "2",
            ),
        )
        assertEquals("3", tv.nextPageCursor)
        assertEquals("https://img.pomo-fixture.example/posters/2001.jpg", tv.works.single().posterUrl)
        val anime = catalogSuccess(
            PomoParser.parseCatalogPage(
                resource("catalog_anime_hot.html"),
                PomoSiteProfile.CATEGORY_DONGHUADADIANY,
            ),
        )
        assertEquals(2, anime.works.size)
        assertFalse(anime.hasMore)
        assertNull(anime.nextPageCursor)
    }

    @Test
    fun `catalog rejects malformed cursor and unknown category`() {
        val badCursor = PomoParser.parseCatalogPage(
            resource("catalog_movie_hot.html"),
            PomoSiteProfile.CATEGORY_DIANSHIJU,
            currentCursor = "page-two",
        )
        assertTrue(badCursor is PomoCatalogParseResult.Failure)

        val badCategory = PomoParser.parseCatalogPage(
            resource("catalog_movie_hot.html"),
            "unknown",
        )
        assertEquals(
            VodSiteError.ContractMismatch(VodRequestStage.CATALOG, "category"),
            (badCategory as PomoCatalogParseResult.Failure).error,
        )
    }

    @Test
    fun `detail extracts metadata and keeps netdisk links outside playable groups`() {
        val metadata = detailSuccess(
            PomoParser.parseDetailPage(resource("detail_multi_source.html"), "2001"),
        )
        assertEquals("2001", metadata.workId)
        assertEquals("合成多来源剧集", metadata.title)
        assertEquals(2024, metadata.year)
        assertEquals("大陆", metadata.area)
        assertEquals(listOf("剧情", "悬疑"), metadata.genres)
        assertEquals("https://img.pomo-fixture.example/posters/2001.jpg", metadata.posterUrl)
        assertEquals("这是脱敏合成简介，仅用于离线解析测试。", metadata.synopsis)
        assertEquals(2, metadata.netdiskLinks.size)
        assertTrue(metadata.netdiskLinks.any { it.startsWith("https://pan.fixture.example/") })
        assertTrue(metadata.netdiskLinks.any { it.startsWith("magnet:") })

        val reordered = detailSuccess(
            PomoParser.parseDetailPage(resource("detail_reordered.html"), "2002"),
        )
        assertEquals("合成重排详情", reordered.title)
        assertEquals(2023, reordered.year)
        assertEquals("香港", reordered.area)
        assertEquals(listOf("动作"), reordered.genres)
        assertEquals("重排后的合成简介。", reordered.synopsis)
        assertEquals("https://img.pomo-fixture.example/posters/2002.jpg", reordered.posterUrl)
    }

    @Test
    fun `detail without title is a contract failure`() {
        val result = PomoParser.parseDetailPage(resource("detail_missing_title.html"), "2003")
        assertEquals(
            VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "title"),
            (result as PomoDetailParseResult.Failure).error,
        )
    }

    @Test
    fun `auto search supports items and data routes and feeds matcher decisions`() {
        val fengbao = searchSuccess(PomoParser.parseAutoSearch(resource("search_fengbao.json")))
        assertEquals(1, fengbao.entries.size)
        assertEquals("fengbao", fengbao.entries.single().providerId)
        assertEquals("f1001", fengbao.entries.single().sourceRecordId)
        assertEquals(
            "https://img.pomo-fixture.example/posters/1001.jpg",
            fengbao.entries.single().display.posterUrl,
        )

        val routes = searchSuccess(PomoParser.parseAutoSearch(resource("search_data_routes.json")))
        assertEquals("fengbao", routes.entries.single().providerId)

        val ambiguous = searchSuccess(PomoParser.parseAutoSearch(resource("search_ambiguous.json")))
        val target = com.livetv.android.domain.vod.VodMatchCandidate(
            title = "合成多来源剧集",
            year = 2024,
        )
        val decision = PomoMatcher.match(target, ambiguous.entries)
        assertEquals(VodMatchStatus.AMBIGUOUS, decision.status)
        assertNull(decision.selected)

        val notFound = searchSuccess(PomoParser.parseAutoSearch(resource("search_not_found.json")))
        assertEquals(VodMatchStatus.NOT_FOUND, PomoMatcher.match(target, notFound.entries).status)
    }

    @Test
    fun `aggregate search entries with multiple providers keep stable provider identity`() {
        val page = searchSuccess(PomoParser.parseAutoSearch(resource("search_fengbao_tiantang.json")))
        assertEquals(listOf("fengbao", "tiantang").sorted(), page.entries.map { it.providerId }.sorted())
        val exact = PomoMatcher.match(
            com.livetv.android.domain.vod.VodMatchCandidate(
                title = "合成多来源剧集",
                year = 2024,
                area = "大陆",
            ),
            page.entries,
        )
        assertEquals(VodMatchStatus.EXACT_MATCH, exact.status)
        assertEquals(2, exact.selectedSources.size)
    }

    @Test
    fun `fengbao auto detail yields direct hls with empty play page and stable route ids`() {
        val base = autoDetailSuccess(PomoParser.parseAutoDetail(resource("auto_detail_fengbao.json"), "1001"))
        val source = base.sources.single()
        assertEquals("fengbao", source.providerId)
        assertEquals(2, source.groups.size)
        val main = source.groups.single { it.displayName == "暴风主线" }
        assertEquals(2, main.episodes.size)
        assertTrue(main.episodes.all { it.ref.playPageUrl == null })
        assertFalse(main.episodes.any { it.ref.playPageUrl?.endsWith(".m3u8") == true })
        assertEquals("https://media.pomo-fixture.example/fengbao/main-ep1.m3u8", source.directMediaByEpisode[PomoParser.mediaKey(main.sourceId, main.episodes.first().ref.episodeId)])
        assertEquals(VodSourceAvailability.AVAILABLE, main.availability)

        val reordered = autoDetailSuccess(PomoParser.parseAutoDetail(resource("auto_detail_fengbao_reordered.json"), "1001"))
        val reorderedMain = reordered.sources.single().groups.single { it.displayName == "暴风主线" }
        assertEquals(main.sourceId, reorderedMain.sourceId)
        assertEquals(
            main.episodes.map { it.ref.episodeId }.sorted(),
            reorderedMain.episodes.map { it.ref.episodeId }.sorted(),
        )

        val deleted = autoDetailSuccess(PomoParser.parseAutoDetail(resource("auto_detail_fengbao_deleted.json"), "1001"))
        val deletedMain = deleted.sources.single().groups.single { it.displayName == "暴风主线" }
        assertEquals(main.sourceId, deletedMain.sourceId)
        assertEquals(
            main.episodes.map { it.ref.episodeId }.sorted(),
            deletedMain.episodes.map { it.ref.episodeId }.sorted(),
        )
    }

    @Test
    fun `missing episode is not fabricated and marks group degraded`() {
        val page = autoDetailSuccess(PomoParser.parseAutoDetail(resource("auto_detail_fengbao_missing_episode.json"), "1001"))
        val source = page.sources.single()
        val group = source.groups.single()
        assertEquals(listOf("第1集", "第3集"), group.episodes.map { it.title })
        assertTrue(group.episodes.none { it.title == "第2集" })
        assertEquals(VodSourceAvailability.DEGRADED, group.availability)
        assertTrue((source.skippedEpisodeCount) > 0)
    }

    @Test
    fun `netdisk and magnet links never enter playable episodes`() {
        val page = autoDetailSuccess(PomoParser.parseAutoDetail(resource("auto_detail_fengbao_netdisk.json"), "1001"))
        val source = page.sources.single()
        val group = source.groups.single()
        assertEquals(1, group.episodes.size)
        assertEquals("第1集", group.episodes.single().title)
        assertTrue(group.episodes.none { it.ref.playPageUrl?.contains("pan.fixture.example") == true })
        assertTrue(source.directMediaByEpisode.values.all { it.startsWith("https://") && it.endsWith(".m3u8") })
        assertFalse(source.directMediaByEpisode.values.any { it.contains("pan.fixture.example") || it.startsWith("magnet:") })
        assertEquals(VodSourceAvailability.DEGRADED, group.availability)
    }

    @Test
    fun `xigua auto detail keeps non signed play page references and no direct media`() {
        val page = autoDetailSuccess(PomoParser.parseAutoDetail(resource("auto_detail_xigua.json"), "1001"))
        val source = page.sources.single()
        assertEquals("xigua", source.providerId)
        val group = source.groups.single()
        assertEquals(2, group.episodes.size)
        assertTrue(group.episodes.all { it.ref.playPageUrl!!.startsWith("https://pomo-fixture.example/?plugin=plyr_player&gid=") })
        assertTrue(group.episodes.none { it.ref.playPageUrl!!.endsWith(".m3u8") })
        assertTrue(source.directMediaByEpisode.isEmpty())
        assertEquals(VodSourceAvailability.AVAILABLE, group.availability)
    }

    @Test
    fun `tiantang is geo unavailable and feifan is unverified and never playable`() {
        val tiantang = autoDetailSuccess(PomoParser.parseAutoDetail(resource("auto_detail_tiantang.json"), "1001"))
        val tiantangSource = tiantang.sources.single()
        val tiantangGroup = tiantangSource.groups.single()
        assertEquals(VodSourceAvailability.UNAVAILABLE, tiantangGroup.availability)
        assertTrue(tiantangGroup.episodes.isEmpty())
        assertEquals(VodSiteError.GeoOrRoleBlocked, tiantangSource.error)

        val feifan = autoDetailSuccess(PomoParser.parseAutoDetail(resource("auto_detail_feifan.json"), "1001"))
        val feifanSource = feifan.sources.single()
        val feifanGroup = feifanSource.groups.single()
        assertEquals(VodSourceAvailability.UNVERIFIED, feifanGroup.availability)
        assertTrue(feifanGroup.episodes.isEmpty())
        assertEquals(VodSiteError.EmptyPlayableSources, feifanSource.error)
        assertFalse(feifanGroup.availability == VodSourceAvailability.AVAILABLE ||
            feifanGroup.availability == VodSourceAvailability.DEGRADED)
    }

    @Test
    fun `data routes shape and mixed sources are parsed without scan order ambiguity`() {
        val routes = autoDetailSuccess(PomoParser.parseAutoDetail(resource("auto_detail_data_routes.json"), "2001"))
        val routeSource = routes.sources.single()
        assertEquals("fengbao", routeSource.providerId)
        assertEquals(1, routeSource.groups.single().episodes.size)

        val mixed = autoDetailSuccess(PomoParser.parseAutoDetail(resource("auto_detail_mixed.json"), "1001"))
        assertEquals(listOf("fengbao", "xigua"), mixed.sources.map { it.providerId })
        assertNull(mixed.sources.first().groups.single().episodes.single().ref.playPageUrl)
        assertTrue(mixed.sources[1].groups.single().episodes.single().ref.playPageUrl!!.startsWith("https://pomo-fixture.example/?plugin=plyr_player&gid="))
    }

    @Test
    fun `malformed aggregate payloads fail with contract errors`() {
        val malformed = PomoParser.parseAutoDetail("{", "1001")
        assertEquals(
            VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "json"),
            (malformed as PomoAutoDetailParseResult.Failure).error,
        )
        val empty = PomoParser.parseAutoDetail("{\"code\":0,\"data\":{}}", "1001")
        assertEquals(
            VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "sources"),
            (empty as PomoAutoDetailParseResult.Failure).error,
        )
    }

    @Test
    fun `playback page extracts inline hls and distinguishes missing source from contract failure`() {
        val inline = playbackSuccess(PomoParser.parsePlaybackPage(resource("play_inline.html"), "1001"))
        assertTrue(inline.hasDbContent)
        assertEquals("https://media.pomo-fixture.example/xigua/master.m3u8", inline.inlineMediaUrl)
        assertFalse(inline.requiresAggregateSources)

        val obfuscated = playbackSuccess(PomoParser.parsePlaybackPage(resource("play_obfuscated.html"), "1002"))
        assertEquals("https://media.pomo-fixture.example/xigua/obfuscated.m3u8", obfuscated.inlineMediaUrl)

        val missing = playbackSuccess(PomoParser.parsePlaybackPage(resource("play_missing_source.html"), "1003"))
        assertFalse(missing.hasDbContent)
        assertNull(missing.inlineMediaUrl)
        assertTrue(missing.requiresAggregateSources)

        assertEquals(
            VodSiteError.GeoOrRoleBlocked,
            (PomoParser.parsePlaybackPage(resource("play_geo_blocked.html"), "1004") as PomoPlaybackParseResult.Failure).error,
        )
        assertEquals(
            VodSiteError.ContractMismatch(VodRequestStage.PLAYBACK_PAGE, "mediaUrl"),
            (PomoParser.parsePlaybackPage(resource("play_malformed_source.html"), "1005") as PomoPlaybackParseResult.Failure).error,
        )
    }

    @Test
    fun `source ids round trip and malformed ids are rejected`() {
        val sourceId = PomoParser.sourceId("fengbao", "暴风影音", "f1001", "main")
        val handle = PomoParser.parseSourceId(sourceId)
        assertNotNull(handle)
        assertEquals("fengbao", handle?.providerId)
        assertEquals("暴风影音", handle?.sourceName)
        assertEquals("f1001", handle?.recordId)
        assertEquals("main", handle?.routeKey)
        assertNull(PomoParser.parseSourceId("v1|bad"))
        assertNull(PomoParser.parseSourceId(null))
        assertEquals("source|episode", PomoParser.mediaKey("source", "episode"))
    }

    @Test
    fun `search parser reads same site cards and rejects off site links`() {
        val result = PomoParser.parseSearchPage(
            html = resource("search_page.html"),
            baseUrl = "https://pomo.mom",
        ) as PomoSearchParseResult.Success

        assertEquals(2, result.page.works.size)
        assertEquals(0, result.page.skippedCardCount)
        val first = result.page.works.first()
        assertEquals("198", first.workId)
        assertEquals("流浪地球", first.title)
        assertEquals("search", first.categoryId)
        assertEquals("https://pomo.mom/198", first.detailPageUrl)
        assertEquals("https://img.example.test/pomo/198.webp", first.posterUrl)
        assertFalse(result.page.works.any { it.workId == "1" })
    }
}
