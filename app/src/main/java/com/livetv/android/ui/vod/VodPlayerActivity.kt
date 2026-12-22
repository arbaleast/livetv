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
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.common.util.UnstableApi
import com.livetv.android.LiveTvApplication
import com.livetv.android.R
import com.livetv.android.databinding.ActivityVodPlayerBinding
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.perf.PlaybackPerfRecorder
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.data.vod.VodPreparationOutcome
import com.livetv.android.domain.vod.VodAutoSourceCandidate
import com.livetv.android.domain.vod.VodAutoSourceSelector
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodFailoverDecision
import com.livetv.android.domain.vod.VodKeys
import com.livetv.android.domain.vod.VodLineCandidate
import com.livetv.android.domain.vod.VodMatchStatus
import com.livetv.android.domain.vod.VodPlaybackErrorContext
import com.livetv.android.domain.vod.VodPlaybackFailoverController
import com.livetv.android.domain.vod.VodPlaybackMode
import com.livetv.android.domain.vod.VodPlaybackStatus
import com.livetv.android.domain.vod.VodPlaybackSurface
import com.livetv.android.domain.vod.VodPlaybackSwitchTrigger
import com.livetv.android.domain.vod.VodQualityOutcome
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSourceResolver
import com.livetv.android.domain.vod.VodTimelineContinuityAction
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.ui.VodBackAction
import com.livetv.android.domain.vod.ui.VodBackLayer
import com.livetv.android.domain.vod.ui.VodBackStackPolicy
import com.livetv.android.domain.vod.ui.VodDrawerChunkPolicy
import com.livetv.android.domain.vod.ui.VodDrawerTab
import com.livetv.android.domain.vod.ui.VodEndedAction
import com.livetv.android.domain.vod.ui.VodEndedPolicy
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

    /** 返回累计有效播放时长；暂停态调用会先 flush 当前播放区间。 */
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

    /** 返回 true 表示本次是首个可计数重缓冲；调用方只应在此刻记录一次。 */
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

    /** 播放器错误：flush 当前有效区间并复位 seek/缓冲标记，避免后续重缓冲被永久屏蔽。 */
    fun onPlaybackError(nowMs: Long = clockMs()): Long {
        val total = flushPlayed(nowMs)
        isPlaying = false
        isBuffering = false
        isSeeking = false
        wasPlaying = false
        bufferEpisodeActive = false
        return total
    }

    /** 切集、切线或跨源续播：flush 后开启新播放尝试，返回重置前的累计值。 */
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

    /** 页面进入后台或销毁：flush 并结束当前播放区间，但不重置本次会话累计值。 */
    fun onHostStopped(nowMs: Long = clockMs()) {
        flushPlayed(nowMs)
        isPlaying = false
        isBuffering = false
        wasPlaying = false
        bufferEpisodeActive = false
    }
}

/**
 * L3 VOD 播放页（ui/vod，共享 [MobilePlayerChromeController] 的 [ChromeMode.VOD]）。
 *
 * 默认传感器横屏进场（旋转钮可不断流切换竖屏），顶底栏、上下暗幕、锁屏、亮度/音量 HUD
 * 与右侧悬浮暗玻璃抽屉（顶部「选集 | 线路」胶囊切换）统一复用共享外框；进度条下方展示轻量
 * 无边框状态信息行（如「线路 3 · 第02集」），切集/切线/重试时同步刷新。
 */
class VodPlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVodPlayerBinding
    private lateinit var chrome: MobilePlayerChromeController
    private lateinit var work: VodWorkSummary
    private lateinit var ordered: List<VodEpisode>
    private lateinit var playerManager: PlayerManager
    private lateinit var failoverController: VodPlaybackFailoverController
    private lateinit var gestureDetector: GestureDetector

    private val audioManager: AudioManager? by lazy {
        getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
    private val drawerAdapter: VodDrawerEpisodeAdapter by lazy {
        VodDrawerEpisodeAdapter { targetIndex ->
            handleDrawerRowClick(targetIndex)
        }
    }

    private var currentIndex: Int = 0
    private var activeDrawerTab: VodDrawerTab = VodDrawerTab.EPISODES
    private var selectedSegmentIndex: Int = 0
    private var sessionGeneration: Long = 0L
    private var state: VodPlaybackUiState = VodPlaybackUiReducer.initial(0L)
    private var lastRenderedView: VodPlaybackViewState? = null
    private var progressJob: Job? = null
    private var fullscreen = true

    private var lineCandidates: List<VodLineCandidate> = emptyList()
    private var activeLineIndex: Int = -1
    private var sourceModeAuto: Boolean = true
    private var observedQualityLabel: String = ""
    private var failoverRefetchGeneration: Long = 0L
    private var playStartedAtMs: Long = 0L
    private var vodPlayStartPositionMs: Long = 0L
    private val vodStatsTracker = VodPlaybackStatsTracker()
    private var playerPlaybackState: Int = Player.STATE_IDLE

    private val failoverSurface = object : VodPlaybackSurface {
        override fun currentPositionMs(): Long =
            (binding.vodPlayerView.player as? ExoPlayer)?.currentPosition?.coerceAtLeast(0L) ?: 0L

        override fun currentDurationMs(): Long? =
            (binding.vodPlayerView.player as? ExoPlayer)?.duration
                ?.takeIf { it != C.TIME_UNSET && it > 0L }

        override fun cancelPendingPreparations() {
            playerManager.stop()
        }

        override fun refetchCurrentSource(): Long {
            val ref = ordered.getOrNull(currentIndex)?.ref ?: return -1L
            // 同源重取仍属于同一质量观测；只 flush 当前区间并重置播放尝试，不重置累计值。
            flushVodPlayedDuration()
            vodStatsTracker.resetForNewPlayback(resetTotal = false)
            val resolver = object : VodSourceResolver {
                override fun resolve(ref: VodEpisodeRef, forceRefresh: Boolean) =
                    VodHostWiring.resolverFor(ref.siteKey).resolve(ref, forceRefresh = true)
            }
            playerManager.playVod(ref, resolver, currentPositionMs())
            return ++failoverRefetchGeneration
        }

        override fun applyContinuity(
            action: VodTimelineContinuityAction,
            target: VodAutoSourceCandidate,
            startPositionMs: Long,
        ) {
            val index = lineCandidates.indexOfFirst { candidate ->
                providerIdOf(candidate) == target.providerId
            }
            if (index in lineCandidates.indices && index != activeLineIndex) {
                switchLine(index, lineCandidates[index], manual = false, startPositionMs = startPositionMs)
            } else {
                val ref = ordered.getOrNull(currentIndex)?.ref ?: return
                flushVodPlayedDuration()
                vodStatsTracker.resetForNewPlayback(resetTotal = true)
                playerManager.playVod(ref, VodHostWiring.resolverFor(ref.siteKey), startPositionMs)
            }
        }

        override fun requireUserConfirm(reason: String) {
            runOnUiThread {
                android.app.AlertDialog.Builder(this@VodPlayerActivity)
                    .setTitle(R.string.vod_switch_confirm_title)
                    .setMessage(reason)
                    .setPositiveButton(R.string.vod_switch_confirm_positive, null)
                    .setNegativeButton(R.string.vod_switch_confirm_negative, null)
                    .show()
            }
        }

        override fun reportFatal(reason: String) {
            runOnUiThread {
                chrome.showError(reason, showRetry = true)
            }
        }
    }

    @UnstableApi
    private val failoverAnalyticsListener = object : AnalyticsListener {
        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: androidx.media3.common.Format,
            decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
        ) {
            failoverController.observeInputFormat(format.sampleMimeType, format.bitrate)
        }

        // TTFB 不使用 onLoadCompleted 的 loadDurationMs：那是整次资源下载时长，且会随分片重复触发。
        // 真实首字节需由 ScopedHeaderDataSourceFactory / TransferListener 接入；当前保留 ttfbMs = null。
    }

    private val exoPlayerListener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
            failoverController.observeVideoSize(videoSize.width, videoSize.height)
        }

        override fun onRenderedFirstFrame() {
            vodPlayStartPositionMs = failoverSurface.currentPositionMs()
            vodStatsTracker.onFirstFrame()
            failoverController.observeTimeToFirstFrame(
                SystemClock.elapsedRealtime() - playStartedAtMs,
            )
            dispatch(VodPlaybackEvent.FirstFrame(sessionGeneration))
            syncVodLinesFromManager()
            syncHeaderAndTransport()
            chrome.markPlaybackReady()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val buffering = playerPlaybackState == Player.STATE_BUFFERING ||
                (binding.vodPlayerView.player as? ExoPlayer)?.playbackState == Player.STATE_BUFFERING
            val total = vodStatsTracker.onPlayingChanged(isPlaying, bufferingHint = buffering)
            if (::failoverController.isInitialized) {
                failoverController.observePlayedDuration(total)
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                vodStatsTracker.onSeekCompleted()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            playerPlaybackState = playbackState
            when (playbackState) {
                Player.STATE_ENDED -> {
                    flushVodPlayedDuration()
                    failoverController.commitObservation(VodQualityOutcome.SUCCESS)
                    dispatch(VodPlaybackEvent.Ended(sessionGeneration))
                }
                Player.STATE_BUFFERING -> {
                    vodStatsTracker.setOffline(isNetworkOffline())
                    if (vodStatsTracker.onBufferingStarted()) {
                        failoverController.observeRebuffer(atDiscontinuity = false)
                    }
                    dispatch(VodPlaybackEvent.Buffering(sessionGeneration))
                }
                Player.STATE_READY -> {
                    vodStatsTracker.setOffline(false)
                    vodStatsTracker.onPlaybackReady()
                    syncVodLinesFromManager()
                    dispatch(VodPlaybackEvent.Ready(sessionGeneration))
                }
                else -> Unit
            }
        }
    }

    private val managerListener = object : PlayerManagerListener {
        override fun onStateChanged(state: com.livetv.android.player.NativePlayerUiState) {
            syncVodLinesFromManager()
            when (val playback = state.playbackState) {
                is PlaybackState.Loading, PlaybackState.Idle -> Unit
                PlaybackState.Buffering -> dispatch(VodPlaybackEvent.Buffering(sessionGeneration))
                PlaybackState.Playing, PlaybackState.Paused -> {
                    dispatch(VodPlaybackEvent.Ready(sessionGeneration))
                    chrome.updatePlayPause(isPaused = !state.isPlaying)
                    chrome.setPlaying(state.isPlaying)
                }
                is PlaybackState.Error -> {
                    handleFailoverError(playback.error)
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
        val context = VodNavigationHolder.takePlayer(intent.getLongExtra(EXTRA_NAV_TOKEN, -1L))
            ?: run {
                finish()
                return
            }
        work = context.work
        ordered = context.ordered
        val selectedRef = context.selectedRef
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
                    vodStatsTracker.onSeekStarted()
                    (binding.vodPlayerView.player as? ExoPlayer)?.seekTo(clamped)
                }

                override fun onPrepareDrawer(requestedTabIndex: Int?) {
                    syncVodLinesFromManager()
                    val plan = VodDrawerChunkPolicy.resolveDrawerHeader(ordered.size, lineCandidates.size)
                    activeDrawerTab = when {
                        requestedTabIndex == TAB_LINES && lineCandidates.size > 1 -> VodDrawerTab.LINES
                        requestedTabIndex == TAB_EPISODES && ordered.size > 1 -> VodDrawerTab.EPISODES
                        else -> plan.defaultTab
                    }
                    renderDrawerContent(resetToActiveChunk = true)
                }

                override fun onSelectDrawerPrimaryTab(tabIndex: Int) {
                    val nextTab = if (tabIndex == TAB_LINES) VodDrawerTab.LINES else VodDrawerTab.EPISODES
                    if (nextTab == VodDrawerTab.LINES && lineCandidates.size <= 1) return
                    if (nextTab == VodDrawerTab.EPISODES && ordered.size <= 1) return
                    if (nextTab == activeDrawerTab) return
                    activeDrawerTab = nextTab
                    renderDrawerContent(resetToActiveChunk = true)
                }

                override fun onSelectEpisodeSegment(segmentIndex: Int) {
                    selectedSegmentIndex = segmentIndex
                    renderDrawerContent(resetToActiveChunk = false)
                }

                override fun onVodModeClick() {
                    val activity = this@VodPlayerActivity
                    val autoLabel = if (observedQualityLabel.isBlank()) {
                        activity.getString(R.string.player_vod_mode_auto)
                    } else {
                        activity.getString(R.string.player_vod_mode_auto_quality, observedQualityLabel)
                    }
                    val lines = lineCandidates
                    val labels = listOf(autoLabel) + lines.indices.map { index ->
                        activity.getString(R.string.player_vod_line_fallback, index + 1)
                    }
                    android.app.AlertDialog.Builder(activity)
                        .setTitle(R.string.player_cd_vod_source_mode)
                        .setItems(labels.toTypedArray()) { _, which ->
                            if (which == 0) {
                                failoverController.restoreAuto()
                                sourceModeAuto = true
                                updateVodModeLabel()
                            } else if (which - 1 in lines.indices) {
                                val index = which - 1
                                failoverController.switchToManual(providerIdOf(lines[index]))
                                switchLine(
                                    index,
                                    lines[index],
                                    manual = true,
                                    startPositionMs = failoverSurface.currentPositionMs(),
                                )
                                updateVodModeLabel()
                            }
                        }
                        .show()
                }
            },
        )
        chrome.setVodDrawerAdapter(drawerAdapter)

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

        val qualityStore = VodHostWiring.qualityStore(applicationContext)
        failoverController = VodPlaybackFailoverController(
            selector = VodAutoSourceSelector(qualityStore),
            qualityStore = qualityStore,
            surface = failoverSurface,
            clockMs = { SystemClock.elapsedRealtime() },
            negativeCache = VodHostWiring.lineNegativeCache,
        )
        failoverController.setStatusListener { status -> applyFailoverStatus(status) }

        binding.vodPlayerView.player = null
        playerManager.onPlayerChanged = { exo ->
            binding.vodPlayerView.player = exo
            exo?.addListener(exoPlayerListener)
            exo?.addAnalyticsListener(failoverAnalyticsListener)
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
        binding.vodNextEpisode.setOnClickListener { moveToEpisode(currentIndex + 1) }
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
                    if (state.view == VodPlaybackViewState.ENDED) return true
                    if (chrome.isDrawerOpen) return true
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
                                chrome.showHudMeter(
                                    MobilePlayerChromeController.HudIcon.VOLUME,
                                    percent,
                                )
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

    private fun flushVodPlayedDuration() {
        val total = vodStatsTracker.flushPlayed()
        if (::failoverController.isInitialized) {
            failoverController.observePlayedDuration(total)
        }
    }

    private fun isNetworkOffline(): Boolean = runCatching {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
        val network = manager.activeNetwork ?: return@runCatching true
        val capabilities = manager.getNetworkCapabilities(network) ?: return@runCatching true
        !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(false)

    private fun playCurrent() {
        if (currentIndex !in ordered.indices) return
        flushVodPlayedDuration()
        vodStatsTracker.resetForNewPlayback(resetTotal = true)
        playerPlaybackState = Player.STATE_IDLE
        sessionGeneration++
        state = VodPlaybackUiReducer.initial(sessionGeneration)
        lastRenderedView = null
        lineCandidates = emptyList()
        activeLineIndex = -1
        observedQualityLabel = ""
        sourceModeAuto = true
        playStartedAtMs = SystemClock.elapsedRealtime()
        updateVodModeLabel()
        chrome.hideError()
        chrome.setVodProgress(positionMs = null, durationMs = null)
        dispatch(VodPlaybackEvent.LoadStarted(sessionGeneration))

        val ref = ordered[currentIndex].ref
        playerManager.playVod(ref, VodHostWiring.resolverFor(ref.siteKey), null)

        syncHeaderAndTransport()
        chrome.showControls(animate = false)
        render()
    }

    private fun syncHeaderAndTransport() {
        chrome.setTitle(work.title)
        val episodeTitle = ordered.getOrNull(currentIndex)?.title
        val capsuleLabel = VodDrawerChunkPolicy.formatTopCapsuleLabel(
            episodeTitle = episodeTitle,
            episodeCount = ordered.size,
            lineIndex = activeLineIndex,
            lineCount = lineCandidates.size,
        )
        chrome.setVodDrawerEntry(capsuleLabel != null, capsuleLabel.orEmpty())

        val errorActionVisible = lineCandidates.size > 1 || ordered.size > 1
        val errorActionLabel = when {
            lineCandidates.size > 1 -> getString(R.string.vod_action_switch_line)
            ordered.size > 1 -> getString(R.string.vod_action_episodes)
            else -> null
        }
        val errorTab = if (lineCandidates.size > 1) TAB_LINES else TAB_EPISODES
        chrome.setVodErrorSecondaryAction(errorActionVisible, errorActionLabel, errorTab)

        chrome.setVodNextEpisodeVisible(
            VodDrawerChunkPolicy.shouldShowNextEpisode(ordered.size, currentIndex),
        )
        updateVodModeLabel()
    }

    private fun updateVodModeLabel() {
        val label = if (!sourceModeAuto) {
            getString(R.string.player_vod_mode_manual)
        } else if (observedQualityLabel.isBlank()) {
            getString(R.string.player_vod_mode_auto)
        } else {
            getString(R.string.player_vod_mode_auto_quality, observedQualityLabel)
        }
        chrome.setVodModeLabel(label)
    }

    private fun applyFailoverStatus(status: VodPlaybackStatus) {
        runOnUiThread {
            sourceModeAuto = status.mode == VodPlaybackMode.AUTO
            observedQualityLabel = status.qualityLabel
                ?.takeIf { it.isNotBlank() && it != VodPlaybackFailoverController.QUALITY_LABEL_AUTO }
                .orEmpty()
            updateVodModeLabel()
            status.notice?.let {
                chrome.showHudText(it)
                binding.root.post { failoverController.clearNotice() }
            }
        }
    }

    private fun syncFailoverPool() {
        if (lineCandidates.isEmpty()) return
        val ref = ordered.getOrNull(currentIndex)?.ref ?: return
        val providerIds = lineCandidates.map(::providerIdOf)
        val candidates = lineCandidates.mapIndexed { index, line ->
            VodAutoSourceCandidate(
                siteKey = ref.siteKey,
                providerId = providerIds[index],
                sourceId = ref.sourceId.ifBlank { "source" },
                mediaUrl = line.url,
                matchStatus = VodMatchStatus.EXACT_MATCH,
            )
        }
        val activeIndex = activeLineIndex.coerceIn(0, candidates.lastIndex)
        failoverController.beginPlayback(
            candidates[activeIndex],
            candidates,
            failoverSurface.currentDurationMs(),
        )
        val siteGeneration = VodHostWiring.generationTracker.beginRequest(ref.siteKey)
        val sessionKey = VodKeys.sessionKey(ref, providerIds[activeIndex], VodHostWiring.policyStampFor(ref.siteKey))
        playerManager.configureVodOneShot(
            handoff = VodHostWiring.oneShotManifestHandoff,
            generation = siteGeneration,
            sessionKey = sessionKey,
        )
        VodHostWiring.prepareAutoSource(ref, candidates) { outcome ->
            if (outcome is VodPreparationOutcome.Success) {
                val readyIndex = candidates.indexOfFirst { it.providerId == outcome.candidate.providerId }
                if (readyIndex >= 0) {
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
    }

    private fun handleFailoverError(error: PlaybackError) {
        vodStatsTracker.onPlaybackError()
        val siteError: VodSiteError = when (error) {
            is PlaybackError.HttpStatus -> VodSiteError.HttpStatus(
                error.code,
                VodRequestStage.MEDIA,
            )
            PlaybackError.Network -> VodSiteError.NetworkUnavailable
            PlaybackError.Timeout -> VodSiteError.Timeout(VodRequestStage.MEDIA)
            PlaybackError.SourceParsing ->
                VodSiteError.ContractMismatch(VodRequestStage.MEDIA, "playlist")
            is PlaybackError.Unknown ->
                VodSiteError.ContractMismatch(VodRequestStage.MEDIA, "player")
        }
        val trigger = when (error) {
            is PlaybackError.HttpStatus ->
                VodPlaybackSwitchTrigger.UNRECOVERABLE_HTTP_OR_NETWORK
            PlaybackError.Network -> VodPlaybackSwitchTrigger.UNRECOVERABLE_HTTP_OR_NETWORK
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
                alreadyRefetched = failoverRefetchGeneration > 0L,
                positionMs = failoverSurface.currentPositionMs(),
                newDurationMs = failoverSurface.currentDurationMs(),
                timelineEvidenceVerified = false,
                nowMs = SystemClock.elapsedRealtime(),
            ),
        )
        if (decision is VodFailoverDecision.RefetchedSameSource) {
            sessionGeneration = decision.generation
        }
    }

    private fun handleDrawerRowClick(targetIndex: Int) {
        when (activeDrawerTab) {
            VodDrawerTab.EPISODES -> {
                if (targetIndex == currentIndex && state.view != VodPlaybackViewState.FATAL) {
                    chrome.closeDrawer(restoreControls = false)
                } else {
                    moveToEpisode(targetIndex)
                }
            }
            VodDrawerTab.LINES -> {
                val candidate = lineCandidates.getOrNull(targetIndex) ?: return
                if (targetIndex == activeLineIndex && state.view != VodPlaybackViewState.FATAL) {
                    chrome.closeDrawer(restoreControls = false)
                } else {
                    switchLine(targetIndex, candidate)
                }
            }
        }
    }

    private fun renderDrawerContent(resetToActiveChunk: Boolean) {
        val plan = VodDrawerChunkPolicy.resolveDrawerHeader(ordered.size, lineCandidates.size)
        val activeTabIdx = if (activeDrawerTab == VodDrawerTab.LINES) TAB_LINES else TAB_EPISODES
        chrome.setVodDrawerPrimaryTabs(plan.showTabSwitcher, activeTabIdx)

        if (activeDrawerTab == VodDrawerTab.LINES) {
            chrome.setVodDrawerSegments(emptyList(), -1)
            val lineItems = lineCandidates.indices.map { idx ->
                VodDrawerEpisodeItem(
                    episodeIndex = idx,
                    title = "线路 ${idx + 1}",
                    isCurrent = idx == activeLineIndex,
                )
            }
            drawerAdapter.submitItems(lineItems)
            chrome.scrollVodDrawerToPosition(activeLineIndex.coerceAtLeast(0))
            return
        }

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

    private fun syncVodLinesFromManager() {
        val latestLines = playerManager.currentVodLines()
        val latestIdx = playerManager.currentVodLineIndex()
        val changed = latestLines != lineCandidates || latestIdx != activeLineIndex
        lineCandidates = latestLines
        activeLineIndex = latestIdx
        if (changed) {
            syncHeaderAndTransport()
            syncFailoverPool()
            if (chrome.isDrawerOpen && activeDrawerTab == VodDrawerTab.LINES) {
                renderDrawerContent(resetToActiveChunk = false)
            }
        }
    }

    private fun moveToEpisode(index: Int) {
        if (index !in ordered.indices) return
        currentIndex = index
        chrome.closeDrawer(restoreControls = false)
        playCurrent()
    }

    private fun providerIdOf(candidate: VodLineCandidate): String {
        val ref = ordered.getOrNull(currentIndex)?.ref
        val explicit = ref?.providerId?.takeIf { it.isNotBlank() }
        val index = lineCandidates.indexOf(candidate).coerceAtLeast(0)
        return explicit ?: listOf(
            ref?.siteKey.orEmpty(),
            ref?.sourceId.orEmpty(),
            ref?.episodeId.orEmpty(),
            index.toString(),
        ).filter { it.isNotBlank() }.joinToString(":").ifBlank { "line-$index" }
    }

    private fun switchLine(
        index: Int,
        candidate: VodLineCandidate,
        manual: Boolean = true,
        startPositionMs: Long? = null,
    ) {
        if (index == activeLineIndex && startPositionMs == null) return
        flushVodPlayedDuration()
        vodStatsTracker.resetForNewPlayback(resetTotal = true)
        playerPlaybackState = Player.STATE_IDLE
        if (manual) sourceModeAuto = false
        activeLineIndex = index
        if (startPositionMs != null) {
            val ref = ordered.getOrNull(currentIndex)?.ref ?: return
            playerManager.playVod(ref, VodHostWiring.resolverFor(ref.siteKey), startPositionMs)
        } else {
            playerManager.switchVodLine(candidate.url)
        }
        syncVodLinesFromManager()
        syncHeaderAndTransport()
        if (chrome.isDrawerOpen && activeDrawerTab == VodDrawerTab.LINES) {
            renderDrawerContent(resetToActiveChunk = false)
        }
        dispatch(VodPlaybackEvent.Buffering(sessionGeneration))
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
            else -> {
                binding.vodEndedPanel.visibility = View.GONE
            }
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
        if (::binding.isInitialized && ::playerManager.isInitialized) {
            val exo = binding.vodPlayerView.player as? ExoPlayer
            if (exo?.isPlaying == true) {
                val total = vodStatsTracker.onPlayingChanged(
                    playing = true,
                    bufferingHint = exo.playbackState == Player.STATE_BUFFERING,
                )
                if (::failoverController.isInitialized) {
                    failoverController.observePlayedDuration(total)
                }
            }
        }
    }

    override fun onStop() {
        flushVodPlayedDuration()
        vodStatsTracker.onHostStopped()
        super.onStop()
    }

    override fun onDestroy() {
        flushVodPlayedDuration()
        vodStatsTracker.onHostStopped()
        progressJob?.cancel()
        if (::chrome.isInitialized) {
            chrome.release()
        }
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
        private const val TAB_LINES = 1
        const val EXTRA_NAV_TOKEN = "com.livetv.android.ui.vod.NAV_TOKEN"

        fun createIntent(context: Context, navToken: Long): Intent =
            Intent(context, VodPlayerActivity::class.java).putExtra(EXTRA_NAV_TOKEN, navToken)
    }
}
