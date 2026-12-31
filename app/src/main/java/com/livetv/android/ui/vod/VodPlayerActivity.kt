package com.livetv.android.ui.vod

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.ui.AspectRatioFrameLayout
import com.livetv.android.LiveTvApplication
import com.livetv.android.R
import com.livetv.android.databinding.ActivityVodPlayerBinding
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.perf.PlaybackPerfRecorder
import com.livetv.android.domain.stream.SessionGenerationGate
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodPlaybackFailoverController
import com.livetv.android.domain.vod.VodFatalFailure
import com.livetv.android.domain.vod.VodPlaybackStatus
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.ui.VodBackAction
import com.livetv.android.domain.vod.ui.VodBackLayer
import com.livetv.android.domain.vod.ui.VodBackStackPolicy
import com.livetv.android.domain.vod.ui.VodBufferLoadKind
import com.livetv.android.domain.vod.ui.VodDrawerChunkPolicy
import com.livetv.android.domain.vod.ui.VodEndedAction
import com.livetv.android.domain.vod.ui.VodEndedPolicy
import com.livetv.android.domain.vod.ui.VodMultiSiteUiPolicy
import com.livetv.android.domain.vod.ui.VodPlaybackEvent
import com.livetv.android.domain.vod.ui.VodPlaybackUiReducer
import com.livetv.android.domain.vod.ui.VodPlaybackUiState
import com.livetv.android.domain.vod.ui.VodPlaybackViewState
import com.livetv.android.domain.vod.ui.VodRetryTextPolicy
import com.livetv.android.domain.vod.ui.VodStartupDiagnosticBuffer
import com.livetv.android.domain.vod.ui.VodHostLifecyclePolicy
import com.livetv.android.player.PlaybackError
import com.livetv.android.player.PlaybackState
import com.livetv.android.player.PlayerAction
import com.livetv.android.player.PlayerEvent
import com.livetv.android.player.PlayerManager
import com.livetv.android.player.PlayerManagerListener
import com.livetv.android.ui.mobile.ChromeMode
import com.livetv.android.ui.mobile.MobilePlayerChromeController
import com.livetv.android.ui.mobile.MobilePlayerChromePolicy
import com.livetv.android.ui.mobile.PlayerChromeCapabilities
import com.livetv.android.ui.player.VideoEnhanceUiText
import com.livetv.android.ui.shared.PlayerGestureCapabilities
import com.livetv.android.ui.shared.PlayerUiPreferences
import com.livetv.android.ui.shared.PlayerTouchGestureController
import com.livetv.android.ui.shared.playerloading.PlayerDiagnosticLogController
import com.livetv.android.ui.shared.playerloading.PlayerDiagnosticPlaybackState
import com.livetv.android.ui.shared.playerloading.PlayerLoadingRequest
import com.livetv.android.ui.shared.playerloading.PlayerLoadingState
import com.livetv.android.util.PlayerTouchGestureMath
import com.livetv.android.util.VideoEnhanceMode
import com.livetv.android.util.VideoEnhancePolicy
import com.livetv.android.util.VideoEnhanceRuntimeState
import com.livetv.android.util.VideoEnhanceRuntimeStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * L3 VOD 播放页（ui/vod，共享 [MobilePlayerChromeController] 的 [ChromeMode.VOD]）。
 *
 * 候选调度、纯自动故障转移、跨集无缝连播与「换一条」已抽离至 [VodPlaybackCoordinator]；
 * 本类仅承载窗口/手势、纯选集抽屉与只读来源/画质展示，不向用户暴露任何多源选择器或裸 ID。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class VodPlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVodPlayerBinding
    private lateinit var chrome: MobilePlayerChromeController
    private lateinit var work: VodWorkSummary
    private lateinit var ordered: List<VodEpisode>
    private lateinit var playerManager: PlayerManager
    private lateinit var coordinator: VodPlaybackCoordinator
    private lateinit var gestureController: PlayerTouchGestureController
    private var aspectMode = PlayerTouchGestureMath.AspectMode.FIT

    private val drawerAdapter: VodDrawerEpisodeAdapter by lazy {
        VodDrawerEpisodeAdapter { targetIndex ->
            if (targetIndex == currentIndex && state.view != VodPlaybackViewState.FATAL) {
                chrome.closeDrawer(restoreControls = false)
            } else {
                moveToEpisode(targetIndex)
            }
        }
    }

    private val sourceDrawerAdapter: VodDrawerSourceAdapter by lazy {
        VodDrawerSourceAdapter { item ->
            chrome.closeDrawer(restoreControls = false)
            if (!item.isCurrent) {
                coordinator.selectCandidate(item.candidateKey)
            }
        }
    }

    private var currentIndex: Int = 0
    private var selectedSegmentIndex: Int = 0
    private var activeDrawerTab: Int = TAB_EPISODES
    private var selectedSourceGroupLabel: String? = null
    private var latestSourceDrawerState: com.livetv.android.domain.vod.ui.VodSourceDrawerState =
        com.livetv.android.domain.vod.ui.VodSourceDrawerState()
    private var sessionGeneration: Long = 0L
    private var lastFatalFailure: VodFatalFailure? = null
    private var state: VodPlaybackUiState = VodPlaybackUiReducer.initial(0L)
    private var lastRenderedView: VodPlaybackViewState? = null
    private var progressJob: Job? = null
    /** 仅宿主处于前台（onStart~onStop 且非配置变更）时渲染与跑进度 tick。 */
    private var hostForeground: Boolean = false
    private var fullscreen = true
    private var playerPlaybackState: Int = Player.STATE_IDLE
    private var vodLogSink: com.livetv.android.domain.logging.LogSink = NoOpLogSink
    private var titleLogoUrl: String? = null
    private var videoEnhanceMode: VideoEnhanceMode = VideoEnhanceMode.OFF
    private var videoInfoVisible: Boolean = false
    private var pendingVideoEnhanceHud: Boolean = false
    private lateinit var logoLoader: VodPosterLoader
    private var logoAnalysisJob: Job? = null
    private val logoGenerationGate = SessionGenerationGate()
    private lateinit var diagnosticLogs: PlayerDiagnosticLogController
    private var attachedPlayer: ExoPlayer? = null
    private var hlsTelemetryReqId: Long = 0L
    private var hlsTelemetryStartMs: Long = 0L
    private var hlsManifestLogged: Boolean = false
    private var hlsFirstSegmentLogged: Boolean = false
    private var hlsDecoderInitLogged: Boolean = false
    private var hlsFirstFrameLogged: Boolean = false
    @UnstableApi
    private val analyticsListener = object : AnalyticsListener {
        override fun onLoadStarted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
            mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData,
        ) {
            diagnosticLogs.onLoadStarted(
                bufferLoadKind(mediaLoadData),
                loadEventInfo.loadTaskId,
            )
        }

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: androidx.media3.common.Format,
            decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
        ) {
            coordinator.onVideoInputFormatChanged(format.sampleMimeType, format.bitrate)
        }

        override fun onLoadCompleted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
            mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData,
        ) {
            diagnosticLogs.onLoadCompleted(
                bufferLoadKind(mediaLoadData),
                loadEventInfo.bytesLoaded,
                loadEventInfo.loadDurationMs,
                loadEventInfo.loadTaskId,
            )
            val reqId = hlsTelemetryReqId
            if (reqId <= 0L) return
            val elapsedMs = (SystemClock.elapsedRealtime() - hlsTelemetryStartMs).coerceAtLeast(0L)
            when (mediaLoadData.dataType) {
                C.DATA_TYPE_MANIFEST -> if (!hlsManifestLogged) {
                    hlsManifestLogged = true
                    vodLogSink.i(com.livetv.android.domain.logging.LogTag.VOD) {
                        "hls_manifest_loaded req=$reqId elapsedMs=$elapsedMs loadMs=${loadEventInfo.loadDurationMs}"
                    }
                }
                C.DATA_TYPE_MEDIA -> if (!hlsFirstSegmentLogged) {
                    hlsFirstSegmentLogged = true
                    vodLogSink.i(com.livetv.android.domain.logging.LogTag.VOD) {
                        "hls_first_segment_loaded req=$reqId elapsedMs=$elapsedMs loadMs=${loadEventInfo.loadDurationMs} bytes=${loadEventInfo.bytesLoaded}"
                    }
                }
            }
        }

        override fun onLoadCanceled(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
            mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData,
        ) {
            diagnosticLogs.onLoadCanceled(
                bufferLoadKind(mediaLoadData),
                loadEventInfo.loadTaskId,
            )
        }

        override fun onLoadError(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
            mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData,
            error: java.io.IOException,
            wasCanceled: Boolean,
        ) {
            if (wasCanceled) {
                diagnosticLogs.onLoadCanceled(
                    bufferLoadKind(mediaLoadData),
                    loadEventInfo.loadTaskId,
                )
                return
            }
            diagnosticLogs.onLoadError(
                bufferLoadKind(mediaLoadData),
                loadEventInfo.loadDurationMs,
                loadEventInfo.loadTaskId,
            )
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            diagnosticLogs.onDecoderInitialized(decoderName, initializationDurationMs)
            val reqId = hlsTelemetryReqId
            if (reqId <= 0L || hlsDecoderInitLogged) return
            hlsDecoderInitLogged = true
            val elapsedMs = (SystemClock.elapsedRealtime() - hlsTelemetryStartMs).coerceAtLeast(0L)
            vodLogSink.i(com.livetv.android.domain.logging.LogTag.VOD) {
                "hls_decoder_init req=$reqId elapsedMs=$elapsedMs initMs=$initializationDurationMs"
            }
        }

        override fun onRenderedFirstFrame(
            eventTime: AnalyticsListener.EventTime,
            output: Any,
            renderTimeMs: Long,
        ) {
            val reqId = hlsTelemetryReqId
            if (reqId <= 0L || hlsFirstFrameLogged) return
            hlsFirstFrameLogged = true
            val elapsedMs = (SystemClock.elapsedRealtime() - hlsTelemetryStartMs).coerceAtLeast(0L)
            vodLogSink.i(com.livetv.android.domain.logging.LogTag.VOD) {
                "hls_first_frame req=$reqId elapsedMs=$elapsedMs"
            }
        }

        // TTFB 不使用 onLoadCompleted 的 loadDurationMs：真实首字节由 TransferListener 接入，当前保留 ttfbMs = null。
    }

    private val exoPlayerListener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
            coordinator.onVideoSizeChanged(videoSize.width, videoSize.height)
        }

        override fun onRenderedFirstFrame() {
            diagnosticLogs.onFirstFrameRendered()
            coordinator.onFirstFrameRendered(sessionGeneration)
            dispatch(VodPlaybackEvent.FirstFrame(sessionGeneration))
            syncHeaderAndTransport()
            chrome.markPlaybackReady()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val buffering = playerPlaybackState == Player.STATE_BUFFERING ||
                (binding.vodPlayerView.player as? ExoPlayer)?.playbackState == Player.STATE_BUFFERING
            coordinator.onPlayingChanged(isPlaying, buffering, sessionGeneration)
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                coordinator.onSeekCompleted()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            playerPlaybackState = playbackState
            when (playbackState) {
                Player.STATE_ENDED -> {
                    coordinator.onEnded()
                    dispatch(VodPlaybackEvent.Ended(sessionGeneration))
                }
                Player.STATE_BUFFERING -> {
                    diagnosticLogs.onPlaybackStateChanged(PlayerDiagnosticPlaybackState.BUFFERING)
                    coordinator.onBuffering()
                    dispatch(VodPlaybackEvent.Buffering(sessionGeneration))
                }
                Player.STATE_READY -> {
                    diagnosticLogs.onPlaybackStateChanged(PlayerDiagnosticPlaybackState.READY)
                    coordinator.onReady()
                    dispatch(VodPlaybackEvent.Ready(sessionGeneration))
                }
                else -> Unit
            }
        }
    }

    private val managerListener = object : PlayerManagerListener {
        override fun onStateChanged(state: com.livetv.android.player.NativePlayerUiState) {
            coordinator.syncLinesFromManager()
            if (videoEnhanceMode != state.videoEnhanceMode) {
                videoEnhanceMode = state.videoEnhanceMode
            }
            val runtime = playerManager.getVideoInfoSnapshot()?.enhanceRuntime
            if (pendingVideoEnhanceHud && runtime != null &&
                runtime.status != VideoEnhanceRuntimeStatus.INITIALIZING
            ) {
                pendingVideoEnhanceHud = false
                updateVideoEnhanceUi(showHud = true)
            } else {
                updateVideoEnhanceUi(showHud = false)
            }
            refreshVideoInfoOverlay()
            when (val playback = state.playbackState) {
                is PlaybackState.Loading, PlaybackState.Idle -> Unit
                PlaybackState.Buffering -> dispatch(VodPlaybackEvent.Buffering(sessionGeneration))
                PlaybackState.Playing, PlaybackState.Paused -> {
                    dispatch(VodPlaybackEvent.Ready(sessionGeneration))
                    chrome.updatePlayPause(isPaused = !state.isPlaying)
                    chrome.setPlaying(state.isPlaying)
                }
                is PlaybackState.Error -> {
                    val handled = coordinator.handlePlaybackError(
                        error = playback.error,
                        fatal = playback.fatal,
                        generation = sessionGeneration,
                    )
                    if (playback.fatal && !handled) {
                        dispatch(
                            VodPlaybackEvent.Fatal(
                                sessionGeneration,
                                toStreamResolveError(playback.error),
                            ),
                        )
                    }
                }
            }
        }

        override fun onEvent(event: PlayerEvent) {
            if (event is PlayerEvent.Retrying) {
                dispatch(VodPlaybackEvent.Retrying(sessionGeneration))
            }
        }
    }

    private var navToken: Long = -1L
    private var upNextAutoAdvanceCancelled: Boolean = false
    private var upNextEntryDismissed: Boolean = false
    private var lastUpNextState: com.livetv.android.domain.vod.ui.VodUpNextState =
        com.livetv.android.domain.vod.ui.VodUpNextState(com.livetv.android.domain.vod.ui.VodUpNextPhase.HIDDEN)
    private var upNextAutoAdvanceTriggered: Boolean = false
    private var upNextCardShown: Boolean = false
    private var initialPlaybackPositionMs: Long? = null

    @UnstableApi
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        navToken = intent.getLongExtra(EXTRA_NAV_TOKEN, -1L)
        val navContext = VodNavigationHolder.peekPlayer(navToken)
            ?: run {
                finish()
                return
            }
        work = navContext.work
        ordered = navContext.ordered
        titleLogoUrl = navContext.titleLogoUrl
        logoLoader = VodPosterLoader()
        val selectedRef = navContext.selectedRef
        initialPlaybackPositionMs = navContext.startPositionMs
        currentIndex = if (selectedRef != null) {
            ordered.indexOfFirst { it.ref == selectedRef }.coerceAtLeast(0)
        } else {
            0
        }

        if (savedInstanceState == null) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        binding = ActivityVodPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // 冷启动直接进播放页也提前在后台预热媒体缓存，主线程装配只做无锁就绪探测。
        window.decorView.post { com.livetv.android.media.VodMediaCache.warmUpAsync(this) }
        diagnosticLogs = PlayerDiagnosticLogController(
            target = binding.universalLoadingOverlay,
            startupBuffer = VodStartupDiagnosticBuffer(),
            scheduler = com.livetv.android.ui.shared.playerloading.AndroidPlayerLoadingScheduler(),
            speedBytesPerSecProvider = { playerManager.currentVodSpeedBytesPerSec() },
        )
        fullscreen = savedInstanceState == null ||
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        applySystemBars(fullscreen)

        chrome = MobilePlayerChromeController(
            binding = binding.vodChrome,
            capabilities = PlayerChromeCapabilities.VOD,
            callbacks = object : MobilePlayerChromeController.Callbacks {
                override fun onAction(action: PlayerAction) {
                    when (action) {
                        PlayerAction.PlayPause -> playerManager.togglePlayPause()
                        PlayerAction.Reload -> {
                            if (coordinator.hasTerminalFailure()) {
                                coordinator.retryCurrentFromFatalError()
                            } else {
                                playCurrent()
                            }
                        }
                        is PlayerAction.SetVideoEnhance -> applyVodVideoEnhanceMode(action.mode)
                        else -> Unit
                    }
                }

                override fun onBack() = handleBack()
                override fun onRotate() = toggleFullscreen()
                override fun onEnterPip() = Unit
                override fun onCycleAspect() = cycleAspectMode()
                override fun onToggleVideoInfo() {
                    videoInfoVisible = !videoInfoVisible
                    PlayerUiPreferences.setVideoInfoVisible(this@VodPlayerActivity, videoInfoVisible)
                    refreshVideoInfoOverlay()
                }
            },
            mode = ChromeMode.VOD,
            vodCallbacks = object : MobilePlayerChromeController.VodCallbacks {
                override fun onNextEpisode() {
                    if (VodDrawerChunkPolicy.shouldShowNextEpisode(ordered.size, currentIndex)) {
                        moveToEpisode(currentIndex + 1)
                    }
                }

                override fun onSeekTo(positionMs: Long) {
                    val clamped = VodPlaybackUiReducer.clampSeek(positionMs, state.durationMs) ?: return
                    diagnosticLogs.onSeekCommitted()
                    coordinator.onSeekStarted()
                    (binding.vodPlayerView.player as? ExoPlayer)?.seekTo(clamped)
                }

                override fun onPrepareDrawer(requestedTabIndex: Int?) {
                    val targetTab = when {
                        ordered.size <= 1 -> TAB_LINES
                        requestedTabIndex == TAB_LINES -> TAB_LINES
                        else -> TAB_EPISODES
                    }
                    activeDrawerTab = targetTab
                    if (targetTab == TAB_LINES) {
                        latestSourceDrawerState = coordinator.sourceDrawerState()
                        renderSourceDrawer(resetGroupFilter = true)
                    } else {
                        renderEpisodeDrawer(resetToActiveChunk = true)
                    }
                }

                override fun onSelectDrawerPrimaryTab(tabIndex: Int) {
                    if (tabIndex == TAB_EPISODES && ordered.size <= 1) return
                    val normalized = if (tabIndex == TAB_LINES) TAB_LINES else TAB_EPISODES
                    if (activeDrawerTab == normalized) return
                    activeDrawerTab = normalized
                    if (normalized == TAB_LINES) {
                        latestSourceDrawerState = coordinator.sourceDrawerState()
                        renderSourceDrawer(resetGroupFilter = true)
                    } else {
                        renderEpisodeDrawer(resetToActiveChunk = true)
                    }
                }

                override fun onSelectEpisodeSegment(segmentIndex: Int) {
                    if (activeDrawerTab == TAB_LINES) {
                        val labels = com.livetv.android.domain.vod.ui.VodSourceDrawerPolicy
                            .filterSegmentLabels(latestSourceDrawerState.items)
                        selectedSourceGroupLabel = labels.getOrNull(segmentIndex)
                        renderSourceDrawer(resetGroupFilter = false)
                    } else {
                        selectedSegmentIndex = segmentIndex
                        renderEpisodeDrawer(resetToActiveChunk = false)
                    }
                }

                override fun onSkipCurrentLine() {
                    chrome.openVodDrawerOnTab(TAB_LINES)
                }
            },
        )
        chrome.setVodDrawerAdapter(drawerAdapter)
        chrome.setVodModeLabel(getString(R.string.player_vod_skip_line))
        applyWindowInsets()

        val logSink = (application as? LiveTvApplication)?.logSink ?: NoOpLogSink
        vodLogSink = logSink
        playerManager = PlayerManager(
            context = applicationContext,
            logSink = logSink,
            perfRecorder = PlaybackPerfRecorder(
                clockMs = { SystemClock.elapsedRealtime() },
                logSink = logSink,
            ),
            loadControl = PlayerManager.createVodLoadControl(),
        )
        playerManager.listener = managerListener
        playerManager.onVodStartupEvent = { event -> handleStartupEvent(event) }

        coordinator = VodPlaybackCoordinator(
            context = applicationContext,
            work = work,
            ordered = ordered,
            seasonNumber = navContext.seasonNumber,
            seasonAirYear = navContext.seasonAirYear,
            seasonTitle = navContext.seasonTitle,
            verifiedAliases = navContext.verifiedAliases,
            playableIndex = null,
            playerManager = playerManager,
            positionProvider = {
                (binding.vodPlayerView.player as? ExoPlayer)?.currentPosition?.coerceAtLeast(0L) ?: 0L
            },
            durationProvider = {
                (binding.vodPlayerView.player as? ExoPlayer)?.duration
                    ?.takeIf { it != C.TIME_UNSET && it > 0L }
            },
            offlineProvider = ::isNetworkOffline,
            callbacks = object : VodPlaybackCoordinator.Callbacks {
                override fun onStatusChanged(status: VodPlaybackStatus) = applyPlaybackStatus(status)
                override fun onFatalError(reason: String, failure: VodFatalFailure) {
                    runOnUiThread {
                        diagnosticLogs.onPlaybackFailed()
                        lastFatalFailure = failure
                        dispatch(
                            VodPlaybackEvent.Fatal(
                                sessionGeneration,
                                failure.error,
                            ),
                        )
                        diagnosticLogs.clearNow()
                        binding.universalLoadingOverlay.clear()
                        binding.vodBufferCapsule.visibility = View.GONE
                        chrome.showError(fatalMessage(failure), showRetry = true)
                    }
                }

                override fun onEpisodeStarted(index: Int, episode: VodEpisode) {
                    currentIndex = index
                    hlsTelemetryReqId += 1L
                    hlsTelemetryStartMs = SystemClock.elapsedRealtime()
                    hlsManifestLogged = false
                    hlsFirstSegmentLogged = false
                    hlsDecoderInitLogged = false
                    hlsFirstFrameLogged = false
                    syncHeaderAndTransport()
                }

                override fun onPlaybackSessionStarted(generation: Long) {
                    resetPlaybackSession(generation)
                }

                override fun onStartupEvent(event: com.livetv.android.domain.vod.ui.VodStartupEvent) {
                    handleStartupEvent(event)
                }

                override fun onSourceCandidatesChanged(
                    state: com.livetv.android.domain.vod.ui.VodSourceDrawerState,
                ) {
                    runOnUiThread {
                        latestSourceDrawerState = state
                        if (activeDrawerTab == TAB_LINES && ::chrome.isInitialized) {
                            renderSourceDrawer(resetGroupFilter = false)
                        }
                    }
                }
            },
            logSink = logSink,
            clickAtMs = navContext.clickAtMs.takeIf { it > 0L },
        )

        videoEnhanceMode = PlayerUiPreferences.getVodVideoEnhanceMode(this)
        videoInfoVisible = PlayerUiPreferences.isVideoInfoVisible(this)
        playerManager.setVideoEnhanceMode(videoEnhanceMode)
        binding.vodPlayerView.player = null
        playerManager.onPlayerChanged = { exo ->
            attachedPlayer?.removeListener(exoPlayerListener)
            attachedPlayer?.removeAnalyticsListener(analyticsListener)
            attachedPlayer = exo
            binding.vodPlayerView.player = exo
            exo?.addListener(exoPlayerListener)
            exo?.addAnalyticsListener(analyticsListener)
        }
        playerManager.start(null)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = handleBack()
            },
        )

        bindEndedActions()
        bindGestures()
        bindTitleLogo()
        coordinator.onPlayerPageShown()
        playCurrent()
        updateVideoEnhanceUi(showHud = false)
        refreshVideoInfoOverlay()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        fullscreen = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        applySystemBars(fullscreen)
        ViewCompat.requestApplyInsets(binding.vodPlayerRoot)
        chrome.onConfigurationChangedForEpgGuide()
        if (::playerManager.isInitialized && videoEnhanceMode != VideoEnhanceMode.OFF) {
            // 旋屏后显示尺寸可能变化，重新按当前档位与新的显示封顶构造效果。
            playerManager.setVideoEnhanceMode(videoEnhanceMode)
        }
        if (::playerManager.isInitialized) {
            updateVideoEnhanceUi(showHud = false)
            refreshVideoInfoOverlay()
        }
    }

    private val cacheRangeProjector = com.livetv.android.media.VodCachedRangeProjector()
    private val dpadSeekPolicy = com.livetv.android.ui.shared.VodDpadSeekPolicy()
    private val cacheProjectionExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var lastCacheProjectionAtMs: Long = 0L
    private val cacheProjectionPending = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (handleVodDpadSeekKeyEvent(event)) return true
        return super.dispatchKeyEvent(event)
    }

    private fun handleVodDpadSeekKeyEvent(event: android.view.KeyEvent): Boolean {
        if (!::chrome.isInitialized || !::playerManager.isInitialized) return false
        if (chrome.isScreenLocked || chrome.isDrawerOpen || chrome.isMorePanelOpen ||
            state.view == VodPlaybackViewState.ENDED || state.view == VodPlaybackViewState.FATAL
        ) {
            return false
        }
        val keyCode = event.keyCode
        if (keyCode == android.view.KeyEvent.KEYCODE_BACK &&
            dpadSeekPolicy.state is com.livetv.android.ui.shared.VodDpadSeekPolicy.State.Previewing
        ) {
            if (event.action == android.view.KeyEvent.ACTION_UP) {
                val action = dpadSeekPolicy.onCancel()
                if (action is com.livetv.android.ui.shared.VodDpadSeekPolicy.Action.Cancel) {
                    chrome.finishGestureSeek(null)
                }
            }
            return true
        }
        val direction = when (keyCode) {
            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> -1
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> 1
            else -> return false
        }
        val focused = currentFocus
        val controlsVisible = chrome.isBottomControlsVisible()
        val focusOnSeekOrRoot = focused == null ||
            focused === binding.vodChrome.chromeVodSeekBar ||
            focused === binding.vodPlayerRoot ||
            focused === binding.vodPlayerView
        if (controlsVisible && !focusOnSeekOrRoot &&
            dpadSeekPolicy.state !is com.livetv.android.ui.shared.VodDpadSeekPolicy.State.Previewing
        ) {
            return false
        }
        val durationMs = state.durationMs
            ?: (binding.vodPlayerView.player as? ExoPlayer)?.duration
                ?.takeIf { it != C.TIME_UNSET && it > 0L }
            ?: return false
        val currentPosMs = (binding.vodPlayerView.player as? ExoPlayer)?.currentPosition?.coerceAtLeast(0L)
            ?: state.positionMs ?: 0L
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val action = when (event.action) {
            android.view.KeyEvent.ACTION_DOWN -> dpadSeekPolicy.onDpadDown(
                direction = direction,
                repeatCount = event.repeatCount,
                nowMs = nowMs,
                currentPositionMs = currentPosMs,
                durationMs = durationMs,
            )
            android.view.KeyEvent.ACTION_UP -> dpadSeekPolicy.onDpadUp(direction = direction, nowMs = nowMs)
            else -> com.livetv.android.ui.shared.VodDpadSeekPolicy.Action.None
        }
        when (action) {
            is com.livetv.android.ui.shared.VodDpadSeekPolicy.Action.Preview -> {
                chrome.previewDpadSeek(action.originMs, action.targetMs, durationMs)
                triggerDiskCacheProjectionIfVisible(force = true)
            }
            is com.livetv.android.ui.shared.VodDpadSeekPolicy.Action.Commit -> {
                val clamped = VodPlaybackUiReducer.clampSeek(action.targetMs, durationMs)
                chrome.finishGestureSeek(clamped)
                if (clamped != null) {
                    diagnosticLogs.onSeekCommitted()
                    coordinator.onSeekStarted()
                    (binding.vodPlayerView.player as? ExoPlayer)?.seekTo(clamped)
                    triggerDiskCacheProjectionIfVisible(force = true)
                }
            }
            is com.livetv.android.ui.shared.VodDpadSeekPolicy.Action.Cancel -> {
                chrome.finishGestureSeek(null)
            }
            com.livetv.android.ui.shared.VodDpadSeekPolicy.Action.None -> Unit
        }
        return true
    }

    private fun triggerDiskCacheProjectionIfVisible(force: Boolean = false) {
        if (!::chrome.isInitialized || !::playerManager.isInitialized) return
        if (!chrome.isVodSeekRailVisible()) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && now - lastCacheProjectionAtMs < 2_000L) return
        if (!cacheProjectionPending.compareAndSet(false, true)) return
        lastCacheProjectionAtMs = now
        val snapshot = playerManager.snapshotVodCacheProjection()
        if (snapshot == null) {
            cacheProjectionPending.set(false)
            chrome.setVodDiskCachedRanges(FloatArray(0))
            return
        }
        val mediaCache = com.livetv.android.media.VodMediaCache.getInstance(applicationContext)
        cacheProjectionExecutor.execute {
            val ranges = try {
                cacheRangeProjector.project(snapshot, mediaCache)
            } catch (_: Throwable) {
                FloatArray(0)
            } finally {
                cacheProjectionPending.set(false)
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed && ::chrome.isInitialized) {
                    chrome.setVodDiskCachedRanges(ranges)
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applySystemBars(fullscreen)
        } else {
            if (::gestureController.isInitialized) gestureController.release()
            if (dpadSeekPolicy.onCancel() is com.livetv.android.ui.shared.VodDpadSeekPolicy.Action.Cancel) {
                if (::chrome.isInitialized) chrome.finishGestureSeek(null)
            }
        }
    }

    private fun applySystemBars(landscapeFullscreen: Boolean) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowCompat.getInsetsController(window, binding.root)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (landscapeFullscreen) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.vodPlayerRoot) { _, insets ->
            chrome.applyCutoutInsets(insets)
            if (::gestureController.isInitialized) {
                gestureController.updateWindowInsets(insets)
            }
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val density = resources.displayMetrics.density
            val compactHorizontal = (16f * density).toInt()
            val compactBottomBarTopMargin = (-10f * density).toInt()
            binding.universalLoadingOverlay.setSafeAreaInsets(
                safe.left,
                safe.bottom,
            )

            binding.vodChrome.chromeTopBar.setPaddingRelative(
                compactHorizontal,
                binding.vodChrome.chromeTopBar.paddingTop,
                compactHorizontal,
                binding.vodChrome.chromeTopBar.paddingBottom,
            )
            binding.vodChrome.chromeVodSeekPanel.setPaddingRelative(
                compactHorizontal,
                0,
                compactHorizontal,
                0,
            )
            (binding.vodChrome.chromeBottomBar.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { lp ->
                if (lp.topMargin != compactBottomBarTopMargin) {
                    lp.topMargin = compactBottomBarTopMargin
                    binding.vodChrome.chromeBottomBar.layoutParams = lp
                }
            }
            (binding.vodUpNextCard.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { lp ->
                if (lp.marginStart != compactHorizontal) {
                    lp.marginStart = compactHorizontal
                    binding.vodUpNextCard.layoutParams = lp
                }
            }
            insets
        }
        ViewCompat.requestApplyInsets(binding.vodPlayerRoot)
    }

    private var lastUpNextTranslationY: Float = 0f
    private var isGestureSeeking: Boolean = false

    private fun bindEndedActions() {
        chrome.onVodScrubbingChanged = { renderUpNextCard() }
        binding.vodUpNextCard.setOnClickListener {
            advanceToNextEpisodeViaStandardEntry()
        }
        binding.vodUpNextDismiss.setOnClickListener {
            if (lastUpNextState.phase == com.livetv.android.domain.vod.ui.VodUpNextPhase.COUNTDOWN) {
                upNextAutoAdvanceCancelled = true
            } else {
                upNextAutoAdvanceCancelled = true
                upNextEntryDismissed = true
            }
            renderUpNextCard()
        }
        binding.vodReplay.setOnClickListener {
            resetUpNextState()
            playCurrent()
        }
        binding.vodBackToDetail.setOnClickListener { finish() }
    }

    private fun resetUpNextState() {
        upNextAutoAdvanceCancelled = false
        upNextEntryDismissed = false
        lastUpNextState = com.livetv.android.domain.vod.ui.VodUpNextState(
            com.livetv.android.domain.vod.ui.VodUpNextPhase.HIDDEN,
        )
        upNextAutoAdvanceTriggered = false
        upNextCardShown = false
        lastUpNextTranslationY = 0f
        isGestureSeeking = false
        if (::binding.isInitialized) {
            binding.vodUpNextCard.animate().setListener(null).cancel()
            binding.vodUpNextCard.visibility = View.GONE
            binding.vodUpNextCard.alpha = 0f
            binding.vodUpNextCard.translationY = 0f
            binding.vodUpNextProgress.visibility = View.GONE
            binding.vodUpNextProgress.progress = 0
        }
    }

    private fun advanceToNextEpisodeViaStandardEntry() {
        if (currentIndex + 1 !in ordered.indices) return
        resetUpNextState()
        moveToEpisode(currentIndex + 1)
    }

    private fun bindGestures() {
        gestureController = PlayerTouchGestureController(
            context = this,
            window = window,
            capabilities = PlayerGestureCapabilities.VOD,
            callbacks = object : PlayerTouchGestureController.Callbacks {
                override fun isLocked(): Boolean = chrome.isScreenLocked

                override fun isOverlayBlocking(): Boolean =
                    chrome.isDrawerOpen || chrome.isMorePanelOpen ||
                        state.view == VodPlaybackViewState.ENDED ||
                        state.view == VodPlaybackViewState.FATAL

                override fun currentPositionMs(): Long =
                    (binding.vodPlayerView.player as? ExoPlayer)?.currentPosition?.coerceAtLeast(0L)
                        ?: state.positionMs ?: 0L

                override fun durationMs(): Long? =
                    state.durationMs
                        ?: (binding.vodPlayerView.player as? ExoPlayer)?.duration
                            ?.takeIf { it != C.TIME_UNSET && it > 0L }

                override fun currentSpeed(): Float =
                    (binding.vodPlayerView.player as? ExoPlayer)?.playbackParameters?.speed ?: 1.0f

                override fun onToggleControls() = chrome.toggleControls()

                override fun onToggleLockHint() = chrome.onSingleTapWhileLocked()

                override fun onLockedDragIntercepted() = chrome.onLockedDragIntercepted()

                override fun onTogglePlayPause() {
                    playerManager.togglePlayPause()
                    binding.vodPlayerView.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                }

                override fun onBrightnessChanged(percent: Int) {
                    chrome.showHudMeter(MobilePlayerChromeController.HudIcon.BRIGHTNESS, percent)
                }

                override fun onVolumeChanged(percent: Int) {
                    chrome.showHudMeter(MobilePlayerChromeController.HudIcon.VOLUME, percent)
                }

                override fun onVerticalAdjustmentStarted() {
                    chrome.hideControls()
                }

                override fun onDragEnded() = chrome.hideHudDelayed(MobilePlayerChromePolicy.HUD_METER_FADE_DELAY_MS)

                override fun onSeekPreview(
                    targetPositionMs: Long,
                    durationMs: Long,
                    deltaMs: Long,
                    formattedLabel: String,
                ) {
                    isGestureSeeking = true
                    chrome.previewGestureSeek(targetPositionMs, durationMs)
                    renderUpNextCard()
                }

                override fun onSeekCommitted(targetPositionMs: Long) {
                    isGestureSeeking = false
                    val clamped = VodPlaybackUiReducer.clampSeek(targetPositionMs, durationMs())
                    chrome.finishGestureSeek(clamped)
                    if (clamped != null) {
                        diagnosticLogs.onSeekStarted(clamped)
                        coordinator.onSeekStarted()
                        (binding.vodPlayerView.player as? ExoPlayer)?.seekTo(clamped)
                    }
                    renderUpNextCard()
                }

                override fun onSeekCancelled() {
                    isGestureSeeking = false
                    chrome.finishGestureSeek(null)
                    renderUpNextCard()
                }

                override fun onSpeedStarted(speed: Float) {
                    (binding.vodPlayerView.player as? ExoPlayer)?.setPlaybackSpeed(speed)
                    chrome.showSpeedCapsule(getString(R.string.player_gesture_speed_active))
                    binding.vodPlayerView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                }

                override fun onSpeedEnded(restoreSpeed: Float) {
                    (binding.vodPlayerView.player as? ExoPlayer)?.setPlaybackSpeed(restoreSpeed)
                    chrome.hideSpeedCapsule()
                }
            },
        )
        gestureController.attachTo(binding.vodPlayerView)
    }

    @UnstableApi
    private fun cycleAspectMode() {
        aspectMode = aspectMode.next()
        val (resizeMode, labelRes) = when (aspectMode) {
            PlayerTouchGestureMath.AspectMode.FIT ->
                AspectRatioFrameLayout.RESIZE_MODE_FIT to R.string.player_touch_aspect_fit
            PlayerTouchGestureMath.AspectMode.FILL ->
                AspectRatioFrameLayout.RESIZE_MODE_FILL to R.string.player_touch_aspect_fill
            PlayerTouchGestureMath.AspectMode.ZOOM ->
                AspectRatioFrameLayout.RESIZE_MODE_ZOOM to R.string.player_touch_aspect_zoom
        }
        binding.vodPlayerView.resizeMode = resizeMode
        val label = getString(labelRes)
        chrome.updateAspectLabel(label)
        chrome.showHudText(label)
    }

    private fun isNetworkOffline(): Boolean = runCatching {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
        val network = manager.activeNetwork ?: return@runCatching true
        val capabilities = manager.getNetworkCapabilities(network) ?: return@runCatching true
        !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(false)

    private fun playCurrent() {
        if (currentIndex !in ordered.indices) return
        val resumePositionMs = initialPlaybackPositionMs
        initialPlaybackPositionMs = null
        if (resumePositionMs == null) {
            coordinator.startEpisode(currentIndex)
        } else {
            coordinator.startEpisode(currentIndex, resumePositionMs)
        }
        syncHeaderAndTransport()
        chrome.showControls(animate = false)
        render()
    }

    private fun applyVodVideoEnhanceMode(mode: VideoEnhanceMode) {
        videoEnhanceMode = mode
        PlayerUiPreferences.setVodVideoEnhanceMode(this, mode)
        playerManager.setVideoEnhanceMode(mode)
        val runtime = playerManager.getVideoInfoSnapshot()?.enhanceRuntime
        pendingVideoEnhanceHud = mode != VideoEnhanceMode.OFF &&
            (runtime == null || runtime.status == VideoEnhanceRuntimeStatus.INITIALIZING)
        updateVideoEnhanceUi(showHud = true)
        refreshVideoInfoOverlay()
    }

    private fun updateVideoEnhanceUi(showHud: Boolean) {
        if (!::playerManager.isInitialized || !::chrome.isInitialized) return
        val label = getString(VideoEnhanceUiText.modeLabelRes(videoEnhanceMode))
        chrome.updateEnhanceLabel(label, videoEnhanceMode)
        if (!showHud) return
        val runtime = playerManager.getVideoInfoSnapshot()?.enhanceRuntime
            ?: if (videoEnhanceMode == VideoEnhanceMode.OFF) {
                VideoEnhanceRuntimeState.OFF
            } else {
                VideoEnhanceRuntimeState.INITIALIZING
            }
        chrome.showHudText(VideoEnhanceUiText.switchHudText(this, videoEnhanceMode, runtime))
    }

    private fun refreshVideoInfoOverlay() {
        if (!::playerManager.isInitialized || !::chrome.isInitialized) return
        if (!videoInfoVisible) {
            chrome.updateVideoInfoOverlay(visible = false, text = null)
            return
        }
        val snap = playerManager.getVideoInfoSnapshot()
        if (snap == null || snap.inputWidth <= 0 || snap.inputHeight <= 0) {
            chrome.updateVideoInfoOverlay(visible = true, text = null)
            return
        }
        val runtime = snap.enhanceRuntime
        val status = VideoEnhanceUiText.statusText(this, snap.enhanceMode, runtime)
        val resLine = if (runtime.isActive && runtime.hasDimensions) {
            "${runtime.inputWidth}×${runtime.inputHeight} → " +
                "${runtime.outputWidth}×${runtime.outputHeight} (${runtime.scale}x)"
        } else {
            "${snap.inputWidth}×${snap.inputHeight}"
        }
        val vMime = buildString {
            append(snap.codecMime ?: "unknown")
            if (!snap.videoCodecs.isNullOrBlank()) {
                append(";codecs=\"").append(snap.videoCodecs).append('"')
            }
        }
        val aMime = buildString {
            append(snap.audioMime ?: "none")
            if (!snap.audioCodecs.isNullOrBlank()) {
                append(";codecs=\"").append(snap.audioCodecs).append('"')
            }
        }
        val codecPart = VideoEnhancePolicy.formatCodecLabel(snap.codecMime)
        val vBitrate = if (snap.bitrateBps > 0) "${snap.bitrateBps / 1000} Kbps" else "--"
        val aBitrate = if (snap.audioBitrateBps > 0) "${snap.audioBitrateBps / 1000} Kbps" else "--"
        val totalFrames = snap.renderedFrames + snap.droppedFrames
        val bufSec = String.format(Locale.US, "%.1fs", snap.bufferedMs / 1000.0)
        val infoText = buildString {
            appendLine("Mime Type: $vMime, $aMime")
            appendLine("Player: Media3 ExoPlayer (${snap.streamType})")
            appendLine("Resolution: $resLine")
            appendLine("Video DataRate: $vBitrate [$codecPart]")
            appendLine("Audio DataRate: $aBitrate")
            appendLine("Buffer / Dropped: $bufSec · ${snap.droppedFrames} / $totalFrames")
            appendLine("Video Host: ${snap.streamHost ?: "--"}")
            append("Super Res: $status")
        }
        chrome.updateVideoInfoOverlay(visible = true, text = infoText)
    }

    private fun resetPlaybackSession(generation: Long) {
        playerPlaybackState = Player.STATE_IDLE
        sessionGeneration = generation
        lastFatalFailure = null
        diagnosticLogs.onSessionReset(generation)
        state = VodPlaybackUiReducer.initial(generation)
        lastRenderedView = null
        chrome.hideError()
        chrome.setSecondaryInfoLabel(null)
        chrome.setVodProgress(positionMs = null, durationMs = null)
        dispatch(VodPlaybackEvent.LoadStarted(generation))
    }

    /** 弹窗文案统一来自 strings.xml：主因为归一后的真实故障，次要文案仅在无备选自动换源时追加。 */
    private fun fatalMessage(failure: VodFatalFailure): String {
        val primary = getString(primaryErrorRes(failure.error, failure.causeClass))
        return if (failure.noAlternative) {
            primary + "\n" + getString(R.string.vod_error_no_alternative)
        } else {
            primary
        }
    }

    private fun fatalMessageFromError(error: StreamResolveError?): String {
        val failure = lastFatalFailure
        return if (failure != null && failure.error == error) {
            fatalMessage(failure)
        } else {
            getString(primaryErrorRes(error, null))
        }
    }

    private fun primaryErrorRes(error: StreamResolveError?, causeClass: String?): Int =
        when (causeClass) {
            "media_timeout", "timeout" -> R.string.vod_error_reason_timeout
            "network_timeout" -> R.string.vod_error_reason_network_timeout
            else -> when (error) {
                StreamResolveError.HTTP_FORBIDDEN -> R.string.vod_error_reason_forbidden
                StreamResolveError.HTTP_NOT_FOUND -> R.string.vod_error_reason_not_found
                StreamResolveError.HTTP_RATE_LIMITED -> R.string.vod_error_reason_rate_limited
                StreamResolveError.PARSE_ERROR -> R.string.vod_error_reason_parse
                StreamResolveError.AUTH_UNAVAILABLE -> R.string.vod_error_reason_auth
                StreamResolveError.UNSUPPORTED_SOURCE -> R.string.vod_error_reason_unsupported
                StreamResolveError.NO_PLAYABLE_SOURCE -> R.string.vod_error_reason_no_playable_source
                StreamResolveError.NETWORK_ERROR, null -> R.string.vod_error_reason_network
            }
        }

    private fun syncHeaderAndTransport() {
        // 顶栏作品/季/集保持稳定，故障切换期间不闪烁。
        chrome.setTitle(work.title)
        val episodeTitle = ordered.getOrNull(currentIndex)?.title
        val capsuleLabel = VodDrawerChunkPolicy.formatTopCapsuleLabel(
            episodeTitle = episodeTitle,
            episodeCount = ordered.size,
            episodeNumber = (currentIndex + 1).takeIf { currentIndex >= 0 },
        )
        chrome.setVodDrawerEntry(capsuleLabel != null, capsuleLabel.orEmpty())

        val errorActionVisible = ordered.size > 1
        chrome.setVodErrorSecondaryAction(
            visible = errorActionVisible,
            label = if (errorActionVisible) getString(R.string.vod_action_episodes) else null,
            openTabIndex = TAB_EPISODES,
        )
        chrome.setVodNextEpisodeVisible(
            VodDrawerChunkPolicy.shouldShowNextEpisode(ordered.size, currentIndex),
        )
        chrome.setVodModeLabel(getString(R.string.player_vod_skip_line))
    }

    private fun applyPlaybackStatus(status: VodPlaybackStatus) {
        runOnUiThread {
            val quality = status.qualityLabel
                ?.takeIf { it.isNotBlank() && it != VodPlaybackFailoverController.QUALITY_LABEL_AUTO }
            val readonlySummary = com.livetv.android.domain.vod.ui.VodPlayerSubtitleFormatter.format(
                resolutionLabel = quality,
                siteDisplayName = null,
                rawLineLabel = status.currentSourceDisplayName,
            )
            chrome.setSecondaryInfoLabel(readonlySummary)
            chrome.setVodModeLabel(getString(R.string.player_vod_skip_line))
            status.notice?.let {
                chrome.showHudText(it)
                binding.root.post { coordinator.clearNotice() }
            }
        }
    }

    private fun renderEpisodeDrawer(resetToActiveChunk: Boolean) {
        chrome.setVodDrawerAdapter(drawerAdapter)
        chrome.setVodDrawerPrimaryTabs(showSwitcher = false, activeTabIndex = TAB_EPISODES)
        chrome.setVodDrawerTitle(getString(R.string.vod_action_episodes))
        val selection = VodDrawerChunkPolicy.buildChunks(ordered.size, currentIndex)
        if (!selection.showSegmentBar) {
            chrome.setVodDrawerSegments(emptyList(), -1)
            val items = ordered.mapIndexed { idx, ep ->
                VodDrawerEpisodeItem(
                    episodeIndex = idx,
                    title = ep.title,
                    isCurrent = idx == currentIndex,
                )
            }
            drawerAdapter.submitItems(items)
            chrome.scrollVodDrawerToPosition(selection.offsetInChunk)
            return
        }
        if (resetToActiveChunk || selectedSegmentIndex !in selection.chunks.indices) {
            selectedSegmentIndex = selection.activeChunkIndex.coerceAtLeast(0)
        }
        chrome.setVodDrawerSegments(
            labels = selection.chunks.map { it.label },
            activeIndex = selectedSegmentIndex,
        )
        val chunk = selection.chunks[selectedSegmentIndex]
        val sliceItems = (chunk.startInclusive until chunk.endExclusive).map { idx ->
            VodDrawerEpisodeItem(
                episodeIndex = idx,
                title = ordered[idx].title,
                isCurrent = idx == currentIndex,
            )
        }
        drawerAdapter.submitItems(sliceItems)
        val scrollTarget = if (selectedSegmentIndex == selection.activeChunkIndex) {
            selection.offsetInChunk
        } else {
            0
        }
        chrome.scrollVodDrawerToPosition(scrollTarget)
    }

    private fun renderSourceDrawer(resetGroupFilter: Boolean) {
        chrome.setVodDrawerAdapter(sourceDrawerAdapter)
        chrome.setVodDrawerPrimaryTabs(showSwitcher = false, activeTabIndex = TAB_LINES)
        chrome.setVodDrawerTitle(getString(R.string.player_vod_skip_line))
        val drawerState = latestSourceDrawerState
        val segmentLabels = com.livetv.android.domain.vod.ui.VodSourceDrawerPolicy.filterSegmentLabels(
            drawerState.items,
        )
        val resolvedIndex = if (segmentLabels.isEmpty()) {
            selectedSourceGroupLabel = null
            chrome.setVodDrawerSegments(emptyList(), -1)
            0
        } else {
            val targetIndex = if (resetGroupFilter) {
                com.livetv.android.domain.vod.ui.VodSourceDrawerPolicy
                    .defaultSelectedGroupIndex(drawerState.items)
            } else {
                val kept = selectedSourceGroupLabel?.let { segmentLabels.indexOf(it) } ?: -1
                if (kept >= 0) {
                    kept
                } else {
                    com.livetv.android.domain.vod.ui.VodSourceDrawerPolicy
                        .defaultSelectedGroupIndex(drawerState.items)
                }
            }
            selectedSourceGroupLabel = segmentLabels[targetIndex]
            chrome.setVodDrawerSegments(segmentLabels, targetIndex)
            targetIndex
        }
        val filtered = com.livetv.android.domain.vod.ui.VodSourceDrawerPolicy.filterItems(
            items = drawerState.items,
            selectedSegmentIndex = resolvedIndex,
        )
        sourceDrawerAdapter.submit(
            items = filtered,
            showingAllGroups = false,
            isSearchingMore = drawerState.isSearchingMore,
        )
        val currentPos = filtered.indexOfFirst { it.isCurrent }
        if (resetGroupFilter && currentPos >= 0) {
            chrome.scrollVodDrawerToPosition(currentPos)
        }
    }

    private fun moveToEpisode(index: Int) {
        if (index !in ordered.indices) return
        currentIndex = index
        resetUpNextState()
        chrome.closeDrawer(restoreControls = false)
        playCurrent()
    }

    private fun dispatch(event: VodPlaybackEvent) {
        state = VodPlaybackUiReducer.reduce(state, event)
        render()
    }

    private fun startProgressLoop() {
        if (progressJob?.isActive == true) return
        progressJob = lifecycleScope.launch {
            while (isActive) {
                if (!VodHostLifecyclePolicy.shouldRunProgressTicks(
                        hostForeground = hostForeground,
                        lifecycleStarted = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),
                    )
                ) {
                    break
                }
                val tickMs = if (lastUpNextState.phase == com.livetv.android.domain.vod.ui.VodUpNextPhase.COUNTDOWN && upNextCardShown) {
                    150L
                } else {
                    PROGRESS_TICK_MS
                }
                delay(tickMs)
                val exo: ExoPlayer? = binding.vodPlayerView.player as? ExoPlayer
                if (exo != null &&
                    state.view != VodPlaybackViewState.ENDED &&
                    state.view != VodPlaybackViewState.FATAL
                ) {
                    val durationRaw = exo.duration
                    val duration = if (durationRaw == C.TIME_UNSET) null else durationRaw
                    val position = exo.currentPosition.coerceAtLeast(0L)
                    dispatch(
                        VodPlaybackEvent.Progress(
                            sessionGeneration,
                            position,
                            duration,
                        ),
                    )
                    coordinator.onPlaybackProgress(position, duration)
                }
            }
        }
    }

    private fun toggleFullscreen() {
        fullscreen = !fullscreen
        requestedOrientation = if (fullscreen) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        applySystemBars(fullscreen)
    }

    private fun render() {
        if (!VodHostLifecyclePolicy.shouldRender(
                hostForeground = hostForeground,
                lifecycleStarted = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),
            )
        ) {
            return
        }
        val showInitialLoading = state.view == VodPlaybackViewState.LOADING
        val showMidPlayBuffering = state.view == VodPlaybackViewState.REBUFFERING && state.firstFrameShown
        when {
            showInitialLoading -> binding.universalLoadingOverlay.render(
                PlayerLoadingRequest(
                    scene = PlayerLoadingState.INITIAL_LOAD,
                    primaryText = getString(R.string.player_loading_whale),
                ),
            )

            showMidPlayBuffering -> binding.universalLoadingOverlay.render(
                PlayerLoadingRequest(
                    scene = PlayerLoadingState.BUFFERING,
                    primaryText = getString(R.string.player_buffering),
                    backgroundLit = true,
                ),
            )

            else -> binding.universalLoadingOverlay.clear()
        }

        val lightHint = when (state.view) {
            VodPlaybackViewState.REBUFFERING -> if (showMidPlayBuffering) null else "缓冲中…"
            VodPlaybackViewState.RETRYING -> VodRetryTextPolicy.retryingHint()
            else -> null
        }
        if (lightHint != null && state.firstFrameShown) {
            binding.vodBufferText.text = lightHint
            binding.vodBufferCapsule.visibility = View.VISIBLE
        } else {
            binding.vodBufferCapsule.visibility = View.GONE
        }

        val viewChanged = state.view != lastRenderedView
        lastRenderedView = state.view
        when (state.view) {
            VodPlaybackViewState.FATAL -> {
                binding.vodEndedPanel.visibility = View.GONE
                setUpNextCardVisible(false)
                if (viewChanged) {
                    chrome.showError(fatalMessageFromError(state.fatalError))
                }
            }
            VodPlaybackViewState.ENDED -> {
                val upNextEnded = com.livetv.android.domain.vod.ui.VodUpNextCountdownPolicy.evaluate(
                    hasNextEpisode = currentIndex + 1 in ordered.indices,
                    durationMs = state.durationMs,
                    positionMs = state.positionMs ?: 0L,
                    isNormalPlaying = false,
                    isScrubbing = false,
                    isEnded = true,
                    autoAdvanceCancelled = upNextAutoAdvanceCancelled,
                    entryDismissed = upNextEntryDismissed,
                    previousState = lastUpNextState,
                )
                setUpNextCardVisible(false)
                if (upNextEnded.shouldAutoAdvance && !upNextAutoAdvanceTriggered) {
                    upNextAutoAdvanceTriggered = true
                    binding.vodEndedPanel.visibility = View.GONE
                    advanceToNextEpisodeViaStandardEntry()
                    return
                }
                if (viewChanged) {
                    chrome.hideError()
                    chrome.dismissAllImmediately()
                }
                binding.vodEndedPanel.visibility = View.VISIBLE
                renderEndedPanel()
            }
            else -> {
                binding.vodEndedPanel.visibility = View.GONE
                renderUpNextCard()
            }
        }

        chrome.setVodProgress(state.positionMs, state.durationMs)
        val bufferedMs = (binding.vodPlayerView.player as? ExoPlayer)?.bufferedPosition?.coerceAtLeast(0L)
        chrome.setVodBufferedPosition(bufferedMs, state.durationMs)
        triggerDiskCacheProjectionIfVisible(force = false)
    }

    private fun renderUpNextCard() {
        val nextIndex = currentIndex + 1
        val hasNext = nextIndex in ordered.indices
        val exo = binding.vodPlayerView.player as? ExoPlayer
        val isNormalPlaying = exo != null && exo.isPlaying && exo.playbackState == androidx.media3.common.Player.STATE_READY
        val upNext = com.livetv.android.domain.vod.ui.VodUpNextCountdownPolicy.evaluate(
            hasNextEpisode = hasNext,
            durationMs = state.durationMs,
            positionMs = state.positionMs ?: 0L,
            isNormalPlaying = isNormalPlaying,
            isScrubbing = chrome.isVodScrubbing() || isGestureSeeking,
            isEnded = false,
            autoAdvanceCancelled = upNextAutoAdvanceCancelled,
            entryDismissed = upNextEntryDismissed,
            previousState = lastUpNextState,
        )
        lastUpNextState = upNext
        if (isNormalPlaying && ::coordinator.isInitialized) {
            coordinator.maybePrefetchNextEpisode(state.positionMs ?: 0L, state.durationMs ?: 0L)
        }
        val obstructed = chrome.isUpNextObstructed()
        val shouldShow = com.livetv.android.domain.vod.ui.VodUpNextCountdownPolicy.shouldDisplayCard(upNext, obstructed) && hasNext
        if (shouldShow) {
            val nextEp = ordered[nextIndex]
            val seasonNum = if (::coordinator.isInitialized) {
                intent.getLongExtra(EXTRA_NAV_TOKEN, -1L).let { VodNavigationHolder.peekPlayer(it)?.seasonNumber ?: 1 }
            } else {
                1
            }
            binding.vodUpNextHeader.text = com.livetv.android.domain.vod.ui.VodUpNextCountdownPolicy.formatHeaderLabel(upNext)
            binding.vodUpNextTitle.text = com.livetv.android.domain.vod.ui.VodUpNextCountdownPolicy.formatNextEpisodeTitle(
                seasonNumber = seasonNum,
                nextEpisodeNumber = nextIndex + 1,
                rawTitle = nextEp.title,
            )
            if (upNext.phase == com.livetv.android.domain.vod.ui.VodUpNextPhase.COUNTDOWN) {
                binding.vodUpNextProgress.visibility = View.VISIBLE
                binding.vodUpNextProgress.progress = (upNext.progress * 1000f).toInt().coerceIn(0, 1000)
            } else {
                binding.vodUpNextProgress.visibility = View.GONE
                binding.vodUpNextProgress.progress = 0
            }
            val density = resources.displayMetrics.density
            val baseBottomPx = (binding.vodUpNextCard.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.bottomMargin
                ?: (20f * density).toInt()
            val gapPx = (12f * density).toInt()
            val targetTranslationY = com.livetv.android.domain.vod.ui.VodUpNextCountdownPolicy.computeLiftTranslationY(
                bottomControlsVisible = chrome.isBottomControlsVisible(),
                bottomControlsHeightPx = chrome.bottomControlsHeightPx(),
                baseBottomMarginPx = baseBottomPx,
                gapPx = gapPx,
            )
            if (targetTranslationY != lastUpNextTranslationY) {
                lastUpNextTranslationY = targetTranslationY
                if (binding.vodUpNextCard.visibility == View.VISIBLE) {
                    binding.vodUpNextCard.animate()
                        .translationY(targetTranslationY)
                        .setDuration(180L)
                        .start()
                } else {
                    binding.vodUpNextCard.translationY = targetTranslationY
                }
            }
        }
        setUpNextCardVisible(shouldShow)
    }

    private fun setUpNextCardVisible(show: Boolean) {
        if (show == upNextCardShown && (show == (binding.vodUpNextCard.visibility == View.VISIBLE))) return
        upNextCardShown = show
        binding.vodUpNextCard.animate().setListener(null).cancel()
        if (show) {
            binding.vodUpNextCard.isClickable = true
            binding.vodUpNextDismiss.isClickable = true
            if (binding.vodUpNextCard.visibility != View.VISIBLE) {
                binding.vodUpNextCard.alpha = 0f
                binding.vodUpNextCard.translationY = lastUpNextTranslationY
                binding.vodUpNextCard.visibility = View.VISIBLE
            }
            binding.vodUpNextCard.animate()
                .alpha(1f)
                .translationY(lastUpNextTranslationY)
                .setDuration(160L)
                .start()
        } else {
            binding.vodUpNextCard.isClickable = false
            binding.vodUpNextDismiss.isClickable = false
            if (binding.vodUpNextCard.visibility == View.VISIBLE) {
                var cancelled = false
                binding.vodUpNextCard.animate()
                    .alpha(0f)
                    .setDuration(160L)
                    .setListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            if (!cancelled && !upNextCardShown) {
                                binding.vodUpNextCard.visibility = View.GONE
                            }
                        }
                    })
                    .start()
            }
        }
    }

    private fun renderEndedPanel() {
        val actions = VodEndedPolicy.actions(currentIndex < ordered.lastIndex)
        binding.vodReplay.visibility =
            if (VodEndedAction.REPLAY in actions) View.VISIBLE else View.GONE
        binding.vodBackToDetail.visibility =
            if (VodEndedAction.BACK in actions) View.VISIBLE else View.GONE
    }

    /** 返回键与顶栏返回钮共用：严格按锁屏拦截 > 关抽屉 > 退回 L2 详情页。 */
    private fun handleBack() {
        val result = VodBackStackPolicy.resolve(
            layer = VodBackLayer.L3_PLAYER,
            episodePanelOpen = chrome.isDrawerOpen,
            controlLayerOpen = false,
            ended = state.view == VodPlaybackViewState.ENDED,
            linePanelOpen = chrome.isMorePanelOpen,
            screenLocked = chrome.isScreenLocked,
        )
        when (result.action) {
            VodBackAction.BLOCKED_BY_LOCK,
            VodBackAction.DISMISS_EPISODE_PANEL,
            VodBackAction.DISMISS_LINE_PANEL,
            -> chrome.handleBackPressed()

            VodBackAction.DISMISS_CONTROL_LAYER -> chrome.hideControls(force = true)

            VodBackAction.EXIT_PLAYER_TO_DETAIL,
            VodBackAction.BACK_TO_CATALOG,
            VodBackAction.LEAVE_VOD,
            -> finish()
        }
    }

    override fun onStart() {
        super.onStart()
        hostForeground = true
        if (::binding.isInitialized && ::coordinator.isInitialized) {
            // 解除后台播放门控并按保存位置恢复既有会话；无既有会话时由协调器幂等重启被中断的反查。
            coordinator.onHostStarted()
            val exo = binding.vodPlayerView.player as? ExoPlayer
            if (exo?.isPlaying == true) {
                coordinator.onPlayingChanged(
                    isPlaying = true,
                    isBuffering = exo.playbackState == Player.STATE_BUFFERING,
                    generation = sessionGeneration,
                )
            }
            startProgressLoop()
            render()
        }
    }

    override fun onPause() {
        if (::gestureController.isInitialized) gestureController.release()
        super.onPause()
    }

    override fun onStop() {
        val rotating = isChangingConfigurations
        val pip = Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode
        val backgroundStop = VodHostLifecyclePolicy.shouldRunBackgroundStop(
            isChangingConfigurations = rotating,
            isInPictureInPicture = pip,
        )
        if (backgroundStop) {
            hostForeground = false
            progressJob?.cancel()
            progressJob = null
        }
        if (::diagnosticLogs.isInitialized) diagnosticLogs.clearNow()
        binding.universalLoadingOverlay.clear()
        if (::gestureController.isInitialized) gestureController.release()
        if (dpadSeekPolicy.onCancel() is com.livetv.android.ui.shared.VodDpadSeekPolicy.Action.Cancel) {
            if (::chrome.isInitialized) chrome.finishGestureSeek(null)
        }
        if (::coordinator.isInitialized && backgroundStop) {
            coordinator.onHostStopped()
        }
        super.onStop()
    }

    private fun handleStartupEvent(event: com.livetv.android.domain.vod.ui.VodStartupEvent) {
        diagnosticLogs.onStartupEvent(event)
    }

    @UnstableApi
    private fun bufferLoadKind(
        mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData,
    ): VodBufferLoadKind {
        val dataType = mediaLoadData.dataType
        if (dataType == C.DATA_TYPE_MANIFEST) {
            return VodBufferLoadKind.MANIFEST
        }
        if (dataType != C.DATA_TYPE_MEDIA &&
            dataType != C.DATA_TYPE_MEDIA_INITIALIZATION &&
            dataType != C.DATA_TYPE_MEDIA_PROGRESSIVE_LIVE
        ) {
            return VodBufferLoadKind.OTHER
        }
        return when (mediaLoadData.trackType) {
            C.TRACK_TYPE_VIDEO -> VodBufferLoadKind.VIDEO
            C.TRACK_TYPE_AUDIO -> VodBufferLoadKind.AUDIO
            else -> VodBufferLoadKind.MEDIA
        }
    }

    private fun bindTitleLogo() {
        val logoView = binding.vodChrome.chromeTitleLogo
        val titleView = binding.vodChrome.chromeTitle
        logoAnalysisJob?.cancel()
        logoAnalysisJob = null
        val generation = logoGenerationGate.next()
        logoView.clearColorFilter()
        logoView.visibility = View.GONE
        titleView.visibility = View.VISIBLE
        val url = titleLogoUrl?.trim().orEmpty()
        if (url.isEmpty()) return
        logoLoader.load(work.siteKey, url, logoView) { loaded ->
            if (!logoGenerationGate.isCurrent(generation) || isDestroyed || isFinishing) return@load
            if (!loaded) {
                showTitleLogoTextFallback(logoView, titleView)
                return@load
            }
            val bitmap = (logoView.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
            if (bitmap == null || bitmap.isRecycled ||
                !com.livetv.android.domain.vod.ui.VodTitleLogoPresentation
                    .shouldAnalyzePixels(bitmap.width, bitmap.height)
            ) {
                showTitleLogoTextFallback(logoView, titleView)
                return@load
            }
            logoAnalysisJob?.cancel()
            logoAnalysisJob = lifecycleScope.launch {
                val outcome = withContext(Dispatchers.Default) {
                    analyzeTitleLogoBitmap(bitmap)
                }
                if (!logoGenerationGate.isCurrent(generation) || isDestroyed || isFinishing) {
                    outcome?.croppedBitmap?.let { if (!it.isRecycled) it.recycle() }
                    return@launch
                }
                if (outcome == null) {
                    showTitleLogoTextFallback(logoView, titleView)
                    return@launch
                }
                val displayBitmap = outcome.croppedBitmap ?: bitmap
                if (displayBitmap.isRecycled) {
                    outcome.croppedBitmap?.let { if (!it.isRecycled) it.recycle() }
                    showTitleLogoTextFallback(logoView, titleView)
                    return@launch
                }
                outcome.croppedBitmap?.let { logoView.setImageBitmap(it) }
                val tier = outcome.analysis.heightTier
                val targetHeight = resources.getDimensionPixelSize(
                    when (tier) {
                        com.livetv.android.domain.vod.ui.VodLogoHeightTier.WIDE ->
                            R.dimen.vod_player_title_logo_height
                        com.livetv.android.domain.vod.ui.VodLogoHeightTier.MEDIUM ->
                            R.dimen.vod_player_title_logo_height_medium
                        com.livetv.android.domain.vod.ui.VodLogoHeightTier.SQUARE ->
                            R.dimen.vod_player_title_logo_height_square
                    },
                )
                logoView.maxWidth = resources.getDimensionPixelSize(
                    if (tier == com.livetv.android.domain.vod.ui.VodLogoHeightTier.WIDE) {
                        R.dimen.vod_player_title_logo_max_width
                    } else {
                        R.dimen.vod_player_title_logo_max_width_medium
                    },
                )
                logoView.layoutParams?.let { lp ->
                    if (lp.height != targetHeight) {
                        lp.height = targetHeight
                        logoView.layoutParams = lp
                    }
                }
                if (outcome.analysis.isDark) {
                    val white = androidx.core.content.ContextCompat.getColor(this@VodPlayerActivity, R.color.cb_on_dark_text)
                    logoView.setColorFilter(white, android.graphics.PorterDuff.Mode.SRC_IN)
                } else {
                    logoView.clearColorFilter()
                }
                logoView.visibility = View.VISIBLE
                titleView.visibility = View.GONE
            }
        }
    }

    private data class TitleLogoOutcome(
        val analysis: com.livetv.android.domain.vod.ui.VodLogoAnalysis,
        val croppedBitmap: android.graphics.Bitmap?,
    )

    /** 纯后台像素分析：只读源 Bitmap（不 recycle 源），裁剪副本由调用方按世代消费/回收。 */
    private fun analyzeTitleLogoBitmap(bitmap: android.graphics.Bitmap): TitleLogoOutcome? {
        val width = bitmap.width
        val height = bitmap.height
        if (bitmap.isRecycled ||
            !com.livetv.android.domain.vod.ui.VodTitleLogoPresentation
                .shouldAnalyzePixels(width, height)
        ) return null
        val pixels = try {
            IntArray(width * height).also {
                bitmap.getPixels(it, 0, width, 0, 0, width, height)
            }
        } catch (_: Throwable) {
            return null
        }
        val analysis = com.livetv.android.domain.vod.ui.VodTitleLogoPresentation
            .analyze(pixels, width, height) ?: return null
        val bounds = analysis.bounds
        val needsCrop = bounds.left > 0 || bounds.top > 0 ||
            bounds.width < width || bounds.height < height
        val cropped = if (needsCrop) {
            if (bitmap.isRecycled) return null
            runCatching {
                android.graphics.Bitmap.createBitmap(
                    bitmap,
                    bounds.left,
                    bounds.top,
                    bounds.width,
                    bounds.height,
                )
            }.getOrNull() ?: return null
        } else {
            null
        }
        return TitleLogoOutcome(analysis, cropped)
    }

    private fun showTitleLogoTextFallback(
        logoView: android.widget.ImageView,
        titleView: android.widget.TextView,
    ) {
        logoView.clearColorFilter()
        logoView.visibility = View.GONE
        titleView.visibility = View.VISIBLE
    }

    override fun onDestroy() {
        if (::diagnosticLogs.isInitialized) diagnosticLogs.release()
        if (::binding.isInitialized) binding.universalLoadingOverlay.cancelNow()
        if (::binding.isInitialized) binding.universalLoadingOverlay.release()
        if (isFinishing && !isChangingConfigurations && navToken > 0L) {
            VodNavigationHolder.releasePlayer(navToken)
        }
        logoGenerationGate.next()
        logoAnalysisJob?.cancel()
        logoAnalysisJob = null
        if (::logoLoader.isInitialized) {
            logoLoader.shutdown()
        }
        attachedPlayer?.removeListener(exoPlayerListener)
        attachedPlayer?.removeAnalyticsListener(analyticsListener)
        attachedPlayer = null
        if (::playerManager.isInitialized) {
            playerManager.onVodStartupEvent = null
        }
        if (::gestureController.isInitialized) gestureController.release()
        if (::coordinator.isInitialized) {
            coordinator.onHostStopped()
            coordinator.release()
        }
        progressJob?.cancel()
        if (::chrome.isInitialized) chrome.release()
        if (::playerManager.isInitialized) {
            playerManager.onPlayerChanged = null
            playerManager.listener = null
            playerManager.release()
        }
        cacheRangeProjector.clearCachedManifestKeys()
        cacheProjectionExecutor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val PROGRESS_TICK_MS = 250L
        private const val TAB_EPISODES = 0
        private const val TAB_LINES = 1
        const val EXTRA_NAV_TOKEN = "com.livetv.android.ui.vod.NAV_TOKEN"

        fun createIntent(context: Context, navToken: Long): Intent =
            Intent(context, VodPlayerActivity::class.java).putExtra(EXTRA_NAV_TOKEN, navToken)
    }
}
