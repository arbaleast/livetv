package com.livetv.android.ui.vod

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.livetv.android.data.vod.VodLocalLibraryStore
import com.livetv.android.data.vod.VodPreparationOutcome
import com.livetv.android.data.vod.VodPreparationHandle
import com.livetv.android.data.vod.VodWatchHistoryRepository
import com.livetv.android.data.vod.VodWorkLookupRequest
import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.VodAutoSourceCandidate
import com.livetv.android.domain.vod.VodAutoSourceSelector
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeKey
import com.livetv.android.domain.vod.VodEpisodeNumberMatcher
import com.livetv.android.domain.vod.VodEpisodePlayableIndex
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodFirstFrameWatchdog
import com.livetv.android.domain.vod.VodFailoverDecision
import com.livetv.android.domain.vod.VodFatalFailure
import com.livetv.android.domain.vod.VodKeys
import com.livetv.android.domain.vod.VodLineCandidate
import com.livetv.android.domain.vod.VodMatchStatus
import com.livetv.android.domain.vod.VodPlayCandidate
import com.livetv.android.domain.vod.VodPlaybackErrorContext
import com.livetv.android.domain.vod.VodPlaybackFailoverController
import com.livetv.android.domain.vod.VodPlaybackStatus
import com.livetv.android.domain.vod.VodPlaybackSurface
import com.livetv.android.domain.vod.VodPlaybackSwitchTrigger
import com.livetv.android.domain.vod.VodProgressiveDecision
import com.livetv.android.domain.vod.VodProgressivePlaybackPlanner
import com.livetv.android.domain.vod.VodQualityOutcome
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.isSignedMediaSource
import com.livetv.android.domain.vod.VodSourceResolver
import com.livetv.android.domain.vod.VodTimelineContinuityAction
import com.livetv.android.domain.vod.VodTtffRecorder
import com.livetv.android.domain.vod.VodTraceRecorder
import com.livetv.android.domain.vod.VodTraceContext
import com.livetv.android.domain.vod.VodTraceStage
import com.livetv.android.domain.vod.httpCodeOrNull
import com.livetv.android.domain.vod.traceErrorClass
import com.livetv.android.domain.vod.VodWorkLookupSummary
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.ui.VodHostLifecyclePolicy
import com.livetv.android.domain.vod.VodHistoryWriteResult
import com.livetv.android.domain.vod.VodPlaybackWriteToken
import com.livetv.android.domain.vod.VodWatchHistoryDraft
import com.livetv.android.domain.vod.VodWatchHistoryPolicy
import com.livetv.android.player.PlaybackError
import com.livetv.android.player.PlayerManager
import com.livetv.android.media.ScopedHeaderDataSourceFactory
import com.livetv.android.media.VodCacheIdentity
import com.livetv.android.media.VodNonRedirectingHttpDataSourceFactory
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import java.util.concurrent.Executors

/**
 * 播放页本地统计口径：有效播放只累计 `isPlaying == true` 的连续区间；重缓冲只在
 * 首帧之后、非 seek、非离线且缓冲前确实处于播放态时计数，同一缓冲区间只计一次。
 */
internal class VodPlaybackStatsTracker(
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private var playingSinceMs: Long? = null
    private var totalPlayedMs: Long = 0L
    private var isPlaying: Boolean = false
    private var isBuffering: Boolean = false
    private var hasRenderedFirstFrame: Boolean = false
    private var isSeeking: Boolean = false
    private var isOffline: Boolean = false
    private var wasPlaying: Boolean = false
    private var bufferEpisodeActive: Boolean = false

    val playedTotalMs: Long get() = totalPlayedMs

    /** 含当前连续播放区间（未落盘部分）的实际有效播放时长。 */
    fun playedTotalAt(nowMs: Long = clockMs()): Long {
        val start = playingSinceMs ?: return totalPlayedMs
        return totalPlayedMs + (nowMs - start).coerceAtLeast(0L)
    }

    fun onPlayingChanged(playing: Boolean, bufferingHint: Boolean = false, nowMs: Long = clockMs()): Long {
        if (!playing && bufferingHint) isBuffering = true
        if (playing) {
            if (playingSinceMs == null) playingSinceMs = nowMs
            isPlaying = true
            wasPlaying = true
            if (!isBuffering) bufferEpisodeActive = false
        } else {
            flushPlayed(nowMs)
            isPlaying = false
            if (!isBuffering) wasPlaying = false
        }
        return totalPlayedMs
    }

    fun flushPlayed(nowMs: Long = clockMs()): Long {
        val start = playingSinceMs ?: return totalPlayedMs
        val delta = (nowMs - start).coerceAtLeast(0L)
        if (delta > 0L) totalPlayedMs += delta
        playingSinceMs = null
        return totalPlayedMs
    }

    fun onFirstFrame() {
        hasRenderedFirstFrame = true
    }

    fun onSeekStarted() {
        isSeeking = true
        bufferEpisodeActive = false
    }

    fun onSeekCompleted() {
        isSeeking = false
        bufferEpisodeActive = false
    }

    fun setOffline(offline: Boolean) {
        isOffline = offline
        if (offline) bufferEpisodeActive = false
    }

    fun onBufferingStarted(nowMs: Long = clockMs()): Boolean {
        // 缓冲开始即截断当前播放区间，避免把缓冲等待计入有效播放时长。
        flushPlayed(nowMs)
        isBuffering = true
        if (hasRenderedFirstFrame && !isSeeking && !isOffline && wasPlaying && !bufferEpisodeActive) {
            bufferEpisodeActive = true
            return true
        }
        return false
    }

    fun onPlaybackReady() {
        isBuffering = false
        isSeeking = false
        bufferEpisodeActive = false
        if (!isPlaying) wasPlaying = false
    }

    fun onPlaybackError(nowMs: Long = clockMs()): Long {
        val total = flushPlayed(nowMs)
        isPlaying = false
        isBuffering = false
        isSeeking = false
        wasPlaying = false
        bufferEpisodeActive = false
        return total
    }

    fun resetForNewPlayback(resetTotal: Boolean, nowMs: Long = clockMs()): Long {
        val flushedTotal = flushPlayed(nowMs)
        if (resetTotal) totalPlayedMs = 0L
        playingSinceMs = null
        isPlaying = false
        isBuffering = false
        hasRenderedFirstFrame = false
        isSeeking = false
        isOffline = false
        wasPlaying = false
        bufferEpisodeActive = false
        return flushedTotal
    }

    fun onHostStopped(nowMs: Long = clockMs()) {
        flushPlayed(nowMs)
        isPlaying = false
        isBuffering = false
        wasPlaying = false
        bufferEpisodeActive = false
    }
}

/**
 * L3 点播播放协调器（ui/vod）。
 *
 * 从 `VodPlayerActivity` 抽离候选调度、纯自动故障转移、跨集自动连播（接入 `selectNextEpisodeCandidates`）、
 * 「换一条」（`skipCurrentCandidate`）与本地进度持久化（`VodLocalLibraryStore`），避免 Activity 膨胀。
 */
internal class VodPlaybackCoordinator(
    context: Context,
    private val work: VodWorkSummary,
    private val ordered: List<VodEpisode>,
    private val seasonNumber: Int,
    private val seasonAirYear: Int? = null,
    private val seasonTitle: String? = null,
    private val verifiedAliases: List<String> = emptyList(),
    private val playableIndex: VodEpisodePlayableIndex?,
    private val playerManager: PlayerManager,
    private val positionProvider: () -> Long,
    private val durationProvider: () -> Long?,
    private val offlineProvider: () -> Boolean,
    private val callbacks: Callbacks,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val logSink: LogSink = NoOpLogSink,
    private val clickAtMs: Long? = null,
) {

    interface Callbacks {
        fun onStatusChanged(status: VodPlaybackStatus)
        fun onFatalError(reason: String, failure: VodFatalFailure = VodFatalFailure(reason))
        fun onEpisodeStarted(index: Int, episode: VodEpisode)
        fun onPlaybackSessionStarted(generation: Long)
        fun onStartupEvent(event: com.livetv.android.domain.vod.ui.VodStartupEvent) {}
        fun onSourceCandidatesChanged(state: com.livetv.android.domain.vod.ui.VodSourceDrawerState) {}
    }

    private val localLibraryStore: VodLocalLibraryStore = VodHostWiring.localLibraryStore(context)
    private val historyRepository: VodWatchHistoryRepository = VodHostWiring.watchHistoryRepository(context)
    private val historyWorkKey: String = VodWatchHistoryPolicy.workKeyFor(
        siteKey = work.siteKey,
        workId = work.workId,
        categoryId = work.categoryId,
    )
    private val qualityStore = VodHostWiring.qualityStore(context)
    private val statsTracker = VodPlaybackStatsTracker(clockMs)
    private val lookupExecutor = Executors.newFixedThreadPool(3) { runnable ->
        Thread(runnable, "vod-lookup-worker").apply { isDaemon = true }
    }
    @Volatile
    private var activeLookupFuture: java.util.concurrent.Future<*>? = null
    private var activeLookupToken: com.livetv.android.data.vod.VodPreparationToken? = null
    @Volatile
    private var pendingPreparation: VodPreparationHandle? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionPlanner = VodProgressivePlaybackPlanner()
    private val ttffRecorder = VodTtffRecorder(
        logSink = logSink,
        clockMs = clockMs,
        clickAtMs = clickAtMs,
    )

    private var resolvedPlayableIndex: VodEpisodePlayableIndex? = playableIndex
    private var resolvedEpisodeCandidates: List<VodPlayCandidate> = emptyList()
    private var isProgressiveSearching: Boolean = false
    /** 因退后台被中断的元数据反查（回前台按同一 session 幂等重启）。 */
    private var interruptedMetadataLookup: Boolean = false
    private var interruptedLookupIndex: Int = -1
    private var interruptedLookupEpisodeNumber: Int = 0
    private var interruptedLookupResumeMs: Long? = null
    private var interruptedLookupSession: Long = 0L
    private var hostBackgrounded: Boolean = false
    /** 当前候选预读的所有权令牌：切换线路/退后台/新集后旧回调必须丢弃。 */
    private var activePreparationToken: Any? = null
    private var activeEpisodeRef: VodEpisodeRef? = null
    private var entrySiteKey: String? = null
    private var pendingResolveFailureGeneration: Long = 0L
    private var currentIndex: Int = 0
    private var currentEpisodeNumber: Int = 1
    private var activeSession: Long = 0L
    private var activeResumeMs: Long? = null
    private var progressiveSessionActive: Boolean = false
    private var hasRenderedFirstFrame: Boolean = false
    private var lineCandidates: List<VodLineCandidate> = emptyList()
    private var activeLineIndex: Int = -1
    private var lineSwitchCount: Int = 0
    private var siteSwitchCount: Int = 0
    private var watchdogFired: Boolean = false
    /** 单调递增，仅作为 refetch 结果回传的尝试号；不得用它表达“本集是否已重取”。 */
    private var refetchGeneration: Long = 0L
    /** 当前播放/重取尝试是否已使用过一次同源重取；恢复确认后清零。 */
    private var alreadyRefetchedSinceRecovery: Boolean = false
    private var startupAttemptId: Int = 0
    private var playStartedAtMs: Long = 0L
    private var firstFrameWatchdog: Runnable? = null
    private val firstFrameWatchdogState = VodFirstFrameWatchdog(
        currentEpisodeIndex = { currentIndex },
        isCurrentSession = { session -> sessionPlanner.isCurrent(session) },
        hasTerminalFailure = { terminalFailure != null },
        onTimeout = { generation ->
            watchdogFired = true
            if (sessionPlanner.isCurrent(generation)) {
                failoverController.onFirstFrameFailed(
                    generation = failoverController.currentGeneration(),
                )
            }
        },
    )
    private var traceSessionId: String? = null
    private var firstFrameLocked: Boolean = false
    private var terminalFailure: VodFatalFailure? = null
    private var historyToken: VodPlaybackWriteToken? = null
    private var historyFlushScheduled: Boolean = false
    private var historyHydrationRetryCount: Int = 0
    private var historyEnded: Boolean = false
    private var historyRestartFromBeginning: Boolean = false
    private var lastHistoryPositionMs: Long? = null
    private var lastHistoryDurationMs: Long? = null
    private val historyFlushRunnable = Runnable {
        historyFlushScheduled = false
        flushHistoryProgress()
    }

    private val surface = object : VodPlaybackSurface {
        override fun currentPositionMs(): Long = positionProvider()
        override fun currentDurationMs(): Long? = durationProvider()

        override fun cancelPendingPreparations() {
            discardPendingPreparations()
            playerManager.clearVodMediaItems()
            playerManager.stop()
        }

        override fun refetchCurrentSource(): Long {
            val ref = activeEpisodeRef ?: currentEpisode()?.ref ?: return -1L
            flushPlayedDuration()
            statsTracker.resetForNewPlayback(resetTotal = false)
            beginPlaybackAttempt()
            alreadyRefetchedSinceRecovery = true
            startupAttemptId += 1
            callbacks.onStartupEvent(
                com.livetv.android.domain.vod.ui.VodStartupEvent.FailoverTriggered(
                    generation = sessionPlanner.currentSession(),
                    reasonCode = "REFETCH",
                    nextSourceLabel = null,
                    attemptId = startupAttemptId,
                ),
            )
            val resolver = object : VodSourceResolver {
                override fun resolve(ref: VodEpisodeRef, forceRefresh: Boolean) =
                    VodHostWiring.resolverFor(ref.siteKey).resolve(ref, forceRefresh = true)
            }
            startVodPlayback(
                ref = ref,
                resolver = resolver,
                startPositionMs = currentPositionMs(),
                session = sessionPlanner.currentSession(),
                sourceLabel = "${readableSourceDisplayName(ref.siteKey)} · 同源重取",
            )
            return ++refetchGeneration
        }

        override fun applyContinuity(
            action: VodTimelineContinuityAction,
            target: VodAutoSourceCandidate,
            startPositionMs: Long,
        ) {
            pendingResolveFailureGeneration = 0L
            entrySiteKey = null
            flushPlayedDuration()
            statsTracker.resetForNewPlayback(resetTotal = true)
            beginPlaybackAttempt()
            alreadyRefetchedSinceRecovery = false
            startupAttemptId += 1
            callbacks.onStartupEvent(
                com.livetv.android.domain.vod.ui.VodStartupEvent.FailoverTriggered(
                    generation = sessionPlanner.currentSession(),
                    reasonCode = "SWITCH_SOURCE",
                    nextSourceLabel = target.displayName,
                    attemptId = startupAttemptId,
                ),
            )
            val matchedPlayCandidate = resolvedEpisodeCandidates.firstOrNull {
                it.siteKey == target.siteKey &&
                    it.providerId == target.providerId &&
                    it.sourceId == target.sourceId
            }
            if (matchedPlayCandidate != null) {
                if (activeEpisodeRef?.siteKey != matchedPlayCandidate.siteKey) siteSwitchCount += 1
                else lineSwitchCount += 1
                activeEpisodeRef = matchedPlayCandidate.episodeRef
                startVodPlayback(
                    ref = matchedPlayCandidate.episodeRef,
                    resolver = VodHostWiring.resolverFor(matchedPlayCandidate.siteKey),
                    startPositionMs = startPositionMs,
                    session = sessionPlanner.currentSession(),
                    sourceLabel = matchedPlayCandidate.displayName
                        .ifBlank { readableSourceDisplayName(matchedPlayCandidate.siteKey) },
                )
                return
            }
            val index = lineCandidates.indexOfFirst { it.url == target.mediaUrl }
            if (index in lineCandidates.indices && index != activeLineIndex) {
                lineSwitchCount += 1
                activeLineIndex = index
                callbacks.onStartupEvent(
                    com.livetv.android.domain.vod.ui.VodStartupEvent.LineConnecting(
                        generation = sessionPlanner.currentSession(),
                        lineLabel = target.displayName.ifBlank {
                            readableSourceDisplayName(target.siteKey)
                        },
                        attemptId = startupAttemptId,
                    ),
                )
                playerManager.setVodStartupGeneration(sessionPlanner.currentSession(), startupAttemptId)
                playerManager.switchVodLine(lineCandidates[index].url)
            } else {
                val ref = activeEpisodeRef ?: currentEpisode()?.ref ?: return
                val nextRef = ref.copy(siteKey = target.siteKey, sourceId = target.sourceId, providerId = target.providerId)
                activeEpisodeRef = nextRef
                startVodPlayback(
                    ref = nextRef,
                    resolver = VodHostWiring.resolverFor(target.siteKey),
                    startPositionMs = startPositionMs,
                    session = sessionPlanner.currentSession(),
                    sourceLabel = target.displayName.ifBlank {
                        readableSourceDisplayName(target.siteKey)
                    },
                )
            }
        }

        override fun onRetryScheduled(delayMs: Long, attempt: Int) {
            startupAttemptId += 1
            callbacks.onStartupEvent(
                com.livetv.android.domain.vod.ui.VodStartupEvent.RetryScheduled(
                    generation = sessionPlanner.currentSession(),
                    delayMs = delayMs,
                    attempt = attempt,
                    attemptId = startupAttemptId,
                ),
            )
        }

        override fun requireUserConfirm(reason: String, failure: VodFatalFailure) {
            terminalCleanup(reason, failure)
        }

        override fun requireUserConfirm(reason: String) {
            requireUserConfirm(reason, VodFatalFailure(reason))
        }

        override fun reportFatal(reason: String, failure: VodFatalFailure) {
            terminalCleanup(reason, failure)
        }

        override fun reportFatal(reason: String) {
            reportFatal(reason, VodFatalFailure(reason))
        }
    }

    val failoverController: VodPlaybackFailoverController = VodPlaybackFailoverController(
        selector = VodAutoSourceSelector(qualityStore),
        qualityStore = qualityStore,
        surface = surface,
        clockMs = clockMs,
        negativeCache = VodHostWiring.lineNegativeCache,
    )

    init {
        failoverController.setStatusListener { status ->
            callbacks.onStatusChanged(status)
        }
        playerManager.onVodPrepareStarted = { generation ->
            mainHandler.post {
                if (sessionPlanner.isCurrent(generation) && terminalFailure == null) {
                    scheduleFirstFrameWatchdog(currentIndex, generation)
                }
            }
        }
        playerManager.onVodResolveFailed = { generation, failure, elapsedMs ->
            if (generation > 0L && sessionPlanner.isCurrent(generation) && terminalFailure == null) {
                recordResolveFailure(generation, failure, elapsedMs)
            }
        }
    }

    fun currentEpisodeIndex(): Int = currentIndex

    fun currentEpisode(): VodEpisode? = ordered.getOrNull(currentIndex)

    private val appContext: Context = context.applicationContext
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private val nextEpisodePrefetcher = com.livetv.android.media.VodNextEpisodePrefetcher()
    private var activeVodResolver: VodSourceResolver? = null
    private var activeVodCacheIdentity: VodCacheIdentity? = null
    private var activeVodEpisodeRef: VodEpisodeRef? = null

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun startEpisode(index: Int, startPositionMs: Long? = null) {
        if (index !in ordered.indices) return
        clearInterruptedLookupState()
        nextEpisodePrefetcher.cancel()
        cancelFirstFrameWatchdog()
        discardPendingPreparations()
        flushPlayedDuration()
        flushHistoryProgress()
        statsTracker.resetForNewPlayback(resetTotal = true)
        resetHistorySession()
        currentIndex = index
        resolvedEpisodeCandidates = emptyList()
        progressiveSessionActive = false
        hasRenderedFirstFrame = false
        firstFrameLocked = false
        terminalFailure = null
        entrySiteKey = null
        pendingResolveFailureGeneration = 0L
        lineCandidates = emptyList()
        activeLineIndex = -1
        lineSwitchCount = 0
        siteSwitchCount = 0
        watchdogFired = false
        alreadyRefetchedSinceRecovery = false
        failoverController.resetForNewEpisode()
        playStartedAtMs = clockMs()

        val episode = ordered[index]
        val episodeNumber = VodEpisodeNumberMatcher.resolveEpisodeNumber(
            rawTitle = episode.title,
            expectedSeasonNumber = seasonNumber,
        ) ?: (index + 1)
        currentEpisodeNumber = episodeNumber
        val session = sessionPlanner.beginSession(VodEpisodeKey(seasonNumber, episodeNumber))
        activeSession = session
        playerManager.setVodStartupGeneration(session)
        playerManager.setVodStartupAttemptId(startupAttemptId)
        callbacks.onPlaybackSessionStarted(session)
        callbacks.onEpisodeStarted(index, episode)
        traceSessionId = VodTraceRecorder.beginSession(
            generation = session.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
        )
        ttffRecorder.bindSession(traceSessionId, session)
        val resumeMs = startPositionMs ?: localLibraryStore.findProgress(work.workId)
            ?.takeIf { it.seasonNumber == seasonNumber && it.episodeNumber == episodeNumber }
            ?.positionMs
            ?.takeIf { it > 0L }
        activeResumeMs = resumeMs
        historyRestartFromBeginning = startPositionMs == 0L

        val resolvedRef = resolveEpisodeRefForIndex(episodeNumber, episode.ref)
        val entrySite = resolvedRef.siteKey.trim().lowercase()
        entrySiteKey = entrySite
        val isMetadataEntry = entrySite == "tmdb"
        val gateOpen = isMetadataEntry || runCatching {
            VodHostWiring.siteRegistry.isEnabled(entrySite)
        }.getOrDefault(false)
        VodTraceRecorder.record(
            stage = VodTraceStage.A,
            sessionId = traceSessionId,
            siteKey = entrySite,
            droppedReason = when {
                isMetadataEntry -> "metadata_entry"
                gateOpen -> "direct_entry"
                else -> "gate_closed"
            },
        )
        if (resolvedRef.siteKey.equals("tmdb", ignoreCase = true)) {
            progressiveSessionActive = true
            resolveMetadataCandidatesInBackground(index, episodeNumber, resumeMs, session)
            return
        }

        activeEpisodeRef = resolvedRef
        callbacks.onStartupEvent(
            com.livetv.android.domain.vod.ui.VodStartupEvent.DirectParseStarted(
                generation = session,
                episodeNumber = episodeNumber,
            ),
        )
        startVodPlayback(
            ref = resolvedRef,
            resolver = timedResolver(resolvedRef.siteKey, session),
            startPositionMs = resumeMs,
            session = session,
            sourceLabel = readableSourceDisplayName(resolvedRef.siteKey),
        )
    }

    private fun startVodPlayback(
        ref: VodEpisodeRef,
        resolver: VodSourceResolver,
        startPositionMs: Long?,
        session: Long,
        sourceLabel: String,
    ) {
        pendingResolveFailureGeneration = 0L
        entrySiteKey = null
        callbacks.onStartupEvent(
            com.livetv.android.domain.vod.ui.VodStartupEvent.LineConnecting(
                generation = session,
                lineLabel = sourceLabel,
            ),
        )
        val cacheIdentity = VodCacheIdentity(
            siteKey = ref.siteKey,
            workId = ref.workId,
            seasonNumber = seasonNumber,
            episodeNumber = currentEpisodeNumber,
            providerId = ref.providerId,
            sourceId = ref.sourceId,
            episodeId = ref.episodeId,
        )
        activeVodEpisodeRef = ref
        activeVodResolver = resolver
        activeVodCacheIdentity = cacheIdentity
        playerManager.playVod(
            ref = ref,
            resolver = resolver,
            startPositionMs = startPositionMs,
            vodCacheIdentity = cacheIdentity,
            traceContext = VodTraceContext(
                sessionId = traceSessionId,
                generation = session.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            ),
        )
    }

    /**
     * 后台 IO 线程按作品元数据多站并发渐进式反查（并发上限 3）。
     *
     * 首个有效候选到达即起播，慢源后续返回仅增量补充备用池；所有回调均校验当前会话世代。
     */
    private fun resolveMetadataCandidatesInBackground(
        index: Int,
        episodeNumber: Int,
        resumeMs: Long?,
        session: Long,
    ) {
        val effectiveYear = if (seasonNumber >= 2 && seasonAirYear != null) seasonAirYear else work.year
        val request = VodWorkLookupRequest(
            titleZh = work.title,
            originalTitle = null,
            year = effectiveYear,
            mediaType = work.categoryId.ifBlank { if (ordered.size > 1) "tv" else "movie" },
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            workId = work.workId,
            seriesYear = if (seasonNumber >= 2 && seasonAirYear != null) work.year else null,
            verifiedAliases = verifiedAliases,
            seasonTitle = seasonTitle,
        )
        activeLookupToken?.cancel()
        val lookupToken = com.livetv.android.data.vod.VodPreparationToken()
        activeLookupToken = lookupToken
        isProgressiveSearching = true
        notifySourceCandidatesChanged()
        val lookupTrace = VodTraceContext(
            sessionId = traceSessionId,
            generation = session.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
        )
        activeLookupFuture?.cancel(true)
        activeLookupFuture = lookupExecutor.submit {
            val outcome = com.livetv.android.domain.vod.VodControlCancellation.withScope(
                com.livetv.android.domain.vod.VodControlCancellation.Scope(
                    token = lookupToken,
                    trace = lookupTrace,
                ),
            ) {
                runCatching {
                    VodHostWiring.workCandidateResolver().resolveProgressive(
                        request = request,
                        onCandidateReady = { candidate, _ ->
                            mainHandler.post { handleProgressiveCandidate(session, index, resumeMs, candidate) }
                        },
                        onAllCompleted = { summary ->
                            mainHandler.post { handleProgressiveCompleted(session, index, resumeMs, summary) }
                        },
                        onFirstCandidateMeta = { candidate, fromCache ->
                            mainHandler.post {
                                if (sessionPlanner.isCurrent(session) && currentIndex == index) {
                                    val label = candidate.displayName.trim()
                                        .ifBlank { readableSourceDisplayName(candidate.siteKey) }
                                    ttffRecorder.onFirstCandidate(label, fromCache)
                                }
                            }
                        },
                        generation = session,
                        trace = lookupTrace,
                        onStartupEvent = { event ->
                            mainHandler.post {
                                if (sessionPlanner.isCurrent(session) && currentIndex == index) {
                                    callbacks.onStartupEvent(event)
                                }
                            }
                        },
                    )
                }
            }
            outcome.onFailure { error ->
                if (error is InterruptedException || error is java.util.concurrent.CancellationException) {
                    return@onFailure
                }
                mainHandler.post {
                    if (sessionPlanner.isCurrent(session) && currentIndex == index) {
                        VodTraceRecorder.record(
                            stage = VodTraceStage.A,
                            sessionId = traceSessionId,
                            siteKey = "tmdb",
                            droppedReason = "metadata_failed",
                            durationMs = (clockMs() - playStartedAtMs).coerceAtLeast(0L),
                        )
                        val message = "片源解析异常，请稍后重试"
                        terminalCleanup(
                            message,
                            VodFatalFailure(message, StreamResolveError.PARSE_ERROR, "parse_error", noAlternative = true),
                        )
                    }
                }
            }
        }
    }

    private fun handleProgressiveCandidate(
        session: Long,
        index: Int,
        resumeMs: Long?,
        candidate: VodPlayCandidate,
    ) {
        // 退后台期间主线程排队的候选回调必须丢弃：回前台按中断状态重启，避免后台写会话态。
        if (hostBackgrounded) return
        if (!sessionPlanner.isCurrent(session) || currentIndex != index) return
        isProgressiveSearching = false
        notifySourceCandidatesChanged()
        val decision = sessionPlanner.onCandidateReady(session, candidate)
        when (decision) {
            is VodProgressiveDecision.StartPlayback -> {
                addResolvedCandidate(candidate)
                playProgressiveCandidate(decision.candidate, index, resumeMs, session)
            }
            is VodProgressiveDecision.AppendBackup -> {
                addResolvedCandidate(candidate)
                failoverController.appendCandidates(listOf(toAutoCandidate(decision.candidate)))
            }
            else -> Unit
        }
    }

    private fun handleProgressiveCompleted(
        session: Long,
        index: Int,
        resumeMs: Long?,
        summary: VodWorkLookupSummary,
    ) {
        if (hostBackgrounded) return
        if (!sessionPlanner.isCurrent(session) || currentIndex != index) return
        isProgressiveSearching = false
        notifySourceCandidatesChanged()
        VodTraceRecorder.record(
            stage = VodTraceStage.A,
            sessionId = traceSessionId,
            siteKey = "tmdb",
            droppedReason = metadataTraceReason(
                candidateCount = summary.candidates.size,
                failedSiteCount = summary.failedSites.size,
                isComplete = summary.isComplete,
                cacheHit = summary.cacheHit,
                hasOtherEpisodes = summary.playableIndex.availableKeys().isNotEmpty(),
            ),
            durationMs = (clockMs() - playStartedAtMs).coerceAtLeast(0L),
        )
        if (summary.candidates.isNotEmpty()) {
            resolvedPlayableIndex = summary.playableIndex
        }
        when (val decision = sessionPlanner.onSourcesCompleted(session, summary)) {
            is VodProgressiveDecision.StartPlayback -> {
                addResolvedCandidate(decision.candidate)
                playProgressiveCandidate(decision.candidate, index, resumeMs, session)
            }
            is VodProgressiveDecision.NoPlayableSource -> {
                val failure = classifyNoPlayableSourceFailure(summary, decision.reason)
                terminalCleanup(failure.reason, failure)
            }
            else -> Unit
        }
    }

    private fun addResolvedCandidate(candidate: VodPlayCandidate) {
        val key = candidateSessionKey(candidate)
        if (resolvedEpisodeCandidates.none { candidateSessionKey(it) == key }) {
            resolvedEpisodeCandidates = resolvedEpisodeCandidates + candidate
            notifySourceCandidatesChanged()
        }
    }

    private fun playProgressiveCandidate(
        candidate: VodPlayCandidate,
        index: Int,
        resumeMs: Long?,
        session: Long,
    ) {
        if (hostBackgrounded) return
        if (!sessionPlanner.isCurrent(session) || currentIndex != index) return
        isProgressiveSearching = false
        notifySourceCandidatesChanged()
        hasRenderedFirstFrame = false
        firstFrameLocked = false
        activeEpisodeRef = candidate.episodeRef
        val failedKeys = sessionPlanner.failedCandidateKeys()
        val autoCandidates = resolvedEpisodeCandidates
            .filter { candidateSessionKey(it) !in failedKeys }
            .map { toAutoCandidate(it) }
        val firstAuto = toAutoCandidate(candidate)
        failoverController.beginPlayback(firstAuto, autoCandidates, durationProvider())
        alreadyRefetchedSinceRecovery = false
        startVodPlayback(
            ref = candidate.episodeRef,
            resolver = timedResolver(candidate.siteKey, session),
            startPositionMs = resumeMs,
            session = session,
            sourceLabel = candidate.displayName.ifBlank {
                readableSourceDisplayName(candidate.siteKey)
            },
        )
    }

    private fun toAutoCandidate(candidate: VodPlayCandidate): VodAutoSourceCandidate {
        val logicalEpisodeKey = "s${seasonNumber}e${currentEpisodeNumber}"
        return VodAutoSourceCandidate(
            siteKey = candidate.siteKey,
            providerId = candidate.providerId,
            sourceId = candidate.sourceId,
            mediaUrl = "https://resolved.invalid/${candidate.siteKey}/${candidate.sourceId}/$logicalEpisodeKey",
            matchStatus = VodMatchStatus.EXACT_MATCH,
            displayName = candidate.displayName,
            episodeId = logicalEpisodeKey,
        )
    }

    private fun candidateSessionKey(candidate: VodPlayCandidate): String = listOf(
        candidate.siteKey,
        candidate.providerId,
        candidate.sourceId,
        candidate.episodeRef.episodeId,
    ).joinToString("|")

    /** 包装解析委托：媒体地址解析成功时记录阶段 C；仅透传结果，不缓存媒体地址。 */
    private fun timedResolver(siteKey: String, session: Long): VodSourceResolver {
        val delegate = VodHostWiring.resolverFor(siteKey)
        return object : VodSourceResolver {
            override fun resolve(ref: VodEpisodeRef, forceRefresh: Boolean): VodResolveResult {
                val result = delegate.resolve(ref, forceRefresh)
                if (result is VodResolveResult.Success) {
                    mainHandler.post {
                        if (sessionPlanner.isCurrent(session)) ttffRecorder.onMediaUrlResolved()
                    }
                }
                return result
            }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun maybePrefetchNextEpisode(positionMs: Long, durationMs: Long) {
        val nextIndex = currentIndex + 1
        val hasNext = nextIndex in ordered.indices
        val currentIdentity = activeVodCacheIdentity ?: return
        val resolver = activeVodResolver ?: return
        val nextEpisode = if (hasNext) ordered[nextIndex] else return
        val nextEpisodeNumber = VodEpisodeNumberMatcher.resolveEpisodeNumber(
            rawTitle = nextEpisode.title,
            expectedSeasonNumber = seasonNumber,
        ) ?: (nextIndex + 1)
        val nextRef = nextEpisode.ref
        val nextIdentity = VodCacheIdentity(
            siteKey = nextRef.siteKey,
            workId = nextRef.workId,
            seasonNumber = seasonNumber,
            episodeNumber = nextEpisodeNumber,
            providerId = nextRef.providerId,
            sourceId = nextRef.sourceId,
            episodeId = nextRef.episodeId,
        )
        val shouldTrigger = com.livetv.android.media.VodNextEpisodePrefetchPolicy.shouldTrigger(
            positionMs = positionMs,
            durationMs = durationMs,
            hasNextInSameSeason = hasNext,
            isUnmeteredNetwork = com.livetv.android.media.VodNextEpisodePrefetchPolicy.isUnmeteredNetwork(appContext),
            isCacheFallbackUsed = playerManager.snapshotVodCacheProjection()?.context?.isFallbackUsed == true,
            alreadyTriggeredForEpisode = nextEpisodePrefetcher.hasTriggered(nextIdentity),
        )
        if (!shouldTrigger) return
        nextEpisodePrefetcher.schedulePrefetch(
            currentIdentity = currentIdentity,
            nextRef = nextRef,
            nextIdentity = nextIdentity,
            resolver = resolver,
            upstreamFactory = buildVodPrefetchUpstreamFactory(),
            cacheManager = com.livetv.android.media.VodMediaCache.getInstance(appContext),
        )
    }

    /**
     * N4：预取清单/分片与播放共用同一套逐跳安全边界。
     * 禁止默认 HttpURLConnection 自动跟随同协议 302；每一跳重新校验 HTTPS 与 URL policy。
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun buildVodPrefetchUpstreamFactory(): androidx.media3.datasource.DataSource.Factory =
        ScopedHeaderDataSourceFactory(
            delegate = VodNonRedirectingHttpDataSourceFactory(
                connectTimeoutMs = PlayerManager.CONNECT_TIMEOUT_MS,
                readTimeoutMs = PlayerManager.READ_TIMEOUT_MS,
                requireHttps = true,
            ),
            headers = emptyMap(),
            allowedHostSuffixes = emptySet(),
            logSink = logSink,
            requireHttps = true,
            urlSafetyCheck = { VodUrlSafetyPolicy.isAllowed(it) },
        )

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun release() {
        nextEpisodePrefetcher.release()
        cancelFirstFrameWatchdog()
        discardPendingPreparations()
        VodTraceRecorder.record(
            stage = VodTraceStage.E,
            sessionId = traceSessionId,
            siteKey = traceSiteKey(),
            droppedReason = "session_released",
            durationMs = (clockMs() - playStartedAtMs).coerceAtLeast(0L),
        )
        VodTraceRecorder.endSession(traceSessionId)
        traceSessionId = null
        pendingResolveFailureGeneration = 0L
        entrySiteKey = null
        sessionPlanner.cancelSession()
        activeLookupToken?.cancel()
        activeLookupToken = null
        activeLookupFuture?.cancel(true)
        activeLookupFuture = null
        lookupExecutor.shutdownNow()
        clearInterruptedLookupState()
        hostBackgrounded = false
    }

    private fun scheduleFirstFrameWatchdog(episodeIndex: Int, session: Long) {
        cancelFirstFrameWatchdog()
        if (!firstFrameWatchdogState.start(episodeIndex, session)) return
        val task = Runnable { firstFrameWatchdogState.fire() }
        firstFrameWatchdog = task
        mainHandler.postDelayed(task, FIRST_FRAME_TIMEOUT_MS)
    }

    private fun cancelFirstFrameWatchdog() {
        firstFrameWatchdog?.let { mainHandler.removeCallbacks(it) }
        firstFrameWatchdog = null
        firstFrameWatchdogState.cancel()
    }

    private fun discardPendingPreparations() {
        pendingPreparation?.discard()
        pendingPreparation = null
        activePreparationToken = null
        activeLookupToken?.cancel()
        activeLookupToken = null
        activeLookupFuture?.cancel(true)
        activeLookupFuture = null
    }

    private fun traceSiteKey(): String? = activeEpisodeRef?.siteKey ?: entrySiteKey

    private fun currentTraceContext(): VodTraceContext = VodTraceContext(
        sessionId = traceSessionId,
        generation = activeSession.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
    )

    private fun recordResolveFailure(
        generation: Long,
        failure: VodResolveResult.Failure,
        elapsedMs: Long,
    ) {
        pendingResolveFailureGeneration = generation
        VodTraceRecorder.record(
            stage = VodTraceStage.C,
            sessionId = traceSessionId,
            generation = generation.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            siteKey = traceSiteKey(),
            httpCode = failure.httpCodeOrNull(),
            errorClass = failure.traceErrorClass(),
            droppedReason = "resolve_failed",
            durationMs = elapsedMs.coerceAtLeast(0L),
        )
    }

    /** 严格终态：取消看门狗、取消在途 B/C 准备并停播清列，最后记录真实故障并通知 UI。 */
    private fun terminalCleanup(reason: String, failure: VodFatalFailure) {
        if (terminalFailure != null) return
        terminalFailure = failure
        firstFrameWatchdogState.onTerminalFailure()
        cancelFirstFrameWatchdog()
        discardPendingPreparations()
        playerManager.clearVodMediaItems()
        playerManager.stop()
        VodTraceRecorder.record(
            stage = VodTraceStage.E,
            sessionId = traceSessionId,
            siteKey = traceSiteKey(),
            errorClass = failure.causeClass ?: "network_error",
            droppedReason = failure.terminalReason,
            durationMs = (clockMs() - playStartedAtMs).coerceAtLeast(0L),
        )
        pendingResolveFailureGeneration = 0L
        entrySiteKey = null
        callbacks.onFatalError(reason, failure)
    }

    /** 手动点击失败弹窗「重试」：清除单源负缓存与当前会话跳过集，以新世代重起播。 */
    fun hasTerminalFailure(): Boolean = terminalFailure != null

    fun retryCurrentFromFatalError() {
        cancelFirstFrameWatchdog()
        discardPendingPreparations()
        playerManager.clearVodMediaItems()
        playerManager.stop()
        terminalFailure = null
        failoverController.clearCurrentLineNegativeCache()
        failoverController.resetSessionAttempts()
        val index = currentIndex
        startEpisode(index, startPositionMs = activeResumeMs)
    }

    /** 跨集自动连播：借助 `selectNextEpisodeCandidates()` 实现当前提供者缺集时无缝跨源。 */
    fun advanceToNextEpisode(): Boolean {
        val nextIndex = currentIndex + 1
        if (nextIndex !in ordered.indices) return false
        startEpisode(nextIndex, startPositionMs = 0L)
        return true
    }

    /** 当前集只读选源抽屉快照（不含裸 siteKey / URL / sid / nid / 技术线路后缀）。 */
    fun sourceDrawerState(): com.livetv.android.domain.vod.ui.VodSourceDrawerState {
        val failedKeys = sessionPlanner.failedCandidateKeys()
        val currentRef = activeEpisodeRef
        val groupCounters = LinkedHashMap<String, Int>()
        val items = resolvedEpisodeCandidates.map { candidate ->
            val key = candidateSessionKey(candidate)
            val rawGroup = readableSourceDisplayName(candidate.siteKey)
            val groupLabel = com.livetv.android.domain.vod.ui.VodSourceDrawerPolicy
                .normalizeSourceGroupLabel(rawGroup)
            val indexInGroup = (groupCounters[groupLabel] ?: 0) + 1
            groupCounters[groupLabel] = indexInGroup
            val cleanedDisplay = com.livetv.android.domain.vod.ui.VodSourceDrawerPolicy
                .sanitizeLineDisplayName(
                    raw = candidate.displayName,
                    sourceGroupLabel = groupLabel,
                    fallbackIndex = indexInGroup,
                )
            val isCurrent = currentRef != null &&
                currentRef.siteKey == candidate.siteKey &&
                currentRef.sourceId == candidate.sourceId &&
                currentRef.episodeId == candidate.episodeRef.episodeId
            com.livetv.android.domain.vod.ui.VodSourceDrawerItem(
                candidateKey = key,
                sourceGroupLabel = groupLabel,
                displayName = cleanedDisplay,
                isCurrent = isCurrent,
                isFailed = key in failedKeys,
            )
        }
        return com.livetv.android.domain.vod.ui.VodSourceDrawerState(
            items = items,
            isSearchingMore = isProgressiveSearching,
        )
    }

    /** 手动指定候选线路切播：当前线路 no-op，备用/曾失败线路递增 attemptId 并继承当前进度续播。 */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun selectCandidate(candidateKey: String): Boolean {
        val target = resolvedEpisodeCandidates.firstOrNull { candidateSessionKey(it) == candidateKey }
            ?: return false
        val currentRef = activeEpisodeRef
        if (currentRef != null &&
            currentRef.siteKey == target.siteKey &&
            currentRef.sourceId == target.sourceId &&
            currentRef.episodeId == target.episodeRef.episodeId
        ) {
            return false
        }
        nextEpisodePrefetcher.cancel()
        pendingResolveFailureGeneration = 0L
        entrySiteKey = null
        flushPlayedDuration()
        statsTracker.resetForNewPlayback(resetTotal = true)
        startupAttemptId += 1
        val session = sessionPlanner.currentSession()
        val safeLabel = target.displayName.ifBlank { readableSourceDisplayName(target.siteKey) }
        callbacks.onStartupEvent(
            com.livetv.android.domain.vod.ui.VodStartupEvent.FailoverTriggered(
                generation = session,
                reasonCode = "USER_SWITCH",
                nextSourceLabel = safeLabel,
                attemptId = startupAttemptId,
            ),
        )
        failoverController.clearCurrentLineNegativeCache()
        activeEpisodeRef = target.episodeRef
        val autoCandidates = resolvedEpisodeCandidates.map { toAutoCandidate(it) }
        failoverController.beginPlayback(toAutoCandidate(target), autoCandidates, durationProvider())
        alreadyRefetchedSinceRecovery = false
        beginPlaybackAttempt()
        notifySourceCandidatesChanged()
        startVodPlayback(
            ref = target.episodeRef,
            resolver = VodHostWiring.resolverFor(target.siteKey),
            startPositionMs = positionProvider(),
            session = session,
            sourceLabel = safeLabel,
        )
        return true
    }

    private fun notifySourceCandidatesChanged() {
        callbacks.onSourceCandidatesChanged(sourceDrawerState())
    }

    /** 「换一条」：仅跳过当前会话候选，不写全局负缓存；耗尽时进入终态提示「暂无其他可用线路」。 */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun skipCurrentLine(): VodFailoverDecision {
        nextEpisodePrefetcher.cancel()
        pendingResolveFailureGeneration = 0L
        return failoverController.skipCurrentCandidate(
            positionMs = positionProvider(),
            newDurationMs = durationProvider(),
            timelineEvidenceVerified = true,
        ).also {
            VodTraceRecorder.record(
                stage = VodTraceStage.E,
                sessionId = traceSessionId,
                siteKey = traceSiteKey(),
                droppedReason = "skip_line",
            )
            entrySiteKey = null
        }
    }

    fun clearNotice() = failoverController.clearNotice()

    /** 播放页已显示（阶段 A 起点）；由宿主在首帧布局完成、发起起播前调用。 */
    fun onPlayerPageShown() {
        ttffRecorder.onPlayerPageShown()
    }

    /** 进度轮询回调：只缓存最新断点并做防抖落盘，不在每帧直接写存储。 */
    fun onPlaybackProgress(positionMs: Long, durationMs: Long?) {
        if (positionMs < 0L) return
        lastHistoryPositionMs = positionMs
        // duration 在起播早期可能为 UNSET/null；只接受真实正值，避免空值覆盖已就绪的总时长。
        if (durationMs != null && durationMs > 0L) {
            lastHistoryDurationMs = durationMs
        }
        if (!historyFlushScheduled) {
            historyFlushScheduled = true
            mainHandler.postDelayed(historyFlushRunnable, HISTORY_DEBOUNCE_MS)
        }
    }

    private fun resetHistorySession() {
        mainHandler.removeCallbacks(historyFlushRunnable)
        historyFlushScheduled = false
        historyEnded = false
        historyRestartFromBeginning = false
        lastHistoryPositionMs = null
        lastHistoryDurationMs = null
        historyHydrationRetryCount = 0
    }

    private fun ensureHistoryToken(): VodPlaybackWriteToken {
        historyToken?.let { return it }
        synchronized(this) {
            historyToken?.let { return it }
            return historyRepository.newPlaybackToken(historyWorkKey).also { historyToken = it }
        }
    }

    /**
     * 将当前集断点提交到 v2 历史仓库。
     * `completedOverride=true` 用于片尾完播；其余场景按 95%/剩余 30 秒阈值自然判定。
     */
    private fun flushHistoryProgress(completedOverride: Boolean? = null) {
        val token = ensureHistoryToken()
        val position = lastHistoryPositionMs ?: positionProvider()
        val duration = lastHistoryDurationMs?.takeIf { it > 0L }
            ?: durationProvider()?.takeIf { it > 0L }
        if (position < 0L) return
        val completed = completedOverride ?: historyEnded ||
            VodWatchHistoryPolicy.isEpisodeCompleted(position, duration)
        val episodeNumber = currentEpisodeNumber
        val draft = VodWatchHistoryDraft(
            workKey = historyWorkKey,
            originSiteKey = work.siteKey,
            originWorkId = work.workId,
            title = work.title,
            posterUrl = work.posterUrl.takeIf { it.isNotBlank() },
            backdropUrl = work.backdropUrl?.takeIf { it.isNotBlank() },
            titleLogoUrl = work.titleLogoUrl?.takeIf { it.isNotBlank() },
            categoryId = work.categoryId,
            mediaType = VodWatchHistoryPolicy.mediaTypeFor(work.siteKey, work.categoryId),
            year = work.year,
            area = work.area,
            genres = work.genres,
            verifiedAliases = verifiedAliases,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            episodeName = currentEpisode()?.title,
            positionMs = position,
            durationMs = duration,
            completed = completed,
            restartFromBeginning = historyRestartFromBeginning,
        )
        val result = historyRepository.submitProgress(
            draft = draft,
            token = token,
            actualPlayedMs = statsTracker.playedTotalAt(),
        )
        if (result == VodHistoryWriteResult.NOT_HYDRATED && historyHydrationRetryCount < 2) {
            historyHydrationRetryCount += 1
            mainHandler.postDelayed(historyFlushRunnable, HISTORY_HYDRATION_RETRY_MS)
        }
    }

    fun syncLinesFromManager() {
        val latestLines = playerManager.currentVodLines()
        val latestIdx = playerManager.currentVodLineIndex()
        val changed = latestLines != lineCandidates || latestIdx != activeLineIndex
        lineCandidates = latestLines
        activeLineIndex = latestIdx
        if (changed && lineCandidates.isNotEmpty()) {
            syncFailoverPool()
        }
    }

    /**
     * 处理播放错误；返回 true 表示已由渐进式候选池接管（等待慢源接力或已上报终态），
     * 宿主不得再派发 Fatal 覆盖加载/切源等待态。
     */
    fun handlePlaybackError(
        error: PlaybackError,
        fatal: Boolean = false,
        generation: Long = activeSession,
    ): Boolean {
        if (generation <= 0L || !sessionPlanner.isCurrent(generation)) {
            return false
        }
        // 终态已经由 controller -> terminalCleanup 通知过 UI，重复错误不得再派发一次 Fatal。
        if (terminalFailure != null) return true
        val pendingResolveGeneration = pendingResolveFailureGeneration
        pendingResolveFailureGeneration = 0L
        val isResolveFailure = pendingResolveGeneration == generation
        statsTracker.onPlaybackError()
        if (fatal && progressiveSessionActive && !hasRenderedFirstFrame) {
            val session = activeSession
            val activeCandidate = sessionPlanner.activeCandidate()
            if (sessionPlanner.isCurrent(session) && activeCandidate != null) {
                when (val decision = sessionPlanner.onPlaybackAttemptFailed(session, activeCandidate)) {
                    is VodProgressiveDecision.StartPlayback -> {
                        playProgressiveCandidate(decision.candidate, currentIndex, activeResumeMs, session)
                        return true
                    }
                    VodProgressiveDecision.AwaitMoreSources -> return true
                    is VodProgressiveDecision.NoPlayableSource -> {
                        val mappedError = toStreamResolveError(error)
                        val causeClass = if (error is PlaybackError.Timeout) "timeout" else "playback_exhausted"
                        terminalCleanup(
                            decision.reason,
                            VodFatalFailure(decision.reason, mappedError, causeClass, noAlternative = true),
                        )
                        return true
                    }
                    else -> Unit
                }
            }
        }
        val siteError: VodSiteError = when (error) {
            is PlaybackError.HttpStatus -> VodSiteError.HttpStatus(error.code, VodRequestStage.MEDIA)
            PlaybackError.Network -> VodSiteError.NetworkUnavailable
            PlaybackError.Timeout -> VodSiteError.Timeout(VodRequestStage.MEDIA)
            PlaybackError.SourceParsing -> VodSiteError.ContractMismatch(VodRequestStage.MEDIA, "playlist")
            is PlaybackError.Unknown -> VodSiteError.ContractMismatch(VodRequestStage.MEDIA, "player")
        }
        val traceError = when (error) {
            is PlaybackError.HttpStatus -> when (error.code) {
                403 -> "http_forbidden"
                404 -> "http_not_found"
                410 -> "http_gone"
                429 -> "http_rate_limited"
                in 500..599 -> "http_server"
                else -> "http_status"
            }
            PlaybackError.Network -> "network_error"
            PlaybackError.Timeout -> "timeout"
            PlaybackError.SourceParsing -> "parse_error"
            is PlaybackError.Unknown -> "player_error"
        }
        if (!isResolveFailure) {
            VodTraceRecorder.record(
                stage = VodTraceStage.D,
                sessionId = traceSessionId,
                siteKey = traceSiteKey(),
                errorClass = traceError,
                droppedReason = if (fatal) "playback_fatal" else "playback_error",
                durationMs = (clockMs() - playStartedAtMs).coerceAtLeast(0L),
            )
        }
        val trigger = when (error) {
            is PlaybackError.HttpStatus, PlaybackError.Network ->
                VodPlaybackSwitchTrigger.UNRECOVERABLE_HTTP_OR_NETWORK
            PlaybackError.Timeout -> VodPlaybackSwitchTrigger.CONTINUOUS_LOAD_TIMEOUT
            PlaybackError.SourceParsing, is PlaybackError.Unknown ->
                VodPlaybackSwitchTrigger.PERSISTENT_PLAYER_FAILURE
        }
        val activeCandidate = lineCandidates.getOrNull(activeLineIndex)
        val decision = failoverController.onPlaybackError(
            VodPlaybackErrorContext(
                error = siteError,
                trigger = trigger,
                isSignedUrl = isSignedMediaSource(activeCandidate?.url, activeCandidate?.headers.orEmpty()),
                alreadyRefetched = alreadyRefetchedSinceRecovery,
                positionMs = positionProvider(),
                newDurationMs = durationProvider(),
                timelineEvidenceVerified = false,
                nowMs = clockMs(),
                generation = failoverController.currentGeneration(),
            ),
            trace = currentTraceContext(),
        )
        return shouldSuppressHostFatal(decision, terminalNotified = terminalFailure != null)
    }

    fun onVideoSizeChanged(width: Int, height: Int) {
        failoverController.observeVideoSize(width, height)
    }

    fun onVideoInputFormatChanged(mimeType: String?, bitrate: Int) {
        failoverController.observeInputFormat(mimeType, bitrate)
    }

    fun onFirstFrameRendered(generation: Long = activeSession) {
        if (generation <= 0L || !sessionPlanner.isCurrent(generation)) return
        if (firstFrameLocked || terminalFailure != null) return
        firstFrameLocked = true
        cancelFirstFrameWatchdog()
        statsTracker.onFirstFrame()
        hasRenderedFirstFrame = true
        firstFrameWatchdogState.onFirstFrame()
        failoverController.onPlaybackRecovered()
        alreadyRefetchedSinceRecovery = false
        ttffRecorder.onFirstFrameRendered(
            lineSwitchCount = lineSwitchCount,
            siteSwitchCount = siteSwitchCount,
            watchdogFired = watchdogFired,
        )
        failoverController.observeTimeToFirstFrame((clockMs() - playStartedAtMs).coerceAtLeast(0L))
        VodTraceRecorder.record(
            stage = VodTraceStage.D,
            sessionId = traceSessionId,
            siteKey = traceSiteKey(),
            errorClass = "ok",
            droppedReason = "first_frame",
            durationMs = (clockMs() - playStartedAtMs).coerceAtLeast(0L),
        )
        syncLinesFromManager()
    }

    fun onPlayingChanged(
        isPlaying: Boolean,
        isBuffering: Boolean,
        generation: Long = activeSession,
    ) {
        val total = statsTracker.onPlayingChanged(isPlaying, bufferingHint = isBuffering)
        failoverController.observePlayedDuration(total)
        if (isPlaying &&
            !isBuffering &&
            generation > 0L &&
            sessionPlanner.isCurrent(generation) &&
            hasRenderedFirstFrame &&
            terminalFailure == null
        ) {
            failoverController.onPlaybackRecovered()
            alreadyRefetchedSinceRecovery = false
        }
        if (!isPlaying && !isBuffering) {
            mainHandler.removeCallbacks(historyFlushRunnable)
            historyFlushScheduled = false
            flushHistoryProgress()
        }
    }

    fun onSeekStarted() = statsTracker.onSeekStarted()

    fun onSeekCompleted() = statsTracker.onSeekCompleted()

    fun onBuffering() {
        statsTracker.setOffline(offlineProvider())
        if (statsTracker.onBufferingStarted()) {
            failoverController.observeRebuffer(atDiscontinuity = false)
        }
    }

    fun onReady() {
        statsTracker.setOffline(false)
        statsTracker.onPlaybackReady()
        firstFrameWatchdogState.onReady()
        syncLinesFromManager()
    }

    fun onEnded() {
        cancelFirstFrameWatchdog()
        flushPlayedDuration()
        historyEnded = true
        mainHandler.removeCallbacks(historyFlushRunnable)
        historyFlushScheduled = false
        flushHistoryProgress(completedOverride = true)
        failoverController.commitObservation(VodQualityOutcome.SUCCESS, currentTraceContext())
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun onHostStopped() {
        if (hostBackgrounded) return
        hostBackgrounded = true
        val interruptMetadataLookup = VodHostLifecyclePolicy.shouldInterruptMetadataLookup(
            progressiveSearching = isProgressiveSearching,
            progressiveSessionActive = progressiveSessionActive,
            hasActiveEpisodeRef = activeEpisodeRef != null,
            hasTerminalFailure = terminalFailure != null,
        )
        if (interruptMetadataLookup) {
            interruptedMetadataLookup = true
            interruptedLookupIndex = currentIndex
            interruptedLookupEpisodeNumber = currentEpisodeNumber
            interruptedLookupResumeMs = activeResumeMs
            interruptedLookupSession = activeSession
            // 取消后不会再收到 onAllCompleted，显式结束 searching 态，避免 UI 永远显示“反查中”。
            isProgressiveSearching = false
        }
        nextEpisodePrefetcher.cancel()
        cancelFirstFrameWatchdog()
        discardPendingPreparations()
        playerManager.onVodHostStopped()
        flushPlayedDuration()
        mainHandler.removeCallbacks(historyFlushRunnable)
        historyFlushScheduled = false
        flushHistoryProgress()
        statsTracker.onHostStopped()
        VodTraceRecorder.record(
            stage = VodTraceStage.E,
            sessionId = traceSessionId,
            siteKey = traceSiteKey(),
            droppedReason = "host_stopped",
            durationMs = (clockMs() - playStartedAtMs).coerceAtLeast(0L),
        )
        pendingResolveFailureGeneration = 0L
        entrySiteKey = null
    }

    /**
     * 点播宿主回前台：先让播放器按保存位置恢复既有会话；否则按退后台前中断的路径幂等重启。
     *
     * - 被中断的元数据反查：复用同一 session 重发反查，不重新 beginSession；
     * - 直连解析被中断：用同一 ref/session 重走 startVodPlayback；
     * - 正常首次 onStart（未退过后台）不得重复发起任何反查。
     */
    fun onHostStarted() {
        val wasBackgrounded = hostBackgrounded
        hostBackgrounded = false
        val playerResumed = playerManager.onVodHostStarted(
            resumePreparedPlayback = terminalFailure == null,
        )
        val session = activeSession
        val action = VodHostLifecyclePolicy.decideForegroundResume(
            hostWasBackgrounded = wasBackgrounded,
            hasTerminalFailure = terminalFailure != null,
            playerResumedPreparedPlayback = playerResumed,
            interruptedMetadataLookup = interruptedMetadataLookup,
            interruptedLookupSessionMatches = interruptedLookupSession == session,
            hasActiveEpisodeRef = activeEpisodeRef != null,
            sessionCurrent = session > 0L && sessionPlanner.isCurrent(session),
        )
        when (action) {
            VodHostLifecyclePolicy.ForegroundResumeAction.NONE,
            VodHostLifecyclePolicy.ForegroundResumeAction.RESPECT_PLAYER_RESUME,
            -> Unit

            VodHostLifecyclePolicy.ForegroundResumeAction.RESTART_METADATA_LOOKUP -> {
                val index = interruptedLookupIndex
                val episodeNumber = interruptedLookupEpisodeNumber
                val resumeMs = interruptedLookupResumeMs
                clearInterruptedLookupState()
                if (index in ordered.indices) {
                    resolveMetadataCandidatesInBackground(index, episodeNumber, resumeMs, session)
                }
            }

            VodHostLifecyclePolicy.ForegroundResumeAction.RESTART_DIRECT_RESOLUTION -> {
                val ref = activeEpisodeRef ?: return
                clearInterruptedLookupState()
                startVodPlayback(
                    ref = ref,
                    resolver = timedResolver(ref.siteKey, session),
                    startPositionMs = activeResumeMs,
                    session = session,
                    sourceLabel = readableSourceDisplayName(ref.siteKey),
                )
            }
        }
    }

    private fun clearInterruptedLookupState() {
        interruptedMetadataLookup = false
        interruptedLookupIndex = -1
        interruptedLookupEpisodeNumber = 0
        interruptedLookupResumeMs = null
        interruptedLookupSession = 0L
    }

    fun flushPlayedDuration() {
        val total = statsTracker.flushPlayed()
        failoverController.observePlayedDuration(total)
    }

    private fun resolveEpisodeRefForIndex(episodeNumber: Int, fallback: VodEpisodeRef): VodEpisodeRef {
        val idx = resolvedPlayableIndex ?: return fallback
        val resolution = failoverController.selectEpisodeCandidates(
            targetEpisode = VodEpisodeKey(seasonNumber, episodeNumber),
            playableIndex = idx,
        )
        if (resolution.orderedCandidates.isNotEmpty()) {
            resolvedEpisodeCandidates = resolution.orderedCandidates
        }
        return resolution.selected?.episodeRef ?: fallback
    }

    private fun syncFailoverPool() {
        val ref = activeEpisodeRef ?: currentEpisode()?.ref ?: return
        if (ref.siteKey.equals("tmdb", ignoreCase = true)) return
        // 渐进式反查候选已在候选回调中初始化进 failoverController，
        // 切源/换一条/后台增量补充期间不得再次调用 beginPlayback 覆盖 sessionSkippedKeys 与已失败源记录。
        if (resolvedEpisodeCandidates.isNotEmpty()) return
        val stableProviderId = ref.providerId.trim().ifBlank { ref.siteKey }
        val stableSourceId = ref.sourceId.trim().ifBlank { "default" }
        val stableEpisodeId = ref.episodeId.trim().ifBlank { "s${seasonNumber}e${currentEpisodeNumber}" }
        val displayName = resolvedEpisodeCandidates
            .firstOrNull { it.siteKey == ref.siteKey && it.sourceId == ref.sourceId }
            ?.displayName
            ?: readableSourceDisplayName(ref.siteKey)
        val candidates = lineCandidates.map { line ->
            val provider = line.providerKey.trim().ifBlank { stableProviderId }
            VodAutoSourceCandidate(
                siteKey = ref.siteKey,
                providerId = provider,
                sourceId = stableSourceId,
                mediaUrl = line.url,
                matchStatus = VodMatchStatus.EXACT_MATCH,
                displayName = displayName,
                episodeId = stableEpisodeId,
            )
        }
        if (candidates.isEmpty()) return
        val activeIndex = activeLineIndex.coerceIn(0, candidates.lastIndex)
        if (!failoverController.hasActivePlayback()) {
            failoverController.beginPlayback(
                candidates[activeIndex],
                candidates,
                durationProvider(),
            )
            alreadyRefetchedSinceRecovery = false
        } else {
            // 已有活跃播放时只增量补充候选池，绝不再 beginPlayback 重置世代/预算。
            failoverController.appendCandidates(candidates)
        }
        val siteGeneration = VodHostWiring.generationTracker.beginRequest(ref.siteKey)
        val sessionKey = VodKeys.sessionKey(ref, candidates[activeIndex].providerId, VodHostWiring.policyStampFor(ref.siteKey))
        playerManager.configureVodOneShot(
            handoff = VodHostWiring.oneShotManifestHandoff,
            generation = siteGeneration,
            sessionKey = sessionKey,
        )
        val preparationSession = activeSession
        val preparationEpisodeIndex = currentIndex
        val preparationToken = Any()
        val prepHandle = VodHostWiring.prepareAutoSource(
            ref = ref,
            candidates = candidates,
            onOutcome = { outcome ->
                if (outcome is VodPreparationOutcome.Success &&
                    activePreparationToken === preparationToken &&
                    VodHostLifecyclePolicy.shouldAcceptPreparationOutcome(
                        sessionCurrent = preparationSession > 0L &&
                            sessionPlanner.isCurrent(preparationSession),
                        currentEpisodeIndex = currentIndex,
                        preparationEpisodeIndex = preparationEpisodeIndex,
                    )
                ) {
                    playerManager.configureVodOneShot(
                        handoff = VodHostWiring.oneShotManifestHandoff,
                        generation = outcome.generation,
                        sessionKey = VodKeys.sessionKey(
                            ref,
                            outcome.candidate.providerId,
                            VodHostWiring.policyStampFor(ref.siteKey),
                        ),
                    )
                }
            },
            traceContext = VodTraceContext(
                sessionId = traceSessionId,
                generation = activeSession.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            ),
        )
        beginPreparation(prepHandle, preparationToken)
    }

    private fun beginPreparation(handle: VodPreparationHandle?, token: Any? = null) {
        pendingPreparation?.discard()
        pendingPreparation = handle
        activePreparationToken = token
    }

    /** 新的媒体起播尝试：清空首帧锁，允许新线路重新上报首帧并触发恢复。 */
    private fun beginPlaybackAttempt() {
        firstFrameLocked = false
        hasRenderedFirstFrame = false
    }

    private fun readableSourceDisplayName(siteKey: String): String = when (siteKey.trim().lowercase()) {
        "ikanbot" -> "优选线路"
        "ncat22" -> "高速线路"
        "xingfan" -> "星帆线路"
        "xifang" -> "稀饭线路"
        "jisuzhuiju" -> "极速线路"
        "lxyy" -> "洛雪线路"
        else -> "自动线路"
    }

    companion object {
        const val FIRST_FRAME_TIMEOUT_MS: Long = 15_000L
        private const val HISTORY_DEBOUNCE_MS: Long = VodWatchHistoryPolicy.PROGRESS_DEBOUNCE_MS
        private const val HISTORY_HYDRATION_RETRY_MS: Long = 300L

        internal fun metadataTraceReason(
            candidateCount: Int,
            failedSiteCount: Int,
            isComplete: Boolean,
            cacheHit: Boolean,
            hasOtherEpisodes: Boolean = false,
        ): String = when {
            candidateCount > 0 -> if (cacheHit) "metadata_cache_hit" else "metadata_ok"
            failedSiteCount > 0 || !isComplete -> "metadata_failed"
            hasOtherEpisodes -> "episode_not_found"
            else -> "metadata_empty"
        }

        /**
         * failover 已接管错误时，宿主不得再派发 UI Fatal。
         * terminal 路径由 controller 通过 surface 回调通知，只有未通知终态的决策才交回宿主。
         */
        internal fun shouldSuppressHostFatal(
            decision: VodFailoverDecision,
            terminalNotified: Boolean,
        ): Boolean = when (decision) {
            is VodFailoverDecision.RefetchedSameSource,
            is VodFailoverDecision.Switched,
            is VodFailoverDecision.RetryWithBackoff,
            VodFailoverDecision.KeepCurrent,
            -> true
            is VodFailoverDecision.Failed,
            is VodFailoverDecision.AwaitingUserConfirm,
            -> terminalNotified
            // 过期错误属于旧异步尝试，当前活跃会话不应因此被宿主打入 FATAL。
            is VodFailoverDecision.StaleGenerationIgnored -> true
        }

        internal fun classifyNoPlayableSourceFailure(
            summary: VodWorkLookupSummary,
            fallbackReason: String,
        ): VodFatalFailure {
            val hasUpstreamFailure = !summary.isComplete || summary.failedSites.isNotEmpty()
            return if (hasUpstreamFailure) {
                VodFatalFailure(
                    reason = com.livetv.android.data.vod.VodWorkCandidateResolver.LOOKUP_FAILED_REASON,
                    error = StreamResolveError.NETWORK_ERROR,
                    causeClass = "metadata_failed",
                    noAlternative = true,
                )
            } else {
                VodFatalFailure(
                    reason = fallbackReason,
                    error = StreamResolveError.NO_PLAYABLE_SOURCE,
                    causeClass = "metadata_empty",
                    noAlternative = true,
                )
            }
        }
    }
}
