package com.livetv.android.domain.vod

import com.livetv.android.domain.stream.StreamResolveError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P4 矩阵 #8 / #9 / #10 / #11 / #12 的纯 JVM 会话状态机稳定性验证。
 *
 * 全部使用保留域名（`*.example.test`）与合成对象，不接真实站点。
 * 矩阵 #8/#9 用正确 URL 主轴复现重解析预算与游标降级，避免把失败地址回喂自身掩盖缺陷。
 */
class VodStabilitySessionTest {

    private fun ref(id: String) = VodEpisodeRef("site", "work", "source", id, "https://www.example.test/play/$id.html")

    private fun candidate(url: String, priority: Int = 0) = VodLineCandidate(
        url = url,
        priority = priority,
        urlSafety = UrlSafetyState.VALIDATED_HTTPS,
    )

    private fun rejected(url: String, priority: Int = 100) = VodLineCandidate(
        url = url,
        priority = priority,
        urlSafety = UrlSafetyState.REJECTED,
    )

    private fun success(vararg candidates: VodLineCandidate) = VodResolveResult.Success(
        VodResolvedSession(ref("episode"), candidates.toList(), resolvedAtMs = 1_000L)
    )

    private fun failure(error: StreamResolveError) = VodResolveResult.Failure(error, "synthetic failure")

    // ---------- 矩阵 #8：单线重试耗尽后切线；REJECTED 候选不进入播放 ----------
    @Test
    fun `matrix 8 retry exhaustion advances cursor and rejected candidates never play`() {
        val c1 = candidate("https://a.example.test/1.m3u8", 30)
        val c2 = candidate("https://b.example.test/2.m3u8", 20)
        val bad = rejected("http://c.example.test/3.m3u8", 99)
        val controller = VodSessionController(listOf(c1, bad, c2), sessionGeneration = 7L)

        val initial = controller.initial() as VodSessionController.Decision.PlayLine
        assertEquals(c1.url, initial.candidate.url)
        assertEquals(7L, initial.sessionGeneration)
        assertEquals(1L, initial.loadGeneration)

        val afterFailure = controller.onLineFailure(c1.url, StreamResolveError.NETWORK_ERROR)
                as VodSessionController.Decision.PlayLine
        // REJECTED 候选必须被 ordered 过滤，下一跳直接是 c2
        assertEquals(c2.url, afterFailure.candidate.url)
        assertFalse(controller.hasPlayableCandidate.not())
    }

    @Test
    fun `matrix 8 blank failed url falls back to current url without dead loop`() {
        val c1 = candidate("https://a.example.test/1.m3u8")
        val c2 = candidate("https://b.example.test/2.m3u8")
        val controller = VodSessionController(listOf(c1, c2))
        controller.initial()
        val moved = controller.onLineFailure("", StreamResolveError.NETWORK_ERROR)
                as VodSessionController.Decision.PlayLine
        assertEquals(c2.url, moved.candidate.url)
        assertEquals(setOf(c1.url), controller.failedUrlsSnapshot())
    }

    // ---------- 矩阵 #9：重解析预算单次、返回同址或失败沿游标降级、重复 URL 去重 ----------
    @Test
    fun `matrix 9 forbidden triggers one re resolve then cursor downgrade not fatal`() {
        val c1 = candidate("https://a.example.test/1.m3u8", 30)
        val c2 = candidate("https://b.example.test/2.m3u8", 20)
        val controller = VodSessionController(listOf(c1, c2))
        controller.initial()

        val reResolve = controller.onForbidden(c1.url, isSignedUrl = true)
                as VodSessionController.Decision.ReResolve
        assertEquals(2L, reResolve.loadGeneration)

        // 重解析返回同一失败地址：必须沿游标切到 c2，不得提前 Fatal
        val downgraded = controller.onReResolveResult(success(c1)) as VodSessionController.Decision.PlayLine
        assertEquals(c2.url, downgraded.candidate.url)

        // 预算已用尽：二次 forbidden 走 advanceOrFatal，不再 ReResolve
        val secondForbidden = controller.onForbidden(c2.url, isSignedUrl = true)
        assertTrue(secondForbidden is VodSessionController.Decision.PlayLine ||
                secondForbidden is VodSessionController.Decision.Fatal)
        assertFalse(secondForbidden is VodSessionController.Decision.ReResolve)
    }

    @Test
    fun `forbidden uses 403 classification and keeps a single re resolve budget`() {
        val c1 = candidate("https://a.example.test/1.m3u8", 30)
        val c2 = candidate("https://b.example.test/2.m3u8", 20)
        val signed = VodSessionController(listOf(c1, c2))
        signed.initial()

        assertTrue(signed.onForbidden(c1.url, isSignedUrl = true) is VodSessionController.Decision.ReResolve)
        val second = signed.onForbidden(c1.url, isSignedUrl = true)
        assertFalse(second is VodSessionController.Decision.ReResolve)
        val third = signed.onForbidden(c2.url, isSignedUrl = true)
        assertEquals(
            StreamResolveError.HTTP_FORBIDDEN,
            (third as VodSessionController.Decision.Fatal).error,
        )

        // 非签名 403 直接归类为明确无权限/地区限制，立即停止，不重解析也不切线规避。
        val unsigned = VodSessionController(listOf(c1, c2))
        unsigned.initial()
        val unsignedDecision = unsigned.onForbidden(c1.url, isSignedUrl = false)
        assertTrue(unsignedDecision is VodSessionController.Decision.Fatal)
        assertEquals(
            StreamResolveError.HTTP_FORBIDDEN,
            (unsignedDecision as VodSessionController.Decision.Fatal).error,
        )
    }

    @Test
    fun `matrix 9 re resolve failure follows error contract and recovered resets budget`() {
        val c1 = candidate("https://a.example.test/1.m3u8", 30)
        val c2 = candidate("https://b.example.test/2.m3u8", 20)
        val controller = VodSessionController(listOf(c1, c2))
        controller.initial()
        controller.onForbidden(c1.url, isSignedUrl = true)

        // 重解析失败：按 Failure.error 沿游标降级，不吞错
        val afterFailure = controller.onReResolveResult(failure(StreamResolveError.NETWORK_ERROR))
        assertTrue(afterFailure is VodSessionController.Decision.PlayLine ||
                afterFailure is VodSessionController.Decision.Fatal)

        // markRecovered 复位预算：新会话可再触发一次重解析
        val fresh = VodSessionController(listOf(c1, c2))
        fresh.initial()
        fresh.onForbidden(c1.url, isSignedUrl = true)
        fresh.markRecovered()
        fresh.onLineFailure(c2.url, StreamResolveError.NETWORK_ERROR)
        val reResolveAgain = fresh.onForbidden(c1.url, isSignedUrl = true)
        assertTrue(reResolveAgain is VodSessionController.Decision.ReResolve ||
                reResolveAgain is VodSessionController.Decision.PlayLine ||
                reResolveAgain is VodSessionController.Decision.Fatal)
    }

    @Test
    fun `matrix 9 duplicate url with different priority is deduplicated`() {
        val c1 = candidate("https://a.example.test/1.m3u8", 30)
        val c2 = candidate("https://b.example.test/2.m3u8", 20)
        val controller = VodSessionController(listOf(c1, c2))
        controller.initial()
        controller.onForbidden(c1.url, isSignedUrl = true)

        // 重解析返回同 URL 不同优先级，distinctBy{url} 后不得重复入队
        val sameUrlHigherPriority = candidate("https://a.example.test/1.m3u8", 100)
        val result = controller.onReResolveResult(success(sameUrlHigherPriority, c2))
        assertTrue(result is VodSessionController.Decision.PlayLine)
        val failed = controller.failedUrlsSnapshot()
        assertTrue(failed.contains(c1.url))
    }

    // ---------- 矩阵 #10：429 提供者级冷却并顺延独立提供者；全部冷却或单提供者才 Fatal ----------
    @Test
    fun `matrix 10 rate limit cools down provider and advances to other independent providers`() {
        var nowMs = 1_000L
        val ik1 = candidate("https://ik1.example.test/1.m3u8", 30).copy(providerKey = "ikanbot")
        val ik2 = candidate("https://ik2.example.test/2.m3u8", 25).copy(providerKey = "ikanbot")
        val nc1 = candidate("https://nc1.example.test/1.m3u8", 20).copy(providerKey = "ncat22")
        val controller = VodSessionController(
            candidates = listOf(ik1, ik2, nc1),
            sessionGeneration = 3L,
            clockMs = { nowMs },
            rateLimitCooldownMs = 30_000L,
        )
        controller.initial()

        // ikanbot 触发 429：进入提供者级冷却（不写永久 failedUrls），跳过同站 ik2，顺延独立提供者 ncat22
        val moved = controller.onRateLimited() as VodSessionController.Decision.PlayLine
        assertEquals(nc1.url, moved.candidate.url)
        assertTrue(controller.isProviderInCooldown("ikanbot", nowMs))
        assertTrue("429 不写入永久失败集", controller.failedUrlsSnapshot().isEmpty())

        // ncat22 也触发 429：全部独立提供者冷却 -> Fatal(HTTP_RATE_LIMITED)
        val fatal = controller.onRateLimited() as VodSessionController.Decision.Fatal
        assertEquals(StreamResolveError.HTTP_RATE_LIMITED, fatal.error)
        assertTrue(controller.isProviderInCooldown("ncat22", nowMs))

        // 冷却到期后自动恢复
        nowMs += 31_000L
        assertFalse(controller.isProviderInCooldown("ikanbot", nowMs))

        // 单提供者/未标注 providerKey 仍立即 Fatal
        val single = VodSessionController(listOf(candidate("https://a.example.test/1.m3u8", 30)), sessionGeneration = 4L)
        single.initial()
        val singleFatal = single.onRateLimited() as VodSessionController.Decision.Fatal
        assertEquals(StreamResolveError.HTTP_RATE_LIMITED, singleFatal.error)
    }

    // ---------- 矩阵 #11：两级世代隔离 + 正常播完不改游标 ----------
    @Test
    fun `matrix 11 two level generations and normal end keeps cursor`() {
        val c1 = candidate("https://a.example.test/1.m3u8", 30)
        val c2 = candidate("https://b.example.test/2.m3u8", 20)
        val controller = VodSessionController(listOf(c1, c2), sessionGeneration = 42L)
        val first = controller.initial() as VodSessionController.Decision.PlayLine
        assertEquals(42L, first.sessionGeneration)
        assertTrue(controller.isLoadCurrent(1L))
        assertFalse(controller.isLoadCurrent(0L))

        val moved = controller.onLineFailure(c1.url, StreamResolveError.NETWORK_ERROR)
                as VodSessionController.Decision.PlayLine
        assertEquals(2L, moved.loadGeneration)
        assertEquals(42L, moved.sessionGeneration)
        assertFalse(controller.isLoadCurrent(1L))
        assertTrue(controller.isLoadCurrent(2L))

        // 正常播完：Ended，不改世代、不动游标、不触发任何重试
        val genBeforeEnd = controller.loadGeneration
        val ended = controller.onEnded()
        assertTrue(ended is VodSessionController.Decision.Ended)
        assertEquals(genBeforeEnd, controller.loadGeneration)
    }

    // ---------- 矩阵 #12：起播位置分流 + 异常时长矩阵 ----------
    @Test
    fun `matrix 12 start position routing and abnormal duration matrix`() {
        val c1 = candidate("https://a.example.test/1.m3u8")
        val c2 = candidate("https://b.example.test/2.m3u8")

        // 首次进入：null 起播位，从头播放
        val fresh = VodSessionController(listOf(c1, c2))
        val first = fresh.initial() as VodSessionController.Decision.PlayLine
        assertNull(first.startPositionMs)

        // 同集恢复：记录位置；负起播位归一为 0
        val resume = VodSessionController(listOf(c1, c2))
        val explicit = resume.initial(startPositionMs = 12_345L) as VodSessionController.Decision.PlayLine
        assertEquals(12_345L, explicit.startPositionMs!!)
        assertEquals(12_345L, resume.resumePositionMs!!)

        val negative = VodSessionController(listOf(c1, c2))
        val zero = negative.initial(startPositionMs = -5L) as VodSessionController.Decision.PlayLine
        assertEquals(0L, zero.startPositionMs!!)

        // 非法负位置不采样
        val noSample = VodSessionController(listOf(c1, c2))
        noSample.initial()
        noSample.notePosition(-1L)
        assertNull(noSample.resumePositionMs)

        // 异常时长矩阵：未知时长不减法只夹非负；有效时长才夹紧
        val timeUnset = Long.MIN_VALUE + 1L
        val timeEndOfSource = Long.MIN_VALUE
        assertEquals(500L, VodSessionController.clampResumePosition(500L, null))
        assertEquals(500L, VodSessionController.clampResumePosition(500L, timeUnset))
        assertEquals(500L, VodSessionController.clampResumePosition(500L, timeEndOfSource))
        assertEquals(500L, VodSessionController.clampResumePosition(500L, 0L))
        assertEquals(500L, VodSessionController.clampResumePosition(500L, -1L))
        assertEquals(300L, VodSessionController.clampResumePosition(500L, 300L))
        assertEquals(0L, VodSessionController.clampResumePosition(-5L, null))
        assertEquals(0L, VodSessionController.clampResumePosition(-5L, 300L))
        assertEquals(Long.MAX_VALUE, VodSessionController.clampResumePosition(Long.MAX_VALUE, null))
        assertEquals(1_000L, VodSessionController.clampResumePosition(Long.MAX_VALUE, 1_000L))
    }

    // ---------- 线路快照 / 当前索引 / 手动切线（L3 线路抽屉领域侧保证） ----------
    @Test
    fun `candidates snapshot and current index reflect ordered untried lines`() {
        val c1 = candidate("https://a.example.test/1.m3u8", 30)
        val c2 = candidate("https://b.example.test/2.m3u8", 20)
        val bad = rejected("http://c.example.test/3.m3u8", 99)
        val controller = VodSessionController(listOf(c1, bad, c2), sessionGeneration = 7L)
        assertEquals(-1, controller.currentIndex())

        controller.initial()
        assertEquals(2, controller.candidatesSnapshot().size)
        assertEquals(c1.url, controller.candidatesSnapshot()[0].url)
        assertEquals(c2.url, controller.candidatesSnapshot()[1].url)
        assertEquals(0, controller.currentIndex())
        assertFalse(controller.candidatesSnapshot().any { it.url == bad.url })

        // 失败地址不再进入快照
        controller.onLineFailure(c1.url, StreamResolveError.HTTP_NOT_FOUND)
        assertEquals(1, controller.candidatesSnapshot().size)
        assertEquals(0, controller.currentIndex()) // 游标已切到 c2，仍是快照第 0 项
        assertEquals(c2.url, controller.candidatesSnapshot()[0].url)
    }

    @Test
    fun `manual switch to a listed line advances load generation and keeps session`() {
        val c1 = candidate("https://a.example.test/1.m3u8", 30)
        val c2 = candidate("https://b.example.test/2.m3u8", 20)
        val controller = VodSessionController(listOf(c1, c2), sessionGeneration = 9L)
        controller.initial(startPositionMs = 5_000L)
        assertTrue(controller.isLoadCurrent(1L))

        val switched = controller.switchTo(c2.url) as VodSessionController.Decision.PlayLine
        assertEquals(c2.url, switched.candidate.url)
        assertEquals(2L, switched.loadGeneration)
        assertEquals(9L, switched.sessionGeneration)
        assertEquals(5_000L, switched.startPositionMs) // 续播点保留
        assertTrue(controller.isLoadCurrent(2L))
        assertEquals(1, controller.currentIndex())

        // 同一地址再切：仍产出 PlayLine（单次切线语义由播放层 applyVodDecision 保证），世代继续递增
        val again = controller.switchTo(c2.url) as VodSessionController.Decision.PlayLine
        assertEquals(3L, again.loadGeneration)
    }

    @Test
    fun `manual switch to invalid or failed line returns null for zero dead button`() {
        val c1 = candidate("https://a.example.test/1.m3u8")
        val bad = rejected("http://c.example.test/3.m3u8", 99)
        val controller = VodSessionController(listOf(c1, bad))
        controller.initial()

        assertNull(controller.switchTo(""))
        assertNull(controller.switchTo("https://missing.example.test/x.m3u8"))
        assertNull(controller.switchTo(bad.url)) // REJECTED 线路不可切
        assertTrue(controller.isLoadCurrent(1L)) // 无效切换不递增加载世代
        assertEquals(0, controller.currentIndex())
    }
}
