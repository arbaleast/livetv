package com.livetv.android.ui.shared

import com.livetv.android.domain.model.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** P2-8：无线遥控器抽屉异步刷新焦点决议。 */
class ChannelDrawerFocusPolicyTest {

    private fun channel(id: String) = Channel(id = id, name = id, description = "")

    private fun channelRow(id: String, current: Boolean = false) =
        ChannelDrawerRow.ChannelItem(
            channel = channel(id),
            isCurrent = current,
            categoryName = "分类",
        )

    private fun rows(): List<ChannelDrawerRow> = listOf(
        ChannelDrawerRow.CategoryHeader("cctv", "央视"),
        channelRow("a", current = true),
        channelRow("b"),
        ChannelDrawerRow.CategoryHeader("sat", "卫视"),
        channelRow("c"),
        channelRow("d"),
    )

    @Test
    fun `focused channel follows its new row after rows shift`() {
        val shifted = listOf(
            ChannelDrawerRow.CategoryHeader("cctv", "央视"),
            channelRow("new"),
            channelRow("b"),
            ChannelDrawerRow.CategoryHeader("sat", "卫视"),
            channelRow("c"),
            channelRow("d"),
        )
        assertEquals(
            2,
            ChannelDrawerFocusPolicy.resolveTargetIndex(
                rows = shifted,
                focusedChannelId = "b",
                currentChannelId = "a",
                previousFocusedIndex = 2,
            ),
        )
    }

    @Test
    fun `removed focused channel falls back to current channel then nearest channel row`() {
        assertEquals(
            1,
            ChannelDrawerFocusPolicy.resolveTargetIndex(
                rows = rows(),
                focusedChannelId = "missing",
                currentChannelId = "a",
                previousFocusedIndex = 4,
            ),
        )
        assertEquals(
            4,
            ChannelDrawerFocusPolicy.resolveTargetIndex(
                rows = rows(),
                focusedChannelId = "missing",
                currentChannelId = "also-missing",
                previousFocusedIndex = 4,
            ),
        )
    }

    @Test
    fun `target index never points at a header or leaves bounds`() {
        val target = ChannelDrawerFocusPolicy.resolveTargetIndex(
            rows = rows(),
            focusedChannelId = null,
            currentChannelId = null,
            previousFocusedIndex = 0,
        )
        assertEquals(1, target)
        assertTrue(rows()[target] is ChannelDrawerRow.ChannelItem)
        assertEquals(
            -1,
            ChannelDrawerFocusPolicy.resolveTargetIndex(
                rows = rows().filterIsInstance<ChannelDrawerRow.CategoryHeader>(),
                focusedChannelId = "a",
                currentChannelId = "a",
                previousFocusedIndex = 0,
            ),
        )
    }

    @Test
    fun `only restore focus when drawer is open and list owns focus`() {
        assertTrue(ChannelDrawerFocusPolicy.shouldRestoreFocus(true, true))
        assertFalse(ChannelDrawerFocusPolicy.shouldRestoreFocus(false, true))
        assertFalse(ChannelDrawerFocusPolicy.shouldRestoreFocus(true, false))
    }

    @Test
    fun `tv player refresh wires focus capture and layout restore`() {
        val source = File("src/main/java/com/livetv/android/ui/tv/TvPlayerActivity.kt")
            .readText(Charsets.UTF_8)
        assertTrue(source.contains("ChannelDrawerFocusPolicy.shouldRestoreFocus"))
        assertTrue(source.contains("ChannelDrawerFocusPolicy.resolveTargetIndex"))
        assertTrue(source.contains("focusedDrawerChannelId()"))
        assertTrue(source.contains("doOnNextLayout"))
        assertTrue(source.contains("focusDrawerRow(targetIndex)"))
    }
}
