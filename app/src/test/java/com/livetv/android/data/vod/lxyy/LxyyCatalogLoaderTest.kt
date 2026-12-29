package com.livetv.android.data.vod.lxyy

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSearchPageResult
import java.io.IOException
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LxyyCatalogLoaderTest {

    private class RecordingLogSink : LogSink {
        val lines = mutableListOf<String>()
        override fun d(tag: LogTag, msg: () -> String) { lines += msg() }
        override fun i(tag: LogTag, msg: () -> String) { lines += msg() }
        override fun w(tag: LogTag, throwable: Throwable?, msg: () -> String) { lines += msg() }
        override fun e(tag: LogTag, throwable: Throwable?, msg: () -> String) { lines += msg() }
    }

    private fun row(source: String, id: String = "id-$source", name: String = "三体"): String =
        """{"source":"$source","id":"$id","name":"$name","year":"2023","type":"国产剧","area":"大陆","source_name":"线路$source"}"""

    private fun searchBody(vararg rows: String): String =
        """{"success":true,"results":[${rows.joinToString(",")}]}"""

    private fun detailBody(
        source: String,
        id: String = "id-$source",
        groups: String = """[{"group":"g-$source","episodes":[{"name":"第1集","url":"https://cdn.example.invalid/$source.m3u8"}]}]""",
        sourceName: String = "线路$source",
    ): String =
        """{"success":true,"details":[{"source":"$source","id":"$id","name":"三体","type":"国产剧","year":"2023","area":"大陆","content":"简介","pic":"https://img.example.invalid/poster.jpg","source_name":"$sourceName","episodes":$groups}]}"""

    private fun workId(title: String = "三体", year: Int? = 2023, type: String = "国产剧"): String =
        LxyyProtocol.encodeWorkId(LxyyProtocol.workKey(title, year, type))!!

    private fun loader(
        logs: RecordingLogSink = RecordingLogSink(),
        handler: (String) -> LxyyHttpResult,
    ): LxyyCatalogLoader = LxyyCatalogLoader(
        fetcher = LxyyHttpFetcher { handler(it) },
        logSink = logs,
        clockMs = { 1_000L },
    )

    @Test
    fun `loadPage rejects locally without requesting`() {
        var calls = 0
        val result = loader { calls++; error("must not fetch") }.loadPage("tv", 1)
        assertEquals(VodPageResult.PageError(1, VodLoadError.PARSE), result)
        assertEquals(0, calls)
    }

    @Test
    fun `search page requests only first page and filters invisible groups`() {
        val requested = mutableListOf<String>()
        val body = searchBody(
            row("mj", "1"),
            row("jl", "2"),
            row("qilin", "3", "唯一作品"),
        )
        val l = loader { url ->
            requested += url
            LxyyHttpResult(200, body, emptyMap())
        }

        val result = l.searchPage("三体", 1) as VodSearchPageResult.Success
        assertEquals(1, requested.size)
        assertTrue(requested.single().contains("action=search&wd=%E4%B8%89%E4%BD%93&page=1"))
        assertEquals(1, result.works.size)
        assertEquals("tv", result.works.single().categoryId)
        assertEquals("", result.works.single().detailPageUrl)
        assertEquals("三体", result.works.single().title)
        assertFalse(result.hasMore)
        assertEquals(1, result.totalCount)

        val second = l.searchPage("三体", 2) as VodSearchPageResult.Success
        assertEquals(1, requested.size)
        assertTrue(second.works.isEmpty())
        assertFalse(second.hasMore)
        assertEquals(0, second.totalCount)
    }

    @Test
    fun `search page hides jl and dytt only groups`() {
        val l = loader {
            LxyyHttpResult(200, searchBody(row("jl", "1"), row("dytt", "2", "另一部")), emptyMap())
        }

        val result = l.searchPage("三体", 1) as VodSearchPageResult.Success

        assertTrue(result.works.isEmpty())
        assertEquals(0, result.totalCount)
    }

    @Test
    fun `local search errors do not fetch and upstream errors are normalized`() {
        var calls = 0
        val l = loader { calls++; LxyyHttpResult(200, searchBody(row("mj")), emptyMap()) }
        assertEquals(VodSearchPageResult.PageError(0, VodLoadError.PARSE), l.searchPage("三体", 0))
        assertEquals(VodSearchPageResult.PageError(1, VodLoadError.PARSE), l.searchPage("   ", 1))
        assertEquals(0, calls)

        assertEquals(
            VodSearchPageResult.PageError(1, VodLoadError.UPSTREAM),
            loader { LxyyHttpResult(200, """{"success":false,"need_captcha":true}""", emptyMap()) }
                .searchPage("三体", 1),
        )
        assertEquals(
            VodSearchPageResult.PageError(1, VodLoadError.PARSE),
            loader { LxyyHttpResult(200, "not-json", emptyMap()) }.searchPage("三体", 1),
        )
    }

    @Test
    fun `loadDetail uses fixed direct source order and picks largest episode group`() {
        val calls = mutableListOf<String>()
        val body = searchBody(
            row("md"), row("jl"), row("360zy"), row("dytt"), row("ik"), row("mj"),
        )
        val l = loader { url ->
            calls += url
            when {
                url.contains("action=search") -> LxyyHttpResult(200, body, emptyMap())
                url.contains("source=mj&") -> LxyyHttpResult(200, detailBody("mj", groups = """[{"group":"g-mj","episodes":[{"name":"第1集","url":"https://cdn.example.invalid/mj1.m3u8"}]}]"""), emptyMap())
                url.contains("source=md&") -> LxyyHttpResult(200, detailBody("md", groups = """[{"group":"g-md","episodes":[{"name":"第1集","url":"https://cdn.example.invalid/md1.m3u8"},{"name":"第2集","url":"https://cdn.example.invalid/md2.m3u8"}]}]"""), emptyMap())
                else -> {
                    val source = Regex("source=([^&]+)").find(url)!!.groupValues[1]
                    LxyyHttpResult(200, detailBody(source), emptyMap())
                }
            }
        }

        val result = l.loadDetail(workId(), "") as VodDetailResult.Success
        assertEquals(5, calls.size)
        val detailSources = calls.drop(1).map { Regex("source=([^&]+)").find(it)!!.groupValues[1] }
        assertEquals(listOf("mj", "360zy", "ik", "md"), detailSources)
        assertFalse(calls.any { it.contains("source=jl&") || it.contains("source=dytt&") })
        assertEquals("三体", result.detail.title)
        assertEquals("简介", result.detail.synopsis)
        assertEquals(2023, result.detail.year)
        assertEquals(listOf("2023", "大陆", "国产剧"), result.detail.metaTags)
        val groups = (result.detail.sourcesState as VodAsyncSourcesState.Loaded).groups
        assertEquals(4, groups.size)
        assertEquals(listOf("线路mj", "线路360zy", "线路ik", "线路md"), groups.map { it.displayName })
        assertEquals(2, result.detail.seasons.single().episodes.size)
        assertEquals("第1集", result.detail.seasons.single().episodes.first().title)
        val ref = result.detail.seasons.single().episodes.first().ref
        assertEquals("lxyy", ref.siteKey)
        assertEquals("md", ref.providerId)
        assertNull(ref.playPageUrl)
    }

    @Test
    fun `retry is limited to one retry per request and six attempts per detail load`() {
        var attempts = 0
        val l = loader { url ->
            attempts++
            if (url.contains("action=search")) {
                LxyyHttpResult(200, searchBody(row("mj"), row("360zy"), row("ik"), row("md")), emptyMap())
            } else {
                throw SocketTimeoutException("timeout")
            }
        }

        val result = l.loadDetail(workId(), "") as VodDetailResult.Failure
        assertEquals(VodLoadError.TIMEOUT, result.error)
        assertEquals("timeout", result.detailCode)
        assertEquals(6, attempts)
    }

    @Test
    fun `rate limit stops later source requests and partial failures keep successful source`() {
        val calls = mutableListOf<String>()
        val search = searchBody(row("mj"), row("360zy"), row("ik"), row("md"))
        val stopped = loader { url ->
            calls += url
            if (url.contains("action=search")) LxyyHttpResult(200, search, emptyMap())
            else LxyyHttpResult(429, "rate limited", emptyMap())
        }.loadDetail(workId(), "")
        assertTrue(stopped is VodDetailResult.Failure)
        assertEquals("http_429", (stopped as VodDetailResult.Failure).detailCode)
        assertEquals(2, calls.size)

        val partialCalls = mutableListOf<String>()
        val partial = loader { url ->
            partialCalls += url
            when {
                url.contains("action=search") -> LxyyHttpResult(200, search, emptyMap())
                url.contains("source=mj&") -> LxyyHttpResult(200, detailBody("mj"), emptyMap())
                url.contains("source=360zy&") -> LxyyHttpResult(200, "bad-json", emptyMap())
                else -> LxyyHttpResult(404, "missing", emptyMap())
            }
        }.loadDetail(workId(), "") as VodDetailResult.Success
        assertEquals(5, partialCalls.size)
        val groups = (partial.detail.sourcesState as VodAsyncSourcesState.Loaded).groups
        assertEquals(listOf("mj"), groups.map { it.providerId })
    }

    @Test
    fun `all sources successful without hls yields empty playable state`() {
        val l = loader { url ->
            if (url.contains("action=search")) {
                LxyyHttpResult(200, searchBody(row("mj")), emptyMap())
            } else {
                LxyyHttpResult(
                    200,
                    detailBody(
                        "mj",
                        groups = """[{"group":"g-mj","episodes":[{"name":"第1集","url":"http://cdn.example.invalid/a.mp4"}]}]""",
                    ),
                    emptyMap(),
                )
            }
        }
        val result = l.loadDetail(workId(), "") as VodDetailResult.Success
        assertEquals(VodAsyncSourcesState.Failed(com.livetv.android.domain.vod.VodSiteError.EmptyPlayableSources), result.detail.sourcesState)
        assertTrue(result.detail.seasons.isEmpty())
    }

    @Test
    fun `search group with only excluded sources returns base detail without details`() {
        var calls = 0
        val l = loader { url ->
            calls++
            assertTrue(url.contains("action=search"))
            LxyyHttpResult(
                200,
                searchBody(row("jl", "8"), row("dytt", "9"), row("qilin", "10")),
                emptyMap(),
            )
        }
        val result = l.loadDetail(workId("三体"), "") as VodDetailResult.Success
        assertEquals(1, calls)
        assertEquals("三体", result.detail.title)
        assertEquals(VodAsyncSourcesState.Failed(com.livetv.android.domain.vod.VodSiteError.EmptyPlayableSources), result.detail.sourcesState)
    }

    @Test
    fun `invalid work id fails locally and errors avoid logging urls or bodies`() {
        var calls = 0
        val logs = RecordingLogSink()
        val l = loader(logs) { calls++; LxyyHttpResult(200, """{"success":true,"results":[]}""", emptyMap()) }
        val invalid = l.loadDetail("bad-id", "") as VodDetailResult.Failure
        assertEquals(VodLoadError.PARSE, invalid.error)
        assertEquals("contract_mismatch", invalid.detailCode)
        assertEquals(0, calls)

        val missing = l.loadDetail(workId(), "") as VodDetailResult.Failure
        assertEquals("work_not_found", missing.detailCode)
        val logged = logs.lines.joinToString("\n")
        assertFalse(logged.contains("tv.lxyy.club"))
        assertFalse(logged.contains("action="))
        assertTrue(logged.contains("work_not_found"))
    }
}
