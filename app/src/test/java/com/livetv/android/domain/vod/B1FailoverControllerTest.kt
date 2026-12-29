package com.livetv.android.domain.vod

import com.livetv.android.domain.vod.ui.VodStartupDiagnosticFormatter
import com.livetv.android.domain.vod.ui.VodStartupEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VOD 播放故障转移编排离线单测：全部使用合成候选 / 假播放面 / 假时钟，零网络、零 Media3、零凭据。
 */
class B1FailoverControllerTest {

    /** 除显式测试过期世代外，均以控制器当前活跃世代投递错误。 */
    private fun VodPlaybackFailoverController.reportCurrent(context: VodPlaybackErrorContext) =
        onPlaybackError(context.copy(generation = currentGeneration()))

    private class FakeSurface : VodPlaybackSurface {
        var positionMs: Long = 30_000L
        var durationMs: Long? = 120_000L
        var refetchCount: Int = 0
        var nextGeneration: Long = 42L
        var cancelCount: Int = 0
        var applied: Triple<VodTimelineContinuityAction, String, Long>? = null
        var confirmReason: String? = null
        var fatalReason: String? = null
        val retrySchedules: MutableList<Pair<Long, Int>> = mutableListOf()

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
        override fun onRetryScheduled(delayMs: Long, attempt: Int) {
            retrySchedules += delayMs to attempt
        }
    }

    private fun candidate(
        siteKey: String,
        providerId: String,
        match: VodMatchStatus = VodMatchStatus.EXACT_MATCH,
        displayName: String = "",
        episodeId: String = "ep1",
    ) = VodAutoSourceCandidate(
        siteKey = siteKey,
        providerId = providerId,
        sourceId = "$siteKey-$providerId",
        mediaUrl = "https://media.example.test/$siteKey/$providerId.m3u8",
        matchStatus = match,
        qualityKey = VodQualityKey(siteKey, providerId),
        displayName = displayName,
        episodeId = episodeId,
    )

    private fun stableKey(c: VodAutoSourceCandidate): VodLineNegativeKey =
        VodLineNegativeKey.fromStableIdentity(
            siteKey = c.siteKey,
            providerId = c.providerId,
            sourceId = c.sourceId,
            episodeId = c.episodeId.ifBlank { VodPlaybackFailoverController.DEFAULT_EPISODE_ID },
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
        generation = 1L,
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
        generation = 1L,
    )

    @Test
    fun `signed 403 refetches same source exactly once before cross source switch`() {
        val (controller, surface, _) = fixture()
        val current = candidate("site-a", "p1")
        val backup = candidate("site-b", "p2")
        controller.beginPlayback(current, listOf(current, backup), activeDurationMs = 120_000L)

        val first = controller.reportCurrent(media403(signed = true))
        assertTrue(first is VodFailoverDecision.RefetchedSameSource)
        assertEquals(42L, (first as VodFailoverDecision.RefetchedSameSource).generation)
        assertEquals(1, surface.refetchCount)
        assertNull(surface.applied)
        assertFalse("同源重取先于跨源切换", surface.confirmReason != null)

        val second = controller.reportCurrent(media403(signed = true, alreadyRefetched = true))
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
        val decision = controller.reportCurrent(
            error(VodSiteError.HttpStatus(401, VodRequestStage.MEDIA), signed = true),
        )
        assertTrue(decision is VodFailoverDecision.RefetchedSameSource)
        assertEquals(1, surface.refetchCount)
    }

    @Test
    fun `unsigned 401 403 and geo block stop immediately without retry or cross site bypass`() {
        listOf(
            VodSiteError.HttpStatus(401, VodRequestStage.MEDIA),
            VodSiteError.HttpStatus(403, VodRequestStage.MEDIA),
            VodSiteError.GeoOrRoleBlocked,
        ).forEach { blockedError ->
            val (controller, surface, _) = fixture()
            val current = candidate("ikanbot", "ik-1")
            val backup = candidate("ncat22", "nc-1")
            controller.beginPlayback(current, listOf(current, backup), activeDurationMs = 120_000L)

            val decision = controller.reportCurrent(
                error(blockedError, signed = false, evidence = true),
            )
            assertTrue("明确无权限/地区限制应立即停止: $blockedError", decision is VodFailoverDecision.Failed)
            assertEquals("不得同源重取", 0, surface.refetchCount)
            assertNull("不得通过跨站切换规避", surface.applied)
            assertNotNull(surface.fatalReason)
        }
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
            controller.reportCurrent(error(upstream, signed = true))
            assertEquals("不得重取 $upstream", 0, surface.refetchCount)
        }
    }

    @Test
    fun `quality only trigger never switches even when a backup advertises 4k`() {
        val (controller, surface, _) = fixture()
        val current = candidate("site-a", "p1")
        val paper4k = candidate("site-b", "p2").copy(webLabels = setOf("4K", "2160p"))
        controller.beginPlayback(current, listOf(current, paper4k), activeDurationMs = 120_000L)

        val decision = controller.reportCurrent(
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

        val decision = controller.reportCurrent(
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

        val decision = controller.reportCurrent(
            error(VodSiteError.HttpStatus(404, VodRequestStage.MEDIA), newDurationMs = 118_000L, evidence = true),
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

        val decision = controller.reportCurrent(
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

        val decision = controller.reportCurrent(error(VodSiteError.NetworkUnavailable, evidence = true))
        assertTrue(decision is VodFailoverDecision.AwaitingUserConfirm)
        assertNull(surface.applied)
        assertNotNull(surface.confirmReason)
    }

    @Test
    fun `media3 observations write real quality metrics and pollution never lowers health`() {
        val (controller, _, store) = fixture()
        val key = VodQualityKey("site-a", "p1")
        val current = candidate("site-a", "p1", displayName = "高清线路")
        VodTraceRecorder.clear()
        val sessionId = VodTraceRecorder.beginSession()
        val trace = VodTraceContext(sessionId = sessionId, generation = 1)
        controller.beginPlayback(current, listOf(current), activeDurationMs = 120_000L)

        controller.observeTimeToFirstByte(120L)
        controller.observeTimeToFirstFrame(900L)
        controller.observeVideoSize(1920, 1080)
        controller.observeInputFormat("video/avc", 5_000_000)
        controller.observeRebuffer(atDiscontinuity = false)
        controller.observeRebuffer(atDiscontinuity = true) // #EXT-X-DISCONTINUITY 不当作广告重缓冲
        controller.observePlayedDuration(30_000L)
        controller.observePlayedDuration(60_000L)
        controller.commitObservation(VodQualityOutcome.SUCCESS, trace)
        assertEquals(
            "quality_written",
            VodTraceRecorder.snapshot().last().events.last().droppedReason,
        )

        val stats = store.get(key)!!
        assertEquals(900L, stats.ttffMs)
        assertEquals(120L, stats.ttfbMs)
        assertEquals(1080, stats.videoHeight)
        assertEquals(5_000_000, stats.bitrateBps)
        assertEquals("video/avc", stats.mimeType)
        assertEquals(1, stats.rebufferCount)
        assertEquals(60_000L, stats.totalPlayMs)
        assertEquals("1080p", controller.currentStatus().qualityLabel)
        assertEquals("高清线路", controller.currentStatus().currentSourceDisplayName)

        listOf(
            VodQualityOutcome.NETWORK_UNAVAILABLE,
            VodQualityOutcome.USER_CANCELLED,
            VodQualityOutcome.USER_SWITCHED_EPISODE,
            VodQualityOutcome.TIMEOUT,
        ).forEach { polluted ->
            controller.beginPlayback(current, listOf(current))
            repeat(4) { controller.observeRebuffer(false) }
            controller.commitObservation(polluted, trace)
            assertEquals(
                "污染 outcome 不得标记为已写入质量库",
                "quality_skip",
                VodTraceRecorder.snapshot().last().events.last().droppedReason,
            )
            val after = store.get(key)!!
            assertEquals("污染 outcome 不得增加重缓冲 $polluted", 1, after.rebufferCount)
            assertEquals(1.0, after.successRate, 0.0001)
        }
        VodTraceRecorder.clear()
    }

    @Test
    fun `skipCurrentCandidate advances in priority order without poisoning negative cache until exhausted`() {
        var nowMs = 1_000L
        val store = InMemoryVodSourceQualityStore(clockMs = { nowMs })
        val surface = FakeSurface()
        val negativeCache = VodLineNegativeCache(clockMs = { nowMs }, ttlMs = 60_000L)
        val controller = VodPlaybackFailoverController(
            selector = VodAutoSourceSelector(store),
            qualityStore = store,
            surface = surface,
            clockMs = { nowMs },
            negativeCache = negativeCache,
        )
        val ik1 = candidate("ikanbot", "ik-1", displayName = "优选线路 A")
        val nc1 = candidate("ncat22", "nc-1", displayName = "备用线路 B")
        val xf1 = candidate("xingfan", "xf-1", displayName = "兜底线路 C")
        val statuses = mutableListOf<VodPlaybackStatus>()
        controller.setStatusListener { statuses.add(it) }
        controller.beginPlayback(ik1, listOf(xf1, nc1, ik1), activeDurationMs = 120_000L)
        assertEquals(VodPlaybackMode.AUTO, controller.currentStatus().mode)
        assertEquals("优选线路 A", controller.currentStatus().currentSourceDisplayName)

        // 第一次「换一条」：ikanbot -> ncat22，且绝不写入全局负缓存
        val firstSkip = controller.skipCurrentCandidate()
        assertTrue(firstSkip is VodFailoverDecision.Switched)
        assertEquals("ncat22", (firstSkip as VodFailoverDecision.Switched).targetSiteKey)
        assertEquals("备用线路 B", controller.currentStatus().currentSourceDisplayName)
        assertFalse("换一条不得写入全局负缓存", negativeCache.isNegative(stableKey(ik1)))

        // 第二次「换一条」：ncat22 -> xingfan，仍不写负缓存
        val secondSkip = controller.skipCurrentCandidate()
        assertTrue(secondSkip is VodFailoverDecision.Switched)
        assertEquals("xingfan", (secondSkip as VodFailoverDecision.Switched).targetSiteKey)
        assertEquals("兜底线路 C", controller.currentStatus().currentSourceDisplayName)
        assertFalse("换一条不得写入全局负缓存", negativeCache.isNegative(stableKey(nc1)))

        // 第三次「换一条」：全部候选耗尽 -> 终态提示「暂无其他可用线路」
        val exhausted = controller.skipCurrentCandidate()
        assertTrue(exhausted is VodFailoverDecision.Failed)
        assertEquals(
            VodPlaybackFailoverController.NO_OTHER_AVAILABLE_LINE_REASON,
            (exhausted as VodFailoverDecision.Failed).reason,
        )
        assertEquals(0, negativeCache.size())
        controller.clearNotice()
        assertNull(controller.currentStatus().notice)
        assertTrue(statuses.all { it.mode == VodPlaybackMode.AUTO })
    }

    @Test
    fun `rate limit 429 cools down provider without negative cache and falls back to other providers`() {
        var nowMs = 10_000L
        val store = InMemoryVodSourceQualityStore(clockMs = { nowMs })
        val surface = FakeSurface()
        val negativeCache = VodLineNegativeCache(clockMs = { nowMs }, ttlMs = 60_000L)
        val controller = VodPlaybackFailoverController(
            selector = VodAutoSourceSelector(store),
            qualityStore = store,
            surface = surface,
            clockMs = { nowMs },
            negativeCache = negativeCache,
            rateLimitCooldownMs = 30_000L,
        )
        val ik1 = candidate("ikanbot", "ik-1", displayName = "主线一")
        val ik2 = candidate("ikanbot", "ik-2", displayName = "主线二")
        val nc1 = candidate("ncat22", "nc-1", displayName = "备线一")
        controller.beginPlayback(ik1, listOf(ik1, ik2, nc1), activeDurationMs = 120_000L)

        // ikanbot 返回 429：整个 ikanbot 进入冷却期，直接跳过 ik-2 顺延到独立提供者 ncat22
        val switched = controller.reportCurrent(
            error(VodSiteError.HttpStatus(429, VodRequestStage.MEDIA), evidence = true),
        )
        assertTrue(switched is VodFailoverDecision.Switched)
        assertEquals("ncat22", (switched as VodFailoverDecision.Switched).targetSiteKey)
        assertTrue(controller.isProviderInCooldown("ikanbot", nowMs))
        assertFalse("429 不写入永久负缓存", negativeCache.isNegative(stableKey(ik1)))

        // ncat22 也返回 429：所有独立提供者均处于冷却期 -> 终态 Failed
        val allCooled = controller.reportCurrent(
            error(VodSiteError.HttpStatus(429, VodRequestStage.MEDIA), evidence = true),
        )
        assertTrue(allCooled is VodFailoverDecision.Failed)
        assertTrue(controller.isProviderInCooldown("ncat22", nowMs))

        // 冷却期过后自动解除
        nowMs += 31_000L
        assertFalse(controller.isProviderInCooldown("ikanbot", nowMs))
        assertFalse(controller.isProviderInCooldown("ncat22", nowMs))
    }

    @Test
    fun `5xx server error performs finite backoff then switches cross source`() {
        val (controller, surface, _) = fixture()
        val current = candidate("ikanbot", "ik-1", displayName = "主线一")
        val backup = candidate("ncat22", "nc-1", displayName = "备线一")
        controller.beginPlayback(current, listOf(current, backup), activeDurationMs = 120_000L)

        val backoff = controller.reportCurrent(
            error(VodSiteError.HttpStatus(503, VodRequestStage.MEDIA), evidence = true),
        )
        assertTrue(backoff is VodFailoverDecision.RetryWithBackoff)
        assertEquals(1, (backoff as VodFailoverDecision.RetryWithBackoff).attempt)
        assertNull("退避阶段尚未切源", surface.applied)

        val switched = controller.reportCurrent(
            error(VodSiteError.HttpStatus(503, VodRequestStage.MEDIA), evidence = true),
        )
        assertTrue(switched is VodFailoverDecision.Switched)
        assertEquals("ncat22", (switched as VodFailoverDecision.Switched).targetSiteKey)
        assertEquals("备线一", controller.currentStatus().currentSourceDisplayName)
    }

    @Test
    fun `5xx backoff schedules a visible sanitized startup diagnostic`() {
        val (controller, surface, _) = fixture()
        val current = candidate("ikanbot", "ik-1", displayName = "主线一")
        controller.beginPlayback(current, listOf(current), activeDurationMs = 120_000L)

        val backoff = controller.reportCurrent(
            error(VodSiteError.HttpStatus(503, VodRequestStage.MEDIA), evidence = true),
        )

        assertTrue(backoff is VodFailoverDecision.RetryWithBackoff)
        val scheduled = surface.retrySchedules.single()
        assertEquals(1, scheduled.second)
        val line = VodStartupDiagnosticFormatter.format(
            VodStartupEvent.RetryScheduled(
                generation = 1L,
                delayMs = scheduled.first,
                attempt = scheduled.second,
            ),
        )
        assertTrue(line.contains("ms 后重试"))
        assertTrue(line.contains("第 1 次"))
        assertFalse(line.contains("://"))
        assertFalse(line.contains("token", ignoreCase = true))
    }

    @Test
    fun `runtime faults first frame rebuffering mid playback lost switch and sanitize display name`() {
        val (controller, _, _) = fixture()
        val rawLeak = candidate("ikanbot", "ik-1", displayName = "ikanbot")
        val safeBackup = candidate("ncat22", "nc-1", displayName = "高速专线")
        val urlLeak = candidate("xingfan", "xf-1", displayName = "https://secret.example.test/a?token=1")
        controller.beginPlayback(rawLeak, listOf(rawLeak, safeBackup, urlLeak), activeDurationMs = 120_000L)

        // 含裸 siteKey 的展示名必须被过滤，不透传给 UI
        assertNull(controller.currentStatus().currentSourceDisplayName)

        // 首帧失败 -> 自动切换至 ncat22，并同步更新合法可读展示名
        val afterFirstFrame = controller.onFirstFrameFailed()
        assertTrue(afterFirstFrame is VodFailoverDecision.Switched)
        assertEquals("ncat22", (afterFirstFrame as VodFailoverDecision.Switched).targetSiteKey)
        assertEquals("高速专线", controller.currentStatus().currentSourceDisplayName)

        // 持续缓冲超时 -> 切换至兜底 xingfan，含 URL/token 的展示名被屏蔽
        val afterRebuffer = controller.onSustainedRebuffering(positionMs = 40_000L)
        assertTrue(afterRebuffer is VodFailoverDecision.Switched)
        assertEquals("xingfan", (afterRebuffer as VodFailoverDecision.Switched).targetSiteKey)
        assertNull(controller.currentStatus().currentSourceDisplayName)

        // 播中来源失效 -> 全部耗尽后进入明确阻断态
        val afterLost = controller.onMidPlaybackSourceLost(positionMs = 50_000L)
        assertTrue(afterLost is VodFailoverDecision.AwaitingUserConfirm)
    }

    @Test
    fun `cross episode auto advance switches seamlessly from 38-episode provider to 40-episode provider on ep39`() {
        val (controller, _, _) = fixture()
        val entries = buildList {
            for (ep in 1..40) {
                add(
                    VodEpisodeKey(1, ep) to VodPlayCandidate(
                        siteKey = "ikanbot",
                        providerId = "ik-main",
                        sourceId = "src-a",
                        episodeRef = VodEpisodeRef("ikanbot", "w1", "src-a", "ep-$ep", null, "ik-main"),
                        displayName = "高速专线 A",
                        priority = 20,
                    ),
                )
            }
            for (ep in 1..38) {
                add(
                    VodEpisodeKey(1, ep) to VodPlayCandidate(
                        siteKey = "ncat22",
                        providerId = "nc-main",
                        sourceId = "src-b",
                        episodeRef = VodEpisodeRef("ncat22", "w1", "src-b", "ep-$ep", null, "nc-main"),
                        displayName = "稳定专线 B",
                        priority = 10,
                    ),
                )
            }
        }
        val playableIndex = VodEpisodePlayableIndex.build(
            entries = entries,
            sitePriority = listOf("ikanbot", "ncat22", "xingfan"),
        )

        // 当前在来源 B（ncat22）播放第 38 集，播完进入第 39 集：ncat22 缺失第 39 集，自动切往 ikanbot
        val ep39 = controller.selectNextEpisodeCandidates(
            currentEpisode = VodEpisodeKey(1, 38),
            playableIndex = playableIndex,
            preferredSiteKey = "ncat22",
        )
        assertEquals(VodEpisodeKey(1, 39), ep39.targetEpisode)
        assertNotNull(ep39.selected)
        assertEquals("ikanbot", ep39.selected!!.siteKey)
        assertEquals("ep-39", ep39.selected!!.episodeRef.episodeId)
        assertTrue(ep39.switchedProvider)

        // 第 37 -> 38 集时 ncat22 仍有第 38 集，保持在当前提供者不无故切换
        val ep38 = controller.selectNextEpisodeCandidates(
            currentEpisode = VodEpisodeKey(1, 37),
            playableIndex = playableIndex,
            preferredSiteKey = "ncat22",
        )
        assertEquals("ncat22", ep38.selected!!.siteKey)
        assertFalse(ep38.switchedProvider)
    }

    @Test
    fun `next episode candidates keep preferred site first then default six site priority`() {
        val (controller, _, _) = fixture()
        val sites = listOf("jisuzhuiju", "lxyy", "xifang", "xingfan", "ncat22", "ikanbot")
        val entries = sites.map { site ->
            VodEpisodeKey(1, 2) to VodPlayCandidate(
                siteKey = site,
                providerId = "$site-provider",
                sourceId = "$site-source",
                episodeRef = VodEpisodeRef(site, "w1", "$site-source", "ep-2", null, "$site-provider"),
                displayName = "线路",
                priority = 10,
            )
        }
        val playableIndex = VodEpisodePlayableIndex.build(
            entries = entries,
            sitePriority = VodPlaybackFailoverController.DEFAULT_SITE_PRIORITY,
        )

        val resolution = controller.selectNextEpisodeCandidates(
            currentEpisode = VodEpisodeKey(1, 1),
            playableIndex = playableIndex,
            preferredSiteKey = "jisuzhuiju",
        )

        assertEquals(
            listOf("jisuzhuiju", "ikanbot", "ncat22", "xingfan", "xifang", "lxyy"),
            resolution.orderedCandidates.map { it.siteKey },
        )
        assertEquals("jisuzhuiju", resolution.selected?.siteKey)
        assertFalse(resolution.switchedProvider)
    }

    @Test
    fun `signed 410 refetches same source once then records negative cache and switches`() {
        var nowMs = 1_000L
        val store = InMemoryVodSourceQualityStore(clockMs = { nowMs })
        val surface = FakeSurface()
        val negativeCache = VodLineNegativeCache(clockMs = { nowMs }, ttlMs = 60_000L)
        val controller = VodPlaybackFailoverController(
            selector = VodAutoSourceSelector(store),
            qualityStore = store,
            surface = surface,
            clockMs = { nowMs },
            negativeCache = negativeCache,
        )
        val current = candidate("ncat22", "p1")
        val backup = candidate("ncat22", "p2")
        controller.beginPlayback(current, listOf(current, backup), activeDurationMs = 120_000L)

        val first = controller.reportCurrent(
            error(VodSiteError.HttpStatus(410, VodRequestStage.MEDIA), signed = true),
        )
        assertTrue(first is VodFailoverDecision.RefetchedSameSource)
        assertEquals(1, surface.refetchCount)
        assertFalse("首次 410 走同源重取，尚不写负缓存", negativeCache.isNegative(stableKey(current)))

        val second = controller.reportCurrent(
            VodPlaybackErrorContext(
                error = VodSiteError.HttpStatus(410, VodRequestStage.MEDIA),
                trigger = VodPlaybackSwitchTrigger.UNRECOVERABLE_HTTP_OR_NETWORK,
                isSignedUrl = true,
                alreadyRefetched = true,
                positionMs = 30_000L,
                newDurationMs = 120_000L,
                timelineEvidenceVerified = true,
                generation = 1L,
            ),
        )
        assertTrue(second is VodFailoverDecision.Switched)
        assertEquals("p2", (second as VodFailoverDecision.Switched).targetProviderId)
        assertTrue("重取后仍 410 应写入短期负缓存", negativeCache.isNegative(stableKey(current)))
    }

    @Test
    fun `six site priority runs same source line then xingfan xifang jisuzhuiju lxyy`() {
        var nowMs = 5_000L
        val store = InMemoryVodSourceQualityStore(clockMs = { nowMs })
        val surface = FakeSurface()
        val negativeCache = VodLineNegativeCache(clockMs = { nowMs }, ttlMs = 60_000L)
        val controller = VodPlaybackFailoverController(
            selector = VodAutoSourceSelector(store),
            qualityStore = store,
            surface = surface,
            clockMs = { nowMs },
            negativeCache = negativeCache,
        )
        val ikanbot1 = candidate("ikanbot", "ik-1")
        val ikanbot2 = candidate("ikanbot", "ik-2")
        val ncat1 = candidate("ncat22", "nc-1")
        val xingfan1 = candidate("xingfan", "xf-1")
        val xifang1 = candidate("xifang", "xi-1")
        val jisuzhuiju1 = candidate("jisuzhuiju", "js-1")
        val lxyy1 = candidate("lxyy", "lx-1")
        val pool = listOf(lxyy1, jisuzhuiju1, xifang1, xingfan1, ncat1, ikanbot2, ikanbot1)
        controller.beginPlayback(ikanbot1, pool, activeDurationMs = 120_000L)

        // 1. 同源换线：ikanbot/ik-1 -> ikanbot/ik-2
        val step1 = controller.reportCurrent(error(VodSiteError.HttpStatus(404, VodRequestStage.MEDIA)))
        assertTrue(step1 is VodFailoverDecision.Switched)
        assertEquals("ikanbot", (step1 as VodFailoverDecision.Switched).targetSiteKey)
        assertEquals("ik-2", step1.targetProviderId)

        // 2. 跨源换命中：ikanbot 耗尽 -> ncat22/nc-1
        val step2 = controller.reportCurrent(error(VodSiteError.HttpStatus(404, VodRequestStage.MEDIA)))
        assertTrue(step2 is VodFailoverDecision.Switched)
        assertEquals("ncat22", (step2 as VodFailoverDecision.Switched).targetSiteKey)
        assertEquals("nc-1", step2.targetProviderId)

        // 3. 按默认优先级回退 xingfan：ncat22 耗尽 -> xingfan/xf-1
        val step3 = controller.reportCurrent(error(VodSiteError.HttpStatus(404, VodRequestStage.MEDIA)))
        assertTrue(step3 is VodFailoverDecision.Switched)
        assertEquals("xingfan", (step3 as VodFailoverDecision.Switched).targetSiteKey)
        assertEquals("xf-1", step3.targetProviderId)

        // 4. xingfan 耗尽 -> xifang
        val step4 = controller.reportCurrent(error(VodSiteError.HttpStatus(404, VodRequestStage.MEDIA)))
        assertTrue(step4 is VodFailoverDecision.Switched)
        assertEquals("xifang", (step4 as VodFailoverDecision.Switched).targetSiteKey)
        assertEquals("xi-1", step4.targetProviderId)

        // 5. xifang 耗尽 -> jisuzhuiju
        val step5 = controller.reportCurrent(error(VodSiteError.HttpStatus(404, VodRequestStage.MEDIA)))
        assertTrue(step5 is VodFailoverDecision.Switched)
        assertEquals("jisuzhuiju", (step5 as VodFailoverDecision.Switched).targetSiteKey)
        assertEquals("js-1", step5.targetProviderId)

        // 6. jisuzhuiju 耗尽 -> lxyy
        val step6 = controller.reportCurrent(error(VodSiteError.HttpStatus(404, VodRequestStage.MEDIA)))
        assertTrue(step6 is VodFailoverDecision.Switched)
        assertEquals("lxyy", (step6 as VodFailoverDecision.Switched).targetSiteKey)
        assertEquals("lx-1", step6.targetProviderId)

        // 7. 全部耗尽 -> 终态等待人工确认
        val step7 = controller.reportCurrent(error(VodSiteError.HttpStatus(404, VodRequestStage.MEDIA)))
        assertTrue(step7 is VodFailoverDecision.AwaitingUserConfirm)

        // 确认前三条均以稳定逻辑键记入短期负缓存
        assertTrue(negativeCache.isNegative(stableKey(ikanbot1)))
        assertTrue(negativeCache.isNegative(stableKey(ikanbot2)))
        assertTrue(negativeCache.isNegative(stableKey(ncat1)))
        assertTrue(negativeCache.isNegative(stableKey(xingfan1)))
        assertTrue(negativeCache.isNegative(stableKey(xifang1)))
        assertTrue(negativeCache.isNegative(stableKey(jisuzhuiju1)))
        assertTrue(negativeCache.isNegative(stableKey(lxyy1)))
    }

    @Test
    fun `stale generation callback is discarded without mutating state or negative cache`() {
        var nowMs = 2_000L
        val store = InMemoryVodSourceQualityStore(clockMs = { nowMs })
        val surface = FakeSurface()
        val negativeCache = VodLineNegativeCache(clockMs = { nowMs }, ttlMs = 60_000L)
        val controller = VodPlaybackFailoverController(
            selector = VodAutoSourceSelector(store),
            qualityStore = store,
            surface = surface,
            clockMs = { nowMs },
            negativeCache = negativeCache,
        )
        val current = candidate("ikanbot", "ik-1")
        val backup = candidate("ncat22", "nc-1")
        controller.beginPlayback(current, listOf(current, backup), activeDurationMs = 120_000L)
        val oldGeneration = controller.currentGeneration()

        // 切集/重新起播推进世代
        controller.beginPlayback(current, listOf(current, backup), activeDurationMs = 120_000L)
        val activeGeneration = controller.currentGeneration()
        assertTrue(activeGeneration > oldGeneration)

        val ignored = controller.onPlaybackError(
            VodPlaybackErrorContext(
                error = VodSiteError.HttpStatus(404, VodRequestStage.MEDIA),
                trigger = VodPlaybackSwitchTrigger.UNRECOVERABLE_HTTP_OR_NETWORK,
                generation = oldGeneration,
                timelineEvidenceVerified = true,
            ),
        )
        assertTrue(ignored is VodFailoverDecision.StaleGenerationIgnored)
        assertEquals(oldGeneration, (ignored as VodFailoverDecision.StaleGenerationIgnored).callbackGeneration)
        assertEquals(activeGeneration, ignored.activeGeneration)
        assertNull("过期回调不得触发切换", surface.applied)
        assertFalse("过期回调不得写入负缓存", negativeCache.isNegative(stableKey(current)))
    }

    @Test
    fun `network unavailable and user cancel do not poison negative cache`() {
        val store = InMemoryVodSourceQualityStore(clockMs = { 0L })
        val surface = FakeSurface()
        val negativeCache = VodLineNegativeCache(clockMs = { 1_000L }, ttlMs = 60_000L)
        val controller = VodPlaybackFailoverController(
            selector = VodAutoSourceSelector(store),
            qualityStore = store,
            surface = surface,
            clockMs = { 1_000L },
            negativeCache = negativeCache,
        )
        val current = candidate("ikanbot", "ik-1")
        val backup = candidate("ncat22", "nc-1")
        controller.beginPlayback(current, listOf(current, backup), activeDurationMs = 120_000L)

        controller.reportCurrent(error(VodSiteError.NetworkUnavailable, evidence = true))
        assertFalse("无网/DNS 故障不得写入负缓存", negativeCache.isNegative(stableKey(current)))

        controller.beginPlayback(current, listOf(current, backup), activeDurationMs = 120_000L)
        controller.reportCurrent(
            VodPlaybackErrorContext(
                error = VodSiteError.HttpStatus(403, VodRequestStage.MEDIA),
                trigger = VodPlaybackSwitchTrigger.UNRECOVERABLE_HTTP_OR_NETWORK,
                userCancelled = true,
                timelineEvidenceVerified = true,
                generation = 1L,
            ),
        )
        assertFalse("用户主动取消不得写入负缓存", negativeCache.isNegative(stableKey(current)))
    }
}
