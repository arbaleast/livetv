package com.livetv.android.ui.shared

import android.animation.ValueAnimator
import android.content.Context
import android.provider.Settings
import android.view.View
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce

/**
 * 首页与点播共用的原生弹簧动效入口。
 *
 * 所有动效在系统动画缩放为 0 时直接落到目标值，不做插值。
 */
object SpringMotionHelper {
    const val PRESSED_SCALE = 0.90f
    private const val MAX_START_VELOCITY_PX_PER_SEC = 12_000f
    private const val STIFFNESS_SOFT = SpringForce.STIFFNESS_LOW
    private const val STIFFNESS_SNAPPY = 400f

    fun animationsEnabled(context: Context): Boolean {
        if (!ValueAnimator.areAnimatorsEnabled()) return false
        val scale = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        return scale > 0f
    }

    fun springTranslationY(
        view: View,
        targetY: Float,
        startVelocityY: Float = 0f,
    ): SpringAnimation? {
        if (!animationsEnabled(view.context)) {
            view.translationY = targetY
            return null
        }
        return SpringAnimation(view, DynamicAnimation.TRANSLATION_Y, targetY).apply {
            setSpring(noBouncySpring(targetY))
            setStartVelocity(
                startVelocityY.coerceIn(
                    -MAX_START_VELOCITY_PX_PER_SEC,
                    MAX_START_VELOCITY_PX_PER_SEC,
                ),
            )
            start()
        }
    }

    fun springRotation(view: View, targetDegrees: Float): SpringAnimation? {
        if (!animationsEnabled(view.context)) {
            view.rotation = targetDegrees
            return null
        }
        return SpringAnimation(view, DynamicAnimation.ROTATION, targetDegrees).apply {
            setSpring(noBouncySpring(targetDegrees))
            start()
        }
    }

    fun pressBounce(view: View): List<SpringAnimation> {
        if (!animationsEnabled(view.context)) {
            view.scaleX = 1f
            view.scaleY = 1f
            return emptyList()
        }
        val scaleX = SpringAnimation(view, DynamicAnimation.SCALE_X, 1f).apply {
            setStartValue(PRESSED_SCALE)
            setSpring(bouncySpring(1f))
            start()
        }
        val scaleY = SpringAnimation(view, DynamicAnimation.SCALE_Y, 1f).apply {
            setStartValue(PRESSED_SCALE)
            setSpring(bouncySpring(1f))
            start()
        }
        return listOf(scaleX, scaleY)
    }

    private fun noBouncySpring(target: Float) = SpringForce(target).apply {
        setDampingRatio(SpringForce.DAMPING_RATIO_NO_BOUNCY)
        setStiffness(STIFFNESS_SOFT)
    }

    private fun bouncySpring(target: Float) = SpringForce(target).apply {
        setDampingRatio(SpringForce.DAMPING_RATIO_MEDIUM_BOUNCY)
        setStiffness(STIFFNESS_SNAPPY)
    }
}
