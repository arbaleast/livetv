package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VodAutoSourceSelectorTest {

    private fun store(
        nowProvider: () -> Long = { 0L },
        minSamples: Int = 2,
    ): InMemoryVodSourceQualityStore = InMemoryVodSourceQualityStore(
        clockMs = nowProvider,
        minSamples = minSamples,
    )

    private fun record(
        store: InMemoryVodSourceQualityStore,
        key: VodQualityKey,
        successes: Int,
        failures: Int = 0,
        height: Int = 1080,
        width: Int = 1920,
        bitrateBps: Int = 5_000_000,
        ttffMs: Long = 100L,
        rebufferCount: Int = 0,
        playedMs: Long = 60_000L,
    ) {
        repeat(successes) {
            store.record(
                VodQualityObservation(
                    key = key,
                    outcome = VodQualityOutcome.SUCCESS,
                    ttffMs = ttffMs,
                    videoWidth = width,
                    videoHeight = height,
                    bitrateBps = bitrateBps,
                    mimeType = "application/vnd.apple.mpegurl",
                    rebufferCount = rebufferCount,
                    playedMs = playedMs,
                ),
            )
        }
        repeat(failures) {
            store.record(
                VodQualityObservation(
                    key = key,
                    outcome = VodQualityOutcome.FAILURE,
                    ttffMs = null,
                    playedMs = 0L,
                ),
            )
        }
    }

    private fun candidate(
        providerId: String,
        siteKey: String = "site-a",
        readyAtMs: Long? = 0L,
        matchStatus: VodMatchStatus = VodMatchStatus.EXACT_MATCH,
        availability: VodSourceAvailability = VodSourceAvailability.AVAILABLE,
        error: VodSiteError? = null,
        circuitOpen: Boolean = false,
        mediaUrl: String = "https://media.pomo-fixture.example/$providerId/stream.m3u8",
        webLabels: Set<String> = emptySet(),
        discontinuityCount: Int = 0,
    ): VodAutoSourceCandidate = VodAutoSourceCandidate(
        siteKey = siteKey,
        providerId = providerId,
        sourceId = providerId,
        mediaUrl = mediaUrl,
        matchStatus = matchStatus,
        availability = availability,
        error = error,
        circuitOpen = circuitOpen,
        readyAtMs = readyAtMs,
        webLabels = webLabels,
        discontinuityCount = discontinuityCount,
    )

    private fun selector(
        store: InMemoryVodSourceQualityStore,
        nowProvider: () -> Long = { 0L },
        maxWaitMs: Long = 500L,
        preparationDeadlineMs: Long = 5_000L,
    ): VodAutoSourceSelector = VodAutoSourceSelector(
        qualityStore = store,
        clockMs = nowProvider,
        minSamples = 2,
        maxQualityUpgradeWaitMs = maxWaitMs,
        preparationDeadlineMs = preparationDeadlineMs,
        baselineHeightPx = 1080,
        minSuccessRate = 0.85,
        maxRebufferRatePerMinute = 2.0,
    )

    @Test
    fun `hard gates reject non-exact unsafe open unavailable unverified and geo candidates`() {
        val store = store()
        val selector = selector(store)
        val valid = candidate("valid")
        val badCandidates = listOf(
            valid.copy(sourceId = "not-exact", providerId = "not-exact", matchStatus = VodMatchStatus.AMBIGUOUS),
            valid.copy(sourceId = "unsafe", providerId = "unsafe", mediaUrl = "http://media.example.invalid/a.m3u8"),
            valid.copy(sourceId = "open", providerId = "open", circuitOpen = true),
            valid.copy(sourceId = "unavailable", providerId = "unavailable", availability = VodSourceAvailability.UNAVAILABLE),
            valid.copy(sourceId = "unverified", providerId = "unverified", availability = VodSourceAvailability.UNVERIFIED),
            valid.copy(sourceId = "geo", providerId = "geo", error = VodSiteError.GeoOrRoleBlocked),
        )

        val pool = selector.filterCandidates(listOf(valid) + badCandidates)

        assertEquals(listOf("valid"), pool.eligible.map { it.sourceId })
        assertEquals(
            setOf(
                VodAutoRejectionReason.NOT_EXACT_MATCH,
                VodAutoRejectionReason.UNSAFE_URL,
                VodAutoRejectionReason.CIRCUIT_OPEN,
                VodAutoRejectionReason.UNAVAILABLE,
                VodAutoRejectionReason.UNVERIFIED,
                VodAutoRejectionReason.GEO_OR_ROLE_BLOCKED,
            ),
            pool.rejected.map { it.reason }.toSet(),
        )
    }

    @Test
    fun `observed reliability and quality use strict order and labels never override measured quality`() {
        val store = store()
        val stable720 = VodQualityKey("site-a", "stable720")
        val unstable4k = VodQualityKey("site-a", "unstable4k")
        val label1080 = VodQualityKey("site-a", "label1080")
        val measured4k = VodQualityKey("site-a", "measured4k")
        val discontinuous1080 = VodQualityKey("site-a", "discontinuous1080")
        record(store, stable720, successes = 3, height = 720)
        record(store, unstable4k, successes = 2, failures = 2, height = 2160)
        record(store, label1080, successes = 3, height = 1080)
        record(store, measured4k, successes = 3, height = 2160)
        record(store, discontinuous1080, successes = 3, height = 1080)

        val selector = selector(store)
        assertEquals(
            "stable720",
            selector.rankCandidates(
                listOf(
                    candidate("unstable4k"),
                    candidate("stable720"),
                ),
            ).first().providerId,
        )
        assertEquals(
            "measured4k",
            selector.rankCandidates(
                listOf(
                    candidate("label1080", webLabels = setOf("4K")),
                    candidate("measured4k"),
                ),
            ).first().providerId,
        )
        assertEquals(
            "discontinuous1080",
            selector.rankCandidates(
                listOf(
                    candidate("discontinuous1080", discontinuityCount = 12),
                    candidate("stable720", discontinuityCount = 0),
                ),
            ).first().providerId,
        )
    }

    @Test
    fun `web label breaks only an otherwise close tie`() {
        val store = store()
        record(store, VodQualityKey("site-a", "labeled"), successes = 3, height = 1080)
        record(store, VodQualityKey("site-a", "plain"), successes = 3, height = 1080)
        val selector = selector(store)

        val ranked = selector.rankCandidates(
            listOf(
                candidate("plain"),
                candidate("labeled", webLabels = setOf("4K")),
            ),
        )

        assertEquals("labeled", ranked.first().providerId)
    }

    @Test
    fun `initial preparation plan defaults to two and expands only when requested without ready candidates`() {
        val store = store()
        listOf("third", "second", "first").forEach { provider ->
            record(store, VodQualityKey("site-a", provider), successes = 3, height = 1080)
        }
        val selector = selector(store)
        val candidates = listOf(
            candidate("third"),
            candidate("second"),
            candidate("first"),
        )

        assertEquals(2, selector.planInitialCandidates(candidates).size)
        assertEquals(
            3,
            selector.planInitialCandidates(
                candidates.map { it.copy(readyAtMs = null) },
                expandIfNeeded = true,
                nowMs = 0L,
            ).size,
        )
        assertEquals(
            2,
            selector.planInitialCandidates(
                candidates,
                expandIfNeeded = true,
                nowMs = 0L,
            ).size,
        )
    }

    @Test
    fun `reliable baseline starts immediately with zero wait`() {
        val store = store()
        record(store, VodQualityKey("site-a", "current1080"), successes = 3, height = 1080)
        val selector = selector(store)
        val current = candidate("current1080", readyAtMs = 0L)
        val future = candidate("future4k", readyAtMs = null, webLabels = setOf("4K"))

        val decision = selector.decide(listOf(current, future), startedAtMs = 0L, nowMs = 0L)

        assertEquals(VodAutoDecisionStatus.PLAY, decision.status)
        assertEquals("current1080", decision.selected?.providerId)
        assertEquals(VodAutoDecisionReason.BASELINE_SATISFIED_IMMEDIATE, decision.reason)
        assertEquals(0L, decision.waitedMs)
    }

    @Test
    fun `cold start selects the first ready candidate without waiting`() {
        val store = store()
        val selector = selector(store)
        val first = candidate("cold-first", readyAtMs = 0L)
        val later = candidate("cold-later", readyAtMs = 200L)

        val decision = selector.decide(listOf(later, first), startedAtMs = 0L, nowMs = 0L)

        assertEquals(VodAutoDecisionStatus.PLAY, decision.status)
        assertEquals("cold-first", decision.selected?.providerId)
        assertEquals(VodAutoDecisionReason.COLD_START_FAST_START, decision.reason)
        assertEquals(0L, decision.waitedMs)
    }

    @Test
    fun `720p waits at most 500ms for a reliable 1080p candidate and starts immediately when it arrives`() {
        val store = store()
        record(store, VodQualityKey("site-a", "current720"), successes = 3, height = 720)
        record(store, VodQualityKey("site-a", "upgrade1080"), successes = 3, height = 1080)
        val selector = selector(store)
        val current = candidate("current720", readyAtMs = 0L)
        val inFlight = candidate("upgrade1080", readyAtMs = null)

        val at499 = selector.decide(listOf(current, inFlight), startedAtMs = 0L, nowMs = 499L)
        assertEquals(VodAutoDecisionStatus.WAIT, at499.status)
        assertEquals(VodAutoDecisionReason.UPGRADE_WAITING, at499.reason)
        assertEquals(499L, at499.waitedMs)

        val at500 = selector.decide(listOf(current, inFlight), startedAtMs = 0L, nowMs = 500L)
        assertEquals(VodAutoDecisionStatus.PLAY, at500.status)
        assertEquals("current720", at500.selected?.providerId)
        assertEquals(VodAutoDecisionReason.UPGRADE_WINDOW_EXPIRED, at500.reason)
        assertEquals(500L, at500.waitedMs)

        val upgraded = selector.decide(
            listOf(current, inFlight.copy(readyAtMs = 300L)),
            startedAtMs = 0L,
            nowMs = 300L,
        )
        assertEquals(VodAutoDecisionStatus.PLAY, upgraded.status)
        assertEquals("upgrade1080", upgraded.selected?.providerId)
        assertEquals(VodAutoDecisionReason.UPGRADE_COMPLETED, upgraded.reason)
        assertEquals(300L, upgraded.waitedMs)
    }

    @Test
    fun `global preparation deadline prevents an unbounded wait`() {
        val store = store()
        record(store, VodQualityKey("site-a", "current720"), successes = 3, height = 720)
        record(store, VodQualityKey("site-a", "upgrade1080"), successes = 3, height = 1080)
        val selector = selector(store, preparationDeadlineMs = 200L)
        val current = candidate("current720", readyAtMs = 0L)
        val inFlight = candidate("upgrade1080", readyAtMs = null)

        val at199 = selector.decide(listOf(current, inFlight), startedAtMs = 0L, nowMs = 199L)
        assertEquals(VodAutoDecisionStatus.WAIT, at199.status)

        val at200 = selector.decide(listOf(current, inFlight), startedAtMs = 0L, nowMs = 200L)
        assertEquals(VodAutoDecisionStatus.PLAY, at200.status)
        assertEquals("current720", at200.selected?.providerId)
        assertEquals(VodAutoDecisionReason.GLOBAL_DEADLINE_EXPIRED, at200.reason)
    }

    @Test
    fun `low confidence upgrade is not waited for`() {
        val store = store()
        record(store, VodQualityKey("site-a", "current720"), successes = 3, height = 720)
        val selector = selector(store)
        val current = candidate("current720", readyAtMs = 0L)
        val coldHigh = candidate("cold1080", readyAtMs = null)

        val decision = selector.decide(listOf(current, coldHigh), startedAtMs = 0L, nowMs = 0L)

        assertEquals(VodAutoDecisionStatus.PLAY, decision.status)
        assertEquals("current720", decision.selected?.providerId)
        assertEquals(VodAutoDecisionReason.LOW_VALUE_UPGRADE_IMMEDIATE, decision.reason)
        assertEquals(0L, decision.waitedMs)
    }

    @Test
    fun `stable playback rejects quality-only switches and allows verified failure failover`() {
        val selector = selector(store())

        assertEquals(
            VodStablePlaybackSwitchDecision.KEEP_CURRENT,
            selector.stablePlaybackSwitchDecision(VodPlaybackSwitchTrigger.QUALITY_ONLY),
        )
        listOf(
            VodPlaybackSwitchTrigger.UNRECOVERABLE_HTTP_OR_NETWORK,
            VodPlaybackSwitchTrigger.CONTINUOUS_LOAD_TIMEOUT,
            VodPlaybackSwitchTrigger.SUSTAINED_REBUFFERING,
            VodPlaybackSwitchTrigger.PERSISTENT_PLAYER_FAILURE,
        ).forEach { trigger ->
            assertEquals(
                VodStablePlaybackSwitchDecision.ALLOW_FAILOVER,
                selector.stablePlaybackSwitchDecision(trigger),
            )
        }
    }

    @Test
    fun `no exact candidate and all candidates failed are distinct failure reasons`() {
        val selector = selector(store())
        val notExact = selector.decide(
            listOf(candidate("ambiguous", matchStatus = VodMatchStatus.AMBIGUOUS)),
            startedAtMs = 0L,
            nowMs = 0L,
        )
        assertEquals(VodAutoDecisionReason.NO_EXACT_MATCH_CANDIDATES, notExact.reason)

        val allFailed = selector.decide(
            listOf(candidate("open", circuitOpen = true)),
            startedAtMs = 0L,
            nowMs = 0L,
        )
        assertEquals(VodAutoDecisionReason.ALL_CANDIDATES_FAILED, allFailed.reason)
    }
}
