package com.livetv.android.ui.shared.playerloading

import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.sin

/** 卫衣款分层骨架的四种表情贴片。 */
enum class WhaleRigExpression {
    HAPPY,
    EAT,
    CHEW,
    BLINK,
}

/**
 * 单帧骨架姿态。复用同一实例写入可避免 `onDraw` 每帧分配新对象。
 */
class WhaleRigPose {
    var bodyScaleY: Float = 1f
    var tailDeg: Float = 0f
    var ahogeDeg: Float = 0f
    var earLeftDeg: Float = 0f
    var earRightDeg: Float = 0f
    var armDeg: Float = WhaleRigSpec.ARM_REST_DEG
    var armOffsetX: Float = 0f
    var armOffsetY: Float = 0f
    var showRice: Boolean = false
    var expression: WhaleRigExpression = WhaleRigExpression.HAPPY
}

/**
 * 卫衣款骨架动画的纯函数时间轴。
 *
 * 输入归一化进度，输出身体呼吸 / 咀嚼微弹、尾巴轻摆、夹饭手臂姿态与表情贴片；呆毛保持固定站姿；
 * 所有参数均可在纯 JVM 单测中验证。角度按 Android `Canvas.rotate` 约定，顺时针为正。
 */
object WhaleRigPoseEvaluator {
    const val CYCLE_DURATION_MS: Long = 2_400L

    private const val TWO_PI = 2f * PI.toFloat()
    private const val BREATH_AMPLITUDE = 0.008f
    private const val CHEW_BOUNCE_AMPLITUDE = 0.012f
    private const val CHEW_BOUNCE_START = 0.46f
    private const val CHEW_BOUNCE_END = 0.78f

    private const val DIP_START = 0.14f
    private const val EAT_START = 0.34f
    private const val EAT_HOLD_END = 0.42f
    private const val RETURN_END = 0.52f
    private const val CHEW_END = 0.78f
    private const val BLINK_START = 0.88f
    private const val BLINK_END = 0.94f
    private const val RICE_HIDE_START = 0.40f

    /** 返回新姿态对象；热路径请改用 [evaluateInto] 复用实例。 */
    fun evaluate(progress: Float): WhaleRigPose = evaluateInto(progress, WhaleRigPose())

    /** 将 [progress] 对应的姿态写入 [out]，不分配新对象。 */
    fun evaluateInto(progress: Float, out: WhaleRigPose): WhaleRigPose {
        val t = normalize(progress)

        out.tailDeg = 11f * sin(TWO_PI * t * 2f)
        out.ahogeDeg = 0f
        out.earLeftDeg = 0f
        out.earRightDeg = 0f
        out.bodyScaleY = 1f + BREATH_AMPLITUDE * sin(TWO_PI * t) + chewBounce(t)

        when {
            t < DIP_START -> {
                out.armDeg = smoothLerp(
                    t,
                    0f,
                    DIP_START,
                    WhaleRigSpec.ARM_REST_DEG,
                    WhaleRigSpec.ARM_DIP_DEG,
                )
                out.armOffsetX = 0f
                out.armOffsetY = 0f
            }
            t < EAT_START -> {
                out.armDeg = smoothLerp(
                    t,
                    DIP_START,
                    EAT_START,
                    WhaleRigSpec.ARM_DIP_DEG,
                    WhaleRigSpec.ARM_EAT_DEG,
                )
                out.armOffsetX = smoothLerp(
                    t,
                    DIP_START,
                    EAT_START,
                    0f,
                    WhaleRigSpec.ARM_EAT_OFFSET_X,
                )
                out.armOffsetY = smoothLerp(
                    t,
                    DIP_START,
                    EAT_START,
                    0f,
                    WhaleRigSpec.ARM_EAT_OFFSET_Y,
                )
            }
            t < EAT_HOLD_END -> {
                out.armDeg = WhaleRigSpec.ARM_EAT_DEG
                out.armOffsetX = WhaleRigSpec.ARM_EAT_OFFSET_X
                out.armOffsetY = WhaleRigSpec.ARM_EAT_OFFSET_Y
            }
            t < RETURN_END -> {
                out.armDeg = smoothLerp(
                    t,
                    EAT_HOLD_END,
                    RETURN_END,
                    WhaleRigSpec.ARM_EAT_DEG,
                    WhaleRigSpec.ARM_REST_DEG,
                )
                out.armOffsetX = smoothLerp(
                    t,
                    EAT_HOLD_END,
                    RETURN_END,
                    WhaleRigSpec.ARM_EAT_OFFSET_X,
                    0f,
                )
                out.armOffsetY = smoothLerp(
                    t,
                    EAT_HOLD_END,
                    RETURN_END,
                    WhaleRigSpec.ARM_EAT_OFFSET_Y,
                    0f,
                )
            }
            else -> {
                out.armDeg = WhaleRigSpec.ARM_REST_DEG
                out.armOffsetX = 0f
                out.armOffsetY = 0f
            }
        }

        out.showRice = t >= DIP_START && t < RICE_HIDE_START
        out.expression = when {
            t < DIP_START -> WhaleRigExpression.HAPPY
            t < EAT_HOLD_END -> WhaleRigExpression.EAT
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
