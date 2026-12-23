package com.livetv.android.ui.vod

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import com.livetv.android.LiveTvApplication
import com.livetv.android.R
import com.livetv.android.databinding.ActivityVodPlayerBinding
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.perf.PlaybackPerfRecorder
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodPlaybackFailoverController
import com.livetv.android.domain.vod.VodPlaybackStatus
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.ui.VodBackAction
import com.livetv.android.domain.vod.ui.VodBackLayer
import com.livetv.android.domain.vod.ui.VodBackStackPolicy
import com.livetv.android.domain.vod.ui.VodDrawerChunkPolicy
import com.livetv.android.domain.vod.ui.VodEndedAction
import com.livetv.android.domain.vod.ui.VodEndedPolicy
import com.livetv.android.domain.vod.ui.VodMultiSiteUiPolicy
import com.livetv.android.domain.vod.ui.VodPlaybackEvent
import com.livetv.android.domain.vod.ui.VodPlaybackUiReducer
import com.livetv.android.domain.vod.ui.VodPlaybackUiState
import com.livetv.android.domain.vod.ui.VodPlaybackViewState
import com.livetv.android.domain.vod.ui.VodRetryTextPolicy
import com.livetv.android.player.PlaybackError
import com.livetv.android.player.PlaybackState
import com.livetv.android.player.PlayerAction
import com.livetv.android.player.PlayerEvent
import com.livetv.android.player.PlayerManager
import com.livetv.android.player.PlayerManagerListener
import com.livetv.android.ui.mobile.ChromeMode
import com.livetv.android.ui.mobile.MobilePlayerChromeController
import com.livetv.android.ui.mobile.PlayerChromeCapabilities
import com.livetv.android.util.PlayerTouchGestureMath
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * L3 VOD 播放页（ui/vod，共享 [MobilePlayerChromeController] 的 [ChromeMode.VOD]）。
 *
 * 候选调度、纯自动故障转移、跨集无缝连播与「换一条」已抽离至 [VodPlaybackCoordinator]；
 * 本类仅承载窗口/手势、纯选集抽屉与只读来源/画质展示，不向用户暴露任何多源选择器或裸 ID。
 */
class VodPlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVodPlayerBinding
    private lateinit var chrome: MobilePlayerChromeController
    private lateinit var work: VodWorkSummary
    private lateinit var ordered: List<VodEpisode>
    private lateinit var playerManager: PlayerManager
    private lateinit var coordinator: VodPlaybackCoordinator
    private lateinit var gestureDetector: GestureDetector

    private val audioManager: AudioManager? by lazy {
        getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
    private val drawerAdapter: VodDrawerEpisodeAdapter by lazy {
        VodDrawerEpisodeAdapter { targetIndex ->
            if (targetIndex == currentIndex && state.view != VodPlaybackViewState.FATAL) {
                chrome.closeDrawer(restoreControls = false)
            } else {
                moveToEpisode(targetIndex)
            }
        }
    }

    private var currentIndex: Int = 0
    private var selectedSegmentIndex: Int = 0
    private var sessionGeneration: Long = 0L
    private var state: VodPlaybackUiState = VodPlaybackUiReducer.initial(0L)
    private var lastRenderedView: VodPlaybackViewState? = null
    private var progressJob: Job? = null
    private var fullscreen = true
    private var playerPlaybackState: Int = Player.STATE_IDLE

    @UnstableApi
    private val analyticsListener = object : AnalyticsListener {
        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: androidx.media3.common.Format,
            decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
        ) {
            coordinator.onVideoInputFormatChanged(format.sampleMimeType, format.bitrate)
        }

        // TTFB 不使用 onLoadCompleted 的 loadDurationMs：真实首字节由 TransferListener 接入，当前保留 ttfbMs = null。
    }

    private val exoPlayerListener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
            coordinator.onVideoSizeChanged(videoSize.width, videoSize.height)
        }

        override fun onRenderedFirstFrame() {
            coordinator.onFirstFrameRendered()
            dispatch(VodPlaybackEvent.FirstFrame(sessionGeneration))
            syncHeaderAndTransport()
            chrome.markPlaybackReady()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val buffering = playerPlaybackState == Player.STATE_BUFFERING ||
                (binding.vodPlayerView.player as? ExoPlayer)?.playbackState == Player.STATE_BUFFERING
            coordinator.onPlayingChanged(isPlaying, buffering)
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
                    coordinator.onBuffering()
                    dispatch(VodPlaybackEvent.Buffering(sessionGeneration))
                }
                Player.STATE_READY -> {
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
            when (val playback = state.playbackState) {
                is PlaybackState.Loading, PlaybackState.Idle -> Unit
                PlaybackState.Buffering -> dispatch(VodPlaybackEvent.Buffering(sessionGeneration))
                PlaybackState.Playing, PlaybackState.Paused -> {
                    dispatch(VodPlaybackEvent.Ready(sessionGeneration))
                    chrome.updatePlayPause(isPaused = !state.isPlaying)
                    chrome.setPlaying(state.isPlaying)
                }
                is PlaybackState.Error -> {
                    coordinator.handlePlaybackError(playback.error)
                    if (playback.fatal) {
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

    @UnstableApi
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val navContext = VodNavigationHolder.takePlayer(intent.getLongExtra(EXTRA_NAV_TOKEN, -1L))
            ?: run {
                finish()
                return
            }
        work = navContext.work
        ordered = navContext.ordered
        val selectedRef = navContext.selectedRef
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
                        PlayerAction.Reload -> playCurrent()
                        else -> Unit
                    }
                }

                override fun onBack() = handleBack()
                override fun onRotate() = toggleFullscreen()
                override fun onEnterPip() = Unit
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
                    coordinator.onSeekStarted()
                    (binding.vodPlayerView.player as? ExoPlayer)?.seekTo(clamped)
                }

                override fun onPrepareDrawer(requestedTabIndex: Int?) {
                    renderEpisodeDrawer(resetToActiveChunk = true)
                }

                override fun onSelectEpisodeSegment(segmentIndex: Int) {
                    selectedSegmentIndex = segmentIndex
                    renderEpisodeDrawer(resetToActiveChunk = false)
                }

                override fun onSkipCurrentLine() {
                    coordinator.skipCurrentLine()
                }
            },
        )
        chrome.setVodDrawerAdapter(drawerAdapter)
        chrome.setVodModeLabel(getString(R.string.player_vod_skip_line))
        applyWindowInsets()

        val logSink = (application as? LiveTvApplication)?.logSink ?: NoOpLogSink
        playerManager = PlayerManager(
            context = applicationContext,
            logSink = logSink,
            perfRecorder = PlaybackPerfRecorder(
                clockMs = { SystemClock.elapsedRealtime() },
                logSink = logSink,
            ),
        )
        playerManager.listener = managerListener

        coordinator = VodPlaybackCoordinator(
            context = applicationContext,
            work = work,
            ordered = ordered,
            seasonNumber = navContext.seasonNumber,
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
                override fun onFatalError(reason: String) {
                    runOnUiThread {
                        dispatch(
                            VodPlaybackEvent.Fatal(
                                sessionGeneration,
                                StreamResolveError.UNSUPPORTED_SOURCE,
                            ),
                        )
                        binding.vodLoadingCapsule.visibility = View.GONE
                        binding.vodBufferCapsule.visibility = View.GONE
                        chrome.showError(reason, showRetry = true)
                    }
                }

                override fun onEpisodeStarted(index: Int, episode: VodEpisode) {
                    currentIndex = index
                    syncHeaderAndTransport()
                }

                override fun onRefetchGeneration(generation: Long) {
                    sessionGeneration = generation
                }
            },
        )

        binding.vodPlayerView.player = null
        playerManager.onPlayerChanged = { exo ->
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
        playCurrent()
        startProgressLoop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        fullscreen = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        applySystemBars(fullscreen)
        ViewCompat.requestApplyInsets(binding.vodPlayerRoot)
        chrome.onConfigurationChangedForEpgGuide()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applySystemBars(fullscreen)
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
            insets
        }
        ViewCompat.requestApplyInsets(binding.vodPlayerRoot)
    }

    private fun bindEndedActions() {
        binding.vodNextEpisode.setOnClickListener {
            if (!coordinator.advanceToNextEpisode()) {
                moveToEpisode(currentIndex + 1)
            }
        }
        binding.vodReplay.setOnClickListener { playCurrent() }
        binding.vodBackToDetail.setOnClickListener { finish() }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindGestures() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val edgeExclusionPx = EDGE_EXCLUSION_DP * resources.displayMetrics.density

        gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (state.view == VodPlaybackViewState.ENDED || chrome.isDrawerOpen) return true
                    chrome.toggleControls()
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (chrome.isScreenLocked || chrome.isDrawerOpen || chrome.isMorePanelOpen ||
                        state.view == VodPlaybackViewState.ENDED
                    ) {
                        return true
                    }
                    playerManager.togglePlayPause()
                    return true
                }
            },
        )

        var downX = 0f
        var downY = 0f
        var dragMode = DragMode.NONE
        var dragEligible = false
        var startBrightness = PlayerTouchGestureMath.DEFAULT_BRIGHTNESS
        var startVolume = 0
        var maxVolume = 1

        binding.vodPlayerView.setOnTouchListener { view, event ->
            gestureDetector.onTouchEvent(event)
            if (chrome.isScreenLocked || chrome.isDrawerOpen || chrome.isMorePanelOpen ||
                state.view == VodPlaybackViewState.ENDED
            ) {
                dragMode = DragMode.NONE
                return@setOnTouchListener true
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    dragMode = DragMode.NONE
                    dragEligible = !PlayerTouchGestureMath.isInEdgeExclusionZone(
                        xPx = downX,
                        viewWidthPx = view.width,
                        edgeExclusionPx = edgeExclusionPx,
                    )
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!dragEligible) return@setOnTouchListener true
                    val dx = event.x - downX
                    val dy = event.y - downY
                    if (dragMode == DragMode.NONE && abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                        if (downX < view.width / 2f) {
                            dragMode = DragMode.BRIGHTNESS
                            startBrightness = window.attributes.screenBrightness
                        } else {
                            dragMode = DragMode.VOLUME
                            maxVolume = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0
                            startVolume = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
                        }
                    }
                    when (dragMode) {
                        DragMode.BRIGHTNESS -> {
                            val next = PlayerTouchGestureMath.adjustBrightness(
                                currentBrightness = startBrightness,
                                deltaY = dy,
                                viewHeightPx = view.height,
                            )
                            val attrs = window.attributes
                            attrs.screenBrightness = next
                            window.attributes = attrs
                            chrome.showHudMeter(
                                MobilePlayerChromeController.HudIcon.BRIGHTNESS,
                                PlayerTouchGestureMath.toPercent(next),
                            )
                        }

                        DragMode.VOLUME -> {
                            val am = audioManager
                            if (am != null && maxVolume > 0) {
                                val next = PlayerTouchGestureMath.adjustVolume(
                                    currentVolume = startVolume,
                                    maxVolume = maxVolume,
                                    deltaY = dy,
                                    viewHeightPx = view.height,
                                )
                                am.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                                val percent = PlayerTouchGestureMath.toPercent(next.toFloat() / maxVolume)
                                chrome.showHudMeter(MobilePlayerChromeController.HudIcon.VOLUME, percent)
                            }
                        }

                        DragMode.NONE -> Unit
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragMode != DragMode.NONE) chrome.hideHudDelayed()
                    dragMode = DragMode.NONE
                    dragEligible = false
                }
            }
            true
        }
    }

    private enum class DragMode { NONE, BRIGHTNESS, VOLUME }

    private fun isNetworkOffline(): Boolean = runCatching {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
        val network = manager.activeNetwork ?: return@runCatching true
        val capabilities = manager.getNetworkCapabilities(network) ?: return@runCatching true
        !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(false)

    private fun playCurrent() {
        if (currentIndex !in ordered.indices) return
        playerPlaybackState = Player.STATE_IDLE
        sessionGeneration++
        state = VodPlaybackUiReducer.initial(sessionGeneration)
        lastRenderedView = null
        chrome.hideError()
        chrome.setVodProgress(positionMs = null, durationMs = null)
        dispatch(VodPlaybackEvent.LoadStarted(sessionGeneration))

        coordinator.startEpisode(currentIndex)
        syncHeaderAndTransport()
        chrome.showControls(animate = false)
        render()
    }

    private fun syncHeaderAndTransport() {
        // 顶栏作品/季/集保持稳定，故障切换期间不闪烁。
        chrome.setTitle(work.title)
        val episodeTitle = ordered.getOrNull(currentIndex)?.title
        val capsuleLabel = VodDrawerChunkPolicy.formatTopCapsuleLabel(
            episodeTitle = episodeTitle,
            episodeCount = ordered.size,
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
        chrome.setVodModeLabel(VodMultiSiteUiPolicy.SKIP_CURRENT_LINE_LABEL)
    }

    private fun applyPlaybackStatus(status: VodPlaybackStatus) {
        runOnUiThread {
            val quality = status.qualityLabel
                ?.takeIf { it.isNotBlank() && it != VodPlaybackFailoverController.QUALITY_LABEL_AUTO }
            val readonlySummary = VodMultiSiteUiPolicy.readonlySourceSummary(
                sourceDisplayName = status.currentSourceDisplayName,
                qualityLabel = quality,
            )
            chrome.setVodModeLabel(
                readonlySummary?.let { "${VodMultiSiteUiPolicy.SKIP_CURRENT_LINE_LABEL} · $it" }
                    ?: VodMultiSiteUiPolicy.SKIP_CURRENT_LINE_LABEL,
            )
            status.notice?.let {
                chrome.showHudText(it)
                binding.root.post { coordinator.clearNotice() }
            }
        }
    }

    private fun renderEpisodeDrawer(resetToActiveChunk: Boolean) {
        chrome.setVodDrawerPrimaryTabs(showSwitcher = false, activeTabIndex = TAB_EPISODES)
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

    private fun moveToEpisode(index: Int) {
        if (index !in ordered.indices) return
        currentIndex = index
        chrome.closeDrawer(restoreControls = false)
        playCurrent()
    }

    private fun dispatch(event: VodPlaybackEvent) {
        state = VodPlaybackUiReducer.reduce(state, event)
        render()
    }

    private fun startProgressLoop() {
        progressJob?.cancel()
        progressJob = lifecycleScope.launch {
            while (isActive) {
                delay(PROGRESS_TICK_MS)
                val exo: ExoPlayer? = binding.vodPlayerView.player as? ExoPlayer
                if (exo != null &&
                    state.view != VodPlaybackViewState.ENDED &&
                    state.view != VodPlaybackViewState.FATAL
                ) {
                    val durationRaw = exo.duration
                    val duration = if (durationRaw == C.TIME_UNSET) null else durationRaw
                    dispatch(
                        VodPlaybackEvent.Progress(
                            sessionGeneration,
                            exo.currentPosition.coerceAtLeast(0L),
                            duration,
                        ),
                    )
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
        val showInitialLoading = state.view == VodPlaybackViewState.LOADING && !state.firstFrameShown
        binding.vodLoadingCapsule.visibility = if (showInitialLoading) View.VISIBLE else View.GONE

        val lightHint = when (state.view) {
            VodPlaybackViewState.REBUFFERING -> "缓冲中…"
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
                if (viewChanged) {
                    chrome.showError(VodRetryTextPolicy.textFor(state.fatalError))
                }
            }
            VodPlaybackViewState.ENDED -> {
                if (viewChanged) {
                    chrome.hideError()
                    chrome.dismissAllImmediately()
                }
                binding.vodEndedPanel.visibility = View.VISIBLE
                renderEndedPanel()
            }
            else -> binding.vodEndedPanel.visibility = View.GONE
        }

        chrome.setVodProgress(state.positionMs, state.durationMs)
    }

    private fun renderEndedPanel() {
        val actions = VodEndedPolicy.actions(currentIndex < ordered.lastIndex)
        binding.vodNextEpisode.visibility =
            if (VodEndedAction.NEXT_EPISODE in actions) View.VISIBLE else View.GONE
        binding.vodReplay.visibility =
            if (VodEndedAction.REPLAY in actions) View.VISIBLE else View.GONE
        binding.vodBackToDetail.visibility =
            if (VodEndedAction.BACK in actions) View.VISIBLE else View.GONE
    }

    private fun toStreamResolveError(error: PlaybackError): StreamResolveError = when (error) {
        PlaybackError.Network -> StreamResolveError.NETWORK_ERROR
        is PlaybackError.HttpStatus -> when (error.code) {
            403 -> StreamResolveError.HTTP_FORBIDDEN
            404 -> StreamResolveError.HTTP_NOT_FOUND
            429 -> StreamResolveError.HTTP_RATE_LIMITED
            else -> StreamResolveError.UNSUPPORTED_SOURCE
        }
        PlaybackError.SourceParsing -> StreamResolveError.PARSE_ERROR
        PlaybackError.Timeout -> StreamResolveError.NETWORK_ERROR
        is PlaybackError.Unknown -> StreamResolveError.PARSE_ERROR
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
        if (::binding.isInitialized && ::coordinator.isInitialized) {
            val exo = binding.vodPlayerView.player as? ExoPlayer
            if (exo?.isPlaying == true) {
                coordinator.onPlayingChanged(
                    isPlaying = true,
                    isBuffering = exo.playbackState == Player.STATE_BUFFERING,
                )
            }
        }
    }

    override fun onStop() {
        if (::coordinator.isInitialized) coordinator.onHostStopped()
        super.onStop()
    }

    override fun onDestroy() {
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
        super.onDestroy()
    }

    companion object {
        private const val PROGRESS_TICK_MS = 250L
        private const val EDGE_EXCLUSION_DP = 24f
        private const val TAB_EPISODES = 0
        const val EXTRA_NAV_TOKEN = "com.livetv.android.ui.vod.NAV_TOKEN"

        fun createIntent(context: Context, navToken: Long): Intent =
            Intent(context, VodPlayerActivity::class.java).putExtra(EXTRA_NAV_TOKEN, navToken)
    }
}
