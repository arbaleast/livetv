package com.livetv.android.ui.mobile

import com.livetv.android.ui.shared.DefaultHomePage

enum class HomeBackAction {
    SWITCH_TO_LIVE,
    SWITCH_TO_VOD,
    EXIT,
}

/**
 * 手机首页默认落点与返回决策的纯 Kotlin 策略，不依赖 Android 框架。
 */
object MobileHomePagePolicy {

    fun resolveEffectiveDefaultPage(
        preferred: DefaultHomePage,
        vodEnabled: Boolean,
    ): DefaultHomePage =
        if (preferred == DefaultHomePage.VOD && vodEnabled) DefaultHomePage.VOD else DefaultHomePage.LIVE

    fun resolveInitialPage(
        explicitStartPage: DefaultHomePage?,
        savedPage: DefaultHomePage?,
        effectiveDefaultPage: DefaultHomePage,
        vodEnabled: Boolean,
    ): DefaultHomePage {
        val candidate = explicitStartPage ?: savedPage ?: effectiveDefaultPage
        return if (candidate == DefaultHomePage.VOD && !vodEnabled) DefaultHomePage.LIVE else candidate
    }

    fun resolveBackAction(
        currentPage: DefaultHomePage,
        effectiveDefaultPage: DefaultHomePage,
    ): HomeBackAction =
        when {
            currentPage == effectiveDefaultPage -> HomeBackAction.EXIT
            effectiveDefaultPage == DefaultHomePage.LIVE -> HomeBackAction.SWITCH_TO_LIVE
            else -> HomeBackAction.SWITCH_TO_VOD
        }
}
