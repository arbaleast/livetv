package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B-1 故障转移编排离线单测：全部使用合成候选 / 假播放面 / 假时钟，零网络、零 Media3、零凭据。
 */
class B1FailoverControllerTest {

    private class FakeSurface : VodPlaybackSurface {
        var positionMs: Long = 30_000L
        var durationMs: Long? = 120_000L
        var refetchCount: Int = 0
        var nextGeneration: Long = 42L
        var cancelCount: Int = 0
        var applied: Triple<VodTimelineContinuityAction, String, Long>? = null
        var confirmReason: String? = null
        var fatalReason: String? = null

        override fun currentPositionMs(): Long = positionMs
        override fun currentDurationMs(): Long? = durationMs
        override fun cancelPendingPreparations() { cancelCount++ }
        override fun refetchCurrentSource(): Long {
            refetchCount++
            return nextGeneration
        }
        override fun applyContinuity(
            action: VodTimelineContinuityAction,
            target: VodAutoSourceCandidate,
            startPositionMs: Long,
        ) {
            applied = Triple(action, target.providerId, startPositionMs)
        }
        override fun requireUserConfirm(reason: String) { confirmReason = reason }
        override fun reportFatal(reason: String) { fatalReason = reason }
    }

    private fun candidate(
        siteKey: String,
        providerId: String,
        match: VodMatchStatus = VodMatchStatus.EXACT_MATCH,
    ) = VodAutoSourceCandidate(
        siteKey = siteKey,
        providerId = providerId,
        sourceId = "$siteKey-$providerId",
        mediaUrl = "https://media.example.test/$siteKey/$providerId.m3u8",
        matchStatus = match,
        qualityKey = VodQualityKey(siteKey, providerId),
    )

    private fun fixture(): Triple<VodPlaybackFailoverController, FakeSurface, InMemoryVodSourceQualityStore> {
        val store = InMemoryVodSourceQualityStore(clockMs = { 0L })
        val surface = FakeSurface()
        val selector = VodAutoSourceSelector(store)
        val controller = VodPlaybackFailoverController(selector, store, surface, clockMs = { 0L })
        return Triple(controller, surface, store)
    }

    private fun media403(signed: Boolean, alreadyRefetched: Boolean = false) = VodPlaybackErrorContext(
        error = VodSiteError.HttpStatus(403, VodRequestStage.MEDIA),
        trigger = VodPlaybackSwitchTrigger.UNRECOVERABLE_HTTP_OR_NETWORK,
        isSignedUrl = signed,
        alreadyRefetched = alreadyRefetched,
        positionMs = 30_000L,
        newDurationMs = 120_000L,
        timelineEvidenceVerified = true,
    )

    private fun error(
        error: VodSiteError,
        trigger: VodPlaybackSwitchTrigger = VodPlaybackSwitchTrigger.UNRECOVERABLE_HTTP_OR_NETWORK,
        signed: Boolean = false,
        positionMs: Long = 30_000L,
        newDurationMs: Long? = 120_000L,
        evidence: Boolean = true,
    ) = VodPlaybackErrorContext(
        error = error,
        trigger = trigger,
        isSignedUrl = signed,
        positionMs = positionMs,
        newDurationMs = newDurationMs,
        timelineEvidenceVerified = evidence,
    )

    @Test
    fun `signed 403 refetches same source exactly once before cross source switch`() {
        val (controller, surface, _) = fixture()
        val current = candidate("site-a", "p1")
        val backup = candidate("site-b", "p2")
        controller.beginPlayback(current, listOf(current, backup), activeDurationMs = 120_000L)

        val first = controller.onPlaybackError(media403(signed = true))
        assertTrue(first is VodFailoverDecision.RefetchedSameSource)
        assertEquals(42L, (first as VodFailoverDecision.RefetchedSameSource).generation)
        assertEquals(1, surface.refetchCount)
        assertNull(surface.applied)
        assertFalse("同源重取先于跨源切换", surface.confirmReason != null)

        val second = controller.onPlaybackError(media403(signed = true, alreadyRefetched = true))
        assertTrue(second is VodFailoverDecision.Switched)
        val switched = second as VodFailoverDecision.Switched
        assertEquals("p2", switched.targetProviderId)
        assertEquals(VodTimelineContinuityAction.RESUME_AT_POSITION_WITH_NOTICE, switched.action)
        assertEquals(30_000L, switched.startPositionMs)
        assertEquals("预算只有 1 次，第二次错误不得重取", 1, surface.refetchCount)
        assertEquals(Triple(VodTimelineContinuityAction.RESUME_AT_POSITION_WITH_NOTICE, "p2", 30_000L), surface.applied)
    }

    @Test
    fun `signed 401 uses the same single refetch budget`() {
        val (controller, surface, _) = fixture()
        val current = candidate("site-a", "p1")
        controller.beginPlayback(current, listOf(current), activeDurationMs = 120_000L)
        val decision = controller.onPlaybackError(
            error(VodSiteError.HttpStatus(401, VodRequestStage.MEDIA), signed = true),
        )
        assertTrue(decision is VodFailoverDecision.RefetchedSameSource)
        assertEquals(1, surface.refetchCount)
    }

    @Test
    fun `404 tls and network errors never trigger same source refetch`() {
        listOf(
            VodSiteError.HttpStatus(404, VodRequestStage.MEDIA),
            VodSiteError.HttpStatus(404, VodRequestStage.RESOLVE),
            VodSiteError.TlsOrSafetyReject("tls-handshake-failed"),
            VodSiteError.NetworkUnavailable,
        ).forEach { upstream ->
            val (controller, surface, _) = fixture()
            val current = candidate("site-a", "p1")
            controller.beginPlayback(current, listOf(current), activeDurationMs = 120_000L)
            controller.onPlaybackError(error(upstream, signed = true))
            assertEquals("不得重取 $upstream", 0, surface.refetchCount)
        }
    }

    @Test
    fun `quality only trigger never switches even when a backup advertises 4k`() {
        val (controller, surface, _) = fixture()
        val current = candidate("site-a", "p1")
        val paper4k = candidate("site-b", "p2").copy(webLabels = setOf("4K", "2160p"))
        controller.beginPlayback(current, listOf(current, paper4k), activeDurationMs = 120_000L)

        val decision = controller.onPlaybackError(
            error(
                VodSiteError.HttpStatus(403, VodRequestStage.MEDIA),
                trigger = VodPlaybackSwitchTrigger.QUALITY_ONLY,
            ),
        )
        assertEquals(VodFailoverDecision.KeepCurrent, decision)
        assertNull(surface.applied)
        assertEquals(0, surface.refetchCount)
    }

    @Test
    fun `cross source without timeline evidence blocks automatic seek`() {
        val (controller, surface, _) = fixture()
        val current = candidate("site-a", "p1")
        val backup = candidate("site-b", "p2")
        controller.beginPlayback(current, listOf(current, backup), activeDurationMs = 120_000L)

        val decision = controller.onPlaybackError(
            error(
                VodSiteError.NetworkUnavailable,
                positionMs = 30_000L,
                newDurationMs = 122_000L, // 时长差 2s，在 ±15s 内，但无证据仍不得静默 seek
                evidence = false,
            ),
        )
        assertTrue(decision is VodFailoverDecision.AwaitingUserConfirm)
        assertNotNull(surface.confirmReason)
        assertNull("无证据时不得调用 seekTo", surface.applied)
    }

    @Test
    fun `cross source with verified evidence resumes at the observed position`() {
        val (controller, surface, _) = fixture()
        val current = candidate("site-a", "p1")
        val backup = candidate("site-b", "p2")
        controller.beginPlayback(current, listOf(current, backup), activeDurationMs = 120_000L)

        val decision = controller.onPlaybackError(
            error(VodSiteError.HttpStatus(500, VodRequestStage.MEDIA), newDurationMs = 118_000L, evidence = true),
        )
        assertTrue(decision is VodFailoverDecision.Switched)
        assertEquals(Triple(VodTimelineContinuityAction.RESUME_AT_POSITION_WITH_NOTICE, "p2", 30_000L), surface.applied)
    }

    @Test
    fun `duration mismatch beyond tolerance restarts from zero without silent seek`() {
        val (controller, surface, _) = fixture()
        val current = candidate("site-a", "p1")
        val backup = candidate("site-b", "p2")
        controller.beginPlayback(current, listOf(current, backup), activeDurationMs = 120_000L)

        val decision = controller.onPlaybackError(
            error(VodSiteError.NetworkUnavailable, newDurationMs = 60_000L, evidence = true),
        )
        assertTrue(decision is VodFailoverDecision.Switched)
        assertEquals(Triple(VodTimelineContinuityAction.RESTART_FROM_START_WITH_NOTICE, "p2", 0L), surface.applied)
    }

    @Test
    fun `non exact match backup is rejected without any automatic switch`() {
        val (controller, surface, _) = fixture()
        val current = candidate("site-a", "p1")
        val ambiguous = candidate("site-b", "p2", match = VodMatchStatus.AMBIGUOUS)
        controller.beginPlayback(current, listOf(current, ambiguous), activeDurationMs = 120_000L)

        val decision = controller.onPlaybackError(error(VodSiteError.NetworkUnavailable, evidence = true))
        assertTrue(decision is VodFailoverDecision.AwaitingUserConfirm)
        assertNull(surface.applied)
        assertNotNull(surface.confirmReason)
    }

    @Test
    fun `media3 observations write real quality metrics and pollution never lowers health`() {
        val (controller, _, store) = fixture()
        val key = VodQualityKey("site-a", "p1")
        val current = candidate("site-a", "p1")
        controller.beginPlayback(current, listOf(current), activeDurationMs = 120_000L)

        controller.observeTimeToFirstByte(120L)
        controller.observeTimeToFirstFrame(900L)
        controller.observeVideoSize(1920, 1080)
        controller.observeInputFormat("video/avc", 5_000_000)
        controller.observeRebuffer(atDiscontinuity = false)
        controller.observeRebuffer(atDiscontinuity = true) // #EXT-X-DISCONTINUITY 不当作广告重缓冲
        controller.observePlayedDuration(30_000L)
        controller.observePlayedDuration(60_000L)
        controller.commitObservation(VodQualityOutcome.SUCCESS)

        val stats = store.get(key)!!
        assertEquals(900L, stats.ttffMs)
        assertEquals(120L, stats.ttfbMs)
        assertEquals(1080, stats.videoHeight)
        assertEquals(5_000_000, stats.bitrateBps)
        assertEquals("video/avc", stats.mimeType)
        assertEquals(1, stats.rebufferCount)
        assertEquals(60_000L, stats.totalPlayMs)
        assertEquals("1080p", controller.currentStatus().qualityLabel)

        listOf(
            VodQualityOutcome.NETWORK_UNAVAILABLE,
            VodQualityOutcome.USER_CANCELLED,
            VodQualityOutcome.USER_SWITCHED_EPISODE,
            VodQualityOutcome.TIMEOUT,
        ).forEach { polluted ->
            controller.beginPlayback(current, listOf(current))
            repeat(4) { controller.observeRebuffer(false) }
            controller.commitObservation(polluted)
            val after = store.get(key)!!
            assertEquals("污染 outcome 不得增加重缓冲 $polluted", 1, after.rebufferCount)
            assertEquals(1.0, after.successRate, 0.0001)
        }
    }

    @Test
    fun `manual lock pauses automatic failover and exposes phase2 status api`() {
        val (controller, surface, _) = fixture()
        val current = candidate("site-a", "p1")
        val backup = candidate("site-b", "p2")
        controller.beginPlayback(current, listOf(current, backup), activeDurationMs = 120_000L)
        val statuses = mutableListOf<VodPlaybackStatus>()
        controller.setStatusListener { statuses.add(it) }

        controller.switchToManual("p2")
        assertEquals(VodPlaybackMode.MANUAL, controller.currentStatus().mode)
        assertEquals("p2", controller.currentStatus().manualProviderId)
        assertEquals(Triple(VodTimelineContinuityAction.RESTART_FROM_START_WITH_NOTICE, "p2", 0L), surface.applied)

        val blocked = controller.onPlaybackError(error(VodSiteError.NetworkUnavailable))
        assertTrue(blocked is VodFailoverDecision.AwaitingUserConfirm)
        assertEquals("p2", surface.applied?.second)

        controller.clearNotice()
        assertNull(controller.currentStatus().notice)
        controller.restoreAuto()
        assertEquals(VodPlaybackMode.AUTO, controller.currentStatus().mode)
        assertNull(controller.currentStatus().manualProviderId)
        assertTrue(statuses.isNotEmpty())
        assertTrue(statuses.any { it.mode == VodPlaybackMode.MANUAL })
    }
}
