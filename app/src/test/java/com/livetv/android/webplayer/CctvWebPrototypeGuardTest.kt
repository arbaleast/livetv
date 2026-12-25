package com.livetv.android.webplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * CCTV WebView 原型的**源码守卫**（阶段三拆分后版本）。
 *
 * 阶段三把 `CctvWebPlayerActivity` 拆成三层：
 * - `CctvWebPlayerActivity.kt`：薄 UI 壳层（外框/遮罩视觉/手势/PiP/生命周期转发）；
 * - `CctvWebEngine.kt`：WebView 实例、代际门控、首帧轮询、预热池、资源拦截链；
 * - `CrossEngineSwitchCoordinator.kt`：CCTV → MGTV/IPTV 跨引擎尾帧交接。
 *
 * 边界约束（与拆分前等价，仅把断言目标改到真实落点）：
 * - 只允许 `CctvWebEngine` 调用 `CctvWebViewportFocusScript` 中的**静态常量**脚本；
 * - 严禁耦合播放引擎与动态解析管线（`PlayerManager` / `RoutingStreamResolver` / `StreamRefreshCoordinator`）；
 * - 允许只读访问 `ChannelCatalogStore` 用于选台抽屉展示列表（禁止写入 `update`）；
 * - 强制校验休眠冻结定时器、保留磁盘缓存与 `onRenderProcessGone` 彻底销毁。
 */
class CctvWebPrototypeGuardTest {

    private val dir = File("src/main/java/com/livetv/android/webplayer")

    private val activitySrc: String by lazy { File(dir, "CctvWebPlayerActivity.kt").readText(Charsets.UTF_8) }
    private val engineSrc: String by lazy { File(dir, "CctvWebEngine.kt").readText(Charsets.UTF_8) }
    private val coordinatorSrc: String by lazy {
        File(dir, "CrossEngineSwitchCoordinator.kt").readText(Charsets.UTF_8)
    }

    /** CCTV 播放页三件套的合并视图：用于「播放页整体行为」类断言。 */
    private val playerSrc: String by lazy { activitySrc + "\n" + engineSrc + "\n" + coordinatorSrc }

    private fun sources(): List<File> {
        assertTrue("原型目录应存在: ${dir.absolutePath}", dir.isDirectory)
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".kt") }.orEmpty()
        assertTrue("原型目录应至少有一个源文件", files.isNotEmpty())
        return files
    }

    @Test
    fun `no javascript urls interfaces media links cookies or clearCache anywhere`() {
        val forbidden = listOf(
            "javascript:",
            "@JavascriptInterface",
            ".m3u8",
            "Cookie:",
            "addJavascriptInterface",
            "clearCache(true)",
        )
        sources().forEach { file ->
            val text = file.readText(Charsets.UTF_8)
            forbidden.forEach { token ->
                assertFalse("${file.name} 不应出现 $token", text.contains(token, ignoreCase = true))
            }
        }
    }

    @Test
    fun `evaluateJavascript is only used to run the static focus script constants`() {
        sources().forEach { file ->
            val text = file.readText(Charsets.UTF_8)
            if (text.contains("evaluateJavascript")) {
                assertTrue(
                    "只有 CctvWebEngine 允许调用 evaluateJavascript，实际: ${file.name}",
                    file.name == "CctvWebEngine.kt",
                )
                assertFalse(
                    "${file.name} 不得传入字符串字面量 JS（只能使用脚本常量）",
                    text.contains("evaluateJavascript(\""),
                )
            }
        }

        assertTrue(engineSrc.contains("CctvWebViewportFocusScript.FOCUS_SCRIPT"))
        assertTrue(engineSrc.contains("CctvWebViewportFocusScript.CHECK_STATE_SCRIPT"))
        assertTrue(engineSrc.contains("CctvWebViewportFocusScript.SET_PURE_VIDEO_ON_SCRIPT"))
        assertTrue(engineSrc.contains("CctvWebViewportFocusScript.SET_PURE_VIDEO_OFF_SCRIPT"))
        assertTrue(engineSrc.contains("CctvWebViewportFocusScript.MUTE_MEDIA_SCRIPT"))
        assertTrue(engineSrc.contains("CctvWebViewportFocusScript.UNMUTE_MEDIA_SCRIPT"))
        assertTrue(engineSrc.contains("CctvWebViewportFocusScript.WARM_HOLD_SCRIPT"))
        assertTrue(engineSrc.contains("CctvWebViewportFocusScript.WARM_RESUME_SCRIPT"))
        assertFalse("壳层不得再直接执行 JS", activitySrc.contains("evaluateJavascript"))
    }

    @Test
    fun `prototype does not depend on playback engine or mutate catalog store`() {
        val forbiddenImports = listOf(
            "com.livetv.android.player.PlayerManager",
            "com.livetv.android.domain.stream.RoutingStreamResolver",
            "com.livetv.android.domain.stream.StreamRefreshCoordinator",
        )
        sources().forEach { file ->
            val text = file.readText(Charsets.UTF_8)
            forbiddenImports.forEach { symbol ->
                assertFalse("${file.name} 不应依赖 $symbol", text.contains(symbol))
            }
            // 允许只读读取 ChannelCatalogStore 用于选台抽屉列表展示，但严禁写入或篡改目录快照
            assertFalse("${file.name} 不得写入 catalogStore", text.contains("catalogStore.update("))
        }
    }

    @Test
    fun `engine and coordinator stay free of Activity types and the shell stays thin`() {
        // 拆分结构守卫：引擎/协调器不得依赖任何 Activity 类型，也不得反向持有 Activity
        assertFalse("CctvWebEngine 不得继承 Activity", engineSrc.contains("AppCompatActivity"))
        assertFalse("CctvWebEngine 不得持有 Activity 强引用", engineSrc.contains("Activity)"))
        assertFalse("CctvWebEngine 不得引入 android.app.Activity", engineSrc.contains("import android.app.Activity"))
        assertFalse("CrossEngineSwitchCoordinator 不得继承 Activity", coordinatorSrc.contains("AppCompatActivity"))
        assertFalse(
            "CrossEngineSwitchCoordinator 不得引入 android.app.Activity",
            coordinatorSrc.contains("import android.app.Activity"),
        )
        assertFalse(
            "CrossEngineSwitchCoordinator 不得持有 Activity 强引用（只能走回调）",
            coordinatorSrc.contains("private val activity"),
        )
        assertTrue("引擎必须通过 Host 回调与壳层交互", engineSrc.contains("interface Host"))
        assertTrue("协调器必须通过 Host 回调与壳层交互", coordinatorSrc.contains("interface Host"))

        // 壳层行数硬上限：拆分后必须显著变薄
        val activityLines = activitySrc.lines().size
        assertTrue("CctvWebPlayerActivity 拆分后应 <= 900 行，实际 $activityLines", activityLines <= 900)
        assertFalse("壳层不得再持有 WebView 字段", activitySrc.contains("private var webView"))
        assertFalse("壳层不得再持有预热槽", activitySrc.contains("WarmSlot"))
        assertFalse("壳层不得再持有导航代际", activitySrc.contains("webViewNavigationGeneration"))
        assertFalse("壳层不得再持有轮询实现", activitySrc.contains("CHECK_STATE_SCRIPT"))
    }

    @Test
    fun `activity pauses timers preserves disk cache and destroys webview on render process gone`() {
        assertTrue(engineSrc.contains("onRenderProcessGone"))
        assertTrue(engineSrc.contains("didCrash()"))
        assertTrue(engineSrc.contains("isForMainFrame"))
        assertTrue(engineSrc.contains("R.string.cctv_web_load_failed"))
        assertTrue(engineSrc.contains("R.string.cctv_web_renderer_gone"))

        // 性能与生命周期加固
        assertTrue("onPause 应冻结 JS 定时器", engineSrc.contains("pauseTimers()"))
        assertTrue("onResume 应恢复 JS 定时器", engineSrc.contains("resumeTimers()"))
        assertTrue("应显式设置 WebSettings.LOAD_DEFAULT", engineSrc.contains("WebSettings.LOAD_DEFAULT"))

        val goneStart = engineSrc.indexOf("override fun onRenderProcessGone")
        assertTrue(goneStart >= 0)
        val goneBlock = engineSrc.substring(goneStart, minOf(engineSrc.length, goneStart + 900))
        assertTrue("onRenderProcessGone 必须从父容器移除 WebView", goneBlock.contains("removeView("))
        assertTrue("onRenderProcessGone 必须清理子视图", goneBlock.contains("removeAllViews()"))
        assertTrue("onRenderProcessGone 必须调用 destroy() 彻底销毁", goneBlock.contains(".destroy()"))

        // 触控容器拦截、共享外框挂载与挖孔安全区
        val touchContainerSrc = File("src/main/java/com/livetv/android/webplayer/CctvWebTouchContainer.kt")
            .readText(Charsets.UTF_8)
        assertTrue("应使用 CctvWebTouchContainer 拦截手势", activitySrc.contains("CctvWebTouchContainer(") && touchContainerSrc.contains("onInterceptTouchEvent"))
        assertTrue("抽屉打开时触控容器必须放行不拦截", touchContainerSrc.contains("if (callbacks.isDrawerOpen()) return false"))
        assertTrue(
            "CCTV 播放页应接入共享 MobilePlayerChromeController",
            activitySrc.contains("MobilePlayerChromeController") && activitySrc.contains("PlayerChromeCapabilities.CCTV"),
        )
        assertTrue("共享外框应作为 root 兄弟视图挂载", activitySrc.contains("root.addView(chromeBinding.chromeRoot"))

        val chromeFile = File("src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt")
        assertTrue("应存在 MobilePlayerChromeController.kt", chromeFile.isFile)
        val chromeSrc = chromeFile.readText(Charsets.UTF_8)
        assertTrue("选台抽屉应复用 ChannelDrawerModel", chromeSrc.contains("ChannelDrawerModel"))
        assertTrue("选台抽屉应复用 ChannelDrawerAdapter", chromeSrc.contains("ChannelDrawerAdapter"))
        assertTrue("共享外框应避让 displayCutout", chromeSrc.contains("displayCutout()"))
        assertTrue("所有淡出控件必须在 withEndAction 置 View.GONE", chromeSrc.contains("view.visibility = View.GONE"))

        val manifest = File("src/main/AndroidManifest.xml").readText(Charsets.UTF_8)
        val cctvActivityIdx = manifest.indexOf(".webplayer.CctvWebPlayerActivity")
        assertTrue(cctvActivityIdx >= 0)
        val cctvActivityEnd = manifest.indexOf("/>", cctvActivityIdx)
        assertTrue(cctvActivityEnd > cctvActivityIdx)
        val cctvManifestBlock = manifest.substring(cctvActivityIdx, cctvActivityEnd)
        assertTrue(
            "CctvWebPlayerActivity 应使用 Theme.LiveTv.Player 消除启动灰底闪屏",
            cctvManifestBlock.contains("@style/Theme.LiveTv.Player"),
        )
        assertTrue(
            "CctvWebPlayerActivity 清单必须开启 supportsPictureInPicture",
            cctvManifestBlock.contains("android:supportsPictureInPicture=\"true\""),
        )
        assertTrue(
            "CctvWebPlayerActivity 清单必须使用 singleTask 防止 PiP 双实例双音轨",
            cctvManifestBlock.contains("android:launchMode=\"singleTask\""),
        )
        assertTrue(
            "CctvWebPlayerActivity configChanges 必须包含 screenLayout 与 smallestScreenSize 防止进出 PiP 重建",
            cctvManifestBlock.contains("screenLayout") && cctvManifestBlock.contains("smallestScreenSize"),
        )

        val mobilePlayerIdx = manifest.indexOf(".ui.mobile.MobileNativePlayerActivity")
        assertTrue(mobilePlayerIdx >= 0)
        val mobilePlayerEnd = manifest.indexOf("/>", mobilePlayerIdx)
        assertTrue(mobilePlayerEnd > mobilePlayerIdx)
        val mobilePlayerManifestBlock = manifest.substring(mobilePlayerIdx, mobilePlayerEnd)
        assertTrue(
            "MobileNativePlayerActivity 清单必须开启 supportsPictureInPicture",
            mobilePlayerManifestBlock.contains("android:supportsPictureInPicture=\"true\""),
        )
        assertTrue(
            "MobileNativePlayerActivity 清单必须使用 singleTask 防止 PiP 双实例双音轨",
            mobilePlayerManifestBlock.contains("android:launchMode=\"singleTask\""),
        )

        val tvPlayerIdx = manifest.indexOf(".ui.tv.TvPlayerActivity")
        assertTrue(tvPlayerIdx >= 0)
        val tvPlayerEnd = manifest.indexOf("/>", tvPlayerIdx)
        assertTrue(tvPlayerEnd > tvPlayerIdx)
        val tvPlayerManifestBlock = manifest.substring(tvPlayerIdx, tvPlayerEnd)
        assertFalse(
            "TvPlayerActivity 清单不得开启 supportsPictureInPicture",
            tvPlayerManifestBlock.contains("android:supportsPictureInPicture"),
        )
        assertTrue(
            "TvPlayerActivity 清单必须使用 singleTask 与手机端保持同一 Task 语义",
            tvPlayerManifestBlock.contains("android:launchMode=\"singleTask\""),
        )

        // PiP 生命周期防冻死、防 5s 漏音与单实例守卫
        assertTrue("CctvWebPlayerActivity 应重写 onNewIntent 复用单实例", activitySrc.contains("override fun onNewIntent"))
        assertTrue("CctvWebPlayerActivity 应重写 onUserLeaveHint 支持回桌面自动进小窗", activitySrc.contains("override fun onUserLeaveHint"))
        assertTrue("CctvWebPlayerActivity 应重写 onPictureInPictureModeChanged", activitySrc.contains("override fun onPictureInPictureModeChanged"))
        val pauseStart = activitySrc.indexOf("override fun onPause()")
        val stopStart = activitySrc.indexOf("override fun onStop()")
        assertTrue(pauseStart >= 0 && stopStart > pauseStart)
        val pauseBlock = activitySrc.substring(pauseStart, stopStart)
        assertTrue(
            "onPause 必须判断 isInPictureInPictureMode 防止小窗播放被冻结",
            pauseBlock.contains("isInPictureInPictureMode"),
        )
        assertTrue(
            "onPause 必须把 PiP 判定透传给引擎（引擎内据此跳过暂停）",
            pauseBlock.contains("engine.onHostPause("),
        )
        val activityStopBlock = activitySrc.substring(stopStart, minOf(activitySrc.length, stopStart + 320))
        assertTrue(
            "onStop 必须把暂停/后台休眠编排交给引擎",
            activityStopBlock.contains("engine.onHostStop(isChangingConfigurations)"),
        )
        val engineStopStart = engineSrc.indexOf("fun onHostStop(")
        assertTrue("引擎应实现 onHostStop", engineStopStart >= 0)
        val engineStopEnd = engineSrc.indexOf("fun onTrimMemory(", engineStopStart)
        assertTrue("onHostStop 边界应存在", engineStopEnd > engineStopStart)
        val engineStopBlock = engineSrc.substring(engineStopStart, engineStopEnd)
        assertTrue(
            "onStop 必须兜底 pause WebView 与定时器，防止划掉小窗后 5 秒后台漏音",
            engineStopBlock.contains("webView?.onPause()") && engineStopBlock.contains("webView?.pauseTimers()"),
        )
        assertFalse(
            "跨引擎接管不得调用 finishAndRemoveTask() 误杀同 Task 新拉起的另一播放页",
            activitySrc.contains("finishAndRemoveTask()"),
        )

        // 网页控件持久化与文案守卫
        assertTrue(
            "CctvWebPlayerActivity 初始化应读取持久化网页控件状态",
            activitySrc.contains("PlayerUiPreferences.isCctvWebControlsVisible"),
        )
        assertTrue(
            "CctvWebPlayerActivity 切换网页控件应立即持久化写入",
            activitySrc.contains("PlayerUiPreferences.setCctvWebControlsVisible"),
        )
        val reloadStart = engineSrc.indexOf("fun reloadChannel(")
        assertTrue("引擎应承接 reloadChannel", reloadStart >= 0)
        val reloadEnd = engineSrc.indexOf("private fun captureLastFrameAndLoad(", reloadStart)
        assertTrue(reloadEnd > reloadStart)
        assertFalse(
            "reloadChannel 切台/硬休眠恢复不得硬重置 nativeControlsVisible = false",
            engineSrc.substring(reloadStart, reloadEnd).contains("nativeControlsVisible = false"),
        )

        val strings = File("src/main/res/values/strings.xml").readText(Charsets.UTF_8)
        assertTrue("纯净态按钮文案应为「网页控件」", strings.contains(">网页控件</string>"))
        assertTrue("网页控件态按钮文案应为「退出原控」", strings.contains(">退出原控</string>"))

        // R3 awaitingPageCommit 异常/超时路径必须复位防卡死
        val errorStart = engineSrc.indexOf("override fun onReceivedError")
        val httpErrorStart = engineSrc.indexOf("override fun onReceivedHttpError")
        val failureStart = engineSrc.indexOf("private fun showLoadFailure")
        val timeoutLine = engineSrc.indexOf("private val revealTimeoutRunnable")
        assertTrue(errorStart >= 0 && httpErrorStart > errorStart && failureStart > 0 && timeoutLine > 0)
        assertTrue(
            "onReceivedError 主帧异常必须复位 awaitingPageCommit",
            engineSrc.substring(errorStart, httpErrorStart).contains("awaitingPageCommit = false"),
        )
        assertTrue(
            "onReceivedHttpError 主帧异常必须复位 awaitingPageCommit",
            engineSrc.substring(httpErrorStart, minOf(engineSrc.length, httpErrorStart + 450)).contains("awaitingPageCommit = false"),
        )
        assertTrue(
            "showLoadFailure 必须复位 awaitingPageCommit",
            engineSrc.substring(failureStart, minOf(engineSrc.length, failureStart + 450)).contains("awaitingPageCommit = false"),
        )
        assertTrue(
            "7s 超时兜底 revealTimeoutRunnable 必须复位 awaitingPageCommit",
            engineSrc.substring(timeoutLine, minOf(engineSrc.length, timeoutLine + 350)).contains("awaitingPageCommit = false"),
        )

        // 最终收口守卫：主帧放行、不锁 60Hz（防 ColorOS 120Hz 回退）、保留 25fps 帧率投票与后台硬休眠
        val interceptStart = engineSrc.indexOf("override fun shouldInterceptRequest")
        assertTrue("应实现 shouldInterceptRequest", interceptStart >= 0)
        val interceptHead = engineSrc.substring(interceptStart, minOf(engineSrc.length, interceptStart + 260))
        assertTrue("shouldInterceptRequest 首行必须校验 isForMainFrame 放行主帧", interceptHead.contains("isForMainFrame"))

        assertFalse("严禁保留 preferredDisplayModeId（ColorOS 强锁 60Hz 会反升 120Hz）", playerSrc.contains("preferredDisplayModeId"))
        assertFalse("严禁保留 preferredRefreshRate 窗口强锁", playerSrc.contains("preferredRefreshRate"))
        assertTrue("应保留 API 35+ View 级 setRequestedFrameRate(25f)", engineSrc.contains("setRequestedFrameRate"))
        assertTrue("应保留后台 5s 硬休眠 RENDERER_PRIORITY_WAIVED", engineSrc.contains("RENDERER_PRIORITY_WAIVED"))
        assertTrue("onDestroy 应取消后台休眠回调", engineSrc.contains("backgroundSuspendRunnable"))

        // 黑幕撤除对齐首帧守卫：放缓轮询减轻 IPC + 200ms 丝滑淡出 + STATE_READY 不提前撤幕 + 分模式兜底超时
        assertTrue("首帧前快速轮询间隔应为 100ms", engineSrc.contains("FAST_POLL_INTERVAL_MS = 100L"))
        assertTrue("就绪前常规轮询间隔应为 150ms", engineSrc.contains("POLL_INTERVAL_MS = 150L"))
        assertTrue(
            "尾帧与加载遮罩淡出动画时长应统一对齐 MobileLoadingScenePolicy.FADE_DURATION_MS (200ms)",
            engineSrc.contains("OVERLAY_FADE_MS = MobileLoadingScenePolicy.FADE_DURATION_MS") ||
                engineSrc.contains("OVERLAY_FADE_MS = 200L"),
        )
        assertTrue("黑幕超时兜底应通过 CctvWebChannel.focusTimeoutMs 分流（直播 7s / 4K 点播 12s）", engineSrc.contains("CctvWebChannel.focusTimeoutMs("))
        val readyBranchStart = engineSrc.indexOf("STATE_READY -> {")
        assertTrue("pollState 应包含 STATE_READY 分支", readyBranchStart >= 0)
        val readyBranchEnd = engineSrc.indexOf("else -> {", readyBranchStart)
        assertTrue("pollState 应包含 else 分支", readyBranchEnd > readyBranchStart)
        assertFalse(
            "STATE_READY 分支不得提前调用 reveal() 暴露未出画加载态",
            engineSrc.substring(readyBranchStart, readyBranchEnd).contains("reveal()"),
        )

        val blockerFile = File(dir, "CctvWebResourceBlocker.kt")
        assertTrue("应存在 CctvWebResourceBlocker.kt", blockerFile.isFile)
        val blocker = blockerFile.readText(Charsets.UTF_8)
        assertFalse("CctvWebResourceBlocker 严禁拦截或引用 cntv_Advertise.js", blocker.contains("cntv_Advertise", ignoreCase = true))
        assertFalse("CctvWebResourceBlocker 严禁伪造 window.wx 等 JS 桩对象", blocker.contains("window.wx", ignoreCase = true))

        val warmupFile = File(dir, "CctvWebWarmup.kt")
        assertTrue("应存在 CctvWebWarmup.kt", warmupFile.isFile)
        val warmup = warmupFile.readText(Charsets.UTF_8)
        assertFalse("CctvWebWarmup 严禁调用 WebSettings.getDefaultUserAgent", warmup.contains("WebSettings.getDefaultUserAgent"))
        assertFalse("CctvWebWarmup 严禁调用 CookieManager.getInstance", warmup.contains("CookieManager.getInstance"))
        assertFalse("CctvWebWarmup 严禁构造 WebView 实例", warmup.contains("WebView("))
        assertFalse("CctvWebWarmup 严禁引入 android.webkit", warmup.contains("android.webkit."))

        // switchGeneration 防竞态 + PixelCopy 2-Vsync 纯净尾帧虚化 + 双端共享四场景加载组件与暗黑抽屉配色守卫
        val mobileOverlayFile = File("src/main/java/com/livetv/android/ui/mobile/MobilePlayerLoadingOverlay.kt")
        assertTrue("应存在双端共享加载过渡控制器 MobilePlayerLoadingOverlay.kt", mobileOverlayFile.isFile)
        val mobileOverlay = mobileOverlayFile.readText(Charsets.UTF_8)
        val combinedLoadingSrc = activitySrc + "\n" + mobileOverlay

        assertTrue("CctvWebPlayerActivity 应使用 CctvWebSwitchGeneration 防竞态", activitySrc.contains("CctvWebSwitchGeneration"))
        assertTrue("切台时应递增 switchGeneration", engineSrc.contains("switchGeneration.nextGeneration()"))
        assertTrue("异步回调应校验 switchGeneration.isCurrent", engineSrc.contains("switchGeneration.isCurrent("))
        assertTrue("同页切台应使用 PixelCopy.request 捕获尾帧", playerSrc.contains("PixelCopy.request("))
        assertTrue("PixelCopy 捕获前应同步隐藏全部外框与抽屉", activitySrc.contains("chrome.dismissAllImmediately()"))
        assertTrue("PixelCopy 捕获前应将 chrome.rootView 同步置 View.GONE", activitySrc.contains("chrome.rootView.visibility = View.GONE"))
        assertTrue("PixelCopy 捕获前应使用 Choreographer 连续等待 2 个 Vsync 帧", engineSrc.contains("Choreographer.getInstance().postFrameCallback"))
        assertFalse(
            "reloadChannel 切台加载态不得主动弹出顶/底栏控制条与加载胶囊重叠",
            engineSrc.substring(reloadStart, reloadEnd).contains("chrome.showControls("),
        )
        assertTrue("API 31+ 尾帧应施加轻量高斯模糊 RenderEffect", combinedLoadingSrc.contains("RenderEffect.createBlurEffect("))
        assertTrue("尾帧淡出清理必须释放 RenderEffect", combinedLoadingSrc.contains("lastFrameImageView.setRenderEffect(null)"))
        assertTrue("尾帧视图撤幕后必须置 View.GONE", combinedLoadingSrc.contains("lastFrameImageView.visibility = View.GONE"))
        assertTrue("尾帧视图清理时必须置空图片引用防止 Bitmap 泄漏", combinedLoadingSrc.contains("lastFrameImageView.setImageDrawable(null)"))
        assertTrue("尾帧清理必须回收或释放旧 Bitmap 引用", combinedLoadingSrc.contains("lastFrameBitmap"))
        assertTrue(
            "加载遮罩应采用全屏去框化电影排版风（无黑框胶囊、文字阴影、极细分段条、当前段柔光呼吸、AccelerateDecelerateInterpolator 与 fallbackToIndeterminate）",
            !mobileOverlay.contains("setBackgroundResource(R.drawable.bg_player_loading_capsule)") &&
                mobileOverlay.contains("setShadowLayer(") &&
                mobileOverlay.contains("segmentBarContainer") &&
                mobileOverlay.contains("AccelerateDecelerateInterpolator") &&
                mobileOverlay.contains("segmentBreathAnimator") &&
                mobileOverlay.contains("fallbackToIndeterminate") &&
                combinedLoadingSrc.contains("R.string.player_entering_live"),
        )
        assertTrue(
            "CCTV 与 MGTV 必须收敛共用单一 MobilePlayerLoadingOverlay 组件",
            activitySrc.contains("MobilePlayerLoadingOverlay(") &&
                File("src/main/java/com/livetv/android/ui/mobile/MobileNativePlayerActivity.kt")
                    .readText(Charsets.UTF_8)
                    .contains("MobilePlayerLoadingOverlay("),
        )
        assertTrue(
            "shouldInterceptRequest 仅做只读网络阶段信号观察，核心资源通过 getIfPresent 只读内存命中",
            engineSrc.contains("MobileLoadingScenePolicy.classifyCctvNetworkSignal(") &&
                engineSrc.contains("CctvWebStaticResourceCache.getIfPresent("),
        )
        assertTrue(
            "buildWebView 应使用 MutableContextWrapper(applicationContext) 隔离 Activity 引用，并在销毁时回退 applicationContext",
            engineSrc.contains("MutableContextWrapper(applicationContext)") &&
                engineSrc.contains("baseContext = applicationContext"),
        )
        assertFalse("严禁直接传入 Activity this 构造 WebView(this)", playerSrc.contains("WebView(this)"))
        assertEquals(
            "严禁引入多处 WebView 构造（仅允许 buildWebView 一处构造 WebView(contextWrapper)）",
            1,
            Regex("WebView\\(contextWrapper\\)").findAll(playerSrc).count(),
        )
        assertFalse("壳层不得构造 WebView", activitySrc.contains("WebView(contextWrapper)"))
        val promoteStart = engineSrc.indexOf("private fun promoteWarmSlot(")
        assertTrue("应存在 promoteWarmSlot", promoteStart >= 0)
        val promoteEnd = engineSrc.indexOf("private fun keepAsPreviousSlot(", promoteStart)
        assertTrue("promoteWarmSlot 边界应存在", promoteEnd > promoteStart)
        assertTrue(
            "promoteWarmSlot 必须同步更新 webViewNavigationGeneration = generation",
            engineSrc.substring(promoteStart, promoteEnd).contains("webViewNavigationGeneration = generation"),
        )

        val capsuleFile = File("src/main/res/drawable/bg_player_loading_capsule.xml")
        assertTrue("应存在磨砂加载胶囊 drawable", capsuleFile.isFile)
        val capsuleXml = capsuleFile.readText(Charsets.UTF_8)
        assertTrue("磨砂加载胶囊底色应为 #BF0E1117", capsuleXml.contains("#BF0E1117", ignoreCase = true))
        assertTrue("磨砂加载胶囊描边应为 #24FFFFFF", capsuleXml.contains("#24FFFFFF", ignoreCase = true))

        val colorsXml = File("src/main/res/values/colors.xml").readText(Charsets.UTF_8)
        assertTrue("抽屉底板应为 #E60B0D12", colorsXml.contains("#E60B0D12", ignoreCase = true))
        assertTrue("抽屉左侧细边应为 #1FFFFFFF", colorsXml.contains("#1FFFFFFF", ignoreCase = true))
        assertTrue("抽屉普通卡片底色应为 #0DFFFFFF", colorsXml.contains("#0DFFFFFF", ignoreCase = true))
        assertTrue("抽屉播放中卡片底色应使用主蓝半透 #1F3B82F6", colorsXml.contains("#1F3B82F6", ignoreCase = true))
        assertTrue("抽屉播放中卡片细边应使用主蓝半透 #593B82F6", colorsXml.contains("#593B82F6", ignoreCase = true))
        assertTrue("抽屉播放中文字/播放点应使用高明度主蓝 #60A5FA", colorsXml.contains("#60A5FA", ignoreCase = true))
        assertTrue(
            "抽屉播放中标注应直接引用中立语义名 stage_drawer_playing_accent",
            colorsXml.contains("stage_drawer_playing_accent"),
        )
        assertFalse("旧漂移天蓝 #4DA3FF 应已清理", colorsXml.contains("4DA3FF", ignoreCase = true))
        assertFalse("旧漂移天蓝 #7CC0FF 应已清理", colorsXml.contains("#7CC0FF", ignoreCase = true))
        assertFalse(
            "旧手机前缀别名 mobile_drawer_playing_accent 应已清理",
            colorsXml.contains("mobile_drawer_playing_accent"),
        )

        val chipXml = File("src/main/res/drawable/bg_player_filter_chip.xml").readText(Charsets.UTF_8)
        assertFalse("顶部分类胶囊选中态不得使用刺眼纯白 #FFFFFF 底", chipXml.contains("\"#FFFFFF\"", ignoreCase = true))
        assertTrue("顶部分类胶囊选中态应使用 #2EFFFFFF 底", chipXml.contains("#2EFFFFFF", ignoreCase = true))
        assertTrue("顶部分类胶囊选中态应使用 #59FFFFFF 描边", chipXml.contains("#59FFFFFF", ignoreCase = true))
        assertTrue("顶部分类胶囊未选中态应使用 #12FFFFFF 底", chipXml.contains("#12FFFFFF", ignoreCase = true))

        val playerActivitySrc = File("src/main/java/com/livetv/android/ui/player/NativePlayerHostActivity.kt")
            .readText(Charsets.UTF_8)
        assertTrue(
            "MGTV <-> CCTV 跨引擎切台应通过 stashCrossEngineLastFrame / consumeCrossEngineLastFrame 移交上一台虚化尾帧",
            playerActivitySrc.contains("stashCrossEngineLastFrame(") &&
                playerActivitySrc.contains("consumeCrossEngineLastFrame(") &&
                coordinatorSrc.contains("stashCrossEngineLastFrame(") &&
                engineSrc.contains("consumeCrossEngineLastFrame(") &&
                activitySrc.contains("consumeCrossEngineLastFrame("),
        )

        // 校核全部四场景与炉石风 Tips 文案池已写入 strings.xml
        val requiredStrings = listOf(
            "player_switching_to",
            "player_reconnecting",
            "player_entering_live",
            "player_first_load_hint",
            "subtitle_switching_source",
            "stage_releasing_previous",
            "stage_init_player",
            "stage_connecting",
            "stage_streaming",
            "stage_decoding",
            "info_now_playing",
            "info_next_program",
            "tip_switch_1",
            "tip_switch_8",
            "tip_cold_1",
            "tip_cold_4",
        )
        requiredStrings.forEach { key ->
            assertTrue("strings.xml 缺少 $key", strings.contains("name=\"$key\""))
        }
    }

    @Test
    fun `4k vod pool resolves through domain provider with no reverse dependency`() {
        // 4K 池资产读取 / JSON 解析 / 官方域白名单 / 洗牌袋均不得留在 webplayer 层：
        // 取池统一经 domain/stream 的 Cctv4kVodPoolProvider 与 VodShuffleCoordinator 注入。
        val fourKVodImplSymbols = listOf(
            "Cctv4kVodPool",
            "Cctv4kVodPoolLoader",
            "CctvVod4kResolver",
            "org.json",
            "JSONArray",
        )
        sources().forEach { file ->
            val text = file.readText(Charsets.UTF_8)
            fourKVodImplSymbols.forEach { symbol ->
                assertFalse(
                    "${file.name} 不得保留 4K 池实现细节 $symbol（应经 domain 注入）",
                    text.contains(symbol),
                )
            }
        }
        assertTrue(
            "CctvWebEngine 必须经注入的 VodShuffleCoordinator 取期，不得自持洗牌袋",
            engineSrc.contains("VodShuffleCoordinator"),
        )
        assertFalse("webplayer 不得自持私有 4K 洗牌袋状态", engineSrc.contains("vodShuffleState"))

        // 官方域白名单校验唯一落点在 domain/stream/CctvVodUrlPolicy；data 层加载器只调用不内联。
        val urlPolicy = File("src/main/java/com/livetv/android/domain/stream/CctvVodUrlPolicy.kt")
        assertTrue("应存在 domain/stream/CctvVodUrlPolicy.kt", urlPolicy.isFile)
        val policySrc = urlPolicy.readText(Charsets.UTF_8)
        assertTrue("CctvVodUrlPolicy 应暴露 isAllowed", policySrc.contains("fun isAllowed"))

        val loaderSrc = File("src/main/java/com/livetv/android/data/cctv/Cctv4kVodPoolLoader.kt")
            .readText(Charsets.UTF_8)
        assertTrue("加载器必须调用 domain 白名单", loaderSrc.contains("CctvVodUrlPolicy.isAllowed"))

        // cctv_4k_vod_pool.json 结构未变：title / url 字段仍在。
        val poolAsset = File("src/main/assets/cctv_4k_vod_pool.json").readText(Charsets.UTF_8)
        assertTrue("4K 池资产应保留 title 字段", poolAsset.contains("\"title\""))
        assertTrue("4K 池资产应保留 url 字段", poolAsset.contains("\"url\""))
    }

    @Test
    fun `all hardcoded urls point at the official live pages`() {
        val urls = sources().flatMap { file ->
            Regex("""https://[^\s"']+""")
                .findAll(file.readText(Charsets.UTF_8))
                .map { file.name to it.value }
                .toList()
        }

        assertTrue("应至少出现官方直播域名", urls.isNotEmpty())
        urls.forEach { (name, url) ->
            assertTrue(
                "$name 出现非官方 URL: $url",
                url.startsWith("https://tv.cctv.com/live/") || url.startsWith("https://tv.cctv.com/"),
            )
        }
    }
}
