package com.livetv.android.ui.shared.playerloading

import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.sin

/**
 * 女仆款分层骨架动画的纯函数时间轴。
 *
 * 输入归一化进度，输出身体呼吸 / 咀嚼微弹、尾巴双摆、双耳小幅随动、三个手臂槽位的硬切姿态、
 * 表情贴片与饭团显隐；呆毛保持固定站姿。手臂槽位在导出阶段已完成位置对齐，时间轴不再叠加
 * 平移补偿，所有槽位统一绕肩部锚点旋转。角度按 Android `Canvas.rotate` 约定，顺时针为正。
 */
object WhaleMaidRigPoseEvaluator {
    const val CYCLE_DURATION_MS: Long = WhaleRigPoseEvaluator.CYCLE_DURATION_MS

    private const val TWO_PI = 2f * PI.toFloat()
    private const val BREATH_AMPLITUDE = 0.008f
    private const val CHEW_BOUNCE_AMPLITUDE = 0.012f
    private const val CHEW_BOUNCE_START = 0.44f
    private const val CHEW_BOUNCE_END = 0.78f

    private const val DIP_CUT = 0.08f
    private const val DIP_RELEASE = 0.14f
    private const val EAT_CUT = 0.22f
    private const val EAT_ARRIVE = 0.34f
    private const val EAT_HOLD_PEAK = 0.38f
    private const val EAT_RETURN = 0.42f
    private const val REST_CUT = 0.50f
    private const val REST_SETTLE = 0.62f

    private const val EAT_EXPRESSION_START = 0.28f
    private const val CHEW_END = 0.78f
    private const val BLINK_START = 0.88f
    private const val BLINK_END = 0.94f
    private const val RICE_SHOW_START = 0.14f
    private const val RICE_HIDE_START = 0.38f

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
        out.armOffsetX = 0f
        out.armOffsetY = 0f

        when {
            t < DIP_CUT -> {
                out.armSlot = ArmSlot.REST
                out.armDeg = WhaleMaidRigSpec.ARM_REST_DEG +
                    WhaleMaidRigSpec.ARM_REST_WINDUP_DEG * easeIn(t / DIP_CUT)
            }
            t < DIP_RELEASE -> {
                out.armSlot = ArmSlot.DIP
                out.armDeg = WhaleMaidRigSpec.ARM_DIP_LOW_DEG +
                    (WhaleMaidRigSpec.ARM_DIP_HIGH_DEG - WhaleMaidRigSpec.ARM_DIP_LOW_DEG) *
                    easeOut((t - DIP_CUT) / (DIP_RELEASE - DIP_CUT))
            }
            t < EAT_CUT -> {
                out.armSlot = ArmSlot.DIP
                out.armDeg = WhaleMaidRigSpec.ARM_DIP_HIGH_DEG +
                    (WhaleMaidRigSpec.ARM_DIP_LOW_DEG - WhaleMaidRigSpec.ARM_DIP_HIGH_DEG) *
                    easeIn((t - DIP_RELEASE) / (EAT_CUT - DIP_RELEASE))
            }
            t < EAT_ARRIVE -> {
                out.armSlot = ArmSlot.EAT
                out.armDeg = WhaleMaidRigSpec.ARM_EAT_HIGH_DEG +
                    (WhaleMaidRigSpec.ARM_REST_DEG - WhaleMaidRigSpec.ARM_EAT_HIGH_DEG) *
                    easeOut((t - EAT_CUT) / (EAT_ARRIVE - EAT_CUT))
            }
            t < EAT_RETURN -> {
                out.armSlot = ArmSlot.EAT
                out.armDeg = WhaleMaidRigSpec.ARM_EAT_HOLD_PEAK_DEG *
                    sin(PI.toFloat() * (t - EAT_ARRIVE) / (EAT_RETURN - EAT_ARRIVE))
            }
            t < REST_CUT -> {
                out.armSlot = ArmSlot.EAT
                out.armDeg = WhaleMaidRigSpec.ARM_EAT_RETURN_DEG *
                    easeIn((t - EAT_RETURN) / (REST_CUT - EAT_RETURN))
            }
            t < REST_SETTLE -> {
                out.armSlot = ArmSlot.REST
                out.armDeg = WhaleMaidRigSpec.ARM_REST_RECOVER_DEG +
                    (WhaleMaidRigSpec.ARM_REST_DEG - WhaleMaidRigSpec.ARM_REST_RECOVER_DEG) *
                    easeOut((t - REST_CUT) / (REST_SETTLE - REST_CUT))
            }
            else -> {
                out.armSlot = ArmSlot.REST
                out.armDeg = WhaleMaidRigSpec.ARM_REST_DEG +
                    WhaleMaidRigSpec.ARM_REST_WAVE_DEG *
                    sin(TWO_PI * (t - REST_SETTLE) / (1f - REST_SETTLE))
            }
        }

        out.showRice = t >= RICE_SHOW_START && t < RICE_HIDE_START
        out.expression = when {
            t < EAT_EXPRESSION_START -> WhaleRigExpression.HAPPY
            t < EAT_RETURN -> WhaleRigExpression.EAT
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

    private fun easeIn(u: Float): Float {
        val x = u.coerceIn(0f, 1f)
        return x * x * x
    }

    private fun easeOut(u: Float): Float {
        val x = 1f - u.coerceIn(0f, 1f)
        return 1f - x * x * x
    }

    private fun normalize(progress: Float): Float {
        if (!progress.isFinite()) return 0f
        val wrapped = progress - floor(progress)
        return if (wrapped >= 1f || wrapped < 0f) 0f else wrapped
    }
}
