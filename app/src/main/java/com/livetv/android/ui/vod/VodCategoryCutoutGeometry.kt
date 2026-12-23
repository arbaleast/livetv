package com.livetv.android.ui.vod

/**
 * 影视分类胶囊栏的动态挖孔避让纯逻辑。
 *
 * 所有水平坐标都基于窗口；[tabsOriginXInWindowPx] 为未滚动时分类容器相对窗口的起点，
 * 实际可见位置会再减去 [scrollXPx]。命中顶部挖孔（含安全间距）的胶囊前只需插入一个
 * 占位宽度即可将其及后续胶囊推离挖孔区。
 */
object VodCategoryCutoutGeometry {
    data class ChipMetrics(
        val widthPx: Int,
        val marginStartPx: Int = 0,
        val marginEndPx: Int = 0,
    )

    data class CutoutBand(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    )

    data class SpacerPlacement(
        val anchorIndex: Int,
        val widthPx: Int,
    )

    fun requiredSpacer(
        chips: List<ChipMetrics>,
        tabsOriginXInWindowPx: Int,
        scrollXPx: Int,
        chipTopInWindowPx: Int,
        chipBottomInWindowPx: Int,
        bands: List<CutoutBand>,
        clearancePx: Int,
    ): SpacerPlacement? {
        if (chips.isEmpty() || chipBottomInWindowPx <= chipTopInWindowPx) return null
        if (chips.any { it.widthPx <= 0 }) return null
        val spanning = bands.filter {
            it.right > it.left && it.bottom > chipTopInWindowPx && it.top < chipBottomInWindowPx
        }
        if (spanning.isEmpty()) return null
        val clearance = clearancePx.coerceAtLeast(0)
        var cursor = tabsOriginXInWindowPx - scrollXPx
        var anchorIndex = -1
        var extraWidth = 0
        chips.forEachIndexed { index, chip ->
            val chipStart = cursor + chip.marginStartPx
            val chipEnd = chipStart + chip.widthPx
            val conflicting = spanning.filter {
                chipStart < it.right + clearance && chipEnd + clearance > it.left
            }
            var adjustedStart = chipStart
            if (conflicting.isNotEmpty()) {
                val targetStart = conflicting.maxOf { it.right } + clearance
                val needed = (targetStart - adjustedStart).coerceAtLeast(0)
                if (needed > 0) {
                    if (anchorIndex < 0) anchorIndex = index
                    extraWidth += needed
                    adjustedStart += needed
                }
            }
            cursor = adjustedStart + chip.widthPx + chip.marginEndPx
        }
        return if (anchorIndex >= 0 && extraWidth > 0) {
            SpacerPlacement(anchorIndex, extraWidth)
        } else {
            null
        }
    }
}
