package com.livetv.android.ui.vod

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup

/**
 * 零依赖的轻量流式换行容器，专用于搜索历史胶囊。
 *
 * - 按可用宽度逐行排列子 View，行内与行间间距由 [horizontalSpacing] / [verticalSpacing] 指定；
 * - [maxLines] 限制展示行数（<= 0 视为不限）；折叠隐藏的胶囊仍参与测量以保证溢出判断，
 *   但不参与布局、绘制与焦点遍历；
 * - [hasOverflow] 以「自然总行数 > [collapseLineCount]」推导，与当前是否展开无关；
 * - 溢出状态变化通过 [onOverflowChanged] 异步回调，避免在测量阶段触发父布局重新 requestLayout。
 *
 * 折叠时隐藏项仍参与 onMeasure，但在 onLayout 中设为 INVISIBLE 并布局为 0 尺寸
 * （不改为 GONE，避免触发布局循环）；可见行中的 INVISIBLE 子 View 会在 onLayout 中恢复为 VISIBLE。
 */
class VodSearchFlowLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ViewGroup(context, attrs, defStyleAttr) {

    /** 行内水平间距（px）。 */
    var horizontalSpacing: Int = 0
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    /** 行间垂直间距（px）。 */
    var verticalSpacing: Int = 0
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    /** 最多展示行数；<= 0 或 [Int.MAX_VALUE] 表示不限行。 */
    var maxLines: Int = Int.MAX_VALUE
        set(value) {
            val normalized = if (value <= 0) Int.MAX_VALUE else value
            if (field != normalized) {
                field = normalized
                requestLayout()
            }
        }

    /** 判定溢出的基准行数（默认 2 行）。 */
    var collapseLineCount: Int = 2
        set(value) {
            val normalized = value.coerceAtLeast(1)
            if (field != normalized) {
                field = normalized
                requestLayout()
            }
        }

    /** 自然总行数是否超过 [collapseLineCount]（与展开态无关）。 */
    var hasOverflow: Boolean = false
        private set

    /** 最近一次测量中展示行数内的可见子 View 数量（用于删除/收起后的焦点回收）。 */
    fun visibleChildCount(): Int = visibleCount

    /** 溢出状态变化回调（主线程、异步派发）。 */
    var onOverflowChanged: ((Boolean) -> Unit)? = null
        set(value) {
            field = value
            scheduleOverflowNotify()
        }

    private val rowOfChild = ArrayList<Int>()
    private val rowHeights = ArrayList<Int>()
    private val rowTops = ArrayList<Int>()
    private var rowUsedWidth = IntArray(0)
    private var rowPlacedCount = IntArray(0)
    private var visibleCount: Int = 0
    private var notifiedOverflow: Boolean? = null
    private var overflowNotifyScheduled: Boolean = false

    override fun generateDefaultLayoutParams(): LayoutParams =
        LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)

    override fun generateLayoutParams(attrs: AttributeSet): LayoutParams = LayoutParams(context, attrs)

    override fun checkLayoutParams(p: LayoutParams?): Boolean = p != null

    override fun onViewAdded(child: View?) {
        super.onViewAdded(child)
        val capacity = childCount
        if (rowUsedWidth.size < capacity) rowUsedWidth = IntArray(capacity)
        if (rowPlacedCount.size < capacity) rowPlacedCount = IntArray(capacity)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val availableWidth = if (widthMode == MeasureSpec.UNSPECIFIED) {
            Int.MAX_VALUE
        } else {
            (widthSize - paddingLeft - paddingRight).coerceAtLeast(0)
        }

        rowOfChild.clear()
        rowHeights.clear()
        rowTops.clear()

        var rowIndex = 0
        var rowHasChild = false
        var rowWidth = 0
        var rowHeight = 0
        var widestRow = 0

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) {
                rowOfChild.add(-1)
                continue
            }
            val childWidthSpec = if (widthMode == MeasureSpec.UNSPECIFIED) {
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            } else {
                MeasureSpec.makeMeasureSpec(availableWidth, MeasureSpec.AT_MOST)
            }
            child.measure(childWidthSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            val childWidth = child.measuredWidth
            val childHeight = child.measuredHeight

            val needsWrap = rowHasChild && (
                availableWidth == Int.MAX_VALUE ||
                    rowWidth + horizontalSpacing + childWidth > availableWidth
                )
            if (needsWrap) {
                rowHeights.add(rowHeight)
                widestRow = maxOf(widestRow, rowWidth)
                rowIndex++
                rowWidth = 0
                rowHeight = 0
                rowHasChild = false
            }
            if (rowHasChild) {
                rowWidth += horizontalSpacing
            }
            rowWidth += childWidth
            rowHeight = maxOf(rowHeight, childHeight)
            rowHasChild = true
            rowOfChild.add(rowIndex)
        }
        if (rowHasChild) {
            rowHeights.add(rowHeight)
            widestRow = maxOf(widestRow, rowWidth)
        }

        val naturalRows = rowHeights.size
        val visibleRows = if (maxLines == Int.MAX_VALUE) naturalRows else minOf(naturalRows, maxLines)
        for (row in 0 until naturalRows) {
            rowUsedWidth[row] = 0
            rowPlacedCount[row] = 0
        }

        var visibleHeight = 0
        for (row in 0 until visibleRows) {
            rowTops.add(visibleHeight)
            visibleHeight += rowHeights[row]
            if (row < visibleRows - 1) visibleHeight += verticalSpacing
        }

        visibleCount = 0
        for (i in 0 until childCount) {
            val row = rowOfChild.getOrNull(i) ?: -1
            if (row >= 0 && row >= visibleRows) break
            visibleCount = i + 1
        }

        val totalWidth = when (widthMode) {
            MeasureSpec.UNSPECIFIED -> widestRow + paddingLeft + paddingRight
            else -> widthSize
        }
        val totalHeight = paddingTop + paddingBottom + visibleHeight
        setMeasuredDimension(
            resolveSize(totalWidth, widthMeasureSpec),
            resolveSize(totalHeight, heightMeasureSpec),
        )

        val overflow = naturalRows > collapseLineCount
        if (overflow != hasOverflow) hasOverflow = overflow
        scheduleOverflowNotify()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val visibleRows = if (maxLines == Int.MAX_VALUE) rowHeights.size else minOf(rowHeights.size, maxLines)

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val row = rowOfChild.getOrNull(i) ?: -1
            if (row >= visibleRows) {
                if (child.visibility != INVISIBLE) {
                    child.visibility = INVISIBLE
                }
                child.layout(0, 0, 0, 0)
                continue
            }
            if (row < 0) {
                child.layout(0, 0, 0, 0)
                continue
            }
            if (child.visibility == INVISIBLE) {
                child.visibility = VISIBLE
            }
            val gap = if (rowPlacedCount[row] > 0) horizontalSpacing else 0
            val left = paddingLeft + rowUsedWidth[row] + gap
            val childHeight = child.measuredHeight
            val rowHeight = rowHeights[row]
            val top = paddingTop + rowTops[row] + (rowHeight - childHeight) / 2
            child.layout(left, top, left + child.measuredWidth, top + childHeight)
            rowUsedWidth[row] += gap + child.measuredWidth
            rowPlacedCount[row]++
        }
    }

    override fun addFocusables(views: ArrayList<View>, direction: Int, focusableMode: Int) {
        if (descendantFocusability == FOCUS_BLOCK_DESCENDANTS) {
            if (isFocusable) views.add(this)
            return
        }
        val rows = if (maxLines == Int.MAX_VALUE) rowHeights.size else minOf(rowHeights.size, maxLines)
        for (i in 0 until visibleCount) {
            val row = rowOfChild.getOrNull(i) ?: -1
            if (row < 0 || row >= rows) continue
            val child = getChildAt(i)
            if (child.visibility == VISIBLE) {
                child.addFocusables(views, direction, focusableMode)
            }
        }
        if (isFocusable) views.add(this)
    }

    private fun scheduleOverflowNotify() {
        if (onOverflowChanged == null) return
        if (notifiedOverflow == hasOverflow || overflowNotifyScheduled) return
        overflowNotifyScheduled = true
        post {
            overflowNotifyScheduled = false
            val callback = onOverflowChanged ?: return@post
            val current = hasOverflow
            if (notifiedOverflow != current) {
                notifiedOverflow = current
                callback(current)
            }
        }
    }
}
