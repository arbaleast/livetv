package com.livetv.android.ui.shared

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.content.ContextCompat
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.livetv.android.R
import com.livetv.android.media.VodCachedRangeProjector

/**
 * 手机 / 平板 / TV 共用 VOD 多段缓存进度条（方案 B：内存浅灰白 + 磁盘低饱和冰蓝）。
 *
 * 四层平直全圆角轨道自底向上：
 * 1. 未缓存底轨（`cb_progress_track`）
 * 2. 当前内存缓冲（`cb_vod_seek_mem_buffer`）
 * 3. 磁盘已缓存多段（`cb_vod_seek_disk_cache`，覆盖在内存缓冲之上）
 * 4. 已播进度（`cb_progress_fill`）
 * 之上叠加拖拽/预览态起点幽灵刻度与细白竖线胶囊游标。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class VodCachedSeekBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    interface Listener {
        fun onSeekPreview(
            originMs: Long,
            targetMs: Long,
            deltaMs: Long,
            isCancelled: Boolean,
            isInDiskCache: Boolean,
        )
        fun onSeekCommit(targetMs: Long)
        fun onSeekCancel(originMs: Long)
    }

    var listener: Listener? = null

    /** 宿主透传底部系统手势排除带（px），用于底缘防误触。 */
    var bottomEdgeInsetPx: Float = 0f

    private val trackHeightIdlePx = resources.getDimension(R.dimen.vod_seek_track_height_idle)
    private val trackHeightDragPx = resources.getDimension(R.dimen.vod_seek_track_height_drag)
    private val trackHeightTvFocusPx = resources.getDimension(R.dimen.vod_seek_track_height_tv_focus)
    private val thumbWidthIdlePx = resources.getDimension(R.dimen.vod_seek_thumb_width_idle)
    private val thumbHeightIdlePx = resources.getDimension(R.dimen.vod_seek_thumb_height_idle)
    private val thumbWidthActivePx = resources.getDimension(R.dimen.vod_seek_thumb_width_active)
    private val thumbHeightActivePx = resources.getDimension(R.dimen.vod_seek_thumb_height_active)
    private val thumbStrokePx = resources.getDimension(R.dimen.vod_seek_thumb_focus_stroke)
    private val originTickWidthPx = resources.getDimension(R.dimen.vod_seek_origin_tick_width)
    private val originTickHeightPx = resources.getDimension(R.dimen.vod_seek_origin_tick_height)

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.cb_progress_track)
        style = Paint.Style.FILL
    }
    private val memBufferPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.cb_vod_seek_mem_buffer)
        style = Paint.Style.FILL
    }
    private val diskCachePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.cb_vod_seek_disk_cache)
        style = Paint.Style.FILL
    }
    private val playedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.cb_progress_fill)
        style = Paint.Style.FILL
    }
    private val originTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.cb_vod_seek_origin_tick)
        style = Paint.Style.FILL
    }
    private val thumbStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.cb_vod_seek_thumb_stroke)
        style = Paint.Style.STROKE
        strokeWidth = thumbStrokePx
    }

    private val rect = RectF()
    private val touchPolicy = VodSeekTouchPolicy(
        touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat(),
        snapRadiusPx = resources.getDimension(R.dimen.vod_seek_snap_radius),
        cancelPullUpPx = resources.getDimension(R.dimen.vod_seek_cancel_pull_up),
    )

    private var durationMs: Long = 0L
    private var playedMs: Long = 0L
    private var bufferedFraction: Float = 0f
    private var diskCachedRanges: FloatArray = FloatArray(0)

    private var externalPreviewing: Boolean = false
    private var previewOriginMs: Long = 0L
    private var previewTargetMs: Long = 0L
    private var previewCancelled: Boolean = false

    private var activeVisualProgress: Float = 0f // 0f = idle, 1f = drag/focus
    private val visualHolder = FloatValueHolder(0f)
    private var visualSpring: SpringAnimation? = null

    init {
        isClickable = true
        isFocusable = true
    }

    /** 兼容既有进度读取（毫秒）。 */
    var max: Int
        get() = durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        set(value) {
            val next = value.coerceAtLeast(0).toLong()
            if (durationMs != next) {
                durationMs = next
                invalidate()
            }
        }

    var progress: Int
        get() = playedMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        set(value) {
            val next = value.coerceAtLeast(0).toLong()
            if (playedMs != next) {
                playedMs = next
                invalidate()
            }
        }

    fun setBufferedFraction(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        if (bufferedFraction != clamped) {
            bufferedFraction = clamped
            invalidate()
        }
    }

    fun setDiskCachedRanges(ranges: FloatArray) {
        if (diskCachedRanges.contentEquals(ranges)) return
        diskCachedRanges = ranges.copyOf()
        invalidate()
    }

    fun isFractionInDiskCache(fraction: Float): Boolean =
        VodCachedRangeProjector.containsFraction(diskCachedRanges, fraction)

    fun setExternalPreview(originMs: Long, targetMs: Long, active: Boolean) {
        externalPreviewing = active
        previewOriginMs = originMs.coerceAtLeast(0L)
        previewTargetMs = targetMs.coerceAtLeast(0L)
        previewCancelled = false
        animateVisualState(if (active || isFocused) 1f else 0f)
        invalidate()
    }

    fun abortTouchTracking() {
        touchPolicy.reset()
        parent?.requestDisallowInterceptTouchEvent(false)
        animateVisualState(if (externalPreviewing || isFocused) 1f else 0f)
        invalidate()
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        animateVisualState(if (gainFocus || touchPolicy.isDragging || externalPreviewing) 1f else 0f)
        invalidate()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        visualSpring?.cancel()
        visualSpring = null
        touchPolicy.reset()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || durationMs <= 0L) return false
        val trackLeft = trackLeftPx()
        val trackWidth = trackWidthPx()
        if (trackWidth <= 0f) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val startedInBottomEdge = isTouchInBottomEdgeExclusion(event.y)
                val action = touchPolicy.onDown(
                    xPx = event.x,
                    yPx = event.y,
                    trackLeftPx = trackLeft,
                    trackWidthPx = trackWidth,
                    currentPositionMs = playedMs,
                    durationMs = durationMs,
                    startedInBottomEdge = startedInBottomEdge,
                    diskCachedRanges = diskCachedRanges,
                )
                if (action is VodSeekTouchPolicy.Action.Preview) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    handleTouchPreview(action)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val action = touchPolicy.onMove(
                    xPx = event.x,
                    yPx = event.y,
                    nowMs = SystemClock.elapsedRealtime(),
                    diskCachedRanges = diskCachedRanges,
                )
                if (action is VodSeekTouchPolicy.Action.Preview) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    handleTouchPreview(action)
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                val action = touchPolicy.onUpOrCancel(isSystemCancel = event.actionMasked == MotionEvent.ACTION_CANCEL)
                animateVisualState(if (isFocused) 1f else 0f)
                when (action) {
                    is VodSeekTouchPolicy.Action.Commit -> {
                        playedMs = action.targetMs
                        previewCancelled = false
                        listener?.onSeekCommit(action.targetMs)
                    }
                    is VodSeekTouchPolicy.Action.Cancel -> {
                        previewCancelled = false
                        listener?.onSeekCancel(action.originMs)
                    }
                    else -> Unit
                }
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handleTouchPreview(action: VodSeekTouchPolicy.Action.Preview) {
        previewOriginMs = playedMs
        previewTargetMs = action.targetMs
        previewCancelled = action.isCancelled
        animateVisualState(1f)
        triggerHaptic(action.haptic)
        listener?.onSeekPreview(
            originMs = previewOriginMs,
            targetMs = action.targetMs,
            deltaMs = action.targetMs - previewOriginMs,
            isCancelled = action.isCancelled,
            isInDiskCache = action.inDiskCache,
        )
        invalidate()
    }

    private fun triggerHaptic(event: VodSeekTouchPolicy.HapticEvent) {
        when (event) {
            VodSeekTouchPolicy.HapticEvent.NONE -> Unit
            VodSeekTouchPolicy.HapticEvent.GRAB ->
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            VodSeekTouchPolicy.HapticEvent.SNAP_ORIGIN ->
                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            VodSeekTouchPolicy.HapticEvent.ENTER_DISK_CACHE -> {
                val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
                } else {
                    HapticFeedbackConstants.CLOCK_TICK
                }
                performHapticFeedback(constant)
            }
        }
    }

    private fun animateVisualState(target: Float) {
        if (!SpringMotionHelper.animationsEnabled(context)) {
            visualSpring?.cancel()
            activeVisualProgress = target
            visualHolder.value = target
            invalidate()
            return
        }
        visualSpring?.cancel()
        visualHolder.value = activeVisualProgress
        visualSpring = SpringAnimation(visualHolder).apply {
            spring = SpringForce(target).apply {
                dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
                stiffness = 400f
            }
            addUpdateListener { _, value, _ ->
                activeVisualProgress = value.coerceIn(0f, 1f)
                invalidate()
            }
            start()
        }
    }

    private val windowLocation = IntArray(2)

    /** 使用窗口坐标系判断触点是否真正落在系统底部手势排除带内，避免误伤位于底栏上方的正常进度条。 */
    private fun isTouchInBottomEdgeExclusion(localY: Float): Boolean {
        if (bottomEdgeInsetPx <= 0f) return false
        val rootHeight = rootView?.height ?: 0
        if (rootHeight <= 0) return false
        getLocationInWindow(windowLocation)
        val windowY = windowLocation[1] + localY
        return windowY >= rootHeight - bottomEdgeInsetPx
    }

    private fun trackLeftPx(): Float = paddingStart + thumbWidthActivePx / 2f + thumbStrokePx
    private fun trackRightPx(): Float = width - paddingEnd - thumbWidthActivePx / 2f - thumbStrokePx
    private fun trackWidthPx(): Float = (trackRightPx() - trackLeftPx()).coerceAtLeast(0f)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = trackLeftPx()
        val right = trackRightPx()
        val trackW = right - left
        if (trackW <= 0f) return

        val cy = height / 2f
        val targetActiveHeight = if (isFocused && !touchPolicy.isDragging) trackHeightTvFocusPx else trackHeightDragPx
        val trackH = trackHeightIdlePx + (targetActiveHeight - trackHeightIdlePx) * activeVisualProgress
        val halfH = trackH / 2f
        val radius = halfH

        val isPreviewActive = touchPolicy.isDragging || externalPreviewing
        val displayMs = if (isPreviewActive) previewTargetMs else playedMs
        val displayFraction = if (durationMs > 0L) {
            (displayMs.toDouble() / durationMs.toDouble()).toFloat().coerceIn(0f, 1f)
        } else {
            0f
        }
        val playedFraction = if (durationMs > 0L) {
            (playedMs.toDouble() / durationMs.toDouble()).toFloat().coerceIn(0f, 1f)
        } else {
            0f
        }

        // Layer 1: 未缓存底轨
        rect.set(left, cy - halfH, right, cy + halfH)
        canvas.drawRoundRect(rect, radius, radius, trackPaint)

        // Layer 2: 内存缓冲 [playedFraction, bufferedFraction]
        if (bufferedFraction > playedFraction) {
            val bStart = left + playedFraction * trackW
            val bEnd = left + bufferedFraction * trackW
            rect.set(bStart, cy - halfH, bEnd, cy + halfH)
            canvas.drawRoundRect(rect, radius, radius, memBufferPaint)
        }

        // Layer 3: 磁盘已缓存多段（叠在内存缓冲之上）
        var i = 0
        while (i + 1 < diskCachedRanges.size) {
            val s = diskCachedRanges[i].coerceIn(0f, 1f)
            val e = diskCachedRanges[i + 1].coerceIn(s, 1f)
            val segLeft = left + s * trackW
            val segRight = left + e * trackW
            if (segRight - segLeft >= 1f) {
                rect.set(segLeft, cy - halfH, segRight, cy + halfH)
                canvas.drawRoundRect(rect, radius, radius, diskCachePaint)
            }
            i += 2
        }

        // Layer 4: 已播进度 [0, displayFraction]
        val playedRight = left + displayFraction * trackW
        if (playedRight > left) {
            rect.set(left, cy - halfH, playedRight, cy + halfH)
            canvas.drawRoundRect(rect, radius, radius, playedPaint)
        }

        // 起点幽灵刻度（仅拖拽/预览态）
        if (isPreviewActive && durationMs > 0L) {
            val originFraction = (previewOriginMs.toDouble() / durationMs.toDouble()).toFloat().coerceIn(0f, 1f)
            val ox = left + originFraction * trackW
            val halfTickW = originTickWidthPx / 2f
            val halfTickH = originTickHeightPx / 2f
            rect.set(ox - halfTickW, cy - halfTickH, ox + halfTickW, cy + halfTickH)
            canvas.drawRoundRect(rect, halfTickW, halfTickW, originTickPaint)
        }

        // 最上层：细白竖线胶囊游标
        val thumbW = thumbWidthIdlePx + (thumbWidthActivePx - thumbWidthIdlePx) * activeVisualProgress
        val thumbH = thumbHeightIdlePx + (thumbHeightActivePx - thumbHeightIdlePx) * activeVisualProgress
        val tx = left + displayFraction * trackW
        rect.set(tx - thumbW / 2f, cy - thumbH / 2f, tx + thumbW / 2f, cy + thumbH / 2f)
        if (activeVisualProgress > 0.1f) {
            canvas.drawRoundRect(rect, thumbW / 2f, thumbW / 2f, thumbStrokePaint)
        }
        canvas.drawRoundRect(rect, thumbW / 2f, thumbW / 2f, playedPaint)
    }
}
