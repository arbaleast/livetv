package com.livetv.android.domain.vod

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 0 回归：401/403/410 单点 force-refresh 与签名源统一判定（纯 JVM，零网络 / 零 Media3）。
 *
 * 播放器层只采样续播位置并上抛错误；同源单次重解析、预算耗尽切线/终态全部由
 * [VodPlaybackFailoverController] 裁决，两层通过 [isSignedMediaSource] 共享同一个判定来源。
 */
class VodForbiddenSingleRefreshTest {

    private fun VodPlaybackFailoverController.reportCurrent(context: VodPlaybackErrorContext) =
        onPlaybackError(context.copy(generation = currentGeneration()))

    private class FakeSurface : VodPlaybackSurface {
        var positionMs: Long = 42_000L
        var durationMs: Long? = 120_000L
        var refetchCount: Int = 0
        var cancelCount: Int = 0
        var applied: Triple<VodTimelineContinuityAction, String, Long>? = null
        var fatalReason: String? = null

        override fun currentPositionMs(): Long = positionMs
        override fun currentDurationMs(): Long? = durationMs
        override fun cancelPendingPreparations() { cancelCount++ }
        override fun refetchCurrentSource(): Long {
            refetchCount++
            return 42L
        }
        override fun applyContinuity(
            action: VodTimelineContinuityAction,
            target: VodAutoSourceCandidate,
            startPositionMs: Long,
        ) {
            applied = Triple(action, target.providerId, startPositionMs)
        }
        override fun requireUserConfirm(reason: String) { fatalReason = reason }
        override fun reportFatal(reason: String) { fatalReason = reason }
        override fun onRetryScheduled(delayMs: Long, attempt: Int) = Unit
    }

    private fun candidate(siteKey: String, providerId: String) = VodAutoSourceCandidate(
        siteKey = siteKey,
        providerId = providerId,
        sourceId = "$siteKey-$providerId",
        mediaUrl = "https://media.example.test/$siteKey/$providerId.m3u8",
        matchStatus = VodMatchStatus.EXACT_MATCH,
        qualityKey = VodQualityKey(siteKey, providerId),
    )

    private fun line(url: String, headers: Map<String, String> = emptyMap()) = VodLineCandidate(
        url = url,
        priority = 10,
        headers = headers,
        urlSafety = UrlSafetyState.VALIDATED_HTTPS,
        providerKey = "site-a",
    )

    private fun fixture(): Triple<VodPlaybackFailoverController, FakeSurface, InMemoryVodSourceQualityStore> {
        val store = InMemoryVodSourceQualityStore(clockMs = { 0L })
        val surface = FakeSurface()
        val controller = VodPlaybackFailoverController(
            selector = VodAutoSourceSelector(store),
            qualityStore = store,
            surface = surface,
            clockMs = { 0L },
        )
        return Triple(controller, surface, store)
    }

    private fun context(
        code: Int,
        signed: Boolean,
        alreadyRefetched: Boolean,
        positionMs: Long = 42_000L,
    ) = VodPlaybackErrorContext(
        error = VodSiteError.HttpStatus(code, VodRequestStage.MEDIA),
        trigger = VodPlaybackSwitchTrigger.UNRECOVERABLE_HTTP_OR_NETWORK,
        isSignedUrl = signed,
        alreadyRefetched = alreadyRefetched,
        positionMs = positionMs,
        newDurationMs = 120_000L,
        timelineEvidenceVerified = true,
        generation = 1L,
    )

    @Test
    fun `signed media source recognition covers query header and path signatures`() {
        assertTrue(isSignedMediaSource("https://cdn.example.test/v.m3u8?token=abc&expires=1700000000"))
        assertTrue(isSignedMediaSource("https://cdn.example.test/v.m3u8?sign=abc"))
        assertTrue(isSignedMediaSource("https://cdn.example.test/v.m3u8?auth_key=abc&tm=123"))
        assertTrue(isSignedMediaSource("https://cdn.example.test/v.m3u8", mapOf("Authorization" to "Bearer abc")))
        assertTrue(isSignedMediaSource("https://cdn.example.test/v.m3u8", mapOf("X-Sign" to "abc")))
        assertTrue(isSignedMediaSource("https://cdn.example.test/sign/abc/v.m3u8"))
        assertTrue(isSignedMediaSource("https://cdn.example.test/token/abc/v.m3u8"))
        assertFalse(isSignedMediaSource("https://cdn.example.test/v.m3u8"))
        assertFalse(isSignedMediaSource("https://cdn.example.test/v.m3u8?id=1&quality=hd"))
        assertFalse(isSignedMediaSource("https://cdn.example.test/v.m3u8", mapOf("Range" to "bytes=0-1023")))
        assertFalse(isSignedMediaSource(null))
    }

    @Test
    fun `signed 401 403 410 mid playback triggers exactly one refetch and keeps position`() {
        listOf(401, 403, 410).forEach { code ->
            val (controller, surface, _) = fixture()
            val current = candidate("site-a", "p1")
            val backup = candidate("site-b", "p2")
            controller.beginPlayback(current, listOf(current, backup), activeDurationMs = 120_000L)

            val signed = isSignedMediaSource("https://cdn.example.test/v.m3u8?token=abc")
            val first = controller.reportCurrent(context(code, signed = signed, alreadyRefetched = false))
            assertTrue("首次 $code 应做同源重解析", first is VodFailoverDecision.RefetchedSameSource)
            assertEquals(42L, (first as VodFailoverDecision.RefetchedSameSource).generation)
            assertEquals("同一次错误只允许 1 次 forceRefresh", 1, surface.refetchCount)
            assertEquals(1, surface.cancelCount)
            assertEquals("续播位置保持采样值", 42_000L, surface.positionMs)
            assertNull(surface.applied)

            val second = controller.reportCurrent(context(code, signed = signed, alreadyRefetched = true))
            assertTrue("预算耗尽后应切备用线: $code", second is VodFailoverDecision.Switched)
            assertEquals("p2", (second as VodFailoverDecision.Switched).targetProviderId)
            assertEquals(VodTimelineContinuityAction.RESUME_AT_POSITION_WITH_NOTICE, second.action)
            assertEquals(42_000L, second.startPositionMs)
            assertEquals("二次错误不得再穿透 forceRefresh", 1, surface.refetchCount)
        }
    }

    @Test
    fun `exhausted signed source without backup reaches terminal failure without extra refetch`() {
        val (controller, surface, _) = fixture()
        val current = candidate("site-a", "p1")
        controller.beginPlayback(current, listOf(current), activeDurationMs = 120_000L)

        val first = controller.reportCurrent(context(403, signed = true, alreadyRefetched = false))
        assertTrue(first is VodFailoverDecision.RefetchedSameSource)
        val second = controller.reportCurrent(context(403, signed = true, alreadyRefetched = true))
        assertTrue(second is VodFailoverDecision.Failed || second is VodFailoverDecision.AwaitingUserConfirm)
        assertEquals(1, surface.refetchCount)
    }

    @Test
    fun `refetch advances active generation and current generation can handle the next error`() {
        val (controller, surface, _) = fixture()
        val current = candidate("site-a", "p1")
        val backup = candidate("site-b", "p2")
        controller.beginPlayback(current, listOf(current, backup), activeDurationMs = 120_000L)
        val oldGeneration = controller.currentGeneration()

        val first = controller.reportCurrent(context(403, signed = true, alreadyRefetched = false))
        assertTrue(first is VodFailoverDecision.RefetchedSameSource)
        val currentGeneration = controller.currentGeneration()
        assertTrue("refetch 必须推进 failover activeGeneration", currentGeneration > oldGeneration)

        val stale = controller.onPlaybackError(
            context(403, signed = true, alreadyRefetched = false).copy(generation = oldGeneration),
        )
        assertTrue("旧 failover 世代的错误仍应丢弃", stale is VodFailoverDecision.StaleGenerationIgnored)

        val next = controller.onPlaybackError(
            context(403, signed = true, alreadyRefetched = true).copy(generation = currentGeneration),
        )
        assertTrue("使用 currentGeneration 的后续错误应继续进入回退链", next is VodFailoverDecision.Switched)
        assertEquals("p2", (next as VodFailoverDecision.Switched).targetProviderId)
        assertEquals(1, surface.refetchCount)
    }

    @Test
    fun `playback recovery resets single refetch budget but keeps active generation monotonic`() {
        val (controller, surface, _) = fixture()
        val current = candidate("site-a", "p1")
        controller.beginPlayback(current, listOf(current), activeDurationMs = 120_000L)

        val first = controller.reportCurrent(context(403, signed = true, alreadyRefetched = false))
        assertTrue(first is VodFailoverDecision.RefetchedSameSource)
        val generationBeforeRecovery = controller.currentGeneration()
        assertEquals(1, surface.refetchCount)

        controller.onPlaybackRecovered()
        assertEquals(
            "恢复不得重置 activeGeneration，旧异步回调仍需被隔离",
            generationBeforeRecovery,
            controller.currentGeneration(),
        )

        val second = controller.reportCurrent(context(403, signed = true, alreadyRefetched = false))
        assertTrue("正常恢复后再次过期应允许再重取 1 次", second is VodFailoverDecision.RefetchedSameSource)
        assertEquals(2, surface.refetchCount)
    }

    @Test
    fun `unsigned 401 403 stops immediately without force refresh and both layers agree`() {
        listOf(401, 403).forEach { code ->
            val url = "https://cdn.example.test/v.m3u8?id=1"
            val headers = mapOf("Range" to "bytes=0-1023")
            val signed = isSignedMediaSource(url, headers)
            assertFalse("无签名信号应判为非签名源", signed)

            val (controller, surface, _) = fixture()
            val current = candidate("site-a", "p1")
            val backup = candidate("site-b", "p2")
            controller.beginPlayback(current, listOf(current, backup), activeDurationMs = 120_000L)
            val failover = controller.reportCurrent(context(code, signed = signed, alreadyRefetched = false))
            assertTrue("非签名源 $code 直接权限/地域终态", failover is VodFailoverDecision.Failed)
            assertEquals(0, surface.refetchCount)
            assertNull(surface.applied)

            val session = VodSessionController(listOf(line(url, headers)))
            session.initial()
            val decision = session.onForbidden(url, isSignedUrl = signed)
            assertTrue("会话层判定应一致", decision is VodSessionController.Decision.Fatal)
        }
    }

    @Test
    fun `header or path signed url without query is treated identically by both layers`() {
        listOf(
            "https://cdn.example.test/v.m3u8" to mapOf("Authorization" to "Bearer abc"),
            "https://cdn.example.test/sign/abc/v.m3u8" to emptyMap<String, String>(),
        ).forEach { (url, headers) ->
            val signed = isSignedMediaSource(url, headers)
            assertTrue("无 query 的 Header/路径签名应识别为签名源: $url", signed)

            val session = VodSessionController(listOf(line(url, headers)))
            session.initial()
            assertEquals(
                "会话层应触发单次有界重解析",
                VodSessionController.Decision.ReResolve::class.java,
                session.onForbidden(url, isSignedUrl = signed).javaClass,
            )

            val (controller, surface, _) = fixture()
            val current = candidate("site-a", "p1")
            controller.beginPlayback(current, listOf(current), activeDurationMs = 120_000L)
            val failover = controller.reportCurrent(context(403, signed = signed, alreadyRefetched = false))
            assertTrue("编排层应触发单次同源重解析", failover is VodFailoverDecision.RefetchedSameSource)
            assertEquals(1, surface.refetchCount)
        }
    }

    @Test
    fun `player manager delegates 401 403 410 instead of applying session decision`() {
        val text = File("src/main/java/com/livetv/android/player/PlayerManager.kt").readText(Charsets.UTF_8)
        val branch = text.substringAfter("401, 403, 410 ->")
            .substringBefore('\n')
        assertTrue("播放器层只上抛错误: $branch", branch.contains("dispatch(PlaybackEvent.Fatal(mapped))"))
        assertFalse("播放器层不得再调用 onForbidden 穿透重解析", branch.contains("onForbidden"))
    }
}
