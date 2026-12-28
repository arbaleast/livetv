package com.livetv.android.ui.shared.playerloading

/**
 * 女仆款分层骨架的 512 × 512 逻辑舞台常量。
 *
 * 几何锚点来自素材包 `rig_spec.json`；抬筷入口偏移按实机预览微调，使筷尖米饭落在张开的嘴边。
 * 纯 Kotlin 常量对象，供 [WhaleMaidRigPoseEvaluator] 与 [WhaleRigView] 共用，不依赖 Android 框架。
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
    const val ARM_PIVOT_X = 66.7f
    const val ARM_PIVOT_Y = 74.2f
    const val ARM_CHOPSTICK_TIP_X = 97.4f
    const val ARM_CHOPSTICK_TIP_Y = 70.8f
    const val ARM_REST_DEG = 0f
    const val ARM_DIP_DEG = 8f
    const val ARM_EAT_DEG = -28f
    const val ARM_EAT_OFFSET_X = 45f
    const val ARM_EAT_OFFSET_Y = -66f

    const val RICE_PIVOT_X = 20f
    const val RICE_PIVOT_Y = 14.8f
    const val RICE_TIP_OFFSET_X = -4f
    const val RICE_TIP_OFFSET_Y = -3f
    const val RICE_ROTATION_RATIO = 0.35f
}
