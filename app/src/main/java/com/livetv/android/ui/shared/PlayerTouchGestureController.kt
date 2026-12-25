package com.livetv.android.ui.shared

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.Window
import androidx.core.view.WindowInsetsCompat
import com.livetv.android.util.PlayerTouchGestureMath

/**
 * 移动端全局播放器共享手势控制器（直播与点播复用，仅按 [PlayerGestureCapabilities] 区分能力位）。
 *
 * 状态仲裁全部委托 [PlayerTouchGestureStateMachine]；本类仅负责 Android 触摸事件接线、
 * 长按计时调度以及亮度/音量硬件调节回调。
 */
internal class PlayerTouchGestureController(
    context: Context,
    private val window: Window,
    capabilities: PlayerGestureCapabilities,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun isLocked(): Boolean
        fun isOverlayBlocking(): Boolean
        fun currentPositionMs(): Long = 0L
        fun durationMs(): Long? = null
        fun currentSpeed(): Float = PlayerTouchGestureStateMachine.DEFAULT_NORMAL_SPEED
        fun onToggleControls()
        fun onToggleLockHint()
        fun onLockedDragIntercepted() {}
        fun onTogglePlayPause()
        fun onBrightnessChanged(percent: Int)
        fun onVolumeChanged(percent: Int)
        fun onVerticalAdjustmentStarted() {}
        fun onVolumeDragStarted() {}
        fun onDragEnded()
        fun onSeekPreview(targetPositionMs: Long, durationMs: Long, deltaMs: Long, formattedLabel: String) {}
        fun onSeekCommitted(targetPositionMs: Long) {}
        fun onSeekCancelled() {}
        fun onSpeedStarted(speed: Float) {}
        fun onSpeedEnded(restoreSpeed: Float) {}
    }

    private val appContext = context.applicationContext
    private val density = context.resources.displayMetrics.density
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private val longPressTimeoutMs = ViewConfiguration.getLongPressTimeout().toLong()
    private val stateMachine = PlayerTouchGestureStateMachine(
        capabilities = capabilities,
        touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat(),
        edgeExclusionPx = PlayerTouchGestureStateMachine.EDGE_EXCLUSION_DP * density,
    ).apply {
        updateEdgeExclusionInsets(PlayerTouchGestureMath.computeEdgeExclusionInsets(density))
    }

    private var startBrightness = PlayerTouchGestureMath.DEFAULT_BRIGHTNESS
    private var startVolumeFraction = 0f
    private var lastAppliedVolume = -1
    private var maxVolume = 0
    private var volumeDragNotified = false
    private var verticalAdjustmentNotified = false

    private val longPressRunnable = Runnable {
        val action = stateMachine.onLongPressTimeout(
            isLocked = callbacks.isLocked(),
            overlayBlocking = callbacks.isOverlayBlocking(),
            currentSpeed = callbacks.currentSpeed(),
        )
        handleAction(action)
    }

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                val action = stateMachine.onSingleTap(
                    isLocked = callbacks.isLocked(),
                    overlayBlocking = callbacks.isOverlayBlocking(),
                )
                handleAction(action)
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val action = stateMachine.onDoubleTap(
                    isLocked = callbacks.isLocked(),
                    overlayBlocking = callbacks.isOverlayBlocking(),
                )
                handleAction(action)
                return true
            }
        },
    ).apply {
        // 长按统一由状态机 + Handler 仲裁，避免与 GestureDetector 内置长按冲突
        setIsLongpressEnabled(false)
    }

    @SuppressLint("ClickableViewAccessibility")
    fun attachTo(targetView: View) {
        targetView.setOnTouchListener { view, event ->
            handleTouchEvent(view, event)
        }
    }

    fun updateWindowInsets(windowInsets: WindowInsetsCompat) {
        val systemBars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
        val cutout = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout())
        val gestures = windowInsets.getInsets(WindowInsetsCompat.Type.systemGestures())
        val insets = PlayerTouchGestureMath.computeEdgeExclusionInsets(
            density = density,
            safeLeftPx = maxOf(systemBars.left, cutout.left, gestures.left),
            safeTopPx = maxOf(systemBars.top, cutout.top, gestures.top),
            safeRightPx = maxOf(systemBars.right, cutout.right, gestures.right),
            safeBottomPx = maxOf(systemBars.bottom, cutout.bottom, gestures.bottom),
        )
        stateMachine.updateEdgeExclusionInsets(insets)
    }

    fun release() {
        handler.removeCallbacks(longPressRunnable)
        val action = stateMachine.cancelActiveGesture()
        handleAction(action)
    }

    private fun handleTouchEvent(view: View, event: MotionEvent): Boolean {
        val prevKind = stateMachine.activeGesture
        if (prevKind != PlayerGestureKind.LONG_PRESS_SPEED) {
            gestureDetector.onTouchEvent(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                handler.removeCallbacks(longPressRunnable)
                volumeDragNotified = false
                verticalAdjustmentNotified = false
                startBrightness = readCurrentBrightness(appContext, window)
                maxVolume = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0
                val currentVolume = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
                lastAppliedVolume = currentVolume
                startVolumeFraction = if (maxVolume > 0) {
                    (currentVolume.toFloat() / maxVolume).coerceIn(0f, 1f)
                } else {
                    0f
                }

                val shouldScheduleLongPress = stateMachine.onDown(
                    xPx = event.x,
                    yPx = event.y,
                    viewWidthPx = view.width,
                    isLocked = callbacks.isLocked(),
                    overlayBlocking = callbacks.isOverlayBlocking(),
                    currentPositionMs = callbacks.currentPositionMs(),
                    durationMs = callbacks.durationMs(),
                    eventTimeMs = event.eventTime,
                    viewHeightPx = view.height,
                )
                if (shouldScheduleLongPress) {
                    handler.postDelayed(longPressRunnable, longPressTimeoutMs)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                val action = stateMachine.onMove(
                    xPx = event.x,
                    yPx = event.y,
                    viewWidthPx = view.width,
                    viewHeightPx = view.height,
                    isLocked = callbacks.isLocked(),
                    overlayBlocking = callbacks.isOverlayBlocking(),
                    eventTimeMs = event.eventTime,
                )
                if (!stateMachine.longPressPending) {
                    handler.removeCallbacks(longPressRunnable)
                }
                handleAction(action)
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRunnable)
                val action = stateMachine.onUpOrCancel(isCancel = event.actionMasked == MotionEvent.ACTION_CANCEL)
                handleAction(action)
            }
        }
        return true
    }

    private fun handleAction(action: PlayerGestureAction) {
        when (action) {
            PlayerGestureAction.None -> Unit
            PlayerGestureAction.ToggleControls -> callbacks.onToggleControls()
            PlayerGestureAction.ToggleLockHint -> callbacks.onToggleLockHint()
            PlayerGestureAction.LockedDragIntercepted -> callbacks.onLockedDragIntercepted()
            PlayerGestureAction.TogglePlayPause -> callbacks.onTogglePlayPause()
            is PlayerGestureAction.AdjustBrightness -> {
                notifyVerticalAdjustmentStarted()
                val next = PlayerTouchGestureMath.adjustBrightness(
                    currentBrightness = startBrightness,
                    deltaY = action.deltaY,
                    viewHeightPx = action.viewHeightPx,
                )
                val attrs = window.attributes
                attrs.screenBrightness = next
                window.attributes = attrs
                callbacks.onBrightnessChanged(PlayerTouchGestureMath.brightnessToPercent(next))
            }

            is PlayerGestureAction.AdjustVolume -> {
                notifyVerticalAdjustmentStarted()
                if (!volumeDragNotified) {
                    volumeDragNotified = true
                    callbacks.onVolumeDragStarted()
                }
                val am = audioManager
                if (am != null && maxVolume > 0) {
                    val nextFraction = PlayerTouchGestureMath.adjustVolumeFraction(
                        currentFraction = startVolumeFraction,
                        deltaY = action.deltaY,
                        viewHeightPx = action.viewHeightPx,
                    )
                    val nextIndex = PlayerTouchGestureMath.volumeFractionToStreamIndex(nextFraction, maxVolume)
                    if (nextIndex != lastAppliedVolume) {
                        lastAppliedVolume = nextIndex
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, nextIndex, 0)
                    }
                    callbacks.onVolumeChanged(PlayerTouchGestureMath.toPercent(nextFraction))
                }
            }

            is PlayerGestureAction.SeekPreview -> callbacks.onSeekPreview(
                targetPositionMs = action.targetPositionMs,
                durationMs = action.durationMs,
                deltaMs = action.deltaMs,
                formattedLabel = action.formattedLabel,
            )
            is PlayerGestureAction.SeekCommitted -> callbacks.onSeekCommitted(action.targetPositionMs)
            PlayerGestureAction.SeekCancelled -> callbacks.onSeekCancelled()
            is PlayerGestureAction.SpeedStarted -> callbacks.onSpeedStarted(action.speed)
            is PlayerGestureAction.SpeedEnded -> callbacks.onSpeedEnded(action.restoreSpeed)
            PlayerGestureAction.DragEnded -> callbacks.onDragEnded()
        }
    }

    private fun notifyVerticalAdjustmentStarted() {
        if (verticalAdjustmentNotified) return
        verticalAdjustmentNotified = true
        callbacks.onVerticalAdjustmentStarted()
    }

    companion object {
        /** 读取当前有效亮度：窗口已覆写时直接取窗口值，否则读取系统亮度并按 255/4095/8191 归一化。 */
        fun readCurrentBrightness(context: Context, window: Window): Float {
            val current = window.attributes.screenBrightness
            if (current >= 0f) {
                return current.coerceIn(
                    PlayerTouchGestureMath.MIN_BRIGHTNESS,
                    PlayerTouchGestureMath.MAX_BRIGHTNESS,
                )
            }
            val raw = runCatching {
                Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
            }.getOrDefault(-1)
            return PlayerTouchGestureMath.normalizeSystemBrightness(raw)
        }
    }
}
