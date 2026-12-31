package com.livetv.android.ui.shared

import kotlin.math.abs

/**
 * TV 频道抽屉异步刷新后的焦点决议（纯 Kotlin，可 JVM 单测）。
 *
 * 行序列混有分组头与频道项，只有 [ChannelDrawerRow.ChannelItem] 可聚焦；
 * 目标优先级：原聚焦频道 → 当前播放频道 → 距原位置最近的有效频道行。
 */
object ChannelDrawerFocusPolicy {

    fun shouldRestoreFocus(
        drawerOpen: Boolean,
        drawerListHasFocus: Boolean,
    ): Boolean = drawerOpen && drawerListHasFocus

    fun resolveTargetIndex(
        rows: List<ChannelDrawerRow>,
        focusedChannelId: String?,
        currentChannelId: String?,
        previousFocusedIndex: Int,
    ): Int {
        val channelRows = rows.mapIndexedNotNull { index, row ->
            (row as? ChannelDrawerRow.ChannelItem)?.let { index to it.channel.id }
        }
        if (channelRows.isEmpty()) return -1
        if (!focusedChannelId.isNullOrBlank()) {
            channelRows.firstOrNull { it.second == focusedChannelId }?.let { return it.first }
        }
        if (!currentChannelId.isNullOrBlank()) {
            channelRows.firstOrNull { it.second == currentChannelId }?.let { return it.first }
        }
        val anchor = previousFocusedIndex.coerceAtLeast(0)
        return channelRows.minByOrNull { abs(it.first - anchor) }?.first ?: -1
    }
}
