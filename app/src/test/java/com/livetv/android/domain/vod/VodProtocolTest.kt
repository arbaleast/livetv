package com.livetv.android.domain.vod

import com.livetv.android.domain.stream.StreamResolveError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1 冻结协议的纯 JVM 单测（VOD 方案 B）。
 *
 * 全部使用文档约定的保留域名（`*.example.test`）与合成 Fake 会话，
 * 不引用真实站点、聚合 ID、抓包正文或第三方流地址。
 */
class VodProtocolTest {

    private fun ref(episode: String = "e1") = VodEpisodeRef(
        siteKey = "fake-site",
        workId = "w1",
        sourceId = "s1",
        episodeId = episode,
        playPageUrl = "https://www.example.test/play/w1/$episode.html",
    )

    private fun candidate(
        host: String,
        priority: Int,
        safety: UrlSafetyState = UrlSafetyState.VALIDATED_HTTPS,
        headers: Map<String, String> = emptyMap(),
    ) = VodLineCandidate(
        url = "https://$host/hls/index.m3u8",
        priority = priority,
        headers = headers,
        mimeType = "application/x-mpegURL",
        urlSafety = safety,
    )

    private fun success(vararg candidates: VodLineCandidate) = VodResolveResult.Success(
        VodResolvedSession(ref(), candidates.toList(), resolvedAtMs = 0L),
    )

    // 1) 优先级降序、稳定排序，REJECTED 一律过滤
    @Test
    fun `ordered sorts by priority descending stably and filters rejected`() {
        val low = candidate("low.example.test", 10)
        val high1 = candidate("high1.example.test", 20)
        val high2 = candidate("high2.example.test", 20)
        val rejected = candidate("bad.example.test", 99, UrlSafetyState.REJECTED)
        val ordered = VodLineSelectionPolicy.ordered(listOf(low, high1, rejected, high2))
        assertEquals(listOf(high1, high2, low), ordered)
        assertEquals("https://high1.example.test/hls/index.m3u8", VodLineSelectionPolicy.addressOf(ordered[0]))
    }

    // 2) 同线路重试耗尽后沿游标切下一线路，恢复位置随决策携带
    @Test
    fun `line failure advances cursor to next untried candidate with resume position`() {
        val first = candidate("a.example.test", 20)
        val second = candidate("b.example.test", 10)
        val controller = VodSessionController(listOf(first, second), sessionGeneration = 1L)
        val initial = controller.initial(5_000L) as VodSessionController.Decision.PlayLine
        assertEquals("https://a.example.test/hls/index.m3u8", initial.candidate.url)
        assertEquals(5_000L, initial.startPositionMs)

        controller.notePosition(12_345L)
        val next = controller.onLineFailure(first.url, StreamResolveError.NETWORK_ERROR)
                as VodSessionController.Decision.PlayLine
        assertEquals("https://b.example.test/hls/index.m3u8", next.candidate.url)
        assertEquals(12_345L, next.startPositionMs)
        assertTrue(next.loadGeneration > initial.loadGeneration)
    }

    // 3) 全部线路耗尽后进入 Fatal
    @Test
    fun `exhausting all candidates yields fatal`() {
        val first = candidate("a.example.test", 20)
        val controller = VodSessionController(listOf(first))
        controller.initial(0L)
        val fatal = controller.onLineFailure(first.url, StreamResolveError.PARSE_ERROR)
        assertTrue(fatal is VodSessionController.Decision.Fatal)
        assertFalse(controller.hasPlayableCandidate)
    }

    // 4) 401/403/410 触发一次 forceRefresh 重解析，重解析地址优先切入
    @Test
    fun `forbidden triggers single re-resolve and fresh address takes priority`() {
        val stale = candidate("stale.example.test", 20)
        val controller = VodSessionController(listOf(stale), sessionGeneration = 3L)
        controller.initial(0L)
        val reResolve = controller.onForbidden(stale.url, isSignedUrl = true)
        assertTrue(reResolve is VodSessionController.Decision.ReResolve)

        val fresh = candidate("fresh.example.test", 30)
        val applied = controller.onReResolveResult(success(fresh))
                as VodSessionController.Decision.PlayLine
        assertEquals("https://fresh.example.test/hls/index.m3u8", applied.candidate.url)
        // 重解析预算已用尽，再次禁止不再重解析，直接进入 Fatal（无其他候选）
        val again = controller.onForbidden(applied.candidate.url, isSignedUrl = true)
        assertTrue(again is VodSessionController.Decision.Fatal)
    }

    // 5) 点播 429：单提供者直接快速失败；多独立提供者记录冷却并顺延下一提供者
    @Test
    fun `rate limited cools down provider and fails when all independent providers are cooled`() {
        var nowMs = 5_000L
        val first = candidate("a.example.test", 20).copy(providerKey = "ikanbot")
        val second = candidate("b.example.test", 10).copy(providerKey = "ncat22")
        val controller = VodSessionController(
            candidates = listOf(first, second),
            clockMs = { nowMs },
            rateLimitCooldownMs = 30_000L,
        )
        controller.initial(0L)

        val next = controller.onRateLimited()
        assertTrue(next is VodSessionController.Decision.PlayLine)
        assertEquals(second.url, (next as VodSessionController.Decision.PlayLine).candidate.url)
        assertTrue(controller.isProviderInCooldown("ikanbot", nowMs))

        val exhausted = controller.onRateLimited()
        assertTrue(exhausted is VodSessionController.Decision.Fatal)
        assertEquals(StreamResolveError.HTTP_RATE_LIMITED, (exhausted as VodSessionController.Decision.Fatal).error)

        val unkeyed = VodSessionController(listOf(candidate("a.example.test", 20), candidate("b.example.test", 10)))
        unkeyed.initial(0L)
        val decision = unkeyed.onRateLimited()
        assertTrue(decision is VodSessionController.Decision.Fatal)
        assertEquals(StreamResolveError.HTTP_RATE_LIMITED, (decision as VodSessionController.Decision.Fatal).error)
    }

    // 6) 两级世代：会话世代固定，加载世代随切线递增
    @Test
    fun `two level generations stay consistent`() {
        val first = candidate("a.example.test", 20)
        val second = candidate("b.example.test", 10)
        val controller = VodSessionController(listOf(first, second), sessionGeneration = 42L)
        val initial = controller.initial(0L) as VodSessionController.Decision.PlayLine
        assertEquals(42L, initial.sessionGeneration)
        assertFalse(controller.isLoadCurrent(initial.loadGeneration - 1))
        assertTrue(controller.isLoadCurrent(initial.loadGeneration))
        controller.onLineFailure(first.url, StreamResolveError.NETWORK_ERROR)
        assertTrue(controller.isLoadCurrent(initial.loadGeneration + 1))
    }

    // 7) 续播位置夹紧：null 时长与来自 C.TIME_UNSET 的未知时长均不做无效减法
    @Test
    fun `resume position clamp honors null and media3 unset duration`() {
        val media3TimeUnset = Long.MIN_VALUE + 1L // C.TIME_UNSET
        val media3EndOfSource = Long.MIN_VALUE // C.TIME_END_OF_SOURCE
        // 未知时长（null）与两种 Media3 哨兵归一为 null 后都不夹紧、不做减法
        assertEquals(500L, VodSessionController.clampResumePosition(500L, null))
        assertEquals(500L, VodSessionController.clampResumePosition(500L, media3TimeUnset))
        assertEquals(500L, VodSessionController.clampResumePosition(500L, media3EndOfSource))
        assertEquals(500L, VodSessionController.clampResumePosition(500L, -1L))
        // 已知有效时长正确夹紧到 [0, durationMs]
        assertEquals(100L, VodSessionController.clampResumePosition(500L, 100L))
        assertEquals(0L, VodSessionController.clampResumePosition(-5L, 100L))
    }

    // 8) 正常播完：onEnded 返回 Ended，不重试、不切线
    @Test
    fun `ended yields terminal decision without retry`() {
        val controller = VodSessionController(listOf(candidate("a.example.test", 20), candidate("b.example.test", 10)))
        controller.initial(0L)
        assertTrue(controller.onEnded() is VodSessionController.Decision.Ended)
    }

    // 9) URL 安全：保留内网/回环/未指定段，强制 HTTPS，拒 userinfo 与 .local
    @Test
    fun `url safety policy blocks unsafe hosts and requires https`() {
        assertTrue(VodUrlSafetyPolicy.isAllowed("https://video.example.test/i.m3u8"))
        assertFalse(VodUrlSafetyPolicy.isAllowed("http://video.example.test/i.m3u8"))
        assertFalse(VodUrlSafetyPolicy.isAllowed("https://user@video.example.test/i.m3u8"))
        assertFalse(VodUrlSafetyPolicy.isAllowed("https://localhost/i.m3u8"))
        assertFalse(VodUrlSafetyPolicy.isAllowed("https://box.local/i.m3u8"))
        assertFalse(VodUrlSafetyPolicy.isAllowed("https://10.0.0.1/i.m3u8"))
        assertFalse(VodUrlSafetyPolicy.isAllowed("https://172.16.0.1/i.m3u8"))
        assertFalse(VodUrlSafetyPolicy.isAllowed("https://192.168.1.1/i.m3u8"))
        assertFalse(VodUrlSafetyPolicy.isAllowed("https://127.0.0.1/i.m3u8"))
        assertFalse(VodUrlSafetyPolicy.isAllowed("https://169.254.1.1/i.m3u8"))
        assertFalse(VodUrlSafetyPolicy.isAllowed("https://[::1]/i.m3u8"))
        assertFalse(VodUrlSafetyPolicy.isAllowed("https://[fc00::1]/i.m3u8"))
        assertFalse(VodUrlSafetyPolicy.isAllowed("https://[fe80::1]/i.m3u8"))
        assertEquals(UrlSafetyState.REJECTED, VodUrlSafetyPolicy.classify("ftp://video.example.test/i.m3u8"))
    }

    // 10) 空候选 / 全部 REJECTED 按 UNSUPPORTED_SOURCE 快速失败
    @Test
    fun `empty or fully rejected candidates fail as unsupported source`() {
        assertTrue(VodLineSelectionPolicy.isEmptyAfterFilter(emptyList()))
        assertTrue(VodLineSelectionPolicy.isEmptyAfterFilter(
            listOf(candidate("bad.example.test", 1, UrlSafetyState.REJECTED))
        ))
        val decision = VodSessionController(emptyList()).initial(0L)
        assertTrue(decision is VodSessionController.Decision.Fatal)
        assertEquals(StreamResolveError.UNSUPPORTED_SOURCE, (decision as VodSessionController.Decision.Fatal).error)
    }

    // 11) 播放恢复复位重解析预算：长播后再次禁止仍可刷新一次
    @Test
    fun `mark recovered resets re-resolve budget`() {
        val stale = candidate("stale.example.test", 20)
        val controller = VodSessionController(listOf(stale))
        controller.initial(0L)
        assertTrue(controller.onForbidden(stale.url, isSignedUrl = true) is VodSessionController.Decision.ReResolve)
        controller.onReResolveResult(VodResolveResult.Failure(StreamResolveError.NETWORK_ERROR))
        controller.markRecovered()
        assertTrue(controller.onForbidden(stale.url, isSignedUrl = true) is VodSessionController.Decision.ReResolve)
    }

    // 12) 重解析返回同一失败地址或失败回包时不提前 Fatal，沿游标切下一条未试候选
    @Test
    fun `re-resolve same or failed result advances to second untried candidate`() {
        val first = candidate("a.example.test", 20)
        val second = candidate("b.example.test", 10)
        // A：重解析回包仍是已在失败集合里的旧地址 → fresh 为空 → 沿游标切第二条
        val c1 = VodSessionController(listOf(first, second), sessionGeneration = 9L)
        c1.initial(0L)
        assertTrue(c1.onForbidden(first.url, isSignedUrl = true) is VodSessionController.Decision.ReResolve)
        val a = c1.onReResolveResult(success(first)) as VodSessionController.Decision.PlayLine
        assertEquals("https://b.example.test/hls/index.m3u8", a.candidate.url)
        assertEquals(9L, a.sessionGeneration)
        // B：重解析失败回包同样沿游标切第二条，不提前 Fatal
        val c2 = VodSessionController(listOf(first, second))
        c2.initial(0L)
        assertTrue(c2.onForbidden(first.url, isSignedUrl = true) is VodSessionController.Decision.ReResolve)
        val b = c2.onReResolveResult(VodResolveResult.Failure(StreamResolveError.NETWORK_ERROR))
                as VodSessionController.Decision.PlayLine
        assertEquals("https://b.example.test/hls/index.m3u8", b.candidate.url)
    }

    // 13) URL 安全加固：IPv4 映射 / 十六进制 / 压缩 IPv6 / 纯数字 / 前导零 / 子域 localhost 一律拒绝
    @Test
    fun `url safety hardens mapped ipv4 numeric and localhost variants`() {
        val unsafe = listOf(
            "https://[::ffff:127.0.0.1]/i.m3u8",
            "https://[::ffff:10.0.0.1]/i.m3u8",
            "https://[::ffff:7f00:1]/i.m3u8",
            "https://[::]/i.m3u8",
            "https://[0:0:0:0:0:0:0:1]/i.m3u8",
            "https://[::1%25lo]/i.m3u8",
            "https://2130706433/i.m3u8",
            "https://0177.0.0.1/i.m3u8",
            "https://sub.localhost/i.m3u8",
        )
        unsafe.forEach { assertFalse("应拒绝 $it", VodUrlSafetyPolicy.isAllowed(it)) }
        assertTrue(VodUrlSafetyPolicy.isAllowed("https://video.example.test/i.m3u8"))
    }

    // 14) 未知时长的负值续播点夹到非负（Media3 哨兵归一为 null 后）
    @Test
    fun `clamp negative position with unknown duration is non negative`() {
        assertEquals(0L, VodSessionController.clampResumePosition(-5L, null))
    }
}
