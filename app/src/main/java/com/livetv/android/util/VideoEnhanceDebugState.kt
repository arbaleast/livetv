package com.livetv.android.util

/**
 * 仅 Debug 构建生效的 FSR1 A/B 对比开关。
 *
 * 状态放在进程级对象中，便于直播与点播共用同一个“左原画 / 右增强”对比视图。
 */
object VideoEnhanceDebugState {
    @Volatile
    var splitCompareEnabled: Boolean = false
        private set

    fun toggleSplitCompare(): Boolean {
        splitCompareEnabled = !splitCompareEnabled
        return splitCompareEnabled
    }
}
