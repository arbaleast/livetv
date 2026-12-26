package com.livetv.android.ui.shared.playerloading

/**
 * 左下角诊断日志宽度策略：
 * 不固定死在 96 dp~220 dp，而是按容器真实宽度、安全区与居中动图列计算可用空间。
 * 窄屏时允许收缩到 0，优先保证日志不侵入动图列。
 */
object PlayerLoadingDebugLogLayout {
    fun maxWidthPx(
        overlayWidthPx: Int,
        whaleWidthPx: Int,
        safeLeftPx: Int,
        startMarginPx: Int,
        gapPx: Int,
        maxWidthPx: Int,
    ): Int {
        if (overlayWidthPx <= 0 || maxWidthPx <= 0) return 0
        val columnLeft = (overlayWidthPx - whaleWidthPx) / 2
        val logStart = startMarginPx + safeLeftPx
        return (columnLeft - logStart - gapPx).coerceIn(0, maxWidthPx)
    }
}
