package com.livetv.android.ui.tv

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import androidx.recyclerview.widget.LinearLayoutManager
import com.livetv.android.R
import com.livetv.android.domain.model.Channel
import com.livetv.android.domain.model.ChannelCategory
import com.livetv.android.player.PlaybackError
import com.livetv.android.player.PlaybackState
import com.livetv.android.player.PlayerAction
import com.livetv.android.ui.shared.ChannelDrawerModel
import com.livetv.android.ui.shared.ChannelDrawerRow
import com.livetv.android.ui.shared.PlayerTransitionAndPipPolicy
import com.livetv.android.ui.player.NativePlayerHostActivity
import com.livetv.android.util.PlayerKeyPolicy
import com.livetv.android.util.TvChannelRouteAction
import com.livetv.android.util.TvChannelRoutePolicy
import com.livetv.android.util.TvZapDebouncePolicy
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
        !TvChannelRoutePolicy.isCctvChannel(channel.id)

    override fun onNoRotatableChannel() {
        if (navigator.channels.any { TvChannelRoutePolicy.isCctvChannel(it.id) }) {
            Toast.makeText(this, R.string.tv_cctv_unsupported, Toast.LENGTH_SHORT).show()
        } else {
            showStatus(getString(R.string.player_no_channel), showProgress = false)
        }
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
                )
            ) {
                PlayerKeyPolicy.KeyAction.SWITCH_PREV_CHANNEL -> {
                    return queueZap(direction = -1)
                }

                PlayerKeyPolicy.KeyAction.SWITCH_NEXT_CHANNEL -> {
                    return queueZap(direction = 1)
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
                hideStatus()
                hideErrorCard(restoreFocus = true)
            }

            PlaybackState.Loading -> {
                showStatus(
                    message = getString(R.string.player_loading, currentChannel?.name.orEmpty()),
                    showProgress = true,
                )
            }

            PlaybackState.Buffering -> {
                showStatus(
                    message = getString(R.string.player_buffering),
                    showProgress = true,
                )
            }

            PlaybackState.Playing -> {
                switchHintJob?.cancel()
                hideStatus()
                hideErrorCard(restoreFocus = true)
            }

            PlaybackState.Paused -> {
                switchHintJob?.cancel()
                hideStatus()
                hideErrorCard(restoreFocus = true)
            }

            is PlaybackState.Error -> {
                switchHintJob?.cancel()
                hideStatus()
                showErrorCard(state.error)
            }
        }
    }

    override fun onRetryHint(retryCount: Int, maxRetries: Int) {
        switchHintJob?.cancel()
        showStatus(
            message = getString(R.string.player_retrying, retryCount, maxRetries),
            showProgress = true,
        )
    }

    override fun onSourceSwitchHint() {
        switchHintJob?.cancel()
        showStatus(
            message = getString(R.string.player_switching_source),
            showProgress = true,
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
    }

    private fun hideZapOsd() {
        zapHandler.removeCallbacks(zapOsdHideRunnable)
        if (!isFinishing && !isDestroyed) {
            binding.tvZapOsd.visibility = View.GONE
        }
    }

    private fun showChannelSwitchedHint(channel: Channel) {
        val loadingNow = playerManager.playbackState == PlaybackState.Loading ||
            playerManager.playbackState == PlaybackState.Buffering
        showStatus(
            message = getString(R.string.player_switched_to, channel.name),
            showProgress = loadingNow,
        )

        switchHintJob?.cancel()
        switchHintJob = lifecycleScope.launch {
            delay(SWITCH_HINT_AUTO_HIDE_DELAY_MS)
            if (!isFinishing && !isDestroyed) {
                when (playerManager.playbackState) {
                    PlaybackState.Loading -> showStatus(
                        message = getString(R.string.player_loading, currentChannel?.name.orEmpty()),
                        showProgress = true,
                    )

                    PlaybackState.Buffering -> showStatus(
                        message = getString(R.string.player_buffering),
                        showProgress = true,
                    )

                    else -> hideStatus()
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
        val rows = ChannelDrawerModel.buildRows(categories, currentChannel?.id)
        currentDrawerRows = rows
        binding.drawerEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        binding.drawerList.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
        drawerAdapter?.updateRows(rows)
    }

    override fun openDrawer() {
        cancelPendingZap()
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
