package com.livetv.android.ui.shared.playerloading

/**
 * 卫衣款分层骨架的 512 × 512 逻辑舞台常量，与素材导出的 `rig_spec.json` 对齐。
 *
 * 纯 Kotlin 常量对象，供 [WhaleRigPoseEvaluator] 与 [WhaleRigView] 共用，不依赖 Android 框架。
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
    const val ARM_PIVOT_X = 18.9f
    const val ARM_PIVOT_Y = 18.3f
    const val ARM_CHOPSTICK_TIP_X = 121.5f
    const val ARM_CHOPSTICK_TIP_Y = 40.5f
    const val ARM_REST_DEG = 6f
    const val ARM_DIP_DEG = 14f
    const val ARM_EAT_DEG = -45f
    const val ARM_EAT_OFFSET_X = -10f
    const val ARM_EAT_OFFSET_Y = -4f

    const val RICE_PIVOT_X = 21f
    const val RICE_PIVOT_Y = 15.6f
    const val RICE_TIP_OFFSET_X = -4f
    const val RICE_TIP_OFFSET_Y = 5f
    const val RICE_ROTATION_RATIO = 0.35f
}
