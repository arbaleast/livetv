package com.livetv.android.ui.mobile

import com.livetv.android.player.PlayerAction
import com.livetv.android.util.VideoEnhanceMode

/**
 * 手机端共享播放器外框的能力插槽配置（纯 Kotlin，可纯 JVM 单测）。
 *
 * 通过最小化的功能开关区分 MGTV 原生引擎与 CCTV WebView 引擎，
 * 其余顶栏/锁屏/居中 HUD/抽屉/错误卡片全部共用同一套视觉与状态机。
 */
data class PlayerChromeCapabilities(
    /** 是否显示底栏播控组（上一台 / 播放暂停 / 下一台）。 */
    val showTransportControls: Boolean,
    /** 是否显示画面比例切换按钮（FIT / FILL / ZOOM）。 */
    val showAspectRatio: Boolean,
    /** 是否显示底栏 AI 画质增强胶囊（仅原生 Media3 引擎启用）。 */
    val showVideoEnhance: Boolean,
    /** 是否在顶栏显示 CCTV 专属「原控 / 纯画」切换胶囊。 */
    val showWebControlToggle: Boolean,
    /** 是否在底栏显示刷新重载按钮（CCTV 网页重载）。 */
    val showReload: Boolean,
    /** 是否显示广告语音自动静音开关（仅原生 Media3 引擎启用）。 */
    val showAdMuteToggle: Boolean = false,
) {
    companion object {
        val MGTV = PlayerChromeCapabilities(
            showTransportControls = true,
            showAspectRatio = true,
            showVideoEnhance = true,
            showWebControlToggle = false,
            showReload = false,
            showAdMuteToggle = true,
        )

        val CCTV = PlayerChromeCapabilities(
            showTransportControls = false,
            showAspectRatio = false,
            showVideoEnhance = false,
            showWebControlToggle = true,
            showReload = true,
            showAdMuteToggle = false,
        )
    }
}

/** 手机端共享外框统一时序常量。 */
object MobilePlayerChromePolicy {
    /** 顶/底栏自动隐藏延迟（ms）。 */
    const val CHROME_AUTO_HIDE_MS: Long = 3_500L

    /** 顶/底栏与锁屏按钮淡入淡出时长（ms）。 */
    const val CHROME_FADE_MS: Long = 150L

    /** 锁屏态下单击浮现解锁按钮的自动隐藏延迟（ms）。 */
    const val LOCK_BUTTON_AUTO_HIDE_MS: Long = 2_000L

    /** 居中胶囊 HUD 自动隐藏停留时长（ms）。 */
    const val HUD_AUTO_HIDE_DELAY_MS: Long = 800L

    /** 居中胶囊 HUD 淡出时长（ms）。 */
    const val HUD_FADE_MS: Long = 180L

    /** 右侧选台抽屉滑入滑出时长（ms）。 */
    const val DRAWER_ANIM_MS: Long = 220L
}

enum class ChromeBackAction {
    BLOCKED_BY_LOCK,
    CLOSE_DRAWER,
    PASS_THROUGH,
}

data class MobilePlayerChromeState(
    val topBarVisible: Boolean = false,
    val bottomBarVisible: Boolean = false,
    val lockButtonVisible: Boolean = false,
    val isScreenLocked: Boolean = false,
    val isDrawerOpen: Boolean = false,
    val isErrorVisible: Boolean = false,
    val isWebNativeControlsVisible: Boolean = false,
    val isPlaying: Boolean = true,
    val isInPictureInPicture: Boolean = false,
)

/**
 * 手机端播放器共享外框状态机（纯 Kotlin，无 Android 依赖）。
 */
class MobilePlayerChromeStateMachine(
    val capabilities: PlayerChromeCapabilities,
    initialPlaying: Boolean = true,
) {
    var state: MobilePlayerChromeState = MobilePlayerChromeState(isPlaying = initialPlaying)
        private set

    fun showControls(): MobilePlayerChromeState {
        if (state.isInPictureInPicture || state.isScreenLocked || state.isDrawerOpen) return state
        state = state.copy(
            topBarVisible = true,
            bottomBarVisible = canShowBottomBar(
                isScreenLocked = false,
                isDrawerOpen = false,
                isWebNativeControlsVisible = state.isWebNativeControlsVisible,
            ),
            lockButtonVisible = true,
        )
        return state
    }

    fun hideControls(force: Boolean = false): MobilePlayerChromeState {
        if (!force && !shouldAutoHideControls()) return state
        state = state.copy(
            topBarVisible = false,
            bottomBarVisible = false,
            lockButtonVisible = if (state.isScreenLocked && !state.isInPictureInPicture) {
                state.lockButtonVisible
            } else {
                false
            },
        )
        return state
    }

    fun toggleControls(): MobilePlayerChromeState {
        if (state.isInPictureInPicture) return state
        return if (state.topBarVisible) hideControls(force = true) else showControls()
    }

    fun toggleScreenLock(): MobilePlayerChromeState {
        if (state.isInPictureInPicture) return state
        val nextLocked = !state.isScreenLocked
        state = if (nextLocked) {
            state.copy(
                isScreenLocked = true,
                topBarVisible = false,
                bottomBarVisible = false,
                lockButtonVisible = true,
                isDrawerOpen = false,
            )
        } else {
            state.copy(
                isScreenLocked = false,
                topBarVisible = true,
                bottomBarVisible = canShowBottomBar(
                    isScreenLocked = false,
                    isDrawerOpen = state.isDrawerOpen,
                    isWebNativeControlsVisible = state.isWebNativeControlsVisible,
                ),
                lockButtonVisible = true,
            )
        }
        return state
    }

    fun onSingleTapWhileLocked(): MobilePlayerChromeState {
        if (state.isInPictureInPicture || !state.isScreenLocked) return state
        state = state.copy(lockButtonVisible = !state.lockButtonVisible)
        return state
    }

    fun showLockButtonTemporarily(): MobilePlayerChromeState {
        if (state.isInPictureInPicture || !state.isScreenLocked) return state
        state = state.copy(lockButtonVisible = true)
        return state
    }

    fun hideLockButton(): MobilePlayerChromeState {
        state = state.copy(lockButtonVisible = false)
        return state
    }

    fun setDrawerOpen(open: Boolean): MobilePlayerChromeState {
        if (open && state.isInPictureInPicture) return state
        state = if (open) {
            state.copy(
                isDrawerOpen = true,
                topBarVisible = false,
                bottomBarVisible = false,
                lockButtonVisible = false,
            )
        } else {
            state.copy(isDrawerOpen = false)
        }
        return state
    }

    fun setErrorVisible(visible: Boolean): MobilePlayerChromeState {
        state = state.copy(isErrorVisible = visible)
        return state
    }

    fun setPlaying(playing: Boolean): MobilePlayerChromeState {
        state = state.copy(isPlaying = playing)
        return state
    }

    fun setWebNativeControlsVisible(
        nativeVisible: Boolean,
        revealTopBar: Boolean = true,
    ): MobilePlayerChromeState {
        val effective = capabilities.showWebControlToggle && nativeVisible
        if (state.isInPictureInPicture) {
            state = state.copy(
                isWebNativeControlsVisible = effective,
                topBarVisible = false,
                bottomBarVisible = false,
                lockButtonVisible = false,
            )
            return state
        }
        val nextTopVisible = if (effective && revealTopBar && !state.isScreenLocked && !state.isDrawerOpen) {
            true
        } else {
            state.topBarVisible
        }
        state = state.copy(
            isWebNativeControlsVisible = effective,
            topBarVisible = nextTopVisible,
            bottomBarVisible = if (nextTopVisible) {
                canShowBottomBar(
                    isScreenLocked = state.isScreenLocked,
                    isDrawerOpen = state.isDrawerOpen,
                    isWebNativeControlsVisible = effective,
                )
            } else {
                false
            },
        )
        return state
    }

    fun setPictureInPictureMode(inPip: Boolean): MobilePlayerChromeState {
        state = if (inPip) {
            state.copy(
                isInPictureInPicture = true,
                topBarVisible = false,
                bottomBarVisible = false,
                lockButtonVisible = false,
                isDrawerOpen = false,
            )
        } else {
            val restoreNativeTopBar = state.isWebNativeControlsVisible && !state.isScreenLocked
            state.copy(
                isInPictureInPicture = false,
                topBarVisible = restoreNativeTopBar,
                bottomBarVisible = false,
                lockButtonVisible = false,
            )
        }
        return state
    }

    fun shouldAutoHideControls(): Boolean =
        !state.isInPictureInPicture &&
            state.topBarVisible &&
            !state.isScreenLocked &&
            !state.isDrawerOpen &&
            !state.isErrorVisible &&
            !state.isWebNativeControlsVisible &&
            state.isPlaying

    fun onBackPressed(): ChromeBackAction = when {
        state.isScreenLocked -> ChromeBackAction.BLOCKED_BY_LOCK
        state.isDrawerOpen -> ChromeBackAction.CLOSE_DRAWER
        else -> ChromeBackAction.PASS_THROUGH
    }

    private fun canShowBottomBar(
        isScreenLocked: Boolean,
        isDrawerOpen: Boolean,
        isWebNativeControlsVisible: Boolean,
    ): Boolean = !isScreenLocked && !isDrawerOpen && !isWebNativeControlsVisible
}

/**
 * 共享外框「点击 → 播放控制意图」的纯函数映射（零 Android 依赖，可纯 JVM 单测）。
 *
 * 外框只根据自己**上一次渲染过的状态**推导意图，不读偏好、不碰播放器：
 * - 超分：`OFF → STANDARD → STRONG → OFF`（档位循环规则仍在 [VideoEnhanceMode.next]）；
 * - 广告静音：取反当前已知开关状态。
 */
object MobilePlayerChromeActionPolicy {

    /** 超分胶囊点击 → 下一档超分意图。 */
    fun cycleVideoEnhance(current: VideoEnhanceMode): PlayerAction =
        PlayerAction.SetVideoEnhance(current.next())

    /** 广告静音胶囊点击 → 切换意图。 */
    fun toggleAdAutoMute(currentEnabled: Boolean): PlayerAction =
        PlayerAction.SetAdAutoMute(!currentEnabled)
}
