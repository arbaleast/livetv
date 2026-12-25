package com.livetv.android.ui.shared

import com.livetv.android.media.VodCachedRangeProjector
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * 移动端 VOD 进度条触控交互纯 Kotlin 状态机（零 Android View 依赖）。
 *
 * 覆盖：
 * - 底缘防误触（`startedInBottomEdge == true` 时需横向 `|dx| >= touchSlopPx` 才进入拖拽）；
 * - 原点幽灵刻度磁吸（`|x - originX| <= snapRadiusPx`）与上拉取消（`originY - y >= cancelPullUpPx`）；
 * - 三级节流触感（`GRAB`、`SNAP_ORIGIN`、`ENTER_DISK_CACHE` 300ms 冷却防连震）。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class VodSeekTouchPolicy(
    private val touchSlopPx: Float,
    private val snapRadiusPx: Float,
    private val cancelPullUpPx: Float,
    private val diskCacheHapticCooldownMs: Long = DISK_CACHE_HAPTIC_COOLDOWN_MS,
) {

    enum class HapticEvent {
        NONE,
        GRAB,
        SNAP_ORIGIN,
        ENTER_DISK_CACHE,
    }

    sealed interface Action {
        data object None : Action
        data class Preview(
            val targetMs: Long,
            val targetFraction: Float,
            val isCancelled: Boolean,
            val inDiskCache: Boolean,
            val haptic: HapticEvent,
        ) : Action
        data class Commit(val targetMs: Long) : Action
        data class Cancel(val originMs: Long) : Action
    }

    var isDragging: Boolean = false
        private set

    var isCancelled: Boolean = false
        private set

    private var active: Boolean = false
    private var waitingBottomEdgeSlop: Boolean = false
    private var hasDraggedAway: Boolean = false
    private var downX: Float = 0f
    private var originX: Float = 0f
    private var originY: Float = 0f
    private var originMs: Long = 0L
    private var originFraction: Float = 0f
    private var durationMs: Long = 0L
    private var trackLeftPx: Float = 0f
    private var trackWidthPx: Float = 0f
    private var currentTargetMs: Long = 0L
    private var wasInDiskCache: Boolean = false
    private var lastDiskCacheHapticMs: Long = Long.MIN_VALUE

    fun onDown(
        xPx: Float,
        yPx: Float,
        trackLeftPx: Float,
        trackWidthPx: Float,
        currentPositionMs: Long,
        durationMs: Long,
        startedInBottomEdge: Boolean,
        diskCachedRanges: FloatArray = FloatArray(0),
    ): Action {
        reset()
        if (durationMs <= 0L || trackWidthPx <= 0f) return Action.None
        this.active = true
        this.downX = xPx
        this.originY = yPx
        this.trackLeftPx = trackLeftPx
        this.trackWidthPx = trackWidthPx
        this.durationMs = durationMs
        this.originMs = currentPositionMs.coerceIn(0L, durationMs)
        this.originFraction = (this.originMs.toDouble() / durationMs.toDouble()).toFloat().coerceIn(0f, 1f)
        this.originX = trackLeftPx + this.originFraction * trackWidthPx
        this.currentTargetMs = this.originMs
        this.wasInDiskCache = VodCachedRangeProjector.containsFraction(diskCachedRanges, this.originFraction)

        if (startedInBottomEdge) {
            waitingBottomEdgeSlop = true
            isDragging = false
            return Action.None
        }
        return enterDragging(xPx, diskCachedRanges)
    }

    fun onMove(
        xPx: Float,
        yPx: Float,
        nowMs: Long,
        diskCachedRanges: FloatArray = FloatArray(0),
    ): Action {
        if (!active || durationMs <= 0L || trackWidthPx <= 0f) return Action.None
        if (waitingBottomEdgeSlop) {
            if (abs(xPx - downX) < touchSlopPx) return Action.None
            waitingBottomEdgeSlop = false
            return enterDragging(xPx, diskCachedRanges)
        }
        if (!isDragging) return Action.None

        val pullUp = originY - yPx
        if (!hasDraggedAway && (abs(xPx - downX) >= touchSlopPx || abs(xPx - originX) > snapRadiusPx)) {
            hasDraggedAway = true
        }
        val nearOrigin = hasDraggedAway && abs(xPx - originX) <= snapRadiusPx
        val nowCancelled = nearOrigin || pullUp >= cancelPullUpPx
        val prevCancelled = isCancelled
        isCancelled = nowCancelled

        val targetFraction = if (nowCancelled) {
            originFraction
        } else {
            ((xPx - trackLeftPx) / trackWidthPx).coerceIn(0f, 1f)
        }
        val targetMs = if (nowCancelled) {
            originMs
        } else {
            (targetFraction.toDouble() * durationMs.toDouble()).roundToLong().coerceIn(0L, durationMs)
        }
        currentTargetMs = targetMs

        val nowInDiskCache = VodCachedRangeProjector.containsFraction(diskCachedRanges, targetFraction)
        val haptic = when {
            !prevCancelled && nowCancelled -> HapticEvent.SNAP_ORIGIN
            !nowCancelled && !wasInDiskCache && nowInDiskCache &&
                (lastDiskCacheHapticMs == Long.MIN_VALUE || nowMs - lastDiskCacheHapticMs >= diskCacheHapticCooldownMs) -> {
                lastDiskCacheHapticMs = nowMs
                HapticEvent.ENTER_DISK_CACHE
            }
            else -> HapticEvent.NONE
        }
        wasInDiskCache = nowInDiskCache

        return Action.Preview(
            targetMs = targetMs,
            targetFraction = targetFraction,
            isCancelled = nowCancelled,
            inDiskCache = nowInDiskCache,
            haptic = haptic,
        )
    }

    fun onUpOrCancel(isSystemCancel: Boolean): Action {
        if (!active) return Action.None
        val wasDragging = isDragging
        val cancelled = isCancelled || isSystemCancel
        val orig = originMs
        val target = currentTargetMs
        reset()
        if (!wasDragging) return Action.None
        return if (cancelled) Action.Cancel(orig) else Action.Commit(target)
    }

    fun reset() {
        active = false
        isDragging = false
        isCancelled = false
        waitingBottomEdgeSlop = false
        hasDraggedAway = false
        downX = 0f
        originX = 0f
        originY = 0f
        originMs = 0L
        originFraction = 0f
        durationMs = 0L
        trackLeftPx = 0f
        trackWidthPx = 0f
        currentTargetMs = 0L
        wasInDiskCache = false
        lastDiskCacheHapticMs = Long.MIN_VALUE
    }

    private fun enterDragging(xPx: Float, diskCachedRanges: FloatArray): Action.Preview {
        isDragging = true
        isCancelled = false
        hasDraggedAway = abs(xPx - originX) > snapRadiusPx
        val targetFraction = ((xPx - trackLeftPx) / trackWidthPx).coerceIn(0f, 1f)
        val targetMs = (targetFraction.toDouble() * durationMs.toDouble()).roundToLong().coerceIn(0L, durationMs)
        currentTargetMs = targetMs
        wasInDiskCache = VodCachedRangeProjector.containsFraction(diskCachedRanges, targetFraction)
        return Action.Preview(
            targetMs = targetMs,
            targetFraction = targetFraction,
            isCancelled = false,
            inDiskCache = wasInDiskCache,
            haptic = HapticEvent.GRAB,
        )
    }

    companion object {
        const val DISK_CACHE_HAPTIC_COOLDOWN_MS: Long = 300L
    }
}
