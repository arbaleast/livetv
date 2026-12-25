package com.livetv.android.ui.mobile

import com.livetv.android.data.cctv.CctvEpgRepository
import com.livetv.android.domain.epg.CctvEpgResolution
import com.livetv.android.player.PlayerAction
import com.livetv.android.util.VideoEnhanceMode
import kotlin.math.abs
import kotlin.math.roundToInt

/** 共享播放器外框运行模式：默认 [LIVE] 保证直播宿主零改动与零回归。 */
enum class ChromeMode {
    LIVE,
    VOD,
}

/**
 * 手机端共享播放器外框的能力插槽配置（纯 Kotlin，可纯 JVM 单测）。
 *
 * 通过最小化的功能开关区分 MGTV 原生引擎、CCTV WebView 引擎与 VOD 点播模式，
 * 其余顶栏/锁屏/顶部 HUD/抽屉/错误卡片全部共用同一套视觉与状态机。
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
    /** 是否挂接底部完整 EPG 面板（原生 Media3 播放页与 CCTV 网页兜底页均启用）。 */
    val showEpgGuide: Boolean = false,
    /** 是否在「更多」面板中显示点播「换一条」逃生阀。 */
    val showVodSkipLine: Boolean = false,
    /** 是否支持横向滑屏寻址与进度条拖动（直播关闭，点播开启）。 */
    val supportsSeek: Boolean = false,
    /** 是否支持长按临时 2.0x 倍速（直播关闭，点播开启）。 */
    val supportsSpeed: Boolean = false,
) {
    /** 右上角「更多」面板是否存在可用条目；全不可用时入口按钮同步隐藏。 */
    val hasMorePanelItems: Boolean
        get() = showAdMuteToggle || showVideoEnhance || showAspectRatio || showVodSkipLine

    companion object {
        val MGTV = PlayerChromeCapabilities(
            showTransportControls = true,
            showAspectRatio = true,
            showVideoEnhance = true,
            showWebControlToggle = false,
            showReload = false,
            showAdMuteToggle = true,
            showEpgGuide = true,
        )

        val CCTV = PlayerChromeCapabilities(
            showTransportControls = false,
            showAspectRatio = false,
            showVideoEnhance = false,
            showWebControlToggle = true,
            showReload = true,
            showAdMuteToggle = false,
            showEpgGuide = true,
        )

        val VOD = PlayerChromeCapabilities(
            showTransportControls = true,
            showAspectRatio = true,
            showVideoEnhance = true,
            showWebControlToggle = false,
            showReload = false,
            showAdMuteToggle = false,
            showEpgGuide = false,
            showVodSkipLine = true,
            supportsSeek = true,
            supportsSpeed = true,
        )
    }
}

/** 手机端共享外框统一时序常量。 */
object MobilePlayerChromePolicy {
    /** 顶/底栏 / EPG 面板统一自动隐藏延迟（ms），也是唯一计时器的时长。 */
    const val CHROME_AUTO_HIDE_MS: Long = 3_500L

    /** 顶/底栏与锁屏按钮淡入淡出时长（ms）。 */
    const val CHROME_FADE_MS: Long = 150L

    /** 锁屏态误触唤出 `chrome_lock` 时的水平晃动振幅（dp）。 */
    const val LOCK_SHAKE_AMPLITUDE_DP: Float = 3f

    /** 锁屏态误触唤出 `chrome_lock` 时的水平晃动总时长（ms）。 */
    const val LOCK_SHAKE_DURATION_MS: Long = 180L

    /** 锁屏态下单击浮现解锁按钮的自动隐藏延迟（ms）。 */
    const val LOCK_BUTTON_AUTO_HIDE_MS: Long = 2_000L

    /** 顶部胶囊 HUD 自动隐藏停留时长（ms）。 */
    const val HUD_AUTO_HIDE_DELAY_MS: Long = 800L

    /** 顶部胶囊 HUD 淡出时长（ms）。 */
    const val HUD_FADE_MS: Long = 180L

    /** 顶部 HUD 胶囊距顶部安全区的固定偏移（dp）。 */
    const val HUD_TOP_MARGIN_DP: Int = 16

    /** HUD 首次入场淡入时长（ms）。 */
    const val HUD_ENTER_DURATION_MS: Long = 100L

    /** HUD 淡出去程被打断后，从当前透明度恢复到可读态的时长（ms）。 */
    const val HUD_RESUME_DURATION_MS: Long = 80L

    /** HUD 首次入场轻落位移（dp）。 */
    const val HUD_ENTER_TRANSLATION_DP: Int = 4

    /** 亮度 / 音量 HUD 松手后的延迟隐藏时长（ms）。 */
    const val HUD_METER_FADE_DELAY_MS: Long = 600L

    /** 音量低档的百分比上限。 */
    const val HUD_VOLUME_LOW_MAX_PERCENT: Int = 50

    /** 亮度为 0% 时的图标透明度。 */
    const val HUD_BRIGHTNESS_ZERO_ALPHA: Float = 0.65f

    /** 右侧选台抽屉滑入滑出时长（ms）。 */
    const val DRAWER_ANIM_MS: Long = 220L

    /** EPG 面板显隐与锁屏按钮位移时长（ms），与抽屉动画同值。 */
    const val EPG_PANEL_ANIM_MS: Long = 220L

    /** EPG 节目进度局部 tick 周期（ms）。 */
    const val EPG_CLOCK_INTERVAL_MS: Long = 1_000L

    /** 顶部暗幕常规参考高度（dp），安全区计算只读此处，不重复叠加 cutout。 */
    const val SCRIM_TOP_REFERENCE_DP: Int = 112

    /** 顶部暗幕下限（dp）。 */
    const val SCRIM_TOP_MIN_DP: Int = 96

    /** 顶部暗幕视口占比上限。 */
    const val SCRIM_TOP_MAX_FRACTION: Float = 0.18f

    /** 底部暗幕常规参考高度（dp）。 */
    const val SCRIM_BOTTOM_REFERENCE_DP: Int = 152

    /** 底部暗幕下限（dp）。 */
    const val SCRIM_BOTTOM_MIN_DP: Int = 140

    /** 底部暗幕视口占比上限；放宽到 38% 以完整托住 EPG 标题与下一档行。 */
    const val SCRIM_BOTTOM_MAX_FRACTION: Float = 0.38f

    /** 顶部 HUD 的最终顶部偏移：安全区顶部 + 固定 16dp。 */
    fun resolveHudTopMarginPx(safeTopPx: Int, density: Float): Int {
        val safeTop = safeTopPx.coerceAtLeast(0)
        val margin = (HUD_TOP_MARGIN_DP * density.coerceAtLeast(0f)).roundToInt().coerceAtLeast(0)
        return safeTop + margin
    }

    /** 音量图标分档：0 静音，1..50 低档，51..100 高档。 */
    fun hudVolumeTier(percent: Int): HudVolumeTier {
        val clamped = percent.coerceIn(0, 100)
        return when {
            clamped == 0 -> HudVolumeTier.MUTE
            clamped <= HUD_VOLUME_LOW_MAX_PERCENT -> HudVolumeTier.LOW
            else -> HudVolumeTier.HIGH
        }
    }

    /** 亮度图标仅在 0% 时降低透明度。 */
    fun hudBrightnessAlpha(percent: Int): Float =
        if (percent.coerceIn(0, 100) == 0) HUD_BRIGHTNESS_ZERO_ALPHA else 1f

    /** 同一位置浮层的显式互斥仲裁。 */
    fun resolveHudConflict(request: PlayerHudRequest): PlayerHudConflict = when (request) {
        PlayerHudRequest.METER, PlayerHudRequest.TEXT -> PlayerHudConflict.HIDE_SPEED_CAPSULE
        PlayerHudRequest.SPEED, PlayerHudRequest.ERROR -> PlayerHudConflict.HIDE_HUD
    }
}

/** 音量图标分档。 */
enum class HudVolumeTier {
    MUTE,
    LOW,
    HIGH,
}

/** 同一位置浮层的展示请求。 */
enum class PlayerHudRequest {
    METER,
    TEXT,
    SPEED,
    ERROR,
}

/** 展示新浮层前需要清理的旧浮层。 */
enum class PlayerHudConflict {
    HIDE_SPEED_CAPSULE,
    HIDE_HUD,
}

/**
 * 亮度 / 音量边界触感防抖：同一手势内持续停留在 0% 或 100% 只触发一次，
 * 离开边界或手势结束后复位。
 */
class HudBoundaryHapticGate {
    private var latchedAtLow = false
    private var latchedAtHigh = false

    fun observe(percent: Int): Boolean {
        val clamped = percent.coerceIn(0, 100)
        return when {
            clamped == 0 -> {
                latchedAtHigh = false
                if (latchedAtLow) {
                    false
                } else {
                    latchedAtLow = true
                    true
                }
            }

            clamped == 100 -> {
                latchedAtLow = false
                if (latchedAtHigh) {
                    false
                } else {
                    latchedAtHigh = true
                    true
                }
            }

            else -> {
                latchedAtLow = false
                latchedAtHigh = false
                false
            }
        }
    }

    fun reset() {
        latchedAtLow = false
        latchedAtHigh = false
    }
}

/**
 * 播放器上下暗幕高度安全计算（纯 Kotlin，可纯 JVM 单测）。
 *
 * 先对「下限」与「比例上限」做安全收敛，避免矮屏出现 `minPx > maxAllowedPx` 时
 * `coerceIn(min, max)` 直接抛 `IllegalArgumentException`；视口非法时返回 0。
 */
object MobilePlayerChromeHudPolicy {
    fun resolveScrimHeightPx(
        viewportHeightPx: Int,
        referencePx: Int,
        minPx: Int,
        maxFraction: Float,
    ): Int {
        if (viewportHeightPx <= 0 || referencePx <= 0 || minPx <= 0 || maxFraction <= 0f) return 0
        val maxAllowedPx = viewportHeightPx * maxFraction
        if (maxAllowedPx <= 0f) return 0
        val safeMinPx = minOf(minPx.toFloat(), maxAllowedPx)
        val targetPx = minOf(referencePx.toFloat(), maxAllowedPx)
        return targetPx.coerceAtLeast(safeMinPx).roundToInt().coerceAtMost(viewportHeightPx)
    }

    /**
     * 「更多」面板底部锚点偏移：视图已测量时按 `bottomStack.top` 反推容器高度，
     * 未测量时按 EPG 可见性与暗幕/底栏参考高度兜底。
     */
    fun resolveMorePanelBottomMarginPx(
        viewportHeightPx: Int,
        bottomStackTopPx: Int,
        epgVisible: Boolean,
        bottomScrimHeightPx: Int,
        bottomBarHeightPx: Int,
        gapPx: Int,
    ): Int {
        if (viewportHeightPx <= 0 || gapPx < 0) return 0
        val stackHeightPx = if (bottomStackTopPx in 1 until viewportHeightPx) {
            viewportHeightPx - bottomStackTopPx
        } else {
            if (epgVisible) bottomScrimHeightPx else bottomBarHeightPx
        }
        return (maxOf(0, stackHeightPx) + gapPx).coerceAtMost(viewportHeightPx)
    }

    /**
     * 「更多」面板横向右缘与 `chrome_more_btn` 右缘对齐，并夹在左右安全区内；
     * 无法同时满足时优先不越过左右安全区（面板宽度已在调用侧按安全区收紧）。
     */
    fun resolveMorePanelEndMarginPx(
        viewportWidthPx: Int,
        anchorRightPx: Int,
        panelWidthPx: Int,
        safeLeftPx: Int,
        safeRightPx: Int,
    ): Int {
        if (viewportWidthPx <= 0 || panelWidthPx <= 0) return 0
        val minMarginPx = maxOf(0, safeRightPx)
        val maxMarginPx = maxOf(
            minMarginPx,
            viewportWidthPx - maxOf(0, safeLeftPx) - panelWidthPx,
        )
        val desiredPx = viewportWidthPx - maxOf(0, anchorRightPx)
        return desiredPx.coerceIn(minMarginPx, maxMarginPx)
    }

    /** 悬浮圆角暗玻璃换台侧边栏的三边外边距计算结果（幂等，绝不累加）。 */
    data class FloatingDrawerMargins(
        val topMargin: Int,
        val endMargin: Int,
        val bottomMargin: Int,
    )

    /**
     * 悬浮换台侧边栏宽度策略（方案 A）：
     * - 横屏：取视口宽 32% 并钳制在 `[minLandscapePx, maxLandscapePx]`，且不超过左右安全区与外边距余量；
     * - 竖屏：取 `min(maxPortraitPx, 可用视口宽 * 78%)` 且不越外边距余量。
     */
    fun resolveFloatingDrawerWidthPx(
        viewportWidthPx: Int,
        safeLeftPx: Int,
        safeRightPx: Int,
        floatMarginPx: Int,
        minLandscapePx: Int,
        maxLandscapePx: Int,
        maxPortraitPx: Int,
        isLandscape: Boolean,
    ): Int {
        if (viewportWidthPx <= 0) return 0
        val left = maxOf(0, safeLeftPx)
        val right = maxOf(0, safeRightPx)
        val margin = maxOf(0, floatMarginPx)
        val safeViewportPx = (viewportWidthPx - left - right).coerceAtLeast(0)
        val availablePx = (safeViewportPx - margin * 2).coerceAtLeast(0)
        if (availablePx <= 0) return 0
        return if (isLandscape) {
            val minW = maxOf(0, minLandscapePx)
            val maxW = maxOf(minW, maxLandscapePx)
            val desired = (viewportWidthPx * 0.32f).roundToInt().coerceIn(minW, maxW)
            minOf(desired, availablePx)
        } else {
            val desired = (safeViewportPx * 0.78f).roundToInt()
            minOf(maxOf(0, maxPortraitPx), desired, availablePx).coerceAtLeast(0)
        }
    }

    /**
     * 沉浸式安全区外边距幂等计算：
     * 系统栏取稳定值（`getInsetsIgnoringVisibility`），叠加挖孔，并单独评估底部手势区（`systemGestures`）。
     */
    fun resolveFloatingDrawerInsets(
        systemBarsTop: Int,
        systemBarsRight: Int,
        systemBarsBottom: Int,
        cutoutTop: Int,
        cutoutRight: Int,
        cutoutBottom: Int,
        gestureBottom: Int,
        floatMarginPx: Int,
    ): FloatingDrawerMargins {
        val margin = maxOf(0, floatMarginPx)
        return FloatingDrawerMargins(
            topMargin = margin + maxOf(0, systemBarsTop, cutoutTop),
            endMargin = margin + maxOf(0, systemBarsRight, cutoutRight),
            bottomMargin = margin + maxOf(0, systemBarsBottom, cutoutBottom, gestureBottom),
        )
    }

    /**
     * 换台侧边栏同台点击守卫：
     * - 非错误态点击当前正在播放频道：返回 `true`（直接收起侧边栏，不重复派发切台）；
     * - 错误态或点击新频道：返回 `false`（派发切台请求以切台或恢复重播）。
     */
    fun shouldCloseDrawerWithoutSwitching(
        clickedChannelId: String,
        currentChannelId: String?,
        isErrorVisible: Boolean,
    ): Boolean = !isErrorVisible &&
        !currentChannelId.isNullOrBlank() &&
        clickedChannelId == currentChannelId

    /**
     * 侧边栏第 2 行内存 EPG 当前节目解析（零网络请求）：
     * 空 `epgId` 或 [CctvEpgRepository.SKIP_EPG_ID] 直接返回 `null`；
     * 仅 [CctvEpgResolution.Playing] 且标题非空时返回节目名，其余返回 `null`。
     */
    fun resolveDrawerCurrentProgram(
        epgId: String?,
        resolveNow: (String) -> CctvEpgResolution,
    ): String? {
        val normalized = epgId?.trim().orEmpty()
        if (normalized.isEmpty() || normalized == CctvEpgRepository.SKIP_EPG_ID) return null
        val playing = resolveNow(normalized) as? CctvEpgResolution.Playing ?: return null
        return playing.program.title.trim().takeIf { it.isNotEmpty() }
    }
}

/**
 * 播放器 UI 与 EPG 面板共用的四态生命周期。
 *
 * 顶栏、底栏、锁屏按钮与完整 EPG 面板由这一个相位统一驱动，不再各有一条独立显隐链路：
 * - [Hidden]：纯画面，UI 全收，不跑任何计时器；
 * - [Switching]：切台中，UI 呼出、倒计时冻结，等起播 / 遮罩退场；
 * - [Visible]：完整 UI，3.5 秒倒计时与 1000ms 节目进度局部 tick 同时运行；
 * - [Browsing]：用户在面板内按住 / 横滑浏览，3.5 秒倒计时暂停、tick 继续但不回弹滚动。
 */
enum class ChromeUiPhase {
    Hidden,
    Switching,
    Visible,
    Browsing,
    ;

    /** 当前相位是否具备展示 EPG 面板的资格（实际是否显示还要看是否有 EPG 数据）。 */
    val panelEligible: Boolean
        get() = this != Hidden

    /** 当前相位是否运行 1000ms 节目进度局部 tick（切台 / 隐藏态不跑）。 */
    val clockEligible: Boolean
        get() = this == Visible || this == Browsing
}

enum class ChromeBackAction {
    BLOCKED_BY_LOCK,
    CLOSE_MORE_PANEL,
    CLOSE_DRAWER,
    CLOSE_EPG_GUIDE,
    PASS_THROUGH,
}

data class MobilePlayerChromeState(
    /** 统一生命周期相位，是顶/底栏、锁屏按钮与 EPG 面板显隐的唯一权威。 */
    val phase: ChromeUiPhase = ChromeUiPhase.Hidden,
    val topBarVisible: Boolean = false,
    val bottomBarVisible: Boolean = false,
    val lockButtonVisible: Boolean = false,
    /** 3.5 秒倒计时是否被冻结（切换 / 遮罩显示 / 浏览态为真）。 */
    val autoHideFrozen: Boolean = false,
    val isScreenLocked: Boolean = false,
    val isDrawerOpen: Boolean = false,
    val isEpgDrawerOpen: Boolean = false,
    /** 「更多」轻量面板是否与主 HUD 同树叠加显示；打开期间冻结自动隐藏计时。 */
    val isMorePanelOpen: Boolean = false,
    /** 视频信息卡是否可见；由宿主回调同步，打开更多面板不得改写该状态。 */
    val isVideoInfoVisible: Boolean = false,
    val isErrorVisible: Boolean = false,
    val isWebNativeControlsVisible: Boolean = false,
    val isPlaying: Boolean = true,
    val isInPictureInPicture: Boolean = false,
)

/**
 * 手机端播放器共享外框状态机（纯 Kotlin，无 Android 依赖）。
 *
 * 一行相位取代旧的「控制条显隐 + isEpgGuideExpanded」两套并行状态：
 * 所有 UI 同步显隐，3.5 秒倒计时只有一条，切换 / 浏览时冻结，遮罩退场时重置。
 */
class MobilePlayerChromeStateMachine(
    val capabilities: PlayerChromeCapabilities,
    initialPlaying: Boolean = true,
) {
    var state: MobilePlayerChromeState = MobilePlayerChromeState(isPlaying = initialPlaying)
        private set

    /** 按目标相位统一刷新顶/底栏、锁屏按钮与冻结标记。互斥态（锁/抽屉/错/PiP）强制 Hidden。 */
    private fun applyPhase(target: ChromeUiPhase, frozen: Boolean? = null): MobilePlayerChromeState {
        val blocked = state.isScreenLocked || state.isDrawerOpen || state.isEpgDrawerOpen ||
            state.isErrorVisible || state.isInPictureInPicture
        if (blocked && state.isMorePanelOpen) {
            state = state.copy(isMorePanelOpen = false)
        }
        val phase = if (blocked && target != ChromeUiPhase.Hidden) ChromeUiPhase.Hidden else target
        val uiVisible = phase != ChromeUiPhase.Hidden
        state = state.copy(
            phase = phase,
            topBarVisible = uiVisible,
            bottomBarVisible = uiVisible && canShowBottomBar(
                isScreenLocked = state.isScreenLocked,
                isDrawerOpen = state.isDrawerOpen,
                isWebNativeControlsVisible = state.isWebNativeControlsVisible,
            ),
            lockButtonVisible = if (state.isScreenLocked && !state.isInPictureInPicture) {
                state.lockButtonVisible
            } else {
                uiVisible
            },
            autoHideFrozen = frozen ?: (phase == ChromeUiPhase.Switching || phase == ChromeUiPhase.Browsing),
        )
        return state
    }

    /** 轻触呼出整套 UI：Hidden / 非互斥 → Visible，重置完整 3.5 秒倒计时。 */
    fun showControls(): MobilePlayerChromeState = applyPhase(ChromeUiPhase.Visible, frozen = false)

    /** 收起整套 UI（自动隐藏到时、轻触非面板、返回、离屏等）：任意 → Hidden。 */
    fun hideControls(force: Boolean = false): MobilePlayerChromeState =
        applyPhase(ChromeUiPhase.Hidden, frozen = false).let { next ->
            if (next.isMorePanelOpen) {
                state = next.copy(isMorePanelOpen = false)
            }
            state
        }

    /** 轻触切换：仅 Hidden ↔ Visible；浏览 / 切换态轻触不做相位跳转。 */
    fun toggleControls(): MobilePlayerChromeState = when (state.phase) {
        ChromeUiPhase.Hidden -> applyPhase(ChromeUiPhase.Visible, frozen = false)
        ChromeUiPhase.Visible -> applyPhase(ChromeUiPhase.Hidden, frozen = false)
        else -> state
    }

    /** 切台入口：任意 → Switching，UI 呼出但倒计时冻结，等待起播 / 遮罩退场。 */
    fun beginChannelSwitch(): MobilePlayerChromeState =
        applyPhase(ChromeUiPhase.Switching, frozen = true).let { next ->
            if (next.isMorePanelOpen) {
                state = next.copy(isMorePanelOpen = false)
            }
            state
        }

    /** 打开/收起右下角「更多」面板；四项能力全隐藏或互斥态下不允许打开。 */
    fun setMorePanelOpen(open: Boolean): MobilePlayerChromeState {
        val allowed = open && capabilities.hasMorePanelItems &&
            !state.isScreenLocked && !state.isDrawerOpen && !state.isEpgDrawerOpen &&
            !state.isErrorVisible && !state.isInPictureInPicture
        state = state.copy(isMorePanelOpen = allowed)
        return state
    }

    /** 同步视频信息卡显隐；打开更多面板时不反向清理信息卡。 */
    fun setVideoInfoVisible(visible: Boolean): MobilePlayerChromeState {
        state = state.copy(isVideoInfoVisible = visible)
        return state
    }

    /** 在「更多」面板内点击「信息」项：收起更多面板并反转信息卡状态。 */
    fun toggleVideoInfoFromMorePanel(): MobilePlayerChromeState {
        state = state.copy(
            isVideoInfoVisible = !state.isVideoInfoVisible,
            isMorePanelOpen = false,
        )
        return state
    }

    /** 起播就绪：Switching → Visible，重置完整 3.5 秒倒计时。 */
    fun markPlaybackReady(): MobilePlayerChromeState =
        if (state.phase == ChromeUiPhase.Switching) {
            applyPhase(ChromeUiPhase.Visible, frozen = false)
        } else {
            state
        }

    /** 遮罩开始显示：冻结 3.5 秒倒计时，不改变相位（切换期仍在 Switching）。 */
    fun freezeAutoHide(): MobilePlayerChromeState {
        state = state.copy(autoHideFrozen = true)
        return state
    }

    /** 遮罩退场：重置完整 3.5 秒倒计时；仅 Visible 相位解冻生效。 */
    fun unfreezeAndRestart(): MobilePlayerChromeState {
        if (state.phase == ChromeUiPhase.Visible) {
            state = state.copy(autoHideFrozen = false)
        }
        return state
    }

    /** 用户在面板内按住 / 横滑：Visible → Browsing，暂停 3.5 秒倒计时且不回弹滚动。 */
    fun enterBrowsing(): MobilePlayerChromeState =
        if (state.phase == ChromeUiPhase.Visible) {
            applyPhase(ChromeUiPhase.Browsing, frozen = true)
        } else {
            state
        }

    /** 用户松手：Browsing → Visible，恢复 3.5 秒倒计时；滚动位置由控制器保持不回弹。 */
    fun exitBrowsing(): MobilePlayerChromeState =
        if (state.phase == ChromeUiPhase.Browsing) {
            applyPhase(ChromeUiPhase.Visible, frozen = false)
        } else {
            state
        }

    /** 唯一计时器到时：只有 Visible 相位会超时收起；冻结 / 浏览 / 切换态不消费。 */
    fun onAutoHideTimeout(): MobilePlayerChromeState =
        if (state.phase == ChromeUiPhase.Visible && !state.autoHideFrozen) {
            applyPhase(ChromeUiPhase.Hidden, frozen = false)
        } else {
            state
        }

    /** 融合 EPG 区是否具备显示资格：相位允许且非互斥，实际还要有 EPG 数据。 */
    fun isPanelEligible(): Boolean =
        state.phase.panelEligible && !state.isScreenLocked && !state.isDrawerOpen &&
            !state.isEpgDrawerOpen && !state.isErrorVisible && !state.isInPictureInPicture

    /** 1000ms 进度 tick 是否运行：Visible / Browsing 相位或节目单抽屉打开。 */
    fun isClockEligible(): Boolean =
        (state.phase.clockEligible || state.isEpgDrawerOpen) &&
            !state.isInPictureInPicture && !state.isErrorVisible

    fun toggleScreenLock(): MobilePlayerChromeState {
        if (state.isInPictureInPicture) return state
        val nextLocked = !state.isScreenLocked
        state = if (nextLocked) {
            state.copy(
                isScreenLocked = true,
                phase = ChromeUiPhase.Hidden,
                topBarVisible = false,
                bottomBarVisible = false,
                lockButtonVisible = true,
                isDrawerOpen = false,
                isEpgDrawerOpen = false,
                isMorePanelOpen = false,
                autoHideFrozen = false,
            )
        } else {
            state.copy(
                isScreenLocked = false,
                phase = ChromeUiPhase.Visible,
                topBarVisible = true,
                bottomBarVisible = canShowBottomBar(
                    isScreenLocked = false,
                    isDrawerOpen = state.isDrawerOpen,
                    isWebNativeControlsVisible = state.isWebNativeControlsVisible,
                ),
                lockButtonVisible = true,
                autoHideFrozen = false,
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
                isEpgDrawerOpen = false,
                isMorePanelOpen = false,
                phase = ChromeUiPhase.Hidden,
                topBarVisible = false,
                bottomBarVisible = false,
                lockButtonVisible = false,
                autoHideFrozen = false,
            )
        } else {
            state.copy(isDrawerOpen = false)
        }
        return state
    }

    fun setEpgDrawerOpen(open: Boolean): MobilePlayerChromeState {
        if (open && state.isInPictureInPicture) return state
        state = if (open) {
            state.copy(
                isEpgDrawerOpen = true,
                isDrawerOpen = false,
                isMorePanelOpen = false,
                phase = ChromeUiPhase.Hidden,
                topBarVisible = false,
                bottomBarVisible = false,
                lockButtonVisible = false,
                autoHideFrozen = false,
            )
        } else {
            state.copy(isEpgDrawerOpen = false)
        }
        return state
    }

    fun setErrorVisible(visible: Boolean): MobilePlayerChromeState {
        val wasError = state.isErrorVisible
        state = if (visible) {
            state.copy(
                isErrorVisible = true,
                isEpgDrawerOpen = false,
                isMorePanelOpen = false,
                phase = ChromeUiPhase.Hidden,
                topBarVisible = false,
                bottomBarVisible = false,
                autoHideFrozen = false,
            )
        } else {
            state.copy(isErrorVisible = false)
        }
        // 错误解除视为回到正常播放：重新呼出整套 UI 并复位倒计时；仍被锁/抽屉/PiP 阻塞时 applyPhase 强制 Hidden。
        if (wasError && !visible) applyPhase(ChromeUiPhase.Visible, frozen = false)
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
                phase = ChromeUiPhase.Hidden,
                topBarVisible = false,
                bottomBarVisible = false,
                lockButtonVisible = false,
                isDrawerOpen = false,
                isEpgDrawerOpen = false,
                isMorePanelOpen = false,
                autoHideFrozen = false,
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

    /**
     * 是否启动唯一的 3.5 秒自动隐藏计时器：Visible 相位、未冻结、非互斥、正在播放。
     * Browsing 暂停计时、Switching 冻结计时、其余相位不跑计时。
     */
    fun shouldAutoHideControls(): Boolean =
        state.phase == ChromeUiPhase.Visible &&
            !state.autoHideFrozen &&
            !state.isMorePanelOpen &&
            !state.isInPictureInPicture &&
            !state.isScreenLocked &&
            !state.isDrawerOpen &&
            !state.isEpgDrawerOpen &&
            !state.isErrorVisible &&
            !state.isWebNativeControlsVisible &&
            state.isPlaying

    /** 系统返回仲裁：锁 > 选台抽屉 > 节目单抽屉 > UI 可见（收整套）> 透传。 */
    fun onBackPressed(): ChromeBackAction = when {
        state.isScreenLocked -> ChromeBackAction.BLOCKED_BY_LOCK
        state.isMorePanelOpen -> ChromeBackAction.CLOSE_MORE_PANEL
        state.isDrawerOpen -> ChromeBackAction.CLOSE_DRAWER
        state.isEpgDrawerOpen -> ChromeBackAction.CLOSE_EPG_GUIDE
        state.phase != ChromeUiPhase.Hidden -> ChromeBackAction.CLOSE_EPG_GUIDE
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
 * - 画质增强：`OFF → STANDARD → STRONG → FILM → OFF`（档位循环规则仍在 [VideoEnhanceMode.next]）；
 * - 广告静音：取反当前已知开关状态。
 */
object MobilePlayerChromeActionPolicy {

    /** 超分胶囊点击 → 下一档超分意图。 */
    fun cycleVideoEnhance(current: VideoEnhanceMode): PlayerAction =
        PlayerAction.SetVideoEnhance(current.next())

    /** 广告静音胶囊点击 → 切换意图。 */
    fun toggleAdAutoMute(currentEnabled: Boolean): PlayerAction =
        PlayerAction.SetAdAutoMute(!currentEnabled)

    /**
     * 「更多」按钮微型激活点：四项中任意一项生效即亮；能力不可用的项即使传入 true 也不得误亮。
     */
    fun shouldShowMoreIndicator(state: MobilePlayerMoreIndicatorState): Boolean =
        (state.adAutoMuteEnabled && state.capabilities.showAdMuteToggle) ||
            state.videoEnhanceEnabled && state.capabilities.showVideoEnhance ||
            state.videoInfoVisible && state.capabilities.showVideoEnhance ||
            state.aspectRatioNonDefault && state.capabilities.showAspectRatio
}

/** 「更多」面板收起后的生效态输入，能力位由调用方按引擎能力掩码。 */
data class MobilePlayerMoreIndicatorState(
    val capabilities: PlayerChromeCapabilities,
    val adAutoMuteEnabled: Boolean = false,
    val videoEnhanceEnabled: Boolean = false,
    val videoInfoVisible: Boolean = false,
    val aspectRatioNonDefault: Boolean = false,
)

/**
 * VOD 进度条拖拽与松手后乐观保持窗口的纯状态机（零 Android 依赖，可纯 JVM 单测）。
 *
 * 控制器只负责读写 Android 控件；何时抑制播放器回传进度、何时解除乐观保持统一由这里判定。
 * - 用户拖拽中：禁止播放器回传进度覆盖 SeekBar；
 * - 松手后 [HOLD_MS] 内：保持目标位置，直到播放器回报追平目标（误差 ≤ [TOLERANCE_MS]）或超时；
 * - 新拖拽、隐藏控件、锁屏、重置与释放时清空窗口，避免状态卡死。
 */
class MobilePlayerVodSeekState(
    private val holdMs: Long = HOLD_MS,
    private val toleranceMs: Long = TOLERANCE_MS,
) {
    /** 用户手指是否正按在进度条上拖动。 */
    var userSeeking: Boolean = false
        private set

    private var pendingTargetMs: Long? = null
    private var holdUntilMs: Long = 0L

    /** 开始新拖拽：清掉上一轮乐观窗口，进入用户拖拽态。 */
    fun beginUserSeek() {
        userSeeking = true
        clearPending()
    }

    /** 松手：记录目标位置并开启 [holdMs] 乐观保持窗口。 */
    fun endUserSeek(targetMs: Long, nowMs: Long) {
        userSeeking = false
        pendingTargetMs = targetMs.coerceAtLeast(0L)
        holdUntilMs = nowMs + holdMs
    }

    /**
     * 播放器回报的 [positionMs] 是否允许写回 SeekBar 与时间文本。
     * 追平或超时后清除窗口并放行；窗口内未追平的旧进度返回 false。
     */
    fun shouldApplyReportedPosition(positionMs: Long, nowMs: Long): Boolean {
        if (userSeeking) return false
        val target = pendingTargetMs ?: return true
        val caughtUp = abs(positionMs - target) <= toleranceMs
        if (caughtUp || nowMs >= holdUntilMs) {
            clearPending()
            return true
        }
        return false
    }

    /** 窗口内当前应维持显示的目标位置；无窗口或已过期返回 null 并顺手清理。 */
    fun holdTargetOrNull(nowMs: Long): Long? {
        if (userSeeking) return null
        val target = pendingTargetMs ?: return null
        if (nowMs >= holdUntilMs) {
            clearPending()
            return null
        }
        return target
    }

    /** 隐藏控件 / 锁屏 / 重置 / 释放时兜底清空，避免拖拽标志或保持窗口卡死。 */
    fun reset() {
        userSeeking = false
        clearPending()
    }

    private fun clearPending() {
        pendingTargetMs = null
        holdUntilMs = 0L
    }

    companion object {
        const val HOLD_MS: Long = 1_500L
        const val TOLERANCE_MS: Long = 1_500L
    }
}
