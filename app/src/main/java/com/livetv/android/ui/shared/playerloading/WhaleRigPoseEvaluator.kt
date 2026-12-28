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
    var armSlot: ArmSlot = ArmSlot.REST
    var armDeg: Float = 0f
    var armOffsetX: Float = 0f
    var armOffsetY: Float = 0f
    var showRice: Boolean = false
    var expression: WhaleRigExpression = WhaleRigExpression.HAPPY
}

/**
 * 卫衣款骨架动画的纯函数时间轴。
 *
 * 输入归一化进度，输出身体呼吸 / 咀嚼微弹、尾巴轻摆、三槽位手臂、米饭与表情贴片；
 * 手臂槽位在素材导出阶段完成位置对齐，时间轴只在相位边界硬切，不再叠加旋转或平移补偿；
 * 呆毛保持固定站姿。所有参数均可在纯 JVM 单测中验证。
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

        out.armSlot = when {
            t < DIP_START -> ArmSlot.REST
            t < EAT_START -> ArmSlot.DIP
            t < RETURN_END -> ArmSlot.EAT
            else -> ArmSlot.REST
        }
        out.armDeg = 0f
        out.armOffsetX = 0f
        out.armOffsetY = 0f
        out.tailDeg = 11f * sin(TWO_PI * t * 2f)
        out.ahogeDeg = 0f
        out.earLeftDeg = 0f
        out.earRightDeg = 0f
        out.bodyScaleY = 1f + BREATH_AMPLITUDE * sin(TWO_PI * t) + chewBounce(t)

        out.showRice = t >= EAT_START && t < RICE_HIDE_START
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

    private fun normalize(progress: Float): Float {
        if (!progress.isFinite()) return 0f
        val wrapped = progress - floor(progress)
        return if (wrapped >= 1f || wrapped < 0f) 0f else wrapped
    }
}
