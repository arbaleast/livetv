package com.livetv.android.ui.shared

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * 方向锁定手势裁决（纯 Kotlin，可纯 JVM 单测）。
 *
 * 仅当明确横向滑动（`|dx| > |dy| * HORIZONTAL_BIAS && |dx| > touchSlop`）时允许父级 `ViewPager2`
 * 拦截切 Tab；纵向或轻微斜角滑动即使子列表已到顶/到底，也在本次手势剩余周期内锁定为纵向，
 * 阻止父级 `ViewPager2` 抢占事件误切相邻 Tab。
 */
enum class ScrollAxisLock {
    UNDECIDED,
    HORIZONTAL,
    VERTICAL,
}

object DirectionalScrollLockPolicy {
    const val HORIZONTAL_BIAS = 1.5f

    fun resolveNextLock(
        current: ScrollAxisLock,
        dx: Float,
        dy: Float,
        touchSlopPx: Float,
    ): ScrollAxisLock {
        if (current != ScrollAxisLock.UNDECIDED) return current
        val absDx = abs(dx)
        val absDy = abs(dy)
        if (absDx <= touchSlopPx && absDy <= touchSlopPx) return ScrollAxisLock.UNDECIDED
        return if (absDx > absDy * HORIZONTAL_BIAS && absDx > touchSlopPx) {
            ScrollAxisLock.HORIZONTAL
        } else {
            ScrollAxisLock.VERTICAL
        }
    }
}

/**
 * 包裹可纵向滚动列表的方向锁定容器：在 `ACTION_MOVE` 超过 `touchSlop` 时锁定手势轴向，
 * 防止列表滚到顶/底后继续带轻微斜角滑动误触外层 `ViewPager2` 切换分类 Tab。
 */
class DirectionalScrollLockHost @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var downX = 0f
    private var downY = 0f
    private var lock = ScrollAxisLock.UNDECIDED

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                lock = ScrollAxisLock.UNDECIDED
                parent?.requestDisallowInterceptTouchEvent(true)
            }

            MotionEvent.ACTION_MOVE -> {
                lock = DirectionalScrollLockPolicy.resolveNextLock(
                    current = lock,
                    dx = ev.x - downX,
                    dy = ev.y - downY,
                    touchSlopPx = touchSlop,
                )
                when (lock) {
                    ScrollAxisLock.HORIZONTAL -> parent?.requestDisallowInterceptTouchEvent(false)
                    ScrollAxisLock.VERTICAL, ScrollAxisLock.UNDECIDED ->
                        parent?.requestDisallowInterceptTouchEvent(true)
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                lock = ScrollAxisLock.UNDECIDED
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return false
    }
}
