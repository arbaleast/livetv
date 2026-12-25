package com.livetv.android.ui.mobile

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.annotation.ColorRes
import androidx.core.content.ContextCompat
import com.livetv.android.R
import com.livetv.android.data.cache.AppCacheManager

/**
 * 缓存管理一、二级页共用的多段圆角占比条。
 *
 * - 总览模式（`totalCapacityBytes == null`）：复用 [AppCacheManager.computeSegmentFractions] 按真实字节比例切分整条轨道；
 * - 详情配额模式（`totalCapacityBytes > 0`）：分母取 `maxOf(totalCapacityBytes, totalUsedBytes)`，依次绘制活跃 + 可回收 + 剩余暗底轨。
 */
class CacheUsageBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    data class Segment(
        val bytes: Long,
        @ColorRes val colorRes: Int,
    )

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.mobile_cache_bar_track)
        style = Paint.Style.FILL
    }
    private val segmentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val cornerRadiusPx = resources.getDimension(R.dimen.mobile_cache_bar_radius)
    private val gapPx = resources.displayMetrics.density // 1dp 微缝
    private val clipPath = Path()
    private val boundsRect = RectF()

    private var segments: List<Segment> = emptyList()
    private var totalCapacityBytes: Long? = null

    fun setData(segments: List<Segment>, totalCapacityBytes: Long? = null) {
        if (this.segments == segments && this.totalCapacityBytes == totalCapacityBytes) return
        this.segments = segments
        this.totalCapacityBytes = totalCapacityBytes
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        boundsRect.set(0f, 0f, w, h)
        clipPath.reset()
        clipPath.addRoundRect(boundsRect, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)

        val save = canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawRect(boundsRect, trackPaint)

        val cap = totalCapacityBytes
        val fractions = if (cap != null && cap > 0L) {
            val totalUsed = segments.sumOf { it.bytes.coerceAtLeast(0L) }
            val denom = maxOf(cap, totalUsed).coerceAtLeast(1L)
            FloatArray(segments.size) { i ->
                val b = segments[i].bytes.coerceAtLeast(0L)
                if (b == 0L) 0f else maxOf(
                    (b.toDouble() / denom.toDouble()).toFloat(),
                    if (totalUsed > 0L) 0.02f else 0f,
                )
            }
        } else {
            AppCacheManager.computeSegmentFractions(segments.map { it.bytes })
        }

        var cursorX = 0f
        for (i in segments.indices) {
            val frac = fractions.getOrElse(i) { 0f }
            if (frac <= 0f) continue
            val segW = (frac * w).coerceAtMost(w - cursorX)
            if (segW <= 0f) continue
            segmentPaint.color = ContextCompat.getColor(context, segments[i].colorRes)
            val right = (cursorX + segW - gapPx).coerceAtLeast(cursorX + 1f).coerceAtMost(w)
            canvas.drawRect(cursorX, 0f, right, h, segmentPaint)
            cursorX = (cursorX + segW).coerceAtMost(w)
            if (cursorX >= w) break
        }
        canvas.restoreToCount(save)
    }
}
