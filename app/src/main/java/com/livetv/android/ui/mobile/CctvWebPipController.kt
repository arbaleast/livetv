package com.livetv.android.ui.mobile

import android.app.Activity
import android.app.PictureInPictureParams
import android.os.Build
import android.util.Rational
import android.widget.Toast
import com.livetv.android.R
import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.ui.shared.PlayerTransitionAndPipPolicy
import com.livetv.android.ui.shared.PlayerTransitionHelper
import com.livetv.android.webplayer.CctvWebEngine

/**
 * CCTV Web 播放页的画中画编排：准入判断、小窗参数刷新与进出小窗的 UI/引擎协同。
 *
 * 仅依赖 Activity 宿主、Web 引擎与共享外框，不接管 WebView 生命周期，也不向引擎或
 * 跨引擎协调器引入 Activity 类型。
 */
internal class CctvWebPipController(
    private val activity: Activity,
    private val engine: CctvWebEngine,
    private val chrome: MobilePlayerChromeController,
    private val nativeControlsVisible: () -> Boolean,
    private val switchingEngine: () -> Boolean,
    private val logSink: () -> LogSink,
    private val onExitPip: () -> Unit,
) {
    val supportsPip: Boolean = PlayerTransitionHelper.supportsPictureInPicture(activity)

    fun onUserLeaveHint() {
        if (!activity.isInPictureInPictureMode && canEnterPipNow()) {
            enterPipIfEligible(fromUserAction = false)
        }
    }

    fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        if (isInPictureInPictureMode) {
            logSink().i(LogTag.CCTV_WEB) { "entered picture-in-picture mode" }
            engine.onEnterPip()
            chrome.setPictureInPictureMode(true)
            if (nativeControlsVisible()) {
                // 小窗期间临时隐藏官方网页控件避免遮挡视频（不改写持久化偏好）
                engine.hideNativeControlsInPage()
            }
        } else {
            logSink().i(LogTag.CCTV_WEB) { "exited picture-in-picture mode" }
            chrome.setPictureInPictureMode(false)
            if (nativeControlsVisible() && !activity.isFinishing && !activity.isDestroyed) {
                engine.showNativeControlsInPage()
                chrome.setWebNativeControlsVisible(true)
            }
            onExitPip()
            updateAutoPipParams()
        }
    }

    fun updateAutoPipParams() {
        if (!supportsPip || activity.isFinishing || activity.isDestroyed) return
        runCatching { activity.setPictureInPictureParams(buildPipParams()) }
    }

    fun enterPipIfEligible(fromUserAction: Boolean) {
        if (!supportsPip) {
            if (fromUserAction) {
                Toast.makeText(activity, R.string.player_pip_unsupported, Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (!canEnterPipNow()) {
            if (fromUserAction) {
                chrome.showHudText(activity.getString(R.string.player_pip_not_ready))
            }
            return
        }
        chrome.setPictureInPictureMode(true)
        if (nativeControlsVisible()) {
            engine.hideNativeControlsInPage()
        }
        val entered = runCatching { activity.enterPictureInPictureMode(buildPipParams()) }.getOrDefault(false)
        if (!entered) {
            chrome.setPictureInPictureMode(false)
            if (nativeControlsVisible()) {
                engine.showNativeControlsInPage()
                chrome.setWebNativeControlsVisible(true)
            }
        }
    }

    private fun canEnterPipNow(): Boolean = PlayerTransitionAndPipPolicy.canEnterPip(
        isTvDevice = false,
        supportsPipFeature = supportsPip,
        isSwitchingEngine = switchingEngine(),
        isErrorState = engine.hasLoadFailure,
        isPlaybackReady = engine.isPlaying,
        isFinishingOrDestroyed = activity.isFinishing || activity.isDestroyed,
    )

    private fun buildPipParams(): PictureInPictureParams {
        val ratio = PlayerTransitionAndPipPolicy.resolvePipAspectRatio(16, 9)
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(ratio.numerator, ratio.denominator))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setSeamlessResizeEnabled(true)
            builder.setAutoEnterEnabled(canEnterPipNow())
        }
        return builder.build()
    }
}
