package com.livetv.android.domain.vod

import kotlin.math.abs

enum class VodTimelineContinuityAction {
    RESUME_AT_POSITION_WITH_NOTICE,
    RESTART_FROM_START_WITH_NOTICE,
    REQUIRE_USER_CONFIRM,
}

/**
 * 播放故障转移的时间轴证据。`identityExactMatch` 必须来自 [VodCrossSiteMatcher] 的严格
 * 作品/季/集身份结论；`sameSourceRefetch` 表示同一逻辑来源的签名重取，而非跨源转移。
 */
data class VodTimelineContinuityInput(
    val identityExactMatch: Boolean,
    val sameSourceRefetch: Boolean,
    val oldDurationMs: Long?,
    val newDurationMs: Long?,
    val positionMs: Long,
    val durationToleranceMs: Long = VodTimelineContinuityPolicy.DEFAULT_DURATION_TOLERANCE_MS,
    val timelineEvidenceVerified: Boolean = false,
)

/**
 * 时间轴续播判定纯函数。
 *
 * 总时长接近只是辅助条件，不能单独证明跨源时间轴一致；目标位置超过新资源时长时绝不
 * 返回续播动作。身份不匹配直接要求人工确认，不允许静默切换或 seek。
 */
object VodTimelineContinuityPolicy {
    const val DEFAULT_DURATION_TOLERANCE_MS: Long = 15_000L

    fun decide(input: VodTimelineContinuityInput): VodTimelineContinuityAction {
        if (!input.identityExactMatch) return VodTimelineContinuityAction.REQUIRE_USER_CONFIRM
        if (input.positionMs < 0L) return VodTimelineContinuityAction.REQUIRE_USER_CONFIRM
        if (input.positionMs == 0L) return VodTimelineContinuityAction.RESTART_FROM_START_WITH_NOTICE

        val newDuration = input.newDurationMs
        if (newDuration == null || newDuration <= 0L) {
            return VodTimelineContinuityAction.REQUIRE_USER_CONFIRM
        }
        if (input.positionMs >= newDuration) {
            return VodTimelineContinuityAction.RESTART_FROM_START_WITH_NOTICE
        }

        val oldDuration = input.oldDurationMs
        val withinTolerance = oldDuration != null &&
            oldDuration > 0L &&
            abs(oldDuration - newDuration) <= input.durationToleranceMs.coerceAtLeast(0L)

        if (input.sameSourceRefetch) {
            return if (withinTolerance) {
                VodTimelineContinuityAction.RESUME_AT_POSITION_WITH_NOTICE
            } else {
                VodTimelineContinuityAction.RESTART_FROM_START_WITH_NOTICE
            }
        }

        if (!withinTolerance) return VodTimelineContinuityAction.RESTART_FROM_START_WITH_NOTICE
        if (!input.timelineEvidenceVerified) {
            return VodTimelineContinuityAction.REQUIRE_USER_CONFIRM
        }
        return VodTimelineContinuityAction.RESUME_AT_POSITION_WITH_NOTICE
    }
}
