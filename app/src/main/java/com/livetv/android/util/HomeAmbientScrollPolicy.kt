package com.livetv.android.util

import kotlin.math.roundToInt

/**
 * 首页 Hero 氛围层随滚动变化的位移与透明度纯策略（无 Android 依赖，可纯 JVM 单测）。
 *
 * 向下滚动时 Hero 背景以低于内容的视差速度上移，滚过 Hero 高度后、首屏结束前平滑淡出，
 * 避免氛围色块在离开视口后继续占用绘制。只接收像素数值，返回可直接套用的位移与 alpha。
 */
object HomeAmbientScrollPolicy {

    /** 默认视差系数：位移约为滚动距离的 30%。 */
    const val DEFAULT_PARALLAX_FACTOR = 0.30f

    /** 视差系数下限与上限：保证氛围层慢于内容，又不会几乎不动。 */
    const val MIN_PARALLAX_FACTOR = 0.25f
    const val MAX_PARALLAX_FACTOR = 0.35f

    /** 滚动变换结果：[translationY] 为 Y 方向位移（像素，通常为负），[alpha] 为透明度，取值 [0f, 1f]。 */
    data class AmbientTransform(
        val translationY: Int,
        val alpha: Float,
    )

    /**
     * 由滚动位置推导氛围层变换。
     *
     * 尺寸入参或 [scrollY] 非正时返回 null，避免无意义结果与除零。淡出区间为
     * `[heroHeightPx, endPx)`，其中 `endPx = maxOf(heroHeightPx, firstFoldPx)`；
     * 区间内先按剩余距离归一再用 smoothstep 平滑，得到单调递减的 alpha。
     *
     * [parallaxFactor] 非法（NaN / 无穷 / 非正）时回退到 [DEFAULT_PARALLAX_FACTOR]，
     * 否则钳到 [[MIN_PARALLAX_FACTOR], [MAX_PARALLAX_FACTOR]]。
     */
    fun transform(
        scrollY: Int,
        heroHeightPx: Int,
        firstFoldPx: Int,
        parallaxFactor: Float = 0.30f,
    ): AmbientTransform? {
        if (scrollY <= 0 || heroHeightPx <= 0 || firstFoldPx <= 0) return null

        val endPx = maxOf(heroHeightPx, firstFoldPx)
        val factor = sanitizeFactor(parallaxFactor)
        val translationY = -(scrollY * factor).roundToInt()

        val alpha = when {
            scrollY < heroHeightPx -> 1f
            scrollY >= endPx -> 0f
            else -> {
                val span = endPx - heroHeightPx
                if (span <= 0) {
                    0f
                } else {
                    val t = ((endPx - scrollY).toFloat() / span.toFloat()).coerceIn(0f, 1f)
                    smoothstep(t)
                }
            }
        }
        return AmbientTransform(translationY, alpha)
    }

    /**
     * 按视口高度推导氛围层的像素高度下界与上界，返回 `minPx to maxPx`。
     * 视口高度非正时返回 `0 to 0`；比例非法时回退默认值，且始终保证下界不大于上界。
     */
    fun ambientHeightFraction(
        viewportHeightPx: Int,
        minFraction: Float = 0.75f,
        maxFraction: Float = 0.85f,
    ): Pair<Int, Int> {
        if (viewportHeightPx <= 0) return 0 to 0
        val min = sanitizeFraction(minFraction, 0.75f)
        val max = sanitizeFraction(maxFraction, 0.85f)
        val minPx = (viewportHeightPx * minOf(min, max)).roundToInt()
        val maxPx = (viewportHeightPx * maxOf(min, max)).roundToInt()
        return minPx to maxPx
    }

    private fun sanitizeFactor(factor: Float): Float =
        if (!factor.isFinite() || factor <= 0f) {
            DEFAULT_PARALLAX_FACTOR
        } else {
            factor.coerceIn(MIN_PARALLAX_FACTOR, MAX_PARALLAX_FACTOR)
        }

    private fun sanitizeFraction(value: Float, fallback: Float): Float =
        if (!value.isFinite()) fallback else value.coerceIn(0f, 1f)

    private fun smoothstep(t: Float): Float = t * t * (3f - 2f * t)
}
