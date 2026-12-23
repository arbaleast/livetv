package com.livetv.android.ui.shared

import androidx.annotation.StringRes
import com.livetv.android.R

enum class HomeModeSwitchState {
    LIVE,
    VOD,
    HIDDEN_UNCONFIGURED,
}

data class HomeModeSwitchVisual(
    @StringRes val labelRes: Int,
    @StringRes val contentDescriptionRes: Int,
    val showSwitchIcon: Boolean,
    val clickTarget: HomeModeSwitchState?,
    val pillMinWidthDp: Int,
)

/**
 * 首页顶栏单胶囊模式切换的纯状态策略。
 *
 * LIVE / VOD 展示当前模式与切换图标；元数据未配置时隐藏入口并退化为静态直播态。
 */
object HomeModeSwitchPolicy {
    const val ANIMATION_DURATION_MS = 220L
    const val ICON_ROTATION_DEGREES = 180f

    fun resolveState(vodEnabled: Boolean, isVodActive: Boolean): HomeModeSwitchState =
        when {
            !vodEnabled -> HomeModeSwitchState.HIDDEN_UNCONFIGURED
            isVodActive -> HomeModeSwitchState.VOD
            else -> HomeModeSwitchState.LIVE
        }

    fun visual(state: HomeModeSwitchState): HomeModeSwitchVisual = when (state) {
        HomeModeSwitchState.LIVE -> HomeModeSwitchVisual(
            labelRes = R.string.mobile_home_tab_live,
            contentDescriptionRes = R.string.mobile_mode_switch_to_vod,
            showSwitchIcon = true,
            clickTarget = HomeModeSwitchState.VOD,
            pillMinWidthDp = 88,
        )

        HomeModeSwitchState.VOD -> HomeModeSwitchVisual(
            labelRes = R.string.mobile_home_tab_vod,
            contentDescriptionRes = R.string.mobile_mode_switch_to_live,
            showSwitchIcon = true,
            clickTarget = HomeModeSwitchState.LIVE,
            pillMinWidthDp = 96,
        )

        HomeModeSwitchState.HIDDEN_UNCONFIGURED -> HomeModeSwitchVisual(
            labelRes = R.string.mobile_home_tab_live,
            contentDescriptionRes = R.string.mobile_home_tab_live,
            showSwitchIcon = false,
            clickTarget = null,
            pillMinWidthDp = 88,
        )
    }

    fun toggle(state: HomeModeSwitchState): HomeModeSwitchState? = visual(state).clickTarget

    fun animationDurationMs(animationsEnabled: Boolean): Long =
        if (animationsEnabled) ANIMATION_DURATION_MS else 0L
}
