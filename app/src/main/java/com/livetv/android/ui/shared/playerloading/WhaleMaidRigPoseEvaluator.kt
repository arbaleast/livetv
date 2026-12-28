package com.livetv.android.ui.shared.playerloading

import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.sin

/**
 * 女仆款分层骨架动画的纯函数时间轴。
 *
 * 输入归一化进度，输出身体呼吸 / 咀嚼微弹、尾巴双摆、双耳小幅随动、夹饭手臂姿态与表情贴片；呆毛保持固定站姿；
 * 所有参数均可在纯 JVM 单测中验证。角度按 Android `Canvas.rotate` 约定，顺时针为正。
 */
object WhaleMaidRigPoseEvaluator {
    const val CYCLE_DURATION_MS: Long = WhaleRigPoseEvaluator.CYCLE_DURATION_MS

    private const val TWO_PI = 2f * PI.toFloat()
    private const val BREATH_AMPLITUDE = 0.008f
    private const val CHEW_BOUNCE_AMPLITUDE = 0.012f
    private const val CHEW_BOUNCE_START = 0.44f
    private const val CHEW_BOUNCE_END = 0.78f

    private const val DIP_START = 0.14f
    private const val EAT_START = 0.34f
    private const val EAT_HOLD_END = 0.42f
    private const val RETURN_END = 0.52f
    private const val CHEW_END = 0.78f
    private const val BLINK_START = 0.88f
    private const val BLINK_END = 0.94f
    private const val RICE_START = 0.16f
    private const val RICE_HIDE_START = 0.43f

    private const val EAR_LEFT_PHASE = -0.6f
    private const val EAR_RIGHT_PHASE = 0.7f

    /** 返回新姿态对象；热路径请改用 [evaluateInto] 复用实例。 */
    fun evaluate(progress: Float): WhaleRigPose = evaluateInto(progress, WhaleRigPose())

    /** 将 [progress] 对应的姿态写入 [out]，不分配新对象。 */
    fun evaluateInto(progress: Float, out: WhaleRigPose): WhaleRigPose {
        val t = normalize(progress)

        out.tailDeg = WhaleMaidRigSpec.TAIL_WAG_DEG * sin(TWO_PI * t * 2f)
        out.earLeftDeg = WhaleMaidRigSpec.EAR_TWITCH_DEG *
            sin(TWO_PI * t * 2f + EAR_LEFT_PHASE)
        out.earRightDeg = WhaleMaidRigSpec.EAR_TWITCH_DEG *
            sin(TWO_PI * t * 2f + EAR_RIGHT_PHASE)
        out.ahogeDeg = 0f
        out.bodyScaleY = 1f + BREATH_AMPLITUDE * sin(TWO_PI * t) + chewBounce(t)

        when {
            t < DIP_START -> {
                out.armDeg = smoothLerp(
                    t,
                    0f,
                    DIP_START,
                    WhaleMaidRigSpec.ARM_REST_DEG,
                    WhaleMaidRigSpec.ARM_DIP_DEG,
                )
                out.armOffsetX = 0f
                out.armOffsetY = 0f
            }
            t < EAT_START -> {
                out.armDeg = smoothLerp(
                    t,
                    DIP_START,
                    EAT_START,
                    WhaleMaidRigSpec.ARM_DIP_DEG,
                    WhaleMaidRigSpec.ARM_EAT_DEG,
                )
                out.armOffsetX = smoothLerp(
                    t,
                    DIP_START,
                    EAT_START,
                    0f,
                    WhaleMaidRigSpec.ARM_EAT_OFFSET_X,
                )
                out.armOffsetY = smoothLerp(
                    t,
                    DIP_START,
                    EAT_START,
                    0f,
                    WhaleMaidRigSpec.ARM_EAT_OFFSET_Y,
                )
            }
            t < EAT_HOLD_END -> {
                out.armDeg = WhaleMaidRigSpec.ARM_EAT_DEG
                out.armOffsetX = WhaleMaidRigSpec.ARM_EAT_OFFSET_X
                out.armOffsetY = WhaleMaidRigSpec.ARM_EAT_OFFSET_Y
            }
            t < RETURN_END -> {
                out.armDeg = smoothLerp(
                    t,
                    EAT_HOLD_END,
                    RETURN_END,
                    WhaleMaidRigSpec.ARM_EAT_DEG,
                    WhaleMaidRigSpec.ARM_REST_DEG,
                )
                out.armOffsetX = smoothLerp(
                    t,
                    EAT_HOLD_END,
                    RETURN_END,
                    WhaleMaidRigSpec.ARM_EAT_OFFSET_X,
                    0f,
                )
                out.armOffsetY = smoothLerp(
                    t,
                    EAT_HOLD_END,
                    RETURN_END,
                    WhaleMaidRigSpec.ARM_EAT_OFFSET_Y,
                    0f,
                )
            }
            else -> {
                out.armDeg = WhaleMaidRigSpec.ARM_REST_DEG
                out.armOffsetX = 0f
                out.armOffsetY = 0f
            }
        }

        out.showRice = t >= RICE_START && t < RICE_HIDE_START
        out.expression = when {
            t < DIP_START -> WhaleRigExpression.HAPPY
            t < RICE_HIDE_START -> WhaleRigExpression.EAT
            t < CHEW_END -> WhaleRigExpression.CHEW
            t < BLINK_START -> WhaleRigExpression.HAPPY
            t < BLINK_END -> WhaleRigExpression.BLINK
            else -> WhaleRigExpression.HAPPY
        }
        return out
    }

    private fun chewBounce(t: Float): Float {
        if (t < CHEW_BOUNCE_START || t >= CHEW_BOUNCE_END) return 0f
        val q = (t - CHEW_BOUNCE_START) / (CHEW_BOUNCE_END - CHEW_BOUNCE_START)
        val envelope = sin(PI.toFloat() * q).let { it * it }
        return CHEW_BOUNCE_AMPLITUDE * envelope * sin(TWO_PI * 3f * q)
    }

    private fun smoothLerp(t: Float, start: Float, end: Float, from: Float, to: Float): Float {
        if (t <= start) return from
        if (t >= end) return to
        val u = (t - start) / (end - start)
        val eased = u * u * (3f - 2f * u)
        return from + (to - from) * eased
    }

    private fun normalize(progress: Float): Float {
        if (!progress.isFinite()) return 0f
        val wrapped = progress - floor(progress)
        return if (wrapped >= 1f || wrapped < 0f) 0f else wrapped
    }
}
