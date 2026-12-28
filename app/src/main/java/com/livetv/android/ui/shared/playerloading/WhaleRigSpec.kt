package com.livetv.android.ui.shared.playerloading

import com.livetv.android.R

/**
 * 卫衣款分层骨架的 512 × 512 逻辑舞台常量，与素材导出的 `rig_spec.json` 对齐。
 *
 * 供 [WhaleRigPoseEvaluator] 与 [WhaleRigView] 共用；手臂以 REST / DIP / EAT 三个
 * 共画布槽位接入公共 [ArmSlotSpec]，槽位位置在素材导出阶段烘焙，绘制阶段不再叠加
 * 平移或角度补偿。
 */
object WhaleRigSpec {
    const val STAGE_SIZE = 512f

    const val BASE_ANCHOR_X = 256f
    const val BASE_ANCHOR_Y = 496f

    const val TAIL_ANCHOR_X = 314f
    const val TAIL_ANCHOR_Y = 424f
    const val TAIL_PIVOT_X = 17.3f
    const val TAIL_PIVOT_Y = 74.9f

    const val AHOGE_ANCHOR_X = 238f
    const val AHOGE_ANCHOR_Y = 56f
    const val AHOGE_PIVOT_X = 16.2f
    const val AHOGE_PIVOT_Y = 50.7f

    const val EXPR_LEFT = 136f
    const val EXPR_TOP = 148f

    const val ARM_ANCHOR_X = 146f
    const val ARM_ANCHOR_Y = 316f

    private val ARM_REST_SPEC = ArmSlotSpec(
        resId = R.drawable.whale_rig_arm_rest,
        pivotX = 56f,
        pivotY = 68f,
        tipX = 95f,
        tipY = 79f,
    )
    private val ARM_DIP_SPEC = ArmSlotSpec(
        resId = R.drawable.whale_rig_arm_dip,
        pivotX = 56f,
        pivotY = 68f,
        tipX = 92f,
        tipY = 80f,
    )
    private val ARM_EAT_SPEC = ArmSlotSpec(
        resId = R.drawable.whale_rig_arm_eat,
        pivotX = 56f,
        pivotY = 68f,
        tipX = 121f,
        tipY = 14f,
    )

    /** 返回指定动作槽位的贴图资源与共画布几何。 */
    fun armSpec(slot: ArmSlot): ArmSlotSpec = when (slot) {
        ArmSlot.REST -> ARM_REST_SPEC
        ArmSlot.DIP -> ARM_DIP_SPEC
        ArmSlot.EAT -> ARM_EAT_SPEC
    }

    const val RICE_PIVOT_X = 24.2f
    const val RICE_PIVOT_Y = 20.3f
    const val RICE_TIP_OFFSET_X = -5.8f
    const val RICE_TIP_OFFSET_Y = -2.7f
    const val RICE_ROTATION_RATIO = 0.35f
}
