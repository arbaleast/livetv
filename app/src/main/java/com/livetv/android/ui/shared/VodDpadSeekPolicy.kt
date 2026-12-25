package com.livetv.android.ui.shared

/**
 * TV 端 VOD D-Pad 左右键快进/快退纯 Kotlin 状态机（与直播 `PlayerKeyPolicy` 彻底解耦）。
 *
 * - 短按（`ACTION_DOWN(repeatCount=0)` 后直接 `ACTION_UP`）：立即单次 `Commit(origin ± 10s)`；
 * - 长按（`repeatCount > 0` 或按住满 `LONG_PRESS_THRESHOLD_MS`）：进入 Preview-then-Commit，
 *   按按住时长分三档加速（`0..1.2s -> 10s`、`1.2..2.5s -> 30s`、`>= 2.5s -> 60s`），
 *   仅推进预览目标不调 `seekTo`，松键时单次 `Commit(targetMs)`；
 * - 预览态按 `BACK` 或失焦取消：消耗返回键并 `Cancel(originMs)` 回原点，不退出播放页。
 */
class VodDpadSeekPolicy {

    sealed interface State {
        data object Idle : State
        data class Previewing(
            val originMs: Long,
            val targetMs: Long,
            val holdStartMs: Long,
            val direction: Int,
            val stepMs: Long,
        ) : State
    }

    sealed interface Action {
        data object None : Action
        data class Preview(val originMs: Long, val targetMs: Long, val deltaMs: Long) : Action
        data class Commit(val targetMs: Long) : Action
        data class Cancel(val originMs: Long) : Action
    }

    var state: State = State.Idle
        private set

    private var pendingOriginMs: Long = 0L
    private var pendingDirection: Int = 0
    private var pendingDownAtMs: Long = 0L
    private var pendingDurationMs: Long = 0L
    private var hasPendingShortPress: Boolean = false

    fun onDpadDown(
        direction: Int,
        repeatCount: Int,
        nowMs: Long,
        currentPositionMs: Long,
        durationMs: Long,
    ): Action {
        if (durationMs <= 0L || (direction != -1 && direction != 1)) return Action.None
        val clampedOrigin = currentPositionMs.coerceIn(0L, durationMs)
        val currentState = state

        if (currentState is State.Previewing) {
            val sameDir = currentState.direction == direction
            val holdStart = if (sameDir) currentState.holdStartMs else nowMs
            val holdDuration = (nowMs - holdStart).coerceAtLeast(0L)
            val step = stepForHoldDuration(holdDuration)
            val nextTarget = (currentState.targetMs + direction * step).coerceIn(0L, durationMs)
            state = State.Previewing(
                originMs = currentState.originMs,
                targetMs = nextTarget,
                holdStartMs = holdStart,
                direction = direction,
                stepMs = step,
            )
            return Action.Preview(
                originMs = currentState.originMs,
                targetMs = nextTarget,
                deltaMs = nextTarget - currentState.originMs,
            )
        }

        if (repeatCount == 0 && !hasPendingShortPress) {
            pendingOriginMs = clampedOrigin
            pendingDirection = direction
            pendingDownAtMs = nowMs
            pendingDurationMs = durationMs
            hasPendingShortPress = true
            return Action.None
        }

        // 进入长按 Preview-then-Commit 模式
        val holdStart = if (hasPendingShortPress && pendingDirection == direction) pendingDownAtMs else nowMs
        val origin = if (hasPendingShortPress) pendingOriginMs else clampedOrigin
        hasPendingShortPress = false
        val holdDuration = (nowMs - holdStart).coerceAtLeast(0L)
        val step = stepForHoldDuration(holdDuration)
        val nextTarget = (origin + direction * step).coerceIn(0L, durationMs)
        state = State.Previewing(
            originMs = origin,
            targetMs = nextTarget,
            holdStartMs = holdStart,
            direction = direction,
            stepMs = step,
        )
        return Action.Preview(originMs = origin, targetMs = nextTarget, deltaMs = nextTarget - origin)
    }

    fun onDpadUp(direction: Int, nowMs: Long): Action {
        val currentState = state
        if (currentState is State.Previewing) {
            val target = currentState.targetMs
            reset()
            return Action.Commit(target)
        }
        if (hasPendingShortPress && pendingDirection == direction) {
            val holdDuration = (nowMs - pendingDownAtMs).coerceAtLeast(0L)
            val step = if (holdDuration >= LONG_PRESS_THRESHOLD_MS) {
                stepForHoldDuration(holdDuration)
            } else {
                STEP_TIER_1_MS
            }
            val target = (pendingOriginMs + direction * step).coerceIn(0L, pendingDurationMs)
            reset()
            return Action.Commit(target)
        }
        return Action.None
    }

    /** 返回键或失焦取消：仅在 Previewing 态消费并返回 Cancel(originMs)。 */
    fun onCancel(): Action {
        val currentState = state
        reset()
        return if (currentState is State.Previewing) {
            Action.Cancel(currentState.originMs)
        } else {
            Action.None
        }
    }

    fun reset() {
        state = State.Idle
        hasPendingShortPress = false
        pendingOriginMs = 0L
        pendingDirection = 0
        pendingDownAtMs = 0L
        pendingDurationMs = 0L
    }

    companion object {
        const val LONG_PRESS_THRESHOLD_MS: Long = 300L
        const val TIER_2_HOLD_MS: Long = 1_200L
        const val TIER_3_HOLD_MS: Long = 2_500L
        const val STEP_TIER_1_MS: Long = 10_000L
        const val STEP_TIER_2_MS: Long = 30_000L
        const val STEP_TIER_3_MS: Long = 60_000L

        fun stepForHoldDuration(holdDurationMs: Long): Long = when {
            holdDurationMs >= TIER_3_HOLD_MS -> STEP_TIER_3_MS
            holdDurationMs >= TIER_2_HOLD_MS -> STEP_TIER_2_MS
            else -> STEP_TIER_1_MS
        }
    }
}
