package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VodSearchHistoryUiPolicyTest {

    private fun withHistory(editing: Boolean = false, expanded: Boolean = false, overflow: Boolean = false) =
        VodSearchHistoryUiState(
            editing = editing,
            expanded = expanded,
            hasOverflow = overflow,
            hasHistory = true,
        )

    @Test
    fun `initial state has no history, no edit, no expand and no overflow`() {
        val state = VodSearchHistoryUiPolicy.initial()
        assertFalse(state.hasHistory)
        assertFalse(state.editing)
        assertFalse(state.expanded)
        assertFalse(state.hasOverflow)
        assertEquals(VodSearchHistoryUiPolicy.COLLAPSED_MAX_LINES, VodSearchHistoryUiPolicy.maxLines(state))
        assertFalse(VodSearchHistoryUiPolicy.showsExpandToggle(state))
        assertFalse(VodSearchHistoryUiPolicy.showsManageAction(state))
        assertFalse(VodSearchHistoryUiPolicy.showsClearAction(state))
        assertFalse(VodSearchHistoryUiPolicy.showsDoneAction(state))
    }

    @Test
    fun `initial with history exposes manage action but stays out of edit`() {
        val state = VodSearchHistoryUiPolicy.initial(hasHistory = true)
        assertTrue(state.hasHistory)
        assertFalse(state.editing)
        assertTrue(VodSearchHistoryUiPolicy.showsManageAction(state))
        assertFalse(VodSearchHistoryUiPolicy.showsDoneAction(state))
        assertFalse(VodSearchHistoryUiPolicy.showsClearAction(state))
    }

    @Test
    fun `enterEdit requires non-empty history`() {
        val noHistory = VodSearchHistoryUiPolicy.initial(hasHistory = false)
        assertFalse(VodSearchHistoryUiPolicy.enterEdit(noHistory).editing)

        val withHistory = VodSearchHistoryUiPolicy.initial(hasHistory = true)
        val editing = VodSearchHistoryUiPolicy.enterEdit(withHistory)
        assertTrue(editing.editing)
        assertTrue(VodSearchHistoryUiPolicy.showsDoneAction(editing))
        assertTrue(VodSearchHistoryUiPolicy.showsClearAction(editing))
        assertFalse(VodSearchHistoryUiPolicy.showsManageAction(editing))
    }

    @Test
    fun `exitEdit only clears editing flag and preserves expansion`() {
        val state = withHistory(editing = true, expanded = true, overflow = true)
        val exited = VodSearchHistoryUiPolicy.exitEdit(state)
        assertFalse(exited.editing)
        assertTrue(exited.expanded)
        assertTrue(exited.hasOverflow)
        assertTrue(exited.hasHistory)
        assertTrue(VodSearchHistoryUiPolicy.showsManageAction(exited))
    }

    @Test
    fun `onHistoryChanged keeps editing while history remains`() {
        val state = withHistory(editing = true)
        val next = VodSearchHistoryUiPolicy.onHistoryChanged(state, hasHistory = true)
        assertTrue(next.hasHistory)
        assertTrue(next.editing)
    }

    @Test
    fun `onHistoryChanged exits edit and collapses when history becomes empty`() {
        val state = withHistory(editing = true, expanded = true, overflow = true)
        val next = VodSearchHistoryUiPolicy.onHistoryChanged(state, hasHistory = false)
        assertFalse(next.hasHistory)
        assertFalse(next.editing)
        assertFalse(next.expanded)
        assertFalse(next.hasOverflow)
        assertFalse(VodSearchHistoryUiPolicy.showsExpandToggle(next))
        assertFalse(VodSearchHistoryUiPolicy.showsDoneAction(next))
        assertFalse(VodSearchHistoryUiPolicy.showsClearAction(next))
        assertFalse(VodSearchHistoryUiPolicy.showsManageAction(next))
        assertEquals(VodSearchHistoryUiPolicy.COLLAPSED_MAX_LINES, VodSearchHistoryUiPolicy.maxLines(next))
    }

    @Test
    fun `deleting last history item while editing recovers to clean empty state`() {
        val editing = withHistory(editing = true, expanded = true, overflow = true)
        val afterDelete = VodSearchHistoryUiPolicy.onHistoryChanged(editing, hasHistory = false)
        assertEquals(VodSearchHistoryUiState(), afterDelete)
    }

    @Test
    fun `onSearchSubmitted exits edit but keeps history and expansion flags`() {
        val state = withHistory(editing = true, expanded = true, overflow = true)
        val next = VodSearchHistoryUiPolicy.onSearchSubmitted(state)
        assertFalse(next.editing)
        assertTrue(next.expanded)
        assertTrue(next.hasOverflow)
        assertTrue(next.hasHistory)
    }

    @Test
    fun `overflow toggles expand control and collapse resets expansion`() {
        val base = withHistory()
        assertFalse(VodSearchHistoryUiPolicy.showsExpandToggle(base))

        val overflowed = VodSearchHistoryUiPolicy.onOverflowChanged(base, hasOverflow = true)
        assertTrue(overflowed.hasOverflow)
        assertTrue(VodSearchHistoryUiPolicy.showsExpandToggle(overflowed))
        assertFalse(overflowed.expanded)

        val expanded = VodSearchHistoryUiPolicy.toggleExpanded(overflowed)
        assertTrue(expanded.expanded)
        assertEquals(Int.MAX_VALUE, VodSearchHistoryUiPolicy.maxLines(expanded))
        assertEquals("收起", VodSearchHistoryUiPolicy.expandToggleLabel(expanded))

        val collapsed = VodSearchHistoryUiPolicy.toggleExpanded(expanded)
        assertFalse(collapsed.expanded)
        assertEquals(VodSearchHistoryUiPolicy.COLLAPSED_MAX_LINES, VodSearchHistoryUiPolicy.maxLines(collapsed))
        assertEquals("展开全部", VodSearchHistoryUiPolicy.expandToggleLabel(collapsed))

        val noLongerOverflow = VodSearchHistoryUiPolicy.onOverflowChanged(expanded, hasOverflow = false)
        assertFalse(noLongerOverflow.hasOverflow)
        assertFalse(noLongerOverflow.expanded)
        assertFalse(VodSearchHistoryUiPolicy.showsExpandToggle(noLongerOverflow))
    }

    @Test
    fun `toggleExpanded is a no-op without overflow`() {
        val state = withHistory(expanded = false, overflow = false)
        val next = VodSearchHistoryUiPolicy.toggleExpanded(state)
        assertFalse(next.expanded)
        assertEquals(state, next)
    }

    @Test
    fun `toggleExpanded collapses when history is empty`() {
        val state = VodSearchHistoryUiState(expanded = true, hasOverflow = true, hasHistory = false)
        val next = VodSearchHistoryUiPolicy.toggleExpanded(state)
        assertFalse(next.expanded)
        assertFalse(VodSearchHistoryUiPolicy.showsExpandToggle(next))
    }

    @Test
    fun `maxLines is two when collapsed even without overflow and unlimited when expanded`() {
        val collapsed = withHistory(expanded = false, overflow = false)
        assertEquals(2, VodSearchHistoryUiPolicy.maxLines(collapsed))
        val expanded = withHistory(expanded = true, overflow = true)
        assertEquals(Int.MAX_VALUE, VodSearchHistoryUiPolicy.maxLines(expanded))
    }
}
