package com.livetv.android.data.vod.lxyy

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodControlCancellation
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodPreparationToken
import com.livetv.android.domain.vod.VodRequestPolicy
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSiteEndpointConfig
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.data.vod.ControlHttpResult
import com.livetv.android.data.vod.VodControlHttpFetcher
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
        year: String = "2023",
    ): String =
        """{"success":true,"details":[{"source":"$source","id":"$id","name":"三体","type":"国产剧","year":"$year","area":"大陆","content":"简介","pic":"https://img.example.invalid/poster.jpg","source_name":"$sourceName","episodes":$groups}]}"""

    private fun workId(title: String = "三体", year: Int? = 2023, type: String = "国产剧"): String =
        LxyyProtocol.encodeWorkId(LxyyProtocol.workKey(title, year, type))!!

    private fun loader(
        logs: RecordingLogSink = RecordingLogSink(),
        handler: (String) -> LxyyHttpResult,
    ): LxyyCatalogLoader = LxyyCatalogLoader(
        fetcher = LxyyHttpFetcher { url, _ -> handler(url) },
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
        assertEquals(setOf("mj", "360zy", "ik", "md"), detailSources.toSet())
        assertEquals(4, detailSources.size)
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
    fun `loadDetail parses detail year from a trailing range separator`() {
        val l = loader { url ->
            when {
                url.contains("action=search") ->
                    LxyyHttpResult(200, searchBody(row("mj")), emptyMap())
                else -> LxyyHttpResult(200, detailBody("mj", year = "2019–"), emptyMap())
            }
        }

        val result = l.loadDetail(workId(), "") as VodDetailResult.Success
        assertEquals(2019, result.detail.year)
    }

    @Test
    fun `retry is limited to one retry per request and six attempts per detail load`() {
        val attempts = AtomicInteger(0)
        val l = loader { url ->
            attempts.incrementAndGet()
            if (url.contains("action=search")) {
                LxyyHttpResult(200, searchBody(row("mj"), row("360zy"), row("ik"), row("md")), emptyMap())
            } else {
                throw SocketTimeoutException("timeout")
            }
        }

        val result = l.loadDetail(workId(), "") as VodDetailResult.Failure
        assertEquals(VodLoadError.TIMEOUT, result.error)
        assertEquals("timeout", result.detailCode)
        assertEquals(6, attempts.get())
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
        assertTrue(calls.size in 2..5)
        assertEquals(calls.size, calls.distinct().size)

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

    @Test
    fun `search and detail caches expire independently and avoid repeat requests`() {
        val now = AtomicLong(1_000L)
        var searchCalls = 0
        var detailCalls = 0
        val search = searchBody(row("mj"), row("360zy"), row("ik"), row("md"))
        val l = LxyyCatalogLoader(
            fetcher = LxyyHttpFetcher { url, _ ->
                if (url.contains("action=search")) {
                    searchCalls += 1
                    LxyyHttpResult(200, search, emptyMap())
                } else {
                    detailCalls += 1
                    val source = Regex("source=([^&]+)").find(url)!!.groupValues[1]
                    LxyyHttpResult(200, detailBody(source), emptyMap())
                }
            },
            clockMs = { now.get() },
        )

        assertTrue(l.loadDetail(workId(), "") is VodDetailResult.Success)
        assertEquals(1, searchCalls)
        assertEquals(4, detailCalls)

        now.set(60_999L)
        assertTrue(l.loadDetail(workId(), "") is VodDetailResult.Success)
        assertEquals(1, searchCalls)
        assertEquals(4, detailCalls)

        now.set(61_000L)
        assertTrue(l.loadDetail(workId(), "") is VodDetailResult.Success)
        assertEquals(1, searchCalls)
        assertEquals(8, detailCalls)

        now.set(151_000L)
        assertTrue(l.loadDetail(workId(), "") is VodDetailResult.Success)
        assertEquals(2, searchCalls)
        assertEquals(12, detailCalls)
    }

    @Test
    fun `stopped or timeout partial results are not written to detail cache`() {
        val now = AtomicLong(1_000L)
        var detailCalls = 0
        val search = searchBody(row("mj"), row("360zy"), row("ik"), row("md"))
        val stoppedLoader = LxyyCatalogLoader(
            fetcher = LxyyHttpFetcher { url, _ ->
                if (url.contains("action=search")) {
                    LxyyHttpResult(200, search, emptyMap())
                } else {
                    detailCalls += 1
                    val source = Regex("source=([^&]+)").find(url)!!.groupValues[1]
                    if (source == "mj") LxyyHttpResult(429, "rate limited", emptyMap())
                    else LxyyHttpResult(200, detailBody(source), emptyMap())
                }
            },
            clockMs = { now.get() },
        )
        stoppedLoader.loadDetail(workId(), "")
        val afterStopped = detailCalls
        stoppedLoader.loadDetail(workId(), "")
        assertTrue(detailCalls > afterStopped)

        val timeoutNow = AtomicLong(1_000L)
        var timeoutDetailCalls = 0
        val timeoutLoader = LxyyCatalogLoader(
            fetcher = LxyyHttpFetcher { url, _ ->
                if (url.contains("action=search")) {
                    LxyyHttpResult(200, search, emptyMap())
                } else {
                    timeoutDetailCalls += 1
                    timeoutNow.set(14_000L)
                    val source = Regex("source=([^&]+)").find(url)!!.groupValues[1]
                    LxyyHttpResult(200, detailBody(source), emptyMap())
                }
            },
            clockMs = { timeoutNow.get() },
        )
        timeoutLoader.loadDetail(workId(), "")
        val afterTimeout = timeoutDetailCalls
        timeoutLoader.loadDetail(workId(), "")
        assertTrue(timeoutDetailCalls > afterTimeout)
    }

    @Test
    fun `detail loading bounds concurrency at four and preserves source order`() {
        val started = CountDownLatch(4)
        val release = CountDownLatch(1)
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val detailExecutor = Executors.newFixedThreadPool(4)
        val caller = Executors.newSingleThreadExecutor()
        val search = searchBody(row("mj"), row("360zy"), row("ik"), row("md"))
        val l = LxyyCatalogLoader(
            fetcher = LxyyHttpFetcher { url, _ ->
                if (url.contains("action=search")) {
                    LxyyHttpResult(200, search, emptyMap())
                } else {
                    val running = active.incrementAndGet()
                    maxActive.accumulateAndGet(running) { current, next -> maxOf(current, next) }
                    try {
                        started.countDown()
                        if (!release.await(3, TimeUnit.SECONDS)) throw IOException("test wait timeout")
                        val source = Regex("source=([^&]+)").find(url)!!.groupValues[1]
                        LxyyHttpResult(200, detailBody(source), emptyMap())
                    } finally {
                        active.decrementAndGet()
                    }
                }
            },
            clockMs = { 1_000L },
            detailExecutor = detailExecutor,
        )
        try {
            val future = caller.submit<VodDetailResult> { l.loadDetail(workId(), "") }
            assertTrue(started.await(3, TimeUnit.SECONDS))
            assertEquals(4, maxActive.get())
            release.countDown()
            val result = future.get(3, TimeUnit.SECONDS) as VodDetailResult.Success
            val groups = (result.detail.sourcesState as VodAsyncSourcesState.Loaded).groups
            assertEquals(listOf("mj", "360zy", "ik", "md"), groups.map { it.providerId })
        } finally {
            release.countDown()
            caller.shutdownNow()
            detailExecutor.shutdownNow()
        }
    }

    @Test
    fun `caller cancellation interrupts in-flight detail requests without retry or cache`() {
        val token = VodPreparationToken()
        val started = CountDownLatch(4)
        val calls = AtomicInteger(0)
        val blockDetails = AtomicBoolean(true)
        val search = searchBody(row("mj"), row("360zy"), row("ik"), row("md"))
        val l = LxyyCatalogLoader(
            fetcher = LxyyHttpFetcher { url, _ ->
                calls.incrementAndGet()
                if (url.contains("action=search")) {
                    LxyyHttpResult(200, search, emptyMap())
                } else if (blockDetails.get()) {
                    started.countDown()
                    Thread.sleep(30_000L)
                    error("detail request should be interrupted")
                } else {
                    val source = Regex("source=([^&]+)").find(url)!!.groupValues[1]
                    LxyyHttpResult(200, detailBody(source), emptyMap())
                }
            },
            clockMs = { 1_000L },
        )
        val caller = Executors.newSingleThreadExecutor()
        try {
            val future = caller.submit<VodDetailResult> {
                VodControlCancellation.withScope(VodControlCancellation.Scope(token = token)) {
                    l.loadDetail(workId(), "")
                }
            }
            assertTrue(started.await(3, TimeUnit.SECONDS))
            token.cancel()
            val cancelled = future.get(3, TimeUnit.SECONDS) as VodDetailResult.Failure
            assertEquals(VodLoadError.NETWORK, cancelled.error)
            assertEquals("cancelled", cancelled.detailCode)
            val afterCancel = calls.get()
            Thread.sleep(100L)
            assertEquals(afterCancel, calls.get())
            assertTrue(afterCancel <= 5)

            blockDetails.set(false)
            val beforeSecond = calls.get()
            caller.submit<VodDetailResult> { l.loadDetail(workId(), "") }.get(3, TimeUnit.SECONDS)
            assertTrue(calls.get() > beforeSecond)
        } finally {
            blockDetails.set(false)
            caller.shutdownNow()
        }
    }

    @Test
    fun `fetcher clamps timeout to remaining budget and preserves site key`() {
        val fetcher = LxyyPinnedHttpFetcher()
        val clamped = fetcher.effectivePolicy(
            "https://www.lxyy.club/api",
            VodRequestStage.CATALOG,
            2_500L,
        )!!
        assertEquals(2_250, clamped.timeoutMs)
        assertEquals(LxyySiteProfile.SITE_KEY, clamped.siteKey)
        assertEquals(
            8_000,
            fetcher.effectivePolicy("https://www.lxyy.club/api", VodRequestStage.CATALOG, null)!!
                .timeoutMs,
        )
        assertNull(
            fetcher.effectivePolicy("https://www.lxyy.club/api", VodRequestStage.CATALOG, 1_000L),
        )
        assertNull(
            fetcher.effectivePolicy("https://www.lxyy.club/api", VodRequestStage.CATALOG, 999L),
        )
        assertEquals(
            999,
            fetcher.effectivePolicy("https://www.lxyy.club/api", VodRequestStage.CATALOG, 1_249L)!!
                .timeoutMs,
        )
        val resolve = fetcher.effectivePolicy(
            "https://www.lxyy.club/api",
            VodRequestStage.RESOLVE,
            null,
        )!!
        assertEquals(VodRequestStage.RESOLVE, resolve.stage)
        assertEquals(LxyySiteProfile.SITE_KEY, resolve.siteKey)
        assertEquals(8_000, resolve.timeoutMs)
    }

    @Test
    fun `search and detail requests carry explicit stages and remaining budget`() {
        val stages = mutableListOf<VodRequestStage>()
        val detailBudgets = mutableListOf<Long?>()
        val fetcher = object : LxyyHttpFetcher {
            override fun get(url: String, stage: VodRequestStage): LxyyHttpResult =
                get(url, stage, null)

            override fun get(
                url: String,
                stage: VodRequestStage,
                remainingBudgetMs: Long?,
            ): LxyyHttpResult {
                stages += stage
                if (stage == VodRequestStage.DETAIL) detailBudgets += remainingBudgetMs
                return if (url.contains("action=search")) {
                    LxyyHttpResult(200, searchBody(row("mj")), emptyMap())
                } else {
                    LxyyHttpResult(200, detailBody("mj"), emptyMap())
                }
            }
        }

        val detailLoader = LxyyCatalogLoader(fetcher = fetcher, clockMs = { 1_000L })
        assertTrue(detailLoader.loadDetail(workId(), "") is VodDetailResult.Success)
        assertEquals(VodRequestStage.CATALOG, stages.first())
        assertEquals(1, stages.count { it == VodRequestStage.CATALOG })
        assertEquals(1, stages.count { it == VodRequestStage.DETAIL })
        assertTrue((detailBudgets.single() ?: 0L) > 0L)

        stages.clear()
        val searchLoader = LxyyCatalogLoader(fetcher = fetcher, clockMs = { 1_000L })
        assertTrue(searchLoader.searchPage("三体", 1) is VodSearchPageResult.Success)
        assertEquals(listOf(VodRequestStage.CATALOG), stages)
    }

    @Test
    fun `detail requests do not start when remaining budget is one second or less`() {
        val now = AtomicLong(1_000L)
        var detailCalls = 0
        val l = LxyyCatalogLoader(
            fetcher = LxyyHttpFetcher { url, _ ->
                if (url.contains("action=search")) {
                    now.set(12_000L)
                    LxyyHttpResult(200, searchBody(row("mj")), emptyMap())
                } else {
                    detailCalls += 1
                    LxyyHttpResult(200, detailBody("mj"), emptyMap())
                }
            },
            clockMs = { now.get() },
        )

        val result = l.loadDetail(workId(), "") as VodDetailResult.Failure
        assertEquals(VodLoadError.TIMEOUT, result.error)
        assertEquals("timeout", result.detailCode)
        assertEquals(0, detailCalls)
    }

    @Test
    fun `pinned fetcher treats a cancelled timeout response as explicit cancellation`() {
        val token = VodPreparationToken()
        val fetcher = LxyyPinnedHttpFetcher(
            client = object : VodControlHttpFetcher {
                override fun execute(
                    url: String,
                    policy: VodRequestPolicy,
                    endpoint: VodSiteEndpointConfig,
                    body: String?,
                    contentType: String?,
                ): ControlHttpResult {
                    token.cancel()
                    return ControlHttpResult.Failure(
                        VodSiteError.Timeout(
                            VodRequestStage.CATALOG,
                            VodSiteError.Timeout.REASON_READ,
                        ),
                    )
                }
            },
            policies = LxyySiteProfile.requestPolicies(),
        )
        var cancelled = false
        try {
            VodControlCancellation.withScope(VodControlCancellation.Scope(token = token)) {
                fetcher.get("https://www.xifanys.com/api", VodRequestStage.RESOLVE)
            }
        } catch (_: LxyyRequestCancelledException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    @Test
    fun `loader stops without retrying explicit cancellation exception`() {
        val token = VodPreparationToken()
        var calls = 0
        val l = loader {
            calls += 1
            token.cancel()
            throw LxyyRequestCancelledException()
        }
        val result = VodControlCancellation.withScope(
            VodControlCancellation.Scope(token = token),
        ) {
            l.loadDetail(workId(), "")
        } as VodDetailResult.Failure
        assertEquals(VodLoadError.NETWORK, result.error)
        assertEquals("cancelled", result.detailCode)
        assertEquals(1, calls)
    }
}
