package com.livetv.android.ui.vod

import android.content.Context
import android.util.AttributeSet
import androidx.recyclerview.widget.RecyclerView

/**
 * 继续观看 Hero 的横向 Carousel RecyclerView。
 *
 * 保留独立类型以便布局/样式复用，但不再承担纵向手势转发：
 * 横向拖动由 Carousel 自己处理；纵向拖动由父级 AppBarLayout.Behavior 直接折叠/展开，
 * 不再通过手动 nested-scroll relay 驱动海报列表。
 */
class ContinueWatchingRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : RecyclerView(context, attrs, defStyleAttr)
