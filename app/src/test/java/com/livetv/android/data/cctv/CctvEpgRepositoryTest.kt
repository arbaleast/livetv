package com.livetv.android.data.cctv

import com.livetv.android.domain.epg.CctvEpgProgram
import com.livetv.android.domain.epg.CctvEpgResolution
import com.livetv.android.domain.epg.CctvEpgTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/**
 * [CctvEpgRepository] 的纯 JVM 测试。
 *
 * 覆盖抓取窗口（白天 / 晚间 / 凌晨）、缓存命中短路、同频道 in-flight 合并、
 * SKIP 频道跳过，以及缓存更新矩阵四种情形（有效落缓存 / 业务空不覆盖 / 失败保留 / 无缓存隐藏）。
 */
class CctvEpgRepositoryTest {

    private fun beijing(y: Int, mo: Int, d: Int, h: Int, mi: Int): Instant =
        LocalDateTime.of(y, mo, d, h, mi).toInstant(ZoneOffset.ofHours(8))

    private fun fakeFetcher(resultFor: (url: String) -> CctvEpgFetchResult): CctvEpgFetcher =
        CctvEpgFetcher { url, _ -> resultFor(url) }

    private fun nowProgram(now: Instant): CctvEpgProgram = CctvEpgProgram(
        title = "正在播",
        startInstant = now.minusSeconds(10),
        endInstant = now.plusSeconds(100),
    )

    private fun validJsonCovering(now: Instant): String {
        val s = now.epochSecond - 10
        val e = now.epochSecond + 100
        return """{"data":{"cctv1":{"list":[{"title":"正在播","startTime":$s,"endTime":$e}]}}}"""
    }

    private fun repo(
        fetcher: CctvEpgFetcher,
        store: CctvEpgStore,
        now: Instant,
        executor: Executor = Executor { it.run() },
    ) = CctvEpgRepository(fetcher, store, { now }, executor)

    // ---------------- 抓取窗口 ----------------

    @Test
    fun `daytime with no playing fetches today only`() {
        val now = beijing(2026, 12, 14, 12, 0) // 北京 12:00
        val store = CctvEpgStore()
        val repo = repo(fakeFetcher { CctvEpgFetchResult.Success("{}") }, store, now)

        assertEquals(listOf("20261214"), repo.datesToFetch("cctv1", now))
    }

    @Test
    fun `evening fetches today and tomorrow`() {
        val now = beijing(2026, 12, 14, 22, 0) // 北京 22:00 >= 21
        val store = CctvEpgStore()
        val repo = repo(fakeFetcher { CctvEpgFetchResult.Success("{}") }, store, now)

        assertEquals(listOf("20261214", "20261215"), repo.datesToFetch("cctv1", now))
    }

    @Test
    fun `early morning with no playing fetches yesterday and today`() {
        val now = beijing(2026, 12, 14, 3, 0) // 北京 03:00 < 5
        val store = CctvEpgStore()
        val repo = repo(fakeFetcher { CctvEpgFetchResult.Success("{}") }, store, now)

        assertEquals(listOf("20261213", "20261214"), repo.datesToFetch("cctv1", now))
    }

    @Test
    fun `early morning with playing program fetches today only`() {
        val now = beijing(2026, 12, 14, 3, 0)
        val store = CctvEpgStore()
        store.putValid("cctv1", listOf(nowProgram(now)))
        val repo = repo(fakeFetcher { CctvEpgFetchResult.Success("{}") }, store, now)

        assertEquals(listOf("20261214"), repo.datesToFetch("cctv1", now))
    }

    // ---------------- 缓存命中与跳过 ----------------

    @Test
    fun `fresh cache short circuits without fetching`() {
        val now = beijing(2026, 12, 14, 12, 0)
        val store = CctvEpgStore()
        store.putValid("cctv1", listOf(nowProgram(now)))
        val calls = AtomicInteger()
        val fetcher = fakeFetcher {
            calls.incrementAndGet()
            CctvEpgFetchResult.Success("{}")
        }
        val repo = repo(fetcher, store, now)

        var resolved: CctvEpgResolution? = null
        repo.refreshAsync("cctv1") { resolved = it }

        assertEquals(0, calls.get())
        assertTrue(resolved is CctvEpgResolution.Playing)
    }

    @Test
    fun `skip channel does not fetch`() {
        val now = beijing(2026, 12, 14, 12, 0)
        val calls = AtomicInteger()
        val fetcher = fakeFetcher {
            calls.incrementAndGet()
            CctvEpgFetchResult.Success("{}")
        }
        val repo = repo(fetcher, CctvEpgStore(), now)

        repo.refreshAsync(CctvEpgRepository.SKIP_EPG_ID)

        assertEquals(0, calls.get())
    }

    @Test
    fun `in flight refresh is coalesced for same channel and delivers resolved result to all callers`() {
        val now = beijing(2026, 12, 14, 12, 0)
        val pending = mutableListOf<Runnable>()
        val executor = Executor { pending += it }
        val calls = AtomicInteger()
        val fetcher = fakeFetcher {
            calls.incrementAndGet()
            CctvEpgFetchResult.Success(validJsonCovering(now))
        }
        val repo = repo(fetcher, CctvEpgStore(), now, executor)

        var firstResult: CctvEpgResolution? = null
        var secondResult: CctvEpgResolution? = null
        repo.refreshAsync("cctv1") { firstResult = it }
        repo.refreshAsync("cctv1") { secondResult = it }

        assertEquals("only one task should be queued", 1, pending.size)
        pending.forEach { it.run() }
        assertEquals("only one real fetch", 1, calls.get())
        assertTrue("first caller receives Playing", firstResult is CctvEpgResolution.Playing)
        assertTrue("second caller also receives Playing instead of stale Empty", secondResult is CctvEpgResolution.Playing)
    }

    @Test
    fun `in flight refresh on one channel never drops concurrent switch to another channel`() {
        val now = beijing(2026, 12, 14, 12, 0)
        val pending = mutableListOf<Runnable>()
        val executor = Executor { pending += it }
        val s = now.epochSecond - 10
        val e = now.epochSecond + 100
        val fetcher = fakeFetcher { url ->
            when {
                url.contains("c=cctv1&") -> CctvEpgFetchResult.Success(
                    """{"data":{"cctv1":{"list":[{"title":"综合节目","startTime":$s,"endTime":$e}]}}}""",
                )
                url.contains("c=cctv2&") -> CctvEpgFetchResult.Success(
                    """{"data":{"cctv2":{"list":[{"title":"财经节目","startTime":$s,"endTime":$e}]}}}""",
                )
                else -> CctvEpgFetchResult.HttpError(404)
            }
        }
        val repo = repo(fetcher, CctvEpgStore(), now, executor)

        var cctv2Result: CctvEpgResolution? = null
        repo.refreshAsync("cctv1")
        // 在 cctv1 尚未完成时快速切台到 cctv2，不得被全局单飞锁吞掉。
        repo.refreshAsync("cctv2") { cctv2Result = it }

        assertEquals("two distinct channels must both be scheduled", 2, pending.size)
        pending.forEach { it.run() }
        assertEquals("财经节目", (cctv2Result as? CctvEpgResolution.Playing)?.program?.title)
    }

    @Test
    fun `cctv9 and cctv14 map to official cctvjilu and cctvchild slugs and normalize cctv prefix`() {
        val now = beijing(2026, 12, 14, 12, 0)
        val s = now.epochSecond - 10
        val e = now.epochSecond + 100
        val requestedUrls = mutableListOf<String>()
        val fetcher = CctvEpgFetcher { url, headers ->
            requestedUrls += "$url|${headers["Referer"]}"
            when {
                url.contains("c=cctvjilu&") -> CctvEpgFetchResult.Success(
                    """{"data":{"cctvjilu":{"list":[{"title":"故事中国","startTime":$s,"endTime":$e}]}}}""",
                )
                url.contains("c=cctvchild&") -> CctvEpgFetchResult.Success(
                    """{"data":{"cctvchild":{"list":[{"title":"动画大放映","startTime":$s,"endTime":$e}]}}}""",
                )
                else -> CctvEpgFetchResult.Success("""{"errcode":"1001"}""")
            }
        }
        val repo = repo(fetcher, CctvEpgStore(), now)

        repo.refreshSync("cctv9")
        repo.refreshSync("cctv:cctv14")

        assertTrue(requestedUrls.any { it.contains("c=cctvjilu&") && it.endsWith("https://tv.cctv.com/live/cctvjilu/") })
        assertTrue(requestedUrls.any { it.contains("c=cctvchild&") && it.endsWith("https://tv.cctv.com/live/cctvchild/") })
        assertEquals("故事中国", (repo.resolveNow("cctv9", now) as? CctvEpgResolution.Playing)?.program?.title)
        assertEquals("动画大放映", (repo.resolveNow("cctv14", now) as? CctvEpgResolution.Playing)?.program?.title)
        assertEquals("动画大放映", (repo.resolveNow("cctv:cctv14", now) as? CctvEpgResolution.Playing)?.program?.title)
    }

    // ---------------- 缓存更新矩阵 ----------------

    @Test
    fun `successful valid response lands in cache`() {
        val now = beijing(2026, 12, 14, 12, 0)
        val store = CctvEpgStore()
        val repo = repo(fakeFetcher { CctvEpgFetchResult.Success(validJsonCovering(now)) }, store, now)

        repo.refreshSync("cctv1")

        assertTrue(repo.resolveNow("cctv1", now) is CctvEpgResolution.Playing)
        assertTrue(store.programs("cctv1").isNotEmpty())
    }

    @Test
    fun `business empty does not overwrite valid cache`() {
        val now = beijing(2026, 12, 14, 12, 0)
        val store = CctvEpgStore()
        store.putValid("cctv1", listOf(nowProgram(now)))
        val repo = repo(fakeFetcher { CctvEpgFetchResult.Success("""{"errcode":"1001"}""") }, store, now)

        repo.refreshSync("cctv1")

        assertTrue(repo.resolveNow("cctv1", now) is CctvEpgResolution.Playing)
    }

    @Test
    fun `failed fetch keeps existing valid cache across all four failure kinds`() {
        val now = beijing(2026, 12, 14, 12, 0)
        val failures = listOf(
            CctvEpgFetchResult.HttpError(500),
            CctvEpgFetchResult.NetworkError("boom"),
            CctvEpgFetchResult.Timeout,
            CctvEpgFetchResult.ResponseTooLarge,
        )
        for (failure in failures) {
            val store = CctvEpgStore()
            store.putValid("cctv1", listOf(nowProgram(now)))
            val repo = repo(fakeFetcher { failure }, store, now)

            repo.refreshSync("cctv1")

            assertTrue("failure $failure should keep cache", repo.resolveNow("cctv1", now) is CctvEpgResolution.Playing)
        }
    }

    @Test
    fun `failed fetch with no cache resolves to Empty`() {
        val now = beijing(2026, 12, 14, 12, 0)
        val repo = repo(fakeFetcher { CctvEpgFetchResult.Timeout }, CctvEpgStore(), now)

        repo.refreshSync("cctv1")

        assertTrue(repo.resolveNow("cctv1", now) is CctvEpgResolution.Empty)
    }

    @Test
    fun `overnight gap writes negative cache and skips refetch within ttl`() {
        // 跨夜空档背景：前一日末节目止于 23:59，当日首节目始于 01:09，中间约 70 分钟无数据。
        val yesterdayLastEnd = beijing(2026, 12, 13, 23, 59)
        val todayFirstStart = beijing(2026, 12, 14, 1, 9)
        val at0010 = beijing(2026, 12, 14, 0, 10)
        val at0015 = beijing(2026, 12, 14, 0, 15)
        assertTrue("00:10 应落在前一日末节目之后", yesterdayLastEnd.isBefore(at0010))
        assertTrue("00:10 应落在当日首节目之前", at0010.isBefore(todayFirstStart))

        val calls = AtomicInteger()
        val fetchedDates = mutableListOf<String>()
        // 空档期两端接口都拿不到覆盖当前时刻的节目：解析后业务空，走负缓存路径。
        val emptyBody = """{"data":{"cctv1":{"list":[]}}}"""
        val fetcher = fakeFetcher { url ->
            calls.incrementAndGet()
            fetchedDates += url
            CctvEpgFetchResult.Success(emptyBody)
        }
        val store = CctvEpgStore()

        // 00:10：无正在播且凌晨（< 5 点）→ 懒补前一日 + 当日；空档写负缓存。
        val repo0010 = repo(fetcher, store, at0010)
        repo0010.refreshAsync("cctv1")
        assertEquals("应抓前一日 + 当日共两次", 2, calls.get())
        assertTrue("应触发懒补前一日 20261213", fetchedDates.any { it.contains("20261213") })
        assertTrue("应同时抓当日 20261214", fetchedDates.any { it.contains("20261214") })
        assertTrue(repo0010.resolveNow("cctv1", at0010) is CctvEpgResolution.Empty)

        // 00:15：负缓存仍在 TTL 内，refreshAsync 应短路，不再发起 HTTP。
        val callsBefore = calls.get()
        val repo0015 = repo(fetcher, store, at0015)
        repo0015.refreshAsync("cctv1")
        assertEquals("TTL 内空命中短路，不应重复发起 HTTP", callsBefore, calls.get())
        assertTrue(repo0015.resolveNow("cctv1", at0015) is CctvEpgResolution.Empty)
    }

    @Test
    fun `evening multi-date fetch merges today and tomorrow without overwriting today`() {
        val now = beijing(2026, 12, 15, 22, 10)
        val todayStart = now.minusSeconds(600).epochSecond
        val todayEnd = now.plusSeconds(1800).epochSecond
        val tomorrowStart = beijing(2026, 12, 16, 0, 30).epochSecond
        val tomorrowEnd = beijing(2026, 12, 16, 1, 30).epochSecond

        val todayBody = """{"data":{"cctv1":{"list":[{"title":"晚间新闻","startTime":$todayStart,"endTime":$todayEnd}]}}}"""
        val tomorrowBody = """{"data":{"cctv1":{"list":[{"title":"次日节目","startTime":$tomorrowStart,"endTime":$tomorrowEnd}]}}}"""
        val fetcher = fakeFetcher { url ->
            when {
                url.contains("d=20261215") -> CctvEpgFetchResult.Success(todayBody)
                url.contains("d=20261216") -> CctvEpgFetchResult.Success(tomorrowBody)
                else -> CctvEpgFetchResult.HttpError(404)
            }
        }
        val repo = repo(fetcher, CctvEpgStore(), now)

        repo.refreshSync("cctv1")

        val resolution = repo.resolveNow("cctv1", now)
        assertTrue("次日节目不得覆盖当日正在播节目", resolution is CctvEpgResolution.Playing)
        val playing = resolution as CctvEpgResolution.Playing
        assertEquals("晚间新闻", playing.program.title)
        assertEquals("次日节目", playing.next?.title)
        assertEquals(2, repo.currentPrograms("cctv1").size)
    }

    @Test
    fun `evening partial failure keeps existing valid cache`() {
        val now = beijing(2026, 12, 15, 22, 10)
        val existing = nowProgram(now)
        val store = CctvEpgStore()
        store.putValid("cctv1", listOf(existing))
        val fetcher = fakeFetcher { url ->
            when {
                url.contains("d=20261215") -> CctvEpgFetchResult.Success(validJsonCovering(now))
                url.contains("d=20261216") -> CctvEpgFetchResult.Timeout
                else -> CctvEpgFetchResult.HttpError(500)
            }
        }

        repo(fetcher, store, now).refreshSync("cctv1")

        assertEquals("当日成功、次日失败不得用残缺结果覆写有效缓存", listOf(existing), store.programs("cctv1"))
    }

    @Test
    fun `evening partial failure writes successful days when no cache`() {
        val now = beijing(2026, 12, 15, 22, 10)
        val store = CctvEpgStore()
        val fetcher = fakeFetcher { url ->
            when {
                url.contains("d=20261215") -> CctvEpgFetchResult.Success(validJsonCovering(now))
                url.contains("d=20261216") -> CctvEpgFetchResult.HttpError(404)
                else -> CctvEpgFetchResult.HttpError(500)
            }
        }

        repo(fetcher, store, now).refreshSync("cctv1")

        assertEquals("无有效缓存时仍应落入已成功日期的节目", listOf("正在播"), store.programs("cctv1").map { it.title })
        assertTrue(repo(fetcher, store, now).resolveNow("cctv1", now) is CctvEpgResolution.Playing)
    }

    @Test
    fun `expired cache with partial failure stores successful days`() {
        val now = beijing(2026, 12, 15, 22, 10)
        var clock = now.toEpochMilli() - CctvEpgStore.EPG_CACHE_TTL_MS - 1_000L
        val store = CctvEpgStore(nowMs = { clock })
        store.putValid("cctv1", listOf(nowProgram(now.minusSeconds(7_200))))
        clock = now.toEpochMilli()
        assertNull("缓存应先过期", store.get("cctv1"))
        val fetcher = fakeFetcher { url ->
            when {
                url.contains("d=20261215") -> CctvEpgFetchResult.Success(validJsonCovering(now))
                url.contains("d=20261216") -> CctvEpgFetchResult.Timeout
                else -> CctvEpgFetchResult.HttpError(500)
            }
        }
        val repo = CctvEpgRepository(fetcher, store, { now }, Executor { it.run() })

        repo.refreshSync("cctv1")

        assertEquals("过期后部分失败仍应落入已成功日期", listOf("正在播"), store.programs("cctv1").map { it.title })
        assertTrue(repo.resolveNow("cctv1", now) is CctvEpgResolution.Playing)
    }

    @Test
    fun `evening empty success plus failed tomorrow does not record negative cache`() {
        val now = beijing(2026, 12, 15, 22, 10)
        val existing = nowProgram(now)
        val emptyBody = """{"data":{"cctv1":{"list":[]}}}"""
        val fetcher = fakeFetcher { url ->
            when {
                url.contains("d=20261215") -> CctvEpgFetchResult.Success(emptyBody)
                url.contains("d=20261216") -> CctvEpgFetchResult.ResponseTooLarge
                else -> CctvEpgFetchResult.HttpError(500)
            }
        }

        val cachedStore = CctvEpgStore()
        cachedStore.putValid("cctv1", listOf(existing))
        repo(fetcher, cachedStore, now).refreshSync("cctv1")
        assertEquals("业务空叠加次日失败不得覆写有效缓存", listOf(existing), cachedStore.programs("cctv1"))

        val emptyStore = CctvEpgStore()
        repo(fetcher, emptyStore, now).refreshSync("cctv1")
        assertNull("业务空叠加次日失败不得写负缓存", emptyStore.get("cctv1"))
    }

    @Test
    fun `early morning partial failure keeps existing valid cache`() {
        val now = beijing(2026, 12, 15, 3, 0)
        // 缓存只含昨日节目、不覆盖当前时刻：凌晨 3 点且未命中 → 抓前一日 + 当日两档。
        val existing = CctvEpgProgram(
            title = "昨日有效缓存",
            startInstant = now.minusSeconds(7200),
            endInstant = now.minusSeconds(3600),
        )
        val store = CctvEpgStore()
        store.putValid("cctv1", listOf(existing))
        val fetcher = fakeFetcher { url ->
            when {
                url.contains("d=20261214") -> CctvEpgFetchResult.Success(
                    """{"data":{"cctv1":{"list":[{"title":"昨日新节目","startTime":${
                        now.minusSeconds(3600).epochSecond
                    },"endTime":${now.minusSeconds(1800).epochSecond}}]}}}""",
                )
                url.contains("d=20261215") -> CctvEpgFetchResult.NetworkError("reset")
                else -> CctvEpgFetchResult.HttpError(500)
            }
        }

        repo(fetcher, store, now).refreshSync("cctv1")

        assertEquals("凌晨双日抓取中当日失败不得覆写有效缓存", listOf(existing), store.programs("cctv1"))
    }

    @Test
    fun `one throwing in flight callback does not block other callbacks`() {
        val now = beijing(2026, 12, 15, 12, 0)
        val pending = mutableListOf<Runnable>()
        val repo = repo(
            fakeFetcher { CctvEpgFetchResult.Success(validJsonCovering(now)) },
            CctvEpgStore(),
            now,
            Executor { pending += it },
        )
        var secondDelivered = false

        repo.refreshAsync("cctv1") { throw IllegalStateException("listener boom") }
        repo.refreshAsync("cctv1") { secondDelivered = true }
        assertEquals("only one task should be queued", 1, pending.size)
        pending.forEach { it.run() }

        assertTrue("后续等待回调仍应收到结果", secondDelivered)
    }
}
