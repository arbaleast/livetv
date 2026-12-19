package com.livetv.android.ui.mobile

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable

/**
 * 悬浮圆角暗玻璃换台侧边栏底板绘制对象（方案 A）。
 *
 * - 水平深炭暗玻璃渐变填充（80% → 86%），圆角半径由 [cornerRadiusPx] 指定；
 * - 顶部垂直衰减微高光描边（[Paint.Style.STROKE]，内缩半线宽、圆角 `R - 0.5 * strokeWidth`），
 *   严禁调用无圆角 `drawRect`，彻底消除纯黑/视频画布上的 90° 灰角残留；
 * - 所有 Paint / RectF 在构造时一次性分配，Shader 仅在 [onBoundsChange] 尺寸变化时重建，
 *   `draw()` 期间零分配。
 */
internal class FloatingDrawerSurfaceDrawable(
    private val cornerRadiusPx: Float,
    private val rimStrokeWidthPx: Float,
    private val bgStartColor: Int,
    private val bgEndColor: Int,
    private val rimTopColor: Int,
    private val rimBottomColor: Int,
) : Drawable() {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = rimStrokeWidthPx
    }
    private val bgRect = RectF()
    private val rimRect = RectF()

    private var cachedLeft = Float.NaN
    private var cachedTop = Float.NaN
    private var cachedRight = Float.NaN
    private var cachedBottom = Float.NaN

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val left = bounds.left.toFloat()
        val top = bounds.top.toFloat()
        val right = bounds.right.toFloat()
        val bottom = bounds.bottom.toFloat()
        bgRect.set(left, top, right, bottom)

        val halfStroke = rimStrokeWidthPx * 0.5f
        rimRect.set(
            left + halfStroke,
            top + halfStroke,
            right - halfStroke,
            bottom - halfStroke,
        )

        if (left != cachedLeft || top != cachedTop || right != cachedRight || bottom != cachedBottom) {
            cachedLeft = left
            cachedTop = top
            cachedRight = right
            cachedBottom = bottom
            bgPaint.shader = if (right > left) {
                LinearGradient(
                    left, 0f, right, 0f,
                    bgStartColor, bgEndColor,
                    Shader.TileMode.CLAMP,
                )
            } else {
                null
            }
            rimPaint.shader = if (bottom > top) {
                LinearGradient(
                    0f, top, 0f, bottom,
                    rimTopColor, rimBottomColor,
                    Shader.TileMode.CLAMP,
                )
            } else {
                null
            }
        }
    }

    override fun draw(canvas: Canvas) {
        if (bgRect.width() <= 0f || bgRect.height() <= 0f) return
        canvas.drawRoundRect(bgRect, cornerRadiusPx, cornerRadiusPx, bgPaint)
        if (rimRect.width() > 0f && rimRect.height() > 0f) {
            val rimRadius = (cornerRadiusPx - rimStrokeWidthPx * 0.5f).coerceAtLeast(0f)
            canvas.drawRoundRect(rimRect, rimRadius, rimRadius, rimPaint)
        }
    }

    override fun setAlpha(alpha: Int) {
        bgPaint.alpha = alpha
        rimPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        bgPaint.colorFilter = colorFilter
        rimPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
