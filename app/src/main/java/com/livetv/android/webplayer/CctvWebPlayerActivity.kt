package com.livetv.android.webplayer

import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Rational
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.livetv.android.BuildConfig
import com.livetv.android.LiveTvApplication
import com.livetv.android.R
import com.livetv.android.data.cctv.CctvEpgEndpoints
import com.livetv.android.data.cctv.CctvEpgRepository
import com.livetv.android.databinding.ViewMobilePlayerChromeBinding
import com.livetv.android.domain.epg.CctvEpgResolution
import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.model.Channel
import com.livetv.android.domain.model.ChannelCategory
import com.livetv.android.player.PlayerAction
import com.livetv.android.ui.mobile.ChromeBackAction
import com.livetv.android.ui.mobile.LoadStage
import com.livetv.android.ui.mobile.LoadingCategoryResolver
import com.livetv.android.ui.mobile.MobileLoadingScene
import com.livetv.android.ui.mobile.MobileLoadingScenePolicy
import com.livetv.android.ui.mobile.MobileNativePlayerActivity
import com.livetv.android.ui.mobile.MobilePlayerChromeController
import com.livetv.android.ui.mobile.MobilePlayerLoadingOverlay
import com.livetv.android.ui.shared.PlayerTransitionHelper
import com.livetv.android.ui.shared.PlayerUiPreferences
import com.livetv.android.ui.mobile.PlayerChromeCapabilities
import com.livetv.android.ui.shared.PlayerTransitionAndPipPolicy
import com.livetv.android.ui.player.NativePlayerHostActivity

/**
 * CCTV 手机端 WebView 播放页（**薄 UI 壳层**）。
 *
 * 三阶段体验不变：
 * 1. **阶段一（视口聚焦 + 首帧对齐黑幕）**：整页加载官方直播页，静态脚本把 `#player` 铺满视口并隐藏外围兄弟；
 *    严格对齐首帧 `STATE_PLAYING` 撤除黑幕，7s/12s 异常兜底；
 * 2. **阶段二（纯视频）**：检测到 `<video>` 首帧起播后停止轮询，隐藏 `#player` 内部非媒体控制层，
 *    外框顶/底栏自动淡出至 `View.GONE`，单击画面呼出/隐藏；
 * 3. **阶段三（原控切换）**：点击顶栏「原控 / 纯画」恢复或隐藏官方网页控制栏。
 *
 * 分层（阶段三重构）：
 * - [CctvWebEngine]：WebView 实例、页面生命周期、代际门控、首帧轮询、1-Slot 预热池、资源拦截链；
 * - [CrossEngineSwitchCoordinator]：CCTV → MGTV/IPTV 跨引擎尾帧交接；
 * - 本类只保留壳层编排：外框挂载与显示、遮罩/撤幕视觉、收藏/横竖屏/重试入口、亮度手势、PiP、目录加载。
 *
 * 边界约束：
 * - 只注入 [CctvWebViewportFocusScript] 静态常量（由引擎执行），不模拟点击、不改播放状态；
 * - 只读访问 `ChannelCatalogStore` 用于选台抽屉（不写入目录快照）；
 * - 跨源切台到 MGTV/IPTV 前严格销毁 WebView，防止音轨重叠与内存残留。
 */
class CctvWebPlayerActivity : AppCompatActivity(), CctvWebEngine.Host, CrossEngineSwitchCoordinator.Host {

    private val logSink: LogSink
        get() = (application as? LiveTvApplication)?.logSink ?: NoOpLogSink

    private lateinit var root: FrameLayout
    private lateinit var touchContainer: CctvTouchContainer
    private lateinit var chrome: MobilePlayerChromeController
    private lateinit var loadingOverlay: MobilePlayerLoadingOverlay
    private lateinit var gestureController: CctvWebGestureController
    private lateinit var engine: CctvWebEngine
    private lateinit var coordinator: CrossEngineSwitchCoordinator

    private val generations = CctvWebSwitchGeneration()
    private val app: LiveTvApplication get() = application as LiveTvApplication
    private val audioManager by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }

    private var categories: List<ChannelCategory> = emptyList()
    private var nativeControlsVisible = false
    private var supportsPip = false
    private var switchingEngine = false

    private val backCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            if (::chrome.isInitialized && chrome.handleBackPressed() != ChromeBackAction.PASS_THROUGH) {
                return
            }
            if (engine.hasCustomView()) {
                engine.hideCustomView()
            } else {
                finish()
            }
        }
    }

    // ---------------- 生命周期 ----------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        engine = CctvWebEngine(applicationContext, generations, this, app.vodShuffleCoordinator)
        coordinator = CrossEngineSwitchCoordinator(applicationContext, this)
        engine.restartSession(coldOpen = true)
        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        supportsPip = PlayerTransitionHelper.supportsPictureInPicture(this)
        PlayerTransitionHelper.applyIncomingNoTransitionIfNeeded(this, intent)
        PlayerTransitionHelper.registerActiveMobilePlayer(this) { dismissForOtherEngine() }
        PlayerTransitionHelper.applyInitialOrientation(this, isTvDevice = false, intent = intent) { requestedOrientation = it }
        val density = resources.displayMetrics.density
        nativeControlsVisible = PlayerUiPreferences.isCctvWebControlsVisible(this)
        gestureController = CctvWebGestureController(
            touchSlopPx = ViewConfiguration.get(this).scaledTouchSlop.toFloat(),
            edgeExclusionPx = CctvWebGestureController.EDGE_EXCLUSION_DP * density,
        ).apply {
            isNativeControlsVisible = nativeControlsVisible
        }

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        setContentView(root)
        applyImmersive()

        onBackPressedDispatcher.addCallback(this, backCallback)

        val storeCategories = runCatching { app.catalogStore.getAllCategories() }.getOrDefault(emptyList())
        categories = CctvWebSwitchPolicy.resolveCategories(storeCategories)

        val rawChannelId = intent.getStringExtra(EXTRA_CHANNEL_ID) ?: DEFAULT_CHANNEL_ID
        val channelId = if (CctvWebChannel.isSupported(rawChannelId)) {
            rawChannelId
        } else {
            logSink.w(LogTag.CCTV_WEB) { "unsupported channel '$rawChannelId', falling back to $DEFAULT_CHANNEL_ID" }
            DEFAULT_CHANNEL_ID
        }
        val channelName = CctvWebSwitchPolicy.resolveChannelName(
            channelId = channelId,
            categories = categories,
            fallbackName = intent.getStringExtra(EXTRA_CHANNEL_NAME),
        )
        engine.initialize(channelId, channelName, categories)

        touchContainer = CctvTouchContainer(this)
        root.addView(touchContainer, matchParent())
        mountChrome()
        loadingOverlay = MobilePlayerLoadingOverlay(
            context = this,
            parentRoot = root,
            chromeRoot = chrome.rootView,
            onOverlayTap = {
                if (!chrome.isDrawerOpen) {
                    chrome.toggleControls()
                }
            },
            logSink = logSink,
            loadingCopyRepository = (application as LiveTvApplication).loadingCopyRepository,
        )
        applySafeAreaInsets()

        val pageUrl = engine.resolveTargetUrl(channelId, avoidCurrentVod = true)
        if (pageUrl == null) {
            showUnavailableMessage(R.string.cctv_web_unsupported)
            return
        }
        chrome.setTitle(engine.displayTitle())

        PlayerUiPreferences.setLastPlayedChannelId(this, channelId)
        updateFavoriteUi()

        if (!engine.createInitialView()) {
            showUnavailableMessage(R.string.cctv_web_unavailable)
            return
        }

        // 阶段一（待起播）默认隐藏外框仅展示居中加载胶囊；按冷启动（场景 D）或跨源切入（场景 C）分派
        val generation = generations.nextGeneration()
        chrome.dismissAllImmediately()
        val fromCrossSwitch = intent?.getBooleanExtra(PlayerTransitionAndPipPolicy.EXTRA_FROM_CROSS_SWITCH, false) == true
        val crossBitmap = PlayerTransitionHelper.consumeCrossEngineLastFrame(intent)
        if (crossBitmap != null) applyLastFrameBitmap(crossBitmap)
        val entryScene = MobileLoadingScenePolicy.resolveCctvEntryScene(
            fromCrossEngineSwitch = fromCrossSwitch,
            isSamePageSwitch = false,
            hasLastFrame = crossBitmap != null,
        )
        showOverlayVisual(crossBitmap != null, entryScene, generation, animateEntry = !fromCrossSwitch)
        ensureCatalogLoaded()

        engine.beginInitialLoad(pageUrl, generation)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyImmersive()
        ViewCompat.requestApplyInsets(root)
        if (::chrome.isInitialized) {
            if (chrome.isDrawerOpen) chrome.scrollDrawerToCurrentChannel()
            chrome.onConfigurationChangedForEpgGuide()
        }
    }

    override fun onStart() {
        super.onStart()
        engine.onHostStart()
        if (::chrome.isInitialized) chrome.setEpgGuideForeground(true)
    }
    override fun onResume() {
        super.onResume()
        switchingEngine = false
        engine.onHostResume()
        applyImmersive()
        updateAutoPipParams()
    }

    override fun onPause() {
        engine.onHostPause(isInPictureInPictureMode)
        super.onPause()
    }

    override fun onStop() {
        if (::chrome.isInitialized) chrome.setEpgGuideForeground(false)
        super.onStop()
        engine.onHostStop(isChangingConfigurations)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        engine.onTrimMemory(level)
    }

    override fun onDestroy() {
        PlayerTransitionHelper.cancelOrientationRestore(this)
        PlayerTransitionHelper.unregisterActiveMobilePlayer(this)
        coordinator.cancelPendingCapture()
        engine.onHostDestroyStart()
        if (::loadingOverlay.isInitialized) {
            loadingOverlay.release()
        }
        backCallback.isEnabled = false
        if (::chrome.isInitialized) chrome.release()
        if (::engine.isInitialized) engine.onHostDestroy()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        switchingEngine = false
        PlayerTransitionHelper.applyIncomingNoTransitionIfNeeded(this, intent)
        PlayerTransitionHelper.registerActiveMobilePlayer(this) { dismissForOtherEngine() }
        PlayerTransitionHelper.cancelOrientationRestore(this)
        if (intent.hasExtra(PlayerTransitionAndPipPolicy.EXTRA_PREFERRED_ORIENTATION)) {
            PlayerTransitionHelper.applyInitialOrientation(this, isTvDevice = false, intent = intent) { requestedOrientation = it }
        }
        val latestStore = runCatching { app.catalogStore.getAllCategories() }.getOrDefault(emptyList())
        if (latestStore.isNotEmpty()) {
            categories = CctvWebSwitchPolicy.resolveCategories(latestStore)
            engine.updateCategories(categories)
        }
        val newChannelId = intent.getStringExtra(EXTRA_CHANNEL_ID) ?: return
        val newChannelName = intent.getStringExtra(EXTRA_CHANNEL_NAME)
        val pageUrl = engine.resolveTargetUrl(newChannelId, avoidCurrentVod = true)
        if (pageUrl == null) {
            Toast.makeText(this, R.string.cctv_web_unsupported, Toast.LENGTH_SHORT).show()
            return
        }
        val fromCrossSwitch = intent.getBooleanExtra(PlayerTransitionAndPipPolicy.EXTRA_FROM_CROSS_SWITCH, false)
        engine.handleNewIntentChannel(
            channelId = newChannelId,
            channelName = newChannelName.orEmpty(),
            pageUrl = pageUrl,
            fromCrossSwitch = fromCrossSwitch,
            incomingIntent = intent,
        )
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
            logSink.i(LogTag.CCTV_WEB) { "entered picture-in-picture mode" }
            engine.onEnterPip()
            chrome.setPictureInPictureMode(true)
            if (nativeControlsVisible) {
                // 小窗期间临时隐藏官方网页控件避免遮挡视频（不改写持久化偏好）
                engine.hideNativeControlsInPage()
            }
        } else {
            logSink.i(LogTag.CCTV_WEB) { "exited picture-in-picture mode" }
            chrome.setPictureInPictureMode(false)
            if (nativeControlsVisible && !isFinishing && !isDestroyed) {
                engine.showNativeControlsInPage()
                chrome.setWebNativeControlsVisible(true)
            }
            applyImmersive()
            ViewCompat.requestApplyInsets(root)
            updateAutoPipParams()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    override fun applyImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // ---------------- 共享外框接入 ----------------

    private fun mountChrome() {
        val chromeBinding = ViewMobilePlayerChromeBinding.inflate(layoutInflater, root, false)
        root.addView(chromeBinding.chromeRoot, matchParent())
        chrome = MobilePlayerChromeController(
            binding = chromeBinding,
            capabilities = PlayerChromeCapabilities.CCTV,
            callbacks = object : MobilePlayerChromeController.Callbacks {
                override fun onAction(action: PlayerAction) {
                    when (action) {
                        PlayerAction.ToggleFavorite -> toggleCurrentFavorite()
                        PlayerAction.Reload -> retryCurrentChannel()
                        is PlayerAction.SelectChannel -> handleChannelPicked(action.channel)
                        // 网页引擎没有原生播放器控制面：其余意图不适用，忽略即可。
                        else -> Unit
                    }
                }

                override fun onBack() = finish()
                override fun onRotate() = toggleOrientation()
                override fun onLockStateChanged(locked: Boolean) {
                    gestureController.isScreenLocked = locked
                }
                override fun onToggleWebControls() = toggleNativeControls()
                override fun onEnterPip() = enterPipIfEligible(fromUserAction = true)
            },
            initialPlaying = false,
        )
        chrome.setTitle(engine.currentChannelName)
        chrome.setCatalog(categories, engine.currentChannelId)
        chrome.setWebNativeControlsVisible(nativeControlsVisible)
        chrome.setPipButtonVisible(supportsPip)
        gestureController.onVerticalAdjustmentStarted = { chrome.hideControls() }
        updateFavoriteUi()
    }

    private fun applySafeAreaInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, windowInsets ->
            chrome.applyCutoutInsets(windowInsets)
            val systemBars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            val cutout = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val gestures = windowInsets.getInsets(WindowInsetsCompat.Type.systemGestures())
            gestureController.updateEdgeExclusionInsets(
                com.livetv.android.util.PlayerTouchGestureMath.computeEdgeExclusionInsets(
                    density = resources.displayMetrics.density,
                    safeLeftPx = maxOf(systemBars.left, cutout.left, gestures.left),
                    safeTopPx = maxOf(systemBars.top, cutout.top, gestures.top),
                    safeRightPx = maxOf(systemBars.right, cutout.right, gestures.right),
                    safeBottomPx = maxOf(systemBars.bottom, cutout.bottom, gestures.bottom),
                ),
            )
            windowInsets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun toggleCurrentFavorite() {
        val nowFavorite = PlayerUiPreferences.toggleFavoriteChannel(this, engine.currentChannelId)
        updateFavoriteUi()
        chrome.showHudText(
            getString(
                if (nowFavorite) R.string.mobile_favorite_added else R.string.mobile_favorite_removed,
                engine.currentChannelName,
            ),
        )
    }

    private fun updateFavoriteUi() {
        val isFavorite = engine.currentChannelId in PlayerUiPreferences.getFavoriteChannelIds(this)
        chrome.updateFavorite(isFavorite)
    }

    private fun toggleOrientation() {
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        requestedOrientation = if (isLandscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    private fun retryCurrentChannel() {
        if (!engine.retryCurrentChannel()) {
            finish()
        }
    }

    private fun ensureCatalogLoaded() {
        if (!app.catalogStore.isEmpty()) return
        app.compositeCatalogCoordinator.refresh { loaded ->
            if (isFinishing || isDestroyed) return@refresh
            categories = CctvWebSwitchPolicy.resolveCategories(loaded)
            engine.updateCategories(categories)
            engine.updateCurrentChannelName(
                CctvWebSwitchPolicy.resolveChannelName(
                    channelId = engine.currentChannelId,
                    categories = categories,
                    fallbackName = engine.currentChannelName,
                ),
            )
            chrome.setTitle(engine.displayTitle())
            chrome.setCatalog(categories, engine.currentChannelId)
        }
    }

    private fun handleChannelPicked(channel: Channel) {
        when (val action = CctvWebSwitchPolicy.decide(engine.currentChannelId, channel)) {
            CctvWebSwitchAction.NoOp -> chrome.closeDrawer()

            CctvWebSwitchAction.UnsupportedToast -> {
                Toast.makeText(this, R.string.cctv_web_unsupported, Toast.LENGTH_SHORT).show()
            }

            is CctvWebSwitchAction.ReloadInPlace -> {
                val targetUrl = action.url.ifBlank { engine.resolveTargetUrl(action.channelId, avoidCurrentVod = true) }
                if (targetUrl == null) {
                    Toast.makeText(this, R.string.cctv_web_unsupported, Toast.LENGTH_SHORT).show()
                } else {
                    engine.updateSwitchDirection(engine.currentChannelId, action.channelId)
                    chrome.dismissAllImmediately()
                    engine.reloadChannel(action.channelId, action.channelName, targetUrl)
                }
            }

            is CctvWebSwitchAction.SwitchToNativePlayer -> {
                coordinator.start(action.channel)
            }
        }
    }

    private fun dismissForOtherEngine() {
        switchingEngine = true
        engine.destroyWebView()
        // 同 affinity 下 singleTask 新播放页与旧 PiP 共享同一 Task，
        // 仅 finish() 当前旧实例即可释放并保留新拉起的播放页，不得移除整个 Task。
        if (!isFinishing && !isDestroyed) {
            finish()
        }
    }

    // ---------------- 手势拦截容器（包裹 WebView） ----------------

    /**
     * 包裹 WebView 的原生手势分流容器：
     * - 锁屏态：屏蔽亮度/音量滑动并拦截点击，短按短暂浮现解锁按钮；
     * - 垂直滑动超 touchSlop（避让左右 24dp 边缘）：左半屏调亮度、右半屏调音量；
     * - 点击：仅在纯视频播放态拦截并切换共享控制层；待起播或「原控」态透传给 WebView。
     */
    private inner class CctvTouchContainer(context: Context) : FrameLayout(context) {

        private var intercepted = false
        private var loadingAtDown = false

        override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
            // 防止 WebView 抢占触摸流后屏蔽待起播/原控态下的亮度与音量垂直手势
        }

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            if (chrome.isDrawerOpen) return false

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    intercepted = false
                    loadingAtDown =
                        ::loadingOverlay.isInitialized && loadingOverlay.isOverlayVisible
                    gestureController.forceCaptureTap = false
                    gestureController.onTouchDown(
                        x = event.x,
                        y = event.y,
                        viewWidthPx = width,
                        startBrightness = readCurrentBrightness(),
                        startVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC),
                        maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC),
                    )
                    if (gestureController.shouldCaptureTap() &&
                        (!loadingAtDown || gestureController.isScreenLocked)
                    ) {
                        intercepted = true
                        return true
                    }
                    return false
                }

                MotionEvent.ACTION_MOVE -> {
                    val action = gestureController.onTouchMove(event.x, event.y, height)
                    if (handleAdjustmentAction(action)) {
                        intercepted = true
                        return true
                    }
                    return false
                }

                MotionEvent.ACTION_UP -> {
                    if (!intercepted && loadingAtDown && gestureController.isTapCandidate() &&
                        !gestureController.isScreenLocked
                    ) {
                        gestureController.forceCaptureTap = true
                        intercepted = true
                        return true
                    }
                    gestureController.onTouchUp()
                    intercepted = false
                    loadingAtDown = false
                    return false
                }

                MotionEvent.ACTION_CANCEL -> {
                    gestureController.onTouchCancel()
                    intercepted = false
                    loadingAtDown = false
                    return false
                }
            }
            return false
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!intercepted) {
                        gestureController.onTouchDown(
                            x = event.x,
                            y = event.y,
                            viewWidthPx = width,
                            startBrightness = readCurrentBrightness(),
                            startVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC),
                            maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC),
                            viewHeightPx = height,
                        )
                    }
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val action = gestureController.onTouchMove(event.x, event.y, height)
                    handleAdjustmentAction(action)
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    intercepted = false
                    when (gestureController.onTouchUp()) {
                        GestureAction.ToggleTopBar -> {
                            performClick()
                            if (!::loadingOverlay.isInitialized ||
                                !loadingOverlay.performOverlayTapIfVisible()
                            ) {
                                chrome.toggleControls()
                            }
                        }

                        GestureAction.ToggleLockButton -> {
                            performClick()
                            chrome.onSingleTapWhileLocked()
                        }

                        GestureAction.EndAdjustment -> chrome.hideHudDelayed()
                        else -> Unit
                    }
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    intercepted = false
                    if (gestureController.onTouchCancel() == GestureAction.EndAdjustment) {
                        chrome.hideHudDelayed()
                    }
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        override fun performClick(): Boolean = super.performClick()
    }

    private fun handleAdjustmentAction(action: GestureAction): Boolean = when (action) {
        is GestureAction.AdjustBrightness -> {
            applyBrightness(action.brightness)
            chrome.showHudMeter(MobilePlayerChromeController.HudIcon.BRIGHTNESS, action.percent)
            true
        }

        is GestureAction.AdjustVolume -> {
            if (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) != action.volume) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, action.volume, 0)
            }
            chrome.showHudMeter(MobilePlayerChromeController.HudIcon.VOLUME, action.percent)
            true
        }

        GestureAction.LockedDragIntercepted -> {
            chrome.onLockedDragIntercepted()
            true
        }

        else -> false
    }

    private fun readCurrentBrightness(): Float =
        com.livetv.android.ui.shared.PlayerTouchGestureController.readCurrentBrightness(this, window)

    private fun applyBrightness(value: Float) {
        val attrs = window.attributes
        attrs.screenBrightness = value.coerceIn(
            CctvWebGestureController.MIN_BRIGHTNESS,
            CctvWebGestureController.MAX_BRIGHTNESS,
        )
        window.attributes = attrs
    }

    // ---------------- 首帧对齐黑幕与尾帧冻结（视觉层） ----------------

    private fun matchParent() = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT,
    )

    private fun switchingDisplayName(): String =
        engine.currentChannelName.ifBlank { engine.currentChannelId }

    private fun showOverlayVisual(
        translucentForLastFrame: Boolean,
        scene: MobileLoadingScene,
        generation: Long,
        animateEntry: Boolean,
    ) {
        restoreChromeVisibility()
        chrome.beginChannelSwitch()
        if (::loadingOverlay.isInitialized) {
            val channelName = switchingDisplayName()
            loadingOverlay.showForCctvScene(
                scene = scene,
                channelName = channelName,
                generation = generation,
                translucentForLastFrame = translucentForLastFrame,
                animateEntry = animateEntry,
                categoryKey = LoadingCategoryResolver.resolve(engine.currentChannelId, channelName, categories),
            )
            refreshProgramInfo(engine.currentChannelId, generation)
        }
        chrome.onLoadingOverlayShown()
        chrome.rootView.bringToFront()
    }

    private fun refreshProgramInfo(channelId: String, generation: Long) {
        val id = CctvEpgEndpoints.resolveEpgId(categories, channelId)
        if (id.isEmpty() || id == CctvEpgRepository.SKIP_EPG_ID) return
        val repository = app.cctvEpgRepository
        fun bind(resolution: CctvEpgResolution) {
            if (isFinishing || isDestroyed) return
            val playing = resolution as? CctvEpgResolution.Playing
            loadingOverlay.bindProgramInfo(playing?.program?.title, playing?.next?.title, generation)
            chrome.bindEpgGuide(repository.currentPrograms(id), switchingDisplayName(), id,
                isGenerationCurrent(generation), true)
        }
        bind(repository.resolveNow(id))
        repository.refreshAsync(id) { resolution -> root.post { bind(resolution) } }
    }

    private fun showUnavailableMessage(messageRes: Int) {
        chrome.setPlaying(false)
        chrome.showError(message = getString(messageRes), showRetry = false)
    }

    // ---------------- 纯视频 / 网页控件 ----------------

    private fun toggleNativeControls() {
        applyPureVideoState(nativeControls = !nativeControlsVisible)
    }

    private fun applyPureVideoState(nativeControls: Boolean) {
        nativeControlsVisible = nativeControls
        PlayerUiPreferences.setCctvWebControlsVisible(this, nativeControls)
        gestureController.isNativeControlsVisible = nativeControls
        engine.applyPureVideo(nativeControlsVisible = nativeControls)
        // 「网页控件」态由共享外框保持顶栏常驻（露出「退出原控」）、底栏自动隐藏避免与网页底栏重叠
        chrome.setWebNativeControlsVisible(nativeControls)
    }

    // ---------------- 画中画 ----------------

    private fun canEnterPipNow(): Boolean = PlayerTransitionAndPipPolicy.canEnterPip(
        isTvDevice = false,
        supportsPipFeature = supportsPip,
        isSwitchingEngine = switchingEngine,
        isErrorState = engine.hasLoadFailure,
        isPlaybackReady = engine.isPlaying,
        isFinishingOrDestroyed = isFinishing || isDestroyed,
    )

    private fun buildPipParams(): PictureInPictureParams {
        val ratio = PlayerTransitionAndPipPolicy.resolvePipAspectRatio(16, 9)
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(ratio.numerator, ratio.denominator))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setSeamlessResizeEnabled(true)
            builder.setAutoEnterEnabled(canEnterPipNow())
        }
        return builder.build()
    }

    private fun updateAutoPipParams() {
        if (!supportsPip || isFinishing || isDestroyed) return
        runCatching { setPictureInPictureParams(buildPipParams()) }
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
                chrome.showHudText(getString(R.string.player_pip_not_ready))
            }
            return
        }
        chrome.setPictureInPictureMode(true)
        if (nativeControlsVisible) {
            engine.hideNativeControlsInPage()
        }
        val entered = runCatching { enterPictureInPictureMode(buildPipParams()) }.getOrDefault(false)
        if (!entered) {
            chrome.setPictureInPictureMode(false)
            if (nativeControlsVisible) {
                engine.showNativeControlsInPage()
                chrome.setWebNativeControlsVisible(true)
            }
        }
    }

    // ---------------- CctvWebEngine.Host ----------------

    override fun container(): ViewGroup? = if (::touchContainer.isInitialized) touchContainer else null
    override fun hostContext(): Context = this
    override fun rootContainer(): ViewGroup? = if (::root.isInitialized) root else null
    override fun isNativeControlsVisible(): Boolean = nativeControlsVisible
    override fun isHostInPipMode(): Boolean = isInPictureInPictureMode
    override fun isSwitchingEngine(): Boolean = switchingEngine
    override fun isHostFinishingOrDestroyed(): Boolean = isFinishing || isDestroyed
    override fun window(): Window? = window
    override fun decorWidth(): Int = window?.decorView?.width ?: 0
    override fun decorHeight(): Int = window?.decorView?.height ?: 0
    override fun onGestureRevealed() { gestureController.isRevealed = true }
    override fun onRevealWithoutPlayback() { chrome.showControls(animate = true) }
    override fun onPipParamsInvalidated() { updateAutoPipParams() }
    override fun hideChromeError() { chrome.hideError() }
    override fun dismissChromeImmediately() { chrome.dismissAllImmediately() }
    override fun dismissAllImmediately() { chrome.dismissAllImmediately() }
    override fun onCatalogChanged() { chrome.setCatalog(categories, engine.currentChannelId) }
    override fun onUnavailable(messageRes: Int) { showUnavailableMessage(messageRes) }
    override fun isOverlayVisible(): Boolean =
        ::loadingOverlay.isInitialized && loadingOverlay.isOverlayVisible
    override fun hasVisibleLastFrame(): Boolean =
        ::loadingOverlay.isInitialized && loadingOverlay.hasVisibleLastFrame()
    override fun copyCurrentLastFrame(): Bitmap? =
        if (::loadingOverlay.isInitialized) loadingOverlay.copyCurrentLastFrame() else null
    override fun isPlaying(): Boolean = engine.isPlaying
    override fun currentView(): WebView? = engine.currentView()
    override fun isSuspendedInBackground(): Boolean = engine.isSuspendedInBackground
    override fun nextGeneration(): Long = generations.nextGeneration()
    override fun isGenerationCurrent(generation: Long): Boolean = generations.isCurrent(generation)
    override fun setSwitchingEngine(switching: Boolean) { switchingEngine = switching }
    override fun isChromeRootGone(): Boolean = ::chrome.isInitialized && chrome.rootView.visibility == View.GONE
    override fun prepareSwitch(targetChannelName: String) { engine.prepareCrossEngineSwitch(targetChannelName) }

    override fun onChannelCommitted(
        previousChannelId: String,
        channelId: String,
        channelName: String,
        displayTitle: String,
    ) {
        PlayerUiPreferences.setLastPlayedChannelId(this, channelId)
        PlayerUiPreferences.recordCctvSwitch(this, previousChannelId, channelId)
        chrome.setTitle(displayTitle)
        chrome.setCatalog(categories, channelId)
        updateFavoriteUi()
    }

    override fun onChannelPrefsReset() {
        nativeControlsVisible = PlayerUiPreferences.isCctvWebControlsVisible(this)
        gestureController.reset()
        gestureController.isNativeControlsVisible = nativeControlsVisible
    }

    override fun onPlayingChanged(playing: Boolean) {
        gestureController.isPlaying = playing
        gestureController.isNativeControlsVisible = nativeControlsVisible
        chrome.setPlaying(playing)
    }

    override fun onWebControlsChromeChanged(visible: Boolean, revealTopBar: Boolean) =
        chrome.setWebNativeControlsVisible(visible, revealTopBar)

    override fun showOverlay(
        translucentForLastFrame: Boolean,
        scene: MobileLoadingScene,
        generation: Long,
        animateEntry: Boolean,
    ) = showOverlayVisual(translucentForLastFrame, scene, generation, animateEntry)

    override fun showOverlay(translucentForLastFrame: Boolean) {
        showOverlayVisual(
            translucentForLastFrame = translucentForLastFrame,
            scene = MobileLoadingScene.SCENE_B_CCTV_SWITCH,
            generation = generations.current,
            animateEntry = true,
        )
    }

    override fun hideOverlay(animate: Boolean, generation: Long?) {
        if (!::loadingOverlay.isInitialized) return
        if (generation == null) {
            loadingOverlay.hide(animate = animate)
        } else {
            loadingOverlay.hide(animate = animate, generation = generation)
        }
        chrome.onLoadingOverlayHidden()
        chrome.markPlaybackReady()
        (application as LiveTvApplication).loadingCopyRepository.refreshIfNeededAsync()
    }

    override fun applyLastFrameBitmap(bitmap: Bitmap) {
        if (::loadingOverlay.isInitialized) loadingOverlay.applyLastFrameBitmap(bitmap)
    }

    override fun clearLastFrame() {
        if (::loadingOverlay.isInitialized) loadingOverlay.clearLastFrameView()
    }

    override fun onStageSignal(generation: Long, stage: LoadStage) {
        if (::loadingOverlay.isInitialized) loadingOverlay.onStageSignal(generation, stage)
    }

    override fun onLoadFailure(messageRes: Int, showRetry: Boolean, generation: Long) {
        chrome.setPlaying(false)
        chrome.showError(message = getString(messageRes), showRetry = showRetry)
    }

    override fun restoreChromeVisibility() {
        if (::chrome.isInitialized && chrome.rootView.visibility != View.VISIBLE) chrome.rootView.visibility = View.VISIBLE
    }

    override fun hideChromeRoot() {
        if (::chrome.isInitialized) chrome.rootView.visibility = View.GONE
    }

    override fun startNativePlayer(targetChannel: Channel, handoffBitmap: Bitmap?) {
        PlayerUiPreferences.setLastPlayedChannelId(this, targetChannel.id)
        engine.destroyWebView()
        val targetIntent = Intent(this, MobileNativePlayerActivity::class.java)
            .putExtra(NativePlayerHostActivity.EXTRA_CHANNEL_ID, targetChannel.id)
            .putExtra(NativePlayerHostActivity.EXTRA_CHANNEL_NAME, targetChannel.name)
            .putExtra(NativePlayerHostActivity.EXTRA_STREAM_URL, targetChannel.streamUrl)
        PlayerTransitionHelper.startSeamlessCrossEngineSwitch(
            from = this,
            targetIntent = targetIntent,
            currentRequestedOrientation = requestedOrientation,
        )
        finish()
    }


    companion object {
        /** 由手机端频道列表或播放页抽屉传入的 `cctv:` 频道 id。 */
        const val EXTRA_CHANNEL_ID = "com.livetv.android.extra.CCTV_CHANNEL_ID"
        const val EXTRA_CHANNEL_NAME = "com.livetv.android.extra.CCTV_CHANNEL_NAME"

        private const val DEFAULT_CHANNEL_ID = "cctv:cctv1"
    }
}
