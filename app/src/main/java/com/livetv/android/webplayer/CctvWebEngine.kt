package com.livetv.android.webplayer

import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.MutableContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.livetv.android.LiveTvApplication
import com.livetv.android.R
import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.model.Channel
import com.livetv.android.domain.model.ChannelCategory
import com.livetv.android.domain.stream.VodShuffleCoordinator
import com.livetv.android.ui.mobile.LoadStage
import com.livetv.android.ui.mobile.MobileLoadingScene
import com.livetv.android.ui.mobile.MobileLoadingScenePolicy
import com.livetv.android.ui.shared.PlayerTransitionHelper
import com.livetv.android.ui.shared.PlayerUiPreferences
import java.io.ByteArrayInputStream
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** 纯 JVM 可测的生命周期判定，避免 WebView 崩溃/PiP 分支依赖 Activity 才能验证。 */
internal object CctvWebLifecyclePolicy {
    fun isMainRendererCrash(
        warmSlotMatch: Boolean,
        previousSlotMatch: Boolean,
        mainViewMatch: Boolean,
    ): Boolean = !warmSlotMatch && !previousSlotMatch && mainViewMatch

    fun shouldScheduleBackgroundSuspend(
        isChangingConfigurations: Boolean,
        isFinishingOrDestroyed: Boolean,
        hasWebView: Boolean,
        loadFailed: Boolean,
        isInPipMode: Boolean,
    ): Boolean = !isChangingConfigurations &&
        !isFinishingOrDestroyed &&
        hasWebView &&
        !loadFailed &&
        !isInPipMode

    fun shouldSuspendInBackground(
        isFinishingOrDestroyed: Boolean,
        loadFailed: Boolean,
        isInPipMode: Boolean,
    ): Boolean = !isFinishingOrDestroyed && !loadFailed && !isInPipMode
}

/**
 * CCTV 手机端 WebView 播放引擎：独占 WebView 实例与页面生命周期，不依赖任何 Activity 类型。
 *
 * 承接自 `CctvWebPlayerActivity` 的全部 WebView 细节：
 * - **实例与回收**：`MutableContextWrapper(applicationContext)` 隔离、`onRenderProcessGone` 彻底销毁、后台硬休眠；
 * - **导航与代际**：`webViewNavigationGeneration` / `activeTimeoutGeneration` / `activePollGeneration` /
 *   `activeVodEndedGeneration` 四道门控，全部异步回调按 [CctvWebSwitchGeneration] 校验；
 * - **首帧对齐**：100→150→1000ms 阶梯轮询 `CHECK_STATE_SCRIPT`，`STATE_READY` 只推进阶段不撤幕，
 *   严格对齐 `STATE_PLAYING` 或 7s/12s 兜底超时后才回调壳层撤幕；
 * - **1-Slot 预热池**：静音相邻台预热、`previousSlot` 2s TTL 热恢复、`promoteWarmSlot` 同步代次；
 * - **资源拦截链**：`CctvWebResourceBlocker` 门控 + `CctvWebStaticResourceCache.getIfPresent` 纯内存命中。
 *
 * 与壳层（`CctvWebPlayerActivity`）只通过 [Host] 回调交互，**不向壳层暴露 WebView 实例**
 * （唯一例外 [currentView]，供跨引擎 PixelCopy 尾帧捕获与 Context 隔离检查使用）。
 */
internal class CctvWebEngine(
    private val applicationContext: Context,
    private val switchGeneration: CctvWebSwitchGeneration,
    private val host: Host,
    private val vodShuffleCoordinator: VodShuffleCoordinator,
) {

    /** 壳层能力回调：引擎只描述「发生了什么」，视觉与偏好写入全部由壳层决定。 */
    interface Host {
        /** WebView 挂载容器（壳层的手势拦截 FrameLayout）。 */
        fun container(): ViewGroup?

        /** 壳层根容器（官方全屏自定义视图必须挂在 chrome 之上）。 */
        fun rootContainer(): ViewGroup?

        /** 构造 WebView 时临时绑定的宿主 Context（Activity），销毁前必须回退到 applicationContext。 */
        fun hostContext(): Context

        fun applyImmersive()

        /** 频道提交：同步标题/目录/收藏/最近播放与切台统计。 */
        fun onChannelCommitted(
            previousChannelId: String,
            channelId: String,
            channelName: String,
            displayTitle: String,
        )

        /** 切台后的偏好/手势复位：重读网页控件可见性并复位手势状态。 */
        fun onChannelPrefsReset()

        /** 清掉外框错误态（切台/热转正前必须先收错误面板）。 */
        fun hideChromeError()

        fun onCatalogChanged()

        fun onPlayingChanged(playing: Boolean)

        fun isNativeControlsVisible(): Boolean

        fun onWebControlsChromeChanged(visible: Boolean, revealTopBar: Boolean = true)

        fun showOverlay(
            translucentForLastFrame: Boolean,
            scene: MobileLoadingScene,
            generation: Long,
            animateEntry: Boolean,
        )

        /** [generation] 为 null 表示按遮罩自身代次撤幕（异常态/瞬转正场景）。 */
        fun hideOverlay(animate: Boolean, generation: Long?)

        fun isOverlayVisible(): Boolean

        /** 超时兜底揭幕时仍未起播：亮出共享控制栏，保证用户可返回/切台/刷新。 */
        fun onRevealWithoutPlayback()

        fun onGestureRevealed()

        fun hasVisibleLastFrame(): Boolean

        fun applyLastFrameBitmap(bitmap: Bitmap)

        fun clearLastFrame()

        fun onStageSignal(generation: Long, stage: LoadStage)

        fun onLoadFailure(messageRes: Int, showRetry: Boolean, generation: Long)

        fun onUnavailable(messageRes: Int)

        fun restoreChromeVisibility()

        fun dismissChromeImmediately()

        /** 共享外框根视图当前是否已整层隐藏（PixelCopy 前的 2-Vsync 提交判定）。 */
        fun isChromeRootGone(): Boolean

        fun hideChromeRoot()

        fun onPipParamsInvalidated()

        fun isHostInPipMode(): Boolean

        fun isSwitchingEngine(): Boolean

        fun isHostFinishingOrDestroyed(): Boolean

        /** PixelCopy 尾帧捕获所需的宿主 Window（跨引擎与同页切台共用）。 */
        fun window(): Window?

        fun decorWidth(): Int

        fun decorHeight(): Int
    }

    private val logSink: LogSink
        get() = (applicationContext as? LiveTvApplication)?.logSink ?: NoOpLogSink

    /** 播放性能打点协作者：复用页面加载世代与首帧回执，壳层 Activity 零增行。 */
    private val perfMonitor: CctvWebPerformanceMonitor by lazy {
        CctvWebPerformanceMonitor(logSink) { snapshot ->
            (applicationContext as? LiveTvApplication)?.perfDebugBridge?.onPerfSnapshot(snapshot)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private var webView: WebView? = null

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var webChromeClient: WebChromeClient? = null

    var currentChannelId: String = DEFAULT_CHANNEL_ID
        private set

    var currentChannelName: String = ""
        private set

    var categories: List<ChannelCategory> = emptyList()
        private set

    private var baseUserAgent: String = ""
    private var currentVodUrl: String? = null
    private var currentVodTitle: String? = null

    private var webViewNavigationGeneration: Long = 0L
    private var activeTimeoutGeneration: Long = 0L
    private var activePollGeneration: Long = 0L
    private var activeVodEndedGeneration: Long = 0L

    @Volatile
    private var lastObservedStageOrder: Int = 0
    private var pixelCopyTimeoutRunnable: Runnable? = null
    private var pendingChoreographerCallback: Choreographer.FrameCallback? = null

    private var revealed = false
    private var startedAt = 0L
    private var playing = false
    private var awaitingPageCommit = false
    private var suspendedInBackground = false
    private var loadFailed = false

    private var focusScriptInjectedGeneration: Long = -1L
    private var focusScriptInjectedUrl: String? = null
    private var sessionOpenedAtMs: Long = 0L
    private var loadStartedAtMs: Long = 0L
    private var pageCommittedAtMs: Long = 0L
    private var sessionIsColdOpen: Boolean = true
    private var sessionWarmPromoted: Boolean = false
    private var sessionStartCacheHit: Long = 0L
    private var sessionStartCacheMiss: Long = 0L
    private var ttffLoggedGeneration: Long = -1L
    private var sessionPromoteMode: String = PROMOTE_MODE_NONE
    private var sessionWarmManifestAgeMs: Long = -1L
    private var warmWatchdogGeneration: Long = -1L
    private val warmPreloadWebViews: MutableSet<WebView> =
        Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap()))

    private data class WarmSlot(
        val channelId: String,
        val channelName: String,
        val url: String,
        val webView: WebView,
        var isPlaying: Boolean = false,
        var failed: Boolean = false,
        var focusScriptInjected: Boolean = false,
    )

    private var warmSlot: WarmSlot? = null
    private var previousSlot: WarmSlot? = null
    private var previousActiveWasPlayingForKeep: Boolean = false
    private var previousActiveChannelIdForKeep: String? = null
    private var previousActiveChannelNameForKeep: String? = null
    private var previousActiveChannelUrlForKeep: String? = null
    private var lastSwitchDirection: Int = 1

    private val backgroundSuspendRunnable = Runnable { suspendWebViewInBackground() }
    private val vodEndedPollRunnable = Runnable { pollVodEndedState() }
    private val warmPoolPrepareRunnable = Runnable { prepareWarmSlot() }
    private val warmPoolPollRunnable = Runnable { pollWarmSlotState() }
    private val warmPromoteWatchdogRunnable = Runnable {
        val gen = warmWatchdogGeneration
        if (!switchGeneration.isCurrent(gen) || playing || host.isHostFinishingOrDestroyed()) return@Runnable
        if (lastObservedStageOrder >= LoadStage.DECODING.order) return@Runnable
        val activeView = webView ?: return@Runnable
        triggerWarmReloadFallback(activeView, gen)
    }
    private val previousSlotExpireRunnable = Runnable {
        destroyPreviousSlot()
        scheduleWarmSlotPrepare()
    }

    private val revealTimeoutRunnable = Runnable {
        val gen = activeTimeoutGeneration
        if (!switchGeneration.isCurrent(gen)) return@Runnable
        awaitingPageCommit = false
        reveal(gen)
        if (!playing && webView != null) {
            schedulePoll(gen, POLL_INTERVAL_MS)
        }
    }

    private val pollRunnable: Runnable = Runnable { pollState() }

    val isPlaying: Boolean get() = playing
    val hasLoadFailure: Boolean get() = loadFailed
    val isSuspendedInBackground: Boolean get() = suspendedInBackground
    val isRevealed: Boolean get() = revealed

    /** 仅供跨引擎 PixelCopy 尾帧捕获与 Context 隔离检查读取，禁止长期持有。 */
    fun currentView(): WebView? = webView

    // ---------------- 初始化与状态同步 ----------------

    fun initialize(channelId: String, channelName: String, categories: List<ChannelCategory>) {
        currentChannelId = channelId
        currentChannelName = channelName
        this.categories = categories
    }

    fun updateCategories(newCategories: List<ChannelCategory>) {
        categories = newCategories
    }

    fun updateCurrentChannelName(name: String) {
        currentChannelName = name
    }

    fun displayTitle(): String {
        val vodTitle = currentVodTitle
        return if (CctvWebChannel.isVodPoolChannel(currentChannelId) && !vodTitle.isNullOrBlank()) {
            "CCTV-4K · $vodTitle"
        } else {
            currentChannelName
        }
    }

    /** 会话计时基线：冷启动（场景 D）与切台/跨引擎（场景 B/C）共用，只重置不改变判定逻辑。 */
    fun restartSession(coldOpen: Boolean) {
        sessionOpenedAtMs = System.currentTimeMillis()
        sessionIsColdOpen = coldOpen
        sessionWarmPromoted = false
        sessionStartCacheHit = CctvWebStaticResourceCache.hitCount
        sessionStartCacheMiss = CctvWebStaticResourceCache.missCount
        sessionPromoteMode = PROMOTE_MODE_NONE
        sessionWarmManifestAgeMs = -1L
        mainHandler.removeCallbacks(warmPromoteWatchdogRunnable)
    }

    // ---------------- 首帧对齐轮询 ----------------

    private fun schedulePoll(generation: Long, delayMs: Long) {
        if (!switchGeneration.isCurrent(generation)) return
        activePollGeneration = generation
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.postDelayed(pollRunnable, delayMs)
    }

    private fun pollState() {
        if (loadFailed) return
        val view = webView ?: return
        val generation = activePollGeneration
        if (!switchGeneration.isCurrent(generation)) return
        if (playing || awaitingPageCommit) return

        val elapsed = System.currentTimeMillis() - startedAt
        val focusTimeoutMs = CctvWebChannel.focusTimeoutMs(currentChannelId)
        if (!revealed && elapsed >= focusTimeoutMs) {
            reveal(generation)
        }
        val nextDelay = when {
            elapsed >= SLOW_POLL_AFTER_MS -> SLOW_POLL_INTERVAL_MS
            elapsed < 3_000L -> FAST_POLL_INTERVAL_MS
            else -> POLL_INTERVAL_MS
        }

        view.evaluateJavascript(CctvWebViewportFocusScript.CHECK_STATE_SCRIPT) { raw ->
            if (!switchGeneration.isCurrent(generation)) return@evaluateJavascript
            if (loadFailed) return@evaluateJavascript
            if (host.isHostFinishingOrDestroyed() || playing || awaitingPageCommit) return@evaluateJavascript
            when (raw?.trim()?.trim('"')) {
                STATE_PLAYING -> {
                    onPlaybackDetected(generation)
                    reveal(generation)
                }

                STATE_READY -> {
                    // 视频元素已就位但首帧尚未起播：推进至 DECODING 阶段并继续保留黑幕/尾帧直到真首帧播放或超时兜底，
                    // 避免提前撤幕暴露官方加载态与控制栏残影。
                    host.onStageSignal(generation, LoadStage.DECODING)
                    schedulePoll(generation, nextDelay)
                }

                else -> {
                    schedulePoll(generation, nextDelay)
                }
            }
        }
    }

    // ---------------- WebView 创建与挂载 ----------------

    /** 冷启动挂载：构造 → 绑定 UA → 挂到壳层容器。返回是否成功。 */
    fun createInitialView(): Boolean {
        val created = runCatching { buildWebView() }.getOrNull() ?: return false
        webView = created
        applyUserAgentForChannel(created, currentChannelId)
        host.container()?.addView(created, matchParent())
        return true
    }

    /** 兜底重建（重试 / onNewIntent / 渲染进程恢复后）：已存在则直接返回 true。 */
    fun ensureView(): Boolean {
        if (webView != null) return true
        val recreated = runCatching { buildWebView() }.getOrNull() ?: return false
        webView = recreated
        host.container()?.addView(recreated, matchParent())
        return true
    }

    @Suppress("DEPRECATION")
    @SuppressLint("SetJavaScriptEnabled")
    private fun buildWebView(): WebView {
        val contextWrapper = MutableContextWrapper(applicationContext).apply {
            baseContext = host.hostContext()
        }
        val view = WebView(contextWrapper)
        view.setBackgroundColor(Color.BLACK)
        view.setLayerType(View.LAYER_TYPE_NONE, null)
        view.isVerticalScrollBarEnabled = false
        view.isHorizontalScrollBarEnabled = false
        view.overScrollMode = View.OVER_SCROLL_NEVER
        applyRequestedVideoFrameRate(view)

        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            setGeolocationEnabled(false)
            setSaveFormData(false)
            cacheMode = WebSettings.LOAD_DEFAULT
            if (baseUserAgent.isEmpty()) {
                baseUserAgent = userAgentString
            }
            userAgentString = CctvWebUserAgent.resolveForChannel(baseUserAgent, currentChannelId)
        }

        view.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                if (request.isForMainFrame) return super.shouldInterceptRequest(view, request)
                val uri = request.url
                val isWarmPreloadOnly = CctvWebWarmPoolPolicy.shouldBlockMediaDuringPreload(
                    view in warmPreloadWebViews,
                )
                if (webView === view) {
                    MobileLoadingScenePolicy.classifyCctvNetworkSignal(uri.host, uri.path)?.let { stage ->
                        notifyObservedNetworkStage(stage)
                    }
                }
                val blocked = CctvWebResourceBlocker.match(
                    host = uri.host,
                    path = uri.path,
                    query = uri.query,
                    isWarmPreloadOnly = isWarmPreloadOnly,
                )
                if (blocked != null) {
                    return WebResourceResponse(
                        blocked.mimeType,
                        "utf-8",
                        blocked.statusCode,
                        blocked.reasonPhrase,
                        blocked.headers,
                        ByteArrayInputStream(blocked.body),
                    )
                }
                CctvWebStaticResourceCache.getIfPresent(
                    url = uri.toString(),
                    method = request.method,
                    host = uri.host,
                    path = uri.path,
                )?.let { cached ->
                    return cached
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                val target = request.url.toString()
                if (CctvWebNavigationPolicy.isAllowed(target)) return false
                logSink.w(LogTag.CCTV_WEB) { CctvWebNavigationPolicy.describeForLog(target) }
                return true
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                if (url == ABOUT_BLANK) return
                if (loadFailed) return
                warmSlot?.takeIf { it.webView === view }?.let { slot ->
                    if (!slot.focusScriptInjected) {
                        slot.focusScriptInjected = true
                        injectWarmSlotScripts(view)
                    }
                    return
                }
                if (previousSlot?.webView === view) return
                val navGen = webViewNavigationGeneration
                if (!switchGeneration.isCurrent(navGen)) return
                if (pageCommittedAtMs == 0L) {
                    pageCommittedAtMs = System.currentTimeMillis()
                }
                if (focusScriptInjectedGeneration != navGen || focusScriptInjectedUrl != url) {
                    focusScriptInjectedGeneration = navGen
                    focusScriptInjectedUrl = url
                    injectFocusScript(view, navGen)
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (url == ABOUT_BLANK) return
                if (loadFailed) return
                warmSlot?.takeIf { it.webView === view }?.let { slot ->
                    if (!slot.focusScriptInjected) {
                        slot.focusScriptInjected = true
                        injectWarmSlotScripts(view)
                    }
                    return
                }
                if (previousSlot?.webView === view) return
                val navGen = webViewNavigationGeneration
                if (!switchGeneration.isCurrent(navGen)) return
                if (focusScriptInjectedGeneration != navGen || focusScriptInjectedUrl != url) {
                    focusScriptInjectedGeneration = navGen
                    focusScriptInjectedUrl = url
                    injectFocusScript(view, navGen)
                }
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                if (!request.isForMainFrame) return
                if (warmSlot?.webView === view || previousSlot?.webView === view) return slotError(view)
                val navGen = webViewNavigationGeneration
                if (!switchGeneration.isCurrent(navGen)) return
                awaitingPageCommit = false
                logSink.w(LogTag.CCTV_WEB) { "main frame error: ${error.errorCode} gen=$navGen" }
                showLoadFailure(R.string.cctv_web_load_failed, navGen)
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: WebResourceResponse,
            ) {
                if (!request.isForMainFrame) return
                if (view !== webView) return slotError(view)
                if (switchGeneration.isCurrent(webViewNavigationGeneration)) {
                    awaitingPageCommit = false
                    perfMonitor.onHttpError(webViewNavigationGeneration, errorResponse.statusCode)
                    logSink.w(LogTag.CCTV_WEB) {
                        "main frame http: ${errorResponse.statusCode} gen=$webViewNavigationGeneration"
                    }
                    showLoadFailure(R.string.cctv_web_load_failed, webViewNavigationGeneration)
                }
            }

            override fun onRenderProcessGone(
                view: WebView,
                detail: RenderProcessGoneDetail,
            ): Boolean {
                logSink.w(LogTag.CCTV_WEB) {
                    "renderer gone: crash=${detail.didCrash()} priority=${detail.rendererPriorityAtExit()}"
                }
                (view.parent as? ViewGroup)?.removeView(view)
                warmPreloadWebViews.remove(view)
                (view.context as? MutableContextWrapper)?.baseContext = applicationContext
                view.webChromeClient = null
                view.removeAllViews()
                view.destroy()
                val isWarmSlotCrash = warmSlot?.webView === view
                val isPreviousSlotCrash = previousSlot?.webView === view
                val isMainCrash = CctvWebLifecyclePolicy.isMainRendererCrash(
                    warmSlotMatch = isWarmSlotCrash,
                    previousSlotMatch = isPreviousSlotCrash,
                    mainViewMatch = webView === view,
                )
                if (isWarmSlotCrash) {
                    mainHandler.removeCallbacks(warmPoolPollRunnable)
                    warmSlot = null
                    return true
                }
                if (isPreviousSlotCrash) {
                    mainHandler.removeCallbacks(previousSlotExpireRunnable)
                    previousSlot = null
                    return true
                }
                if (!isMainCrash) return true
                // 只有主 WebView 崩溃才清理全局 Cookie/WebStorage，避免预热槽连累正在播放的主页面。
                switchGeneration.nextGeneration()
                runCatching {
                    CookieManager.getInstance().removeAllCookies(null)
                    CookieManager.getInstance().flush()
                    WebStorage.getInstance().deleteAllData()
                }
                cancelPendingPixelCopy()
                host.clearLastFrame()
                destroyWarmSlot()
                destroyPreviousSlot()
                webChromeClient = null
                if (webView === view) webView = null
                suspendedInBackground = false
                mainHandler.removeCallbacks(backgroundSuspendRunnable)
                showLoadFailure(R.string.cctv_web_renderer_gone, switchGeneration.current)
                return true
            }
        }

        val chromeClient = object : WebChromeClient() {
            // 官方页若调用 window.close()，默认实现可能连带结束宿主 Activity；这里显式忽略，
            // 退出只允许由用户按返回键触发。
            override fun onCloseWindow(window: WebView) {
                logSink.w(LogTag.CCTV_WEB) { "ignored page window.close()" }
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (customView != null) {
                    callback.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                host.rootContainer()?.addView(view, matchParent())
                webView?.visibility = View.GONE
                host.applyImmersive()
            }

            override fun onHideCustomView() {
                val activeCustomView = customView ?: return
                host.rootContainer()?.removeView(activeCustomView)
                customView = null
                customViewCallback?.onCustomViewHidden()
                customViewCallback = null
                webView?.visibility = View.VISIBLE
                host.applyImmersive()
            }
        }
        webChromeClient = chromeClient
        view.webChromeClient = chromeClient
        return view
    }

    fun hasCustomView(): Boolean = customView != null

    fun hideCustomView() {
        webChromeClient?.onHideCustomView()
    }

    private fun matchParent() = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT,
    )

    // ---------------- 导航与代际 ----------------

    /** 冷启动加载入口：代次、超时、尾帧/遮罩由壳层先行编排完毕。 */
    fun beginInitialLoad(url: String, generation: Long) {
        val view = webView ?: return
        awaitingPageCommit = true
        beginWebViewLoad(view, currentChannelId, url, generation, reuseExistingView = true)
    }

    private fun beginWebViewLoad(
        view: WebView,
        channelId: String,
        url: String,
        generation: Long,
        reuseExistingView: Boolean = false,
    ) {
        if (!switchGeneration.isCurrent(generation) || host.isHostFinishingOrDestroyed()) return
        perfMonitor.onLoadStart(generation, channelId, url)
        webViewNavigationGeneration = generation
        activeTimeoutGeneration = generation
        startedAt = System.currentTimeMillis()
        loadStartedAtMs = startedAt
        pageCommittedAtMs = 0L
        focusScriptInjectedGeneration = -1L
        focusScriptInjectedUrl = null
        mainHandler.removeCallbacks(revealTimeoutRunnable)
        mainHandler.postDelayed(revealTimeoutRunnable, CctvWebChannel.focusTimeoutMs(channelId))
        // 跳跃切台时改用全新 WebView 实例并销毁旧实例：
        // 1. 彻底隔离前一台（尤其是桌面端 cctv3/6/8 与移动端页面互切）的视口缩放状态，消除画面放大；
        // 2. 避免旧页 WASM/MSE/WebAudio 同步卸载拖慢新台自举。
        val fresh = if (!reuseExistingView && webView === view) runCatching { buildWebView() }.getOrNull() else null
        if (fresh != null) {
            fresh.visibility = View.VISIBLE
            host.container()?.addView(fresh, matchParent())
            webView = fresh
            val prevId = previousActiveChannelIdForKeep
            val prevName = previousActiveChannelNameForKeep
            val prevUrl = previousActiveChannelUrlForKeep
            if (previousActiveWasPlayingForKeep &&
                prevId != null &&
                prevName != null &&
                prevUrl != null &&
                CctvWebChannel.keyOf(prevId) != null &&
                !CctvWebChannel.isVodPoolChannel(prevId) &&
                CctvWebChannel.keyOf(prevId) != CctvWebChannel.keyOf(channelId)
            ) {
                keepAsPreviousSlot(view, prevId, prevName, prevUrl)
            } else {
                destroySingleWebView(view)
            }
            applyUserAgentForChannel(fresh, channelId)
            fresh.loadUrl(url)
        } else {
            applyUserAgentForChannel(view, channelId)
            view.stopLoading()
            view.loadUrl(url)
        }
    }

    fun resolveTargetUrl(channelId: String, avoidCurrentVod: Boolean): String? {
        if (CctvWebChannel.isVodPoolChannel(channelId)) {
            // 取池与洗牌袋均由 LiveTvApplication 注入的 domain 抽象提供，与原生解析共享同一袋
            val picked = vodShuffleCoordinator.pickNext(avoidLast = avoidCurrentVod) ?: return null
            currentVodUrl = picked.url
            currentVodTitle = picked.title
            logSink.i(LogTag.CCTV_WEB) { "4k vod pool picked: ${picked.title}" }
            return picked.url
        }
        currentVodUrl = null
        currentVodTitle = null
        return CctvWebChannel.liveUrl(channelId)
    }

    private fun applyUserAgentForChannel(view: WebView, channelId: String) {
        if (baseUserAgent.isEmpty()) {
            baseUserAgent = view.settings.userAgentString
        }
        val resolved = CctvWebUserAgent.resolveForChannel(baseUserAgent, channelId)
        if (resolved.isNotEmpty() && view.settings.userAgentString != resolved) {
            view.settings.userAgentString = resolved
        }
    }

    /** 重试入口：URL 解析失败返回 false（壳层负责收尾），其余情况内部完成重建与重载。 */
    fun retryCurrentChannel(): Boolean {
        val url = resolveTargetUrl(currentChannelId, avoidCurrentVod = true) ?: return false
        if (webView == null) {
            if (!ensureView()) {
                loadFailed = true
                host.onUnavailable(R.string.cctv_web_unavailable)
                return true
            }
        }
        reloadChannel(currentChannelId, currentChannelName, url)
        return true
    }

    /** 同页复用 WebView 切台或重试：递增代次防竞态，播放态下优先 PixelCopy 尾帧冻结过渡，不重建 Activity。 */
    fun reloadChannel(
        channelId: String,
        channelName: String,
        url: String,
        fromCrossEngineSwitch: Boolean = false,
    ) {
        val generation = switchGeneration.nextGeneration()
        restartSession(coldOpen = false)
        val wasPlaying = playing
        val keepExistingLastFrame = !wasPlaying && host.hasVisibleLastFrame()
        val targetScene = MobileLoadingScenePolicy.resolveCctvEntryScene(
            fromCrossEngineSwitch = fromCrossEngineSwitch,
            isSamePageSwitch = true,
            hasLastFrame = wasPlaying || keepExistingLastFrame,
        )

        cancelPendingPixelCopy()
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.removeCallbacks(vodEndedPollRunnable)
        mainHandler.removeCallbacks(revealTimeoutRunnable)
        mainHandler.removeCallbacks(warmPoolPrepareRunnable)
        mainHandler.removeCallbacks(warmPoolPollRunnable)

        val matchedPreviousSlot = previousSlot?.takeIf {
            !fromCrossEngineSwitch &&
                !it.failed &&
                CctvWebChannel.keyOf(it.channelId) == CctvWebChannel.keyOf(channelId)
        }
        if (matchedPreviousSlot != null) {
            previousSlot = null
            mainHandler.removeCallbacks(previousSlotExpireRunnable)
            promoteWarmSlot(matchedPreviousSlot, channelId, channelName, generation, fromPreviousSlot = true)
            return
        }

        val matchedWarmSlot = warmSlot?.takeIf {
            !fromCrossEngineSwitch &&
                !it.failed &&
                CctvWebChannel.keyOf(it.channelId) == CctvWebChannel.keyOf(channelId)
        }
        if (matchedWarmSlot != null) {
            promoteWarmSlot(matchedWarmSlot, channelId, channelName, generation, fromPreviousSlot = false)
            return
        }
        destroyWarmSlot()
        previousActiveWasPlayingForKeep = wasPlaying
        previousActiveChannelIdForKeep = currentChannelId
        previousActiveChannelNameForKeep = currentChannelName
        previousActiveChannelUrlForKeep = CctvWebChannel.liveUrl(currentChannelId)

        val previousChannelId = currentChannelId
        currentChannelId = channelId
        currentChannelName = CctvWebSwitchPolicy.resolveChannelName(
            channelId = channelId,
            categories = categories,
            fallbackName = channelName,
        )
        host.onChannelCommitted(
            previousChannelId = previousChannelId,
            channelId = currentChannelId,
            channelName = currentChannelName,
            displayTitle = displayTitle(),
        )

        playing = false
        revealed = false
        loadFailed = false
        awaitingPageCommit = true
        startedAt = System.currentTimeMillis()
        host.onChannelPrefsReset()
        host.hideChromeError()
        host.onPlayingChanged(false)
        host.dismissChromeImmediately()
        host.onWebControlsChromeChanged(host.isNativeControlsVisible(), revealTopBar = false)

        webView?.visibility = View.VISIBLE
        host.onPipParamsInvalidated()

        val view = webView ?: return
        val canCaptureLastFrame = wasPlaying &&
            !host.isHostInPipMode() &&
            !suspendedInBackground &&
            view.visibility == View.VISIBLE &&
            view.width > 0 &&
            view.height > 0
        when {
            canCaptureLastFrame -> {
                captureLastFrameAndLoad(view, channelId, url, generation)
            }

            keepExistingLastFrame -> {
                requestOverlay(
                    translucentForLastFrame = true,
                    scene = targetScene,
                    generation = generation,
                )
                beginWebViewLoad(view, channelId, url, generation)
            }

            else -> {
                requestOverlay(
                    translucentForLastFrame = false,
                    scene = targetScene,
                    generation = generation,
                )
                beginWebViewLoad(view, channelId, url, generation)
            }
        }
    }

    // ---------------- 同页切台尾帧冻结 ----------------

    private fun captureLastFrameAndLoad(view: WebView, channelId: String, url: String, generation: Long) {
        val decor = host.window()?.decorView
        if (decor == null || !decor.isAttachedToWindow || view.width <= 0 || view.height <= 0) {
            requestOverlay(translucentForLastFrame = false)
            beginWebViewLoad(view, channelId, url, generation)
            return
        }
        // 同步取消全部外框/抽屉动画并将整个 chrome 浮层置 View.GONE，
        // 等待 1 个 Vsync 帧提交后立即截图并启动加载，降低串行等待
        host.dismissChromeImmediately()
        val wasChromeGone = host.isChromeRootGone()
        if (!wasChromeGone) {
            host.hideChromeRoot()
        }
        if (wasChromeGone) {
            requestPixelCopyForLastFrame(view, channelId, url, generation)
            return
        }
        val vsyncCallback = Choreographer.FrameCallback {
            pendingChoreographerCallback = null
            if (!switchGeneration.isCurrent(generation) || host.isHostFinishingOrDestroyed()) {
                host.restoreChromeVisibility()
                return@FrameCallback
            }
            requestPixelCopyForLastFrame(view, channelId, url, generation)
        }
        pendingChoreographerCallback = vsyncCallback
        Choreographer.getInstance().postFrameCallback(vsyncCallback)
    }

    private fun requestPixelCopyForLastFrame(
        view: WebView,
        channelId: String,
        url: String,
        generation: Long,
    ) {
        val window = host.window()
        val loc = IntArray(2)
        view.getLocationInWindow(loc)
        val decorW = host.decorWidth()
        val decorH = host.decorHeight()
        val left = loc[0].coerceIn(0, decorW)
        val top = loc[1].coerceIn(0, decorH)
        val right = (loc[0] + view.width).coerceIn(left, decorW)
        val bottom = (loc[1] + view.height).coerceIn(top, decorH)
        val rectW = right - left
        val rectH = bottom - top
        if (window == null || rectW <= 0 || rectH <= 0) {
            requestOverlay(translucentForLastFrame = false)
            beginWebViewLoad(view, channelId, url, generation)
            return
        }

        val scale = minOf(1f, MAX_LAST_FRAME_EDGE_PX.toFloat() / maxOf(rectW, rectH).toFloat())
        val dstW = maxOf(1, (rectW * scale).toInt())
        val dstH = maxOf(1, (rectH * scale).toInt())
        val bitmap = runCatching {
            Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        }.getOrNull()
        if (bitmap == null) {
            requestOverlay(translucentForLastFrame = false)
            beginWebViewLoad(view, channelId, url, generation)
            return
        }

        val completed = AtomicBoolean(false)
        val startNs = System.nanoTime()
        val timeoutTask = Runnable {
            if (!completed.compareAndSet(false, true)) return@Runnable
            pixelCopyTimeoutRunnable = null
            if (!switchGeneration.isCurrent(generation) || host.isHostFinishingOrDestroyed()) {
                host.restoreChromeVisibility()
                return@Runnable
            }
            logSink.w(LogTag.CCTV_WEB) { "pixelCopy timeout gen=$generation -> fallback black overlay" }
            requestOverlay(translucentForLastFrame = false)
            beginWebViewLoad(view, channelId, url, generation)
        }
        pixelCopyTimeoutRunnable = timeoutTask
        mainHandler.postDelayed(timeoutTask, PIXEL_COPY_TIMEOUT_MS)

        val srcRect = Rect(left, top, right, bottom)
        val requested = runCatching {
            PixelCopy.request(
                window,
                srcRect,
                bitmap,
                { copyResult ->
                    if (!completed.compareAndSet(false, true)) {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        return@request
                    }
                    mainHandler.removeCallbacks(timeoutTask)
                    if (pixelCopyTimeoutRunnable === timeoutTask) {
                        pixelCopyTimeoutRunnable = null
                    }
                    if (!switchGeneration.isCurrent(generation) || host.isHostFinishingOrDestroyed()) {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        host.restoreChromeVisibility()
                        return@request
                    }
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    val nonBlack = copyResult == PixelCopy.SUCCESS && isBitmapNonBlack(bitmap)
                    if (nonBlack) {
                        logSink.i(LogTag.CCTV_WEB) {
                            "pixelCopy ok gen=$generation w=${bitmap.width} h=${bitmap.height} ms=$elapsedMs nonBlack=true"
                        }
                        host.applyLastFrameBitmap(bitmap)
                        requestOverlay(translucentForLastFrame = true)
                    } else {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        logSink.w(LogTag.CCTV_WEB) {
                            "pixelCopy fallback gen=$generation result=$copyResult nonBlack=false ms=$elapsedMs"
                        }
                        requestOverlay(translucentForLastFrame = false)
                    }
                    beginWebViewLoad(view, channelId, url, generation)
                },
                mainHandler,
            )
            true
        }.getOrDefault(false)

        if (!requested && completed.compareAndSet(false, true)) {
            mainHandler.removeCallbacks(timeoutTask)
            if (pixelCopyTimeoutRunnable === timeoutTask) {
                pixelCopyTimeoutRunnable = null
            }
            if (!bitmap.isRecycled) bitmap.recycle()
            logSink.w(LogTag.CCTV_WEB) { "pixelCopy request failed gen=$generation -> fallback black overlay" }
            requestOverlay(translucentForLastFrame = false)
            beginWebViewLoad(view, channelId, url, generation)
        }
    }

    private fun isBitmapNonBlack(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return false
        val steps = 4
        for (iy in 0 until steps) {
            val y = ((0.18f + 0.64f * iy / (steps - 1)) * h).toInt().coerceIn(0, h - 1)
            for (ix in 0 until steps) {
                val x = ((0.18f + 0.64f * ix / (steps - 1)) * w).toInt().coerceIn(0, w - 1)
                val px = bitmap.getPixel(x, y)
                if (Color.red(px) >= 12 || Color.green(px) >= 12 || Color.blue(px) >= 12) {
                    return true
                }
            }
        }
        return false
    }

    // ---------------- 首帧 / 纯视频 / 4K 播完 ----------------

    private fun onPlaybackDetected(generation: Long) {
        if (!switchGeneration.isCurrent(generation)) return
        if (playing) return
        playing = true
        mainHandler.removeCallbacks(warmPromoteWatchdogRunnable)
        logTtffIfNeeded(generation, timeoutFallback = false)
        host.onPlayingChanged(true)
        mainHandler.removeCallbacks(pollRunnable)

        val nativeControlsVisible = host.isNativeControlsVisible()
        if (nativeControlsVisible) {
            if (host.isHostInPipMode()) {
                webView?.evaluateJavascript(CctvWebViewportFocusScript.SET_PURE_VIDEO_ON_SCRIPT, null)
            } else {
                webView?.evaluateJavascript(CctvWebViewportFocusScript.SET_PURE_VIDEO_OFF_SCRIPT, null)
                host.onWebControlsChromeChanged(true)
            }
        } else {
            webView?.evaluateJavascript(CctvWebViewportFocusScript.SET_PURE_VIDEO_ON_SCRIPT, null)
            host.onWebControlsChromeChanged(false)
        }
        host.onPipParamsInvalidated()
        if (revealed) {
            scheduleWarmSlotPrepare()
        }
        if (CctvWebChannel.isVodPoolChannel(currentChannelId)) {
            activeVodEndedGeneration = generation
            mainHandler.removeCallbacks(vodEndedPollRunnable)
            mainHandler.postDelayed(vodEndedPollRunnable, VOD_ENDED_POLL_INTERVAL_MS)
        }
    }

    private fun logTtffIfNeeded(generation: Long, timeoutFallback: Boolean) {
        if (ttffLoggedGeneration == generation) return
        ttffLoggedGeneration = generation
        if (timeoutFallback) {
            perfMonitor.onLoadTimeout(generation)
        } else {
            perfMonitor.onFirstFrame(generation)
        }
        val now = System.currentTimeMillis()
        val openToLoadMs = if (sessionOpenedAtMs > 0L && loadStartedAtMs >= sessionOpenedAtMs) {
            loadStartedAtMs - sessionOpenedAtMs
        } else {
            -1L
        }
        val loadToCommitMs = if (loadStartedAtMs > 0L && pageCommittedAtMs >= loadStartedAtMs) {
            pageCommittedAtMs - loadStartedAtMs
        } else {
            -1L
        }
        val commitToFirstFrameMs = if (!timeoutFallback && pageCommittedAtMs > 0L && now >= pageCommittedAtMs) {
            now - pageCommittedAtMs
        } else {
            -1L
        }
        val totalTtffMs = if (sessionOpenedAtMs > 0L && now >= sessionOpenedAtMs) {
            now - sessionOpenedAtMs
        } else {
            -1L
        }
        val cacheHit = (CctvWebStaticResourceCache.hitCount - sessionStartCacheHit).coerceAtLeast(0L)
        val cacheMiss = (CctvWebStaticResourceCache.missCount - sessionStartCacheMiss).coerceAtLeast(0L)
        logSink.i(LogTag.CCTV_WEB) {
            "ttff channel=$currentChannelId gen=$generation openToLoadMs=$openToLoadMs " +
                "loadToCommitMs=$loadToCommitMs commitToFirstFrameMs=$commitToFirstFrameMs " +
                "totalTtffMs=$totalTtffMs coldOpen=$sessionIsColdOpen warmPromoted=$sessionWarmPromoted " +
                "promoteMode=$sessionPromoteMode warmManifestAgeMs=$sessionWarmManifestAgeMs " +
                "cacheHit=$cacheHit cacheMiss=$cacheMiss timeoutFallback=$timeoutFallback"
        }
    }

    /** 「原控 / 纯画」切换：壳层已更新偏好与手势态，这里只落 JS。 */
    fun applyPureVideo(nativeControlsVisible: Boolean) {
        if (nativeControlsVisible) showNativeControlsInPage() else hideNativeControlsInPage()
    }

    /** 隐藏官方网页控件层（纯画态 / 小窗态）。 */
    fun hideNativeControlsInPage() {
        webView?.evaluateJavascript(CctvWebViewportFocusScript.SET_PURE_VIDEO_ON_SCRIPT, null)
    }

    /** 恢复官方网页控件层（原控态）。 */
    fun showNativeControlsInPage() {
        webView?.evaluateJavascript(CctvWebViewportFocusScript.SET_PURE_VIDEO_OFF_SCRIPT, null)
    }

    private fun pollVodEndedState() {
        val view = webView ?: return
        val generation = activeVodEndedGeneration
        if (!switchGeneration.isCurrent(generation)) return
        if (!playing || !CctvWebChannel.isVodPoolChannel(currentChannelId)) return
        if (host.isHostFinishingOrDestroyed() || suspendedInBackground || loadFailed) return
        view.evaluateJavascript(CctvWebViewportFocusScript.CHECK_STATE_SCRIPT) { raw ->
            if (!switchGeneration.isCurrent(generation)) return@evaluateJavascript
            if (!playing || !CctvWebChannel.isVodPoolChannel(currentChannelId)) return@evaluateJavascript
            if (host.isHostFinishingOrDestroyed() || suspendedInBackground) return@evaluateJavascript
            if (raw?.trim()?.trim('"') == STATE_ENDED) {
                logSink.i(LogTag.CCTV_WEB) { "4k vod ended, advancing to next album" }
                retryCurrentChannel()
            } else {
                mainHandler.postDelayed(vodEndedPollRunnable, VOD_ENDED_POLL_INTERVAL_MS)
            }
        }
    }

    // ---------------- 遮罩 / 撤幕 / 阶段信号 ----------------

    private fun requestOverlay(
        translucentForLastFrame: Boolean = false,
        scene: MobileLoadingScene = MobileLoadingScene.SCENE_B_CCTV_SWITCH,
        generation: Long = switchGeneration.current,
        animateEntry: Boolean = true,
    ) {
        lastObservedStageOrder = 0
        host.showOverlay(
            translucentForLastFrame = translucentForLastFrame,
            scene = scene,
            generation = generation,
            animateEntry = animateEntry,
        )
    }

    /** 真首帧就绪或超时后淡出黑幕/尾帧层并置 View.GONE 释放 Bitmap 与计时器；按代次严格防竞态。 */
    private fun reveal(generation: Long) {
        if (!switchGeneration.isCurrent(generation)) return
        mainHandler.removeCallbacks(revealTimeoutRunnable)
        awaitingPageCommit = false
        host.restoreChromeVisibility()
        if (revealed) return
        revealed = true
        host.onGestureRevealed()
        if (playing) {
            scheduleWarmSlotPrepare()
        } else {
            logTtffIfNeeded(generation, timeoutFallback = true)
            // 超时兜底揭幕时仍未起播（例如央视网「由于播出安排变更，暂不支持播放该时段内容」）：
            // 临时退出纯视频遮罩并直接亮出共享控制栏，确保用户可随时返回/切台/刷新；
            // 后续若起播会由 onPlaybackDetected 恢复纯视频。
            webView?.evaluateJavascript(CctvWebViewportFocusScript.SET_PURE_VIDEO_OFF_SCRIPT, null)
            host.onRevealWithoutPlayback()
        }
        val fadeLastFrame = host.hasVisibleLastFrame()
        val hasOverlay = host.isOverlayVisible()
        if (!hasOverlay && !fadeLastFrame) return
        logSink.i(LogTag.CCTV_WEB) {
            "overlay reveal start gen=$generation playing=$playing lastFrame=$fadeLastFrame"
        }
        host.hideOverlay(animate = true, generation = generation)
        mainHandler.postDelayed(
            {
                if (switchGeneration.isCurrent(generation)) {
                    logSink.i(LogTag.CCTV_WEB) { "overlay reveal end gen=$generation" }
                }
            },
            OVERLAY_FADE_MS,
        )
    }

    private fun cancelPendingPixelCopy() {
        pixelCopyTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pixelCopyTimeoutRunnable = null
        pendingChoreographerCallback?.let { cb ->
            runCatching { Choreographer.getInstance().removeFrameCallback(cb) }
        }
        pendingChoreographerCallback = null
        host.restoreChromeVisibility()
    }

    private fun notifyObservedNetworkStage(stage: LoadStage) {
        val navGen = webViewNavigationGeneration
        if (!switchGeneration.isCurrent(navGen)) return
        if (stage.order <= lastObservedStageOrder) return
        lastObservedStageOrder = stage.order
        mainHandler.post {
            if (!switchGeneration.isCurrent(navGen) || playing || revealed || host.isHostFinishingOrDestroyed()) {
                return@post
            }
            host.onStageSignal(navGen, stage)
        }
    }

    private fun injectFocusScript(view: WebView, generation: Long) {
        if (!switchGeneration.isCurrent(generation)) return
        awaitingPageCommit = false
        view.evaluateJavascript(CctvWebViewportFocusScript.FOCUS_SCRIPT, null)
        if (host.isNativeControlsVisible() && !host.isHostInPipMode()) {
            view.evaluateJavascript(CctvWebViewportFocusScript.SET_PURE_VIDEO_OFF_SCRIPT, null)
        }
        if (!playing) {
            schedulePoll(generation, POLL_INTERVAL_MS)
        }
    }

    private fun showLoadFailure(messageRes: Int, generation: Long) {
        if (!switchGeneration.isCurrent(generation)) return
        awaitingPageCommit = false
        cancelPendingPixelCopy()
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.removeCallbacks(revealTimeoutRunnable)
        mainHandler.removeCallbacks(vodEndedPollRunnable)
        mainHandler.removeCallbacks(warmPoolPrepareRunnable)
        mainHandler.removeCallbacks(warmPoolPollRunnable)
        suspendedInBackground = false
        loadFailed = true
        host.onPipParamsInvalidated()
        host.hideOverlay(animate = false, generation = null)
        revealed = true
        webView?.visibility = View.GONE
        host.onLoadFailure(
            messageRes = messageRes,
            showRetry = CctvWebChannel.isSupported(currentChannelId),
            generation = generation,
        )
    }

    // ---------------- 帧率 / 后台休眠 ----------------

    private fun applyRequestedVideoFrameRate(target: View) {
        if (Build.VERSION.SDK_INT < 35) return
        val applied = runCatching {
            val method = View::class.java.getMethod(
                "setRequestedFrameRate",
                Float::class.javaPrimitiveType,
            )
            method.invoke(target, TARGET_VIDEO_FRAME_RATE_HZ)
            true
        }.getOrDefault(false)
        logSink.i(LogTag.CCTV_WEB) { "setRequestedFrameRate($TARGET_VIDEO_FRAME_RATE_HZ)=$applied" }
    }

    private fun suspendWebViewInBackground() {
        val view = webView ?: return
        if (!CctvWebLifecyclePolicy.shouldSuspendInBackground(
                isFinishingOrDestroyed = host.isHostFinishingOrDestroyed(),
                loadFailed = loadFailed,
                isInPipMode = host.isHostInPipMode(),
            )
        ) return
        suspendedInBackground = true
        switchGeneration.nextGeneration()
        cancelPendingPixelCopy()
        host.clearLastFrame()
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.removeCallbacks(vodEndedPollRunnable)
        mainHandler.removeCallbacks(revealTimeoutRunnable)
        destroyWarmSlot()
        destroyPreviousSlot()
        view.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true)
        view.stopLoading()
        view.loadUrl(ABOUT_BLANK)
        logSink.i(LogTag.CCTV_WEB) { "background hard suspend executed" }
    }

    // ---------------- 生命周期（由壳层转发） ----------------

    fun onHostStart() {
        mainHandler.removeCallbacks(backgroundSuspendRunnable)
        if (suspendedInBackground && webView != null && !loadFailed) {
            suspendedInBackground = false
            webView?.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            val pageUrl = resolveTargetUrl(currentChannelId, avoidCurrentVod = false)
            if (pageUrl != null) {
                logSink.i(LogTag.CCTV_WEB) { "foreground resume reload: $currentChannelId" }
                reloadChannel(currentChannelId, currentChannelName, pageUrl)
            }
        }
    }

    fun onHostResume() {
        webView?.onResume()
        webView?.resumeTimers()
        if (!playing && !suspendedInBackground && !awaitingPageCommit && webView != null) {
            schedulePoll(switchGeneration.current, POLL_INTERVAL_MS)
        } else if (playing && !suspendedInBackground && CctvWebChannel.isVodPoolChannel(currentChannelId)) {
            activeVodEndedGeneration = switchGeneration.current
            mainHandler.removeCallbacks(vodEndedPollRunnable)
            mainHandler.postDelayed(vodEndedPollRunnable, VOD_ENDED_POLL_INTERVAL_MS)
        }
    }

    fun onHostPause(isInPipMode: Boolean) {
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.removeCallbacks(vodEndedPollRunnable)
        if (!isInPipMode) {
            destroyWarmSlot()
            destroyPreviousSlot()
            webView?.onPause()
            webView?.pauseTimers()
        }
    }

    fun onHostStop(isChangingConfigurations: Boolean) {
        if (!isChangingConfigurations && webView != null) {
            // 无论正常退后台还是划掉关闭 PiP 小窗，均在 onStop 立即暂停 WebView 与定时器，
            // 彻底杜绝划掉小窗后 5 秒后台漏音。
            webView?.onPause()
            webView?.pauseTimers()
        }
        if (CctvWebLifecyclePolicy.shouldScheduleBackgroundSuspend(
                isChangingConfigurations = isChangingConfigurations,
                isFinishingOrDestroyed = host.isHostFinishingOrDestroyed(),
                hasWebView = webView != null,
                loadFailed = loadFailed,
                isInPipMode = host.isHostInPipMode(),
            )
        ) {
            mainHandler.removeCallbacks(backgroundSuspendRunnable)
            mainHandler.postDelayed(backgroundSuspendRunnable, BACKGROUND_SUSPEND_DELAY_MS)
        }
    }

    fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            destroyWarmSlot()
            destroyPreviousSlot()
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            CctvWebStaticResourceCache.clear()
            runCatching {
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
                WebStorage.getInstance().deleteAllData()
            }
        }
    }

    /** onNewIntent 单实例复用：同台只刷目录；跨台/冷恢复走重建 + reloadChannel。 */
    fun handleNewIntentChannel(
        channelId: String,
        channelName: String,
        pageUrl: String,
        fromCrossSwitch: Boolean,
        incomingIntent: Intent?,
    ) {
        val sameChannel = CctvWebChannel.keyOf(channelId) == CctvWebChannel.keyOf(currentChannelId)
        if (sameChannel && webView != null && !loadFailed && !suspendedInBackground) {
            host.onCatalogChanged()
            host.onPipParamsInvalidated()
            return
        }
        if (suspendedInBackground) {
            suspendedInBackground = false
            mainHandler.removeCallbacks(backgroundSuspendRunnable)
            webView?.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        }
        if (webView == null) {
            if (!ensureView()) {
                loadFailed = true
                host.onUnavailable(R.string.cctv_web_unavailable)
                return
            }
        }
        if (fromCrossSwitch) {
            playing = false
        }
        PlayerTransitionHelper.consumeCrossEngineLastFrame(incomingIntent)?.let { crossBitmap ->
            playing = false
            host.applyLastFrameBitmap(crossBitmap)
        }
        reloadChannel(
            channelId = channelId,
            channelName = CctvWebSwitchPolicy.resolveChannelName(channelId, categories, channelName),
            url = pageUrl,
            fromCrossEngineSwitch = fromCrossSwitch,
        )
    }

    /** 进入 PiP：预热槽与上一台热缓存必须立即释放，避免小窗期间后台解码叠加。 */
    fun onEnterPip() {
        destroyWarmSlot()
        destroyPreviousSlot()
    }

    /** 跨引擎切台前：会话计时重置 + 预热槽/尾帧/轮询全部收口。 */
    fun prepareCrossEngineSwitch(targetChannelName: String) {
        perfMonitor.onEngineDowngrade()
        restartSession(coldOpen = false)
        destroyWarmSlot()
        destroyPreviousSlot()
        host.onPipParamsInvalidated()
        cancelPendingPixelCopy()
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.removeCallbacks(vodEndedPollRunnable)
        mainHandler.removeCallbacks(revealTimeoutRunnable)
        currentChannelName = targetChannelName
    }

    // ---------------- 1-Slot 静音相邻台预热池 ----------------

    fun updateSwitchDirection(fromChannelId: String?, toChannelId: String?) {
        val fromKey = CctvWebChannel.keyOf(fromChannelId) ?: return
        val toKey = CctvWebChannel.keyOf(toChannelId) ?: return
        val liveKeys = categories.asSequence()
            .flatMap { it.channels.asSequence() }
            .mapNotNull { CctvWebChannel.keyOf(it.id) }
            .distinct()
            .toList()
        val fromIdx = liveKeys.indexOf(fromKey)
        val toIdx = liveKeys.indexOf(toKey)
        if (fromIdx >= 0 && toIdx >= 0 && fromIdx != toIdx) {
            lastSwitchDirection = if (toIdx > fromIdx) 1 else -1
        }
    }

    private fun scheduleWarmSlotPrepare() {
        mainHandler.removeCallbacks(warmPoolPrepareRunnable)
        if (!CctvWebWarmPoolPolicy.shouldWarm(
                isPlaying = playing,
                revealed = revealed,
                isInPictureInPictureMode = host.isHostInPipMode(),
                suspendedInBackground = suspendedInBackground,
                isFinishingOrDestroyed = host.isHostFinishingOrDestroyed(),
                isSwitchingEngine = host.isSwitchingEngine(),
                currentChannelId = currentChannelId,
            )
        ) {
            return
        }
        mainHandler.postDelayed(warmPoolPrepareRunnable, WARM_POOL_PREPARE_DELAY_MS)
    }

    private fun prepareWarmSlot() {
        if (previousSlot != null) return
        if (!CctvWebWarmPoolPolicy.shouldWarm(
                isPlaying = playing,
                revealed = revealed,
                isInPictureInPictureMode = host.isHostInPipMode(),
                suspendedInBackground = suspendedInBackground,
                isFinishingOrDestroyed = host.isHostFinishingOrDestroyed(),
                isSwitchingEngine = host.isSwitchingEngine(),
                currentChannelId = currentChannelId,
            )
        ) {
            return
        }
        val nextChannel = CctvWebWarmPoolPolicy.pickNextChannel(
            currentChannelId = currentChannelId,
            categories = categories,
            direction = lastSwitchDirection,
            frequencies = PlayerUiPreferences.getCctvChannelFrequencies(applicationContext),
            transitions = PlayerUiPreferences.getCctvChannelTransitions(applicationContext),
            favorites = PlayerUiPreferences.getFavoriteChannelIds(applicationContext),
        ) ?: return
        prepareWarmSlotForChannel(nextChannel, reason = "predict dir=$lastSwitchDirection")
    }

    private fun prepareWarmSlotForChannel(nextChannel: Channel, reason: String) {
        val nextUrl = CctvWebChannel.liveUrl(nextChannel.id) ?: return
        val existing = warmSlot
        if (existing != null &&
            !existing.failed &&
            CctvWebChannel.keyOf(existing.channelId) == CctvWebChannel.keyOf(nextChannel.id)
        ) {
            return
        }

        destroyWarmSlot()
        val warmView = runCatching { buildWebView() }.getOrNull() ?: return
        warmView.visibility = View.INVISIBLE
        warmView.alpha = 0f
        warmView.isFocusable = false
        warmView.isClickable = false
        warmView.settings.userAgentString = CctvWebUserAgent.resolveForChannel(baseUserAgent, nextChannel.id)
        host.container()?.addView(warmView, 0, matchParent())
        warmPreloadWebViews.add(warmView)

        warmSlot = WarmSlot(
            channelId = nextChannel.id,
            channelName = nextChannel.name,
            url = nextUrl,
            webView = warmView,
        )
        warmView.loadUrl(nextUrl)
        logSink.i(LogTag.CCTV_WEB) { "warmPool prepare ch=${nextChannel.id} ($reason)" }
    }

    private fun injectWarmSlotScripts(view: WebView) {
        if (warmSlot?.webView !== view) return
        view.evaluateJavascript(CctvWebViewportFocusScript.MUTE_MEDIA_SCRIPT, null)
        view.evaluateJavascript(CctvWebViewportFocusScript.WARM_HOLD_SCRIPT, null)
        view.evaluateJavascript(CctvWebViewportFocusScript.FOCUS_SCRIPT, null)
        view.evaluateJavascript(CctvWebViewportFocusScript.SET_PURE_VIDEO_ON_SCRIPT, null)
        mainHandler.removeCallbacks(warmPoolPollRunnable)
        mainHandler.postDelayed(warmPoolPollRunnable, WARM_POOL_POLL_MS)
    }

    private fun pollWarmSlotState() {
        val slot = warmSlot ?: return
        if (slot.isPlaying || slot.failed) return
        slot.webView.evaluateJavascript(CctvWebViewportFocusScript.CHECK_STATE_SCRIPT) { raw ->
            val currentSlot = warmSlot ?: return@evaluateJavascript
            if (currentSlot !== slot || currentSlot.failed) return@evaluateJavascript
            if (raw?.trim()?.trim('"') == STATE_PLAYING) {
                currentSlot.isPlaying = true
                logSink.i(LogTag.CCTV_WEB) { "warmPool ready ch=${currentSlot.channelId}" }
            } else {
                mainHandler.removeCallbacks(warmPoolPollRunnable)
                mainHandler.postDelayed(warmPoolPollRunnable, WARM_POOL_POLL_MS)
            }
        }
    }

    private fun promoteWarmSlot(
        slot: WarmSlot,
        channelId: String,
        channelName: String,
        generation: Long,
        fromPreviousSlot: Boolean = false,
    ) {
        if (!fromPreviousSlot) {
            warmSlot = null
        }
        mainHandler.removeCallbacks(warmPoolPollRunnable)
        mainHandler.removeCallbacks(warmPoolPrepareRunnable)

        val oldView = webView
        val wasOldPlaying = playing
        val previousChannelId = currentChannelId
        val previousChannelName = currentChannelName
        val previousChannelUrl = CctvWebChannel.liveUrl(previousChannelId)
        currentChannelId = channelId
        currentChannelName = CctvWebSwitchPolicy.resolveChannelName(
            channelId = channelId,
            categories = categories,
            fallbackName = channelName,
        )
        currentVodUrl = null
        currentVodTitle = null
        host.onChannelCommitted(
            previousChannelId = previousChannelId,
            channelId = currentChannelId,
            channelName = currentChannelName,
            displayTitle = displayTitle(),
        )

        host.onChannelPrefsReset()
        host.hideChromeError()
        host.dismissChromeImmediately()

        val promoted = slot.webView
        warmPreloadWebViews.remove(promoted)
        sessionWarmPromoted = !fromPreviousSlot
        promoted.setInitialScale(0)
        promoted.visibility = View.VISIBLE
        promoted.alpha = 1f
        promoted.isFocusable = true
        promoted.isClickable = true
        promoted.onResume()
        promoted.bringToFront()
        promoted.requestFocus()
        promoted.requestLayout()
        applyRequestedVideoFrameRate(promoted)
        promoted.evaluateJavascript(CctvWebViewportFocusScript.UNMUTE_MEDIA_SCRIPT, null)
        mainHandler.postDelayed(
            {
                if (webView === promoted && !host.isHostFinishingOrDestroyed()) {
                    promoted.evaluateJavascript(CctvWebViewportFocusScript.UNMUTE_MEDIA_SCRIPT, null)
                }
            },
            UNMUTE_RETRY_DELAY_MS,
        )
        val nativeControlsVisible = host.isNativeControlsVisible()
        if (nativeControlsVisible && !host.isHostInPipMode()) {
            promoted.evaluateJavascript(CctvWebViewportFocusScript.SET_PURE_VIDEO_OFF_SCRIPT, null)
            host.onWebControlsChromeChanged(true, revealTopBar = false)
        } else {
            promoted.evaluateJavascript(CctvWebViewportFocusScript.SET_PURE_VIDEO_ON_SCRIPT, null)
            host.onWebControlsChromeChanged(false, revealTopBar = false)
        }

        webView = promoted
        if (oldView != null && oldView !== promoted) {
            if (wasOldPlaying &&
                previousChannelUrl != null &&
                CctvWebChannel.keyOf(previousChannelId) != null &&
                !CctvWebChannel.isVodPoolChannel(previousChannelId) &&
                CctvWebChannel.keyOf(previousChannelId) != CctvWebChannel.keyOf(channelId)
            ) {
                keepAsPreviousSlot(oldView, previousChannelId, previousChannelName, previousChannelUrl)
            } else {
                destroySingleWebView(oldView)
            }
        }

        loadFailed = false
        startedAt = System.currentTimeMillis()
        host.onPipParamsInvalidated()

        if (slot.isPlaying) {
            awaitingPageCommit = false
            sessionPromoteMode = PROMOTE_MODE_NONE
            sessionWarmManifestAgeMs = -1L
            playing = true
            revealed = true
            host.onGestureRevealed()
            host.clearLastFrame()
            host.hideOverlay(animate = false, generation = null)
            host.onPlayingChanged(true)
            host.restoreChromeVisibility()
            scheduleWarmSlotPrepare()
            val tag = if (fromPreviousSlot) "previousSlot instant swap" else "warmPool instant swap"
            logSink.i(LogTag.CCTV_WEB) { "$tag gen=$generation ch=$channelId" }
        } else {
            playing = false
            revealed = false
            awaitingPageCommit = false
            webViewNavigationGeneration = generation
            loadStartedAtMs = startedAt
            pageCommittedAtMs = startedAt
            host.onPlayingChanged(false)
            requestOverlay(
                translucentForLastFrame = false,
                scene = MobileLoadingScene.SCENE_B_CCTV_SWITCH,
                generation = generation,
            )
            activeTimeoutGeneration = generation
            mainHandler.postDelayed(revealTimeoutRunnable, CctvWebChannel.focusTimeoutMs(channelId))
            schedulePoll(generation, FAST_POLL_INTERVAL_MS)
            promoted.evaluateJavascript(CctvWebViewportFocusScript.WARM_RESUME_SCRIPT) { raw ->
                if (!switchGeneration.isCurrent(generation) || playing || host.isHostFinishingOrDestroyed()) {
                    return@evaluateJavascript
                }
                val (mode, ageMs) = parseWarmResumeResult(raw)
                sessionPromoteMode = mode
                sessionWarmManifestAgeMs = ageMs
                if (mode == PROMOTE_MODE_NOT_READY) {
                    triggerWarmReloadFallback(promoted, generation)
                } else {
                    warmWatchdogGeneration = generation
                    mainHandler.removeCallbacks(warmPromoteWatchdogRunnable)
                    mainHandler.postDelayed(warmPromoteWatchdogRunnable, WARM_PROMOTE_WATCHDOG_MS)
                }
            }
            logSink.i(LogTag.CCTV_WEB) { "warmPool hot-promote gen=$generation ch=$channelId" }
        }
    }

    private fun parseWarmResumeResult(raw: String?): Pair<String, Long> {
        val cleaned = raw?.trim()?.trim('"').orEmpty()
        val mode = cleaned.substringBefore(':').ifEmpty { PROMOTE_MODE_NOT_READY }
        val ageMs = cleaned.substringAfter(':', "-1").toLongOrNull() ?: -1L
        return mode to ageMs
    }

    private fun triggerWarmReloadFallback(view: WebView, generation: Long) {
        if (!switchGeneration.isCurrent(generation) || playing || host.isHostFinishingOrDestroyed()) return
        mainHandler.removeCallbacks(warmPromoteWatchdogRunnable)
        sessionPromoteMode = PROMOTE_MODE_RELOAD_FALLBACK
        awaitingPageCommit = true
        loadStartedAtMs = System.currentTimeMillis()
        pageCommittedAtMs = 0L
        focusScriptInjectedGeneration = -1L
        focusScriptInjectedUrl = null
        view.reload()
        logSink.w(LogTag.CCTV_WEB) { "warmPool reload_fallback gen=$generation ch=$currentChannelId" }
    }

    private fun keepAsPreviousSlot(
        oldView: WebView,
        channelId: String,
        channelName: String,
        url: String,
    ) {
        destroyWarmSlot()
        destroyPreviousSlot()
        oldView.evaluateJavascript(CctvWebViewportFocusScript.MUTE_MEDIA_SCRIPT, null)
        oldView.visibility = View.INVISIBLE
        oldView.alpha = 0f
        oldView.isFocusable = false
        oldView.isClickable = false
        previousSlot = WarmSlot(
            channelId = channelId,
            channelName = channelName,
            url = url,
            webView = oldView,
            isPlaying = true,
        )
        mainHandler.postDelayed(previousSlotExpireRunnable, PREVIOUS_SLOT_TTL_MS)
        logSink.i(LogTag.CCTV_WEB) { "previousSlot keep ch=$channelId ttl=${PREVIOUS_SLOT_TTL_MS}ms" }
    }

    private fun destroyPreviousSlot() {
        mainHandler.removeCallbacks(previousSlotExpireRunnable)
        val slot = previousSlot ?: return
        previousSlot = null
        destroySingleWebView(slot.webView)
    }

    private fun slotError(view: WebView) {
        warmSlot?.takeIf { it.webView === view }?.let { slot ->
            slot.failed = true
            destroyWarmSlot()
        }
        previousSlot?.takeIf { it.webView === view }?.let { slot ->
            slot.failed = true
            destroyPreviousSlot()
        }
    }

    private fun destroyWarmSlot() {
        mainHandler.removeCallbacks(warmPoolPrepareRunnable)
        mainHandler.removeCallbacks(warmPoolPollRunnable)
        val slot = warmSlot ?: return
        warmSlot = null
        destroySingleWebView(slot.webView)
    }

    private fun destroySingleWebView(view: WebView) {
        warmPreloadWebViews.remove(view)
        (view.context as? MutableContextWrapper)?.baseContext = applicationContext
        (view.parent as? ViewGroup)?.removeView(view)
        view.onPause()
        // 注意：WebView.pauseTimers() 是进程级全局开关，严禁在单实例销毁/预热槽回收时调用，
        // 否则会冻结前台正在播放或新转正 WebView 的全部 JS 定时器导致黑屏。
        view.stopLoading()
        view.webChromeClient = null
        view.loadUrl(ABOUT_BLANK)
        view.clearHistory()
        view.removeAllViews()
        view.destroy()
    }

    // ---------------- 销毁 ----------------

    fun destroyWebView() {
        suspendedInBackground = false
        switchGeneration.nextGeneration()
        cancelPendingPixelCopy()
        host.clearLastFrame()
        destroyWarmSlot()
        destroyPreviousSlot()
        mainHandler.removeCallbacksAndMessages(null)
        webView?.let { view ->
            destroySingleWebView(view)
        }
        webChromeClient = null
        webView = null
    }

    /** 壳层 onDestroy 收口：先撤自定义视图，再彻底销毁 WebView，最后刷 Cookie。 */
    fun onHostDestroyStart() {
        mainHandler.removeCallbacks(backgroundSuspendRunnable)
        cancelPendingPixelCopy()
    }

    fun onHostDestroy() {
        if (customView != null) {
            webChromeClient?.onHideCustomView()
        }
        destroyWebView()
        runCatching { CookieManager.getInstance().flush() }
    }

    companion object {
        private const val DEFAULT_CHANNEL_ID = "cctv:cctv1"
        private const val ABOUT_BLANK = "about:blank"

        private const val STATE_ENDED = "ended"
        private const val STATE_PLAYING = "playing"
        private const val STATE_READY = "ready"

        private const val FAST_POLL_INTERVAL_MS = 100L
        private const val POLL_INTERVAL_MS = 150L
        private const val SLOW_POLL_AFTER_MS = 15_000L
        private const val SLOW_POLL_INTERVAL_MS = 1_000L
        private const val VOD_ENDED_POLL_INTERVAL_MS = 1_500L
        private const val WARM_POOL_PREPARE_DELAY_MS = 1_800L
        private const val WARM_POOL_POLL_MS = 300L
        private const val WARM_PROMOTE_WATCHDOG_MS = 1_500L
        private const val PREVIOUS_SLOT_TTL_MS = 2_000L
        private const val PROMOTE_MODE_NONE = "none"
        private const val PROMOTE_MODE_NOT_READY = "not_ready"
        private const val PROMOTE_MODE_RELOAD_FALLBACK = "reload_fallback"
        private const val UNMUTE_RETRY_DELAY_MS = 250L
        private const val OVERLAY_FADE_MS = MobileLoadingScenePolicy.FADE_DURATION_MS
        private const val PIXEL_COPY_TIMEOUT_MS = 180L
        private const val MAX_LAST_FRAME_EDGE_PX = 1280
        private const val TARGET_VIDEO_FRAME_RATE_HZ = 25f
        private const val BACKGROUND_SUSPEND_DELAY_MS = 5_000L
    }
}
