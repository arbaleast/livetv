package com.livetv.android.ui.shared

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import androidx.viewpager.widget.ViewPager

/**
 * 首页外层「直播 / 影视」模式切换容器：默认禁用横向手势滑动（`isUserInputEnabled = false`），
 * 仅允许点击顶栏模式胶囊切换，避免在影视海报墙内左滑误切回直播。
 */
class HomeModeViewPager @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ViewPager(context, attrs) {

    var isUserInputEnabled: Boolean = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean =
        isUserInputEnabled && super.onInterceptTouchEvent(ev)

    override fun onTouchEvent(ev: MotionEvent): Boolean =
        isUserInputEnabled && super.onTouchEvent(ev)
}
