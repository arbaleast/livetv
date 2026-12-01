package com.livetv.android.ui.tv

import android.content.Intent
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

        // 只跟随 displayCutout：沉浸式下 systemBars 会随"临时呼出"瞬时出现，
        // 若跟着 systemBars 改 padding，顶栏/底栏/抽屉会在手势边缘滑出时反复跳动
        val cutout = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout())
        binding.drawerContent.setPadding(
            base[0],
            base[1] + cutout.top,
            base[2] + cutout.right,
            base[3] + maxOf(cutout.bottom, stableDrawerBottom),
        )
    }

    override fun onChannelRendered(channel: Channel) {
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
                binding.errorText.visibility = View.GONE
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
                binding.errorText.visibility = View.GONE
            }

            PlaybackState.Paused -> {
                switchHintJob?.cancel()
                hideStatus()
                binding.errorText.visibility = View.GONE
            }

            is PlaybackState.Error -> {
                switchHintJob?.cancel()
                hideStatus()
                binding.errorText.visibility = View.VISIBLE
                binding.errorText.text = buildErrorText(state.error)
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

    private fun buildErrorText(error: PlaybackError): String {
        val description = buildErrorDescription(error)
        val hint = getString(R.string.player_error_hint)
        return "$description\n$hint"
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
