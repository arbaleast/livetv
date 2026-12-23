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
 * 单次手势方向锁状态机（纯 Kotlin，可纯 JVM 单测）。
 *
 * 状态只允许从 UNDECIDED 单向进入 HORIZONTAL 或 VERTICAL；活动 pointer 切换或手势结束
 * 时整体复位，避免多指切换/CANCEL 留下旧锁定。
 */
class DirectionalScrollLockGesture(
    private val touchSlopPx: Float,
) {
    var lock: ScrollAxisLock = ScrollAxisLock.UNDECIDED
        private set
    var activePointerId: Int = NO_POINTER_ID
        private set
    private var downX: Float = 0f
    private var downY: Float = 0f

    fun begin(pointerId: Int, x: Float, y: Float) {
        activePointerId = pointerId
        downX = x
        downY = y
        lock = ScrollAxisLock.UNDECIDED
    }

    fun move(x: Float, y: Float): ScrollAxisLock {
        lock = DirectionalScrollLockPolicy.resolveNextLock(
            current = lock,
            dx = x - downX,
            dy = y - downY,
            touchSlopPx = touchSlopPx,
        )
        return lock
    }

    /** 多指切换活动 pointer：新 pointer 建立新原点，并清除上一 pointer 未完成的锁定。 */
    fun reassignPointer(pointerId: Int, x: Float, y: Float) {
        begin(pointerId, x, y)
    }

    fun cancel() {
        activePointerId = NO_POINTER_ID
        downX = 0f
        downY = 0f
        lock = ScrollAxisLock.UNDECIDED
    }

    companion object {
        const val NO_POINTER_ID: Int = -1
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
    private val gesture = DirectionalScrollLockGesture(touchSlop)
    private var parentReleased = false
    private var parentDisallowRequested = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                gesture.begin(ev.getPointerId(0), ev.x, ev.y)
                parentReleased = false
                parentDisallowRequested = true
                parent?.requestDisallowInterceptTouchEvent(true)
            }

            MotionEvent.ACTION_MOVE -> {
                val pointerIndex = ev.findPointerIndex(gesture.activePointerId)
                if (pointerIndex < 0) return false
                val lock = gesture.move(ev.getX(pointerIndex), ev.getY(pointerIndex))
                when (lock) {
                    ScrollAxisLock.HORIZONTAL -> releaseParentOnce()
                    ScrollAxisLock.VERTICAL, ScrollAxisLock.UNDECIDED ->
                        if (!parentReleased && !parentDisallowRequested) {
                            parentDisallowRequested = true
                            parent?.requestDisallowInterceptTouchEvent(true)
                        }
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val leavingIndex = ev.actionIndex
                val leavingId = ev.getPointerId(leavingIndex)
                if (leavingId == gesture.activePointerId) {
                    val newIndex = if (leavingIndex == 0) 1 else 0
                    if (newIndex < ev.pointerCount) {
                        gesture.reassignPointer(
                            ev.getPointerId(newIndex),
                            ev.getX(newIndex),
                            ev.getY(newIndex),
                        )
                    } else {
                        finishGesture()
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                finishGesture()
            }
        }
        return false
    }

    /** 横向锁定后只释放一次父级拦截；本次手势剩余周期不再申请父级拦截。 */
    private fun releaseParentOnce() {
        if (parentReleased) return
        parentReleased = true
        parentDisallowRequested = false
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    private fun finishGesture() {
        gesture.cancel()
        if (!parentReleased && parentDisallowRequested) {
            parent?.requestDisallowInterceptTouchEvent(false)
        }
        parentReleased = false
        parentDisallowRequested = false
    }
}
