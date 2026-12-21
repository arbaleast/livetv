package com.livetv.android.ui.vod

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Bundle
import android.os.SystemClock
import android.view.GestureDetector
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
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
import androidx.recyclerview.widget.GridLayoutManager
import com.livetv.android.LiveTvApplication
import com.livetv.android.R
import com.livetv.android.databinding.ActivityVodPlayerBinding
import com.livetv.android.databinding.ItemVodEpisodeBinding
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.perf.PlaybackPerfRecorder
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodLineCandidate
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.ui.VodBackAction
import com.livetv.android.domain.vod.ui.VodBackLayer
import com.livetv.android.domain.vod.ui.VodBackStackPolicy
import com.livetv.android.domain.vod.ui.VodEndedAction
import com.livetv.android.domain.vod.ui.VodEndedPolicy
import com.livetv.android.domain.vod.ui.VodMobileGesture
import com.livetv.android.domain.vod.ui.VodMobileGesturePolicy
import com.livetv.android.domain.vod.ui.VodPlaybackEvent
import com.livetv.android.domain.vod.ui.VodPlaybackUiReducer
import com.livetv.android.domain.vod.ui.VodPlaybackUiState
import com.livetv.android.domain.vod.ui.VodPlaybackViewState
import com.livetv.android.domain.vod.ui.VodRetryTextPolicy
import com.livetv.android.player.PlaybackError
import com.livetv.android.player.PlaybackState
import com.livetv.android.player.PlayerEvent
import com.livetv.android.player.PlayerManager
import com.livetv.android.player.PlayerManagerListener
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * L3 VOD 播放页（ui/vod，Cinematic Broadcast 视觉规格）。
 *
 * 会话世代、重解析、切线与播放器生命周期严格归属 P1/P3（[PlayerManager]）；
 * 本页只消费状态快照、归约 [VodPlaybackUiReducer] 展示态、并直接复用
 * [PlayerManager.currentVodLines] / [PlayerManager.switchVodLine] 完成播中切线。
 * 顶栏与底栏共享显隐态与自动隐藏计时；竖屏底部升起、横屏右侧滑入暗玻璃抽屉，旋转期间不断流。
 */
class VodPlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVodPlayerBinding
    private lateinit var work: VodWorkSummary
    private lateinit var ordered: List<VodEpisode>
    private lateinit var playerManager: PlayerManager
    private lateinit var gestureDetector: GestureDetector

    private val drawerEpisodeAdapter: VodEpisodeAdapter by lazy {
        VodEpisodeAdapter { episode ->
            val idx = ordered.indexOfFirst { it.ref == episode.ref }
            if (idx >= 0) moveToEpisode(idx)
        }
    }
    private var episodeSpacingDecoration: VodGridSpacingDecoration? = null

    private var currentIndex: Int = 0
    private var sessionGeneration: Long = 0L
    private var state: VodPlaybackUiState = VodPlaybackUiReducer.initial(0L)
    private var progressJob: Job? = null
    private var autoHideJob: Job? = null
    private var seekingByUser = false
    private var fullscreen = false

    private var safeLeftPx = 0
    private var safeTopPx = 0
    private var safeRightPx = 0
    private var safeBottomPx = 0

    /** 当前活跃会话的有序候选线路快照与索引（直接源自 PlayerManager）。 */
    private var lineCandidates: List<VodLineCandidate> = emptyList()
    private var activeLineIndex: Int = -1

    private val exoPlayerListener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            dispatch(VodPlaybackEvent.FirstFrame(sessionGeneration))
            syncVodLinesFromManager()
            scheduleAutoHide()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_ENDED -> {
                    cancelAutoHide()
                    dispatch(VodPlaybackEvent.Ended(sessionGeneration))
                }
                Player.STATE_BUFFERING -> dispatch(VodPlaybackEvent.Buffering(sessionGeneration))
                Player.STATE_READY -> {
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
                    syncPlayPauseIcon(state.isPlaying)
                    if (state.isPlaying) scheduleAutoHide() else cancelAutoHide()
                }
                is PlaybackState.Error -> {
                    if (playback.fatal) {
                        cancelAutoHide()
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

        binding = ActivityVodPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        fullscreen = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        applySystemBars(fullscreen)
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

        binding.vodPlayerView.player = null
        playerManager.onPlayerChanged = { exo ->
            binding.vodPlayerView.player = exo
            exo?.addListener(exoPlayerListener)
        }
        playerManager.start(null)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = handleBack()
            },
        )

        setupDrawers()
        bindControls()
        bindGestures()
        renderHeader()
        playCurrent()
        startProgressLoop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        fullscreen = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        applySystemBars(fullscreen)
        ViewCompat.requestApplyInsets(binding.vodPlayerRoot)
        positionDrawersForOrientation()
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
        val topBaseStart = binding.vodTopBar.paddingStart
        val topBaseTop = binding.vodTopBar.paddingTop
        val topBaseEnd = binding.vodTopBar.paddingEnd
        val topBaseBottom = binding.vodTopBar.paddingBottom
        val bottomBaseStart = binding.vodControlBar.paddingStart
        val bottomBaseTop = binding.vodControlBar.paddingTop
        val bottomBaseEnd = binding.vodControlBar.paddingEnd
        val bottomBaseBottom = binding.vodControlBar.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.vodPlayerRoot) { _, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            safeLeftPx = safe.left
            safeTopPx = safe.top
            safeRightPx = safe.right
            safeBottomPx = safe.bottom

            binding.vodTopBar.setPaddingRelative(
                topBaseStart + safe.left,
                topBaseTop + safe.top,
                topBaseEnd + safe.right,
                topBaseBottom,
            )
            binding.vodControlBar.setPaddingRelative(
                bottomBaseStart + safe.left,
                bottomBaseTop,
                bottomBaseEnd + safe.right,
                bottomBaseBottom + safe.bottom,
            )
            positionDrawersForOrientation()
            insets
        }
        ViewCompat.requestApplyInsets(binding.vodPlayerRoot)
    }

    private fun setupDrawers() {
        binding.vodDrawerEpisodeRecycler.adapter = drawerEpisodeAdapter
        positionDrawersForOrientation()
    }

    /** 顶栏纯片名与集数副标：多集呈现「作品名 · 第NN集」，单集电影仅展示片名。 */
    private fun renderHeader() {
        binding.vodWorkTitle.text = work.title
        val episodeTitle = if (ordered.size > 1) ordered.getOrNull(currentIndex)?.title.orEmpty() else ""
        if (episodeTitle.isNotBlank()) {
            binding.vodEpisodeSubtitle.text = "· $episodeTitle"
            binding.vodEpisodeSubtitle.visibility = View.VISIBLE
        } else {
            binding.vodEpisodeSubtitle.text = ""
            binding.vodEpisodeSubtitle.visibility = View.GONE
        }
    }

    private fun bindControls() {
        binding.vodPlayerBack.setOnClickListener { handleBack() }
        binding.vodPlayPause.setOnClickListener {
            playerManager.togglePlayPause()
            scheduleAutoHide()
        }
        binding.vodSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = Unit
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                seekingByUser = true
                if (VodMobileGesturePolicy.controlAutoHidePaused(VodMobileGesture.SEEK_DRAG)) {
                    cancelAutoHide()
                }
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                seekingByUser = false
                val duration = state.durationMs
                if (duration != null && duration > 0L) {
                    val target = VodPlaybackUiReducer.clampSeek(
                        seekBar?.progress?.toLong() ?: 0L,
                        duration,
                    ) ?: 0L
                    (binding.vodPlayerView.player as? ExoPlayer)?.seekTo(target)
                }
                scheduleAutoHide()
            }
        })
        binding.vodEpisodeEntry.setOnClickListener { openEpisodeDrawer() }
        binding.vodLineEntry.setOnClickListener { openLineDrawer() }
        binding.vodFullscreenEntry.setOnClickListener { toggleFullscreen() }
        binding.vodNextEpisode.setOnClickListener { moveToEpisode(currentIndex + 1) }
        binding.vodReplay.setOnClickListener { playCurrent() }
        binding.vodBackToDetail.setOnClickListener { finish() }
        binding.vodErrorRetry.setOnClickListener { playCurrent() }
        binding.vodErrorSwitchLine.setOnClickListener { openLineDrawer() }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindGestures() {
        gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (VodMobileGesturePolicy.isBlockedByPanel(
                            VodPlaybackUiReducer.isDrawerOpen(state),
                            VodMobileGesture.SINGLE_TAP,
                        )
                    ) {
                        return true
                    }
                    toggleControls()
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (VodMobileGesturePolicy.isBlockedByPanel(
                            VodPlaybackUiReducer.isDrawerOpen(state),
                            VodMobileGesture.DOUBLE_TAP,
                        )
                    ) {
                        return true
                    }
                    playerManager.togglePlayPause()
                    return true
                }
            },
        )
        binding.vodPlayerView.setOnTouchListener { _, event ->
            if (VodPlaybackUiReducer.isDrawerOpen(state)) return@setOnTouchListener true
            gestureDetector.onTouchEvent(event)
            true
        }
        binding.vodDrawerBackdrop.setOnClickListener {
            if (VodPlaybackUiReducer.isDrawerOpen(state)) {
                dispatch(VodPlaybackEvent.CloseDrawers(sessionGeneration))
                scheduleAutoHide()
            }
        }
        binding.vodEpisodeDrawer.setOnClickListener { /* 阻止透传到遮罩关闭 */ }
        binding.vodLineDrawer.setOnClickListener { /* 阻止透传到遮罩关闭 */ }
    }

    private fun playCurrent() {
        if (currentIndex !in ordered.indices) return
        sessionGeneration++
        state = VodPlaybackUiReducer.initial(sessionGeneration)
        lineCandidates = emptyList()
        activeLineIndex = -1
        dispatch(VodPlaybackEvent.LoadStarted(sessionGeneration))
        val ref = ordered[currentIndex].ref
        playerManager.playVod(ref, VodHostWiring.sessionResolver, null)
        refreshEntryVisibility()
        renderHeader()
        render()
        scheduleAutoHide()
    }

    private fun syncVodLinesFromManager() {
        val latestLines = playerManager.currentVodLines()
        val latestIdx = playerManager.currentVodLineIndex()
        val changed = latestLines != lineCandidates || latestIdx != activeLineIndex
        lineCandidates = latestLines
        activeLineIndex = latestIdx
        if (changed) {
            refreshEntryVisibility()
            if (state.lineDrawerOpen) populateLineList()
        }
    }

    private fun moveToEpisode(index: Int) {
        if (index !in ordered.indices) return
        currentIndex = index
        dispatch(VodPlaybackEvent.CloseDrawers(sessionGeneration))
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
                if (exo != null && state.view != VodPlaybackViewState.ENDED) {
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

    // ---- 控制层显隐与自动隐藏 ----

    private fun toggleControls() {
        val visible = !state.controlsVisible
        dispatch(VodPlaybackEvent.ControlsVisibility(sessionGeneration, visible))
        if (visible) scheduleAutoHide() else cancelAutoHide()
    }

    private fun cancelAutoHide() {
        autoHideJob?.cancel()
        autoHideJob = null
    }

    private fun scheduleAutoHide() {
        cancelAutoHide()
        if (!state.controlsVisible || VodPlaybackUiReducer.isDrawerOpen(state) || seekingByUser) return
        if (state.view == VodPlaybackViewState.FATAL || state.view == VodPlaybackViewState.ENDED) return
        val exo = binding.vodPlayerView.player as? ExoPlayer
        if (exo != null && !exo.isPlaying) return
        autoHideJob = lifecycleScope.launch {
            delay(CONTROLS_AUTO_HIDE_MS)
            if (isActive && state.controlsVisible && !seekingByUser && !VodPlaybackUiReducer.isDrawerOpen(state)) {
                dispatch(VodPlaybackEvent.ControlsVisibility(sessionGeneration, false))
            }
        }
    }

    // ---- 选集 / 线路抽屉 ----

    private fun openEpisodeDrawer() {
        if (!VodPlaybackUiReducer.episodeEntryVisible(ordered.size)) return
        binding.vodDrawerEpisodeMeta.text = "共 ${ordered.size} 集"
        drawerEpisodeAdapter.submitList(ordered)
        drawerEpisodeAdapter.setSelected(ordered.getOrNull(currentIndex)?.ref)
        positionDrawersForOrientation()
        dispatch(VodPlaybackEvent.OpenEpisodeDrawer(sessionGeneration, currentIndex))
        cancelAutoHide()
    }

    private fun openLineDrawer() {
        syncVodLinesFromManager()
        if (!VodPlaybackUiReducer.lineEntryVisible(lineCandidates.size)) return
        populateLineList()
        positionDrawersForOrientation()
        dispatch(VodPlaybackEvent.OpenLineDrawer(sessionGeneration, activeLineIndex))
        cancelAutoHide()
    }

    private fun populateLineList() {
        val container = binding.vodLineList
        container.removeAllViews()
        binding.vodDrawerLineMeta.text = "共 ${lineCandidates.size} 条可用线路"
        val inflater = LayoutInflater.from(this)
        val gapPx = dpToPx(DRAWER_CELL_GAP_DP)
        lineCandidates.forEachIndexed { index, candidate ->
            val cellBinding = ItemVodEpisodeBinding.inflate(inflater, container, false)
            val isCurrent = index == activeLineIndex
            cellBinding.vodEpisodeText.text = if (isCurrent) "线路 ${index + 1} · 当前" else "线路 ${index + 1}"
            cellBinding.vodEpisodeText.isSelected = isCurrent
            cellBinding.vodEpisodeText.setOnClickListener { switchLine(index, candidate) }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                if (index > 0) topMargin = gapPx
            }
            container.addView(cellBinding.root, lp)
        }
    }

    /** 手动切线：复用 PlayerManager.switchVodLine，同集续播、递增加载世代、不重建会话。 */
    private fun switchLine(index: Int, candidate: VodLineCandidate) {
        dispatch(VodPlaybackEvent.CloseDrawers(sessionGeneration))
        if (index == activeLineIndex) {
            scheduleAutoHide()
            return
        }
        playerManager.switchVodLine(candidate.url)
        syncVodLinesFromManager()
        dispatch(VodPlaybackEvent.Buffering(sessionGeneration))
        scheduleAutoHide()
    }

    /** 竖屏底部升起、横屏右侧滑入，按方向调整抽屉位置与选集列数，不重建播放器。 */
    private fun positionDrawersForOrientation() {
        val landscape = fullscreen ||
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val marginPx = dpToPx(DRAWER_MARGIN_DP)
        val padPx = dpToPx(DRAWER_PADDING_DP)
        val drawerMaxBottomH = (resources.displayMetrics.heightPixels * 0.45f).roundToInt()

        for (drawer in listOf(binding.vodEpisodeDrawer, binding.vodLineDrawer)) {
            val lp = drawer.layoutParams as FrameLayout.LayoutParams
            if (landscape) {
                lp.gravity = Gravity.END or Gravity.CENTER_VERTICAL
                lp.width = resources.getDimensionPixelSize(R.dimen.cb_drawer_panel_max_width)
                lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                lp.setMargins(0, marginPx + safeTopPx, marginPx + safeRightPx, marginPx + safeBottomPx)
                drawer.setPadding(padPx, padPx, padPx, padPx)
            } else {
                lp.gravity = Gravity.BOTTOM
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                lp.setMargins(marginPx + safeLeftPx, 0, marginPx + safeRightPx, marginPx + safeBottomPx)
                drawer.setPadding(padPx, padPx, padPx, padPx)
            }
            drawer.layoutParams = lp
        }

        val epSpan = if (landscape) DRAWER_EPISODE_SPAN_LANDSCAPE else DRAWER_EPISODE_SPAN_PORTRAIT
        val rv = binding.vodDrawerEpisodeRecycler
        val currentLm = rv.layoutManager as? GridLayoutManager
        if (currentLm == null || currentLm.spanCount != epSpan) {
            rv.layoutManager = GridLayoutManager(this, epSpan)
            episodeSpacingDecoration?.let { rv.removeItemDecoration(it) }
            val deco = VodGridSpacingDecoration(epSpan, dpToPx(DRAWER_CELL_GAP_DP))
            rv.addItemDecoration(deco)
            episodeSpacingDecoration = deco
        }
        val rvLp = rv.layoutParams
        rvLp.height = if (landscape) ViewGroup.LayoutParams.MATCH_PARENT else drawerMaxBottomH.coerceAtMost(dpToPx(240))
        rv.layoutParams = rvLp
    }

    private fun toggleFullscreen() {
        fullscreen = !fullscreen
        requestedOrientation = if (fullscreen) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        applySystemBars(fullscreen)
        scheduleAutoHide()
    }

    /** 底栏快捷入口零死按钮：单集隐藏选集、单线隐藏线路，全屏始终可见。 */
    private fun refreshEntryVisibility() {
        val multiEpisode = VodPlaybackUiReducer.episodeEntryVisible(ordered.size)
        val multiLine = VodPlaybackUiReducer.lineEntryVisible(lineCandidates.size)
        binding.vodEpisodeEntry.visibility = if (multiEpisode) View.VISIBLE else View.GONE
        binding.vodLineEntry.visibility = if (multiLine) View.VISIBLE else View.GONE
        binding.vodLineEntry.text = if (activeLineIndex >= 0) "线路 ${activeLineIndex + 1}" else "线路"
        binding.vodErrorSwitchLine.visibility = if (multiLine) View.VISIBLE else View.GONE
    }

    // ---- 渲染 ----

    private fun render() {
        renderControls()
        renderLoading()
        renderDrawer()
        renderProgress()
    }

    private fun renderControls() {
        val visible = state.controlsVisible &&
            !VodPlaybackUiReducer.isDrawerOpen(state) &&
            state.view != VodPlaybackViewState.FATAL &&
            state.view != VodPlaybackViewState.ENDED
        binding.vodTopBar.visibility = if (visible) View.VISIBLE else View.GONE
        binding.vodControlBar.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun renderLoading() {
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

        when (state.view) {
            VodPlaybackViewState.FATAL -> {
                binding.vodPlayerHint.text = VodRetryTextPolicy.textFor(state.fatalError)
                binding.vodErrorCard.visibility = View.VISIBLE
                binding.vodEndedPanel.visibility = View.GONE
            }
            VodPlaybackViewState.ENDED -> {
                binding.vodErrorCard.visibility = View.GONE
                binding.vodEndedPanel.visibility = View.VISIBLE
                renderEndedPanel()
            }
            else -> {
                binding.vodErrorCard.visibility = View.GONE
                binding.vodEndedPanel.visibility = View.GONE
            }
        }
    }

    private fun renderDrawer() {
        val open = VodPlaybackUiReducer.isDrawerOpen(state)
        binding.vodDrawerBackdrop.visibility = if (open) View.VISIBLE else View.GONE
        binding.vodEpisodeDrawer.visibility = if (state.episodeDrawerOpen) View.VISIBLE else View.GONE
        binding.vodLineDrawer.visibility = if (state.lineDrawerOpen) View.VISIBLE else View.GONE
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

    private fun renderProgress() {
        val duration = state.durationMs
        val position = state.positionMs
        if (duration != null && duration > 0L && position != null) {
            binding.vodSeekBar.isEnabled = true
            val maxProgress = duration.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            binding.vodSeekBar.max = maxProgress
            if (!seekingByUser) {
                binding.vodSeekBar.progress = position.coerceAtMost(maxProgress.toLong()).toInt()
            }
            binding.vodProgressText.text = "${formatTime(position)} / ${formatTime(duration)}"
        } else {
            binding.vodSeekBar.isEnabled = false
            binding.vodProgressText.text = "--:--"
        }
    }

    private fun syncPlayPauseIcon(isPlaying: Boolean) {
        binding.vodPlayPause.setImageResource(
            if (isPlaying) R.drawable.ic_player_pause else R.drawable.ic_player_play,
        )
    }

    private fun formatTime(ms: Long): String {
        val totalSeconds = ms / 1000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return "%02d:%02d".format(minutes, seconds)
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

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).roundToInt()

    /** 返回键与顶栏返回钮共用：按 VodBackStackPolicy 抽屉优先退栈，再次返回退回 L2 详情页。 */
    private fun handleBack() {
        val result = VodBackStackPolicy.resolve(
            layer = VodBackLayer.L3_PLAYER,
            episodePanelOpen = state.episodeDrawerOpen,
            controlLayerOpen = false,
            ended = state.view == VodPlaybackViewState.ENDED,
            linePanelOpen = state.lineDrawerOpen,
        )
        when (result.action) {
            VodBackAction.DISMISS_EPISODE_PANEL,
            VodBackAction.DISMISS_LINE_PANEL,
            -> {
                dispatch(VodPlaybackEvent.CloseDrawers(sessionGeneration))
                scheduleAutoHide()
            }
            VodBackAction.DISMISS_CONTROL_LAYER -> {
                dispatch(VodPlaybackEvent.ControlsVisibility(sessionGeneration, false))
                cancelAutoHide()
            }
            VodBackAction.EXIT_PLAYER_TO_DETAIL,
            VodBackAction.BACK_TO_CATALOG,
            VodBackAction.LEAVE_VOD,
            -> finish()
        }
    }

    override fun onDestroy() {
        cancelAutoHide()
        progressJob?.cancel()
        playerManager.onPlayerChanged = null
        playerManager.listener = null
        playerManager.release()
        super.onDestroy()
    }

    companion object {
        private const val PROGRESS_TICK_MS = 500L
        private const val CONTROLS_AUTO_HIDE_MS = 4_000L
        private const val DRAWER_MARGIN_DP = 12
        private const val DRAWER_PADDING_DP = 16
        private const val DRAWER_CELL_GAP_DP = 8
        private const val DRAWER_EPISODE_SPAN_PORTRAIT = 4
        private const val DRAWER_EPISODE_SPAN_LANDSCAPE = 2
        const val EXTRA_NAV_TOKEN = "com.livetv.android.ui.vod.NAV_TOKEN"

        fun createIntent(context: Context, navToken: Long): Intent =
            Intent(context, VodPlayerActivity::class.java).putExtra(EXTRA_NAV_TOKEN, navToken)
    }
}
