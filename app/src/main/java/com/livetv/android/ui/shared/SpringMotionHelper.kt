package com.livetv.android.ui.shared

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import android.view.MotionEvent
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
    const val PRESSED_ALPHA = 0.70f
    private const val PRESS_DOWN_DURATION_MS = 70L
    private const val PRESS_UP_ALPHA_DURATION_MS = 120L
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

    /**
     * 为播控按钮挂接统一按压缩放与透明度反馈（不消费触摸事件，保留既有 ripple / state_pressed 背景）。
     *
     * 按下（`ACTION_DOWN`）缩至 [PRESSED_SCALE] 并将透明度降至 [PRESSED_ALPHA]；
     * 抬起或取消时弹性回弹至 `1.0f / 1.0f`；控件禁用或系统关闭动画时不触发插值。
     */
    @SuppressLint("ClickableViewAccessibility")
    fun attachPressFeedback(view: View) {
        var activeSprings: List<SpringAnimation> = emptyList()
        var pressed = false
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!v.isEnabled || !animationsEnabled(v.context)) {
                        pressed = false
                        return@setOnTouchListener false
                    }
                    pressed = true
                    activeSprings.forEach { it.cancel() }
                    activeSprings = emptyList()
                    v.animate().cancel()
                    v.animate()
                        .scaleX(PRESSED_SCALE)
                        .scaleY(PRESSED_SCALE)
                        .alpha(PRESSED_ALPHA)
                        .setDuration(PRESS_DOWN_DURATION_MS)
                        .start()
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!pressed) return@setOnTouchListener false
                    pressed = false
                    v.animate().cancel()
                    if (!animationsEnabled(v.context)) {
                        v.scaleX = 1f
                        v.scaleY = 1f
                        v.alpha = 1f
                        return@setOnTouchListener false
                    }
                    activeSprings.forEach { it.cancel() }
                    val scaleX = SpringAnimation(v, DynamicAnimation.SCALE_X, 1f).apply {
                        setSpring(bouncySpring(1f))
                        start()
                    }
                    val scaleY = SpringAnimation(v, DynamicAnimation.SCALE_Y, 1f).apply {
                        setSpring(bouncySpring(1f))
                        start()
                    }
                    activeSprings = listOf(scaleX, scaleY)
                    v.animate()
                        .alpha(1f)
                        .setDuration(PRESS_UP_ALPHA_DURATION_MS)
                        .start()
                }
            }
            false
        }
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
