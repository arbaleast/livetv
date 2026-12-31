package com.livetv.android.ui.tv

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnNextLayout
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.R
import com.livetv.android.databinding.ViewTvEpgCardBinding
import com.livetv.android.data.cctv.CctvEpgRepository
import com.livetv.android.domain.epg.CctvEpgProgram
import com.livetv.android.domain.epg.CctvEpgResolution
import com.livetv.android.domain.epg.CctvEpgSchedule
import com.livetv.android.domain.epg.CctvEpgTime
import com.livetv.android.domain.model.Channel
import com.livetv.android.domain.model.ChannelCategory
import com.livetv.android.player.PlaybackError
import com.livetv.android.player.PlaybackState
import com.livetv.android.player.PlayerAction
import com.livetv.android.ui.shared.ChannelDrawerModel
import com.livetv.android.ui.shared.ChannelDrawerFocusPolicy
import com.livetv.android.ui.shared.ChannelDrawerRow
import com.livetv.android.ui.shared.PlayerTransitionAndPipPolicy
import com.livetv.android.ui.player.NativePlayerHostActivity
import com.livetv.android.ui.shared.playerloading.PlayerLoadingRequest
import com.livetv.android.ui.shared.playerloading.PlayerLoadingState
import com.livetv.android.util.PlayerKeyPolicy
import com.livetv.android.util.TvChannelRouteAction
import com.livetv.android.util.TvChannelRoutePolicy
import com.livetv.android.util.TvEpgGuidePolicy
import com.livetv.android.util.TvZapDebouncePolicy
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant

/**
 * Android TV 端原生播放页。
 *
 * 只承接 TV 专属部分：遥控器按键表、控制器显隐、左上角频道名、右侧频道抽屉、TV 错误提示；
 * 其余（频道解析、切台序列、播放器生命周期、跨引擎切台）全部继承自
 * [NativePlayerHostActivity]。
 */
@androidx.annotation.OptIn(UnstableApi::class)
class TvPlayerActivity : NativePlayerHostActivity() {

    companion object {
        /** TV 端左上角频道名自动隐藏的延迟（毫秒）。 */
        const val CHANNEL_NAME_AUTO_HIDE_DELAY_MS = 4_000L

        /** TV 端频道抽屉滑入滑出时长（毫秒）。 */
        private const val DRAWER_ANIM_MS = 220L

        /** 抽屉内容底部稳定安全边距（dp）：固定值，不随瞬时系统栏出现而抖动。 */
        private const val DRAWER_STABLE_BOTTOM_MARGIN_DP = 8

        /** 切台 OSD 的最长驻留时间：即使起播回调没来，也不能把提示条一直挂在画面上。 */
        private const val ZAP_OSD_MAX_LINGER_MS = 2_500L

    }

    /** 当前抽屉展示的行数据，供旋转后重新居中定位当前频道。 */
    private var currentDrawerRows: List<ChannelDrawerRow> = emptyList()

    /** TV 端左上角频道名自动隐藏回调。 */
    private val hideChannelNameRunnable = Runnable {
        if (!isControllerOpenedByUser) {
            binding.channelName.visibility = View.GONE
        }
    }

    /**
     * 切台防抖：连按上下键只推进"待切目标"，停顿 300ms 才真正切台。
     *
     * 必须自己算目标下标再 `locate`，不能调 `navigator.next()`——后者会立刻改写
     * `currentIndex` 并触发真实切台，等于每按一次都重建一次解码会话。
     */
    private val zapHandler = Handler(Looper.getMainLooper())
    private var pendingZapIndex = -1
    private var pendingZapGeneration = 0L

    private val zapCommitRunnable = Runnable { commitPendingZap() }

    private val zapOsdHideRunnable = Runnable { hideZapOsd() }

    // ---------------- 电视端完整 EPG 覆层（仅电视端，手机端不加载） ----------------

    /**
     * 视觉上存在隐藏 / 切台紧凑提示 / 完整展开三种呈现；生产按键状态机 `epgOverlayState`
     * 仅在 `HIDDEN` 与 `EXPANDED` 间切换，`COMPACT` 仅保留用于按键策略兼容与单测覆盖。
     * 仅电视端使用，切台或离页一律复位 HIDDEN。
     */
    private var epgOverlayState = PlayerKeyPolicy.EpgOverlayState.HIDDEN

    /** 展开态的连续节目窗口，进入展开时从仓储快照+窗口函数计算一次。 */
    private var epgGuideWindow: List<CctvEpgProgram> = emptyList()

    /** 展开态当前聚焦的后续卡片下标；只有当前档时为空态，值为 -1。 */
    private var epgGuideFocusIndex = 0

    /** 当前展示的 EPG 频道 id（切台时更新；空或跳过时为 null）。 */
    private var epgGuideChannelId: String? = null

    /** 展开态每秒对齐系统时钟刷新进度的回调。 */
    private val epgClockRunnable = Runnable { refreshEpgGuideClock() }
    private val hideEpgBarRunnable = Runnable {
        if (!isFinishing && !isDestroyed) {
            binding.tvEpgBar.visibility = View.GONE
            binding.tvEpgProgram.visibility = View.GONE
            binding.tvEpgNext.visibility = View.GONE
            // 自动超时隐藏紧凑条：两视图都不可见时归位 HIDDEN，
            // 避免残留覆层态把正常播放态的第一次返回键吞成「收起覆层」。
            reconcileEpgOverlayState()
        }
    }

    /** 卡片项视图复用引用，避免每次焦点移动都重新 inflate。 */
    private val epgGuideCardViews = mutableListOf<View>()

    /**
     * 抽屉内容的原始 padding：首次分发 insets 时捕获（此时尚未被改写），
     * 后续每次分发都基于这份基线重新叠加，避免安全区反复累加。
     */
    private var drawerBasePaddings: IntArray? = null

    // ---------------- 宿主钩子 ----------------

    override fun applyInitialOrientation(intent: Intent?) {
        // TV 端恒定锁横屏，忽略手机端透传的方向参数
        requestedOrientation = PlayerTransitionAndPipPolicy.resolveInitialOrientation(
            isTvDevice = true,
            preferredOrientation = null,
        )
    }

    override fun onContentViewReady() {
        applyOverscanMargins()
        binding.tvErrorRetry.setOnClickListener { handlePlayerAction(PlayerAction.Reload) }
        binding.tvErrorChannels.setOnClickListener {
            if (!isDrawerOpen) openDrawer()
        }
    }

    /**
     * Overscan 安全区：老电视/机顶盒普遍裁边 2.5%~5%。
     *
     * 由于 `activity_player.xml` 由双端共享，这里只在 TV 运行时把边距加到 TV 专属控件上，
     * 手机端布局的实际留白保持不变。
     */
    private fun applyOverscanMargins() {
        val overH = resources.getDimensionPixelSize(R.dimen.tv_overscan_horizontal)
        val overV = resources.getDimensionPixelSize(R.dimen.tv_overscan_vertical)
        listOf(binding.channelName, binding.tvAdMuteBadge).forEach { view ->
            val lp = view.layoutParams as? android.view.ViewGroup.MarginLayoutParams ?: return@forEach
            lp.marginStart = overH
            lp.topMargin = overV
            if (view === binding.tvAdMuteBadge) lp.marginEnd = overH
            view.layoutParams = lp
        }
        binding.statusContainer.layoutParams?.let { lp ->
            (lp as? android.view.ViewGroup.MarginLayoutParams)?.let {
                it.marginStart = overH
                it.marginEnd = overH
                binding.statusContainer.layoutParams = it
            }
        }
    }

    override fun applyWindowInsets(windowInsets: WindowInsetsCompat) {
        // TV 端抽屉安全区必须落在这个内部容器上：直接给 channelDrawer 加 padding 会让
        // drawer_left_edge 竖线跟着内缩，出现上下悬空的断层
        val base = drawerBasePaddings ?: intArrayOf(
            binding.drawerContent.paddingLeft,
            binding.drawerContent.paddingTop,
            binding.drawerContent.paddingRight,
            binding.drawerContent.paddingBottom,
        ).also { drawerBasePaddings = it }

        val density = resources.displayMetrics.density
        val stableDrawerBottom = (DRAWER_STABLE_BOTTOM_MARGIN_DP * density).toInt()
        val overH = resources.getDimensionPixelSize(R.dimen.tv_overscan_horizontal)
        val overV = resources.getDimensionPixelSize(R.dimen.tv_overscan_vertical)

        // 只跟随 displayCutout：沉浸式下 systemBars 会随"临时呼出"瞬时出现，
        // 若跟着 systemBars 改 padding，顶栏/底栏/抽屉会在手势边缘滑出时反复跳动
        val cutout = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout())
        binding.drawerContent.setPadding(
            base[0] + maxOf(cutout.left, overH),
            base[1] + cutout.top + overV,
            base[2] + maxOf(cutout.right, overH),
            base[3] + maxOf(cutout.bottom, stableDrawerBottom) + overV,
        )
    }

    override fun onStop() {
        cancelPendingZap()
        super.onStop()
    }

    override fun onDestroy() {
        cancelPendingZap()
        super.onDestroy()
    }

    override fun onChannelRendered(channel: Channel) {
        hideZapOsd()
        showTvChannelName(autoHide = true)
        bindPersistentEpgInfo(channel)
    }

    /**
     * EPG 常驻信息条：切台 OSD 退场后仍在播放界面显示「正在播 / 接下来播」文案。
     * 与切台 OSD 数据同源（都读 Phase 1 快照）、世代同源（[pendingZapGeneration]），
     * 但生命周期不同：OSD 随切台隐藏，本条持续到下一次切台或频道无数据。
     * 间隙期与失败只隐藏，不弹提示、不阻塞切台。
     */
    private fun bindPersistentEpgInfo(channel: Channel) {
        hidePersistentEpgBar()
        val epgId = channel.epgId.trim()
        if (epgId.isEmpty() || epgId == CctvEpgRepository.SKIP_EPG_ID) return
        val repository = app.cctvEpgRepository
        val generation = pendingZapGeneration

        fun bind(resolution: CctvEpgResolution) {
            if (isFinishing || isDestroyed) return
            if (generation != pendingZapGeneration) return
            val playing = resolution as? CctvEpgResolution.Playing ?: return
            val nowTitle = playing.program.title.trim()
            // 无正在播（跨夜空档）整块隐藏，不把下一档提升为正在播
            if (nowTitle.isEmpty()) return
            val nextTitle = playing.next?.title?.trim()
            binding.tvEpgProgram.text = getString(R.string.tv_zap_osd_now_playing, nowTitle)
            binding.tvEpgProgram.visibility = View.VISIBLE
            if (nextTitle.isNullOrEmpty()) {
                // 有正在播但无下一档：只隐藏下一档那一行
                binding.tvEpgNext.visibility = View.GONE
            } else {
                binding.tvEpgNext.text = getString(R.string.tv_zap_osd_next_program, nextTitle)
                binding.tvEpgNext.visibility = View.VISIBLE
            }
            binding.tvEpgBar.visibility = View.VISIBLE
            epgGuideChannelId = epgId
            // 切台轻提示 4 秒后自动收起，不永久遮挡屏幕、也不劫持左键与确认键。
            zapHandler.removeCallbacks(hideEpgBarRunnable)
            zapHandler.postDelayed(hideEpgBarRunnable, CHANNEL_NAME_AUTO_HIDE_DELAY_MS)
        }

        bind(repository.resolveNow(epgId))
        repository.refreshAsync(epgId) { resolution ->
            zapHandler.post { bind(resolution) }
        }
    }

    private fun hidePersistentEpgBar() {
        zapHandler.removeCallbacks(hideEpgBarRunnable)
        if (!isFinishing && !isDestroyed) {
            binding.tvEpgBar.visibility = View.GONE
            binding.tvEpgProgram.visibility = View.GONE
            binding.tvEpgNext.visibility = View.GONE
        }
        resetEpgOverlay()
    }

    // ---------------- 完整 EPG 覆层：状态机与视图（仅电视端） ----------------

    /**
     * 任一「隐藏紧凑条 / 收起覆层」路径执行后调用：只要紧凑条与展开面板都不再可见，
     * 就把状态归位到 HIDDEN。统一走策略层纯函数，杜绝某条分支遗漏归位导致残留态
     * 误吞正常播放态的第一次返回键。
     */
    private fun reconcileEpgOverlayState() {
        epgOverlayState = PlayerKeyPolicy.epgStateAfterOverlayHidden(
            current = epgOverlayState,
            epgBarVisible = binding.tvEpgBar.visibility == View.VISIBLE,
            guideVisible = binding.tvEpgGuide.visibility == View.VISIBLE,
        )
    }

    /** 切台 / 离页时把覆层整体复位到纯播放态，清掉窗口、焦点、时钟与卡片。 */
    private fun resetEpgOverlay() {
        epgOverlayState = PlayerKeyPolicy.EpgOverlayState.HIDDEN
        epgGuideChannelId = null
        epgGuideWindow = emptyList()
        epgGuideFocusIndex = 0
        zapHandler.removeCallbacks(epgClockRunnable)
        epgGuideCardViews.clear()
        cancelEpgGuideAnimation()
        if (!isFinishing && !isDestroyed) {
            binding.tvEpgScrim.visibility = View.GONE
            binding.tvEpgGuide.visibility = View.GONE
            binding.tvEpgGuideCards.removeAllViews()
            binding.tvEpgGuideCardsScroll.visibility = View.VISIBLE
            binding.tvEpgGuideEmpty.visibility = View.GONE
        }
    }

    /** 立即取消覆层动画并复位变换，保证切台 / 展开重入时从干净状态开始。 */
    private fun cancelEpgGuideAnimation() {
        binding.tvEpgGuide.animate().cancel()
        binding.tvEpgScrim.animate().cancel()
        binding.tvEpgGuide.alpha = 1f
        binding.tvEpgGuide.translationY = 0f
        binding.tvEpgScrim.alpha = 1f
    }

    /** 展开入场：220ms 淡入 + 轻微上移；只动画面板与遮罩，不设焦点、不参与父容器测量。 */
    private fun animateEpgGuideIn() {
        cancelEpgGuideAnimation()
        val shift = 16f * resources.displayMetrics.density
        binding.tvEpgGuide.alpha = 0f
        binding.tvEpgGuide.translationY = shift
        binding.tvEpgScrim.alpha = 0f
        binding.tvEpgGuide.animate().alpha(1f).translationY(0f)
            .setDuration(TvEpgGuidePolicy.PANEL_ANIM_MS).start()
        binding.tvEpgScrim.animate().alpha(1f)
            .setDuration(TvEpgGuidePolicy.PANEL_ANIM_MS).start()
    }

    /** 收起出场：220ms 淡出 + 轻微下移，动画结束再 GONE；状态机已先行切换，按键零阻塞。 */
    private fun animateEpgGuideOut() {
        cancelEpgGuideAnimation()
        val shift = 16f * resources.displayMetrics.density
        binding.tvEpgGuide.animate().alpha(0f).translationY(shift)
            .setDuration(TvEpgGuidePolicy.PANEL_ANIM_MS)
            .withEndAction {
                if (!isFinishing && !isDestroyed) {
                    binding.tvEpgGuide.visibility = View.GONE
                    binding.tvEpgScrim.visibility = View.GONE
                }
                cancelEpgGuideAnimation()
            }.start()
        binding.tvEpgScrim.animate().alpha(0f)
            .setDuration(TvEpgGuidePolicy.PANEL_ANIM_MS).start()
    }

    /**
     * 按右键呼出完整节目流：头部展示当前档与进度，横向卡片只展示后续档；
     * 与 resolveNow 共用排序与跨夜判定。无数据则不弹空面板，只有当前档时展示空态。
     */
    private fun expandEpgGuide() {
        if (epgOverlayState == PlayerKeyPolicy.EpgOverlayState.EXPANDED) return
        val epgId = epgGuideChannelId ?: currentChannel?.epgId?.trim()
        if (epgId.isNullOrEmpty() || epgId == CctvEpgRepository.SKIP_EPG_ID) return
        val now = Instant.now()
        val window = CctvEpgSchedule.windowFromNow(
            app.cctvEpgRepository.currentPrograms(epgId),
            now,
            TvEpgGuidePolicy.MAX_EPG_GUIDE_CARDS,
        )
        if (window.isEmpty()) return

        zapHandler.removeCallbacks(hideEpgBarRunnable)
        epgGuideWindow = window
        val upcoming = TvEpgGuidePolicy.upcomingPrograms(window)
        epgGuideFocusIndex = TvEpgGuidePolicy.initialFocusIndex(window)
        epgOverlayState = PlayerKeyPolicy.EpgOverlayState.EXPANDED
        renderEpgGuideHeader(window[0], now)
        renderEpgGuideCards(upcoming)
        binding.tvEpgGuideHint.text = getString(
            if (upcoming.isEmpty()) R.string.tv_epg_guide_hint_empty
            else R.string.tv_epg_guide_hint_expanded,
        )
        if (!isFinishing && !isDestroyed) {
            binding.tvEpgBar.visibility = View.GONE
            binding.tvEpgScrim.visibility = View.VISIBLE
            binding.tvEpgGuide.visibility = View.VISIBLE
            animateEpgGuideIn()
        }
        refreshEpgGuideClock()
    }

    /** 展开态确认键 / 返回键：直接收起面板回纯播放态。 */
    private fun collapseEpgGuide() {
        if (epgOverlayState != PlayerKeyPolicy.EpgOverlayState.EXPANDED) return
        epgOverlayState = PlayerKeyPolicy.EpgOverlayState.HIDDEN
        zapHandler.removeCallbacks(epgClockRunnable)
        if (!isFinishing && !isDestroyed) {
            animateEpgGuideOut()
        }
    }

    /** 紧凑态返回键：整块收起覆层，回纯播放。 */
    private fun hideEpgOverlayToHidden() {
        hidePersistentEpgBar()
    }

    /** 展开态左右键：在后续卡片内移动焦点，重绘高亮并把选中卡片滚到可视区。 */
    private fun moveEpgGuideFocus(delta: Int) {
        if (epgOverlayState != PlayerKeyPolicy.EpgOverlayState.EXPANDED) return
        val next = TvEpgGuidePolicy.moveFocus(epgGuideFocusIndex, delta, epgGuideCardViews.size)
        if (next < 0 || next == epgGuideFocusIndex) return
        epgGuideFocusIndex = next
        epgGuideCardViews.forEachIndexed { index, view ->
            view.setBackgroundResource(
                if (index == epgGuideFocusIndex) R.drawable.bg_tv_epg_card_focused
                else R.drawable.bg_tv_epg_card
            )
        }
        val card = epgGuideCardViews.getOrNull(epgGuideFocusIndex)
        val scroll = binding.tvEpgGuideCardsScroll
        if (card != null) {
            val target = card.left + card.width / 2 - scroll.width / 2
            scroll.post { scroll.smoothScrollTo(target.coerceAtLeast(0), 0) }
        }
    }

    /** 覆层头部：频道角标、LIVE、系统时钟、当前节目名与时段。 */
    private fun renderEpgGuideHeader(playing: CctvEpgProgram, now: Instant) {
        val channel = currentChannel
        binding.tvEpgGuideChannel.text = channel?.name.orEmpty()
        binding.tvEpgGuideTitle.text = playing.title.trim()
        binding.tvEpgGuideRange.text = getString(
            R.string.tv_epg_guide_time_range,
            CctvEpgTime.formatClock(playing.startInstant),
            CctvEpgTime.formatClock(playing.endInstant),
        )
        binding.tvEpgGuideClock.text = CctvEpgTime.formatClock(now)
    }

    /** 展开态后续节目卡片：当前档只留在头部，空列表展示不可聚焦空态。 */
    private fun renderEpgGuideCards(cards: List<CctvEpgProgram>) {
        binding.tvEpgGuideCards.removeAllViews()
        epgGuideCardViews.clear()
        binding.tvEpgGuideCardsScroll.visibility = if (cards.isEmpty()) View.GONE else View.VISIBLE
        binding.tvEpgGuideEmpty.visibility = if (cards.isEmpty()) View.VISIBLE else View.GONE
        val density = resources.displayMetrics.density
        cards.forEachIndexed { index, program ->
            val cardBinding = ViewTvEpgCardBinding.inflate(layoutInflater, binding.tvEpgGuideCards, false)
            cardBinding.tvEpgCardTime.text = getString(
                R.string.tv_epg_guide_time_range,
                CctvEpgTime.formatClock(program.startInstant),
                CctvEpgTime.formatClock(program.endInstant),
            )
            cardBinding.tvEpgCardTitle.text = program.title.trim()
            cardBinding.tvEpgCardDuration.text = getString(
                R.string.tv_epg_guide_duration,
                program.durationSeconds / 60,
            )
            cardBinding.tvEpgCardProgress.visibility = View.GONE
            val widthPx = (TvEpgGuidePolicy.cardWidthDp(program.durationSeconds) * density).toInt()
            cardBinding.root.layoutParams = ViewGroup.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            cardBinding.root.setBackgroundResource(
                if (index == epgGuideFocusIndex) R.drawable.bg_tv_epg_card_focused
                else R.drawable.bg_tv_epg_card
            )
            binding.tvEpgGuideCards.addView(cardBinding.root)
            epgGuideCardViews.add(cardBinding.root)
        }
    }

    /** 每秒对齐系统时钟：刷新时钟文本、当前档进度条宽度与已播 / 剩余分钟。 */
    private fun refreshEpgGuideClock() {
        if (epgOverlayState != PlayerKeyPolicy.EpgOverlayState.EXPANDED) return
        val playing = epgGuideWindow.firstOrNull() ?: return
        if (isFinishing || isDestroyed) return
        val now = Instant.now()
        binding.tvEpgGuideClock.text = CctvEpgTime.formatClock(now)
        binding.tvEpgGuideProgressText.text = getString(
            R.string.tv_epg_guide_progress,
            TvEpgGuidePolicy.elapsedMinutes(playing, now),
            TvEpgGuidePolicy.remainingMinutes(playing, now),
        )
        binding.tvEpgGuideProgressFill.post {
            val trackWidth = binding.tvEpgGuideProgressFill.parent.let { parent ->
                (parent as? View)?.width ?: 0
            }
            if (trackWidth > 0 && !isFinishing && !isDestroyed) {
                val lp = binding.tvEpgGuideProgressFill.layoutParams
                lp.width = (trackWidth * TvEpgGuidePolicy.progressOf(playing, now)).toInt().coerceIn(0, trackWidth)
                binding.tvEpgGuideProgressFill.layoutParams = lp
            }
        }
        zapHandler.removeCallbacks(epgClockRunnable)
        zapHandler.postDelayed(epgClockRunnable, TvEpgGuidePolicy.EPG_GUIDE_CLOCK_INTERVAL_MS)
    }

    override fun onControllerHidden() {
        scheduleChannelNameAutoHide()
    }

    override fun onControllerShown() {
        showTvChannelName(autoHide = false)
    }

    override fun onConfigurationChangedForChrome() {
        // 旋转后抽屉仍开着：重新居中并保持焦点在抽屉内
        if (isDrawerOpen) {
            scrollDrawerToCurrentChannel()
        }
    }

    override fun onCatalogRefreshed(categories: List<ChannelCategory>) {
        if (isDrawerOpen) refreshDrawerRows()
    }

    override fun onReleaseChrome() {
        binding.root.removeCallbacks(hideChannelNameRunnable)
        zapHandler.removeCallbacksAndMessages(null)
        pendingZapIndex = -1
    }

    override fun canRotateTo(channel: Channel): Boolean =
        TvChannelRoutePolicy.decide(channel) == TvChannelRouteAction.PlayNative

    override fun onNoRotatableChannel() {
        showStatus(getString(R.string.player_no_channel))
    }

    override fun onChannelChosen(channel: Channel) {
        switchToChannel(channel)
    }

    override fun onSwitchToChannel(channel: Channel) {
        playerManager.switchChannel(channel)
        if (playerManager.playbackState !is PlaybackState.Error) {
            showChannelSwitchedHint(channel)
        }
    }

    override fun onChannelPickedFromDrawer(channel: Channel) {
        if (TvChannelRoutePolicy.decide(channel) == TvChannelRouteAction.UnsupportedCctv) {
            Toast.makeText(this, R.string.tv_cctv_unsupported, Toast.LENGTH_SHORT).show()
            return
        }
        navigator.locate(channel.id, channel.streamUrl)
        switchToChannel(channel)
        closeDrawer()
    }

    // ---------------- 遥控器按键 ----------------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if ((event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_MUTE) &&
                playerManager.isMutedByAd()
            ) {
                handlePlayerAction(PlayerAction.NotifyUserVolumeOverride)
            }
            when (
                PlayerKeyPolicy.resolveDispatchKeyDown(
                    keyCode = event.keyCode,
                    isTouchChrome = false,
                    isDrawerOpen = isDrawerOpen,
                    isControllerOpenedByUser = isControllerOpenedByUser,
                    isErrorState = playerManager.playbackState is PlaybackState.Error,
                    isScreenLocked = isScreenLocked,
                    isErrorPanelVisible = isErrorCardVisible(),
                    epgOverlayState = epgOverlayState,
                )
            ) {
                PlayerKeyPolicy.KeyAction.SWITCH_PREV_CHANNEL -> {
                    return queueZap(direction = -1)
                }

                PlayerKeyPolicy.KeyAction.SWITCH_NEXT_CHANNEL -> {
                    return queueZap(direction = 1)
                }

                PlayerKeyPolicy.KeyAction.EXPAND_EPG_GUIDE -> {
                    expandEpgGuide()
                    return true
                }

                PlayerKeyPolicy.KeyAction.COLLAPSE_EPG_GUIDE -> {
                    collapseEpgGuide()
                    return true
                }

                PlayerKeyPolicy.KeyAction.MOVE_EPG_FOCUS_PREV -> {
                    moveEpgGuideFocus(-1)
                    return true
                }

                PlayerKeyPolicy.KeyAction.MOVE_EPG_FOCUS_NEXT -> {
                    moveEpgGuideFocus(1)
                    return true
                }

                PlayerKeyPolicy.KeyAction.HIDE_EPG_GUIDE -> {
                    hideEpgOverlayToHidden()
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
            // 防抖等待期间按返回：只取消挂起的切台，不退出页面（否则用户会
            // 在"还在犹豫"的那一瞬间被踢出播放页）
            if (pendingZapIndex >= 0) {
                cancelPendingZap()
                return true
            }
            when (
                PlayerKeyPolicy.resolveBackKeyDown(
                    isTouchChrome = false,
                    isScreenLocked = isScreenLocked,
                    isDrawerOpen = isDrawerOpen,
                    isControllerVisible = isControllerOpenedByUser || binding.playerView.isControllerFullyVisible,
                    epgOverlayState = epgOverlayState,
                )
            ) {
                PlayerKeyPolicy.KeyAction.CLOSE_DRAWER -> {
                    closeDrawer()
                    return true
                }

                PlayerKeyPolicy.KeyAction.CLOSE_CONTROLLER -> {
                    isControllerOpenedByUser = false
                    binding.playerView.hideController()
                    return true
                }

                PlayerKeyPolicy.KeyAction.COLLAPSE_EPG_GUIDE -> {
                    collapseEpgGuide()
                    return true
                }

                PlayerKeyPolicy.KeyAction.HIDE_EPG_GUIDE -> {
                    hideEpgOverlayToHidden()
                    return true
                }

                else -> return super.onKeyDown(keyCode, event)
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---------------- TV 状态提示 ----------------

    override fun renderPlaybackState(state: PlaybackState) {
        when (state) {
            PlaybackState.Idle -> {
                switchHintJob?.cancel()
                universalLoadingOverlay.clear()
                hideStatus()
                hideErrorCard(restoreFocus = true)
            }

            PlaybackState.Loading -> {
                showUniversalLoading(
                    scene = PlayerLoadingState.INITIAL_LOAD,
                    primaryText = getString(R.string.player_loading, currentChannel?.name.orEmpty()),
                )
            }

            PlaybackState.Buffering -> {
                showUniversalLoading(
                    scene = PlayerLoadingState.BUFFERING,
                    primaryText = getString(R.string.player_buffering),
                    backgroundLit = true,
                )
            }

            PlaybackState.Playing -> {
                switchHintJob?.cancel()
                universalLoadingOverlay.clear()
                hideStatus()
                hideErrorCard(restoreFocus = true)
            }

            PlaybackState.Paused -> {
                switchHintJob?.cancel()
                universalLoadingOverlay.clear()
                hideStatus()
                hideErrorCard(restoreFocus = true)
            }

            is PlaybackState.Error -> {
                switchHintJob?.cancel()
                universalLoadingOverlay.clear()
                hideStatus()
                showErrorCard(state.error)
            }
        }
    }

    override fun onRetryHint(retryCount: Int, maxRetries: Int) {
        switchHintJob?.cancel()
        showUniversalLoading(
            scene = PlayerLoadingState.RECONNECTING,
            primaryText = getString(R.string.player_retrying, retryCount, maxRetries),
        )
    }

    override fun onSourceSwitchHint() {
        switchHintJob?.cancel()
        showUniversalLoading(
            scene = PlayerLoadingState.CHANNEL_SWITCH,
            primaryText = getString(R.string.player_switching_source),
        )
    }

    /** 统一加载请求入口；中央动图与瞬时文字互斥，避免双层叠加。 */
    private fun showUniversalLoading(
        scene: PlayerLoadingState,
        primaryText: String = getString(R.string.player_loading_whale),
        backgroundLit: Boolean = false,
    ) {
        hideStatus()
        universalLoadingOverlay.render(
            PlayerLoadingRequest(
                scene = scene,
                primaryText = primaryText,
                backgroundLit = backgroundLit,
            ),
        )
    }

    override fun onAdMuteBadgeChanged(mutedByAd: Boolean) {
        binding.tvAdMuteBadge.visibility =
            if (mutedByAd && !isInPictureInPictureMode) View.VISIBLE else View.GONE
    }

    // ---------------- 错误卡 ----------------

    private fun isErrorCardVisible(): Boolean =
        binding.tvErrorCard.visibility == View.VISIBLE

    /**
     * 错误卡：文案 + 「重试」/「选台」两个真实可聚焦按钮。
     *
     * 与手机端错误卡保持同一视觉语言（半透明暗底 + 细描边 + 12dp 圆角），
     * 但按钮必须能被遥控器方向键走到——因此错误卡可见期间，`PlayerKeyPolicy`
     * 会把方向键/确认键全部透传给焦点系统。
     */
    private fun showErrorCard(error: PlaybackError) {
        cancelPendingZap()
        hideZapOsd()
        // 错误卡是全屏态：收起所有 EPG 覆层视图并归位 HIDDEN，
        // 否则残留 COMPACT / EXPANDED 会在错误态误吞返回键。
        hidePersistentEpgBar()
        binding.tvErrorMessage.text = buildErrorDescription(error)
        binding.tvErrorHint.text = getString(R.string.player_error_card_hint)
        binding.tvErrorCard.visibility = View.VISIBLE
        // 默认焦点落在「重试」：最常见的动作是再试一次，而不是换台
        binding.tvErrorRetry.post {
            if (isErrorCardVisible() && !isDrawerOpen) binding.tvErrorRetry.requestFocus()
        }
    }

    private fun hideErrorCard(restoreFocus: Boolean) {
        val wasVisible = isErrorCardVisible()
        binding.tvErrorCard.visibility = View.GONE
        if (restoreFocus && wasVisible && !isDrawerOpen) {
            // 错误清除后把焦点还给播放器，否则方向键会滞留在已隐藏的按钮上
            binding.playerView.requestFocus()
        }
    }

    // ---------------- 切台防抖 ----------------

    /**
     * 上下键切台入口：只推进待切目标并刷新 OSD，300ms 无新按键才真正切台。
     *
     * @return false 表示本次按键不该被吞掉（抽屉打开 / 错误卡可见），交给焦点系统。
     */
    private fun queueZap(direction: Int): Boolean {
        if (isDrawerOpen || isErrorCardVisible() || isScreenLocked) return false

        val channels = navigator.channels
        val anchor = if (pendingZapIndex >= 0) pendingZapIndex else navigator.currentIndex
        val target = TvZapDebouncePolicy.resolveTargetIndex(
            anchorIndex = anchor,
            direction = direction,
            size = channels.size,
            isPlayable = { index -> canRotateTo(channels[index]) },
        )
        if (target == null) {
            if (channels.isEmpty()) return false
            onNoRotatableChannel()
            return true
        }

        pendingZapIndex = target
        pendingZapGeneration += 1
        showZapOsd(channels[target])

        zapHandler.removeCallbacks(zapCommitRunnable)
        zapHandler.postDelayed(zapCommitRunnable, TvZapDebouncePolicy.DEBOUNCE_MS)
        return true
    }

    private fun commitPendingZap() {
        val index = pendingZapIndex
        pendingZapIndex = -1
        if (index < 0) return
        val channel = navigator.channels.getOrNull(index) ?: return
        if (!canRotateTo(channel)) {
            hideZapOsd()
            return
        }
        if (TvChannelRoutePolicy.decide(channel) == TvChannelRouteAction.UnsupportedCctv) {
            hideZapOsd()
            onNoRotatableChannel()
            return
        }
        // locate 会同步 navigator.currentIndex，保证宿主侧"下一个频道"的起点正确
        navigator.locate(channel.id, channel.streamUrl)
        switchToChannel(channel)
        // 起播回调正常会隐藏 OSD；这里再兜一层，避免卡在"切换中"时 OSD 常驻
        zapHandler.removeCallbacks(zapOsdHideRunnable)
        zapHandler.postDelayed(zapOsdHideRunnable, ZAP_OSD_MAX_LINGER_MS)
    }

    private fun cancelPendingZap() {
        zapHandler.removeCallbacks(zapCommitRunnable)
        zapHandler.removeCallbacks(zapOsdHideRunnable)
        pendingZapIndex = -1
        hideZapOsd()
    }

    private fun showZapOsd(channel: Channel) {
        zapHandler.removeCallbacks(zapOsdHideRunnable)
        hidePersistentEpgBar()
        val total = navigator.channels.size
        val position = navigator.channels.indexOfFirst { it.id == channel.id } + 1
        val category = categories.firstOrNull { cat -> cat.channels.any { it.id == channel.id } }?.name
        binding.tvZapOsdName.text = channel.name
        binding.tvZapOsdMeta.text = if (category.isNullOrBlank()) {
            getString(R.string.tv_zap_osd_meta_no_category, position, total)
        } else {
            getString(R.string.tv_zap_osd_meta, position, total, category)
        }
        binding.tvZapOsd.visibility = View.VISIBLE
        bindZapProgramInfo(channel)
    }

    /**
     * 切台 OSD 的轻量节目位（Phase 1）：只对有 EPG 源的 CCTV 频道生效，只显示
     * 「正在播 / 接下来播」文案，不含时间轴、进度条与详情（那些属 Phase 2）。
     *
     * 复用 [pendingZapGeneration] 做世代校验：每次切台它都会递增，旧台异步回包
     * 据此丢弃，避免上一频道文案闪回；同步读缓存命中即显示，未命中后台抓取，
     * 失败与未命中都只隐藏节目位、不阻塞切台。间隙期（跨夜空档）整块隐藏，
     * 有正在播但无下一档时只隐藏下一档那一行。
     */
    private fun bindZapProgramInfo(channel: Channel) {
        // 先隐藏两位，避免快速连按时残留上一台节目文案
        binding.tvZapOsdProgram.visibility = View.GONE
        binding.tvZapOsdNext.visibility = View.GONE

        val epgId = channel.epgId.trim()
        if (epgId.isEmpty() || epgId == CctvEpgRepository.SKIP_EPG_ID) return
        val repository = app.cctvEpgRepository
        val generation = pendingZapGeneration

        fun bind(resolution: CctvEpgResolution) {
            if (isFinishing || isDestroyed) return
            if (generation != pendingZapGeneration) return
            val playing = resolution as? CctvEpgResolution.Playing
            if (playing == null) {
                // Gap / Empty：整块隐藏，不单独显示下一档
                binding.tvZapOsdProgram.visibility = View.GONE
                binding.tvZapOsdNext.visibility = View.GONE
                return
            }
            val nowTitle = playing.program.title.trim()
            if (nowTitle.isEmpty()) {
                binding.tvZapOsdProgram.visibility = View.GONE
            } else {
                binding.tvZapOsdProgram.text = getString(R.string.tv_zap_osd_now_playing, nowTitle)
                binding.tvZapOsdProgram.visibility = View.VISIBLE
            }
            val nextTitle = playing.next?.title?.trim()
            if (nextTitle.isNullOrEmpty()) {
                // 有正在播但无下一档：只隐藏下一档那一行
                binding.tvZapOsdNext.visibility = View.GONE
            } else {
                binding.tvZapOsdNext.text = getString(R.string.tv_zap_osd_next_program, nextTitle)
                binding.tvZapOsdNext.visibility = View.VISIBLE
            }
        }

        // 同步读缓存：命中即显示，未命中也先按隐藏态落一次，避免残留上一台
        bind(repository.resolveNow(epgId))
        // 未命中后台抓取，回主线程绑定；命中或失败都不阻塞切台
        repository.refreshAsync(epgId) { resolution ->
            zapHandler.post { bind(resolution) }
        }
    }

    private fun hideZapOsd() {
        zapHandler.removeCallbacks(zapOsdHideRunnable)
        if (!isFinishing && !isDestroyed) {
            binding.tvZapOsd.visibility = View.GONE
            binding.tvZapOsdProgram.visibility = View.GONE
            binding.tvZapOsdNext.visibility = View.GONE
        }
    }

    private fun showChannelSwitchedHint(channel: Channel) {
        val loadingNow = playerManager.playbackState == PlaybackState.Loading ||
            playerManager.playbackState == PlaybackState.Buffering
        if (loadingNow) {
            showUniversalLoading(PlayerLoadingState.CHANNEL_SWITCH)
        } else {
            universalLoadingOverlay.clear()
            showStatus(getString(R.string.player_switched_to, channel.name))
        }

        switchHintJob?.cancel()
        switchHintJob = lifecycleScope.launch {
            delay(SWITCH_HINT_AUTO_HIDE_DELAY_MS)
            if (!isFinishing && !isDestroyed) {
                when (playerManager.playbackState) {
                    PlaybackState.Loading -> showUniversalLoading(
                        scene = PlayerLoadingState.INITIAL_LOAD,
                        primaryText = getString(R.string.player_loading, currentChannel?.name.orEmpty()),
                    )

                    PlaybackState.Buffering -> showUniversalLoading(
                        scene = PlayerLoadingState.BUFFERING,
                        primaryText = getString(R.string.player_buffering),
                        backgroundLit = true,
                    )

                    else -> {
                        universalLoadingOverlay.clear()
                        hideStatus()
                    }
                }
            }
        }
    }

    // ---------------- 左上角频道名 ----------------

    private fun showTvChannelName(autoHide: Boolean) {
        binding.root.removeCallbacks(hideChannelNameRunnable)
        if (binding.channelName.text.isNullOrBlank()) return
        binding.channelName.visibility = View.VISIBLE
        if (autoHide) {
            scheduleChannelNameAutoHide()
        }
    }

    private fun scheduleChannelNameAutoHide() {
        binding.root.removeCallbacks(hideChannelNameRunnable)
        binding.root.postDelayed(hideChannelNameRunnable, CHANNEL_NAME_AUTO_HIDE_DELAY_MS)
    }

    // ---------------- 频道抽屉 ----------------

    private fun refreshDrawerRows() {
        val restoreFocus = ChannelDrawerFocusPolicy.shouldRestoreFocus(
            drawerOpen = isDrawerOpen,
            drawerListHasFocus = binding.drawerList.hasFocus(),
        )
        val focusedChannelId = if (restoreFocus) focusedDrawerChannelId() else null
        val focusedIndex = if (restoreFocus) focusedDrawerPosition() else RecyclerView.NO_POSITION
        val focusedTop = if (restoreFocus) focusedDrawerItemTop() else null
        val rows = ChannelDrawerModel.buildRows(categories, currentChannel?.id)
        currentDrawerRows = rows
        binding.drawerEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        binding.drawerList.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
        drawerAdapter?.updateRows(rows)
        if (restoreFocus && rows.isNotEmpty()) {
            val targetIndex = ChannelDrawerFocusPolicy.resolveTargetIndex(
                rows = rows,
                focusedChannelId = focusedChannelId,
                currentChannelId = currentChannel?.id,
                previousFocusedIndex = focusedIndex,
            )
            if (targetIndex >= 0) {
                binding.drawerList.doOnNextLayout {
                    if (!isDrawerOpen || isFinishing || isDestroyed) return@doOnNextLayout
                    val list = binding.drawerList
                    val lm = list.layoutManager as? LinearLayoutManager
                    if (lm != null) {
                        lm.scrollToPositionWithOffset(targetIndex, focusedTop ?: 0)
                    } else {
                        list.scrollToPosition(targetIndex)
                    }
                    list.post { focusDrawerRow(targetIndex) }
                }
            }
        }
    }

    private fun focusedDrawerPosition(): Int {
        val list = binding.drawerList
        val focused = list.findFocus() ?: return RecyclerView.NO_POSITION
        var child: View? = focused
        while (child != null && child.parent !== list) {
            child = child.parent as? View
        }
        return child?.let { list.getChildAdapterPosition(it) } ?: RecyclerView.NO_POSITION
    }

    private fun focusedDrawerChannelId(): String? {
        val position = focusedDrawerPosition()
        if (position == RecyclerView.NO_POSITION) return null
        return (currentDrawerRows.getOrNull(position) as? ChannelDrawerRow.ChannelItem)?.channel?.id
    }

    private fun focusedDrawerItemTop(): Int? {
        val list = binding.drawerList
        val focused = list.findFocus() ?: return null
        var child: View? = focused
        while (child != null && child.parent !== list) {
            child = child.parent as? View
        }
        return child?.top
    }

    private fun focusDrawerRow(index: Int) {
        if (!isDrawerOpen || isFinishing || isDestroyed) return
        if (index !in currentDrawerRows.indices) return
        val list = binding.drawerList
        val holder = list.findViewHolderForAdapterPosition(index)
        if (holder != null) {
            holder.itemView.requestFocus()
            return
        }
        list.scrollToPosition(index)
        list.post {
            if (!isDrawerOpen || isFinishing || isDestroyed) return@post
            list.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus()
                ?: list.requestFocus()
        }
    }

    override fun openDrawer() {
        cancelPendingZap()
        // 抽屉是全屏态：收起所有 EPG 覆层视图并归位 HIDDEN，
        // 否则残留 COMPACT / EXPANDED 会在抽屉态误吞返回键或左右键。
        hidePersistentEpgBar()
        isControllerOpenedByUser = false
        binding.playerView.hideController()
        binding.channelName.visibility = View.GONE
        refreshDrawerRows()

        binding.drawerScrim.animate().cancel()
        binding.drawerScrim.alpha = 0f
        binding.drawerScrim.visibility = View.VISIBLE
        binding.drawerScrim.animate().alpha(1f).setDuration(DRAWER_ANIM_MS).start()

        binding.channelDrawer.animate().cancel()
        val slideOffset = if (binding.channelDrawer.width > 0) {
            binding.channelDrawer.width.toFloat()
        } else {
            280f * resources.displayMetrics.density
        }
        binding.channelDrawer.translationX = slideOffset
        binding.channelDrawer.visibility = View.VISIBLE
        binding.channelDrawer.animate().translationX(0f).setDuration(DRAWER_ANIM_MS).start()
        isDrawerOpen = true

        // 打开抽屉即把焦点交给抽屉当前播放项（无命中时落到首个频道项）
        scrollDrawerToCurrentChannel()
    }

    private fun scrollDrawerToCurrentChannel(requestFocus: Boolean = true) {
        val currentIndex = ChannelDrawerModel.currentRowIndex(currentDrawerRows)
        val targetIndex = if (currentIndex >= 0) {
            currentIndex
        } else {
            currentDrawerRows.indexOfFirst { it is ChannelDrawerRow.ChannelItem }
        }
        if (targetIndex >= 0) {
            binding.drawerList.post {
                val lm = binding.drawerList.layoutManager as? LinearLayoutManager
                val offset = binding.drawerList.height / 3
                lm?.scrollToPositionWithOffset(targetIndex, offset)
                    ?: binding.drawerList.scrollToPosition(targetIndex)
                if (requestFocus) {
                    binding.drawerList.post {
                        binding.drawerList.findViewHolderForAdapterPosition(targetIndex)
                            ?.itemView
                            ?.requestFocus()
                            ?: binding.drawerList.requestFocus()
                    }
                }
            }
        }
    }

    override fun closeDrawer() {
        if (!isDrawerOpen) return
        isDrawerOpen = false
        binding.drawerScrim.animate().cancel()
        binding.drawerScrim.animate()
            .alpha(0f)
            .setDuration(DRAWER_ANIM_MS)
            .withEndAction {
                binding.drawerScrim.visibility = View.GONE
                binding.drawerScrim.alpha = 1f
            }
            .start()

        binding.channelDrawer.animate().cancel()
        val slideOffset = if (binding.channelDrawer.width > 0) {
            binding.channelDrawer.width.toFloat()
        } else {
            280f * resources.displayMetrics.density
        }
        binding.channelDrawer.animate()
            .translationX(slideOffset)
            .setDuration(DRAWER_ANIM_MS)
            .withEndAction {
                binding.channelDrawer.visibility = View.GONE
                binding.channelDrawer.translationX = 0f
                binding.playerView.requestFocus()
            }
            .start()
    }
}
