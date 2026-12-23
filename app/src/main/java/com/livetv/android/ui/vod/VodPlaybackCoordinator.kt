package com.livetv.android.ui.vod

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.livetv.android.data.vod.VodLocalLibraryStore
import com.livetv.android.data.vod.VodPreparationOutcome
import com.livetv.android.data.vod.VodWorkLookupRequest
import com.livetv.android.data.vod.VodWorkLookupResult
import com.livetv.android.domain.vod.VodAutoSourceCandidate
import com.livetv.android.domain.vod.VodAutoSourceSelector
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeKey
import com.livetv.android.domain.vod.VodEpisodePlayableIndex
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodFailoverDecision
import com.livetv.android.domain.vod.VodKeys
import com.livetv.android.domain.vod.VodLineCandidate
import com.livetv.android.domain.vod.VodMatchStatus
import com.livetv.android.domain.vod.VodPlayCandidate
import com.livetv.android.domain.vod.VodPlaybackErrorContext
import com.livetv.android.domain.vod.VodPlaybackFailoverController
import com.livetv.android.domain.vod.VodPlaybackStatus
import com.livetv.android.domain.vod.VodPlaybackSurface
import com.livetv.android.domain.vod.VodPlaybackSwitchTrigger
import com.livetv.android.domain.vod.VodQualityOutcome
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSourceResolver
import com.livetv.android.domain.vod.VodTimelineContinuityAction
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.player.PlaybackError
import com.livetv.android.player.PlayerManager
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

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

    fun onBufferingStarted(): Boolean {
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
    private val playableIndex: VodEpisodePlayableIndex?,
    private val playerManager: PlayerManager,
    private val positionProvider: () -> Long,
    private val durationProvider: () -> Long?,
    private val offlineProvider: () -> Boolean,
    private val callbacks: Callbacks,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
) {

    interface Callbacks {
        fun onStatusChanged(status: VodPlaybackStatus)
        fun onFatalError(reason: String)
        fun onEpisodeStarted(index: Int, episode: VodEpisode)
        fun onRefetchGeneration(generation: Long)
    }

    private val localLibraryStore: VodLocalLibraryStore = VodHostWiring.localLibraryStore(context)
    private val qualityStore = VodHostWiring.qualityStore(context)
    private val statsTracker = VodPlaybackStatsTracker(clockMs)
    private val lookupExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lookupSeq = AtomicLong(0L)

    private var resolvedPlayableIndex: VodEpisodePlayableIndex? = playableIndex
    private var resolvedEpisodeCandidates: List<VodPlayCandidate> = emptyList()
    private var activeEpisodeRef: VodEpisodeRef? = null
    private var currentIndex: Int = 0
    private var lineCandidates: List<VodLineCandidate> = emptyList()
    private var activeLineIndex: Int = -1
    private var refetchGeneration: Long = 0L
    private var playStartedAtMs: Long = 0L
    private var firstFrameWatchdog: Runnable? = null

    private val surface = object : VodPlaybackSurface {
        override fun currentPositionMs(): Long = positionProvider()
        override fun currentDurationMs(): Long? = durationProvider()

        override fun cancelPendingPreparations() {
            playerManager.stop()
        }

        override fun refetchCurrentSource(): Long {
            val ref = activeEpisodeRef ?: currentEpisode()?.ref ?: return -1L
            flushPlayedDuration()
            statsTracker.resetForNewPlayback(resetTotal = false)
            val resolver = object : VodSourceResolver {
                override fun resolve(ref: VodEpisodeRef, forceRefresh: Boolean) =
                    VodHostWiring.resolverFor(ref.siteKey).resolve(ref, forceRefresh = true)
            }
            playerManager.playVod(ref, resolver, currentPositionMs())
            return ++refetchGeneration
        }

        override fun applyContinuity(
            action: VodTimelineContinuityAction,
            target: VodAutoSourceCandidate,
            startPositionMs: Long,
        ) {
            flushPlayedDuration()
            statsTracker.resetForNewPlayback(resetTotal = true)
            val matchedPlayCandidate = resolvedEpisodeCandidates.firstOrNull {
                it.siteKey == target.siteKey &&
                    it.providerId == target.providerId &&
                    it.sourceId == target.sourceId
            }
            if (matchedPlayCandidate != null) {
                activeEpisodeRef = matchedPlayCandidate.episodeRef
                playerManager.playVod(
                    matchedPlayCandidate.episodeRef,
                    VodHostWiring.resolverFor(matchedPlayCandidate.siteKey),
                    startPositionMs,
                )
                return
            }
            val index = lineCandidates.indexOfFirst { it.url == target.mediaUrl }
            if (index in lineCandidates.indices && index != activeLineIndex) {
                activeLineIndex = index
                playerManager.switchVodLine(lineCandidates[index].url)
            } else {
                val ref = activeEpisodeRef ?: currentEpisode()?.ref ?: return
                val nextRef = ref.copy(siteKey = target.siteKey, sourceId = target.sourceId, providerId = target.providerId)
                activeEpisodeRef = nextRef
                playerManager.playVod(
                    nextRef,
                    VodHostWiring.resolverFor(target.siteKey),
                    startPositionMs,
                )
            }
        }

        override fun requireUserConfirm(reason: String) {
            callbacks.onFatalError(reason)
        }

        override fun reportFatal(reason: String) {
            callbacks.onFatalError(reason)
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
    }

    fun currentEpisodeIndex(): Int = currentIndex

    fun currentEpisode(): VodEpisode? = ordered.getOrNull(currentIndex)

    fun startEpisode(index: Int, startPositionMs: Long? = null) {
        if (index !in ordered.indices) return
        flushPlayedDuration()
        statsTracker.resetForNewPlayback(resetTotal = true)
        currentIndex = index
        lineCandidates = emptyList()
        activeLineIndex = -1
        refetchGeneration = 0L
        playStartedAtMs = clockMs()

        val episode = ordered[index]
        val resumeMs = startPositionMs ?: localLibraryStore.findProgress(work.workId)
            ?.takeIf { it.seasonNumber == seasonNumber && it.episodeNumber == index + 1 }
            ?.positionMs
            ?.takeIf { it > 0L }

        val resolvedRef = resolveEpisodeRefForIndex(index, episode.ref)
        if (resolvedRef.siteKey.equals("tmdb", ignoreCase = true)) {
            callbacks.onEpisodeStarted(index, episode)
            resolveMetadataCandidatesInBackground(index, resumeMs)
            return
        }

        activeEpisodeRef = resolvedRef
        scheduleFirstFrameWatchdog(index)
        playerManager.playVod(resolvedRef, VodHostWiring.resolverFor(resolvedRef.siteKey), resumeMs)
        callbacks.onEpisodeStarted(index, episode)
    }

    /** 后台 IO 线程按作品元数据反查三站（ikanbot → ncat22 → xingfan），严禁阻塞主线程。 */
    private fun resolveMetadataCandidatesInBackground(
        index: Int,
        resumeMs: Long?,
    ) {
        val token = lookupSeq.incrementAndGet()
        val request = VodWorkLookupRequest(
            titleZh = work.title,
            originalTitle = null,
            year = work.year,
            mediaType = work.categoryId.ifBlank { if (ordered.size > 1) "tv" else "movie" },
            seasonNumber = seasonNumber,
            episodeNumber = index + 1,
        )
        lookupExecutor.execute {
            val result = runCatching {
                VodHostWiring.workCandidateResolver().resolve(request)
            }.getOrElse {
                VodWorkLookupResult.NotFound("片源解析失败，请稍后重试")
            }
            mainHandler.post {
                if (lookupSeq.get() != token || currentIndex != index) return@post
                runCatching {
                    when (result) {
                        is VodWorkLookupResult.NotFound -> callbacks.onFatalError(result.reason)
                        is VodWorkLookupResult.Success -> {
                            resolvedPlayableIndex = result.playableIndex
                            resolvedEpisodeCandidates = result.candidates
                            val logicalEpisodeKey = "s${seasonNumber}e${index + 1}"
                            val autoCandidates = result.candidates.map { candidate ->
                                VodAutoSourceCandidate(
                                    siteKey = candidate.siteKey,
                                    providerId = candidate.providerId,
                                    sourceId = candidate.sourceId,
                                    mediaUrl = "https://resolved.invalid/${candidate.siteKey}/${candidate.sourceId}/$logicalEpisodeKey",
                                    matchStatus = VodMatchStatus.EXACT_MATCH,
                                    displayName = candidate.displayName,
                                    episodeId = logicalEpisodeKey,
                                )
                            }
                            val first = result.candidates.first()
                            activeEpisodeRef = first.episodeRef
                            failoverController.beginPlayback(
                                autoCandidates.first(),
                                autoCandidates,
                                durationProvider(),
                            )
                            scheduleFirstFrameWatchdog(index)
                            playerManager.playVod(
                                first.episodeRef,
                                VodHostWiring.resolverFor(first.siteKey),
                                resumeMs,
                            )
                        }
                    }
                }.onFailure {
                    callbacks.onFatalError("片源解析异常，请稍后重试")
                }
            }
        }
    }

    fun release() {
        cancelFirstFrameWatchdog()
        lookupSeq.incrementAndGet()
        lookupExecutor.shutdownNow()
    }

    private fun scheduleFirstFrameWatchdog(episodeIndex: Int) {
        cancelFirstFrameWatchdog()
        val generation = failoverController.currentGeneration()
        val task = Runnable {
            if (currentIndex != episodeIndex) return@Runnable
            failoverController.onFirstFrameFailed(generation = generation)
        }
        firstFrameWatchdog = task
        mainHandler.postDelayed(task, FIRST_FRAME_TIMEOUT_MS)
    }

    private fun cancelFirstFrameWatchdog() {
        firstFrameWatchdog?.let { mainHandler.removeCallbacks(it) }
        firstFrameWatchdog = null
    }

    /** 跨集自动连播：借助 `selectNextEpisodeCandidates()` 实现当前提供者缺集时无缝跨源。 */
    fun advanceToNextEpisode(): Boolean {
        val nextIndex = currentIndex + 1
        if (nextIndex !in ordered.indices) return false
        startEpisode(nextIndex, startPositionMs = 0L)
        return true
    }

    /** 「换一条」：仅跳过当前会话候选，不写全局负缓存；耗尽时进入终态提示「暂无其他可用线路」。 */
    fun skipCurrentLine(): VodFailoverDecision = failoverController.skipCurrentCandidate(
        positionMs = positionProvider(),
        newDurationMs = durationProvider(),
        timelineEvidenceVerified = true,
    )

    fun clearNotice() = failoverController.clearNotice()

    fun saveProgress(positionMs: Long) {
        if (positionMs < 0L || work.workId.isBlank()) return
        runCatching {
            localLibraryStore.recordWatchProgress(
                workId = work.workId,
                seasonNumber = seasonNumber,
                episodeNumber = currentIndex + 1,
                positionMs = positionMs,
            )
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

    fun handlePlaybackError(error: PlaybackError) {
        statsTracker.onPlaybackError()
        val siteError: VodSiteError = when (error) {
            is PlaybackError.HttpStatus -> VodSiteError.HttpStatus(error.code, VodRequestStage.MEDIA)
            PlaybackError.Network -> VodSiteError.NetworkUnavailable
            PlaybackError.Timeout -> VodSiteError.Timeout(VodRequestStage.MEDIA)
            PlaybackError.SourceParsing -> VodSiteError.ContractMismatch(VodRequestStage.MEDIA, "playlist")
            is PlaybackError.Unknown -> VodSiteError.ContractMismatch(VodRequestStage.MEDIA, "player")
        }
        val trigger = when (error) {
            is PlaybackError.HttpStatus, PlaybackError.Network ->
                VodPlaybackSwitchTrigger.UNRECOVERABLE_HTTP_OR_NETWORK
            PlaybackError.Timeout -> VodPlaybackSwitchTrigger.CONTINUOUS_LOAD_TIMEOUT
            PlaybackError.SourceParsing, is PlaybackError.Unknown ->
                VodPlaybackSwitchTrigger.PERSISTENT_PLAYER_FAILURE
        }
        val currentUrl = lineCandidates.getOrNull(activeLineIndex)?.url
        val decision = failoverController.onPlaybackError(
            VodPlaybackErrorContext(
                error = siteError,
                trigger = trigger,
                isSignedUrl = currentUrl?.contains('?') == true,
                alreadyRefetched = refetchGeneration > 0L,
                positionMs = positionProvider(),
                newDurationMs = durationProvider(),
                timelineEvidenceVerified = false,
                nowMs = clockMs(),
            ),
        )
        if (decision is VodFailoverDecision.RefetchedSameSource) {
            callbacks.onRefetchGeneration(decision.generation)
        }
    }

    fun onVideoSizeChanged(width: Int, height: Int) {
        failoverController.observeVideoSize(width, height)
    }

    fun onVideoInputFormatChanged(mimeType: String?, bitrate: Int) {
        failoverController.observeInputFormat(mimeType, bitrate)
    }

    fun onFirstFrameRendered() {
        cancelFirstFrameWatchdog()
        statsTracker.onFirstFrame()
        failoverController.observeTimeToFirstFrame((clockMs() - playStartedAtMs).coerceAtLeast(0L))
        syncLinesFromManager()
    }

    fun onPlayingChanged(isPlaying: Boolean, isBuffering: Boolean) {
        val total = statsTracker.onPlayingChanged(isPlaying, bufferingHint = isBuffering)
        failoverController.observePlayedDuration(total)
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
        syncLinesFromManager()
    }

    fun onEnded() {
        cancelFirstFrameWatchdog()
        flushPlayedDuration()
        failoverController.commitObservation(VodQualityOutcome.SUCCESS)
    }

    fun onHostStopped() {
        cancelFirstFrameWatchdog()
        flushPlayedDuration()
        saveProgress(positionProvider())
        statsTracker.onHostStopped()
    }

    fun flushPlayedDuration() {
        val total = statsTracker.flushPlayed()
        failoverController.observePlayedDuration(total)
    }

    private fun resolveEpisodeRefForIndex(index: Int, fallback: VodEpisodeRef): VodEpisodeRef {
        val idx = resolvedPlayableIndex ?: return fallback
        val resolution = failoverController.selectEpisodeCandidates(
            targetEpisode = VodEpisodeKey(seasonNumber, index + 1),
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
        // 多站反查候选已在 resolveMetadataCandidatesInBackground 中初始化进 failoverController，
        // 切源/换一条期间不得再次调用 beginPlayback 覆盖 sessionSkippedKeys。
        if (resolvedEpisodeCandidates.size > 1) return
        val stableProviderId = ref.providerId.trim().ifBlank { ref.siteKey }
        val stableSourceId = ref.sourceId.trim().ifBlank { "default" }
        val stableEpisodeId = ref.episodeId.trim().ifBlank { "s${seasonNumber}e${currentIndex + 1}" }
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
        failoverController.beginPlayback(
            candidates[activeIndex],
            candidates,
            durationProvider(),
        )
        val siteGeneration = VodHostWiring.generationTracker.beginRequest(ref.siteKey)
        val sessionKey = VodKeys.sessionKey(ref, candidates[activeIndex].providerId, VodHostWiring.policyStampFor(ref.siteKey))
        playerManager.configureVodOneShot(
            handoff = VodHostWiring.oneShotManifestHandoff,
            generation = siteGeneration,
            sessionKey = sessionKey,
        )
        VodHostWiring.prepareAutoSource(ref, candidates) { outcome ->
            if (outcome is VodPreparationOutcome.Success) {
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
        }
    }

    private fun readableSourceDisplayName(siteKey: String): String = when (siteKey.trim().lowercase()) {
        "ikanbot" -> "优选线路"
        "ncat22" -> "高速线路"
        "xingfan" -> "星帆线路"
        else -> "自动线路"
    }

    companion object {
        const val FIRST_FRAME_TIMEOUT_MS: Long = 15_000L
    }
}
