package com.livetv.android.ui.mobile

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.AudioManager
import android.os.Build
import android.util.Rational
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import com.livetv.android.R
import com.livetv.android.data.cctv.CctvEpgRepository
import com.livetv.android.domain.epg.CctvEpgResolution
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.model.Channel
import com.livetv.android.domain.stream.RoutingStreamResolver
import com.livetv.android.player.PlaybackState
import com.livetv.android.player.PlayerAction
import com.livetv.android.ui.player.NativePlayerHostActivity
import com.livetv.android.ui.shared.CrossEngineCctvPrecheck
import com.livetv.android.ui.shared.PlayerTransitionAndPipPolicy
import com.livetv.android.ui.shared.PlayerTransitionHelper
import com.livetv.android.ui.shared.PlayerUiPreferences
import com.livetv.android.util.PlayerKeyPolicy
import com.livetv.android.util.PlayerTouchGestureMath
import com.livetv.android.util.HeroFrameCachePolicy
import com.livetv.android.util.VideoEnhanceMode
import com.livetv.android.util.VideoEnhancePolicy
import com.livetv.android.util.VideoEnhanceStatus
import com.livetv.android.webplayer.CctvWebChannel
import kotlin.math.abs

/**
 * 手机 / 平板端原生播放页。
 *
 * 只承接触控端专属部分：共享外框 [MobilePlayerChromeController]、加载遮罩
 * [MobilePlayerLoadingOverlay]、亮度/音量/进度手势、画中画、实时视频信息条、超分与广告静音胶囊、
 * 横竖屏切换；其余（频道解析、切台序列、播放器生命周期、跨引擎切台）全部继承自
 * [NativePlayerHostActivity]。
 */
@androidx.annotation.OptIn(UnstableApi::class)
class MobileNativePlayerActivity : NativePlayerHostActivity() {

    companion object {
        /** 触控端实时视频信息条刷新间隔（毫秒）。 */
        private const val VIDEO_INFO_REFRESH_INTERVAL_MS = 1_000L

        /** 边缘防误触保留宽度（dp），避让系统侧滑返回手势。 */
        private const val EDGE_EXCLUSION_DP = 24
    }

    private var mobileChrome: MobilePlayerChromeController? = null
    private var mobileLoadingOverlay: MobilePlayerLoadingOverlay? = null
    private var heroFrameCache: HeroFrameCache? = null
    private var heroFrameCapture: HeroFrameCapture? = null
    private var heroBaselineRunnable: Runnable? = null

    /**
     * 手机端 EPG 常驻条的切台世代：每次切台递增，只在旧代次回包到达时用于丢弃判断。
     * 不复用遮罩 [MobilePlayerLoadingOverlay.currentGeneration]，因为遮罩在起播 hide 时会自增，
     * 而常驻条需在遮罩退场后继续展示，两者生命周期不同。
     */
    private var epgBarGeneration = 0L

    /** 手机端设备是否支持系统画中画。 */
    private var supportsPip = false

    /** 当前画面比例模式。 */
    private var aspectMode = PlayerTouchGestureMath.AspectMode.FIT

    /** 本机当前频道是否已因致命错误触发过 WebView 兜底，避免同一错误重复切换。 */
    private var cctvFallbackChannelId: String? = null

    private var lastVideoInfoFrames = -1
    private var lastVideoInfoSampleMs = 0L
    private var lastRxBytes = -1L
    private var measuredFps = 0f
    private var measuredSpeedKbps = 0f

    private val videoInfoRefreshRunnable = object : Runnable {
        override fun run() {
            refreshVideoInfoOverlay()
            if (isVideoInfoVisible && !isFinishing && !isDestroyed) {
                binding.root.postDelayed(this, VIDEO_INFO_REFRESH_INTERVAL_MS)
            }
        }
    }

    // ---------------- 宿主钩子 ----------------

    override fun onPrepareWindowTransition(intent: Intent?) {
        supportsPip = PlayerTransitionHelper.supportsPictureInPicture(this)
        PlayerTransitionHelper.applyIncomingNoTransitionIfNeeded(this, intent)
        PlayerTransitionHelper.registerActiveMobilePlayer(this) { dismissForOtherEngine() }
    }

    override fun applyInitialOrientation(intent: Intent?) {
        PlayerTransitionHelper.applyInitialOrientation(this, isTvDevice = false, intent = intent) { requestedOrientation = it }
    }

    override fun onContentViewReady() {
        heroFrameCache = HeroFrameCache(applicationContext)
        heroFrameCapture = heroFrameCache?.let(::HeroFrameCapture)
        setupTouchUi()
    }

    override fun applyWindowInsets(windowInsets: WindowInsetsCompat) {
        mobileChrome?.applyCutoutInsets(windowInsets)
    }

    override fun onIncomingIntent(intent: Intent) {
        PlayerTransitionHelper.applyIncomingNoTransitionIfNeeded(this, intent)
        PlayerTransitionHelper.registerActiveMobilePlayer(this) { dismissForOtherEngine() }
        PlayerTransitionHelper.cancelOrientationRestore(this)
        if (intent.hasExtra(PlayerTransitionAndPipPolicy.EXTRA_PREFERRED_ORIENTATION)) {
            PlayerTransitionHelper.applyInitialOrientation(this, isTvDevice = false, intent = intent) { requestedOrientation = it }
        }
    }

    override fun onCrossEngineFrameIncoming(channelName: String) {
        consumeCrossEngineLastFrame(intent)?.let { crossBitmap ->
            val categoryKey = LoadingCategoryResolver.resolve(
                channelId = currentChannel?.id.orEmpty(),
                channelName = channelName,
                categories = categories,
            )
            mobileLoadingOverlay?.applyCrossEngineLastFrame(
                bitmap = crossBitmap,
                channelName = channelName,
                categoryKey = categoryKey,
            )
        }
    }

    override fun onPlaybackStarting() {
        resetVideoInfoSampling()
    }

    override fun onPlaybackStarted() {
        scheduleVideoInfoRefresh()
    }

    override fun onPlaybackStopping() {
        cancelHeroFrameBaseline()
        binding.root.removeCallbacks(videoInfoRefreshRunnable)
        mobileLoadingOverlay?.hide(animate = false)
    }

    override fun onConfigurationChangedForChrome() {
        mobileChrome?.scrollDrawerToCurrentChannel()
        // 横竖屏切换改变每行卡片数与面板最大高度，展开态需按新尺寸重排。
        mobileChrome?.onConfigurationChangedForEpgGuide()
    }

    override fun onStart() {
        super.onStart()
        mobileChrome?.setEpgGuideForeground(true)
    }

    override fun onStop() {
        // 进后台立即撤销 EPG 面板 tick，避免空转；super.onStop 会停播放器与播放钩子。
        mobileChrome?.setEpgGuideForeground(false)
        super.onStop()
    }

    override fun onPause() {
        // 退场前只发起异步 PixelCopy，不等待回调或落盘，finish() 零阻塞。
        captureHeroFrameBeforeExit()
        super.onPause()
    }

    override fun onReleaseChrome() {
        PlayerTransitionHelper.cancelOrientationRestore(this)
        PlayerTransitionHelper.unregisterActiveMobilePlayer(this)
        cancelHeroFrameBaseline()
        mobileLoadingOverlay?.release()
        mobileLoadingOverlay = null
        mobileChrome?.release()
    }

    // ---------------- Hero 尾帧缓存 ----------------

    /** 首帧稳定播放后轻抓一次基准帧；退场若 Surface 仍有效再补抓一次，均不阻塞主线程。 */
    private fun scheduleHeroFrameBaseline() {
        cancelHeroFrameBaseline()
        val runnable = Runnable {
            heroBaselineRunnable = null
            if (isFinishing || isDestroyed) return@Runnable
            val channelId = currentChannel?.id ?: return@Runnable
            heroFrameCapture?.capture(
                channelId = channelId,
                view = binding.playerView.videoSurfaceView,
                isHealthy = ::isHeroCaptureHealthy,
            )
        }
        heroBaselineRunnable = runnable
        binding.root.postDelayed(runnable, HeroFrameCachePolicy.BASELINE_CAPTURE_DELAY_MS)
    }

    private fun cancelHeroFrameBaseline() {
        heroBaselineRunnable?.let { binding.root.removeCallbacks(it) }
        heroBaselineRunnable = null
    }

    private fun captureHeroFrameBeforeExit() {
        val channelId = currentChannel?.id ?: return
        heroFrameCapture?.capture(
            channelId = channelId,
            view = binding.playerView.videoSurfaceView,
            isHealthy = ::isHeroCaptureHealthy,
        )
    }

    private fun isHeroCaptureHealthy(): Boolean {
        if (!isPlayerManagerInitialized() || isFinishing || isDestroyed || isSwitchingEngine) return false
        return playerManager.playbackState == PlaybackState.Playing
    }

    override fun onAdAutoMutePreferenceLoaded(enabled: Boolean) {
        mobileChrome?.setAdAutoMuteEnabled(enabled)
    }

    override fun onVideoInfoChanged() {
        refreshVideoInfoOverlay()
    }

    override fun resolveInitialVideoEnhanceMode(): VideoEnhanceMode =
        PlayerUiPreferences.getVideoEnhanceMode(this)

    override fun resolveInitialVideoInfoVisible(): Boolean =
        PlayerUiPreferences.isVideoInfoVisible(this)

    override fun updateAutoPipParams() {
        if (!supportsPip || isFinishing || isDestroyed) return
        runCatching { setPictureInPictureParams(buildPipParams()) }
    }

    override fun canRotateTo(channel: Channel): Boolean = true

    // ---------------- 播放控制意图的触控端副作用 ----------------

    /**
     * 触控端播放/暂停：走统一意图 → 刷新按钮图标 → 居中 HUD 文案。
     *
     * 共享外框的播控按钮与双击手势共用这一条路径（改造前两者也调用同一个方法）。
     */
    override fun onPlayPauseRequested() {
        super.onPlayPauseRequested()
        updatePlayPauseButton()
        mobileChrome?.showHudText(
            getString(
                if (playerManager.isPlayWhenReady()) {
                    R.string.player_gesture_resumed
                } else {
                    R.string.player_gesture_paused
                },
            ),
        )
    }

    override fun onToggleFavoriteRequested() = toggleCurrentFavorite()

    override fun onVideoEnhanceRequested(mode: VideoEnhanceMode) {
        videoEnhanceMode = mode
        PlayerUiPreferences.setVideoEnhanceMode(this, mode)
        super.onVideoEnhanceRequested(mode)
        updateVideoEnhanceUi(showHud = true)
        refreshVideoInfoOverlay()
    }

    override fun onAdAutoMuteRequested(enabled: Boolean) {
        PlayerUiPreferences.setAdAutoMuteEnabled(this, enabled)
        super.onAdAutoMuteRequested(enabled)
        mobileChrome?.setAdAutoMuteEnabled(enabled)
        mobileChrome?.showHudText(
            getString(if (enabled) R.string.player_ad_mute_on else R.string.player_ad_mute_off),
        )
    }

    override fun onNoRotatableChannel() {
        showStatus(getString(R.string.player_no_channel), showProgress = false)
    }

    /**
     * cctv1–cctv17 直播走原生；cctv4k 当前因原生 wasm 解密 trap 临时回退 WebView，
     * cctv8k 等不支持原生的频道同样走 WebView 兜底。
     */
    private fun shouldUseCctvWebView(channel: Channel): Boolean =
        RoutingStreamResolver.isCctvWebViewFallback(channel.id)

    override fun onChannelChosen(channel: Channel) {
        if (shouldUseCctvWebView(channel)) {
            switchToCctvWebPlayer(channel)
            return
        }
        switchToChannel(channel)
    }

    override fun onSwitchToChannel(channel: Channel) {
        cancelHeroFrameBaseline()
        val wasPlaying = playerManager.playbackState == PlaybackState.Playing
        currentChannel = channel
        if (cctvFallbackChannelId != channel.id) cctvFallbackChannelId = null
        PlayerUiPreferences.setLastPlayedChannelId(this, channel.id)
        switchHintJob?.cancel()
        hideStatus()
        epgBarGeneration += 1L
        mobileChrome?.dismissAllImmediately()
        // 切台即冻结自动隐藏倒计时，顶栏/底栏同步出，面板相位进入 Switching。
        mobileChrome?.beginChannelSwitch()
        updateOverlayChannelInfo()
        updateFavoriteButton()
        val surfaceView = binding.playerView.videoSurfaceView as? SurfaceView
        val overlay = mobileLoadingOverlay
        if (overlay != null) {
            overlay.beginChannelSwitch(
                surfaceView = surfaceView,
                wasPlaying = wasPlaying,
                inPictureInPicture = isInPictureInPictureMode,
                channelName = channel.name,
                categoryKey = LoadingCategoryResolver.resolve(channel.id, channel.name, categories),
            ) {
                if (!isFinishing && !isDestroyed) {
                    playerManager.switchChannel(channel)
                }
            }
        } else {
            playerManager.switchChannel(channel)
        }
    }

    override fun onChannelPickedFromDrawer(channel: Channel) {
        if (shouldUseCctvWebView(channel)) {
            switchToCctvWebPlayer(channel)
            return
        }
        navigator.locate(channel.id, channel.streamUrl)
        switchToChannel(channel)
        closeDrawer()
    }

    override fun openDrawer() {
        mobileChrome?.openDrawer()
    }

    override fun closeDrawer() {
        mobileChrome?.closeDrawer()
    }

    override fun onCrossEngineSwitchStarted() {
        mobileChrome?.dismissAllImmediately()
    }

    override fun beginCrossEngineHandoff(
        channel: Channel,
        wasPlaying: Boolean,
        inPictureInPicture: Boolean,
        onReady: (Bitmap?) -> Unit,
    ) {
        val overlay = mobileLoadingOverlay
        if (overlay == null) {
            onReady(null)
            return
        }
        overlay.prepareCrossEngineHandoff(
            surfaceView = binding.playerView.videoSurfaceView as? SurfaceView,
            wasPlaying = wasPlaying,
            inPictureInPicture = inPictureInPicture,
            channelName = channel.name,
            categoryKey = LoadingCategoryResolver.resolve(channel.id, channel.name, categories),
        ) { handoffBitmap -> onReady(handoffBitmap) }
    }

    /**
     * 手机加载遮罩的节目信息轻接线：只对有 EPG 源的 CCTV 频道生效。
     *
     * 先同步读进程内缓存，命中即把「正在播 / 接下来播」喂给现成的 [MobilePlayerLoadingOverlay.bindProgramInfo]；
     * 未命中则后台异步抓取并回传，缓存结果与世代一起绑定。世代在发起时捕获，切台后旧台回包
     * 会被遮罩的世代校验丢弃，避免上一频道文案闪回。MGTV / `cctv4k` 等无源频道直接跳过，
     * 界面行为与无 EPG 时完全一致。
     */
    private fun refreshProgramInfo(channel: Channel) {
        val overlay = mobileLoadingOverlay ?: return
        val epgId = channel.epgId.trim()
        if (epgId.isEmpty() || epgId == CctvEpgRepository.SKIP_EPG_ID) return
        val repository = app.cctvEpgRepository
        val overlayGeneration = overlay.currentGeneration()
        val barGeneration = epgBarGeneration

        fun bind(resolution: CctvEpgResolution) {
            if (isFinishing || isDestroyed) return
            val nowPlaying = (resolution as? CctvEpgResolution.Playing)?.program?.title
            val nextProgram = (resolution as? CctvEpgResolution.Playing)?.next?.title
            // 遮罩世代随起播 hide 自增，只用于过渡期文案；世代失效时遮罩自行丢弃。
            overlay.bindProgramInfo(nowPlaying, nextProgram, overlayGeneration)
            // 完整节目流绑定当前世代的全量列表与频道名。世代过期时仍更新内存，
            // 但由控制器按 Loading 判定保持面板 GONE，旧台回包不会唤醒面板。
            mobileChrome?.bindEpgGuide(
                programs = repository.currentPrograms(epgId),
                channelName = channel.name,
                epgId = epgId,
                generationCurrent = barGeneration == epgBarGeneration,
                requestComplete = true,
            )
        }

        // 先同步读缓存：命中即显示，缺失也先按「整条隐藏」落一次，避免残留上一台。
        bind(repository.resolveNow(epgId))
        // 未命中时后台抓取；命中或失败都不阻塞主线程，界面行为幂等。
        repository.refreshAsync(epgId) { resolution ->
            binding.root.post { bind(resolution) }
        }
    }

    // ---------------- 触控状态渲染 ----------------

    override fun renderPlaybackState(state: PlaybackState) {
        when (state) {
            PlaybackState.Idle -> {
                switchHintJob?.cancel()
                hideStatus()
                mobileLoadingOverlay?.onPlaybackTransientPauseOrIdle()
                binding.errorText.visibility = View.GONE
                mobileChrome?.hideError()
            }

            PlaybackState.Loading -> {
                mobileChrome?.hideError()
                hideStatus()
                if (!isInPictureInPictureMode) {
                    val ch = currentChannel
                    mobileLoadingOverlay?.showMgtvLoading(
                        channelName = ch?.name.orEmpty(),
                        categoryKey = if (ch != null) {
                            LoadingCategoryResolver.resolve(ch.id, ch.name, categories)
                        } else {
                            LoadingCategoryKey.OTHER
                        },
                    )
                    if (ch != null) refreshProgramInfo(ch)
                    // 遮罩显示期间冻结自动隐藏倒计时，待起播遮罩退场再完整重置。
                    mobileChrome?.onLoadingOverlayShown()
                }
            }

            PlaybackState.Buffering -> {
                mobileChrome?.hideError()
                hideStatus()
                if (!isInPictureInPictureMode) {
                    mobileLoadingOverlay?.showMgtvBuffering(getString(R.string.player_buffering))
                }
            }

            PlaybackState.Playing -> {
                switchHintJob?.cancel()
                hideStatus()
                mobileLoadingOverlay?.hide(animate = true)
                binding.errorText.visibility = View.GONE
                mobileChrome?.hideError()
                // 起播且遮罩退场：Switching→Visible 并重置完整 3.5 秒倒计时。
                mobileChrome?.onLoadingOverlayHidden()
                mobileChrome?.markPlaybackReady()
                app.loadingCopyRepository.refreshIfNeededAsync()
                scheduleHeroFrameBaseline()
            }

            PlaybackState.Paused -> {
                switchHintJob?.cancel()
                hideStatus()
                mobileLoadingOverlay?.onPlaybackTransientPauseOrIdle()
                binding.errorText.visibility = View.GONE
                mobileChrome?.hideError()
            }

            is PlaybackState.Error -> {
                switchHintJob?.cancel()
                hideStatus()
                mobileLoadingOverlay?.hide(animate = false)
                binding.errorText.visibility = View.GONE
                val channel = currentChannel
                if (state.fatal && channel != null &&
                    RoutingStreamResolver.isCctvNativePlayable(channel.id) &&
                    cctvFallbackChannelId != channel.id
                ) {
                    // 原生 VDN 解析/起播持续失败：手机端切回 WebView 兜底。
                    cctvFallbackChannelId = channel.id
                    val precheck = PlayerTransitionAndPipPolicy.evaluateMgtvToCctvSwitch(
                        channelId = channel.id,
                        isSupportedCctv = CctvWebChannel.isSupported(channel.id),
                    )
                    if (precheck != CrossEngineCctvPrecheck.UNSUPPORTED_CCTV) {
                        switchToCctvWebPlayer(channel)
                        return
                    }
                }
                mobileChrome?.showError(buildErrorDescription(state.error), showRetry = true)
            }
        }

        updatePlayPauseButton(state)
        updateAutoPipParams()
    }

    override fun onRetryHint(retryCount: Int, maxRetries: Int) {
        switchHintJob?.cancel()
        hideStatus()
        if (!isInPictureInPictureMode) {
            mobileLoadingOverlay?.showMgtvBuffering(
                message = getString(R.string.player_retrying, retryCount, maxRetries),
                isRetrying = true,
            )
        }
    }

    override fun onSourceSwitchHint() {
        switchHintJob?.cancel()
        hideStatus()
        if (!isInPictureInPictureMode) {
            mobileLoadingOverlay?.showMgtvBuffering(getString(R.string.player_switching_source))
        }
    }

    override fun onAdMuteBadgeChanged(mutedByAd: Boolean) {
        mobileChrome?.setAdMutedBadgeVisible(mutedByAd)
    }

    private fun updatePlayPauseButton(state: PlaybackState = playerManager.playbackState) {
        val isPaused = state == PlaybackState.Paused || !playerManager.isPlayWhenReady()
        mobileChrome?.updatePlayPause(isPaused)
    }

    override fun updateOverlayChannelInfo() {
        val channel = currentChannel ?: return
        if (!isNavigatorInitialized()) return
        val total = navigator.channels.size
        val position = navigator.currentIndex + 1
        val title = if (total > 0) {
            getString(R.string.player_position_format, channel.name, position, total)
        } else {
            channel.name
        }
        mobileChrome?.setTitle(title)
        mobileChrome?.setCatalog(categories, channel.id)
    }

    override fun updateFavoriteButton() {
        val channelId = currentChannel?.id
        val isFavorite = channelId != null &&
            channelId in PlayerUiPreferences.getFavoriteChannelIds(this)
        mobileChrome?.updateFavorite(isFavorite)
    }

    // ---------------- 画中画 ----------------

    private fun canEnterPipNow(): Boolean {
        val state = if (isPlayerManagerInitialized()) playerManager.playbackState else PlaybackState.Idle
        val isPlaybackReady = state == PlaybackState.Playing || state == PlaybackState.Buffering
        return PlayerTransitionAndPipPolicy.canEnterPip(
            isTvDevice = false,
            supportsPipFeature = supportsPip,
            isSwitchingEngine = isSwitchingEngine,
            isErrorState = state is PlaybackState.Error,
            isPlaybackReady = isPlaybackReady,
            isFinishingOrDestroyed = isFinishing || isDestroyed,
        )
    }

    private fun buildPipParams(): PictureInPictureParams {
        val videoSize = binding.playerView.player?.videoSize
        val aspect = PlayerTransitionAndPipPolicy.resolvePipAspectRatio(
            videoWidth = videoSize?.width ?: 0,
            videoHeight = videoSize?.height ?: 0,
        )
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(aspect.numerator, aspect.denominator))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setSeamlessResizeEnabled(true)
            builder.setAutoEnterEnabled(canEnterPipNow())
        }
        return builder.build()
    }

    private fun enterPipIfEligible(fromUserAction: Boolean) {
        if (!supportsPip) {
            if (fromUserAction) {
                Toast.makeText(this, R.string.player_pip_unsupported, Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (!canEnterPipNow()) {
            if (fromUserAction) {
                mobileChrome?.showHudText(getString(R.string.player_pip_not_ready))
            }
            return
        }
        mobileChrome?.setPictureInPictureMode(true)
        hideStatus()
        val entered = runCatching { enterPictureInPictureMode(buildPipParams()) }.getOrDefault(false)
        if (!entered) {
            mobileChrome?.setPictureInPictureMode(false)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!isInPictureInPictureMode && canEnterPipNow()) {
            enterPipIfEligible(fromUserAction = false)
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            app.logSink.i(LogTag.UI_MOBILE) { "entered picture-in-picture mode" }
            mobileChrome?.setPictureInPictureMode(true)
            mobileLoadingOverlay?.hide(animate = false)
            hideStatus()
        } else {
            app.logSink.i(LogTag.UI_MOBILE) { "exited picture-in-picture mode" }
            mobileChrome?.setPictureInPictureMode(false)
            hideSystemUi()
            ViewCompat.requestApplyInsets(binding.playerRoot)
            updateAutoPipParams()
            scheduleVideoInfoRefresh()
        }
    }

    private fun dismissForOtherEngine() {
        isSwitchingEngine = true
        mobileLoadingOverlay?.release()
        runCatching {
            playerManager.stop()
            binding.playerView.player = null
        }
        // 严禁调用 finishAndRemoveTask()：同 affinity 下 singleTask 新播放页与旧 PiP 共享同一 Task，
        // 仅 finish() 当前旧实例即可释放并保留新拉起的播放页。
        if (!isFinishing && !isDestroyed) {
            finish()
        }
    }

    // ---------------- 按键（触控端只保留共享外框的返回语义） ----------------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (
                PlayerKeyPolicy.resolveDispatchKeyDown(
                    keyCode = event.keyCode,
                    isTouchChrome = true,
                    isDrawerOpen = isDrawerOpen,
                    isControllerOpenedByUser = isControllerOpenedByUser,
                    isErrorState = playerManager.playbackState is PlaybackState.Error,
                    isScreenLocked = isScreenLocked,
                )
            ) {
                PlayerKeyPolicy.KeyAction.SWITCH_PREV_CHANNEL -> {
                    switchChannel(direction = -1)
                    return true
                }

                PlayerKeyPolicy.KeyAction.SWITCH_NEXT_CHANNEL -> {
                    switchChannel(direction = 1)
                    return true
                }

                PlayerKeyPolicy.KeyAction.OPEN_DRAWER -> {
                    openDrawer()
                    return true
                }

                PlayerKeyPolicy.KeyAction.CLOSE_DRAWER -> {
                    closeDrawer()
                    return true
                }

                PlayerKeyPolicy.KeyAction.MANUAL_RESET -> {
                    handlePlayerAction(PlayerAction.Reload)
                    return true
                }

                PlayerKeyPolicy.KeyAction.OPEN_CONTROLLER -> {
                    isControllerOpenedByUser = true
                    binding.playerView.showController()
                    return true
                }

                else -> Unit
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            val action = mobileChrome?.handleBackPressed() ?: ChromeBackAction.PASS_THROUGH
            if (action != ChromeBackAction.PASS_THROUGH) return true
            return super.onKeyDown(keyCode, event)
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---------------- 触控浮层与手势（接入共享 MobilePlayerChromeController） ----------------

    private fun setupTouchUi() {
        // 触控端完全接管播放控制（共享外框 + 手势），关闭 Media3 原生控制器，
        // 避免确认键/回车把系统控制器叠在自定义浮层上形成双浮层。
        binding.playerView.useController = false
        binding.channelName.visibility = View.GONE
        binding.viewTapCatcher.visibility = View.VISIBLE
        binding.mobileChrome.chromeRoot.visibility = View.VISIBLE

        mobileChrome = MobilePlayerChromeController(
            binding = binding.mobileChrome,
            capabilities = PlayerChromeCapabilities.MGTV,
            callbacks = object : MobilePlayerChromeController.Callbacks {
                override fun onAction(action: PlayerAction) = handlePlayerAction(action)
                override fun onBack() = finish()
                override fun onRotate() = toggleOrientation()
                override fun onEnterPip() = enterPipIfEligible(fromUserAction = true)
                override fun onCycleAspect() = cycleAspectMode()
                override fun onToggleVideoInfo() = toggleVideoInfoOverlay()
                override fun onLockStateChanged(locked: Boolean) {
                    isScreenLocked = locked
                }
                override fun onDrawerVisibilityChanged(open: Boolean) {
                    isDrawerOpen = open
                }
            },
            initialPlaying = true,
            initialAdAutoMuteEnabled = PlayerUiPreferences.isAdAutoMuteEnabled(this),
        )

        mobileLoadingOverlay = MobilePlayerLoadingOverlay(
            context = this,
            parentRoot = binding.playerRoot,
            chromeRoot = binding.mobileChrome.chromeRoot,
            onOverlayTap = {
                if (!isDrawerOpen) {
                    mobileChrome?.toggleControls()
                }
            },
            logSink = app.logSink,
            loadingCopyRepository = app.loadingCopyRepository,
        )
        setupTouchGestures()
        updateVideoEnhanceUi(showHud = false)
        scheduleVideoInfoRefresh()
        mobileChrome?.setPipButtonVisible(supportsPip)
        mobileChrome?.dismissAllImmediately()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchGestures() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val edgeExclusionPx = EDGE_EXCLUSION_DP * resources.displayMetrics.density
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager

        val gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    mobileChrome?.toggleControls()
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (isScreenLocked || playerManager.playbackState is PlaybackState.Error) {
                        return true
                    }
                    onPlayPauseRequested()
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

        binding.viewTapCatcher.setOnTouchListener { view, event ->
            gestureDetector.onTouchEvent(event)
            if (isScreenLocked || isDrawerOpen) {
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
                            mobileChrome?.showHudMeter(
                                icon = MobilePlayerChromeController.HudIcon.BRIGHTNESS,
                                percent = PlayerTouchGestureMath.toPercent(next),
                            )
                        }

                        DragMode.VOLUME -> {
                            if (playerManager.isMutedByAd()) {
                                handlePlayerAction(PlayerAction.NotifyUserVolumeOverride)
                                mobileChrome?.showHudText(getString(R.string.player_ad_mute_override_hud))
                            }
                            if (audioManager != null && maxVolume > 0) {
                                val next = PlayerTouchGestureMath.adjustVolume(
                                    currentVolume = startVolume,
                                    maxVolume = maxVolume,
                                    deltaY = dy,
                                    viewHeightPx = view.height,
                                )
                                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                                val percent = PlayerTouchGestureMath.toPercent(next.toFloat() / maxVolume)
                                mobileChrome?.showHudMeter(
                                    icon = MobilePlayerChromeController.HudIcon.VOLUME,
                                    percent = percent,
                                )
                            }
                        }

                        DragMode.NONE -> Unit
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragMode != DragMode.NONE) {
                        mobileChrome?.hideHudDelayed()
                    }
                    dragMode = DragMode.NONE
                    dragEligible = false
                }
            }
            true
        }
    }

    private enum class DragMode {
        NONE,
        BRIGHTNESS,
        VOLUME,
    }

    private fun toggleCurrentFavorite() {
        val channel = currentChannel ?: return
        val nowFavorite = PlayerUiPreferences.toggleFavoriteChannel(this, channel.id)
        updateFavoriteButton()
        mobileChrome?.showHudText(
            getString(
                if (nowFavorite) R.string.mobile_favorite_added else R.string.mobile_favorite_removed,
                channel.name,
            ),
        )
    }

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
        binding.playerView.resizeMode = resizeMode
        val label = getString(labelRes)
        mobileChrome?.updateAspectLabel(label)
        mobileChrome?.showHudText(label)
    }

    private fun resetVideoInfoSampling() {
        lastVideoInfoFrames = -1
        lastVideoInfoSampleMs = 0L
        lastRxBytes = -1L
        measuredFps = 0f
        measuredSpeedKbps = 0f
    }

    private fun toggleVideoInfoOverlay() {
        isVideoInfoVisible = !isVideoInfoVisible
        PlayerUiPreferences.setVideoInfoVisible(this, isVideoInfoVisible)
        scheduleVideoInfoRefresh()
    }

    private fun scheduleVideoInfoRefresh() {
        binding.root.removeCallbacks(videoInfoRefreshRunnable)
        refreshVideoInfoOverlay()
        if (isVideoInfoVisible) {
            binding.root.postDelayed(videoInfoRefreshRunnable, VIDEO_INFO_REFRESH_INTERVAL_MS)
        }
    }

    private fun refreshVideoInfoOverlay() {
        if (!isVideoInfoVisible) {
            mobileChrome?.updateVideoInfoOverlay(visible = false, text = null)
            return
        }
        val snap = playerManager.getVideoInfoSnapshot()
        if (snap == null || snap.inputWidth <= 0 || snap.inputHeight <= 0) {
            mobileChrome?.updateVideoInfoOverlay(visible = true, text = null)
            return
        }
        val nowMs = System.currentTimeMillis()
        val rxBytes = android.net.TrafficStats.getUidRxBytes(android.os.Process.myUid())
        if (lastVideoInfoSampleMs > 0L && snap.renderedFrames >= lastVideoInfoFrames) {
            val dtMs = nowMs - lastVideoInfoSampleMs
            if (dtMs >= 400L) {
                measuredFps = (snap.renderedFrames - lastVideoInfoFrames) * 1000f / dtMs.toFloat()
                if (rxBytes >= 0L && lastRxBytes >= 0L && rxBytes >= lastRxBytes) {
                    measuredSpeedKbps = (rxBytes - lastRxBytes) * 8f / dtMs.toFloat()
                }
                lastVideoInfoFrames = snap.renderedFrames
                lastRxBytes = rxBytes
                lastVideoInfoSampleMs = nowMs
            }
        } else {
            lastVideoInfoFrames = snap.renderedFrames
            lastRxBytes = rxBytes
            lastVideoInfoSampleMs = nowMs
        }

        val status = VideoEnhancePolicy.resolveStatus(snap.enhanceMode, snap.inputWidth, snap.inputHeight)
        val scale = VideoEnhancePolicy.scaleFactorForSource(snap.enhanceMode, snap.inputWidth, snap.inputHeight)
        val statusDetail = when (status) {
            VideoEnhanceStatus.OFF -> if (snap.glPipelineActive) {
                "${getString(R.string.player_video_info_status_off)} (GL 直通)"
            } else {
                "${getString(R.string.player_video_info_status_off)} (api=3)"
            }
            VideoEnhanceStatus.ACTIVE_STANDARD -> {
                val model = if (scale == 4) "Restore_M + Upscale_M+S" else "Restore_M + Upscale_M"
                "${getString(R.string.player_video_info_status_standard, scale)} ($model)"
            }
            VideoEnhanceStatus.ACTIVE_STRONG -> {
                val model = if (scale == 4) "Restore_L + Upscale_M+S" else "Restore_L + Upscale_M"
                "${getString(R.string.player_video_info_status_strong, scale)} ($model)"
            }
            VideoEnhanceStatus.BYPASSED_HIGH_RES -> getString(R.string.player_video_info_status_bypass)
        }
        val outW = if (scale > 1) {
            if (snap.outputWidth > snap.inputWidth) snap.outputWidth else snap.inputWidth * scale
        } else {
            snap.inputWidth
        }
        val outH = if (scale > 1) {
            if (snap.outputHeight > snap.inputHeight) snap.outputHeight else snap.inputHeight * scale
        } else {
            snap.inputHeight
        }
        val fpsVal = if (measuredFps >= 1f) measuredFps else snap.formatFps
        val fpsPart = if (fpsVal > 0f) String.format(java.util.Locale.US, "%.2f", fpsVal) else "--"
        val resLine = if (scale > 1) {
            "${snap.inputWidth}×${snap.inputHeight}@$fpsPart → ${outW}×${outH} (${scale}x)"
        } else {
            "${snap.inputWidth}×${snap.inputHeight}@$fpsPart"
        }

        val vMime = buildString {
            append(snap.codecMime ?: "unknown")
            if (!snap.videoCodecs.isNullOrBlank()) append(";codecs=\"").append(snap.videoCodecs).append('"')
        }
        val aMime = buildString {
            append(snap.audioMime ?: "none")
            if (!snap.audioCodecs.isNullOrBlank()) append(";codecs=\"").append(snap.audioCodecs).append('"')
        }
        val codecPart = VideoEnhancePolicy.formatCodecLabel(snap.codecMime)
        val vBitrate = if (snap.bitrateBps > 0) "${snap.bitrateBps / 1000} Kbps" else "--"
        val aBitrate = if (snap.audioBitrateBps > 0) "${snap.audioBitrateBps / 1000} Kbps" else "--"
        val totalFrames = snap.renderedFrames + snap.droppedFrames
        val bufSec = String.format(java.util.Locale.US, "%.1fs", snap.bufferedMs / 1000.0)
        val netSpeed = if (measuredSpeedKbps >= 1000f) {
            String.format(java.util.Locale.US, "%.2f Mbps", measuredSpeedKbps / 1000f)
        } else {
            String.format(java.util.Locale.US, "%.0f Kbps", measuredSpeedKbps)
        }

        val infoText = buildString {
            appendLine("Mime Type: $vMime, $aMime")
            appendLine("Player: Media3 ExoPlayer (${snap.streamType})")
            appendLine("Resolution: $resLine")
            appendLine("Video DataRate: $vBitrate [$codecPart]")
            appendLine("Audio DataRate: $aBitrate")
            appendLine("Buffer / Dropped: $bufSec · ${snap.droppedFrames} / $totalFrames")
            appendLine("Video Host: ${snap.streamHost ?: "--"}")
            appendLine("Network Speed: $netSpeed")
            append("Super Res: $statusDetail")
        }
        mobileChrome?.updateVideoInfoOverlay(visible = true, text = infoText)
    }

    private fun updateVideoEnhanceUi(showHud: Boolean) {
        val labelRes = when (videoEnhanceMode) {
            VideoEnhanceMode.OFF -> R.string.player_enhance_off
            VideoEnhanceMode.STANDARD -> R.string.player_enhance_standard
            VideoEnhanceMode.STRONG -> R.string.player_enhance_strong
        }
        val label = getString(labelRes)
        mobileChrome?.updateEnhanceLabel(label, videoEnhanceMode)
        if (showHud) {
            mobileChrome?.showHudText(getString(R.string.player_enhance_hud_format, label))
        }
    }

    private fun toggleOrientation() {
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        requestedOrientation = if (isLandscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }
}
