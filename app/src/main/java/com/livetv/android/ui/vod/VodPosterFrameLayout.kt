package com.livetv.android.ui.vod

import android.content.Context
import android.graphics.Outline
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.R

/**
 * VOD 2:3 竖版海报容器（ui/vod）：
 * - 按宽度严格锁定 2:3 竖版比例（height = width * 3 / 2），防止固定高度导致横裁；
 * - 绑定 `@dimen/stage_radius_md` 圆角轮廓并启用 `clipToOutline`，使内部海报完整贴合圆角。
 */
class VodPosterFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    init {
        val radius = resources.getDimension(R.dimen.stage_radius_md)
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        clipToOutline = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        if (width > 0) {
            val height = (width * 3) / 2
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
            )
        } else {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
}

/**
 * VOD 网格均匀间距装饰器：各列等宽、列间与行间保持统一间距，外缘贴合父容器安全内边距。
 */
class VodGridSpacingDecoration(
    private val spanCount: Int,
    private val horizontalSpacingPx: Int,
    private val verticalSpacingPx: Int = horizontalSpacingPx,
) : RecyclerView.ItemDecoration() {

    override fun getItemOffsets(
        outRect: Rect,
        view: View,
        parent: RecyclerView,
        state: RecyclerView.State,
    ) {
        val position = parent.getChildAdapterPosition(view)
        if (position == RecyclerView.NO_POSITION || spanCount <= 0) return
        val column = position % spanCount
        outRect.left = column * horizontalSpacingPx / spanCount
        outRect.right = horizontalSpacingPx - (column + 1) * horizontalSpacingPx / spanCount
        if (position >= spanCount) {
            outRect.top = verticalSpacingPx
        }
    }
}
