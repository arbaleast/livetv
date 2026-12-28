package com.livetv.android.data.vod

import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.UrlSafetyState
import com.livetv.android.domain.vod.VodAutoDecisionReason
import com.livetv.android.domain.vod.VodAutoSourceCandidate
import com.livetv.android.domain.vod.VodAutoSourceSelector
import com.livetv.android.domain.vod.VodCircuitBreaker
import com.livetv.android.domain.vod.VodCircuitLayer
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLineCandidate
import com.livetv.android.domain.vod.VodMatchStatus
import com.livetv.android.domain.vod.VodOneShotManifestEntry
import com.livetv.android.domain.vod.VodOneShotManifestHandoff
import com.livetv.android.domain.vod.VodQualityKey
import com.livetv.android.domain.vod.VodQualityObservation
import com.livetv.android.domain.vod.VodQualityOutcome
import com.livetv.android.domain.vod.VodResolvedSession
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSiteGenerationTracker
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodSourceQualityStore
import com.livetv.android.domain.vod.InMemoryVodSourceQualityStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VodCandidatePreparationCoordinatorTest {

    private class ManualScheduler : VodPreparationScheduler {
        private class Task(val cancelled: () -> Boolean, val action: () -> Unit) : VodPreparationCancellable {
            var isCancelled = false
                private set

            override fun cancel() {
                isCancelled = true
            }

            fun run() {
                if (!isCancelled && !cancelled()) action()
            }
        }

        private val executions = mutableListOf<Task>()
        private val scheduled = mutableListOf<Task>()

        val executionCount: Int get() = executions.size

        override fun schedule(delayMs: Long, task: () -> Unit): VodPreparationCancellable {
            val wrapper = Task({ false }, task)
            scheduled += wrapper
            return wrapper
        }

        override fun execute(task: () -> Unit): VodPreparationCancellable {
            val wrapper = Task({ false }, task)
            executions += wrapper
            return wrapper
        }

        fun runExecution(index: Int) {
            executions[index].run()
        }

        fun runScheduled(index: Int) {
            scheduled[index].run()
        }

        fun scheduledCount(): Int = scheduled.size
    }

    private class FakePreparer : VodCandidatePreparer {
        val requests = mutableListOf<VodPreparationRequest>()
        val results = mutableMapOf<String, VodPreparationResult?>()

        override fun prepare(
            request: VodPreparationRequest,
            token: VodPreparationToken,
        ): VodPreparationResult? {
            requests += request
            return results[request.candidate.providerId]
        }

        fun calledProviders(): Set<String> = requests.map { it.candidate.providerId }.toSet()
    }

    private val ref = VodEpisodeRef(
        siteKey = "site-a",
        workId = "1001",
        sourceId = "source-1",
        episodeId = "episode-1",
        playPageUrl = null,
        providerId = "provider-a",
    )

    private fun session(
        providerId: String,
        expiresAtMs: Long = 10_000L,
    ): VodResolvedSession = VodResolvedSession(
        episodeRef = ref,
        candidates = listOf(
            VodLineCandidate(
                url = "https://media.vod-fixture.example/$providerId/stream.m3u8",
                priority = 0,
                headers = emptyMap(),
                allowedHeaderHosts = emptySet(),
                mimeType = "application/vnd.apple.mpegurl",
                urlSafety = UrlSafetyState.VALIDATED_HTTPS,
            ),
        ),
        expiresAtMs = expiresAtMs,
        resolvedAtMs = 0L,
    )

    private fun candidate(
        providerId: String,
        matchStatus: VodMatchStatus = VodMatchStatus.EXACT_MATCH,
        availability: VodSourceAvailability = VodSourceAvailability.AVAILABLE,
        mediaUrl: String = "https://media.vod-fixture.example/$providerId/stream.m3u8",
        circuitOpen: Boolean = false,
        error: VodSiteError? = null,
    ): VodAutoSourceCandidate = VodAutoSourceCandidate(
        siteKey = "site-a",
        providerId = providerId,
        sourceId = providerId,
        mediaUrl = mediaUrl,
        matchStatus = matchStatus,
        availability = availability,
        error = error,
        circuitOpen = circuitOpen,
        readyAtMs = null,
    )

    private fun recordQuality(
        store: InMemoryVodSourceQualityStore,
        providerId: String,
        height: Int = 1080,
        successes: Int = 3,
    ) {
        val key = VodQualityKey("site-a", providerId)
        repeat(successes) {
            store.record(
                VodQualityObservation(
                    key = key,
                    outcome = VodQualityOutcome.SUCCESS,
                    ttffMs = 100L,
                    videoWidth = 1920,
                    videoHeight = height,
                    bitrateBps = 5_000_000,
                    mimeType = "application/vnd.apple.mpegurl",
                    playedMs = 60_000L,
                ),
            )
        }
    }

    private fun fixture(
        now: () -> Long = { 0L },
        store: InMemoryVodSourceQualityStore = InMemoryVodSourceQualityStore(clockMs = now, minSamples = 2),
        scheduler: ManualScheduler = ManualScheduler(),
        preparer: FakePreparer = FakePreparer(),
        generationTracker: VodSiteGenerationTracker = VodSiteGenerationTracker(),
        breaker: VodCircuitBreaker = VodCircuitBreaker(),
        handoff: VodOneShotManifestHandoff = VodOneShotManifestHandoff(clockMs = now),
        preparationDeadlineMs: Long = 5_000L,
    ): VodCandidatePreparationCoordinator {
        val selector = VodAutoSourceSelector(
            qualityStore = store,
            clockMs = now,
            minSamples = 2,
            preparationDeadlineMs = preparationDeadlineMs,
            baselineHeightPx = 1080,
        )
        return VodCandidatePreparationCoordinator(
            selector = selector,
            qualityStore = store,
            breaker = breaker,
            handoff = handoff,
            generationTracker = generationTracker,
            scheduler = scheduler,
            preparer = preparer,
            clockMs = now,
            preparationDeadlineMs = preparationDeadlineMs,
        )
    }

    @Test
    fun `hard gates reject non exact unsafe open unavailable and geo candidates`() {
        val preparer = FakePreparer()
        preparer.results["good"] = VodPreparationResult(session("good"))
        val scheduler = ManualScheduler()
        val coordinator = fixture(scheduler = scheduler, preparer = preparer)
        val outcomes = mutableListOf<VodPreparationOutcome>()

        coordinator.start(
            ref,
            listOf(
                candidate("good"),
                candidate("not-exact", matchStatus = VodMatchStatus.AMBIGUOUS),
                candidate("unsafe", mediaUrl = "http://media.example.invalid/a.m3u8"),
                candidate("open", circuitOpen = true),
                candidate("unavailable", availability = VodSourceAvailability.UNAVAILABLE),
                candidate("unverified", availability = VodSourceAvailability.UNVERIFIED),
                candidate("geo", error = VodSiteError.GeoOrRoleBlocked),
            ),
            "policy-1",
        ) { outcomes += it }

        assertEquals(1, scheduler.executionCount)
        scheduler.runExecution(0)
        assertEquals(1, outcomes.size)
        val success = outcomes.single() as VodPreparationOutcome.Success
        assertEquals("good", success.candidate.providerId)
        assertEquals(VodAutoDecisionReason.COLD_START_FAST_START, success.reason)
    }

    @Test
    fun `initial plan starts at most two and never starts a fourth candidate`() {
        val preparer = FakePreparer()
        preparer.results["p3"] = VodPreparationResult(session("p3"))
        val scheduler = ManualScheduler()
        val coordinator = fixture(scheduler = scheduler, preparer = preparer)
        val outcomes = mutableListOf<VodPreparationOutcome>()

        coordinator.start(
            ref,
            listOf(candidate("p1"), candidate("p2"), candidate("p3"), candidate("p4")),
            "policy-1",
        ) {
            outcomes += it
        }
        assertEquals(2, scheduler.executionCount)

        scheduler.runExecution(0)
        scheduler.runExecution(1)
        assertEquals(3, scheduler.executionCount)
        scheduler.runExecution(2)

        val success = outcomes.single() as VodPreparationOutcome.Success
        assertEquals("p3", success.candidate.providerId)
        assertFalse(preparer.calledProviders().contains("p4"))
    }

    @Test
    fun `optional manifest is handed off once with final redirected playlist url`() {
        var now = 0L
        val handoff = VodOneShotManifestHandoff(clockMs = { now })
        val preparer = FakePreparer()
        preparer.results["p1"] = VodPreparationResult(
            session = session("p1"),
            manifestText = "#EXTM3U\n#EXTINF:4,\nseg.ts\n",
            finalPlaylistUrl = "https://cdn.vod-fixture.example/final/list.m3u8",
        )
        val scheduler = ManualScheduler()
        val store = InMemoryVodSourceQualityStore(clockMs = { now })
        val selector = VodAutoSourceSelector(
            qualityStore = store,
            clockMs = { now },
        )
        val coordinator = VodCandidatePreparationCoordinator(
            selector = selector,
            qualityStore = store,
            breaker = VodCircuitBreaker(),
            handoff = handoff,
            generationTracker = VodSiteGenerationTracker(),
            scheduler = scheduler,
            preparer = preparer,
            clockMs = { now },
        )
        val outcomes = mutableListOf<VodPreparationOutcome>()

        coordinator.start(ref, listOf(candidate("p1")), "policy-1") { outcomes += it }
        scheduler.runExecution(0)
        assertTrue(outcomes.single() is VodPreparationOutcome.Success)

        val sessionKey = com.livetv.android.domain.vod.VodKeys.sessionKey(ref, "p1", "policy-1")
        val first = handoff.take(0L, sessionKey, nowMs = 10L)
        assertNotNull(first)
        assertEquals("https://cdn.vod-fixture.example/final/list.m3u8", first?.finalPlaylistUrl)
        assertNull(handoff.take(0L, sessionKey, nowMs = 10L))
    }

    @Test
    fun `bounded upgrade waits until 500ms then starts current best`() {
        var now = 0L
        val store = InMemoryVodSourceQualityStore(clockMs = { now }, minSamples = 2)
        recordQuality(store, "current720", height = 720)
        recordQuality(store, "upgrade1080", height = 1080)
        val preparer = FakePreparer()
        preparer.results["current720"] = VodPreparationResult(session("current720"))
        preparer.results["upgrade1080"] = VodPreparationResult(session("upgrade1080"))
        val scheduler = ManualScheduler()
        val coordinator = fixture(now = { now }, store = store, scheduler = scheduler, preparer = preparer)
        val outcomes = mutableListOf<VodPreparationOutcome>()

        coordinator.start(ref, listOf(candidate("current720"), candidate("upgrade1080")), "policy-1") {
            outcomes += it
        }
        // ranked order: upgrade1080 first, current720 second.
        scheduler.runExecution(1)
        assertTrue(outcomes.isEmpty())
        assertEquals(2, scheduler.scheduledCount())

        now = 499L
        scheduler.runScheduled(1)
        assertTrue(outcomes.isEmpty())

        now = 500L
        scheduler.runScheduled(0)
        val success = outcomes.single() as VodPreparationOutcome.Success
        assertEquals("current720", success.candidate.providerId)
        assertEquals(VodAutoDecisionReason.UPGRADE_WINDOW_EXPIRED, success.reason)
    }

    @Test
    fun `cold in flight candidate never triggers an empty 500ms wait`() {
        var now = 0L
        val store = InMemoryVodSourceQualityStore(clockMs = { now }, minSamples = 2)
        recordQuality(store, "current720", height = 720)
        val preparer = FakePreparer()
        preparer.results["current720"] = VodPreparationResult(session("current720"))
        preparer.results["cold1080"] = VodPreparationResult(session("cold1080"))
        val scheduler = ManualScheduler()
        val coordinator = fixture(now = { now }, store = store, scheduler = scheduler, preparer = preparer)
        val outcomes = mutableListOf<VodPreparationOutcome>()

        coordinator.start(ref, listOf(candidate("current720"), candidate("cold1080")), "policy-1") {
            outcomes += it
        }
        // current720 has reliable history, so it ranks before the cold 1080p candidate.
        scheduler.runExecution(0)

        val success = outcomes.single() as VodPreparationOutcome.Success
        assertEquals("current720", success.candidate.providerId)
        assertEquals(VodAutoDecisionReason.LOW_VALUE_UPGRADE_IMMEDIATE, success.reason)
    }

    @Test
    fun `stable baseline starts immediately and cancels the other in flight candidate`() {
        var now = 0L
        val store = InMemoryVodSourceQualityStore(clockMs = { now }, minSamples = 2)
        recordQuality(store, "baseline1080", height = 1080)
        val preparer = FakePreparer()
        preparer.results["baseline1080"] = VodPreparationResult(session("baseline1080"))
        preparer.results["cold4k"] = VodPreparationResult(session("cold4k"))
        val scheduler = ManualScheduler()
        val coordinator = fixture(now = { now }, store = store, scheduler = scheduler, preparer = preparer)
        val outcomes = mutableListOf<VodPreparationOutcome>()

        coordinator.start(
            ref,
            listOf(candidate("baseline1080"), candidate("cold4k")),
            "policy-1",
        ) { outcomes += it }
        scheduler.runExecution(0)

        val success = outcomes.single() as VodPreparationOutcome.Success
        assertEquals("baseline1080", success.candidate.providerId)
        assertEquals(VodAutoDecisionReason.BASELINE_SATISFIED_IMMEDIATE, success.reason)
        assertEquals(0L, success.waitedMs)
        assertEquals(1, preparer.requests.size)
        scheduler.runExecution(1)
        assertEquals(1, preparer.requests.size)
    }

    @Test
    fun `global preparation deadline returns current best without waiting for slow candidate`() {
        var now = 0L
        val store = InMemoryVodSourceQualityStore(clockMs = { now }, minSamples = 2)
        recordQuality(store, "current720", height = 720)
        recordQuality(store, "upgrade1080", height = 1080)
        val preparer = FakePreparer()
        preparer.results["current720"] = VodPreparationResult(session("current720"))
        preparer.results["upgrade1080"] = VodPreparationResult(session("upgrade1080"))
        val scheduler = ManualScheduler()
        val coordinator = fixture(
            now = { now },
            store = store,
            scheduler = scheduler,
            preparer = preparer,
            preparationDeadlineMs = 200L,
        )
        val outcomes = mutableListOf<VodPreparationOutcome>()

        coordinator.start(ref, listOf(candidate("current720"), candidate("upgrade1080")), "policy-1") {
            outcomes += it
        }
        scheduler.runExecution(1)
        now = 200L
        scheduler.runScheduled(0)

        val success = outcomes.single() as VodPreparationOutcome.Success
        assertEquals("current720", success.candidate.providerId)
        assertEquals(VodAutoDecisionReason.GLOBAL_DEADLINE_EXPIRED, success.reason)
        scheduler.runExecution(0)
        assertEquals(listOf("current720"), preparer.calledProviders().toList())
    }

    @Test
    fun `control plane metrics are recorded without ttff or playback success`() {
        val store = InMemoryVodSourceQualityStore(clockMs = { 0L }, minSamples = 2)
        val preparer = FakePreparer()
        preparer.results["p1"] = VodPreparationResult(
            session = session("p1"),
            manifestText = "#EXTM3U\n",
            finalPlaylistUrl = "https://cdn.vod-fixture.example/final/list.m3u8",
            resolveLatencyMs = 120L,
            playlistLatencyMs = 40L,
        )
        val scheduler = ManualScheduler()
        val coordinator = fixture(store = store, scheduler = scheduler, preparer = preparer)

        coordinator.start(ref, listOf(candidate("p1")), "policy-1") { }
        scheduler.runExecution(0)

        val stats = requireNotNull(store.get(VodQualityKey("site-a", "p1")))
        assertEquals(120L, stats.resolveLatencyMs)
        assertEquals(40L, stats.playlistLatencyMs)
        assertNull(stats.ttffMs)
        assertEquals(0, stats.playAttempts)
        assertEquals(0, stats.playSuccesses)
        assertEquals(0, stats.sampleCount)
    }

    @Test
    fun `stale generation discards late result without touching newer handoff quality or breaker`() {
        var now = 0L
        val store = InMemoryVodSourceQualityStore(clockMs = { now }, minSamples = 2)
        val breaker = VodCircuitBreaker()
        val handoff = VodOneShotManifestHandoff(clockMs = { now })
        val tracker = VodSiteGenerationTracker()
        val preparer = FakePreparer()
        preparer.results["p1"] = VodPreparationResult(session("p1"))
        val scheduler = ManualScheduler()
        val coordinator = fixture(
            now = { now },
            store = store,
            breaker = breaker,
            handoff = handoff,
            generationTracker = tracker,
            scheduler = scheduler,
            preparer = preparer,
        )
        val outcomes = mutableListOf<VodPreparationOutcome>()
        coordinator.start(ref, listOf(candidate("p1")), "policy-1") { outcomes += it }
        tracker.invalidateSite("site-a")
        val newSessionKey = com.livetv.android.domain.vod.VodKeys.sessionKey(ref, "new", "policy-2")
        assertTrue(
            handoff.put(
                VodOneShotManifestEntry(
                    siteKey = "site-a",
                    generation = 1L,
                    sessionKey = newSessionKey,
                    manifestText = "#EXTM3U\n",
                    finalPlaylistUrl = "https://cdn.vod-fixture.example/final/new.m3u8",
                    expiresAtMs = 10_000L,
                ),
            ),
        )
        val storeBefore = store.snapshot()
        val openBefore = breaker.isOpen(VodCircuitLayer.PLAYBACK_PROVIDER, "p1")
        val failuresBefore = breaker.consecutiveFailures(VodCircuitLayer.PLAYBACK_PROVIDER, "p1")

        scheduler.runExecution(0)
        scheduler.runScheduled(0)

        assertEquals(
            VodPreparationOutcome.Discarded(VodSiteGenerationTracker.INITIAL_GENERATION),
            outcomes.single(),
        )
        assertNotNull(handoff.take(1L, newSessionKey, nowMs = 10L))
        assertEquals(storeBefore, store.snapshot())
        assertEquals(openBefore, breaker.isOpen(VodCircuitLayer.PLAYBACK_PROVIDER, "p1"))
        assertEquals(
            failuresBefore,
            breaker.consecutiveFailures(VodCircuitLayer.PLAYBACK_PROVIDER, "p1"),
        )
        assertTrue(preparer.requests.isEmpty())
    }

    @Test
    fun `cancel discards only current generation and leaves newer handoff quality breaker intact`() {
        var now = 0L
        val store = InMemoryVodSourceQualityStore(clockMs = { now }, minSamples = 2)
        val breaker = VodCircuitBreaker()
        val handoff = VodOneShotManifestHandoff(clockMs = { now })
        val tracker = VodSiteGenerationTracker()
        val preparer = FakePreparer()
        preparer.results["p1"] = VodPreparationResult(session("p1"))
        val scheduler = ManualScheduler()
        val coordinator = fixture(
            now = { now },
            store = store,
            breaker = breaker,
            handoff = handoff,
            generationTracker = tracker,
            scheduler = scheduler,
            preparer = preparer,
        )
        val outcomes = mutableListOf<VodPreparationOutcome>()
        val handle = coordinator.start(ref, listOf(candidate("p1")), "policy-1") { outcomes += it }
        tracker.invalidateSite("site-a")
        val newSessionKey = com.livetv.android.domain.vod.VodKeys.sessionKey(ref, "new", "policy-2")
        handoff.put(
            VodOneShotManifestEntry(
                siteKey = "site-a",
                generation = 1L,
                sessionKey = newSessionKey,
                manifestText = "#EXTM3U\n",
                finalPlaylistUrl = "https://cdn.vod-fixture.example/final/new.m3u8",
                expiresAtMs = 10_000L,
            ),
        )
        val storeBefore = store.snapshot()
        val openBefore = breaker.isOpen(VodCircuitLayer.PLAYBACK_PROVIDER, "p1")
        val failuresBefore = breaker.consecutiveFailures(VodCircuitLayer.PLAYBACK_PROVIDER, "p1")

        handle.cancel()
        scheduler.runExecution(0)

        assertTrue(outcomes.single() is VodPreparationOutcome.Discarded)
        assertNotNull(handoff.take(1L, newSessionKey, nowMs = 10L))
        assertEquals(storeBefore, store.snapshot())
        assertEquals(openBefore, breaker.isOpen(VodCircuitLayer.PLAYBACK_PROVIDER, "p1"))
        assertEquals(
            failuresBefore,
            breaker.consecutiveFailures(VodCircuitLayer.PLAYBACK_PROVIDER, "p1"),
        )
        assertTrue(preparer.requests.isEmpty())
    }
}
