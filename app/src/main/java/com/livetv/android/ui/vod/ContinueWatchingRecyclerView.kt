package com.livetv.android.ui.vod

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 继续观看横滑条专用 RecyclerView：保留自身横向滚动，同时把识别出的竖向拖动转发给
 * 下方当前分类海报网格，避免 AppBarLayout / ViewPager2 截走竖向手势。
 */
class ContinueWatchingRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : RecyclerView(context, attrs, defStyleAttr) {

    var onVerticalDrag: ((Int) -> Unit)? = null
    var onVerticalDragStart: (() -> Unit)? = null
    var onVerticalDragEnd: (() -> Unit)? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var startX = 0f
    private var startY = 0f
    private var lastY = 0f
    private var draggingVertically = false
    private var dragStarted = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean =
        draggingVertically || super.onInterceptTouchEvent(ev)

    override fun onTouchEvent(ev: MotionEvent): Boolean =
        if (draggingVertically) true else super.onTouchEvent(ev)

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val action = ev.actionMasked
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = ev.x
                startY = ev.y
                lastY = ev.y
                draggingVertically = false
                dragStarted = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - startX
                val dy = ev.y - startY
                if (!draggingVertically && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                    draggingVertically = abs(dy) > abs(dx)
                    if (!dragStarted) {
                        dragStarted = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                        if (draggingVertically) onVerticalDragStart?.invoke()
                    }
                }
                if (draggingVertically) {
                    val delta = (lastY - ev.y).roundToInt()
                    if (delta != 0) onVerticalDrag?.invoke(delta)
                    lastY = ev.y
                }
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                if (dragStarted) {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (draggingVertically) onVerticalDragEnd?.invoke()
                }
                dragStarted = false
            }
        }
        val handled = super.dispatchTouchEvent(ev)
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            draggingVertically = false
        }
        return handled
    }
}
