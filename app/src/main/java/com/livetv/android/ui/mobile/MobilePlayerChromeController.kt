package com.livetv.android.ui.mobile

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.content.res.ColorStateList
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.TouchDelegate
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.children
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.BuildConfig
import com.livetv.android.LiveTvApplication
import com.livetv.android.R
import com.livetv.android.databinding.ViewMobileEpgDrawerItemBinding
import com.livetv.android.databinding.ViewMobilePlayerChromeBinding
import com.livetv.android.domain.epg.CctvEpgProgram
import com.livetv.android.domain.epg.CctvEpgTime
import com.livetv.android.domain.model.Channel
import com.livetv.android.domain.model.ChannelCategory
import com.livetv.android.player.PlayerAction
import com.livetv.android.ui.shared.ChannelCategoryPolicy
import com.livetv.android.ui.shared.ChannelDrawerAdapter
import com.livetv.android.ui.shared.SpringMotionHelper
import com.livetv.android.ui.shared.ChannelDrawerModel
import com.livetv.android.ui.shared.ChannelDrawerRow
import com.livetv.android.ui.shared.ChannelDrawerSegment
import com.livetv.android.util.CctvEpgPresentation
import com.livetv.android.util.EpgDataState
import com.livetv.android.util.EpgGuideBinding
import com.livetv.android.util.MobileEpgGuidePolicy
import com.livetv.android.util.VideoEnhanceDebugState
import com.livetv.android.util.VideoEnhanceMode
import java.time.Instant
import kotlin.math.roundToInt

/**
 * 手机端共享播放器 UI 外框控制器（MGTV 原生页与 CCTV WebView 页共用）。
 *
 * 严格遵循性能红线：
 * - 所有淡出控件（顶栏、底栏、HUD、锁屏按钮、抽屉遮罩/面板）在 `withEndAction` 中立即置 `View.GONE`，
 *   绝不保留 `alpha = 0f` 的可见视图叠加在 WebView / PlayerView 之上；
 * - LIVE 徽标与抽屉「播放中」保持 100% 静态矢量样式，零持续动画。
 */
internal class MobilePlayerChromeController(
    private val binding: ViewMobilePlayerChromeBinding,
    private val capabilities: PlayerChromeCapabilities,
    private val callbacks: Callbacks,
    initialPlaying: Boolean = true,
    initialAdAutoMuteEnabled: Boolean = false,
    private val currentProgramProvider: ((Channel) -> String?)? = null,
    private val mode: ChromeMode = ChromeMode.LIVE,
    private val vodCallbacks: VodCallbacks? = null,
) {

    /**
     * VOD 模式轻量展示与交互回调（纯基本类型，零 `domain/vod/` 领域依赖）。
     */
    interface VodCallbacks {
        fun onPrevEpisode() {}
        fun onNextEpisode() {}
        fun onSeekTo(positionMs: Long) {}
        fun onPrepareDrawer(requestedTabIndex: Int? = null) {}
        fun onSelectDrawerPrimaryTab(tabIndex: Int) {}
        fun onSelectEpisodeSegment(segmentIndex: Int) {}
        fun onSkipCurrentLine() {}
    }

    /**
     * 外框回调。
     *
     * 播放控制类操作（播放/暂停、上一台/下一台、收藏、重载、超分、广告静音、选台）全部收敛为
     * 唯一入口 [onAction]（`PlayerAction` 意图）；这里只保留纯壳层交互。
     */
    interface Callbacks {
        /** 播放控制意图（唯一入口）。 */
        fun onAction(action: PlayerAction)

        /** 关闭/返回。 */
        fun onBack()

        /** 横竖屏切换。 */
        fun onRotate()

        /** 进入画中画。 */
        fun onEnterPip()

        /** 画面比例切换（FIT / FILL / ZOOM）。 */
        fun onCycleAspect() {}

        /** 信息浮层开关。 */
        fun onToggleVideoInfo() {}

        /** CCTV 网页端「原控 / 纯画」切换（纯壳层）。 */
        fun onToggleWebControls() {}

        /** 防误触锁屏状态回传。 */
        fun onLockStateChanged(locked: Boolean) {}

        /** 抽屉开合状态回传。 */
        fun onDrawerVisibilityChanged(open: Boolean) {}
    }

    enum class HudIcon {
        BRIGHTNESS,
        VOLUME,
    }

    private val handler = Handler(Looper.getMainLooper())
    private val stateMachine = MobilePlayerChromeStateMachine(capabilities, initialPlaying)
    private val hudBoundaryHapticGate = HudBoundaryHapticGate()
    private var hudEntryAnimating = false
    private var hudFadingOut = false
    private var hudAnimationGeneration = 0
    private var adMutedBadgeActive = false

    /** 广告自动静音开关的上一次已知状态（点击时取反生成意图）。 */
    private var adAutoMuteEnabled: Boolean = initialAdAutoMuteEnabled

    /** 超分档位的上一次已知状态（点击时取下一档生成意图）。 */
    private var enhanceMode: VideoEnhanceMode = VideoEnhanceMode.OFF

    /** 右下角「更多」按钮激活点所需的生效态（均已按引擎能力掩码）。 */
    private val videoInfoVisible: Boolean
        get() = stateMachine.state.isVideoInfoVisible
    private var aspectRatioNonDefault: Boolean = false

    private val drawerAdapter = ChannelDrawerAdapter(
        mobileStyle = true,
        currentProgramProvider = ::resolveDrawerCurrentProgram,
        onChannelClick = ::handleDrawerChannelClick,
    )

    private var categories: List<ChannelCategory> = emptyList()
    private var currentChannelId: String? = null
    private var selectedCategoryId: String? = null
    private var currentDrawerRows: List<ChannelDrawerRow> = emptyList()
    private var currentDrawerSegments: List<ChannelDrawerSegment> = emptyList()
    private var cachedTwoTabRows: Map<String, List<ChannelDrawerRow>> = emptyMap()
    private val drawerTabScrollMemory = HashMap<String, Int>()
    private var drawerSegmentAnimator: android.animation.ValueAnimator? = null
    private var drawerSegmentIndicatorFraction: Float = 0f
    private var drawerFadeSuppressed = false
    private var floatingDrawerMarginEndPx = 0

    // 记录基础 padding，确保 Window 安全区回调幂等不叠加
    private val topBaseTop = binding.chromeTopBar.paddingTop
    private val topBaseBottom = binding.chromeTopBar.paddingBottom

    private val bottomBaseTop = binding.chromeBottomBar.paddingTop
    private val bottomBaseBottom = binding.chromeBottomBar.paddingBottom

    private val epgPanelBaseTop = binding.chromeEpgPanel.paddingTop
    private val epgPanelBaseBottom = binding.chromeEpgPanel.paddingBottom
    private val vodSeekBaseTop = binding.chromeVodSeekPanel.paddingTop
    private val vodSeekBaseBottom = binding.chromeVodSeekPanel.paddingBottom
    private val playPauseBaseMarginStart =
        (binding.chromePlayPause.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart ?: 0

    /** VOD 模式运行态（轻量展示数据，零领域耦合）。 */
    private val vodSeekState = MobilePlayerVodSeekState()
    var onVodScrubbingChanged: ((Boolean) -> Unit)? = null
    private var vodDurationMs: Long? = null
    private var vodErrorSecondaryVisible: Boolean = false
    private var vodErrorSecondaryTabIndex: Int = 1
    private var pendingVodDrawerTabIndex: Int? = null

    /** systemBars + displayCutout 统一安全区缓存，供底栏与融合 EPG 信息条幂等恢复。 */
    private var safeLeftPx = 0
    private var safeRightPx = 0
    private var safeTopPx = 0
    private var safeBottomPx = 0

    /** 沉浸式稳定安全区与底部手势区缓存，专供悬浮换台侧边栏幂等计算外边距。 */
    private var stableSysTopPx = 0
    private var stableSysRightPx = 0
    private var stableSysBottomPx = 0
    private var cutoutLeftPx = 0
    private var cutoutTopPx = 0
    private var cutoutRightPx = 0
    private var cutoutBottomPx = 0
    private var gestureBottomPx = 0

    /** 暗幕独立视图的基准高度；实际高度再与内容容器测量高度取较大值。 */
    private var topScrimBasePx = 0
    private var bottomScrimBasePx = 0

    /** 换台抽屉与 EPG 节目单抽屉各自保留独立 padding 基线，避免互相污染。 */
    private val drawerBaseLeft = binding.chromeDrawerContent.paddingLeft
    private val drawerBaseTop = binding.chromeDrawerContent.paddingTop
    private val drawerBaseRight = binding.chromeDrawerContent.paddingRight
    private val drawerBaseBottom = binding.chromeDrawerContent.paddingBottom

    private val epgDrawerBaseLeft = binding.chromeEpgDrawerContent.paddingLeft
    private val epgDrawerBaseTop = binding.chromeEpgDrawerContent.paddingTop
    private val epgDrawerBaseRight = binding.chromeEpgDrawerContent.paddingRight
    private val epgDrawerBaseBottom = binding.chromeEpgDrawerContent.paddingBottom

    private val autoHideControlsRunnable = Runnable {
        val next = stateMachine.onAutoHideTimeout()
        if (next.phase != ChromeUiPhase.Visible) {
            applyPhaseToViews(animate = true)
        }
    }
    private val autoHideLockRunnable = Runnable {
        if (stateMachine.state.isScreenLocked) {
            stateMachine.hideLockButton()
            fadeOutToGone(binding.chromeLock, MobilePlayerChromePolicy.CHROME_FADE_MS)
        }
    }
    private val autoHideHudRunnable = Runnable {
        fadeOutHud()
    }

    // ---------------- 底部完整 EPG 节目流面板（原生页与 CCTV 网页兜底页双端挂接） ----------------

    /** 完整节目列表，由页面按切台世代绑定；切台立即覆盖，避免旧台数据被误展开。 */
    private var epgGuidePrograms: List<CctvEpgProgram> = emptyList()

    /** 当前展开窗口，供时钟 tick 检测跨档变化；窗口空表示无正在播节目。 */
    private var epgGuideWindow: List<CctvEpgProgram> = emptyList()

    /** 频道名直接展示，不从 epgId 派生数字号，避免 cctv5 / cctv5plus 撞号。 */
    private var epgGuideChannelName: String = ""

    /** 频道 epgId，仅用于派生频道号角标（数字段 + 后缀），不参与展示名。 */
    private var epgGuideEpgId: String = ""

    /** 数据状态：由组装器按「请求是否完成 / 世代是否最新 / 是否有正在播」判定，决定面板能否出现。 */
    private var epgDataState: EpgDataState = EpgDataState.NoSource

    /** 加载遮罩是否正在显示；显示期间冻结自动隐藏倒计时，退场后重置完整 3.5 秒。 */
    private var loadingOverlayVisible: Boolean = false

    /** 应用是否处于前台，仅「信息条或节目单抽屉可见 + 前台 + 非 PiP」时启动局部时钟。 */
    private var epgGuideForeground: Boolean = true

    private val epgGuideClockRunnable = Runnable { tickEpgGuideClock() }

    val rootView: View get() = binding.chromeRoot
    val isScreenLocked: Boolean get() = stateMachine.state.isScreenLocked
    val isDrawerOpen: Boolean get() = stateMachine.state.isDrawerOpen
    val isEpgDrawerOpen: Boolean get() = stateMachine.state.isEpgDrawerOpen
    /** 「更多」轻量面板是否展开（供宿主手势与守卫查询）。 */
    val isMorePanelOpen: Boolean get() = stateMachine.state.isMorePanelOpen
    val isControlsVisible: Boolean get() = stateMachine.state.topBarVisible
    val isInPictureInPicture: Boolean get() = stateMachine.state.isInPictureInPicture
    /** 面板是否可以出现：四态相位允许 + 数据就绪；供返回仲裁与外部查询。 */
    val isEpgPanelEligible: Boolean get() = stateMachine.isPanelEligible() && epgDataState == EpgDataState.Ready
    /** 当前播放器 UI 相位（Hidden / Switching / Visible / Browsing）。 */
    val phase get() = stateMachine.state.phase

    init {
        applyCapabilitySlots()
        setupDrawerLists()
        bindClickListeners()
        setupPillTouchTargets()
        applyScrimHeights()
        updateFloatingDrawerLayout()
        binding.chromeRoot.post {
            applyScrimHeights()
            updateFloatingDrawerLayout()
        }
        binding.chromeRoot.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)) {
                updateFloatingDrawerLayout()
            }
        }
        binding.chromeTopBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateScrimHeights()
            if (isMorePanelOpen) updateMorePanelBottomMargin()
        }
        binding.chromeBottomStack.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateScrimHeights()
            if (isMorePanelOpen) updateMorePanelBottomMargin()
        }
        binding.chromeMoreBtn.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (isMorePanelOpen) updateMorePanelBottomMargin()
        }
    }

    private fun applyCapabilitySlots() {
        val transportVis = if (capabilities.showTransportControls) View.VISIBLE else View.GONE
        binding.chromePrev.visibility = transportVis
        binding.chromePlayPause.visibility = transportVis
        binding.chromeNext.visibility = transportVis

        binding.chromeAdMute.visibility = if (capabilities.showAdMuteToggle) View.VISIBLE else View.GONE
        binding.chromeInfo.visibility = if (capabilities.showVideoEnhance) View.VISIBLE else View.GONE
        binding.chromeEnhance.visibility = if (capabilities.showVideoEnhance) View.VISIBLE else View.GONE
        binding.chromeAspect.visibility = if (capabilities.showAspectRatio) View.VISIBLE else View.GONE
        binding.chromeWebControls.visibility = if (capabilities.showWebControlToggle) View.VISIBLE else View.GONE
        binding.chromeWebControls.contentDescription =
            binding.chromeRoot.context.getString(R.string.cctv_web_control_native_desc)
        binding.chromeWebControls.isSelected = false
        binding.chromeWebControls.setBackgroundResource(R.drawable.bg_player_pill_button)
        binding.chromeWebControls.setTextColor(
            ContextCompat.getColorStateList(binding.chromeRoot.context, R.color.cb_on_dark_text),
        )
        binding.chromeReload.visibility = if (capabilities.showReload) View.VISIBLE else View.GONE
        val moreVisibility = if (capabilities.hasMorePanelItems) View.VISIBLE else View.GONE
        binding.chromeMoreBtnContainer.visibility = moreVisibility
        binding.chromeMorePanel.visibility = View.GONE
        binding.chromeMoreScrim.visibility = View.GONE
        binding.chromeVodMode.visibility =
            if (capabilities.showVodSkipLine || mode == ChromeMode.VOD) View.VISIBLE else View.GONE
        binding.chromeVodEpisodes.visibility = View.GONE
        binding.chromeSecondaryInfo.visibility = View.GONE
        binding.chromeSpeedCapsule.visibility = View.GONE
        if (mode == ChromeMode.VOD) {
            val ctx = binding.chromeRoot.context
            binding.chromeTitle.maxWidth = Int.MAX_VALUE
            binding.chromeSubtitle.visibility = View.GONE
            binding.chromeLiveBadge.visibility = View.GONE
            binding.chromeFavorite.visibility = View.GONE
            binding.chromePip.visibility = View.GONE
            binding.chromeChannels.visibility = View.GONE
            binding.chromePrev.visibility = View.GONE
            binding.chromeNext.visibility = View.GONE
            binding.chromeVodNextEpisode.visibility = View.GONE
            (binding.chromePlayPause.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                if (lp.marginStart != 0) {
                    lp.marginStart = 0
                    binding.chromePlayPause.layoutParams = lp
                }
            }
            binding.chromeEpgPanel.visibility = View.GONE
            binding.chromeMoreIndicator.visibility = View.GONE
            binding.chromeDrawerSegmentContainer.visibility = View.GONE
            binding.chromeChannelsLabel.setText(R.string.vod_action_episodes)
            binding.chromeChannels.contentDescription = ctx.getString(R.string.vod_action_episodes)
            binding.chromeErrorChannels.visibility = View.GONE
            binding.chromeVodSeekPanel.visibility = View.GONE
        }
        reflowMorePanelGrid()
    }

    /** 按当前可见项重排 2×2 网格，Web 引擎精简态不留下空单元格或空白行。 */
    private fun reflowMorePanelGrid() {
        var index = 0
        for (child in binding.chromeMorePanel.children) {
            val lp = child.layoutParams as? GridLayout.LayoutParams ?: continue
            if (child.visibility == View.VISIBLE) {
                lp.rowSpec = GridLayout.spec(index / 2)
                lp.columnSpec = GridLayout.spec(index % 2)
                index++
            } else {
                lp.rowSpec = GridLayout.spec(GridLayout.UNDEFINED)
                lp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED)
            }
            binding.chromeMorePanel.updateViewLayout(child, lp)
        }
    }

    private fun setupDrawerLists() {
        val ctx = binding.chromeRoot.context
        val res = ctx.resources
        val cornerRadiusPx = res.getDimension(R.dimen.cb_drawer_panel_corner_radius)
        binding.chromeDrawerPanel.background = FloatingDrawerSurfaceDrawable(
            cornerRadiusPx = cornerRadiusPx,
            rimStrokeWidthPx = res.getDimension(R.dimen.stage_stroke_thin),
            bgStartColor = ContextCompat.getColor(ctx, R.color.cb_drawer_float_bg_start),
            bgEndColor = ContextCompat.getColor(ctx, R.color.cb_drawer_float_bg_end),
            rimTopColor = ContextCompat.getColor(ctx, R.color.cb_drawer_float_rim_top),
            rimBottomColor = ContextCompat.getColor(ctx, R.color.cb_drawer_float_rim_bottom),
        )
        binding.chromeDrawerPanel.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
            }
        }
        binding.chromeDrawerPanel.clipToOutline = true

        binding.chromeDrawerSegmentIndicator.isSelected = true
        listOf(
            binding.chromeDrawerSegmentCctv to 0,
            binding.chromeDrawerSegmentSatellite to 1,
        ).forEach { (segmentView, index) ->
            segmentView.setOnClickListener {
                switchDrawerTab(index, animate = true)
            }
        }

        val drawerSwipeSlopPx = (48f * ctx.resources.displayMetrics.density)
        val drawerSwipeDetector = android.view.GestureDetector(
            ctx,
            object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onFling(
                    e1: android.view.MotionEvent?,
                    e2: android.view.MotionEvent,
                    velocityX: Float,
                    velocityY: Float,
                ): Boolean {
                    if (mode == ChromeMode.VOD || e1 == null) return false
                    val dx = e2.x - e1.x
                    val dy = e2.y - e1.y
                    if (kotlin.math.abs(dx) > drawerSwipeSlopPx &&
                        kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.5f
                    ) {
                        val targetIndex = if (dx < 0f) 1 else 0
                        switchDrawerTab(targetIndex, animate = true)
                        return true
                    }
                    return false
                }
            },
        )
        binding.chromeDrawerList.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: android.view.MotionEvent): Boolean {
                drawerSwipeDetector.onTouchEvent(e)
                return false
            }
        })

        binding.chromeDrawerList.layoutManager = LinearLayoutManager(ctx)
        binding.chromeDrawerList.adapter = drawerAdapter
        binding.chromeDrawerList.itemAnimator = null
        binding.chromeDrawerList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    drawerFadeSuppressed = false
                    updateDrawerFades()
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dx != 0 || dy != 0) {
                    drawerFadeSuppressed = false
                    updateDrawerFades()
                }
            }
        })
    }

    /** 侧边栏第 2 行内存 EPG 同步读取：绝不触发网络或磁盘刷新，保证滚动与切段零阻塞。 */
    private fun resolveDrawerCurrentProgram(channel: Channel): String? {
        currentProgramProvider?.let { return it(channel) }
        val repo = (binding.chromeRoot.context.applicationContext as? LiveTvApplication)
            ?.cctvEpgRepository
            ?: return null
        return MobilePlayerChromeHudPolicy.resolveDrawerCurrentProgram(
            epgId = channel.epgId,
            resolveNow = { id -> repo.resolveNow(id) },
        )
    }

    /** 统一处理侧边栏频道点击：非错误态同台直接收起不重切，新台或错误态派发 SelectChannel。 */
    private fun handleDrawerChannelClick(channel: Channel) {
        if (MobilePlayerChromeHudPolicy.shouldCloseDrawerWithoutSwitching(
                clickedChannelId = channel.id,
                currentChannelId = currentChannelId,
                isErrorVisible = stateMachine.state.isErrorVisible,
            )
        ) {
            closeDrawer()
            return
        }
        callbacks.onAction(PlayerAction.SelectChannel(channel))
    }

    private fun bindClickListeners() {
        binding.chromeBack.setOnClickListener { callbacks.onBack() }
        binding.chromeFavorite.setOnClickListener {
            callbacks.onAction(PlayerAction.ToggleFavorite)
            rescheduleAutoHideIfNeeded()
        }
        binding.chromeChannels.setOnClickListener { openDrawer() }
        binding.chromeVodEpisodes.setOnClickListener { openDrawer() }
        binding.chromeWebControls.setOnClickListener { callbacks.onToggleWebControls() }

        binding.chromePrev.setOnClickListener {
            if (mode == ChromeMode.VOD) {
                vodCallbacks?.onPrevEpisode()
            } else {
                binding.chromePrev.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                callbacks.onAction(PlayerAction.SwitchChannel(direction = -1))
            }
            rescheduleAutoHideIfNeeded()
        }
        binding.chromePlayPause.setOnClickListener {
            callbacks.onAction(PlayerAction.PlayPause)
            rescheduleAutoHideIfNeeded()
        }
        binding.chromeNext.setOnClickListener {
            if (mode == ChromeMode.VOD) {
                vodCallbacks?.onNextEpisode()
            } else {
                binding.chromeNext.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                callbacks.onAction(PlayerAction.SwitchChannel(direction = 1))
            }
            rescheduleAutoHideIfNeeded()
        }
        binding.chromeReload.setOnClickListener {
            callbacks.onAction(PlayerAction.Reload)
            rescheduleAutoHideIfNeeded()
        }
        binding.chromeAdMute.setOnClickListener {
            val nextEnabled = !adAutoMuteEnabled
            adAutoMuteEnabled = nextEnabled
            binding.chromeAdMute.isSelected = nextEnabled
            updateMoreButtonIndicator()
            callbacks.onAction(
                MobilePlayerChromeActionPolicy.toggleAdAutoMute(!nextEnabled),
            )
            rescheduleAutoHideIfNeeded()
        }
        binding.chromeInfo.setOnClickListener {
            val wasMorePanelOpen = isMorePanelOpen
            val next = stateMachine.toggleVideoInfoFromMorePanel()
            binding.chromeInfo.isSelected = next.isVideoInfoVisible
            if (wasMorePanelOpen) closeMorePanel(restoreFocus = true)
            callbacks.onToggleVideoInfo()
            rescheduleAutoHideIfNeeded()
        }
        binding.chromeEnhance.setOnClickListener {
            val action = MobilePlayerChromeActionPolicy.cycleVideoEnhance(enhanceMode)
            enhanceMode = enhanceMode.next()
            binding.chromeEnhance.isSelected = enhanceMode != VideoEnhanceMode.OFF
            updateMoreButtonIndicator()
            callbacks.onAction(action)
            rescheduleAutoHideIfNeeded()
        }
        if (BuildConfig.DEBUG) {
            binding.chromeEnhance.setOnLongClickListener {
                val enabled = VideoEnhanceDebugState.toggleSplitCompare()
                Log.i("VideoEnhance", "debug splitCompare=$enabled")
                Toast.makeText(
                    binding.root.context,
                    if (enabled) {
                        R.string.player_enhance_debug_split_on
                    } else {
                        R.string.player_enhance_debug_split_off
                    },
                    Toast.LENGTH_SHORT,
                ).show()
                rescheduleAutoHideIfNeeded()
                true
            }
        }
        binding.chromeAspect.setOnClickListener {
            callbacks.onCycleAspect()
            updateMoreButtonIndicator()
            rescheduleAutoHideIfNeeded()
        }
        binding.chromePip.setOnClickListener {
            callbacks.onEnterPip()
        }
        binding.chromeVodMode.setOnClickListener {
            closeMorePanel(restoreFocus = true)
            vodCallbacks?.onSkipCurrentLine()
            rescheduleAutoHideIfNeeded()
        }
        binding.chromeRotate.setOnClickListener {
            callbacks.onRotate()
            rescheduleAutoHideIfNeeded()
        }
        binding.chromeMoreBtn.setOnClickListener { toggleMorePanel() }
        binding.chromeMoreScrim.setOnClickListener { closeMorePanel(restoreFocus = true) }
        binding.chromeMorePanel.setOnClickListener { /* 面板区域内点击不透传、不退出播放页 */ }
        binding.chromeLock.setOnClickListener { toggleScreenLock() }

        binding.chromeErrorRetry.setOnClickListener { callbacks.onAction(PlayerAction.Reload) }
        binding.chromeErrorChannels.setOnClickListener {
            if (mode == ChromeMode.VOD) {
                openVodDrawerOnTab(vodErrorSecondaryTabIndex)
            } else {
                openDrawer()
            }
        }
        binding.chromeDrawerScrim.setOnClickListener { closeDrawer() }
        binding.chromeEpgNextBtn.setOnClickListener { openEpgDrawer() }
        binding.chromeEpgDrawerScrim.setOnClickListener { closeEpgDrawer(restoreControls = true) }
        if (mode == ChromeMode.VOD) {
            bindVodSeekBarListener()
            binding.chromeVodNextEpisode.setOnClickListener {
                vodCallbacks?.onNextEpisode()
                rescheduleAutoHideIfNeeded()
            }
            binding.chromeDrawerVodTabEpisodes.setOnClickListener {
                vodCallbacks?.onSelectDrawerPrimaryTab(0)
            }
            binding.chromeDrawerVodTabLines.setOnClickListener {
                vodCallbacks?.onSelectDrawerPrimaryTab(1)
            }
        }
        bindPressFeedback()
    }

    private fun bindPressFeedback() {
        listOf(
            binding.chromeBack,
            binding.chromeFavorite,
            binding.chromeChannels,
            binding.chromeVodEpisodes,
            binding.chromeWebControls,
            binding.chromePrev,
            binding.chromePlayPause,
            binding.chromeVodNextEpisode,
            binding.chromeNext,
            binding.chromeReload,
            binding.chromePip,
            binding.chromeRotate,
            binding.chromeMoreBtn,
            binding.chromeLock,
            binding.chromeErrorRetry,
            binding.chromeErrorChannels,
            binding.chromeEpgNextBtn,
        ).forEach(com.livetv.android.ui.shared.SpringMotionHelper::attachPressFeedback)
    }

    private var minimalSeekRailActive: Boolean = false
    private val hideMinimalRailRunnable = Runnable { hideMinimalSeekRail(animate = true) }

    private fun bindVodSeekBarListener() {
        binding.chromeVodSeekBar.listener = object : com.livetv.android.ui.shared.VodCachedSeekBar.Listener {
            override fun onSeekPreview(
                originMs: Long,
                targetMs: Long,
                deltaMs: Long,
                isCancelled: Boolean,
                isInDiskCache: Boolean,
            ) {
                if (!ensureVodSeekCanStart()) {
                    abortVodSeeking()
                    return
                }
                if (!vodSeekState.userSeeking) {
                    vodSeekState.beginUserSeek()
                    onVodScrubbingChanged?.invoke(true)
                    stateMachine.enterBrowsing()
                    rescheduleAutoHideIfNeeded()
                }
                val duration = vodDurationMs ?: 0L
                if (duration > 0L) {
                    setVodPositionText(targetMs.coerceIn(0L, duration))
                    showVodSeekPreview(targetMs, duration, deltaMs, isCancelled, isInDiskCache)
                }
            }

            override fun onSeekCommit(targetMs: Long) {
                hideVodSeekPreview()
                val duration = vodDurationMs
                val clamped = if (duration != null && duration > 0L) targetMs.coerceIn(0L, duration) else null
                if (clamped != null) {
                    vodSeekState.endUserSeek(clamped, SystemClock.elapsedRealtime())
                    applyVodSeekTarget(clamped)
                } else {
                    vodSeekState.reset()
                }
                stateMachine.exitBrowsing()
                onVodScrubbingChanged?.invoke(false)
                if (clamped != null) {
                    vodCallbacks?.onSeekTo(clamped)
                }
                rescheduleAutoHideIfNeeded()
            }

            override fun onSeekCancel(originMs: Long) {
                hideVodSeekPreview()
                vodSeekState.reset()
                applyVodSeekTarget(originMs)
                stateMachine.exitBrowsing()
                onVodScrubbingChanged?.invoke(false)
                rescheduleAutoHideIfNeeded()
            }
        }
    }

    fun applyCutoutInsets(windowInsets: WindowInsetsCompat) {
        val systemBars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
        val stableSystemBars = windowInsets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
        val cutout = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout())
        val gestures = windowInsets.getInsets(WindowInsetsCompat.Type.systemGestures())
        val safeLeft = maxOf(systemBars.left, cutout.left)
        val safeTop = maxOf(systemBars.top, cutout.top)
        val safeRight = maxOf(systemBars.right, cutout.right)
        val safeBottom = maxOf(systemBars.bottom, cutout.bottom)
        val density = binding.chromeRoot.resources.displayMetrics.density
        val horizontalMarginPx =
            binding.chromeRoot.resources.getDimensionPixelSize(R.dimen.cb_hud_horizontal_margin)
        val stableDrawerBottom = (DRAWER_STABLE_BOTTOM_MARGIN_DP * density).toInt()
        safeLeftPx = safeLeft
        safeRightPx = safeRight
        safeTopPx = safeTop
        safeBottomPx = safeBottom
        stableSysTopPx = stableSystemBars.top
        stableSysRightPx = stableSystemBars.right
        stableSysBottomPx = stableSystemBars.bottom
        cutoutLeftPx = cutout.left
        cutoutTopPx = cutout.top
        cutoutRightPx = cutout.right
        cutoutBottomPx = cutout.bottom
        binding.chromeVodSeekBar.bottomEdgeInsetPx = maxOf(safeBottom, gestures.bottom).toFloat()
        gestureBottomPx = gestures.bottom

        binding.chromeTopBar.setPadding(
            horizontalMarginPx + safeLeft,
            topBaseTop + safeTop,
            horizontalMarginPx + safeRight,
            topBaseBottom,
        )
        applyBottomBarPadding()
        // 悬浮换台侧边栏通过 MarginLayoutParams 承担安全区，内部保持干净对称基线 padding
        binding.chromeDrawerContent.setPadding(
            drawerBaseLeft,
            drawerBaseTop,
            drawerBaseRight,
            drawerBaseBottom,
        )
        updateFloatingDrawerLayout()
        // 今日节目单抽屉保持贴边不透明与独立内部安全区 padding，不受悬浮换台抽屉外边距改造影响
        binding.chromeEpgDrawerContent.setPadding(
            epgDrawerBaseLeft + safeLeft,
            epgDrawerBaseTop + safeTop,
            epgDrawerBaseRight + safeRight,
            epgDrawerBaseBottom + maxOf(safeBottom, stableDrawerBottom),
        )
        (binding.chromeLock.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val targetStart = horizontalMarginPx + safeLeft
            if (lp.marginStart != targetStart) {
                lp.marginStart = targetStart
                binding.chromeLock.layoutParams = lp
            }
        }
        (binding.chromeVideoInfo.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val titleOffsetPx = ((HUD_CONTROL_SIZE_DP + VIDEO_INFO_TITLE_GAP_DP) * density).roundToInt()
            val targetStart = horizontalMarginPx + titleOffsetPx + safeLeft
            val targetTop = (VIDEO_INFO_TOP_MARGIN_DP * density).roundToInt() + safeTop
            if (lp.marginStart != targetStart || lp.topMargin != targetTop) {
                lp.marginStart = targetStart
                lp.topMargin = targetTop
                binding.chromeVideoInfo.layoutParams = lp
            }
        }
        (binding.chromeAdMuteBadge.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val targetEnd = horizontalMarginPx + safeRight
            val targetTop = (VIDEO_INFO_TOP_MARGIN_DP * density).roundToInt() + safeTop
            if (lp.marginEnd != targetEnd || lp.topMargin != targetTop) {
                lp.marginEnd = targetEnd
                lp.topMargin = targetTop
                binding.chromeAdMuteBadge.layoutParams = lp
            }
        }
        (binding.chromeSpeedCapsule.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val targetTop = (SPEED_CAPSULE_TOP_MARGIN_DP * density).roundToInt() + safeTop
            if (lp.topMargin != targetTop) {
                lp.topMargin = targetTop
                binding.chromeSpeedCapsule.layoutParams = lp
            }
        }
        (binding.chromeHud.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val targetTop = MobilePlayerChromePolicy.resolveHudTopMarginPx(safeTop, density)
            if (lp.topMargin != targetTop) {
                lp.topMargin = targetTop
                binding.chromeHud.layoutParams = lp
            }
        }
        updateMorePanelBottomMargin()
        applyScrimHeights()
        updateScrimHeights()
    }

    /**
     * 幂等重算底栏与底部组合容器 padding：
     * - 底部安全区外移至组合容器 `chrome_bottom_stack` 外层，保证 EPG 面板可见时不被系统手势区/挖孔遮挡，
     *   面板 `GONE` 时底栏也能稳稳回落到安全区上方；
     * - 横屏 EPG 展开时压薄底栏上下留白给卡片让空间，其余场景恢复基础值。
     */
    private fun applyBottomBarPadding() {
        val horizontalMarginPx =
            binding.chromeRoot.resources.getDimensionPixelSize(R.dimen.cb_hud_horizontal_margin)
        binding.chromeBottomStack.setPadding(0, 0, 0, safeBottomPx)
        binding.chromeBottomBar.setPadding(
            horizontalMarginPx + safeLeftPx,
            bottomBaseTop,
            horizontalMarginPx + safeRightPx,
            bottomBaseBottom,
        )
        binding.chromeEpgPanel.setPadding(
            horizontalMarginPx + safeLeftPx,
            epgPanelBaseTop,
            horizontalMarginPx + safeRightPx,
            epgPanelBaseBottom,
        )
        binding.chromeVodSeekPanel.setPadding(
            horizontalMarginPx + safeLeftPx,
            vodSeekBaseTop,
            horizontalMarginPx + safeRightPx,
            vodSeekBaseBottom,
        )
    }

    /**
     * 上下暗幕各自从物理边缘起铺，高度由视口比例基准与当前内容容器实际高度取大值；
     * 安全区只通过 padding/margin 定位控件，不再叠加到暗幕基准高度，也不再把暗幕最小高度
     * 写回内容容器，避免矮横屏挤压画面或把底栏顶到暗幕上方。
     */
    private fun applyScrimHeights() {
        val viewportPx = binding.chromeRoot.height.takeIf { it > 0 }
            ?: binding.chromeRoot.resources.displayMetrics.heightPixels
        if (viewportPx <= 0) return
        val density = binding.chromeRoot.resources.displayMetrics.density
        val topReferencePx = (MobilePlayerChromePolicy.SCRIM_TOP_REFERENCE_DP * density).roundToInt()
        val topMinPx = (MobilePlayerChromePolicy.SCRIM_TOP_MIN_DP * density).roundToInt()
        val bottomReferencePx = (MobilePlayerChromePolicy.SCRIM_BOTTOM_REFERENCE_DP * density).roundToInt()
        val bottomMinPx = (MobilePlayerChromePolicy.SCRIM_BOTTOM_MIN_DP * density).roundToInt()
        topScrimBasePx = MobilePlayerChromeHudPolicy.resolveScrimHeightPx(
            viewportPx, topReferencePx, topMinPx, MobilePlayerChromePolicy.SCRIM_TOP_MAX_FRACTION,
        )
        bottomScrimBasePx = MobilePlayerChromeHudPolicy.resolveScrimHeightPx(
            viewportPx, bottomReferencePx, bottomMinPx, MobilePlayerChromePolicy.SCRIM_BOTTOM_MAX_FRACTION,
        )
        updateScrimHeights()
        binding.chromeRoot.post {
            updateScrimHeights()
            updateMorePanelBottomMargin()
        }
    }

    /** 暗幕只按「视口比例基准」与「当前内容容器实际高度」取大值，内容容器自身高度不被暗幕拉扯。 */
    private fun updateScrimHeights() {
        if (topScrimBasePx > 0) {
            setViewHeight(
                binding.chromeTopScrim,
                maxOf(topScrimBasePx, binding.chromeTopBar.height),
            )
        }
        if (bottomScrimBasePx > 0) {
            setViewHeight(
                binding.chromeBottomScrim,
                maxOf(bottomScrimBasePx, binding.chromeBottomStack.height),
            )
        }
    }

    private fun setViewHeight(view: View, heightPx: Int) {
        if (heightPx <= 0) return
        val lp = view.layoutParams
        if (lp.height != heightPx) {
            lp.height = heightPx
            view.layoutParams = lp
        }
    }

    /** 按顶栏右上角「更多」按钮底边将「更多」面板锚定在顶栏正下方，并夹在安全区内。 */
    private fun updateMorePanelBottomMargin() {
        val panelLp = binding.chromeMorePanel.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val res = binding.chromeRoot.resources
        val density = res.displayMetrics.density
        val viewportHeightPx = binding.chromeRoot.height.takeIf { it > 0 }
            ?: res.displayMetrics.heightPixels
        val viewportWidthPx = binding.chromeRoot.width.takeIf { it > 0 }
            ?: res.displayMetrics.widthPixels
        if (viewportWidthPx <= 0) return
        val gapPx = (MORE_PANEL_GAP_DP * density).roundToInt()
        val buttonRect = Rect(0, 0, binding.chromeMoreBtn.width, binding.chromeMoreBtn.height)
        val hasMeasuredButton = binding.chromeMoreBtn.width > 0 && binding.chromeMoreBtn.height > 0
        if (hasMeasuredButton) {
            binding.chromeRoot.offsetDescendantRectToMyCoords(binding.chromeMoreBtn, buttonRect)
        }
        val topAnchorBottomPx = buttonRect.bottom.takeIf { hasMeasuredButton && it > 0 }
            ?: binding.chromeTopBar.bottom.takeIf {
                binding.chromeTopBar.visibility == View.VISIBLE && it > 0
            }
            ?: (safeTopPx + (BOTTOM_BAR_FALLBACK_DP * density).roundToInt())
        val topMarginPx = (topAnchorBottomPx + gapPx).coerceAtMost(
            (viewportHeightPx - safeBottomPx - (BOTTOM_BAR_FALLBACK_DP * density).roundToInt()).coerceAtLeast(safeTopPx),
        )

        val panelPaddingH = binding.chromeMorePanel.paddingLeft + binding.chromeMorePanel.paddingRight
        val panelPaddingV = binding.chromeMorePanel.paddingTop + binding.chromeMorePanel.paddingBottom
        val cellMarginPx = (3f * density).roundToInt()
        val baseCellWidthPx = res.getDimensionPixelSize(R.dimen.cb_more_panel_cell_width)
        val baseCellHeightPx = res.getDimensionPixelSize(R.dimen.cb_more_panel_cell_height)
        val availableWidthPx = (viewportWidthPx - safeLeftPx - safeRightPx - panelPaddingH - cellMarginPx * 4)
            .coerceAtLeast(1)
        val cellWidthPx = minOf(baseCellWidthPx, (availableWidthPx / 2).coerceAtLeast(1))
        val availableHeightPx = (viewportHeightPx - topMarginPx - safeBottomPx - panelPaddingV - cellMarginPx * 4)
            .coerceAtLeast(1)
        val cellHeightPx = minOf(baseCellHeightPx, (availableHeightPx / 2).coerceAtLeast(1))
        val panelWidthPx = cellWidthPx * 2 + panelPaddingH + cellMarginPx * 4

        val horizontalMarginPx = res.getDimensionPixelSize(R.dimen.cb_hud_horizontal_margin)
        val fallbackRightX = viewportWidthPx - safeRightPx - horizontalMarginPx
        val anchorRightX = if (hasMeasuredButton) buttonRect.right else fallbackRightX
        val endMarginPx = MobilePlayerChromeHudPolicy.resolveMorePanelEndMarginPx(
            viewportWidthPx = viewportWidthPx,
            anchorRightPx = anchorRightX,
            panelWidthPx = panelWidthPx,
            safeLeftPx = safeLeftPx,
            safeRightPx = safeRightPx,
        )

        for (child in binding.chromeMorePanel.children) {
            val childLp = child.layoutParams
            if (childLp.width != cellWidthPx || childLp.height != cellHeightPx) {
                childLp.width = cellWidthPx
                childLp.height = cellHeightPx
                binding.chromeMorePanel.updateViewLayout(child, childLp)
            }
        }
        var changed = false
        if (panelLp.width != panelWidthPx) {
            panelLp.width = panelWidthPx
            changed = true
        }
        if (panelLp.topMargin != topMarginPx) {
            panelLp.topMargin = topMarginPx
            changed = true
        }
        if (panelLp.marginEnd != endMarginPx) {
            panelLp.marginEnd = endMarginPx
            changed = true
        }
        if (changed) {
            binding.chromeMorePanel.layoutParams = panelLp
        }
    }

    // ---------------- 状态更新 ----------------

    fun setTitle(title: String) {
        binding.chromeTitle.text = title
    }

    /** 顶栏标题下方的通用只读次级信息槽位（空值自动 GONE，业务无关）。 */
    fun setSecondaryInfoLabel(text: String?) {
        val cleaned = text?.trim().orEmpty()
        if (cleaned.isEmpty()) {
            binding.chromeSecondaryInfo.text = ""
            binding.chromeSecondaryInfo.visibility = View.GONE
        } else {
            binding.chromeSecondaryInfo.text = cleaned
            binding.chromeSecondaryInfo.visibility = View.VISIBLE
        }
    }

    /** VOD 模式多集副标（单集传 null 或空串时隐藏）。 */
    fun setSubtitle(subtitle: String?) {
        if (subtitle.isNullOrBlank()) {
            binding.chromeSubtitle.text = ""
            binding.chromeSubtitle.visibility = View.GONE
        } else {
            binding.chromeSubtitle.text = subtitle
            binding.chromeSubtitle.visibility = View.VISIBLE
        }
    }

    /** VOD 模式底栏「选集」抽屉入口显隐与文案（多集显「选集」、单集电影自动隐藏）。 */
    fun setVodDrawerEntry(visible: Boolean, label: String) {
        if (mode != ChromeMode.VOD) return
        binding.chromeChannels.visibility = View.GONE
        binding.chromeVodEpisodes.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible && label.isNotBlank()) {
            binding.chromeVodEpisodes.text = label
            binding.chromeVodEpisodes.contentDescription = label
        }
    }

    /** VOD 模式右侧抽屉顶部：点播抽屉单模式分控，始终隐藏双 Tab 切换条。 */
    fun setVodDrawerPrimaryTabs(showSwitcher: Boolean, activeTabIndex: Int) {
        if (mode != ChromeMode.VOD) return
        binding.chromeDrawerSegmentContainer.visibility = View.GONE
        binding.chromeDrawerVodTabsContainer.visibility = View.GONE
        val episodesSelected = activeTabIndex == 0
        binding.chromeDrawerVodTabEpisodes.isSelected = episodesSelected
        binding.chromeDrawerVodTabEpisodesLabel.typeface =
            if (episodesSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        val linesSelected = activeTabIndex == 1
        binding.chromeDrawerVodTabLines.isSelected = linesSelected
        binding.chromeDrawerVodTabLinesLabel.typeface =
            if (linesSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    /** VOD 模式右侧抽屉单模式极简标题（选集 / 选源线路）。 */
    fun setVodDrawerTitle(title: String?) {
        if (mode != ChromeMode.VOD) return
        binding.chromeDrawerSegmentContainer.visibility = View.GONE
        binding.chromeDrawerVodTabsContainer.visibility = View.GONE
        if (title.isNullOrBlank()) {
            binding.chromeDrawerVodTitle.visibility = View.GONE
        } else {
            binding.chromeDrawerVodTitle.text = title
            binding.chromeDrawerVodTitle.visibility = View.VISIBLE
        }
    }

    /** VOD 模式错误卡次按钮配置（多线时显示「切换线路」并直达线路 Tab）。 */
    fun setVodErrorSecondaryAction(visible: Boolean, label: String?, openTabIndex: Int) {
        if (mode != ChromeMode.VOD) return
        vodErrorSecondaryVisible = visible
        vodErrorSecondaryTabIndex = openTabIndex
        if (!label.isNullOrBlank()) {
            binding.chromeErrorChannels.text = label
        }
        binding.chromeErrorChannels.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /** VOD 模式从指定 Tab 打开右侧抽屉（例如错误态点击「切换线路」）。 */
    fun openVodDrawerOnTab(tabIndex: Int) {
        if (mode != ChromeMode.VOD) return
        if (stateMachine.state.isErrorVisible) {
            hideError()
        }
        pendingVodDrawerTabIndex = tabIndex
        openDrawer()
    }

    /** VOD 模式底栏左下「下一集」纯白无框图标显隐（单集或末集隐藏，LIVE 模式恒不可见）。 */
    fun setVodNextEpisodeVisible(visible: Boolean) {
        if (mode != ChromeMode.VOD) return
        binding.chromeVodNextEpisode.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /** VOD 模式进度条与左右时长刷新（未知时长禁用拖动并隐藏总时长）。 */
    fun setVodProgress(positionMs: Long?, durationMs: Long?) {
        if (mode != ChromeMode.VOD) return
        vodDurationMs = durationMs
        if (durationMs != null && durationMs > 0L && positionMs != null) {
            binding.chromeVodSeekBar.isEnabled = true
            val maxProgress = durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            if (binding.chromeVodSeekBar.max != maxProgress) {
                binding.chromeVodSeekBar.max = maxProgress
            }
            val nowMs = SystemClock.elapsedRealtime()
            if (vodSeekState.shouldApplyReportedPosition(positionMs, nowMs)) {
                binding.chromeVodSeekBar.progress = positionMs.coerceIn(0L, maxProgress.toLong()).toInt()
                setVodPositionText(positionMs)
            } else {
                // 乐观窗口内播放器仍在回报旧进度：保持松手目标，不被旧值拽回
                vodSeekState.holdTargetOrNull(nowMs)?.let { target ->
                    applyVodSeekTarget(target)
                }
            }
            binding.chromeVodDuration.text = formatVodTime(durationMs)
            binding.chromeVodDuration.visibility = View.VISIBLE
        } else {
            abortVodSeeking()
            binding.chromeVodSeekBar.isEnabled = false
            binding.chromeVodSeekBar.progress = 0
            binding.chromeVodPosition.text = positionMs?.let { formatVodTime(it) } ?: "--:--"
            binding.chromeVodDuration.text = ""
            binding.chromeVodDuration.visibility = View.GONE
        }
    }

    /**
     * 进度条起拖前确认可交互状态：面板可能正处于 150ms 淡出中（View 仍 VISIBLE 但相位已 Hidden）。
     * 此时用户手指已落到进度条上，直接按显式交互重新呼出并取消淡出，避免拖到一半被置 GONE。
     */
    private fun ensureVodSeekCanStart(): Boolean {
        if (stateMachine.state.phase != ChromeUiPhase.Hidden) return true
        if (isScreenLocked || isInPictureInPicture || isDrawerOpen || isEpgDrawerOpen || isMorePanelOpen) return false
        stateMachine.showControls()
        applyPhaseToViews(animate = false)
        return stateMachine.state.phase == ChromeUiPhase.Visible
    }

    /** VOD 模式底栏内存缓冲比例刷新。 */
    fun setVodBufferedPosition(bufferedPositionMs: Long?, durationMs: Long?) {
        if (mode != ChromeMode.VOD) return
        val frac = if (bufferedPositionMs != null && durationMs != null && durationMs > 0L) {
            (bufferedPositionMs.toDouble() / durationMs.toDouble()).toFloat().coerceIn(0f, 1f)
        } else {
            0f
        }
        binding.chromeVodSeekBar.setBufferedFraction(frac)
    }

    /** VOD 模式磁盘已缓存多段区间刷新（成对打包 FloatArray，由后台投影后主线程投递）。 */
    fun setVodDiskCachedRanges(ranges: FloatArray) {
        if (mode != ChromeMode.VOD) return
        binding.chromeVodSeekBar.setDiskCachedRanges(ranges)
    }

    /** VOD 进度条是否处于用户可见态（完整控制栏或极简底轨可见），供缓存投影可见性门控使用。 */
    fun isVodSeekRailVisible(): Boolean =
        mode == ChromeMode.VOD &&
            (binding.chromeVodSeekPanel.visibility == View.VISIBLE || minimalSeekRailActive)

    /** 隐藏 / 锁屏 / 重置 / detach 兜底：清空拖拽与乐观保持状态，避免标志或窗口卡死。 */
    private fun abortVodSeeking() {
        vodSeekState.reset()
        binding.chromeVodSeekBar.abortTouchTracking()
        hideVodSeekPreview()
        hideMinimalSeekRail(animate = false)
    }

    private fun applyVodSeekTarget(targetMs: Long) {
        val maxProgress = binding.chromeVodSeekBar.max
        binding.chromeVodSeekBar.progress = if (maxProgress > 0) {
            targetMs.coerceIn(0L, maxProgress.toLong()).toInt()
        } else {
            0
        }
        setVodPositionText(targetMs)
    }

    private fun setVodPositionText(positionMs: Long) {
        val formatted = formatVodTime(positionMs)
        if (binding.chromeVodPosition.text?.toString() != formatted) {
            binding.chromeVodPosition.text = formatted
        }
    }

    /** VOD 模式绑定右侧选集/线路抽屉单列适配器（由调用方注入，保持控制器零 VOD 领域耦合）。 */
    fun setVodDrawerAdapter(adapter: RecyclerView.Adapter<*>) {
        if (mode != ChromeMode.VOD) return
        binding.chromeDrawerList.adapter = adapter
    }

    /** 更新“更多”面板里的选线模式标签；内容由播放器传入，控制器不解析领域对象。 */
    fun setVodModeLabel(label: String) {
        if (mode != ChromeMode.VOD) return
        binding.chromeVodModeLabel.text = label
    }

    /** VOD 模式绑定抽屉顶部 20 集动态分段胶囊；空列表时隐藏分段条（`<= 20` 集单列或线路页）。 */
    fun setVodDrawerSegments(labels: List<String>, activeIndex: Int) {
        if (mode != ChromeMode.VOD) return
        binding.chromeDrawerSegmentContainer.visibility = View.GONE
        if (labels.isEmpty()) {
            binding.chromeDrawerVodSegments.visibility = View.GONE
            binding.chromeDrawerVodSegmentsRow.removeAllViews()
            return
        }
        binding.chromeDrawerVodSegments.visibility = View.VISIBLE
        val row = binding.chromeDrawerVodSegmentsRow
        row.removeAllViews()
        val ctx = binding.chromeRoot.context
        val res = ctx.resources
        val density = res.displayMetrics.density
        val pillHeightPx = (28 * density).roundToInt()
        val padHPx = (12 * density).roundToInt()
        val gapPx = (4 * density).roundToInt()
        val textSizePx = res.getDimension(R.dimen.stage_text_caption)
        var activeView: View? = null

        labels.forEachIndexed { index, label ->
            val selected = index == activeIndex
            val pill = TextView(ctx).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx)
                setTextColor(ContextCompat.getColorStateList(ctx, R.color.color_cb_drawer_segment_text))
                setBackgroundResource(R.drawable.bg_cb_drawer_segment_item)
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                gravity = Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
                setPadding(padHPx, 0, padHPx, 0)
                isSelected = selected
                isClickable = true
                isFocusable = true
                contentDescription = label
                setOnClickListener {
                    if (!isSelected) {
                        vodCallbacks?.onSelectEpisodeSegment(index)
                    }
                }
            }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, pillHeightPx).apply {
                if (index > 0) marginStart = gapPx
            }
            row.addView(pill, lp)
            if (selected) activeView = pill
        }
        activeView?.let { target ->
            binding.chromeDrawerVodSegments.post {
                val targetX = (target.left - (binding.chromeDrawerVodSegments.width - target.width) / 2)
                    .coerceAtLeast(0)
                binding.chromeDrawerVodSegments.smoothScrollTo(targetX, 0)
            }
        }
    }

    /** VOD 模式滚动右侧抽屉至指定位置并刷新上下渐变。 */
    fun scrollVodDrawerToPosition(position: Int) {
        if (mode != ChromeMode.VOD || !isDrawerOpen) return
        binding.chromeDrawerEmpty.visibility = View.GONE
        binding.chromeDrawerList.visibility = View.VISIBLE
        if (position >= 0) {
            drawerFadeSuppressed = true
            binding.chromeDrawerList.post {
                val lm = binding.chromeDrawerList.layoutManager as? LinearLayoutManager
                lm?.scrollToPositionWithOffset(position, 0)
                    ?: binding.chromeDrawerList.scrollToPosition(position)
                binding.chromeDrawerList.post { updateDrawerFades() }
            }
        } else {
            drawerFadeSuppressed = false
            binding.chromeDrawerList.post { updateDrawerFades() }
        }
    }

    private fun formatVodTime(ms: Long): String {
        val totalSeconds = ms.coerceAtLeast(0L) / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%02d:%02d".format(minutes, seconds)
        }
    }

    fun setLiveBadgeVisible(visible: Boolean) {
        binding.chromeLiveBadge.visibility = if (visible) View.VISIBLE else View.GONE
    }

    fun setPipButtonVisible(visible: Boolean) {
        binding.chromePip.visibility = if (visible) View.VISIBLE else View.GONE
    }

    fun setPictureInPictureMode(inPip: Boolean) {
        val wasDrawerOpen = stateMachine.state.isDrawerOpen
        stateMachine.setPictureInPictureMode(inPip)
        if (inPip) {
            handler.removeCallbacks(autoHideControlsRunnable)
            handler.removeCallbacks(autoHideLockRunnable)
            handler.removeCallbacks(autoHideHudRunnable)
            if (wasDrawerOpen) {
                callbacks.onDrawerVisibilityChanged(false)
            }
            hideViewImmediately(binding.chromeTopBar)
            hideViewImmediately(binding.chromeBottomBar)
            hideViewImmediately(binding.chromeLock)
            hideHudNow()
            hideViewImmediately(binding.chromeDrawerScrim)
            hideViewImmediately(binding.chromeDrawerPanel)
            hideViewImmediately(binding.chromeEpgDrawerScrim)
            hideViewImmediately(binding.chromeEpgDrawerPanel)
            hideViewImmediately(binding.chromeMorePanel)
            hideViewImmediately(binding.chromeMoreScrim)
            hideViewImmediately(binding.chromeVodSeekPanel)
            hideViewImmediately(binding.chromeTopScrim)
            hideViewImmediately(binding.chromeBottomScrim)
            hideViewImmediately(binding.chromeVideoInfo)
            hideViewImmediately(binding.chromeAdMuteBadge)
            hideEpgGuideViews(animate = false)
            // 进入 PiP 立即撤销待执行 tick，不依赖下一次 tick 的 shouldRunClock 检查。
            stopEpgGuideClock()
            binding.chromeDrawerPanel.translationX = 0f
            binding.chromeEpgDrawerPanel.translationX = 0f
            binding.chromeErrorCard.visibility = View.GONE
        } else {
            if (stateMachine.state.isErrorVisible) {
                binding.chromeErrorCard.visibility = View.VISIBLE
            }
            binding.chromeAdMuteBadge.visibility = if (adMutedBadgeActive) View.VISIBLE else View.GONE
            applyPhaseToViews(animate = false)
            rescheduleAutoHideIfNeeded()
        }
    }

    private fun hideViewImmediately(view: View) {
        if (view === binding.chromeVodSeekPanel) abortVodSeeking()
        view.animate().cancel()
        view.alpha = 1f
        view.visibility = View.GONE
    }

    fun updateFavorite(isFavorite: Boolean) {
        binding.chromeFavorite.isSelected = isFavorite
        binding.chromeFavorite.setImageResource(
            if (isFavorite) R.drawable.ic_player_favorite_filled else R.drawable.ic_player_favorite_outline,
        )
        val ctx = binding.chromeRoot.context
        val tint = ContextCompat.getColor(
            ctx,
            if (isFavorite) R.color.stage_accent_gold else R.color.palette_text_white,
        )
        binding.chromeFavorite.imageTintList = ColorStateList.valueOf(tint)
    }

    fun updatePlayPause(isPaused: Boolean) {
        binding.chromePlayPause.setImageResource(
            if (isPaused) R.drawable.ic_player_play else R.drawable.ic_player_pause,
        )
    }

    fun updateAspectLabel(label: String) {
        aspectRatioNonDefault = label != binding.chromeRoot.context.getString(R.string.player_touch_aspect_fit)
        binding.chromeAspectLabel.text = label
        binding.chromeAspect.isSelected = aspectRatioNonDefault
        updateMoreButtonIndicator()
    }

    fun updateEnhanceLabel(label: String, mode: VideoEnhanceMode) {
        enhanceMode = mode
        binding.chromeEnhanceLabel.text = label
        binding.chromeEnhance.isSelected = mode != VideoEnhanceMode.OFF
        updateMoreButtonIndicator()
    }

    fun updateVideoInfoOverlay(visible: Boolean, text: String?) {
        stateMachine.setVideoInfoVisible(visible)
        binding.chromeInfo.isSelected = visible
        if (!visible || text.isNullOrBlank() || stateMachine.state.isInPictureInPicture) {
            binding.chromeVideoInfo.visibility = View.GONE
        } else {
            binding.chromeVideoInfo.text = text
            binding.chromeVideoInfo.visibility = View.VISIBLE
        }
        updateMoreButtonIndicator()
    }

    fun setAdAutoMuteEnabled(enabled: Boolean) {
        adAutoMuteEnabled = enabled
        binding.chromeAdMute.isSelected = enabled
        updateMoreButtonIndicator()
    }

    fun setAdMutedBadgeVisible(visible: Boolean) {
        adMutedBadgeActive = visible
        binding.chromeAdMuteBadge.visibility =
            if (visible && !stateMachine.state.isInPictureInPicture) View.VISIBLE else View.GONE
    }

    fun setPlaying(playing: Boolean) {
        stateMachine.setPlaying(playing)
        rescheduleAutoHideIfNeeded()
    }

    fun setWebNativeControlsVisible(nativeVisible: Boolean, revealTopBar: Boolean = true) {
        val next = stateMachine.setWebNativeControlsVisible(nativeVisible, revealTopBar = revealTopBar)
        val ctx = binding.chromeRoot.context
        binding.chromeWebControls.isSelected = next.isWebNativeControlsVisible
        binding.chromeWebControls.setBackgroundResource(
            if (next.isWebNativeControlsVisible) {
                R.drawable.bg_cb_inverse_button
            } else {
                R.drawable.bg_player_pill_button
            },
        )
        binding.chromeWebControls.setTextColor(
            ContextCompat.getColorStateList(
                ctx,
                if (next.isWebNativeControlsVisible) {
                    R.color.color_cb_inverse_text
                } else {
                    R.color.cb_on_dark_text
                },
            ),
        )
        binding.chromeWebControls.setText(
            if (next.isWebNativeControlsVisible) {
                R.string.cctv_web_control_pure
            } else {
                R.string.cctv_web_control_native
            },
        )
        binding.chromeWebControls.contentDescription = ctx.getString(
            if (next.isWebNativeControlsVisible) {
                R.string.cctv_web_control_pure_desc
            } else {
                R.string.cctv_web_control_native_desc
            },
        )
        if (revealTopBar) {
            syncBarVisibility(animate = true)
        } else {
            syncBarVisibility(animate = false)
        }
        rescheduleAutoHideIfNeeded()
    }

    /**
     * 同步取消抽屉与顶/底栏/锁屏/HUD 全部属性动画并立即置 View.GONE，
     * 用于 PixelCopy 截取上一台纯净尾帧前消除任何残留浮层。
     */
    fun dismissAllImmediately() {
        abortVodSeeking()
        handler.removeCallbacks(autoHideControlsRunnable)
        handler.removeCallbacks(autoHideLockRunnable)
        handler.removeCallbacks(autoHideHudRunnable)
        val wasDrawerOpen = stateMachine.state.isDrawerOpen
        if (wasDrawerOpen) {
            stateMachine.setDrawerOpen(false)
            callbacks.onDrawerVisibilityChanged(false)
        }
        stateMachine.setEpgDrawerOpen(false)
        stateMachine.hideControls(force = true)
        hideViewImmediately(binding.chromeTopBar)
        hideViewImmediately(binding.chromeBottomBar)
        hideViewImmediately(binding.chromeLock)
        hideHudNow()
        hideViewImmediately(binding.chromeDrawerScrim)
        hideViewImmediately(binding.chromeDrawerPanel)
        hideViewImmediately(binding.chromeEpgDrawerScrim)
        hideViewImmediately(binding.chromeEpgDrawerPanel)
        hideViewImmediately(binding.chromeMorePanel)
        hideViewImmediately(binding.chromeMoreScrim)
        hideViewImmediately(binding.chromeVodSeekPanel)
        hideViewImmediately(binding.chromeTopScrim)
        hideViewImmediately(binding.chromeBottomScrim)
        hideViewImmediately(binding.chromeSpeedCapsule)
        // 切台世代推进后清空面板数据与时钟，避免新台沿用旧台列表被误展开
        clearEpgData()
        hideEpgGuideViews(animate = false)
        binding.chromeDrawerPanel.translationX = 0f
        binding.chromeDrawerPanel.alpha = 1f
        binding.chromeEpgDrawerPanel.translationX = 0f
    }

    fun setCatalog(categories: List<ChannelCategory>, currentChannelId: String?) {
        this.categories = categories
        this.currentChannelId = currentChannelId
        if (isDrawerOpen) {
            renderDrawerData(scrollToCurrent = false)
        }
    }

    // ---------------- EPG 数据绑定与遮罩时序（供两个播放页挂接） ----------------

    /**
     * 由页面在切台世代校验通过后绑定完整节目列表、频道名与频道标识。
     *
     * 只更新数据内存与数据状态，不主动改相位：面板能否出现由 [applyPhaseToViews]
     * 用「四态相位 + 数据就绪」统一决定，慢回包只更新内存，绝不重新弹出打断观看。
     * [generationCurrent] / [requestComplete] 由页面按世代与请求完成情况传入，
     * 交给组装器区分「加载中 / 无源 / 跨夜空档 / 就绪」，避免把能力开关误当成有数据。
     */
    fun bindEpgGuide(
        programs: List<CctvEpgProgram>,
        channelName: String,
        epgId: String,
        generationCurrent: Boolean = true,
        requestComplete: Boolean = true,
    ) {
        val current = EpgGuideBinding(
            programs = epgGuidePrograms,
            channelName = epgGuideChannelName,
            epgId = epgGuideEpgId,
            dataState = epgDataState,
        )
        val updated = CctvEpgPresentation.applyGuideBinding(
            current = current,
            programs = programs,
            channelName = channelName,
            epgId = epgId,
            generationCurrent = generationCurrent,
            requestComplete = requestComplete,
            now = Instant.now(),
        )
        // 旧世代回包整体丢弃：不写数据、不退回 Loading，也不触发无意义重绘。
        if (updated === current) return
        epgGuidePrograms = updated.programs
        epgGuideChannelName = updated.channelName
        epgGuideEpgId = updated.epgId
        epgDataState = updated.dataState
        applyPhaseToViews(animate = false)
    }

    /** 应用前后台切换：仅面板可见态据此启动或撤销局部 tick，后台不空转。 */
    fun setEpgGuideForeground(foreground: Boolean) {
        epgGuideForeground = foreground
        if (isClockRunning()) startEpgGuideClock() else stopEpgGuideClock()
    }

    /** 切台入口：进入 Switching 冻结倒计时，清空旧台数据，防止旧列表被误渲染。 */
    fun beginChannelSwitch() {
        clearEpgData()
        stateMachine.beginChannelSwitch()
        applyPhaseToViews(animate = false)
    }

    /** 起播就绪：Switching → Visible，重置完整 3.5 秒倒计时。 */
    fun markPlaybackReady() {
        stateMachine.markPlaybackReady()
        applyPhaseToViews(animate = false)
    }

    /** 加载遮罩开始显示：冻结 3.5 秒倒计时，不改变相位。 */
    fun onLoadingOverlayShown() {
        loadingOverlayVisible = true
        stateMachine.freezeAutoHide()
        rescheduleAutoHideIfNeeded()
    }

    /** 加载遮罩退场：重置完整 3.5 秒倒计时（仅 Visible 相位解冻生效）。 */
    fun onLoadingOverlayHidden() {
        loadingOverlayVisible = false
        stateMachine.unfreezeAndRestart()
        rescheduleAutoHideIfNeeded()
    }

    /** 用户在面板内按住 / 横滑：Visible → Browsing，暂停倒计时且不回弹滚动。 */
    fun enterEpgBrowsing() {
        stateMachine.enterBrowsing()
        rescheduleAutoHideIfNeeded()
    }

    /** 用户松手：Browsing → Visible，恢复倒计时；滚动位置由控制器保持不回弹。 */
    fun exitEpgBrowsing() {
        stateMachine.exitBrowsing()
        rescheduleAutoHideIfNeeded()
    }

    private fun clearEpgData() {
        epgGuidePrograms = emptyList()
        epgGuideWindow = emptyList()
        epgGuideChannelName = ""
        epgGuideEpgId = ""
        epgDataState = EpgDataState.Loading
    }

    /** 面板当前是否实际可见。 */
    private fun isPanelVisible(): Boolean = binding.chromeEpgPanel.visibility == View.VISIBLE

    /** 仅当模态抽屉/面板打开或锁屏态时隐藏右下角片尾胶囊；呼出底部播控条时不隐藏，改由位置上移避让进度条。 */
    fun isUpNextObstructed(): Boolean =
        isDrawerOpen ||
            isEpgDrawerOpen ||
            isMorePanelOpen ||
            isPanelVisible() ||
            binding.chromeLock.isSelected

    /** 底部进度条是否处于用户拖动中（供点播片尾倒计时冻结复用）。 */
    fun isVodScrubbing(): Boolean = vodSeekState.userSeeking

    /** 横滑快进预览：自动唤起原生播控条并保持展开，让原生进度条滑块与时间文案实时跟随。 */
    fun previewGestureSeek(targetPositionMs: Long, durationMs: Long) {
        if (isInPictureInPicture || mode != ChromeMode.VOD) return
        if (!isBottomControlsVisible()) {
            showControls(animate = true)
        }
        handler.removeCallbacks(hideMinimalRailRunnable)
        val fullControlsVisible = stateMachine.state.phase != ChromeUiPhase.Hidden
        if (!fullControlsVisible) {
            showMinimalSeekRail()
        } else {
            stateMachine.enterBrowsing()
            rescheduleAutoHideIfNeeded()
        }
        if (!vodSeekState.userSeeking) {
            vodSeekState.beginUserSeek()
            onVodScrubbingChanged?.invoke(true)
        }
        if (durationMs > 0L) {
            vodDurationMs = durationMs
            val maxProgress = durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            if (binding.chromeVodSeekBar.max != maxProgress) {
                binding.chromeVodSeekBar.max = maxProgress
            }
            binding.chromeVodSeekBar.isEnabled = true
            val clampedTarget = targetPositionMs.coerceIn(0L, durationMs)
            val originMs = binding.chromeVodSeekBar.progress.toLong().coerceIn(0L, durationMs)
            binding.chromeVodSeekBar.setExternalPreview(originMs, clampedTarget, active = true)
            setVodPositionText(clampedTarget)
            val frac = (clampedTarget.toDouble() / durationMs.toDouble()).toFloat().coerceIn(0f, 1f)
            showVodSeekPreview(
                targetMs = clampedTarget,
                durationMs = durationMs,
                deltaMs = clampedTarget - originMs,
                isCancelled = false,
                isInDiskCache = binding.chromeVodSeekBar.isFractionInDiskCache(frac),
            )
        }
    }

    /** 横滑快进 / TV D-Pad 松手/取消：钉住目标位置或恢复，极简底轨态 400ms 后自动收起。 */
    fun finishGestureSeek(committedTargetMs: Long?) {
        if (mode != ChromeMode.VOD) return
        hideVodSeekPreview()
        binding.chromeVodSeekBar.setExternalPreview(0L, 0L, active = false)
        if (committedTargetMs != null) {
            vodSeekState.endUserSeek(committedTargetMs, SystemClock.elapsedRealtime())
            applyVodSeekTarget(committedTargetMs)
        } else {
            vodSeekState.reset()
        }
        onVodScrubbingChanged?.invoke(false)
        if (minimalSeekRailActive) {
            handler.removeCallbacks(hideMinimalRailRunnable)
            if (committedTargetMs != null) {
                handler.postDelayed(hideMinimalRailRunnable, MINIMAL_SEEK_RAIL_HIDE_DELAY_MS)
            } else {
                hideMinimalSeekRail(animate = true)
            }
        } else {
            stateMachine.exitBrowsing()
            rescheduleAutoHideIfNeeded()
        }
    }

    /** TV D-Pad 预览态：复用极简底轨与预览浮窗，不弹顶栏和功能按钮。 */
    fun previewDpadSeek(originMs: Long, targetMs: Long, durationMs: Long) {
        if (mode != ChromeMode.VOD || durationMs <= 0L) return
        handler.removeCallbacks(hideMinimalRailRunnable)
        val fullControlsVisible = stateMachine.state.phase != ChromeUiPhase.Hidden
        if (!fullControlsVisible) {
            showMinimalSeekRail()
        } else {
            stateMachine.enterBrowsing()
            rescheduleAutoHideIfNeeded()
        }
        if (!vodSeekState.userSeeking) {
            vodSeekState.beginUserSeek()
            onVodScrubbingChanged?.invoke(true)
        }
        vodDurationMs = durationMs
        val maxProgress = durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (binding.chromeVodSeekBar.max != maxProgress) {
            binding.chromeVodSeekBar.max = maxProgress
        }
        binding.chromeVodSeekBar.isEnabled = true
        val clampedTarget = targetMs.coerceIn(0L, durationMs)
        binding.chromeVodSeekBar.setExternalPreview(originMs.coerceIn(0L, durationMs), clampedTarget, active = true)
        setVodPositionText(clampedTarget)
        val frac = (clampedTarget.toDouble() / durationMs.toDouble()).toFloat().coerceIn(0f, 1f)
        showVodSeekPreview(
            targetMs = clampedTarget,
            durationMs = durationMs,
            deltaMs = clampedTarget - originMs,
            isCancelled = false,
            isInDiskCache = binding.chromeVodSeekBar.isFractionInDiskCache(frac),
        )
    }

    private fun showMinimalSeekRail() {
        minimalSeekRailActive = true
        fadeInView(binding.chromeBottomScrim, MobilePlayerChromePolicy.CHROME_FADE_MS)
        fadeInView(binding.chromeVodSeekPanel, MobilePlayerChromePolicy.CHROME_FADE_MS)
    }

    private fun hideMinimalSeekRail(animate: Boolean) {
        if (!minimalSeekRailActive) return
        minimalSeekRailActive = false
        handler.removeCallbacks(hideMinimalRailRunnable)
        if (stateMachine.state.phase == ChromeUiPhase.Hidden) {
            if (animate) {
                fadeOutToGone(binding.chromeVodSeekPanel, MobilePlayerChromePolicy.CHROME_FADE_MS)
                fadeOutToGone(binding.chromeBottomScrim, MobilePlayerChromePolicy.CHROME_FADE_MS)
            } else {
                hideViewImmediately(binding.chromeVodSeekPanel)
                hideViewImmediately(binding.chromeBottomScrim)
            }
        }
    }

    private fun showVodSeekPreview(
        targetMs: Long,
        durationMs: Long,
        deltaMs: Long,
        isCancelled: Boolean,
        isInDiskCache: Boolean,
    ) {
        val preview = binding.chromeVodSeekPreview
        binding.chromeVodSeekCachedDot.visibility = if (isInDiskCache && !isCancelled) View.VISIBLE else View.GONE
        binding.chromeVodSeekPreviewTime.text = "${formatVodTime(targetMs)} / ${formatVodTime(durationMs)}"
        binding.chromeVodSeekPreviewDelta.text = if (isCancelled) {
            preview.context.getString(R.string.vod_seek_release_to_cancel)
        } else {
            val deltaSec = deltaMs / 1_000L
            val sign = if (deltaSec >= 0L) "+" else "-"
            "$sign${kotlin.math.abs(deltaSec)}s"
        }
        if (preview.visibility != View.VISIBLE) {
            preview.visibility = View.VISIBLE
        }
        val parentWidth = binding.chromeBottomStack.width
        val previewWidth = preview.width.takeIf { it > 0 } ?: preview.measuredWidth
        if (parentWidth > 0 && durationMs > 0L) {
            val frac = (targetMs.toDouble() / durationMs.toDouble()).toFloat().coerceIn(0f, 1f)
            val barLeft = binding.chromeVodSeekBar.left.toFloat()
            val barWidth = binding.chromeVodSeekBar.width.toFloat()
            val anchorX = barLeft + frac * barWidth
            val margin = preview.resources.getDimension(R.dimen.cb_hud_horizontal_margin)
            val maxTx = (parentWidth - previewWidth - margin * 2f).coerceAtLeast(0f)
            preview.translationX = (anchorX - previewWidth / 2f - margin).coerceIn(0f, maxTx)
        }
    }

    private fun hideVodSeekPreview() {
        binding.chromeVodSeekPreview.visibility = View.GONE
    }

    /** 底部播控条当前是否处于展开态。 */
    fun isBottomControlsVisible(): Boolean =
        binding.chromeTopBar.visibility == View.VISIBLE ||
            binding.chromeVodSeekPanel.visibility == View.VISIBLE

    /** 底部播控条容器实际测量高度（px），用于片尾胶囊在播控展开时精准上移避让进度条与时间标签。 */
    fun bottomControlsHeightPx(): Int = binding.chromeBottomStack.height.coerceAtLeast(0)

    /** 1000ms 局部 tick 是否该运行：相位允许 tick + 信息条或节目单抽屉可见 + 前台。 */
    private fun isClockRunning(): Boolean =
        stateMachine.isClockEligible() &&
            epgGuideForeground &&
            !isDrawerOpen &&
            (isPanelVisible() || isEpgDrawerOpen)

    // ---------------- 底部融合 EPG 信息条 & 右侧节目单抽屉 ----------------

    /** 呼出整套 UI：相位进入 Visible，信息条随「相位 + 数据就绪」出现在播放按钮上方。 */
    fun expandEpgGuide() {
        if (!capabilities.showEpgGuide) return
        stateMachine.showControls()
        applyPhaseToViews(animate = true)
    }

    /** 收起节目单抽屉或整套 UI 回到 Hidden（返回键、切台等）。 */
    fun collapseEpgGuide(restoreControls: Boolean = false, restoreFocus: Boolean = false) {
        if (binding.chromeEpgDrawerPanel.visibility == View.VISIBLE) {
            closeEpgDrawer(restoreControls = restoreControls, restoreFocus = restoreFocus)
            return
        }
        stateMachine.hideControls(force = true)
        applyPhaseToViews(animate = true)
    }

    /** 旋转后按新视口重算进度条宽度与抽屉列表高度。 */
    fun onConfigurationChangedForEpgGuide() {
        applyScrimHeights()
        if (isPanelVisible()) {
            epgGuideWindow = MobileEpgGuidePolicy.windowFromNow(epgGuidePrograms, Instant.now())
            renderEpgGuide()
        }
        if (isEpgDrawerOpen) {
            epgGuideWindow = MobileEpgGuidePolicy.windowFromNow(epgGuidePrograms, Instant.now())
            renderEpgDrawerList()
        }
    }

    /**
     * 统一相位应用：顶栏、底栏、锁屏按钮与融合 EPG 信息条由四态相位一次性同步，
     * 信息条再叠加「数据就绪」条件；3.5 秒倒计时统一在此重排，不再散落多处。
     */
    private fun applyPhaseToViews(animate: Boolean) {
        if (isInPictureInPicture) return
        val st = stateMachine.state
        setViewVisible(binding.chromeTopBar, st.topBarVisible, animate)
        setViewVisible(binding.chromeBottomBar, st.bottomBarVisible, animate)
        if (mode == ChromeMode.VOD) {
            setViewVisible(binding.chromeVodSeekPanel, st.bottomBarVisible, animate)
        }
        setViewVisible(binding.chromeLock, st.lockButtonVisible, animate)
        val showPanel = shouldShowEpgPanel()
        if (showPanel) {
            if (!isPanelVisible()) {
                epgGuideWindow = MobileEpgGuidePolicy.windowFromNow(epgGuidePrograms, Instant.now())
                renderEpgGuide()
                showEpgGuideViews(animate)
            }
            if (isClockRunning()) startEpgGuideClock() else stopEpgGuideClock()
        } else {
            hideEpgGuideViews(animate)
        }
        syncScrimVisibility(animate)
        rescheduleAutoHideIfNeeded()
    }

    private fun shouldShowEpgPanel(): Boolean =
        !isInPictureInPicture && capabilities.showEpgGuide &&
            stateMachine.isPanelEligible() && epgDataState == EpgDataState.Ready

    /**
     * 上下暗幕只镜像对应内容层与 EPG 的实际显隐；
     * 暗幕自身高度由 `updateScrimHeights()` 独立计算，不参与控件容器测量。
     */
    private fun syncScrimVisibility(animate: Boolean) {
        setViewVisible(binding.chromeTopScrim, stateMachine.state.topBarVisible, animate)
        setViewVisible(
            binding.chromeBottomScrim,
            stateMachine.state.bottomBarVisible || shouldShowEpgPanel(),
            animate,
        )
    }

    private fun showEpgGuideViews(animate: Boolean) {
        if (animate) {
            fadeInView(binding.chromeEpgPanel, MobilePlayerChromePolicy.EPG_PANEL_ANIM_MS)
        } else {
            binding.chromeEpgPanel.visibility = View.VISIBLE
            binding.chromeEpgPanel.alpha = 1f
        }
        binding.chromeEpgPanel.post {
            updateLockButtonOffset()
            updateMorePanelBottomMargin()
        }
    }

    private fun hideEpgGuideViews(animate: Boolean) {
        if (!isEpgDrawerOpen) {
            stopEpgGuideClock()
        }
        binding.chromeLock.animate().translationY(0f).setDuration(if (animate) MobilePlayerChromePolicy.EPG_PANEL_ANIM_MS else 0L).start()
        if (animate) {
            fadeOutToGone(binding.chromeEpgPanel, MobilePlayerChromePolicy.EPG_PANEL_ANIM_MS)
        } else {
            hideViewImmediately(binding.chromeEpgPanel)
        }
        binding.chromeEpgPanel.postDelayed(
            { updateMorePanelBottomMargin() },
            if (animate) MobilePlayerChromePolicy.EPG_PANEL_ANIM_MS else 0L,
        )
        syncScrimVisibility(animate)
    }

    /** 渲染融合在底栏上方的 EPG 信息区：当前节目与节目单入口、下一档辅助信息、进度条与剩余分钟。 */
    private fun renderEpgGuide() {
        val window = epgGuideWindow
        val current = window.firstOrNull() ?: return
        val next = window.getOrNull(1)
        val ctx = binding.chromeRoot.context
        val now = Instant.now()

        binding.chromeEpgPanelTitle.text = current.title
        binding.chromeEpgNextBtn.text = ctx.getString(R.string.mobile_epg_today_guide)
        binding.chromeEpgNextInfo.text = if (next != null) {
            ctx.getString(R.string.mobile_epg_next_program, next.title)
        } else {
            ctx.getString(R.string.mobile_epg_no_next)
        }
        binding.chromeEpgStartTime.text = CctvEpgTime.formatClock(current.startInstant)
        updateEpgGuideProgress(current, now)
    }

    /** 只刷新进度文案与前景条宽度，时钟 tick 内跨档未变时走这里。 */
    private fun updateEpgGuideProgress(current: CctvEpgProgram, now: Instant) {
        val ctx = binding.chromeRoot.context
        val info = CctvEpgPresentation.progress(current, now)
        binding.chromeEpgPanelProgressText.text = ctx.getString(
            R.string.mobile_epg_end_remaining,
            CctvEpgTime.formatClock(current.endInstant),
            info.remainingMinutes,
        )
        binding.chromeEpgPanelProgressFill.post {
            val track = binding.chromeEpgPanelProgressFill.parent as? View ?: return@post
            if (track.width <= 0) return@post
            val lp = binding.chromeEpgPanelProgressFill.layoutParams
            lp.width = (track.width * info.ratio).toInt().coerceIn(0, track.width)
            binding.chromeEpgPanelProgressFill.layoutParams = lp
        }
    }

    private fun updateLockButtonOffset() {
        if (!isPanelVisible()) {
            binding.chromeLock.translationY = 0f
            return
        }
        val stackHeight = binding.chromeBottomStack.height
        val topHeight = binding.chromeTopBar.height
        if (stackHeight > 0) {
            binding.chromeLock.translationY = -((stackHeight - topHeight) / 2f).coerceAtLeast(0f)
        }
    }

    /** 1000ms 局部 tick：只更新进度与剩余分钟；跨档时重绘信息条与右侧节目单抽屉。 */
    private fun tickEpgGuideClock() {
        if (!isClockRunning()) return
        val now = Instant.now()
        val window = MobileEpgGuidePolicy.windowFromNow(epgGuidePrograms, now)
        if (window.isEmpty()) {
            epgDataState = EpgDataState.OvernightGap
            hideEpgGuideViews(animate = true)
            if (isEpgDrawerOpen) {
                closeEpgDrawer(restoreControls = false)
            }
            return
        }
        if (MobileEpgGuidePolicy.currentProgramChanged(
                epgGuideWindow.firstOrNull(), window.firstOrNull(),
            )
        ) {
            epgGuideWindow = window
            if (isPanelVisible()) renderEpgGuide()
            if (isEpgDrawerOpen) renderEpgDrawerList()
        } else if (isPanelVisible()) {
            updateEpgGuideProgress(window.first(), now)
        }
        handler.postDelayed(epgGuideClockRunnable, MobilePlayerChromePolicy.EPG_CLOCK_INTERVAL_MS)
    }

    private fun startEpgGuideClock() {
        handler.removeCallbacks(epgGuideClockRunnable)
        if (isClockRunning()) {
            handler.postDelayed(epgGuideClockRunnable, MobilePlayerChromePolicy.EPG_CLOCK_INTERVAL_MS)
        }
    }

    private fun stopEpgGuideClock() {
        handler.removeCallbacks(epgGuideClockRunnable)
    }

    // ---------------- 顶/底栏与锁屏 ----------------

    fun showControls(animate: Boolean = true) {
        if (isInPictureInPicture || isScreenLocked || isDrawerOpen || isEpgDrawerOpen) return
        stateMachine.showControls()
        syncBarVisibility(animate = animate)
        rescheduleAutoHideIfNeeded()
    }

    fun hideControls(force: Boolean = false) {
        handler.removeCallbacks(autoHideControlsRunnable)
        val prevTop = stateMachine.state.topBarVisible
        val prevBottom = stateMachine.state.bottomBarVisible
        val prevLock = stateMachine.state.lockButtonVisible
        val next = stateMachine.hideControls(force = force)
        if (prevTop && !next.topBarVisible) {
            fadeOutToGone(binding.chromeTopBar, MobilePlayerChromePolicy.CHROME_FADE_MS)
        }
        if (prevBottom && !next.bottomBarVisible) {
            abortVodSeeking()
            fadeOutToGone(binding.chromeBottomBar, MobilePlayerChromePolicy.CHROME_FADE_MS)
            if (mode == ChromeMode.VOD) {
                fadeOutToGone(binding.chromeVodSeekPanel, MobilePlayerChromePolicy.CHROME_FADE_MS)
            }
        }
        if (prevLock && !next.lockButtonVisible) {
            fadeOutToGone(binding.chromeLock, MobilePlayerChromePolicy.CHROME_FADE_MS)
        }
        // 顶/底栏与面板同生共死：相位收起后统一同步，面板随 Hidden 一并退场。
        hideViewImmediately(binding.chromeMorePanel)
        hideViewImmediately(binding.chromeMoreScrim)
        applyPhaseToViews(animate = true)
    }

    fun toggleControls() {
        if (isInPictureInPicture) return
        if (isMorePanelOpen) {
            closeMorePanel(restoreFocus = true)
            return
        }
        if (isScreenLocked) {
            onSingleTapWhileLocked()
            return
        }
        if (stateMachine.state.topBarVisible) {
            hideControls(force = true)
        } else {
            showControls(animate = true)
        }
    }

    fun toggleScreenLock() {
        if (isInPictureInPicture) return
        handler.removeCallbacks(autoHideControlsRunnable)
        handler.removeCallbacks(autoHideLockRunnable)
        val next = stateMachine.toggleScreenLock()
        binding.chromeLock.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        updateLockIcon(next.isScreenLocked)
        callbacks.onLockStateChanged(next.isScreenLocked)

        if (next.isScreenLocked) {
            abortVodSeeking()
            hideEpgGuideViews(animate = true)
            hideViewImmediately(binding.chromeEpgDrawerScrim)
            hideViewImmediately(binding.chromeEpgDrawerPanel)
            hideViewImmediately(binding.chromeMorePanel)
            hideViewImmediately(binding.chromeMoreScrim)
            binding.chromeEpgDrawerPanel.translationX = 0f
            fadeOutToGone(binding.chromeTopBar, MobilePlayerChromePolicy.CHROME_FADE_MS)
            fadeOutToGone(binding.chromeBottomBar, MobilePlayerChromePolicy.CHROME_FADE_MS)
            if (mode == ChromeMode.VOD) {
                fadeOutToGone(binding.chromeVodSeekPanel, MobilePlayerChromePolicy.CHROME_FADE_MS)
            }
            fadeInView(binding.chromeLock, MobilePlayerChromePolicy.CHROME_FADE_MS)
            handler.postDelayed(autoHideLockRunnable, MobilePlayerChromePolicy.LOCK_BUTTON_AUTO_HIDE_MS)
            showHudText(binding.chromeRoot.context.getString(R.string.player_locked_hint))
        } else {
            syncBarVisibility(animate = true)
            rescheduleAutoHideIfNeeded()
        }
    }

    private var lockShakeAnimator: ObjectAnimator? = null

    fun onSingleTapWhileLocked() {
        if (!isScreenLocked) return
        handler.removeCallbacks(autoHideLockRunnable)
        val next = stateMachine.onSingleTapWhileLocked()
        if (next.lockButtonVisible) {
            fadeInView(binding.chromeLock, MobilePlayerChromePolicy.CHROME_FADE_MS)
            playLockShakeAndRejectHaptic()
            handler.postDelayed(autoHideLockRunnable, MobilePlayerChromePolicy.LOCK_BUTTON_AUTO_HIDE_MS)
        } else {
            fadeOutToGone(binding.chromeLock, MobilePlayerChromePolicy.CHROME_FADE_MS)
        }
    }

    fun onLockedDragIntercepted() {
        if (!isScreenLocked) return
        handler.removeCallbacks(autoHideLockRunnable)
        stateMachine.showLockButtonTemporarily()
        fadeInView(binding.chromeLock, MobilePlayerChromePolicy.CHROME_FADE_MS)
        playLockShakeAndRejectHaptic()
        handler.postDelayed(autoHideLockRunnable, MobilePlayerChromePolicy.LOCK_BUTTON_AUTO_HIDE_MS)
    }

    private fun playLockShakeAndRejectHaptic() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            binding.chromeLock.performHapticFeedback(HapticFeedbackConstants.REJECT)
        }
        lockShakeAnimator?.cancel()
        lockShakeAnimator = null
        binding.chromeLock.translationX = 0f
        val context = binding.chromeLock.context
        if (!com.livetv.android.ui.shared.SpringMotionHelper.animationsEnabled(context)) return
        val amp = MobilePlayerChromePolicy.LOCK_SHAKE_AMPLITUDE_DP * context.resources.displayMetrics.density
        lockShakeAnimator = ObjectAnimator.ofFloat(
            binding.chromeLock,
            View.TRANSLATION_X,
            0f,
            -amp,
            amp,
            -amp * 0.5f,
            amp * 0.5f,
            0f,
        ).apply {
            duration = MobilePlayerChromePolicy.LOCK_SHAKE_DURATION_MS
            addListener(
                object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        binding.chromeLock.translationX = 0f
                        if (lockShakeAnimator === animation) lockShakeAnimator = null
                    }

                    override fun onAnimationCancel(animation: Animator) {
                        binding.chromeLock.translationX = 0f
                        if (lockShakeAnimator === animation) lockShakeAnimator = null
                    }
                },
            )
            start()
        }
    }

    fun handleBackPressed(): ChromeBackAction {
        val action = stateMachine.onBackPressed()
        when (action) {
            ChromeBackAction.BLOCKED_BY_LOCK -> {
                handler.removeCallbacks(autoHideLockRunnable)
                stateMachine.showLockButtonTemporarily()
                fadeInView(binding.chromeLock, MobilePlayerChromePolicy.CHROME_FADE_MS)
                handler.postDelayed(autoHideLockRunnable, MobilePlayerChromePolicy.LOCK_BUTTON_AUTO_HIDE_MS)
                showHudText(binding.chromeRoot.context.getString(R.string.player_locked_hint))
            }

            ChromeBackAction.CLOSE_DRAWER -> closeDrawer(restoreControls = true, restoreFocus = true)
            ChromeBackAction.CLOSE_EPG_GUIDE ->
                collapseEpgGuide(restoreControls = true, restoreFocus = true)
            ChromeBackAction.CLOSE_MORE_PANEL -> closeMorePanel(restoreFocus = true)
            ChromeBackAction.PASS_THROUGH -> Unit
        }
        return action
    }

    private fun updateLockIcon(locked: Boolean) {
        binding.chromeLock.isSelected = locked
        binding.chromeLock.setImageResource(
            if (locked) R.drawable.ic_player_unlock else R.drawable.ic_player_lock,
        )
    }

    /** 顶/底栏、锁屏按钮与 EPG 面板统一由相位同步，不再各自维护显隐单元。 */
    private fun syncBarVisibility(animate: Boolean) {
        applyPhaseToViews(animate)
    }

    private fun rescheduleAutoHideIfNeeded() {
        handler.removeCallbacks(autoHideControlsRunnable)
        if (stateMachine.shouldAutoHideControls()) {
            handler.postDelayed(autoHideControlsRunnable, MobilePlayerChromePolicy.CHROME_AUTO_HIDE_MS)
        }
    }

    // ---------------- 顶部胶囊 HUD ----------------

    fun showHudMeter(icon: HudIcon, percent: Int) {
        if (isInPictureInPicture) return
        applyHudConflict(PlayerHudRequest.METER)
        val clamped = percent.coerceIn(0, 100)
        binding.chromeHudText.visibility = View.GONE
        binding.chromeHudMeter.visibility = View.VISIBLE
        val context = binding.chromeRoot.context
        when (icon) {
            HudIcon.BRIGHTNESS -> {
                binding.chromeHudIcon.setImageResource(R.drawable.ic_player_brightness)
                binding.chromeHudIcon.imageTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(context, R.color.mobile_player_hud_icon))
                binding.chromeHudIcon.alpha = MobilePlayerChromePolicy.hudBrightnessAlpha(clamped)
            }

            HudIcon.VOLUME -> {
                val tier = MobilePlayerChromePolicy.hudVolumeTier(clamped)
                binding.chromeHudIcon.setImageResource(
                    when (tier) {
                        HudVolumeTier.MUTE -> R.drawable.ic_player_volume_off
                        HudVolumeTier.LOW -> R.drawable.ic_player_volume_low
                        HudVolumeTier.HIGH -> R.drawable.ic_player_volume
                    },
                )
                binding.chromeHudIcon.imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(
                        context,
                        if (tier == HudVolumeTier.MUTE) {
                            R.color.mobile_player_hud_icon_muted
                        } else {
                            R.color.mobile_player_hud_icon
                        },
                    ),
                )
                binding.chromeHudIcon.alpha = 1f
            }
        }
        binding.chromeHudProgress.progress = clamped
        binding.chromeHudPercent.text = "$clamped%"
        showHudAnimated()
        if (hudBoundaryHapticGate.observe(clamped)) {
            binding.chromeRoot.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    private fun showHudAnimated() {
        val wasVisible = binding.chromeHud.visibility == View.VISIBLE
        handler.removeCallbacks(autoHideHudRunnable)
        // 入场动画进行中时只更新数值，避免每个 MOVE 事件都取消并重启动画，
        // 否则连续手势期间 HUD 会一直停留在半透明状态。
        if (wasVisible && hudEntryAnimating) return

        if (wasVisible && hudFadingOut) {
            // 退场中途再次触发：从当前 alpha/translation 平滑恢复到可读态，不重播完整入场。
            hudAnimationGeneration += 1
            val generation = hudAnimationGeneration
            binding.chromeHud.animate().cancel()
            hudEntryAnimating = true
            hudFadingOut = false
            binding.chromeHud.visibility = View.VISIBLE
            binding.chromeHud.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(MobilePlayerChromePolicy.HUD_RESUME_DURATION_MS)
                .withEndAction {
                    if (generation == hudAnimationGeneration) {
                        hudEntryAnimating = false
                    }
                }
                .start()
            return
        }

        if (wasVisible) {
            binding.chromeHud.alpha = 1f
            binding.chromeHud.translationY = 0f
            return
        }

        hudAnimationGeneration += 1
        val generation = hudAnimationGeneration
        binding.chromeHud.animate().cancel()
        hudEntryAnimating = true
        hudFadingOut = false
        binding.chromeHud.visibility = View.VISIBLE
        val dropPx = (
            MobilePlayerChromePolicy.HUD_ENTER_TRANSLATION_DP *
                binding.chromeRoot.resources.displayMetrics.density
            ).roundToInt()
        binding.chromeHud.alpha = 0f
        binding.chromeHud.translationY = -dropPx.toFloat()
        binding.chromeHud.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(MobilePlayerChromePolicy.HUD_ENTER_DURATION_MS)
            .withEndAction {
                if (generation == hudAnimationGeneration) {
                    hudEntryAnimating = false
                }
            }
            .start()
    }

    private fun fadeOutHud() {
        if (binding.chromeHud.visibility != View.VISIBLE) return
        hudAnimationGeneration += 1
        val generation = hudAnimationGeneration
        binding.chromeHud.animate().cancel()
        hudEntryAnimating = false
        hudFadingOut = true
        binding.chromeHud.animate()
            .alpha(0f)
            .setDuration(MobilePlayerChromePolicy.HUD_FADE_MS)
            .withEndAction {
                if (generation != hudAnimationGeneration) return@withEndAction
                hudFadingOut = false
                binding.chromeHud.visibility = View.GONE
                binding.chromeHud.alpha = 1f
                binding.chromeHud.translationY = 0f
            }
            .start()
    }

    fun hideHudDelayed(delayMs: Long = MobilePlayerChromePolicy.HUD_METER_FADE_DELAY_MS) {
        hudBoundaryHapticGate.reset()
        handler.removeCallbacks(autoHideHudRunnable)
        handler.postDelayed(autoHideHudRunnable, delayMs.coerceAtLeast(0L))
    }

    fun hideHudNow() {
        hudBoundaryHapticGate.reset()
        handler.removeCallbacks(autoHideHudRunnable)
        hudAnimationGeneration += 1
        binding.chromeHud.animate().cancel()
        hudEntryAnimating = false
        hudFadingOut = false
        binding.chromeHud.alpha = 1f
        binding.chromeHud.translationY = 0f
        binding.chromeHud.visibility = View.GONE
    }

    fun showHudText(text: String) {
        if (isInPictureInPicture) return
        applyHudConflict(PlayerHudRequest.TEXT)
        binding.chromeHudMeter.visibility = View.GONE
        binding.chromeHudText.visibility = View.VISIBLE
        binding.chromeHudText.text = text

        showHudAnimated()
        hideHudDelayed(MobilePlayerChromePolicy.HUD_AUTO_HIDE_DELAY_MS)
    }

    /** 顶部轻量倍速胶囊显隐（长按临时 2.0x 倍速期间显示，松手/取消立即隐藏）。 */
    fun showSpeedCapsule(text: String? = null) {
        if (isInPictureInPicture) return
        applyHudConflict(PlayerHudRequest.SPEED)
        if (!text.isNullOrBlank()) {
            binding.chromeSpeedCapsule.text = text
        } else {
            binding.chromeSpeedCapsule.setText(R.string.player_gesture_speed_active)
        }
        fadeInView(binding.chromeSpeedCapsule, MobilePlayerChromePolicy.CHROME_FADE_MS)
    }

    fun hideSpeedCapsule() {
        hideViewImmediately(binding.chromeSpeedCapsule)
    }

    private fun applyHudConflict(request: PlayerHudRequest) {
        when (MobilePlayerChromePolicy.resolveHudConflict(request)) {
            PlayerHudConflict.HIDE_SPEED_CAPSULE -> {
                if (binding.chromeSpeedCapsule.visibility == View.VISIBLE) {
                    hideSpeedCapsule()
                }
            }

            PlayerHudConflict.HIDE_HUD -> hideHudNow()
        }
    }

    // ---------------- 统一错误卡片 ----------------

    fun showError(message: String, showRetry: Boolean = true) {
        stateMachine.setErrorVisible(true)
        applyHudConflict(PlayerHudRequest.ERROR)
        hideEpgGuideViews(animate = true)
        binding.chromeErrorMessage.text = message
        binding.chromeErrorRetry.visibility = if (showRetry) View.VISIBLE else View.GONE
        if (isInPictureInPicture) {
            binding.chromeErrorCard.visibility = View.GONE
            return
        }
        binding.chromeErrorCard.visibility = View.VISIBLE
        hideViewImmediately(binding.chromeEpgDrawerScrim)
        hideViewImmediately(binding.chromeEpgDrawerPanel)
        hideViewImmediately(binding.chromeMorePanel)
        hideViewImmediately(binding.chromeMoreScrim)
        if (mode == ChromeMode.VOD) {
            binding.chromeErrorChannels.visibility = if (vodErrorSecondaryVisible) View.VISIBLE else View.GONE
        }
        binding.chromeEpgDrawerPanel.translationX = 0f
        if (!isScreenLocked && !isDrawerOpen && !isEpgDrawerOpen) {
            showControls(animate = true)
        }
        handler.removeCallbacks(autoHideControlsRunnable)
    }

    fun hideError() {
        stateMachine.setErrorVisible(false)
        binding.chromeErrorCard.visibility = View.GONE
        syncBarVisibility(animate = true)
        rescheduleAutoHideIfNeeded()
    }

    // ---------------- 选台抽屉（含分组筛选） ----------------

    fun openDrawer() {
        if (isInPictureInPicture || isScreenLocked) return
        handler.removeCallbacks(autoHideControlsRunnable)
        stateMachine.setDrawerOpen(true)
        callbacks.onDrawerVisibilityChanged(true)
        hideEpgGuideViews(animate = true)
        hideViewImmediately(binding.chromeEpgDrawerScrim)
        hideViewImmediately(binding.chromeEpgDrawerPanel)
        hideViewImmediately(binding.chromeMorePanel)
        hideViewImmediately(binding.chromeMoreScrim)
        binding.chromeEpgDrawerPanel.translationX = 0f

        fadeOutToGone(binding.chromeTopBar, MobilePlayerChromePolicy.CHROME_FADE_MS)
        fadeOutToGone(binding.chromeBottomBar, MobilePlayerChromePolicy.CHROME_FADE_MS)
        if (mode == ChromeMode.VOD) {
            fadeOutToGone(binding.chromeVodSeekPanel, MobilePlayerChromePolicy.CHROME_FADE_MS)
        }
        fadeOutToGone(binding.chromeLock, MobilePlayerChromePolicy.CHROME_FADE_MS)

        updateFloatingDrawerLayout()
        if (mode == ChromeMode.VOD) {
            val requested = pendingVodDrawerTabIndex
            pendingVodDrawerTabIndex = null
            vodCallbacks?.onPrepareDrawer(requested)
        } else {
            selectedCategoryId = ChannelDrawerModel.resolveDefaultTwoTabCategoryId(categories, currentChannelId)
            renderDrawerData(scrollToCurrent = true, animateTabChange = false)
        }

        binding.chromeDrawerScrim.animate().cancel()
        binding.chromeDrawerScrim.alpha = 0f
        binding.chromeDrawerScrim.visibility = View.VISIBLE
        binding.chromeDrawerScrim.animate()
            .alpha(1f)
            .setDuration(MobilePlayerChromePolicy.DRAWER_ANIM_MS)
            .start()

        binding.chromeDrawerPanel.animate().cancel()
        val slideOffset = channelDrawerSlideOffsetPx()
        binding.chromeDrawerPanel.translationX = slideOffset
        binding.chromeDrawerPanel.alpha = 0f
        binding.chromeDrawerPanel.visibility = View.VISIBLE
        binding.chromeDrawerPanel.animate()
            .translationX(0f)
            .alpha(1f)
            .setDuration(MobilePlayerChromePolicy.DRAWER_ANIM_MS)
            .start()
    }

    fun closeDrawer(restoreControls: Boolean = false, restoreFocus: Boolean = false) {
        if (!stateMachine.state.isDrawerOpen) return
        stateMachine.setDrawerOpen(false)
        callbacks.onDrawerVisibilityChanged(false)

        binding.chromeDrawerScrim.animate().cancel()
        binding.chromeDrawerScrim.animate()
            .alpha(0f)
            .setDuration(MobilePlayerChromePolicy.DRAWER_ANIM_MS)
            .withEndAction {
                binding.chromeDrawerScrim.visibility = View.GONE
                binding.chromeDrawerScrim.alpha = 1f
            }
            .start()

        binding.chromeDrawerPanel.animate().cancel()
        val slideOffset = channelDrawerSlideOffsetPx()
        binding.chromeDrawerPanel.animate()
            .translationX(slideOffset)
            .alpha(0f)
            .setDuration(MobilePlayerChromePolicy.DRAWER_ANIM_MS)
            .withEndAction {
                binding.chromeDrawerPanel.visibility = View.GONE
                binding.chromeDrawerPanel.translationX = 0f
                binding.chromeDrawerPanel.alpha = 1f
            }
            .start()

        if (restoreControls || stateMachine.state.isWebNativeControlsVisible || !stateMachine.state.isPlaying) {
            showControls(animate = true)
        }
        if (restoreFocus) {
            binding.chromeChannels.post {
                if (binding.chromeChannels.visibility == View.VISIBLE) {
                    binding.chromeChannels.requestFocus()
                }
            }
        }
        rescheduleAutoHideIfNeeded()
    }

    // ---------------- 右侧今日节目单抽屉 ----------------

    fun openEpgDrawer() {
        if (isInPictureInPicture || isScreenLocked || epgGuideWindow.isEmpty()) return
        handler.removeCallbacks(autoHideControlsRunnable)
        val wasDrawerOpen = stateMachine.state.isDrawerOpen
        stateMachine.setEpgDrawerOpen(true)
        if (wasDrawerOpen) {
            callbacks.onDrawerVisibilityChanged(false)
            hideViewImmediately(binding.chromeDrawerScrim)
            hideViewImmediately(binding.chromeDrawerPanel)
            binding.chromeDrawerPanel.translationX = 0f
        }
        hideEpgGuideViews(animate = true)

        fadeOutToGone(binding.chromeTopBar, MobilePlayerChromePolicy.CHROME_FADE_MS)
        fadeOutToGone(binding.chromeBottomBar, MobilePlayerChromePolicy.CHROME_FADE_MS)
        fadeOutToGone(binding.chromeLock, MobilePlayerChromePolicy.CHROME_FADE_MS)
        hideViewImmediately(binding.chromeMorePanel)
        hideViewImmediately(binding.chromeMoreScrim)

        renderEpgDrawerList()

        binding.chromeEpgDrawerScrim.animate().cancel()
        binding.chromeEpgDrawerScrim.alpha = 0f
        binding.chromeEpgDrawerScrim.visibility = View.VISIBLE
        binding.chromeEpgDrawerScrim.animate()
            .alpha(1f)
            .setDuration(MobilePlayerChromePolicy.DRAWER_ANIM_MS)
            .start()

        binding.chromeEpgDrawerPanel.animate().cancel()
        val slideOffset = epgDrawerSlideOffsetPx()
        binding.chromeEpgDrawerPanel.translationX = slideOffset
        binding.chromeEpgDrawerPanel.visibility = View.VISIBLE
        binding.chromeEpgDrawerPanel.animate()
            .translationX(0f)
            .setDuration(MobilePlayerChromePolicy.DRAWER_ANIM_MS)
            .start()

        if (isClockRunning()) startEpgGuideClock() else stopEpgGuideClock()
    }

    fun closeEpgDrawer(restoreControls: Boolean = false, restoreFocus: Boolean = false) {
        if (!stateMachine.state.isEpgDrawerOpen && binding.chromeEpgDrawerPanel.visibility != View.VISIBLE) {
            return
        }
        stateMachine.setEpgDrawerOpen(false)
        stopEpgGuideClock()

        binding.chromeEpgDrawerScrim.animate().cancel()
        binding.chromeEpgDrawerScrim.animate()
            .alpha(0f)
            .setDuration(MobilePlayerChromePolicy.DRAWER_ANIM_MS)
            .withEndAction {
                binding.chromeEpgDrawerScrim.visibility = View.GONE
                binding.chromeEpgDrawerScrim.alpha = 1f
            }
            .start()

        binding.chromeEpgDrawerPanel.animate().cancel()
        val slideOffset = epgDrawerSlideOffsetPx()
        binding.chromeEpgDrawerPanel.animate()
            .translationX(slideOffset)
            .setDuration(MobilePlayerChromePolicy.DRAWER_ANIM_MS)
            .withEndAction {
                binding.chromeEpgDrawerPanel.visibility = View.GONE
                binding.chromeEpgDrawerPanel.translationX = 0f
            }
            .start()

        if (restoreControls || stateMachine.state.isWebNativeControlsVisible || !stateMachine.state.isPlaying) {
            showControls(animate = true)
        }
        if (restoreFocus) {
            binding.chromeEpgNextBtn.post {
                if (binding.chromeEpgNextBtn.visibility == View.VISIBLE) {
                    binding.chromeEpgNextBtn.requestFocus()
                }
            }
        }
        rescheduleAutoHideIfNeeded()
    }

    // ---------------- 右下角「更多」同树轻量面板 ----------------

    private fun toggleMorePanel() {
        if (isMorePanelOpen) closeMorePanel(restoreFocus = true) else openMorePanel()
    }

    private fun openMorePanel() {
        if (!capabilities.hasMorePanelItems || isInPictureInPicture || isScreenLocked ||
            isDrawerOpen || isEpgDrawerOpen || stateMachine.state.isErrorVisible
        ) {
            return
        }
        handler.removeCallbacks(autoHideControlsRunnable)
        stateMachine.setMorePanelOpen(true)
        updateMorePanelBottomMargin()
        binding.chromeMoreScrim.isClickable = true
        binding.chromeMoreScrim.isFocusable = true
        fadeInView(binding.chromeMoreScrim, MobilePlayerChromePolicy.CHROME_FADE_MS)
        fadeInView(binding.chromeMorePanel, MobilePlayerChromePolicy.CHROME_FADE_MS)
    }

    /** 关闭面板后把焦点归还 `chrome_more_btn`，不跳回播放器根节点。 */
    private fun closeMorePanel(restoreFocus: Boolean) {
        if (!isMorePanelOpen && binding.chromeMorePanel.visibility != View.VISIBLE) return
        stateMachine.setMorePanelOpen(false)
        binding.chromeMoreScrim.isClickable = false
        binding.chromeMoreScrim.isFocusable = false
        fadeOutToGone(binding.chromeMorePanel, MobilePlayerChromePolicy.CHROME_FADE_MS)
        fadeOutToGone(binding.chromeMoreScrim, MobilePlayerChromePolicy.CHROME_FADE_MS)
        if (restoreFocus && binding.chromeMoreBtnContainer.visibility == View.VISIBLE) {
            binding.chromeMoreBtn.requestFocus()
        }
        rescheduleAutoHideIfNeeded()
    }

    /** 四项中任意生效项在收起态显示微型激活点，能力不可用的项由掩码排除。 */
    private fun updateMoreButtonIndicator() {
        val active = MobilePlayerChromeActionPolicy.shouldShowMoreIndicator(
            MobilePlayerMoreIndicatorState(
                capabilities = capabilities,
                adAutoMuteEnabled = adAutoMuteEnabled,
                videoEnhanceEnabled = enhanceMode != VideoEnhanceMode.OFF,
                videoInfoVisible = videoInfoVisible,
                aspectRatioNonDefault = aspectRatioNonDefault,
            ),
        )
        binding.chromeMoreIndicator.visibility = if (active) View.VISIBLE else View.GONE
        binding.chromeMoreBtn.contentDescription = binding.chromeRoot.context.getString(
            if (active) R.string.player_cd_more_active else R.string.player_cd_more,
        )
    }

    private fun renderEpgDrawerList() {
        val ctx = binding.chromeRoot.context
        val channelTitle = epgGuideChannelName.ifBlank { epgGuideEpgId }
        binding.chromeEpgDrawerTitle.text = ctx.getString(R.string.mobile_epg_drawer_title, channelTitle)
        val window = MobileEpgGuidePolicy.windowFromNow(epgGuidePrograms, Instant.now())
        epgGuideWindow = window

        binding.chromeEpgDrawerList.removeAllViews()
        window.forEachIndexed { index, program ->
            val row = ViewMobileEpgDrawerItemBinding.inflate(
                LayoutInflater.from(ctx), binding.chromeEpgDrawerList, false,
            )
            val isCurrent = index == 0
            row.epgDrawerItemTime.text = ctx.getString(
                R.string.tv_epg_guide_time_range,
                CctvEpgTime.formatClock(program.startInstant),
                CctvEpgTime.formatClock(program.endInstant),
            )
            row.epgDrawerItemTitle.text = program.title
            row.epgDrawerItemBadge.visibility = if (isCurrent) View.VISIBLE else View.GONE
            row.root.isSelected = isCurrent
            binding.chromeEpgDrawerList.addView(row.root)
        }
        binding.chromeEpgDrawerScroll.scrollTo(0, 0)
    }

    fun scrollDrawerToCurrentChannel() {
        if (!isDrawerOpen) return
        val currentIndex = ChannelDrawerModel.currentRowIndex(currentDrawerRows)
        val targetIndex = if (currentIndex >= 0) {
            currentIndex
        } else {
            currentDrawerRows.indexOfFirst { it is ChannelDrawerRow.ChannelItem }
        }
        if (targetIndex >= 0) {
            drawerFadeSuppressed = true
            binding.chromeDrawerList.post {
                val lm = binding.chromeDrawerList.layoutManager as? LinearLayoutManager
                lm?.scrollToPositionWithOffset(targetIndex, 0)
                    ?: binding.chromeDrawerList.scrollToPosition(targetIndex)
                binding.chromeDrawerList.post { updateDrawerFades() }
            }
        } else {
            drawerFadeSuppressed = false
            binding.chromeDrawerList.post { updateDrawerFades() }
        }
    }

    private fun updateDrawerFades() {
        val canScrollUp = binding.chromeDrawerList.canScrollVertically(-1)
        val canScrollDown = binding.chromeDrawerList.canScrollVertically(1)
        binding.chromeDrawerFadeTop.alpha =
            if (canScrollUp && !drawerFadeSuppressed) 1f else 0f
        binding.chromeDrawerFadeBottom.alpha = if (canScrollDown) 1f else 0f
    }

    private fun switchDrawerTab(index: Int, animate: Boolean) {
        val segment = currentDrawerSegments.getOrNull(index) ?: return
        if (!segment.enabled || segment.selected) return
        val prevCategoryId = selectedCategoryId
        if (prevCategoryId != null) {
            val lm = binding.chromeDrawerList.layoutManager as? LinearLayoutManager
            val firstPos = lm?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
            if (firstPos >= 0) {
                drawerTabScrollMemory[prevCategoryId] = firstPos
            }
        }
        selectedCategoryId = segment.categoryId
        renderDrawerData(scrollToCurrent = false, animateTabChange = animate)
    }

    private fun renderDrawerData(scrollToCurrent: Boolean, animateTabChange: Boolean = false) {
        val segments = ChannelDrawerModel.buildFixedTwoSegments(
            categories = categories,
            selectedCategoryId = selectedCategoryId,
            currentChannelId = currentChannelId,
        )
        currentDrawerSegments = segments
        val activeIndex = segments.indexOfFirst { it.selected }.coerceAtLeast(0)
        selectedCategoryId = segments.getOrNull(activeIndex)?.categoryId
        bindFixedTwoSegments(segments, activeIndex, animate = animateTabChange)

        cachedTwoTabRows = ChannelDrawerModel.buildTwoTabRowsCache(
            categories = categories,
            currentChannelId = currentChannelId,
        )
        val targetId = selectedCategoryId ?: ChannelCategoryPolicy.ID_CCTV
        val rows = cachedTwoTabRows[targetId].orEmpty()
        currentDrawerRows = rows

        val applyRows = {
            binding.chromeDrawerEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            binding.chromeDrawerList.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
            drawerAdapter.updateRows(rows)
            if (scrollToCurrent) {
                scrollDrawerToCurrentChannel()
            } else {
                val savedPos = drawerTabScrollMemory[targetId]
                val lm = binding.chromeDrawerList.layoutManager as? LinearLayoutManager
                if (savedPos != null && savedPos in rows.indices) {
                    lm?.scrollToPositionWithOffset(savedPos, 0)
                } else {
                    scrollDrawerToCurrentChannel()
                }
            }
            binding.chromeDrawerList.post { updateDrawerFades() }
        }

        val targetContentView: View = if (rows.isEmpty()) binding.chromeDrawerEmpty else binding.chromeDrawerList
        if (animateTabChange && SpringMotionHelper.animationsEnabled(binding.chromeRoot.context)) {
            binding.chromeDrawerList.animate().cancel()
            binding.chromeDrawerEmpty.animate().cancel()
            applyRows()
            targetContentView.alpha = 0.35f
            targetContentView.animate()
                .alpha(1f)
                .setDuration(135L)
                .start()
        } else {
            binding.chromeDrawerList.animate().cancel()
            binding.chromeDrawerEmpty.animate().cancel()
            binding.chromeDrawerList.alpha = 1f
            binding.chromeDrawerEmpty.alpha = 1f
            applyRows()
        }
    }

    private fun bindFixedTwoSegments(
        segments: List<ChannelDrawerSegment>,
        activeIndex: Int,
        animate: Boolean,
    ) {
        val slots = listOf(
            binding.chromeDrawerSegmentCctv to binding.chromeDrawerSegmentCctvLabel,
            binding.chromeDrawerSegmentSatellite to binding.chromeDrawerSegmentSatelliteLabel,
        )
        slots.forEachIndexed { index, (container, labelView) ->
            val seg = segments.getOrNull(index) ?: return@forEachIndexed
            labelView.text = seg.label
            labelView.typeface = if (seg.selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            container.isEnabled = seg.enabled
            container.isClickable = seg.enabled
            container.isFocusable = seg.enabled
            container.isSelected = seg.selected
            container.contentDescription = seg.label
        }
        animateDrawerSegmentIndicator(activeIndex, animate)
    }

    private fun animateDrawerSegmentIndicator(targetIndex: Int, animate: Boolean) {
        val ctx = binding.chromeRoot.context
        val targetFraction = targetIndex.coerceIn(0, 1).toFloat()
        val selectedColor = ContextCompat.getColor(ctx, R.color.cb_inverse_text)
        val unselectedColor = ContextCompat.getColor(ctx, R.color.cb_drawer_text_secondary)
        val evaluator = android.animation.ArgbEvaluator()

        fun applyIndicatorPosition(fraction: Float) {
            drawerSegmentIndicatorFraction = fraction
            val innerWidth = (binding.chromeDrawerSegments.width -
                binding.chromeDrawerSegments.paddingStart -
                binding.chromeDrawerSegments.paddingEnd).coerceAtLeast(0)
            if (innerWidth > 0) {
                val slotWidth = innerWidth / 2
                val lp = binding.chromeDrawerSegmentIndicator.layoutParams
                if (lp.width != slotWidth) {
                    lp.width = slotWidth
                    binding.chromeDrawerSegmentIndicator.layoutParams = lp
                }
                binding.chromeDrawerSegmentIndicator.translationX = slotWidth * fraction
            }
            val cctvColor = evaluator.evaluate(fraction, selectedColor, unselectedColor) as Int
            val mangoColor = evaluator.evaluate(fraction, unselectedColor, selectedColor) as Int
            binding.chromeDrawerSegmentCctvLabel.setTextColor(cctvColor)
            binding.chromeDrawerSegmentSatelliteLabel.setTextColor(mangoColor)
        }

        drawerSegmentAnimator?.cancel()
        if (binding.chromeDrawerSegments.width <= 0) {
            binding.chromeDrawerSegments.post { applyIndicatorPosition(targetFraction) }
            return
        }
        if (!animate || !SpringMotionHelper.animationsEnabled(ctx)) {
            applyIndicatorPosition(targetFraction)
            return
        }
        val startFraction = drawerSegmentIndicatorFraction
        drawerSegmentAnimator = android.animation.ValueAnimator.ofFloat(startFraction, targetFraction).apply {
            duration = 180L
            interpolator = androidx.interpolator.view.animation.FastOutSlowInInterpolator()
            addUpdateListener { anim ->
                applyIndicatorPosition(anim.animatedValue as Float)
            }
            start()
        }
    }

    /** 幂等计算悬浮换台侧边栏外边距与横竖屏自适应宽度，严禁基于上次 margin 累加。 */
    private fun updateFloatingDrawerLayout() {
        val lp = binding.chromeDrawerPanel.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val res = binding.chromeRoot.resources
        val floatMarginPx = res.getDimensionPixelSize(R.dimen.cb_drawer_float_margin)
        val margins = MobilePlayerChromeHudPolicy.resolveFloatingDrawerInsets(
            systemBarsTop = stableSysTopPx,
            systemBarsRight = stableSysRightPx,
            systemBarsBottom = stableSysBottomPx,
            cutoutTop = cutoutTopPx,
            cutoutRight = cutoutRightPx,
            cutoutBottom = cutoutBottomPx,
            gestureBottom = gestureBottomPx,
            floatMarginPx = floatMarginPx,
        )
        floatingDrawerMarginEndPx = margins.endMargin

        val viewportWidthPx = binding.chromeRoot.width.takeIf { it > 0 }
            ?: res.displayMetrics.widthPixels
        val viewportHeightPx = binding.chromeRoot.height.takeIf { it > 0 }
            ?: res.displayMetrics.heightPixels
        val isLandscape = viewportWidthPx >= viewportHeightPx
        val widthPx = MobilePlayerChromeHudPolicy.resolveFloatingDrawerWidthPx(
            viewportWidthPx = viewportWidthPx,
            safeLeftPx = maxOf(safeLeftPx, cutoutLeftPx),
            safeRightPx = maxOf(stableSysRightPx, cutoutRightPx),
            floatMarginPx = floatMarginPx,
            minLandscapePx = res.getDimensionPixelSize(R.dimen.cb_drawer_panel_min_width),
            maxLandscapePx = res.getDimensionPixelSize(R.dimen.cb_drawer_panel_max_width),
            maxPortraitPx = res.getDimensionPixelSize(R.dimen.cb_drawer_panel_portrait_max_width),
            isLandscape = isLandscape,
        )
        var changed = false
        if (widthPx > 0 && lp.width != widthPx) {
            lp.width = widthPx
            changed = true
        }
        if (lp.topMargin != margins.topMargin) {
            lp.topMargin = margins.topMargin
            changed = true
        }
        if (lp.marginEnd != margins.endMargin) {
            lp.marginEnd = margins.endMargin
            changed = true
        }
        if (lp.bottomMargin != margins.bottomMargin) {
            lp.bottomMargin = margins.bottomMargin
            changed = true
        }
        if (changed) {
            binding.chromeDrawerPanel.layoutParams = lp
        }
    }

    private fun channelDrawerSlideOffsetPx(): Float {
        val width = binding.chromeDrawerPanel.width.takeIf { it > 0 }
            ?: binding.chromeDrawerPanel.layoutParams?.width?.takeIf { it > 0 }
            ?: binding.chromeRoot.resources.getDimensionPixelSize(R.dimen.cb_drawer_panel_min_width)
        return (width + floatingDrawerMarginEndPx).toFloat()
    }

    private fun epgDrawerSlideOffsetPx(): Float {
        val width = binding.chromeEpgDrawerPanel.width.takeIf { it > 0 }
            ?: binding.chromeRoot.resources.getDimensionPixelSize(R.dimen.cb_epg_drawer_panel_width)
        return width.toFloat()
    }

    // ---------------- 动效（淡出结束必置 View.GONE） ----------------

    private fun setViewVisible(view: View, visible: Boolean, animate: Boolean) {
        if (visible) {
            if (animate) {
                fadeInView(view, MobilePlayerChromePolicy.CHROME_FADE_MS)
            } else {
                view.animate().cancel()
                view.alpha = 1f
                view.visibility = View.VISIBLE
            }
        } else {
            if (view === binding.chromeVodSeekPanel) abortVodSeeking()
            if (animate) {
                fadeOutToGone(view, MobilePlayerChromePolicy.CHROME_FADE_MS)
            } else {
                view.animate().cancel()
                view.alpha = 1f
                view.visibility = View.GONE
            }
        }
    }

    private fun fadeInView(view: View, durationMs: Long) {
        view.animate().cancel()
        if (view.visibility != View.VISIBLE) {
            view.alpha = 0f
            view.visibility = View.VISIBLE
        }
        view.animate()
            .alpha(1f)
            .setDuration(durationMs)
            .withEndAction(null)
            .start()
    }

    private fun fadeOutToGone(view: View, durationMs: Long) {
        if (view.visibility != View.VISIBLE) return
        if (view === binding.chromeVodSeekPanel) abortVodSeeking()
        view.animate().cancel()
        view.animate()
            .alpha(0f)
            .setDuration(durationMs)
            .withEndAction {
                if (view === binding.chromeVodSeekPanel) abortVodSeeking()
                view.visibility = View.GONE
                view.alpha = 1f
            }
            .start()
    }

    private fun setupPillTouchTargets() {
        val pillViews = listOf(
            binding.chromeWebControls,
            binding.chromeChannels,
            binding.chromeVodEpisodes,
            binding.chromeAdMute,
            binding.chromeInfo,
            binding.chromeEnhance,
            binding.chromeAspect,
            binding.chromeVodMode,
            binding.chromeMoreBtn,
            binding.chromeEpgNextBtn,
            binding.chromeErrorRetry,
            binding.chromeErrorChannels,
        )
        val byParent = pillViews.groupBy { it.parent as? ViewGroup }
        for ((parent, children) in byParent) {
            if (parent == null) continue
            val composite = CompositeTouchDelegate(parent)
            parent.touchDelegate = composite
            val updateDelegates = {
                val minSizePx = (MIN_TOUCH_TARGET_DP * parent.resources.displayMetrics.density).toInt()
                val active = buildList {
                    for (child in children) {
                        if (child.visibility != View.VISIBLE || child.width == 0 || child.height == 0) {
                            continue
                        }
                        val hitRect = Rect()
                        child.getHitRect(hitRect)
                        val extraY = ((minSizePx - hitRect.height()).coerceAtLeast(0) + 1) / 2
                        val extraX = ((minSizePx - hitRect.width()).coerceAtLeast(0) + 1) / 2
                        hitRect.inset(-extraX, -extraY)
                        add(TouchDelegate(hitRect, child))
                    }
                }
                composite.setDelegates(active)
            }
            parent.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                updateDelegates()
            }
            parent.post(updateDelegates)
        }
    }

    private class CompositeTouchDelegate(host: View) : TouchDelegate(Rect(), host) {
        private val delegates = mutableListOf<TouchDelegate>()
        private var activeDelegate: TouchDelegate? = null

        fun setDelegates(newDelegates: List<TouchDelegate>) {
            delegates.clear()
            delegates.addAll(newDelegates)
            activeDelegate = null
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            return when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activeDelegate = null
                    for (delegate in delegates) {
                        if (delegate.onTouchEvent(event)) {
                            activeDelegate = delegate
                            return true
                        }
                    }
                    false
                }
                MotionEvent.ACTION_MOVE -> activeDelegate?.onTouchEvent(event) ?: false
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val handled = activeDelegate?.onTouchEvent(event) ?: false
                    activeDelegate = null
                    handled
                }
                else -> activeDelegate?.onTouchEvent(event) ?: false
            }
        }
    }

    fun release() {
        abortVodSeeking()
        handler.removeCallbacksAndMessages(null)
        lockShakeAnimator?.cancel()
        lockShakeAnimator = null
        binding.chromeLock.translationX = 0f
        binding.chromeTopBar.animate().cancel()
        binding.chromeBottomBar.animate().cancel()
        binding.chromeLock.animate().cancel()
        binding.chromeHud.animate().cancel()
        binding.chromeDrawerScrim.animate().cancel()
        binding.chromeDrawerPanel.animate().cancel()
        binding.chromeEpgDrawerScrim.animate().cancel()
        binding.chromeEpgDrawerPanel.animate().cancel()
        binding.chromeEpgPanel.animate().cancel()
        binding.chromeMorePanel.animate().cancel()
        binding.chromeMoreScrim.animate().cancel()
        binding.chromeVodSeekPanel.animate().cancel()
        binding.chromeTopScrim.animate().cancel()
        binding.chromeBottomScrim.animate().cancel()
        binding.chromeSpeedCapsule.animate().cancel()
    }

    companion object {
        private const val VOD_DISABLED_ICON_ALPHA = 0.35f
        private const val MIN_TOUCH_TARGET_DP = 48
        private const val MINIMAL_SEEK_RAIL_HIDE_DELAY_MS = 400L
        private const val DRAWER_STABLE_BOTTOM_MARGIN_DP = 8
        private const val MORE_PANEL_GAP_DP = 10
        private const val BOTTOM_BAR_FALLBACK_DP = 64
        private const val HUD_CONTROL_SIZE_DP = 48
        private const val MORE_BUTTON_GAP_DP = 6
        private const val VIDEO_INFO_TOP_MARGIN_DP = 64
        private const val VIDEO_INFO_TITLE_GAP_DP = 10
        private const val SPEED_CAPSULE_TOP_MARGIN_DP = 24
    }
}
