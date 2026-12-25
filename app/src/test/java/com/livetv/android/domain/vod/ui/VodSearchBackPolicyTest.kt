package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class VodSearchBackPolicyTest {

    @Test
    fun `L1 history edit wins over submitted and non-blank input`() {
        assertEquals(
            VodSearchBackAction.EXIT_HISTORY_EDIT,
            VodSearchBackPolicy.decide(historyEditing = true, submitted = true, inputText = "三体"),
        )
    }

    @Test
    fun `L1 history edit wins in idle with non-blank input`() {
        assertEquals(
            VodSearchBackAction.EXIT_HISTORY_EDIT,
            VodSearchBackPolicy.decide(historyEditing = true, submitted = false, inputText = "三体"),
        )
    }

    @Test
    fun `L2 every submitted view resets to idle`() {
        val submittedViews = listOf(
            VodSearchViewState.FIRST_LOADING,
            VodSearchViewState.RESULTS,
            VodSearchViewState.EMPTY,
            VodSearchViewState.FIRST_PAGE_ERROR,
            VodSearchViewState.PARTIAL_RETRY,
        )
        for (view in submittedViews) {
            assertEquals(
                "view=$view 应回退到 IDLE",
                VodSearchBackAction.RESET_RESULTS_TO_IDLE,
                VodSearchBackPolicy.decide(historyEditing = false, view = view, inputText = "三体"),
            )
            assertEquals(
                "view=$view 空输入也应回退到 IDLE",
                VodSearchBackAction.RESET_RESULTS_TO_IDLE,
                VodSearchBackPolicy.decide(historyEditing = false, view = view, inputText = ""),
            )
        }
    }

    @Test
    fun `L3 idle with non-blank input clears input`() {
        assertEquals(
            VodSearchBackAction.CLEAR_IDLE_INPUT,
            VodSearchBackPolicy.decide(historyEditing = false, submitted = false, inputText = "三体"),
        )
        assertEquals(
            VodSearchBackAction.CLEAR_IDLE_INPUT,
            VodSearchBackPolicy.decide(historyEditing = false, submitted = false, inputText = "  三体  "),
        )
    }

    @Test
    fun `L3 idle with blank input finishes activity`() {
        assertEquals(
            VodSearchBackAction.FINISH_ACTIVITY,
            VodSearchBackPolicy.decide(historyEditing = false, submitted = false, inputText = ""),
        )
        assertEquals(
            VodSearchBackAction.FINISH_ACTIVITY,
            VodSearchBackPolicy.decide(historyEditing = false, submitted = false, inputText = "   "),
        )
    }

    @Test
    fun `L4 clean idle with non-empty history still finishes`() {
        assertEquals(
            VodSearchBackAction.FINISH_ACTIVITY,
            VodSearchBackPolicy.decide(historyEditing = false, view = VodSearchViewState.IDLE, inputText = ""),
        )
        assertEquals(
            VodSearchBackAction.FINISH_ACTIVITY,
            VodSearchBackPolicy.decide(historyEditing = false, view = VodSearchViewState.IDLE, inputText = " \t\n"),
        )
    }

    @Test
    fun `view overload maps idle to L3 or L4`() {
        assertEquals(
            VodSearchBackAction.CLEAR_IDLE_INPUT,
            VodSearchBackPolicy.decide(historyEditing = false, view = VodSearchViewState.IDLE, inputText = "abc"),
        )
        assertEquals(
            VodSearchBackAction.RESET_RESULTS_TO_IDLE,
            VodSearchBackPolicy.decide(historyEditing = false, view = VodSearchViewState.RESULTS, inputText = "abc"),
        )
    }
}
