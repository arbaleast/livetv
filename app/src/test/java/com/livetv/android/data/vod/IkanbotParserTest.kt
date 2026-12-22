package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodSourceGroup
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A1-1 ikanbot 解析器纯离线单测。
 *
 * Fixture 全部位于 `app/src/test/resources/vod/ikanbot/`，只含合成数据，无网络调用。
 */
class IkanbotParserTest {

    private fun fixture(name: String): String =
        File("src/test/resources/vod/ikanbot/$name").readText(Charsets.UTF_8)

    private fun catalog(html: String, category: String = IkanbotSiteProfile.CATEGORY_MOVIE) =
        IkanbotParser.parseCatalogPage(
            html = html,
            siteKey = IkanbotSiteProfile.SITE_KEY,
            categoryId = category,
            pageCursor = null,
            baseUrl = IkanbotSiteProfile.BASE_URL,
        )

    @Test
    fun `catalog parser returns works, poster, skipped card and next cursor`() {
        val page = catalog(fixture("catalog_movie_hot.html"))

        assertEquals(2, page.works.size)
        assertEquals(1, page.skippedCardCount)
        assertEquals(0, page.rejectedPosterCount)
        assertEquals("p-2", page.nextPageCursor)
        assertTrue(page.hasMore)

        val first = page.works[0]
        assertEquals("ikanbot", first.siteKey)
        assertEquals("movie-1001", first.workId)
        assertEquals("movie", first.categoryId)
        assertEquals("示例电影一 & 测试", first.title)
        assertEquals("https://img.example.test/poster/movie-1001.jpg", first.posterUrl)
        assertEquals("/play/movie-1001", first.detailPageUrl)

        val second = page.works[1]
        assertEquals("movie-1002", second.workId)
        assertEquals("示例电影二", second.title)
        assertEquals("https://img.example.test/poster/movie-1002.jpg", second.posterUrl)

        val cursorPage = page.toCursorPageResult()
        assertEquals(page.works, cursorPage.items)
        assertEquals("p-2", cursorPage.nextCursor)
        assertTrue(cursorPage.hasMore)
    }

    @Test
    fun `tv catalog and second page pagination are handled offline`() {
        val tvPage = catalog(fixture("catalog_tv_hot.html"), IkanbotSiteProfile.CATEGORY_TV)
        assertEquals(2, tvPage.works.size)
        assertEquals("tv-2001", tvPage.works[0].workId)
        assertEquals("tv", tvPage.works[0].categoryId)
        assertEquals("示例剧集一", tvPage.works[0].title)
        assertEquals("p-2", tvPage.nextPageCursor)
        assertTrue(tvPage.hasMore)

        val secondPage = catalog(fixture("catalog_movie_page2.html"))
        assertEquals(1, secondPage.works.size)
        assertEquals("movie-2001", secondPage.works[0].workId)
        assertNull(secondPage.nextPageCursor)
        assertFalse(secondPage.hasMore)

        assertEquals("p-2", IkanbotParser.encodePageCursor(2))
        assertNull(IkanbotParser.encodePageCursor(1))
        assertEquals(1, IkanbotParser.decodePageCursor(null))
        assertEquals(2, IkanbotParser.decodePageCursor("p-2"))
        assertEquals(
            2,
            IkanbotParser.decodePageCursor(
                "https://www2.ikanbot.com/hot/index-movie-热门-p-2.html",
            ),
        )
        assertEquals(
            "p-2",
            IkanbotParser.pageCursorFromUrl(
                "https://www2.ikanbot.com/hot/index-movie-热门-p-2.html",
            ),
        )
        assertNull(
            IkanbotParser.pageCursorFromUrl(
                "https://www2.ikanbot.com/hot/index-movie-热门.html",
            ),
        )
        assertThrows(IllegalArgumentException::class.java) {
            IkanbotParser.decodePageCursor("p-1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            IkanbotParser.encodePageCursor(0)
        }
    }

    @Test
    fun `detail parser returns movie and tv metadata with e token`() {
        val movie = IkanbotParser.parsePlayDetail(
            fixture("play_detail_movie.html"),
            "movie-1001",
        ) as IkanbotDetailResult.Success
        assertEquals("movie-1001", movie.detail.videoId)
        assertEquals(1, movie.detail.mType)
        assertEquals("示例电影一", movie.detail.title)
        assertEquals("synthetic-token-movie", movie.detail.eToken)

        val tv = IkanbotParser.parsePlayDetail(
            fixture("play_detail_tv.html"),
            "tv-2001",
        ) as IkanbotDetailResult.Success
        assertEquals("tv-2001", tv.detail.videoId)
        assertEquals(2, tv.detail.mType)
        assertEquals("示例剧集一", tv.detail.title)
        assertEquals("synthetic-token-tv", tv.detail.eToken)
    }

    @Test
    fun `detail parser reports missing mtype and mismatched video id`() {
        val missing = IkanbotParser.parsePlayDetail(
            fixture("play_detail_missing_mtype.html"),
            "tv-2001",
        ) as IkanbotDetailResult.Failure
        val error = missing.error as VodSiteError.ContractMismatch
        assertEquals(VodRequestStage.DETAIL, error.stage)
        assertEquals("mtype", error.missingField)

        val mismatched = IkanbotParser.parsePlayDetail(
            fixture("play_detail_movie.html"),
            "movie-9999",
        ) as IkanbotDetailResult.Failure
        val mismatchError = mismatched.error as VodSiteError.ContractMismatch
        assertEquals(VodRequestStage.DETAIL, mismatchError.stage)
        assertEquals("current_id", mismatchError.missingField)
    }

    @Test
    fun `resolve parser keeps duplicate providers separate and builds play refs`() {
        val success = IkanbotParser.parseGetResN(
            fixture("getResN_multi_entry.json"),
            requestedVideoId = "work-1",
            siteKey = IkanbotSiteProfile.SITE_KEY,
            baseUrl = IkanbotSiteProfile.BASE_URL,
        ) as IkanbotResolveParseResult.Success

        assertEquals(3, success.groups.size)
        assertTrue(success.itemErrors.isEmpty())
        assertEquals(0, success.skippedEpisodeCount)

        val first = success.groups[0]
        assertTrue(first.sourceId.matches(Regex("""siteA:work-1:线路一:[0-9a-f]{16}""")))
        assertEquals("线路一", first.providerId)
        assertEquals("线路一", first.displayName)
        assertEquals(VodSourceAvailability.AVAILABLE, first.availability)
        assertEquals(2, first.episodes.size)
        assertEquals("第1集", first.episodes[0].title)
        assertEquals("第2集", first.episodes[1].title)
        assertEquals(
            "https://cdn.example.test/multi/line-a-1.m3u8",
            first.episodes[0].ref.episodeId,
        )
        assertEquals(
            "https://cdn.example.test/multi/line-a-2.m3u8",
            first.episodes[1].ref.episodeId,
        )

        val ref = first.episodes[0].ref
        assertEquals("ikanbot", ref.siteKey)
        assertEquals("work-1", ref.workId)
        assertEquals(first.sourceId, ref.sourceId)
        assertEquals("线路一", ref.providerId)
        assertEquals("/play/work-1", ref.playPageUrl)
        assertFalse(ref.playPageUrl!!.contains("?"))
        assertEquals(
            "https://cdn.example.test/multi/line-a-1.m3u8?token=alpha",
            success.mediaUrl(first.sourceId, first.episodes[0].ref.episodeId),
        )
        assertEquals(
            "https://cdn.example.test/multi/line-a-2.m3u8?token=beta",
            success.mediaUrl(first.sourceId, first.episodes[1].ref.episodeId),
        )

        val duplicate = success.groups[1]
        assertEquals("线路一", duplicate.providerId)
        assertNotEquals(first.sourceId, duplicate.sourceId)
        assertTrue(duplicate.sourceId.startsWith("siteA:work-1:线路一:"))
        assertEquals(
            "https://cdn.example.test/multi/line-b-1.m3u8",
            duplicate.episodes[0].ref.episodeId,
        )

        val third = success.groups[2]
        assertEquals("暴风", third.providerId)
        assertTrue(third.sourceId.matches(Regex("""siteA:work-1:暴风:[0-9a-f]{16}""")))
        assertEquals(
            "https://cdn.example.test/multi/line-c-2.m3u8",
            third.episodes[1].ref.episodeId,
        )
    }

    @Test
    fun `source id ignores item order sibling additions and episode order`() {
        val baseline = IkanbotParser.parseGetResN(
            fixture("getResN_multi_entry.json"),
            requestedVideoId = "work-1",
            siteKey = IkanbotSiteProfile.SITE_KEY,
            baseUrl = IkanbotSiteProfile.BASE_URL,
        ) as IkanbotResolveParseResult.Success
        val reordered = IkanbotParser.parseGetResN(
            fixture("getResN_multi_entry_reordered.json"),
            requestedVideoId = "work-1",
            siteKey = IkanbotSiteProfile.SITE_KEY,
            baseUrl = IkanbotSiteProfile.BASE_URL,
        ) as IkanbotResolveParseResult.Success
        val pruned = IkanbotParser.parseGetResN(
            fixture("getResN_source_pruned.json"),
            requestedVideoId = "work-1",
            siteKey = IkanbotSiteProfile.SITE_KEY,
            baseUrl = IkanbotSiteProfile.BASE_URL,
        ) as IkanbotResolveParseResult.Success

        fun byEpisodeSet(groups: List<VodSourceGroup>): Map<Set<String>, String> =
            groups.associateBy(
                { it.episodes.map { episode -> episode.ref.episodeId }.toSet() },
                { it.sourceId },
            )

        val expected = byEpisodeSet(baseline.groups)
        assertEquals(3, expected.size)
        assertEquals(expected, byEpisodeSet(reordered.groups))
        assertEquals(
            expected.getValue(setOf("https://cdn.example.test/multi/line-b-1.m3u8", "https://cdn.example.test/multi/line-b-2.m3u8")),
            pruned.groups.single().sourceId,
        )
    }

    @Test
    fun `resolve parser rejects placeholder unsafe video ids before reading body`() {
        listOf("", " ", "../work", "a/b", "a?b", "a#b", "a b").forEach { invalid ->
            val failure = IkanbotParser.parseGetResN(
                "{}",
                requestedVideoId = invalid,
                siteKey = IkanbotSiteProfile.SITE_KEY,
                baseUrl = IkanbotSiteProfile.BASE_URL,
            ) as IkanbotResolveParseResult.Failure
            val error = failure.error as VodSiteError.ContractMismatch
            assertEquals(VodRequestStage.RESOLVE, error.stage)
            assertEquals("videoId", error.missingField)
        }
    }

    @Test
    fun `dirty res data isolates item failures and counts skipped episodes`() {
        val success = IkanbotParser.parseGetResN(
            fixture("getResN_dirty_resData.json"),
            requestedVideoId = "dirty-1",
            siteKey = IkanbotSiteProfile.SITE_KEY,
            baseUrl = IkanbotSiteProfile.BASE_URL,
        ) as IkanbotResolveParseResult.Success

        assertEquals(1, success.groups.size)
        assertEquals(2, success.itemErrors.size)
        assertEquals(
            listOf("bad:bad-json", "empty:empty-1"),
            success.itemErrors.map { it.itemKey },
        )
        assertTrue(
            success.itemErrors.all {
                (it.error as VodSiteError.ContractMismatch).missingField == "resData"
            },
        )

        val dirty = success.groups.single()
        assertTrue(dirty.sourceId.matches(Regex("""dirty:dirty-1:脏线路:[0-9a-f]{16}""")))
        assertEquals("脏线路", dirty.providerId)
        assertEquals(VodSourceAvailability.DEGRADED, dirty.availability)
        assertEquals(3, dirty.episodes.size)
        assertEquals(6, success.skippedEpisodeCount)
        assertEquals(
            listOf("第1集", "第2集", "带美元"),
            dirty.episodes.map { it.title },
        )
        assertEquals(
            "https://cdn.example.test/dirty/1.m3u8",
            dirty.episodes[0].ref.episodeId,
        )
        assertEquals(
            "https://cdn.example.test/dirty/path${'$'}weird.m3u8",
            dirty.episodes[2].ref.episodeId,
        )
        assertTrue(dirty.episodes.none { it.ref.episodeId.contains("4.m3u8") })
        assertTrue(dirty.episodes.none { it.ref.episodeId.contains("6.mp4") })
    }

    @Test
    fun `resolve state error and malformed body fail closed`() {
        val stateFailure = IkanbotParser.parseGetResN(
            fixture("getResN_state_error.json"),
            requestedVideoId = "work-1",
            siteKey = IkanbotSiteProfile.SITE_KEY,
            baseUrl = IkanbotSiteProfile.BASE_URL,
        ) as IkanbotResolveParseResult.Failure
        val stateError = stateFailure.error as VodSiteError.ContractMismatch
        assertEquals(VodRequestStage.RESOLVE, stateError.stage)
        assertEquals("state", stateError.missingField)

        val bodyFailure = IkanbotParser.parseGetResN(
            "{not-json",
            requestedVideoId = "work-1",
            siteKey = IkanbotSiteProfile.SITE_KEY,
            baseUrl = IkanbotSiteProfile.BASE_URL,
        ) as IkanbotResolveParseResult.Failure
        val bodyError = bodyFailure.error as VodSiteError.ContractMismatch
        assertEquals(VodRequestStage.RESOLVE, bodyError.stage)
        assertEquals("body", bodyError.missingField)
    }

    @Test
    fun `playlist parser resolves relative key map and segments`() {
        val parsed = IkanbotParser.parsePlaylist(
            fixture("playlist_aes128_relative.m3u8"),
            "https://cdn.example.test/media/playlist.m3u8",
        )

        assertEquals(
            listOf(
                "https://cdn.example.test/media/segments/0001.ts",
                "https://cdn-alt.example.test:9999/vod/segment-2.ts?token=synthetic-segment",
            ),
            parsed.segmentUrls,
        )
        assertEquals(
            listOf("https://cdn.example.test/media/keys/enc.key"),
            parsed.keyUrls,
        )
        assertEquals(
            listOf("https://cdn.example.test/media/init.mp4"),
            parsed.mapUrls,
        )
        assertTrue(parsed.errors.isEmpty())
        assertFalse(parsed.hasRejected)
    }

    @Test
    fun `playlist parser rejects unsafe key and segment URIs`() {
        val playlist = """
            #EXTM3U
            #EXT-X-KEY:METHOD=AES-128,URI="http://cdn.example.test/keys/enc.key"
            #EXTINF:6.0,
            https://127.0.0.1/seg.ts
            #EXTINF:6.0,
            https://cdn.example.test/ok.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val parsed = IkanbotParser.parsePlaylist(
            playlist,
            "https://cdn.example.test/media/playlist.m3u8",
        )

        assertEquals(listOf("https://cdn.example.test/ok.ts"), parsed.segmentUrls)
        assertTrue(parsed.keyUrls.isEmpty())
        assertEquals(2, parsed.errors.size)
        assertTrue(parsed.errors.all { it is VodSiteError.TlsOrSafetyReject })
        assertTrue(parsed.hasRejected)
    }

    @Test
    fun `catalog parser rejects unsafe poster but keeps the work`() {
        val html = """
            <div class="item">
              <a class="item" href="/play/poster-1">
                <img class="lazy" data-src="http://img.example.test/poster.jpg">
                <p>不安全海报</p>
              </a>
            </div>
        """.trimIndent()

        val page = catalog(html)
        assertEquals(1, page.works.size)
        assertEquals("poster-1", page.works.single().workId)
        assertEquals("", page.works.single().posterUrl)
        assertEquals(1, page.rejectedPosterCount)
        assertEquals(0, page.skippedCardCount)
    }

    @Test
    fun `search parser reads media cards and skips malformed detail links`() {
        val result = IkanbotParser.parseSearchPage(
            html = fixture("search_result_media.html"),
            baseUrl = "https://ikanbot.example.test",
        ) as IkanbotSearchParseResult.Success

        assertEquals(2, result.page.works.size)
        assertEquals(1, result.page.skippedCardCount)
        assertEquals(0, result.page.rejectedPosterCount)
        val first = result.page.works.first()
        assertEquals("398682", first.workId)
        assertEquals("流浪地球", first.title)
        assertEquals(2019, first.year)
        assertEquals("中国大陆", first.area)
        assertEquals("search", first.categoryId)
        assertEquals("https://ikanbot.example.test/play/398682", first.detailPageUrl)
        assertEquals("https://img.example.test/poster/398682.jpg", first.posterUrl)
    }
}
