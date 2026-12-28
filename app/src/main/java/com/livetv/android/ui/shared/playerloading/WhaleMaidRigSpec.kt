package com.livetv.android.ui.shared.playerloading

import com.livetv.android.R

/**
 * 女仆款分层骨架的 512 × 512 逻辑舞台常量。
 *
 * 几何锚点来自素材包 `rig_spec.json`；手臂按夹饭时的探碗、入嘴和静置拆成三个共画布槽位，
 * 槽位位置在素材导出阶段烘焙，绘制阶段只绕实测肩点旋转。供 [WhaleMaidRigPoseEvaluator]
 * 与 [WhaleRigView] 共用。
 */
object WhaleMaidRigSpec {
    const val STAGE_SIZE = 512f

    const val BASE_ANCHOR_X = 256f
    const val BASE_ANCHOR_Y = 496f

    const val TAIL_ANCHOR_X = 324f
    const val TAIL_ANCHOR_Y = 418f
    const val TAIL_PIVOT_X = 19.4f
    const val TAIL_PIVOT_Y = 106f
    const val TAIL_WAG_DEG = 10.5f

    const val EAR_LEFT_ANCHOR_X = 110f
    const val EAR_LEFT_ANCHOR_Y = 182f
    const val EAR_LEFT_PIVOT_X = 62.4f
    const val EAR_LEFT_PIVOT_Y = 19.4f
    const val EAR_RIGHT_ANCHOR_X = 345f
    const val EAR_RIGHT_ANCHOR_Y = 186f
    const val EAR_RIGHT_PIVOT_X = 15.4f
    const val EAR_RIGHT_PIVOT_Y = 20.3f
    const val EAR_TWITCH_DEG = 2.4f

    const val AHOGE_ANCHOR_X = 224f
    const val AHOGE_ANCHOR_Y = 60f
    const val AHOGE_PIVOT_X = 74.9f
    const val AHOGE_PIVOT_Y = 48.7f

    const val EXPR_LEFT = 140f
    const val EXPR_TOP = 148f

    const val ARM_ANCHOR_X = 158f
    const val ARM_ANCHOR_Y = 336f
    const val ARM_REST_DEG = 0f
    const val ARM_REST_WINDUP_DEG = 4f
    const val ARM_DIP_LOW_DEG = -6f
    const val ARM_DIP_HIGH_DEG = 2f
    const val ARM_EAT_HIGH_DEG = 8f
    const val ARM_EAT_HOLD_PEAK_DEG = 1f
    const val ARM_EAT_RETURN_DEG = 7f
    const val ARM_REST_RECOVER_DEG = -4f
    const val ARM_REST_WAVE_DEG = 1.5f

    private val ARM_REST_SPEC = ArmSlotSpec(
        resId = R.drawable.whale_maid_arm_rest,
        pivotX = 91f,
        pivotY = 106f,
        tipX = 121.4f,
        tipY = 102.8f,
    )
    private val ARM_DIP_SPEC = ArmSlotSpec(
        resId = R.drawable.whale_maid_arm_dip,
        pivotX = 91f,
        pivotY = 106f,
        tipX = 137f,
        tipY = 101f,
    )
    private val ARM_EAT_SPEC = ArmSlotSpec(
        resId = R.drawable.whale_maid_arm_eat,
        pivotX = 91f,
        pivotY = 106f,
        tipX = 154f,
        tipY = 22f,
    )

    /** 返回指定动作槽位的贴图资源与共画布几何。 */
    fun armSpec(slot: ArmSlot): ArmSlotSpec = when (slot) {
        ArmSlot.REST -> ARM_REST_SPEC
        ArmSlot.DIP -> ARM_DIP_SPEC
        ArmSlot.EAT -> ARM_EAT_SPEC
    }

    const val RICE_PIVOT_X = 20f
    const val RICE_PIVOT_Y = 14.8f
    const val RICE_TIP_OFFSET_X = -4f
    const val RICE_TIP_OFFSET_Y = -3f
    const val RICE_ROTATION_RATIO = 0.35f
}
