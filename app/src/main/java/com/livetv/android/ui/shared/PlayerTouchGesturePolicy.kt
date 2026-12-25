package com.livetv.android.ui.shared

import com.livetv.android.util.PlayerTouchGestureMath
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * 移动端全局播放器共享手势能力开关（纯 Kotlin，零 Android 依赖）。
 *
 * 直播（`LIVE`）关闭寻址与倍速；点播（`VOD`）同时开启寻址与长按临时倍速。
 */
data class PlayerGestureCapabilities(
    val supportsSeek: Boolean,
    val supportsSpeed: Boolean,
) {
    companion object {
        val LIVE = PlayerGestureCapabilities(supportsSeek = false, supportsSpeed = false)
        val VOD = PlayerGestureCapabilities(supportsSeek = true, supportsSpeed = true)
    }
}

/** 当前活跃手势类型，任意时刻至多处于一种独占态。 */
enum class PlayerGestureKind {
    NONE,
    BRIGHTNESS,
    VOLUME,
    SEEK,
    LONG_PRESS_SPEED,
}

/** 手势状态机输出动作（供 Android 薄层 [PlayerTouchGestureController] 执行副作用）。 */
sealed interface PlayerGestureAction {
    data object None : PlayerGestureAction
    data object ToggleControls : PlayerGestureAction
    data object ToggleLockHint : PlayerGestureAction
    data object LockedDragIntercepted : PlayerGestureAction
    data object TogglePlayPause : PlayerGestureAction
    data class AdjustBrightness(val deltaY: Float, val viewHeightPx: Int) : PlayerGestureAction
    data class AdjustVolume(val deltaY: Float, val viewHeightPx: Int) : PlayerGestureAction
    data class SeekPreview(
        val targetPositionMs: Long,
        val durationMs: Long,
        val deltaMs: Long,
        val formattedLabel: String,
    ) : PlayerGestureAction
    data class SeekCommitted(val targetPositionMs: Long) : PlayerGestureAction
    data object SeekCancelled : PlayerGestureAction
    data class SpeedStarted(val speed: Float) : PlayerGestureAction
    data class SpeedEnded(val restoreSpeed: Float) : PlayerGestureAction
    data object DragEnded : PlayerGestureAction
}

/**
 * 移动端全局播放器手势仲裁状态机（纯 Kotlin，可纯 JVM 单测）。
 *
 * 严格执行以下契约：
 * - 单击显隐控栏、双击播放/暂停、左侧调亮度、右侧调音量（LIVE + VOD 共用）；
 * - 横向滑屏寻址仅在 `supportsSeek == true` 且时长已知时生效；松手才触发一次精确 seek；
 * - 长按临时 `2.0x` 倍速仅在 `supportsSpeed == true` 时生效；抬手或取消立即恢复原倍速；
 * - 屏幕左右边缘 `24dp` 避让系统侧滑返回；
 * - `isLocked == true` 拦截全部播放手势（仅单击允许提示解锁按钮）；
 * - 横向/纵向移动超过阈值即取消待触发长按；进入长按倍速后锁定，不误触寻址或控栏显隐。
 */
class PlayerTouchGestureStateMachine(
    val capabilities: PlayerGestureCapabilities,
    private val touchSlopPx: Float,
    private val edgeExclusionPx: Float,
    private val longPressSpeed: Float = DEFAULT_LONG_PRESS_SPEED,
) {
    var activeGesture: PlayerGestureKind = PlayerGestureKind.NONE
        private set

    var longPressPending: Boolean = false
        private set

    private var edgeExclusionInsets: PlayerTouchGestureMath.EdgeExclusionInsets =
        PlayerTouchGestureMath.EdgeExclusionInsets(
            leftPx = edgeExclusionPx,
            rightPx = edgeExclusionPx,
        )
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var lastMoveX: Float = 0f
    private var lastMoveTimeMs: Long = 0L
    private var smoothedVelocityPxPerSec: Float = 0f
    private var dragEligible: Boolean = false
    private var lockedDragNotified: Boolean = false
    private var seekStartPositionMs: Long = 0L
    private var seekDurationMs: Long = 0L
    private var currentSeekTargetMs: Long = 0L
    private var accumulatedSeekDeltaMs: Double = 0.0
    private var savedSpeed: Float = DEFAULT_NORMAL_SPEED

    fun updateEdgeExclusionInsets(insets: PlayerTouchGestureMath.EdgeExclusionInsets) {
        edgeExclusionInsets = insets
    }

    fun onDown(
        xPx: Float,
        yPx: Float,
        viewWidthPx: Int,
        isLocked: Boolean,
        overlayBlocking: Boolean,
        currentPositionMs: Long = 0L,
        durationMs: Long? = null,
        eventTimeMs: Long = 0L,
        viewHeightPx: Int = 0,
    ): Boolean {
        activeGesture = PlayerGestureKind.NONE
        downX = xPx
        downY = yPx
        lastMoveX = xPx
        lastMoveTimeMs = eventTimeMs
        smoothedVelocityPxPerSec = 0f
        lockedDragNotified = false
        seekStartPositionMs = currentPositionMs.coerceAtLeast(0L)
        seekDurationMs = durationMs?.takeIf { it > 0L } ?: 0L
        currentSeekTargetMs = seekStartPositionMs
        accumulatedSeekDeltaMs = 0.0

        if (isLocked || overlayBlocking) {
            dragEligible = false
            longPressPending = false
            return false
        }
        val inEdge = if (viewHeightPx > 0) {
            PlayerTouchGestureMath.isInEdgeExclusionZone(
                xPx = xPx,
                yPx = yPx,
                viewWidthPx = viewWidthPx,
                viewHeightPx = viewHeightPx,
                insets = edgeExclusionInsets,
            )
        } else {
            PlayerTouchGestureMath.isInEdgeExclusionZone(
                xPx = xPx,
                viewWidthPx = viewWidthPx,
                edgeExclusionPx = maxOf(edgeExclusionInsets.leftPx, edgeExclusionInsets.rightPx),
            )
        }
        dragEligible = !inEdge
        longPressPending = !inEdge && capabilities.supportsSpeed
        return longPressPending
    }

    fun onLongPressTimeout(
        isLocked: Boolean,
        overlayBlocking: Boolean,
        currentSpeed: Float = DEFAULT_NORMAL_SPEED,
    ): PlayerGestureAction {
        if (isLocked || overlayBlocking || !capabilities.supportsSpeed ||
            !longPressPending || activeGesture != PlayerGestureKind.NONE
        ) {
            longPressPending = false
            return PlayerGestureAction.None
        }
        longPressPending = false
        activeGesture = PlayerGestureKind.LONG_PRESS_SPEED
        savedSpeed = if (currentSpeed > 0f) currentSpeed else DEFAULT_NORMAL_SPEED
        return PlayerGestureAction.SpeedStarted(longPressSpeed)
    }

    fun onMove(
        xPx: Float,
        yPx: Float,
        viewWidthPx: Int,
        viewHeightPx: Int,
        isLocked: Boolean,
        overlayBlocking: Boolean,
        eventTimeMs: Long = 0L,
    ): PlayerGestureAction {
        if (overlayBlocking) {
            return cancelActiveGesture()
        }
        if (isLocked) {
            if (activeGesture != PlayerGestureKind.NONE) {
                return cancelActiveGesture()
            }
            if (!lockedDragNotified && (abs(xPx - downX) > touchSlopPx || abs(yPx - downY) > touchSlopPx)) {
                lockedDragNotified = true
                return PlayerGestureAction.LockedDragIntercepted
            }
            return PlayerGestureAction.None
        }
        if (activeGesture == PlayerGestureKind.LONG_PRESS_SPEED) {
            // 进入长按倍速后锁定，绝不误触寻址、亮度或音量
            return PlayerGestureAction.None
        }
        if (!dragEligible) return PlayerGestureAction.None

        val dx = xPx - downX
        val dy = yPx - downY
        val stepDx = xPx - lastMoveX
        val absDx = abs(dx)
        val absDy = abs(dy)

        if (eventTimeMs > lastMoveTimeMs && lastMoveTimeMs > 0L) {
            val dtSec = (eventTimeMs - lastMoveTimeMs) / 1_000f
            val instVelocity = abs(stepDx) / dtSec
            smoothedVelocityPxPerSec =
                VELOCITY_EMA_ALPHA * instVelocity + (1f - VELOCITY_EMA_ALPHA) * smoothedVelocityPxPerSec
        }
        lastMoveX = xPx
        lastMoveTimeMs = eventTimeMs

        var enteredSeekNow = false
        if (activeGesture == PlayerGestureKind.NONE) {
            if (absDx > touchSlopPx || absDy > touchSlopPx) {
                longPressPending = false
            }
            if (absDx > touchSlopPx && absDx >= absDy) {
                if (capabilities.supportsSeek && seekDurationMs > 0L && viewWidthPx > 0) {
                    activeGesture = PlayerGestureKind.SEEK
                    enteredSeekNow = true
                } else {
                    return PlayerGestureAction.None
                }
            } else if (absDy > touchSlopPx && absDy > absDx) {
                activeGesture = if (downX < viewWidthPx / 2f) {
                    PlayerGestureKind.BRIGHTNESS
                } else {
                    PlayerGestureKind.VOLUME
                }
            } else {
                return PlayerGestureAction.None
            }
        }

        return when (activeGesture) {
            PlayerGestureKind.BRIGHTNESS -> PlayerGestureAction.AdjustBrightness(dy, viewHeightPx)
            PlayerGestureKind.VOLUME -> PlayerGestureAction.AdjustVolume(dy, viewHeightPx)
            PlayerGestureKind.SEEK -> {
                if (viewWidthPx <= 0 || seekDurationMs <= 0L) return PlayerGestureAction.None
                val baseSpanMs = minOf(seekDurationMs, MAX_FULL_WIDTH_SEEK_SPAN_MS)
                val gain = computeSpeedGain(smoothedVelocityPxPerSec).toDouble()
                val incrementalDx = if (enteredSeekNow) dx.toDouble() else stepDx.toDouble()
                accumulatedSeekDeltaMs += (incrementalDx / viewWidthPx.toDouble()) * baseSpanMs.toDouble() * gain
                val targetMs = (seekStartPositionMs + accumulatedSeekDeltaMs.roundToLong())
                    .coerceIn(0L, seekDurationMs)
                currentSeekTargetMs = targetMs
                val appliedDeltaMs = targetMs - seekStartPositionMs
                PlayerGestureAction.SeekPreview(
                    targetPositionMs = targetMs,
                    durationMs = seekDurationMs,
                    deltaMs = appliedDeltaMs,
                    formattedLabel = formatSeekPreview(targetMs, appliedDeltaMs),
                )
            }
            PlayerGestureKind.LONG_PRESS_SPEED, PlayerGestureKind.NONE -> PlayerGestureAction.None
        }
    }

    fun onUpOrCancel(isCancel: Boolean): PlayerGestureAction {
        val current = activeGesture
        val target = currentSeekTargetMs
        val delta = abs(target - seekStartPositionMs)
        val restore = savedSpeed
        reset()
        return when (current) {
            PlayerGestureKind.LONG_PRESS_SPEED -> PlayerGestureAction.SpeedEnded(restore)
            PlayerGestureKind.SEEK -> if (isCancel || delta < MIN_SEEK_COMMIT_DELTA_MS) {
                PlayerGestureAction.SeekCancelled
            } else {
                PlayerGestureAction.SeekCommitted(target)
            }
            PlayerGestureKind.BRIGHTNESS, PlayerGestureKind.VOLUME -> PlayerGestureAction.DragEnded
            PlayerGestureKind.NONE -> PlayerGestureAction.None
        }
    }

    fun cancelActiveGesture(): PlayerGestureAction = onUpOrCancel(isCancel = true)

    fun onSingleTap(isLocked: Boolean, overlayBlocking: Boolean): PlayerGestureAction {
        if (activeGesture != PlayerGestureKind.NONE) return PlayerGestureAction.None
        if (overlayBlocking) return PlayerGestureAction.None
        return if (isLocked) {
            PlayerGestureAction.ToggleLockHint
        } else {
            PlayerGestureAction.ToggleControls
        }
    }

    fun onDoubleTap(isLocked: Boolean, overlayBlocking: Boolean): PlayerGestureAction {
        if (isLocked || overlayBlocking || activeGesture != PlayerGestureKind.NONE) {
            return PlayerGestureAction.None
        }
        return PlayerGestureAction.TogglePlayPause
    }

    private fun reset() {
        activeGesture = PlayerGestureKind.NONE
        longPressPending = false
        dragEligible = false
        lockedDragNotified = false
        accumulatedSeekDeltaMs = 0.0
    }

    companion object {
        const val EDGE_EXCLUSION_DP: Float = 24f
        const val DEFAULT_LONG_PRESS_SPEED: Float = 2.0f
        const val DEFAULT_NORMAL_SPEED: Float = 1.0f
        const val MAX_FULL_WIDTH_SEEK_SPAN_MS: Long = 120_000L
        const val MIN_SEEK_COMMIT_DELTA_MS: Long = 1_000L
        const val VELOCITY_EMA_ALPHA: Float = 0.35f
        const val MIN_SPEED_GAIN: Float = 1.0f
        const val MAX_SPEED_GAIN: Float = 3.0f
        const val GAIN_LOW_VELOCITY_PX_PER_SEC: Float = 300f
        const val GAIN_HIGH_VELOCITY_PX_PER_SEC: Float = 2_400f

        /**
         * 低通平滑水平速度映射至 `[1.0, 3.0]` 连续倍率（smoothstep 无阶跃突跳）。
         */
        fun computeSpeedGain(velocityPxPerSec: Float): Float {
            if (velocityPxPerSec <= GAIN_LOW_VELOCITY_PX_PER_SEC) return MIN_SPEED_GAIN
            if (velocityPxPerSec >= GAIN_HIGH_VELOCITY_PX_PER_SEC) return MAX_SPEED_GAIN
            val t = ((velocityPxPerSec - GAIN_LOW_VELOCITY_PX_PER_SEC) /
                (GAIN_HIGH_VELOCITY_PX_PER_SEC - GAIN_LOW_VELOCITY_PX_PER_SEC)).coerceIn(0f, 1f)
            val smooth = t * t * (3f - 2f * t)
            return MIN_SPEED_GAIN + (MAX_SPEED_GAIN - MIN_SPEED_GAIN) * smooth
        }

        /** 格式化滑屏寻址浮层文案，例如 `00:24:10 (+15s)` / `00:23:55 (-15s)`。 */
        fun formatSeekPreview(targetPositionMs: Long, deltaMs: Long): String {
            val totalSec = targetPositionMs.coerceAtLeast(0L) / 1_000L
            val hours = totalSec / 3_600L
            val minutes = (totalSec % 3_600L) / 60L
            val seconds = totalSec % 60L
            val deltaSec = deltaMs / 1_000L
            val sign = if (deltaSec >= 0L) "+" else "-"
            return "%02d:%02d:%02d (%s%ds)".format(hours, minutes, seconds, sign, abs(deltaSec))
        }
    }
}
