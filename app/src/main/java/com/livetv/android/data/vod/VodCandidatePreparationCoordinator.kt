package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodAutoDecisionReason
import com.livetv.android.domain.vod.VodAutoDecisionStatus
import com.livetv.android.domain.vod.VodAutoSourceCandidate
import com.livetv.android.domain.vod.VodAutoSourceSelector
import com.livetv.android.domain.vod.VodCancellationHandle
import com.livetv.android.domain.vod.VodControlCancellation
import com.livetv.android.domain.vod.VodCircuitBreaker
import com.livetv.android.domain.vod.VodCircuitLayer
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodKeys
import com.livetv.android.domain.vod.VodOneShotManifestEntry
import com.livetv.android.domain.vod.VodOneShotManifestHandoff
import com.livetv.android.domain.vod.VodQualityObservation
import com.livetv.android.domain.vod.VodQualityOutcome
import com.livetv.android.domain.vod.VodResolvedSession
import com.livetv.android.domain.vod.VodSiteGenerationTracker
import com.livetv.android.domain.vod.VodSourceQualityStore
import com.livetv.android.domain.vod.VodTraceRecorder
import com.livetv.android.domain.vod.VodTraceStage
import com.livetv.android.domain.vod.VodTraceContext
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import java.util.concurrent.CopyOnWriteArrayList

fun interface VodPreparationCancellable {
    fun cancel()
}

fun interface VodPreparationHandle {
    fun cancel()

    /** 语义化取消入口，等价于 [cancel]。 */
    fun discard() = cancel()
}

/** 可注入调度抽象；生产可换成线程池，单测使用假时钟/任务队列。 */
interface VodPreparationScheduler {
    fun schedule(delayMs: Long, task: () -> Unit): VodPreparationCancellable
    fun execute(task: () -> Unit): VodPreparationCancellable
}

/** 单次准备令牌；取消后准备工作必须尽快停止且不提交结果。 */
class VodPreparationToken : VodCancellationHandle {
    @Volatile
    override var isCancelled: Boolean = false
        private set

    private val closeHandlers = CopyOnWriteArrayList<() -> Unit>()

    fun cancel() {
        if (isCancelled) return
        isCancelled = true
        closeHandlers.forEach { runCatching { it() } }
        closeHandlers.clear()
    }

    /** 注册阻塞资源关闭钩子；令牌已取消时立即执行。 */
    override fun registerClose(handler: () -> Unit) {
        if (isCancelled) {
            runCatching { handler() }
        } else {
            closeHandlers.add(handler)
        }
    }
}

data class VodPreparationRequest(
    val siteKey: String,
    val episodeRef: VodEpisodeRef,
    val candidate: VodAutoSourceCandidate,
    val generation: Long,
    val sessionKey: String,
    val policyStamp: String,
)

data class VodPreparationResult(
    val session: VodResolvedSession,
    val manifestText: String? = null,
    val finalPlaylistUrl: String? = null,
    val resolveLatencyMs: Long? = null,
    val playlistLatencyMs: Long? = null,
)

/** 抽象候选准备器；实现可以是控制面解析器或假 Loader，不直接创建播放器。 */
fun interface VodCandidatePreparer {
    fun prepare(
        request: VodPreparationRequest,
        token: VodPreparationToken,
    ): VodPreparationResult?
}

sealed interface VodPreparationOutcome {
    data class Success(
        val session: VodResolvedSession,
        val candidate: VodAutoSourceCandidate,
        val reason: VodAutoDecisionReason,
        val generation: Long,
        val waitedMs: Long = 0L,
    ) : VodPreparationOutcome

    data class Failure(
        val reason: VodAutoDecisionReason,
        val generation: Long,
    ) : VodPreparationOutcome

    data class Discarded(
        val generation: Long,
    ) : VodPreparationOutcome
}

/**
 * 候选准备协调器（A0-2c）。
 *
 * 只处理纯 Kotlin 控制面：严格准入、有界并发准备、500 ms 有界升级、全局截止时间、
 * 世代丢弃与一次性清单交接。不访问 ExoPlayer、不联网、不落盘。
 */
class VodCandidatePreparationCoordinator(
    private val selector: VodAutoSourceSelector,
    val qualityStore: VodSourceQualityStore,
    private val breaker: VodCircuitBreaker,
    private val handoff: VodOneShotManifestHandoff,
    private val generationTracker: VodSiteGenerationTracker,
    private val scheduler: VodPreparationScheduler,
    private val preparer: VodCandidatePreparer,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val preparationDeadlineMs: Long = DEFAULT_PREPARATION_DEADLINE_MS,
    private val maxInitial: Int = VodAutoSourceSelector.DEFAULT_MAX_INITIAL,
    private val maxExpanded: Int = VodAutoSourceSelector.DEFAULT_MAX_EXPANDED,
    private val manifestTtlMs: Long = DEFAULT_MANIFEST_TTL_MS,
) {
    init {
        require(preparationDeadlineMs > 0L) { "preparation deadline must be positive" }
        require(maxInitial > 0 && maxInitial <= maxExpanded) { "invalid preparation limits" }
        require(manifestTtlMs > 0L) { "manifest TTL must be positive" }
    }

    private data class CandidateKey(
        val siteKey: String,
        val providerId: String,
        val sourceId: String,
    )

    private enum class State {
        PENDING,
        PREPARING,
        READY,
        FAILED,
    }

    private class CandidateState(
        val key: CandidateKey,
        var candidate: VodAutoSourceCandidate,
        var state: State = State.PENDING,
        var token: VodPreparationToken? = null,
    )

    private val lock = Any()
    private val states = LinkedHashMap<CandidateKey, CandidateState>()
    private val sessions = HashMap<CandidateKey, VodResolvedSession>()
    private var rankedCandidates: List<VodAutoSourceCandidate> = emptyList()
    private var generation: Long = VodSiteGenerationTracker.INITIAL_GENERATION
    private var siteKey: String = ""
    private var episodeRef: VodEpisodeRef? = null
    private var policyStamp: String = ""
    private var startedAtMs: Long = 0L
    private var finished: Boolean = false
    private var traceContext: VodTraceContext? = null
    @Volatile
    private var requestSeq: Long = 0L
    private var deadlineTimer: VodPreparationCancellable? = null
    private var upgradeTimer: VodPreparationCancellable? = null
    private var onOutcome: (VodPreparationOutcome) -> Unit = {}

    /**
     * 启动一次准备。调用方必须保证候选来自 [VodCrossSiteMatcher] 的严格 `EXACT_MATCH`
     * 结论；本方法再次按状态、熔断与安全策略做硬门禁过滤。
     */
    fun start(
        episodeRef: VodEpisodeRef,
        candidates: List<VodAutoSourceCandidate>,
        policyStamp: String,
        traceContext: VodTraceContext? = null,
        onOutcome: (VodPreparationOutcome) -> Unit,
    ): VodPreparationHandle {
        val now = clockMs()
        val site = episodeRef.siteKey
        val generationAtStart = generationTracker.beginRequest(site)
        val breakerAdjusted = candidates.map { candidate ->
            val open = breaker.isOpen(VodCircuitLayer.PLAYBACK_PROVIDER, candidate.providerId)
            if (open) candidate.copy(circuitOpen = true) else candidate
        }
        val pool = selector.filterCandidates(breakerAdjusted)
        val ranked = selector.rankCandidates(pool.eligible.filter { it.siteKey == site })

        val oldTimers: List<VodPreparationCancellable>
        val requestId: Long
        synchronized(lock) {
            oldTimers = listOfNotNull(deadlineTimer, upgradeTimer)
            states.values.forEach { it.token?.cancel() }
            states.clear()
            sessions.clear()
            rankedCandidates = ranked
            generation = generationAtStart
            siteKey = site
            this.episodeRef = episodeRef
            this.policyStamp = policyStamp
            startedAtMs = now
            finished = false
            this.traceContext = traceContext
            deadlineTimer = null
            upgradeTimer = null
            this.onOutcome = onOutcome
            requestId = ++requestSeq
            ranked.take(maxInitial).forEach { candidate ->
                states[candidate.key()] = CandidateState(candidate.key(), candidate)
            }
        }
        oldTimers.forEach { it.cancel() }

        val scheduled = scheduler.schedule(preparationDeadlineMs) {
            finishAt(requestId, clockMs())
        }
        synchronized(lock) {
            if (requestSeq == requestId) {
                deadlineTimer = scheduled
            } else {
                scheduled.cancel()
            }
        }
        states.keys.toList().forEach { startCandidate(it, requestId) }

        return VodPreparationHandle { discard(requestId) }
    }

    private fun startCandidate(key: CandidateKey, requestId: Long) {
        val state = synchronized(lock) {
            if (requestSeq != requestId) return@synchronized null
            val current = states[key] ?: return@synchronized null
            if (current.state != State.PENDING) return@synchronized null
            current.state = State.PREPARING
            current.token = VodPreparationToken()
            current
        } ?: return
        val (ref, stamp, requestGeneration) = synchronized(lock) {
            val currentRef = episodeRef
            if (requestSeq != requestId || currentRef == null) return@synchronized null
            RequestSnapshot(currentRef, policyStamp, generation)
        } ?: return
        val request = VodPreparationRequest(
            siteKey = state.key.siteKey,
            episodeRef = ref,
            candidate = state.candidate,
            generation = requestGeneration,
            sessionKey = VodKeys.sessionKey(ref, state.candidate.providerId, stamp),
            policyStamp = stamp,
        )
        val token = state.token ?: return
        val trace = synchronized(lock) { traceContext }
        scheduler.execute {
            VodControlCancellation.withScope(VodControlCancellation.Scope(token = token, trace = trace)) {
                if (token.isCancelled || requestSeq != requestId ||
                    !generationTracker.isCurrent(state.key.siteKey, requestGeneration)
                ) {
                    return@withScope
                }
                onPrepared(requestId, key, token, preparer.prepare(request, token))
            }
        }
    }

    private fun onPrepared(
        requestId: Long,
        key: CandidateKey,
        token: VodPreparationToken,
        result: VodPreparationResult?,
    ) {
        val now = clockMs()
        val shouldProcess = synchronized(lock) {
            requestSeq == requestId &&
                !finished &&
                generationTracker.isCurrent(siteKey, generation) &&
                states[key]?.state == State.PREPARING &&
                states[key]?.token === token
        }
        if (!shouldProcess) return

        if (result == null) {
            synchronized(lock) { states[key]?.state = State.FAILED }
            recordPrepareFailure(key, "prepare_failed", now - startedAtMs)
            val next = synchronized(lock) { nextPendingKeyLocked() }
            if (next != null) {
                startCandidate(next, requestId)
                return
            }
        } else {
            val mediaUrl = result.session.candidates.firstOrNull()?.url.orEmpty()
            val safe = VodUrlSafetyPolicy.isAllowed(mediaUrl)
            synchronized(lock) {
                val state = states[key]
                if (state == null || !safe) {
                    state?.state = State.FAILED
                } else {
                    state.candidate = state.candidate.copy(readyAtMs = now)
                    state.state = State.READY
                    sessions[key] = result.session
                    storeManifestIfNeededLocked(key, result, now)
                }
            }
            if (safe) {
                val observed = synchronized(lock) { states[key]?.candidate }
                if (observed != null) {
                    qualityStore.record(
                        VodQualityObservation(
                            key = observed.qualityKey,
                            outcome = VodQualityOutcome.CONTROL_PLANE,
                            resolveLatencyMs = result.resolveLatencyMs
                                ?: (now - startedAtMs).coerceAtLeast(0L),
                            playlistLatencyMs = result.playlistLatencyMs,
                        ),
                    )
                }
                VodTraceRecorder.record(
                    stage = VodTraceStage.C,
                    siteKey = key.siteKey,
                    durationMs = (now - startedAtMs).coerceAtLeast(0L),
                    droppedReason = "prepared",
                    sessionId = traceContext?.sessionId,
                    generation = traceContext?.generation,
                )
            }
            if (!safe) {
                recordPrepareFailure(key, "unsafe_url", now - startedAtMs)
                val next = synchronized(lock) { nextPendingKeyLocked() }
                if (next != null) {
                    startCandidate(next, requestId)
                    return
                }
            }
        }
        decideAndCommit(requestId, now)
    }

    private fun recordPrepareFailure(key: CandidateKey, reason: String, elapsedMs: Long) {
        VodTraceRecorder.record(
            stage = VodTraceStage.C,
            siteKey = key.siteKey,
            droppedReason = reason,
            durationMs = elapsedMs.coerceAtLeast(0L),
            sessionId = traceContext?.sessionId,
            generation = traceContext?.generation,
        )
    }

    private fun finishAt(requestId: Long, nowMs: Long) {
        val requestSite: String
        val requestGeneration: Long
        synchronized(lock) {
            if (requestSeq != requestId || finished) return
            requestSite = siteKey
            requestGeneration = generation
        }
        if (!generationTracker.isCurrent(requestSite, requestGeneration)) {
            discard(requestId)
            return
        }
        decideAndCommit(requestId, nowMs)
    }

    private fun decideAndCommit(requestId: Long, nowMs: Long) {
        synchronized(lock) {
            if (requestSeq != requestId || finished) return
        }
        val decision = selector.decide(candidateSnapshot(), startedAtMs, nowMs)
        if (decision.status == VodAutoDecisionStatus.WAIT) {
            val deadline = decision.deadlineAtMs ?: return
            val delay = deadline - nowMs
            upgradeTimer?.cancel()
            if (delay <= 0L) return
            val scheduled = scheduler.schedule(delay) { finishAt(requestId, clockMs()) }
            synchronized(lock) {
                if (requestSeq == requestId && !finished) {
                    upgradeTimer = scheduled
                } else {
                    scheduled.cancel()
                }
            }
            return
        }

        val selected = decision.selected
        if (decision.status == VodAutoDecisionStatus.PLAY && selected != null) {
            val session = synchronized(lock) { sessions[selected.key()] }
            if (session != null && markFinished(requestId)) {
                cancelAllLocked()
                val elapsed = (nowMs - startedAtMs).coerceAtLeast(0L)
                VodTraceRecorder.record(
                    stage = VodTraceStage.C,
                    siteKey = selected.key().siteKey,
                    droppedReason = "winner",
                    durationMs = elapsed,
                    sessionId = traceContext?.sessionId,
                    generation = traceContext?.generation,
                )
                onOutcome(
                    VodPreparationOutcome.Success(
                        session = session,
                        candidate = selected,
                        reason = decision.reason,
                        generation = generation,
                        waitedMs = decision.waitedMs,
                    ),
                )
                return
            }
        }
        if (decision.status == VodAutoDecisionStatus.FAILED && markFinished(requestId)) {
            cancelAllLocked()
            VodTraceRecorder.record(
                stage = VodTraceStage.C,
                siteKey = siteKey,
                droppedReason = decision.reason.name.lowercase(),
                durationMs = (nowMs - startedAtMs).coerceAtLeast(0L),
                sessionId = traceContext?.sessionId,
                generation = traceContext?.generation,
            )
            onOutcome(VodPreparationOutcome.Failure(decision.reason, generation))
        }
    }

    private fun candidateSnapshot(): List<VodAutoSourceCandidate> = synchronized(lock) {
        states.values.filter { it.state != State.FAILED }.map { it.candidate }
    }

    private fun nextPendingKeyLocked(): CandidateKey? {
        val hasActive = states.values.any {
            it.state == State.PENDING || it.state == State.PREPARING || it.state == State.READY
        }
        if (hasActive || states.size >= maxExpanded) return null
        val candidate = rankedCandidates.getOrNull(states.size) ?: return null
        val key = candidate.key()
        if (states.containsKey(key)) return null
        states[key] = CandidateState(key, candidate)
        return key
    }

    private fun storeManifestIfNeededLocked(
        key: CandidateKey,
        result: VodPreparationResult,
        nowMs: Long,
    ) {
        val manifest = result.manifestText ?: return
        val finalUrl = result.finalPlaylistUrl ?: return
        val session = sessions[key] ?: return
        val ref = episodeRef ?: return
        val expires = minOf(
            session.expiresAtMs ?: (nowMs + manifestTtlMs),
            nowMs + manifestTtlMs,
        )
        if (expires <= nowMs) return
        handoff.put(
            VodOneShotManifestEntry(
                siteKey = key.siteKey,
                generation = generation,
                sessionKey = VodKeys.sessionKey(ref, key.providerId, policyStamp),
                manifestText = manifest,
                finalPlaylistUrl = finalUrl,
                expiresAtMs = expires,
            ),
        )
    }

    private fun discard(requestId: Long) {
        val gen = synchronized(lock) {
            if (requestSeq != requestId) return
            generation
        }
        if (markFinished(requestId)) {
            cancelAllLocked()
            // 只清理本次请求的世代；更新世代的 handoff 不得被迟到取消误删。
            handoff.clearGeneration(gen)
            VodTraceRecorder.record(
                stage = VodTraceStage.C,
                siteKey = siteKey,
                droppedReason = "cancelled",
                durationMs = (clockMs() - startedAtMs).coerceAtLeast(0L),
                sessionId = traceContext?.sessionId,
                generation = traceContext?.generation,
            )
            onOutcome(VodPreparationOutcome.Discarded(gen))
        }
    }

    private fun markFinished(requestId: Long): Boolean = synchronized(lock) {
        if (requestSeq != requestId || finished) false else {
            finished = true
            true
        }
    }

    private fun cancelAllLocked() {
        deadlineTimer?.cancel()
        upgradeTimer?.cancel()
        states.values.forEach { it.token?.cancel() }
    }

    private fun VodAutoSourceCandidate.key(): CandidateKey =
        CandidateKey(siteKey, providerId, sourceId)

    private data class RequestSnapshot(
        val ref: VodEpisodeRef,
        val policyStamp: String,
        val generation: Long,
    )

    companion object {
        const val DEFAULT_PREPARATION_DEADLINE_MS: Long = 5_000L
        const val DEFAULT_MANIFEST_TTL_MS: Long = 30_000L
    }
}
