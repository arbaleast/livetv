package com.livetv.android.ui.player

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import com.livetv.android.LiveTvApplication
import com.livetv.android.R
import com.livetv.android.databinding.ActivityPlayerBinding
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.model.Channel
import com.livetv.android.domain.model.ChannelCategory
import com.livetv.android.domain.stream.StaticStreamResolver
import com.livetv.android.player.ChannelNavigator
import com.livetv.android.player.NativePlayerUiState
import com.livetv.android.player.PlaybackError
import com.livetv.android.player.PlaybackState
import com.livetv.android.player.PlayerAction
import com.livetv.android.player.PlayerEvent
import com.livetv.android.player.PlayerManager
import com.livetv.android.player.PlayerManagerListener
import com.livetv.android.ui.shared.ChannelDrawerAdapter
import com.livetv.android.ui.shared.CrossEngineCctvPrecheck
import com.livetv.android.ui.shared.PlayerTransitionHelper
import com.livetv.android.ui.shared.PlayerUiPreferences
import com.livetv.android.ui.shared.PlayerTransitionAndPipPolicy
import com.livetv.android.ui.shared.playerloading.UniversalPlayerLoadingOverlay
import com.livetv.android.util.PlayerOrientationPolicy
import com.livetv.android.util.VideoEnhanceMode
import com.livetv.android.webplayer.CctvWebChannel
import com.livetv.android.webplayer.CctvWebPlayerActivity
import kotlinx.coroutines.Job

/**
 * 原生（Media3）播放宿主：**双端共享**的播放页骨架。
 *
 * 播放器逻辑依然在 `com.livetv.android.player`：
 * - 纯策略层（`PlaybackReducer` / `RetryPolicy` / `ChannelNavigator` / `PlaybackErrorMapper`）不依赖 Android；
 * - 桥接层 `PlayerManager` 负责 ExoPlayer 生命周期、请求头/超时、重试调度。
 *
 * 本类只承载两端一致的部分：频道 intent 解析与恢复、目录加载、切台/切 CCTV 网页播放器、
 * 播放器生命周期、跨引擎尾帧交接、安全区 insets、错误描述映射。
 * 设备形态相关的展示与交互**全部**下放到子类，公共层不做任何设备形态判断：
 * - TV：[com.livetv.android.ui.tv.TvPlayerActivity]（遥控器按键、控制条、侧边抽屉、左上角频道名）；
 * - 手机/平板：[com.livetv.android.ui.mobile.MobileNativePlayerActivity]（触控浮层、手势、PiP、实时视频信息条）。
 */
@androidx.annotation.OptIn(UnstableApi::class)
abstract class NativePlayerHostActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CHANNEL_NAME = "channel_name"
        const val EXTRA_STREAM_URL = "stream_url"
        const val EXTRA_CHANNEL_ID = "channel_id"

        /** 切台提示自动隐藏的延迟（毫秒）。 */
        const val SWITCH_HINT_AUTO_HIDE_DELAY_MS = 3_000L

        private const val STATE_CURRENT_CHANNEL_ID = "current_channel_id"
    }

    protected val app: LiveTvApplication
        get() = application as LiveTvApplication

    protected lateinit var binding: ActivityPlayerBinding
    protected lateinit var playerManager: PlayerManager
    protected lateinit var navigator: ChannelNavigator
    protected lateinit var universalLoadingOverlay: UniversalPlayerLoadingOverlay
        private set

    /** 当前播放的频道。 */
    protected var currentChannel: Channel? = null

    /**
     * 后台恢复时复用当期 4K 点播页 URL（「修正版方案 A」）。
     *
     * 仅由 `onStop` 保存、`onStart` 消费并立即清空；手动切台、刷新、跨引擎切换、`onNewIntent`
     * 一律清空，确保只在「同一 Activity 实例从后台回到前台」这一条路径复用，
     * 首次进台 / 退出重进 / 切台回切 / `STATE_ENDED` 续播都推进洗牌袋换下一期。
     */
    private var resumePageUrlOnStart: String? = null

    /** 聚合目录的全部分类，供“频道列表”抽屉使用。 */
    protected var categories: List<ChannelCategory> = emptyList()

    /** "频道列表"抽屉是否处于打开状态。 */
    protected var isDrawerOpen = false

    /** 控制器是否由用户主动呼出（按 OK 键）。 */
    protected var isControllerOpenedByUser = false

    /** 触控端防误触锁屏标记（由子类维护；TV 端恒为未锁屏）。 */
    protected var isScreenLocked = false

    /** 是否正在执行跨引擎无感切台（期间屏蔽自动进小窗）。 */
    protected var isSwitchingEngine = false

    /** 切台提示自动隐藏任务。 */
    protected var switchHintJob: Job? = null

    /** 超分档位（初始值由子类决定；公共层只负责交给 [PlayerManager]）。 */
    protected var videoEnhanceMode = VideoEnhanceMode.OFF

    /** 实时视频信息条可见性（初始值由子类决定）。 */
    protected var isVideoInfoVisible = false

    protected var drawerAdapter: ChannelDrawerAdapter? = null
        private set

    /** 最近一次推送的播放器快照（宿主自己持有，用于字段级 diff，避免无谓重绘）。 */
    protected var lastPlayerUiState: NativePlayerUiState? = null
        private set

    /**
     * 播放器状态的**单一观察口**。
     *
     * - [onStateChanged]：整页渲染（频道名/标题、状态胶囊、错误提示、进度、播放暂停图标），
     *   每个字段只在**真的变了**时才重绘，等价于改造前各回调各自触发的时机；
     * - [onEvent]：一次性提示（重试文案、切源文案），切台提示两端仍在 `onSwitchToChannel` 里出。
     */
    private val playerUiListener = object : PlayerManagerListener {

        override fun onStateChanged(state: NativePlayerUiState) {
            val previous = lastPlayerUiState
            lastPlayerUiState = state
            if (state.channelChangedFrom(previous)) {
                state.channel?.let { renderChannel(it) }
            }
            if (state.playbackChangedFrom(previous)) {
                renderPlaybackState(state.playbackState)
            }
            if (state.adMuteChangedFrom(previous)) {
                onAdMuteBadgeChanged(state.isAdMuted)
            }
            if (state.videoInfoChangedFrom(previous)) {
                onVideoInfoChanged()
            }
        }

        override fun onEvent(event: PlayerEvent) {
            when (event) {
                is PlayerEvent.Retrying -> onRetryHint(event.attempt, event.max)
                is PlayerEvent.SwitchingSource -> onSourceSwitchHint()
                // 切台提示两端各自在 onSwitchToChannel 里出（文案与时机不同），此处不重复提示。
                is PlayerEvent.ChannelSwitched -> Unit
                // 播放器实例由 onPlayerChanged 直接交给 PlayerView，事件本身无需再处理。
                PlayerEvent.PlayerChanged -> Unit
                // 错误 UI 完全由 PlaybackState.Error 状态驱动，避免重复提示。
                is PlayerEvent.ErrorRaised -> Unit
            }
        }
    }

    // ---------------- 生命周期 ----------------

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        super.onCreate(savedInstanceState)

        onPrepareWindowTransition(intent)
        applyInitialOrientation(intent)

        binding = ActivityPlayerBinding.inflate(layoutInflater)
        universalLoadingOverlay = binding.universalLoadingOverlay
        binding.playerView.controllerAutoShow = false
        binding.playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                if (visibility != View.VISIBLE) {
                    isControllerOpenedByUser = false
                    onControllerHidden()
                } else {
                    onControllerShown()
                }
            },
        )
        setContentView(binding.root)

        val logSink = (application as? LiveTvApplication)?.logSink ?: NoOpLogSink
        playerManager = PlayerManager(
            context = this,
            streamResolver = (application as? LiveTvApplication)?.streamResolver
                ?: StaticStreamResolver,
            adAudioDetector = com.livetv.android.media.SherpaOnnxAdAudioDetector(this, logSink = logSink),
            logSink = logSink,
            perfRecorder = com.livetv.android.domain.perf.PlaybackPerfRecorder(
                clockMs = { android.os.SystemClock.elapsedRealtime() },
                logSink = logSink,
            ) { snapshot ->
                (application as? com.livetv.android.LiveTvApplication)?.perfDebugBridge?.onPerfSnapshot(snapshot)
            },
        )
        playerManager.also {
            it.listener = playerUiListener
            it.onPlayerChanged = { exoPlayer -> binding.playerView.player = exoPlayer }
            val adMuteEnabled = PlayerUiPreferences.isAdAutoMuteEnabled(this)
            it.setAdAutoMuteEnabled(adMuteEnabled)
            onAdAutoMutePreferenceLoaded(adMuteEnabled)
            videoEnhanceMode = resolveInitialVideoEnhanceMode()
            isVideoInfoVisible = resolveInitialVideoInfoVisible()
            it.setVideoEnhanceMode(videoEnhanceMode)
        }

        setupChannelDrawer()
        onContentViewReady()
        applySafeAreaInsets()
        resolveInitialChannel(savedInstanceState)
        onCrossEngineFrameIncoming(currentChannel?.name.orEmpty())
        ensureCatalogLoaded()
        updateOverlayChannelInfo()
        updateFavoriteButton()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        currentChannel?.id?.let { outState.putString(STATE_CURRENT_CHANNEL_ID, it) }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        hideSystemUi()
        ViewCompat.requestApplyInsets(binding.playerRoot)
        onConfigurationChangedForChrome()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemUi()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        isSwitchingEngine = false
        resumePageUrlOnStart = null
        onIncomingIntent(intent)
        val latestCategories = app.catalogStore.getAllCategories()
        if (latestCategories.isNotEmpty()) {
            categories = latestCategories
        }
        val target = resolveChannelFromIntent(intent) ?: return
        onCrossEngineFrameIncoming(target.name)
        rebuildNavigatorKeepingCurrent()
        navigator.locate(target.id, target.streamUrl)
        if (target.id == currentChannel?.id && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            updateOverlayChannelInfo()
            updateFavoriteButton()
            updateAutoPipParams()
            return
        }
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            switchToChannel(target)
        } else {
            currentChannel = target
            updateOverlayChannelInfo()
            updateFavoriteButton()
        }
    }

    override fun onStart() {
        super.onStart()
        onPlaybackStarting()
        // 仅消费一次后台恢复的当期 URL；首启动 / 重建 / 切台后为 null，走正常洗牌袋换期。
        val reusePageUrl = resumePageUrlOnStart
        resumePageUrlOnStart = null
        playerManager.start(currentChannel, reusePageUrl = reusePageUrl)
        onPlaybackStarted()
    }

    override fun onResume() {
        super.onResume()
        isSwitchingEngine = false
        hideSystemUi()
        updateAutoPipParams()
    }

    override fun onStop() {
        super.onStop()
        onPlaybackStopping()
        universalLoadingOverlay.cancelNow()
        // 退后台保存当期点播页：仅 cctv4k 原生会话会把 vodPageUrl 留在 activeSession。
        resumePageUrlOnStart = playerManager.currentVodPageUrl()
        playerManager.stop()
    }

    override fun onDestroy() {
        onReleaseChrome()
        switchHintJob?.cancel()
        switchHintJob = null
        universalLoadingOverlay.cancelNow()
        universalLoadingOverlay.release()
        binding.channelDrawer.animate().cancel()
        binding.drawerScrim.animate().cancel()
        binding.playerView.player = null
        playerManager.release()
        super.onDestroy()
    }

    // ---------------- 频道解析 ----------------

    private fun resolveChannelFromIntent(sourceIntent: Intent): Channel? {
        val flat = ChannelNavigator.flatten(categories)
        val channelId = sourceIntent.getStringExtra(EXTRA_CHANNEL_ID)
        val streamUrl = sourceIntent.getStringExtra(EXTRA_STREAM_URL)
        val resolved = flat.firstOrNull { it.id == channelId }
            ?: streamUrl?.takeIf { it.isNotBlank() }?.let { url -> flat.firstOrNull { it.streamUrl == url } }
        if (resolved != null) return resolved
        val fallbackUrl = streamUrl ?: return null
        val fallbackName = sourceIntent.getStringExtra(EXTRA_CHANNEL_NAME) ?: ""
        val fallbackId = channelId ?: fallbackName
        return Channel(
            id = fallbackId,
            name = fallbackName,
            description = "",
            streamUrl = fallbackUrl,
        )
    }

    private fun resolveInitialChannel(savedInstanceState: Bundle?) {
        categories = app.catalogStore.getAllCategories()
        val flat = ChannelNavigator.flatten(categories)

        val channelId = PlayerOrientationPolicy.resolveChannelIdToRestore(
            savedChannelId = savedInstanceState?.getString(STATE_CURRENT_CHANNEL_ID),
            intentChannelId = intent.getStringExtra(EXTRA_CHANNEL_ID),
        )
        val streamUrl = intent.getStringExtra(EXTRA_STREAM_URL)

        // URL 回退只在 streamUrl 非空时启用：动态源（mgtv:*）的 streamUrl 全是空串，
        // 若允许空串匹配，任何 id 查找失败都会命中"第一个空地址频道"——即串台到别的台。
        val resolved = flat.firstOrNull { it.id == channelId }
            ?: streamUrl?.takeIf { it.isNotBlank() }?.let { url -> flat.firstOrNull { it.streamUrl == url } }

        currentChannel = resolved ?: buildFallbackChannel()
        val navigatorChannels = when {
            resolved != null -> flat
            currentChannel != null -> listOf(currentChannel!!) + flat
            else -> flat
        }
        navigator = ChannelNavigator(navigatorChannels.ifEmpty { listOfNotNull(currentChannel) })
        if (currentChannel != null) {
            navigator.locate(currentChannel?.id, currentChannel?.streamUrl)
        }
    }

    /**
     * 播放页兜底加载频道目录（CCTV + MGTV 分槽合并）。
     *
     * 正常链路下手机端首页 / TV 首页已经加载并写入
     * [com.livetv.android.domain.repository.ChannelCatalogStore]；这里只处理
     * "直接从外部/历史入口打开频道、首页尚未加载目录"的边角情况，
     * 保证抽屉里能看到当前频道所在分组并能在频道间上下切台。
     */
    private fun ensureCatalogLoaded() {
        if (!app.catalogStore.isEmpty()) return
        app.compositeCatalogCoordinator.refresh { categories ->
            if (isFinishing || isDestroyed) return@refresh
            this.categories = categories
            rebuildNavigatorKeepingCurrent()
            onCatalogRefreshed(categories)
        }
    }

    /** 目录变化后重建切台序列，并定位回当前播放频道（不跳台）。 */
    private fun rebuildNavigatorKeepingCurrent() {
        val flat = ChannelNavigator.flatten(categories)
        val current = currentChannel
        val channels = if (current != null && flat.none { it.id == current.id }) {
            listOf(current) + flat
        } else {
            flat
        }
        navigator = ChannelNavigator(channels.ifEmpty { listOfNotNull(current) })
        if (current != null) {
            navigator.locate(current.id, current.streamUrl)
        }
    }

    private fun buildFallbackChannel(): Channel? {
        val streamUrl = intent.getStringExtra(EXTRA_STREAM_URL) ?: return null
        val channelName = intent.getStringExtra(EXTRA_CHANNEL_NAME) ?: ""
        val channelId = intent.getStringExtra(EXTRA_CHANNEL_ID) ?: channelName
        return Channel(
            id = channelId,
            name = channelName,
            description = "",
            streamUrl = streamUrl,
        )
    }

    // ---------------- 切台 ----------------

    private fun renderChannel(channel: Channel) {
        currentChannel = channel
        PlayerUiPreferences.setLastPlayedChannelId(this, channel.id)
        binding.channelName.text = channel.name
        onChannelRendered(channel)
        updateOverlayChannelInfo()
        updateFavoriteButton()
    }

    /**
     * 按方向在切台序列里找下一个可路由频道；是否跳过某类频道、跳过后的兜底提示
     * 由子类决定（TV 跳过 `cctv:`，手机端把 `cctv:` 交给网页播放器）。
     */
    protected fun switchChannel(direction: Int) {
        val maxSteps = navigator.channels.size.coerceAtLeast(1)
        var candidate: Channel? = null
        for (step in 0 until maxSteps) {
            val next = (if (direction > 0) navigator.next() else navigator.previous()) ?: break
            if (!canRotateTo(next)) {
                continue
            }
            candidate = next
            break
        }
        val channel = candidate
        if (channel == null) {
            onNoRotatableChannel()
            return
        }
        onChannelChosen(channel)
    }

    protected fun switchToChannel(channel: Channel) {
        binding.channelName.text = channel.name
        isControllerOpenedByUser = false
        binding.playerView.hideController()
        resumePageUrlOnStart = null
        onSwitchToChannel(channel)
    }

    // ---------------- 播放控制意图（共享外框 / 遥控器 / 手势的统一入口） ----------------

    /**
     * 执行一次播放控制意图。
     *
     * 设备无关的意图（播放暂停、重载、音量接管）直接下发给 [playerManager]；
     * 需要频道序列、收藏偏好、端侧 HUD 的意图由宿主钩子接管，端侧差异不下沉到 `player/`。
     */
    protected fun handlePlayerAction(action: PlayerAction) {
        if (!isPlayerManagerInitialized()) return
        when (action) {
            is PlayerAction.SwitchChannel -> switchChannel(action.direction)
            is PlayerAction.SelectChannel -> onChannelPickedFromDrawer(action.channel)
            PlayerAction.ToggleFavorite -> onToggleFavoriteRequested()
            PlayerAction.PlayPause -> onPlayPauseRequested()
            is PlayerAction.SetVideoEnhance -> onVideoEnhanceRequested(action.mode)
            is PlayerAction.SetAdAutoMute -> onAdAutoMuteRequested(action.enabled)
            PlayerAction.Reload -> {
                // 手动刷新一律换下一期，不复用后台恢复 URL。
                resumePageUrlOnStart = null
                playerManager.dispatch(action)
            }
            PlayerAction.NotifyUserVolumeOverride,
            -> playerManager.dispatch(action)
        }
    }

    /** 播放/暂停（端侧需要 HUD 反馈时覆写，默认只下发给播放器）。 */
    protected open fun onPlayPauseRequested() {
        playerManager.dispatch(PlayerAction.PlayPause)
    }

    /** 收藏切换（偏好存储属 UI 层；默认无动作，触控端覆写）。 */
    protected open fun onToggleFavoriteRequested() {}

    /** 超分档位切换（端侧需持久化与 HUD 时覆写，默认只下发给播放器）。 */
    protected open fun onVideoEnhanceRequested(mode: VideoEnhanceMode) {
        playerManager.dispatch(PlayerAction.SetVideoEnhance(mode))
    }

    /** 广告自动静音开关（端侧需持久化与 HUD 时覆写，默认只下发给播放器）。 */
    protected open fun onAdAutoMuteRequested(enabled: Boolean) {
        playerManager.dispatch(PlayerAction.SetAdAutoMute(enabled))
    }

    /**
     * 手机端从选台栏切到 CCTV 频道：先校验该 CCTV 频道是否受网页播放支持（4K/8K 直接提示，
     * 不停止当前 ExoPlayer），再无动画无缝交接给 `CctvWebPlayerActivity`。
     */
    protected fun switchToCctvWebPlayer(channel: Channel) {
        val precheck = PlayerTransitionAndPipPolicy.evaluateMgtvToCctvSwitch(
            channelId = channel.id,
            isSupportedCctv = CctvWebChannel.isSupported(channel.id),
        )
        if (precheck == CrossEngineCctvPrecheck.UNSUPPORTED_CCTV) {
            Toast.makeText(this, R.string.cctv_web_unsupported, Toast.LENGTH_SHORT).show()
            return
        }
        if (isSwitchingEngine) return
        val wasPlaying = playerManager.playbackState == PlaybackState.Playing
        isSwitchingEngine = true
        updateAutoPipParams()
        switchHintJob?.cancel()
        hideStatus()
        onCrossEngineSwitchStarted()
        beginCrossEngineHandoff(
            channel = channel,
            wasPlaying = wasPlaying,
            inPictureInPicture = isInPictureInPictureMode,
            onReady = { handoffBitmap -> completeSwitchToCctvWebPlayer(channel, handoffBitmap) },
        )
    }

    private fun completeSwitchToCctvWebPlayer(channel: Channel, handoffBitmap: Bitmap?) {
        if (isFinishing || isDestroyed) {
            if (handoffBitmap != null && !handoffBitmap.isRecycled) handoffBitmap.recycle()
            return
        }
        stashCrossEngineLastFrame(handoffBitmap)
        PlayerUiPreferences.setLastPlayedChannelId(this, channel.id)
        runCatching {
            playerManager.stop()
            binding.playerView.player = null
        }
        val targetIntent = Intent(this, CctvWebPlayerActivity::class.java)
            .putExtra(CctvWebPlayerActivity.EXTRA_CHANNEL_ID, channel.id)
            .putExtra(CctvWebPlayerActivity.EXTRA_CHANNEL_NAME, channel.name)
        PlayerTransitionHelper.startSeamlessCrossEngineSwitch(
            from = this,
            targetIntent = targetIntent,
            currentRequestedOrientation = requestedOrientation,
        )
        finish()
    }

    /** 暂存跨引擎切台前的上一台尾帧，供目标播放页撤幕时使用。 */
    protected fun stashCrossEngineLastFrame(bitmap: Bitmap?) {
        PlayerTransitionHelper.stashCrossEngineLastFrame(bitmap)
    }

    /** 单次取走跨引擎切台尾帧（非跨引擎入口会直接回收并返回 `null`）。 */
    protected fun consumeCrossEngineLastFrame(intent: Intent?): Bitmap? =
        PlayerTransitionHelper.consumeCrossEngineLastFrame(intent)

    // ---------------- 通用状态渲染 ----------------

    protected fun showStatus(message: String) {
        binding.statusText.text = message
        binding.statusContainer.visibility = View.VISIBLE
        binding.errorText.visibility = View.GONE
    }

    protected fun hideStatus() {
        binding.statusContainer.visibility = View.GONE
    }

    /** [playerManager] 是否已就绪（生命周期早期回调的防御性判断）。 */
    protected fun isPlayerManagerInitialized(): Boolean = ::playerManager.isInitialized

    /** [navigator] 是否已就绪（频道解析完成前不渲染频道号浮层）。 */
    protected fun isNavigatorInitialized(): Boolean = ::navigator.isInitialized

    /** 播放错误 → 可读文案（两端共用同一套映射）。 */
    protected fun buildErrorDescription(error: PlaybackError): String = when (error) {
        PlaybackError.Network -> getString(R.string.player_error_network)
        is PlaybackError.HttpStatus -> when (error.code) {
            403 -> getString(R.string.player_error_http_forbidden, error.code)
            429 -> getString(R.string.player_error_http_rate_limited, error.code)
            else -> getString(R.string.player_error_http, error.code)
        }
        PlaybackError.SourceParsing -> getString(R.string.player_error_source)
        PlaybackError.Timeout -> getString(R.string.player_error_timeout)
        is PlaybackError.Unknown -> getString(R.string.player_error_unknown)
    }

    // ---------------- 安全区 ----------------

    protected fun hideSystemUi() {
        val controller = WindowInsetsControllerCompat(window, binding.playerRoot)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun applySafeAreaInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.playerRoot) { _, windowInsets ->
            applyWindowInsets(windowInsets)
            windowInsets
        }
        ViewCompat.requestApplyInsets(binding.playerRoot)
    }

    // ---------------- 频道抽屉（双端共用同一份行数据，交互由子类接管） ----------------

    private fun setupChannelDrawer() {
        binding.drawerList.layoutManager = LinearLayoutManager(this)
        drawerAdapter = ChannelDrawerAdapter { channel -> onChannelPickedFromDrawer(channel) }
        binding.drawerList.adapter = drawerAdapter
        binding.drawerScrim.setOnClickListener { closeDrawer() }
    }

    // ---------------- 子类钩子：设备形态差异全部收敛在这里 ----------------

    /** 入口窗口转场（手机端跨引擎切台需要抑制系统进出场动画并登记单实例）。 */
    protected open fun onPrepareWindowTransition(intent: Intent?) {}

    /** 解析并应用首帧屏幕方向。 */
    protected abstract fun applyInitialOrientation(intent: Intent?)

    /** `setContentView` 之后、安全区之前的一次性初始化（手机端在此装配触控外框）。 */
    protected open fun onContentViewReady() {}

    /** 安全区 insets 的应用方式（TV 给抽屉留位，手机端交给共享外框）。 */
    protected abstract fun applyWindowInsets(windowInsets: WindowInsetsCompat)

    /** 跨引擎切台尾帧到达（手机端把尾帧交给加载遮罩；TV 无此链路）。 */
    protected open fun onCrossEngineFrameIncoming(channelName: String) {}

    /** 当前频道渲染完成后的端侧展示（TV 左上角频道名）。 */
    protected open fun onChannelRendered(channel: Channel) {}

    /** 频道号/名称/总数浮层（仅手机端共享外框）。 */
    protected open fun updateOverlayChannelInfo() {}

    /** 收藏态刷新（仅手机端共享外框）。 */
    protected open fun updateFavoriteButton() {}

    /** 控制器显示/隐藏回调（TV 用来决定左上角频道名的显隐）。 */
    protected open fun onControllerHidden() {}

    protected open fun onControllerShown() {}

    /** `onNewIntent` 到达后的端侧处理（手机端重新登记单实例与透传方向）。 */
    protected open fun onIncomingIntent(intent: Intent) {}

    /** 目录兜底加载完成后的端侧刷新。 */
    protected open fun onCatalogRefreshed(categories: List<ChannelCategory>) {}

    /** 播放器启动前 / 已启动 / 即将停止的端侧采样与浮层清理。 */
    protected open fun onPlaybackStarting() {}

    protected open fun onPlaybackStarted() {}

    protected open fun onPlaybackStopping() {}

    /** 横竖屏/尺寸变化后的端侧抽屉重新居中。 */
    protected open fun onConfigurationChangedForChrome() {}

    /** 销毁前的端侧资源释放（遮罩、外框、频道名回调）。 */
    protected open fun onReleaseChrome() {}

    /** PiP 参数刷新（仅手机端实现）。 */
    protected open fun updateAutoPipParams() {}

    /** 广告自动静音偏好读回后的端侧同步。 */
    protected open fun onAdAutoMutePreferenceLoaded(enabled: Boolean) {}

    /** 视频元数据变化（手机端刷新实时视频信息条）。 */
    protected open fun onVideoInfoChanged() {}

    protected open fun resolveInitialVideoEnhanceMode(): VideoEnhanceMode = VideoEnhanceMode.OFF

    protected open fun resolveInitialVideoInfoVisible(): Boolean = false

    /** 当前方向找到了可路由频道的落地动作。 */
    protected abstract fun onChannelChosen(channel: Channel)

    /** 当前方向没有任何可路由频道时的兜底提示。 */
    protected abstract fun onNoRotatableChannel()

    /** 某个频道是否参与方向键/手势切台循环。 */
    protected abstract fun canRotateTo(channel: Channel): Boolean

    /** 真正切到目标频道（两端各自的过渡与提示）。 */
    protected abstract fun onSwitchToChannel(channel: Channel)

    /** 从侧边抽屉/共享外框抽屉点选频道。 */
    protected abstract fun onChannelPickedFromDrawer(channel: Channel)

    /**
     * 跨引擎切到 CCTV 前的尾帧交接；默认立即交接（`null` 表示无尾帧）。
     * 手机端实现为「冻结当前画面 → 截取尾帧 → 再拉起网页播放器」。
     */
    protected open fun beginCrossEngineHandoff(
        channel: Channel,
        wasPlaying: Boolean,
        inPictureInPicture: Boolean,
        onReady: (Bitmap?) -> Unit,
    ) {
        onReady(null)
    }

    /** 跨引擎切台开始时的端侧收尾（手机端立即收起全部浮层）。 */
    protected open fun onCrossEngineSwitchStarted() {}

    protected open fun openDrawer() {}

    protected open fun closeDrawer() {}

    /** 播放状态 → 端侧展示。 */
    protected abstract fun renderPlaybackState(state: PlaybackState)

    protected abstract fun onRetryHint(retryCount: Int, maxRetries: Int)

    protected abstract fun onSourceSwitchHint()

    protected abstract fun onAdMuteBadgeChanged(mutedByAd: Boolean)
}
