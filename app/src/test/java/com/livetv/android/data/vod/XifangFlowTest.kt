package com.livetv.android.data.vod

import com.livetv.android.data.vod.xifang.XifangBodyTooLargeException
import com.livetv.android.data.vod.xifang.XifangCatalogLoader
import com.livetv.android.data.vod.xifang.XifangControlRejectedException
import com.livetv.android.data.vod.xifang.XifangHttpFetcher
import com.livetv.android.data.vod.xifang.XifangHttpResult
import com.livetv.android.data.vod.xifang.XifangSourceAdapter
import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.UrlSafetyState
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodSearchPageResult
import java.io.IOException
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** xifang 加载器与适配器流程测试；全部响应为合成占位内容。 */
class XifangFlowTest {

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("vod/xifang/$name")!!
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }

    private fun ref(
        siteKey: String = "xifang",
        workId: String = "7206",
        sourceId: String = "sid-11",
        episodeId: String = "nid-101",
        playPageUrl: String? = "",
        providerId: String = "xifang",
    ) = VodEpisodeRef(
        siteKey = siteKey,
        workId = workId,
        sourceId = sourceId,
        episodeId = episodeId,
        playPageUrl = playPageUrl,
        providerId = providerId,
    )

    private fun ok(body: String, headers: Map<String, String> = emptyMap()) =
        XifangHttpResult(200, body, headers)

    private fun playerHtml(
        id: String = "\"7206\"",
        sid: String = "\"11\"",
        nid: String = "\"101\"",
        encrypt: String = "0",
        url: String = "\"https://media.example.invalid/hls/7206-11-101.m3u8?token=synthetic_only\"",
    ): String =
        """<script>var player_aaaa = {"id":$id,"sid":$sid,"nid":$nid,"encrypt":$encrypt,"url":$url};</script>"""

    private fun failure(result: VodResolveResult): VodResolveResult.Failure {
        assertTrue("expected failure but was $result", result is VodResolveResult.Failure)
        return result as VodResolveResult.Failure
    }

    private fun loaderFailure(result: VodDetailResult): VodDetailResult.Failure {
        assertTrue("expected failure but was $result", result is VodDetailResult.Failure)
        return result as VodDetailResult.Failure
    }

    @Test
    fun `adapter resolves one play page request to a single safe candidate`() {
        val calls = ArrayList<String>()
        val adapter = XifangSourceAdapter(
            fetcher = XifangHttpFetcher {
                calls += it
                ok(fixture("play.html"))
            },
            clockMs = { 1234L },
        )
        val result = adapter.resolve(ref(playPageUrl = null))
        assertTrue(result is VodResolveResult.Success)
        val session = (result as VodResolveResult.Success).session
        assertEquals(listOf("https://www.xifanys.com/vodplay/7206-11-101.html"), calls)
        assertEquals(1, session.candidates.size)
        val candidate = session.candidates.single()
        assertEquals(
            "https://media.example.invalid/hls/7206-11-101.m3u8?token=synthetic_only",
            candidate.url,
        )
        assertEquals(0, candidate.priority)
        assertTrue(candidate.headers.isEmpty())
        assertTrue(candidate.allowedHeaderHosts.isEmpty())
        assertEquals("application/vnd.apple.mpegurl", candidate.mimeType)
        assertEquals(UrlSafetyState.VALIDATED_HTTPS, candidate.urlSafety)
        assertEquals("xifang", candidate.providerKey)
        assertNull(session.expiresAtMs)
        assertEquals(1234L, session.resolvedAtMs)
        assertEquals(ref(playPageUrl = null), session.episodeRef)
    }

    @Test
    fun `adapter accepts blank play page and rejects mismatched or malformed refs without request`() {
        listOf("", "   ", null).forEach { url ->
            var calls = 0
            val result = XifangSourceAdapter(
                fetcher = XifangHttpFetcher {
                    calls++
                    ok(playerHtml())
                },
            ).resolve(ref(playPageUrl = url))
            assertTrue(result is VodResolveResult.Success)
            assertEquals(1, calls)
        }

        var mismatchCalls = 0
        val mismatch = failure(
            XifangSourceAdapter(
                fetcher = XifangHttpFetcher {
                    mismatchCalls++
                    ok(playerHtml())
                },
            ).resolve(ref(playPageUrl = "https://www.xifanys.com/vodplay/7206-99-101.html")),
        )
        assertEquals(0, mismatchCalls)
        assertEquals(StreamResolveError.PARSE_ERROR, mismatch.error)
        assertEquals("contract_mismatch", mismatch.detailCode)

        val invalidRefs = listOf(
            ref(siteKey = "xingfan"),
            ref(providerId = "xingfan"),
            ref(workId = "abc"),
            ref(workId = "7206-1"),
            ref(sourceId = "11"),
            ref(sourceId = "sid-a"),
            ref(episodeId = "101"),
            ref(episodeId = "nid-"),
        )
        invalidRefs.forEach { invalid ->
            var calls = 0
            val result = failure(
                XifangSourceAdapter(
                    fetcher = XifangHttpFetcher {
                        calls++
                        ok(playerHtml())
                    },
                ).resolve(invalid),
            )
            assertEquals(0, calls)
            if (invalid.siteKey != "xifang" || invalid.providerId != "xifang") {
                assertEquals(StreamResolveError.UNSUPPORTED_SOURCE, result.error)
            } else {
                assertEquals(StreamResolveError.PARSE_ERROR, result.error)
            }
        }
    }

    @Test
    fun `adapter maps http statuses and challenge without leaking urls`() {
        val expected = mapOf(
            401 to StreamResolveError.AUTH_UNAVAILABLE,
            403 to StreamResolveError.HTTP_FORBIDDEN,
            404 to StreamResolveError.HTTP_NOT_FOUND,
            429 to StreamResolveError.HTTP_RATE_LIMITED,
            500 to StreamResolveError.NETWORK_ERROR,
            418 to StreamResolveError.NETWORK_ERROR,
        )
        for ((status, error) in expected) {
            var calls = 0
            val failed = failure(
                XifangSourceAdapter(
                    fetcher = XifangHttpFetcher {
                        calls++
                        XifangHttpResult(status, "sensitive-body", emptyMap())
                    },
                ).resolve(ref()),
            )
            assertEquals(error, failed.error)
            assertEquals(status, failed.httpCode)
            assertEquals(1, calls)
            assertFalse(failed.message.contains("sensitive-body"))
            assertFalse(failed.message.contains("xifanys.com"))
        }

        val challenge = failure(
            XifangSourceAdapter(
                fetcher = XifangHttpFetcher {
                    ok("Just a moment...", mapOf("CF-Mitigated" to "challenge"))
                },
            ).resolve(ref()),
        )
        assertEquals(StreamResolveError.HTTP_FORBIDDEN, challenge.error)
        assertEquals("safety_rejected", challenge.detailCode)

        val missing = failure(
            XifangSourceAdapter(
                fetcher = XifangHttpFetcher { ok("错误提示：你要找的影片居然不在这个页面了") },
            ).resolve(ref()),
        )
        assertEquals(StreamResolveError.HTTP_NOT_FOUND, missing.error)
        assertEquals("play_not_found", missing.detailCode)
        assertEquals(200, missing.httpCode)
    }

    @Test
    fun `adapter rejects missing player, identity mismatch, encryption and unsupported urls`() {
        val cases = listOf(
            "<html>no player</html>" to StreamResolveError.PARSE_ERROR,
            "{bad json" to StreamResolveError.PARSE_ERROR,
            playerHtml(id = "\"9999\"") to StreamResolveError.PARSE_ERROR,
            playerHtml(sid = "\"99\"") to StreamResolveError.PARSE_ERROR,
            playerHtml(nid = "\"999\"") to StreamResolveError.PARSE_ERROR,
            playerHtml(encrypt = "1") to StreamResolveError.UNSUPPORTED_SOURCE,
            playerHtml(url = "\"\"") to StreamResolveError.UNSUPPORTED_SOURCE,
            playerHtml(url = "\"   \"") to StreamResolveError.UNSUPPORTED_SOURCE,
            playerHtml(url = "\"http://media.example.invalid/a.m3u8\"") to StreamResolveError.UNSUPPORTED_SOURCE,
            playerHtml(url = "\"https://media.example.invalid/player.html\"") to StreamResolveError.UNSUPPORTED_SOURCE,
            playerHtml(url = "\"https://media.example.invalid/a.m3u8/extra\"") to StreamResolveError.UNSUPPORTED_SOURCE,
            playerHtml(url = "\"https://127.0.0.1/a.m3u8\"") to StreamResolveError.UNSUPPORTED_SOURCE,
        )
        cases.forEach { (body, expected) ->
            val failed = failure(
                XifangSourceAdapter(fetcher = XifangHttpFetcher { ok(body) }).resolve(ref()),
            )
            assertEquals("body=$body", expected, failed.error)
            assertFalse(failed.message.contains("media.example.invalid"))
        }

        val upperOk = XifangSourceAdapter(
            fetcher = XifangHttpFetcher {
                ok(
                    playerHtml(
                        id = "7206",
                        sid = "11",
                        nid = "101",
                        encrypt = "\"0\"",
                        url = "\"https://media.example.invalid/A.M3U8?token=x\"",
                    ),
                )
            },
        ).resolve(ref())
        assertTrue(upperOk is VodResolveResult.Success)
    }

    @Test
    fun `adapter maps fetcher exceptions`() {
        val expected = listOf<Pair<() -> XifangHttpResult, StreamResolveError>>(
            ({ throw XifangBodyTooLargeException() }) to StreamResolveError.PARSE_ERROR,
            ({ throw SocketTimeoutException("timeout") }) to StreamResolveError.NETWORK_ERROR,
            ({ throw IOException("io") }) to StreamResolveError.NETWORK_ERROR,
            ({ throw XifangControlRejectedException() }) to StreamResolveError.HTTP_FORBIDDEN,
            ({ throw IllegalStateException("broken") }) to StreamResolveError.PARSE_ERROR,
        )
        expected.forEach { (block, error) ->
            val failed = failure(XifangSourceAdapter(fetcher = XifangHttpFetcher { block() }).resolve(ref()))
            assertEquals(error, failed.error)
            assertFalse(failed.message.contains("xifanys.com"))
        }
    }

    @Test
    fun `loader sends one canonical request per catalog search and detail`() {
        val calls = ArrayList<String>()
        val htmlByPath = mapOf(
            "/vodshow/1--------1---.html" to fixture("catalog_page1.html"),
            "/vodshow/1--------88---.html" to fixture("catalog_page1.html"),
            "/vodsearch/%E5%90%88%E6%88%90----------2---.html" to fixture("search_page2.html"),
            "/voddetail/7206.html" to fixture("detail.html"),
        )
        val loader = XifangCatalogLoader(
            fetcher = XifangHttpFetcher { url ->
                calls += url
                ok(htmlByPath.getValue(java.net.URI(url).rawPath))
            },
        )
        val page = loader.loadPage("dianying", 1) as VodPageResult.Success
        assertTrue(page.hasMore)
        assertEquals(3, page.works.size)
        val tail = loader.loadPage("dianying", 88) as VodPageResult.Success
        assertFalse(tail.hasMore)
        val search = loader.searchPage(" 合成 ", 2) as VodSearchPageResult.Success
        assertFalse(search.hasMore)
        assertEquals(2, search.works.size)
        val detail = loader.loadDetail("7206", "https://www.xifanys.com/voddetail/7206.html")
        assertTrue(detail is VodDetailResult.Success)
        assertEquals(
            listOf(
                "https://www.xifanys.com/vodshow/1--------1---.html",
                "https://www.xifanys.com/vodshow/1--------88---.html",
                "https://www.xifanys.com/vodsearch/%E5%90%88%E6%88%90----------2---.html",
                "https://www.xifanys.com/voddetail/7206.html",
            ),
            calls,
        )
    }

    @Test
    fun `loader rejects invalid inputs without network`() {
        var calls = 0
        val loader = XifangCatalogLoader(
            fetcher = XifangHttpFetcher {
                calls++
                ok("")
            },
        )
        assertTrue(loader.loadPage("unknown", 1) is VodPageResult.PageError)
        assertTrue(loader.loadPage("dianying", 0) is VodPageResult.PageError)
        assertTrue(loader.searchPage("", 1) is VodSearchPageResult.PageError)
        assertTrue(loader.searchPage("a/b", 1) is VodSearchPageResult.PageError)
        assertTrue(loader.searchPage("a%2Fb", 1) is VodSearchPageResult.PageError)
        assertTrue(loader.searchPage("test", 0) is VodSearchPageResult.PageError)
        assertTrue(loader.loadDetail("abc", "https://www.xifanys.com/voddetail/abc.html") is VodDetailResult.Failure)
        assertEquals(0, calls)
    }

    @Test
    fun `loader maps status challenge and exceptions`() {
        val pageErrorCases = listOf<Pair<() -> XifangHttpResult, VodLoadError>>(
            ({ XifangHttpResult(503, "", emptyMap()) }) to VodLoadError.UPSTREAM,
            ({ ok("Just a moment...", mapOf("cf-mitigated" to "challenge")) }) to VodLoadError.UPSTREAM,
            ({ throw XifangControlRejectedException() }) to VodLoadError.UPSTREAM,
            ({ throw XifangBodyTooLargeException() }) to VodLoadError.PARSE,
            ({ throw IllegalStateException("broken") }) to VodLoadError.PARSE,
        )
        pageErrorCases.forEach { (block, expected) ->
            val result = XifangCatalogLoader(fetcher = XifangHttpFetcher { block() }).loadPage("dianying", 1)
            assertTrue(result is VodPageResult.PageError)
            assertEquals(expected, (result as VodPageResult.PageError).error)
        }
        val timeout = XifangCatalogLoader(
            fetcher = XifangHttpFetcher { throw SocketTimeoutException("timeout") },
        ).loadPage("dianying", 1) as VodPageResult.PageError
        assertEquals(VodLoadError.TIMEOUT, timeout.error)
        val io = XifangCatalogLoader(
            fetcher = XifangHttpFetcher { throw IOException("network") },
        ).loadPage("dianying", 1) as VodPageResult.PageError
        assertEquals(VodLoadError.NETWORK, io.error)

        val hint = XifangCatalogLoader(
            fetcher = XifangHttpFetcher { ok("错误提示：你要找的影片居然不在这个页面了") },
        ).loadDetail("7206", "https://www.xifanys.com/voddetail/7206.html")
        val failure = loaderFailure(hint)
        assertEquals(VodLoadError.UPSTREAM, failure.error)
        assertEquals("not_found", failure.detailCode)

        val tooLargeDetail = XifangCatalogLoader(
            fetcher = XifangHttpFetcher { throw XifangBodyTooLargeException() },
        ).loadDetail("7206", "https://www.xifanys.com/voddetail/7206.html")
        assertEquals(VodLoadError.PARSE, loaderFailure(tooLargeDetail).error)
    }

    @Test
    fun `loader canonicalizes detail url and ignores supplied redirect target`() {
        var requested = ""
        val loader = XifangCatalogLoader(
            fetcher = XifangHttpFetcher {
                requested = it
                ok("错误提示：你要找的影片居然不在这个页面了")
            },
        )
        val result = loader.loadDetail("7206", "https://evil.example.invalid/voddetail/7206.html?next=1")
        assertEquals("https://www.xifanys.com/voddetail/7206.html", requested)
        assertEquals("not_found", loaderFailure(result).detailCode)
    }

    @Test
    fun `root redirect maps play page to not found but root body without redirect does not`() {
        val redirected = XifangSourceAdapter(
            fetcher = XifangHttpFetcher {
                XifangHttpResult(200, "<html>home</html>", emptyMap(), "https://www.xifanys.com/", 1)
            },
        ).resolve(ref()) as VodResolveResult.Failure
        assertEquals(StreamResolveError.HTTP_NOT_FOUND, redirected.error)
        assertEquals("play_not_found", redirected.detailCode)

        val direct = XifangSourceAdapter(
            fetcher = XifangHttpFetcher {
                XifangHttpResult(
                    200,
                    playerHtml(url = "\"https://video.example.invalid/index.m3u8\""),
                    emptyMap(),
                    "https://www.xifanys.com/",
                    0,
                )
            },
        ).resolve(ref())
        assertTrue(direct is VodResolveResult.Success)
    }

    @Test
    fun `same-host non-root redirect without player stays parse error`() {
        val targets = listOf(
            "https://www.xifanys.com/vodplay/7206-11-102.html",
            "https://www.xifanys.com/error.html",
        )
        targets.forEach { finalUrl ->
            val failed = XifangSourceAdapter(
                fetcher = XifangHttpFetcher {
                    XifangHttpResult(200, "<html>error</html>", emptyMap(), finalUrl, 1)
                },
            ).resolve(ref()) as VodResolveResult.Failure
            assertEquals(finalUrl, StreamResolveError.PARSE_ERROR, failed.error)
            assertEquals(finalUrl, "contract_mismatch", failed.detailCode)
        }
    }

    @Test
    fun `loader and adapter logs never contain urls tokens or player payloads`() {
        val logs = ArrayList<String>()
        val sink = object : LogSink {
            override fun d(tag: LogTag, msg: () -> String) { logs += msg() }
            override fun i(tag: LogTag, msg: () -> String) { logs += msg() }
            override fun w(tag: LogTag, throwable: Throwable?, msg: () -> String) { logs += msg() }
            override fun e(tag: LogTag, throwable: Throwable?, msg: () -> String) { logs += msg() }
        }
        val loader = XifangCatalogLoader(
            fetcher = XifangHttpFetcher { XifangHttpResult(503, "private-body", emptyMap()) },
            logSink = sink,
        )
        loader.loadPage("dianying", 1)
        loader.loadDetail("7206", "https://www.xifanys.com/voddetail/7206.html?secret=token")
        loader.searchPage("token", 1)
        val adapter = XifangSourceAdapter(
            fetcher = XifangHttpFetcher { XifangHttpResult(500, "private-body", emptyMap()) },
            logSink = sink,
        )
        adapter.resolve(ref())
        assertTrue(logs.isNotEmpty())
        logs.forEach { line ->
            assertFalse(line, line.contains("xifanys.com"))
            assertFalse(line, line.contains("http"))
            assertFalse(line, line.contains("private-body"))
            assertFalse(line, line.contains("token"))
        }
    }
}
