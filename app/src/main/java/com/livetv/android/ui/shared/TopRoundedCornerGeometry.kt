package com.livetv.android.ui.shared

import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * 物理屏幕顶部圆角的纯几何计算。
 *
 * 顶部圆角可视为半径 R、圆心 (R, R) 的四分之一圆。内容在窗口 y 处所在行，
 * 必须从左右边缘额外内缩 x = R - sqrt(R² - (R - y)²) 才能避开圆弧；
 * y 不小于 R（或圆角半径为 0）时圆弧不侵入该行，无需额外水平内缩。
 */
object TopRoundedCornerGeometry {
    data class HorizontalInsets(
        val leftPx: Int,
        val rightPx: Int,
    )

    fun horizontalInsets(
        topLeftRadiusPx: Int,
        topRightRadiusPx: Int,
        contentTopPx: Int,
    ): HorizontalInsets = HorizontalInsets(
        leftPx = insetForRadius(topLeftRadiusPx, contentTopPx),
        rightPx = insetForRadius(topRightRadiusPx, contentTopPx),
    )

    fun insetForRadius(radiusPx: Int, contentTopPx: Int): Int {
        if (radiusPx <= 0 || contentTopPx >= radiusPx) return 0
        val y = contentTopPx.coerceAtLeast(0).toDouble()
        val radius = radiusPx.toDouble()
        val dy = radius - y
        val dx = sqrt((radius * radius - dy * dy).coerceAtLeast(0.0))
        return ceil(radius - dx).toInt().coerceIn(0, radiusPx)
    }
}
