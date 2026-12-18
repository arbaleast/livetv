package com.livetv.android.util

/** TV 升级弹窗底部按钮，按布局从左到右排序。 */
enum class TvUpdateButton {
    IGNORE,
    LATER,
    PRIMARY,
}

/**
 * TV 升级弹窗按钮焦点链路策略（纯 Kotlin，可纯 JVM 单测）。
 *
 * 按当前真实可见且可聚焦的按钮计算从左到右的有序集合与左右邻接关系：
 * - 边界按钮的对应方向指向自身，阻止 D-Pad 逃向窗口外；
 * - 相邻按钮显式互指，保证任意可见按钮都能沿左右方向到达；
 * - 不可见或不可聚焦的按钮不进入集合，旧链路不会残留到已消失的按钮上。
 */
object TvUpdateFocusPolicy {

    data class Neighbors(val left: TvUpdateButton, val right: TvUpdateButton)

    fun focusOrder(
        ignoreFocusable: Boolean,
        primaryFocusable: Boolean,
        laterFocusable: Boolean = true,
    ): List<TvUpdateButton> = buildList {
        if (ignoreFocusable) add(TvUpdateButton.IGNORE)
        if (laterFocusable) add(TvUpdateButton.LATER)
        if (primaryFocusable) add(TvUpdateButton.PRIMARY)
    }

    fun horizontalNeighbors(
        order: List<TvUpdateButton>,
    ): Map<TvUpdateButton, Neighbors> {
        if (order.isEmpty()) return emptyMap()
        return order.mapIndexed { index, button ->
            val left = order.getOrElse(index - 1) { button }
            val right = order.getOrElse(index + 1) { button }
            button to Neighbors(left = left, right = right)
        }.toMap()
    }
}
