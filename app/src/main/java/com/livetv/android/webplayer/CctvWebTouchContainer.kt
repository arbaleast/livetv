package com.livetv.android.webplayer

import android.content.Context
import android.media.AudioManager
import android.view.MotionEvent
import android.widget.FrameLayout
import com.livetv.android.ui.mobile.MobilePlayerChromeController

/**
 * 包裹 CCTV WebView 的原生手势分流容器（独立 UI 辅助类，不持有任何 Activity 引用）。
 *
 * - 锁屏态：屏蔽亮度/音量滑动并拦截点击，短按短暂浮现解锁按钮；
 * - 垂直滑动超 touchSlop（避让边缘排除区）：左半屏调亮度、右半屏调音量；
 * - 点击：仅在纯视频播放态拦截并切换共享控制层；待起播或「原控」态透传给 WebView。
 */
internal class CctvWebTouchContainer(
    context: Context,
    private val gestureController: CctvWebGestureController,
    private val audioManager: AudioManager,
    private val callbacks: Callbacks,
) : FrameLayout(context) {

    interface Callbacks {
        fun isDrawerOpen(): Boolean
        fun isLoadingOverlayVisible(): Boolean
        fun readCurrentBrightness(): Float
        fun applyBrightness(value: Float)
        fun showHudMeter(icon: MobilePlayerChromeController.HudIcon, percent: Int)
        fun hideHudDelayed()
        fun onLockedDragIntercepted()
        fun onToggleTopBar()
        fun onToggleLockButton()
    }

    private var intercepted = false
    private var loadingAtDown = false

    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        // 防止 WebView 抢占触摸流后屏蔽待起播/原控态下的亮度与音量垂直手势
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (callbacks.isDrawerOpen()) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                intercepted = false
                loadingAtDown = callbacks.isLoadingOverlayVisible()
                gestureController.forceCaptureTap = false
                gestureController.onTouchDown(
                    x = event.x,
                    y = event.y,
                    viewWidthPx = width,
                    startBrightness = callbacks.readCurrentBrightness(),
                    startVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC),
                    maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC),
                )
                if (gestureController.shouldCaptureTap() &&
                    (!loadingAtDown || gestureController.isScreenLocked)
                ) {
                    intercepted = true
                    return true
                }
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                val action = gestureController.onTouchMove(event.x, event.y, height)
                if (handleAdjustmentAction(action)) {
                    intercepted = true
                    return true
                }
                return false
            }

            MotionEvent.ACTION_UP -> {
                if (!intercepted && loadingAtDown && gestureController.isTapCandidate() &&
                    !gestureController.isScreenLocked
                ) {
                    gestureController.forceCaptureTap = true
                    intercepted = true
                    return true
                }
                gestureController.onTouchUp()
                intercepted = false
                loadingAtDown = false
                return false
            }

            MotionEvent.ACTION_CANCEL -> {
                gestureController.onTouchCancel()
                intercepted = false
                loadingAtDown = false
                return false
            }
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!intercepted) {
                    gestureController.onTouchDown(
                        x = event.x,
                        y = event.y,
                        viewWidthPx = width,
                        startBrightness = callbacks.readCurrentBrightness(),
                        startVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC),
                        maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC),
                        viewHeightPx = height,
                    )
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val action = gestureController.onTouchMove(event.x, event.y, height)
                handleAdjustmentAction(action)
                return true
            }

            MotionEvent.ACTION_UP -> {
                intercepted = false
                when (gestureController.onTouchUp()) {
                    GestureAction.ToggleTopBar -> {
                        performClick()
                        callbacks.onToggleTopBar()
                    }

                    GestureAction.ToggleLockButton -> {
                        performClick()
                        callbacks.onToggleLockButton()
                    }

                    GestureAction.EndAdjustment -> callbacks.hideHudDelayed()
                    else -> Unit
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                intercepted = false
                if (gestureController.onTouchCancel() == GestureAction.EndAdjustment) {
                    callbacks.hideHudDelayed()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    private fun handleAdjustmentAction(action: GestureAction): Boolean = when (action) {
        is GestureAction.AdjustBrightness -> {
            callbacks.applyBrightness(action.brightness)
            callbacks.showHudMeter(MobilePlayerChromeController.HudIcon.BRIGHTNESS, action.percent)
            true
        }

        is GestureAction.AdjustVolume -> {
            if (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) != action.volume) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, action.volume, 0)
            }
            callbacks.showHudMeter(MobilePlayerChromeController.HudIcon.VOLUME, action.percent)
            true
        }

        GestureAction.LockedDragIntercepted -> {
            callbacks.onLockedDragIntercepted()
            true
        }

        else -> false
    }
}
