package com.livetv.android.ui.vod

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 搜索页初始化与输入交互的源码守卫（项目不引入 Robolectric）。
 *
 * 纯策略细节由 `domain.vod.ui.VodSearchInitialQueryPolicyTest` 覆盖；这里确认
 * Activity 已按契约接入初始决策、静默回填、TextWatcher 取消与历史去重。
 */
class VodSearchActivityGuardTest {

    private val source: String =
        File("src/main/java/com/livetv/android/ui/vod/VodSearchActivity.kt")
            .readText(Charsets.UTF_8)

    @Test
    fun `onCreate uses initial query policy and silent fill before submit`() {
        val onCreate = source.substringAfter("override fun onCreate(savedInstanceState: Bundle?) {")
            .substringBefore("override fun onResume()")

        assertTrue(onCreate.contains("VodSearchInitialQueryPolicy.decide("))
        assertTrue(onCreate.contains("restored = savedInstanceState != null"))
        assertTrue(onCreate.contains("restoredQuery = savedInstanceState?.getString(STATE_QUERY)"))
        assertTrue(onCreate.contains("explicitQuery = intent.getStringExtra(EXTRA_INITIAL_QUERY)"))
        assertTrue(onCreate.contains("recentHistory = history"))
        assertTrue(onCreate.contains("setSearchInputSilently(initial.query)"))
        assertTrue(onCreate.contains("submitSearch(initial.query, recordHistory = initial.shouldRecordHistory)"))
        assertTrue(onCreate.contains("render()"))
        assertTrue(onCreate.contains("onEnteredIdleState()"))
    }

    @Test
    fun `silent fill suppresses watcher during setText and moves cursor to end`() {
        val helper = source.substringAfter("private fun setSearchInputSilently(value: String) {")
            .substringBefore("\n    }\n")

        assertTrue(helper.isNotEmpty())
        assertTrue(helper.contains("suppressTextWatcher = true"))
        assertTrue(helper.contains("binding.vodSearchInput.setText(value)"))
        assertTrue(helper.contains("binding.vodSearchInput.setSelection(value.length)"))
        assertTrue(helper.contains("suppressTextWatcher = false"))
    }

    @Test
    fun `text watcher delegates in flight cancellation to edit policy`() {
        val watcher = source.substringAfter("binding.vodSearchInput.addTextChangedListener(object : TextWatcher {")
            .substringBefore("binding.vodSearchInput.setOnEditorActionListener")

        assertTrue(watcher.contains("VodSearchTextEditPolicy.shouldResetToIdle("))
        assertTrue(watcher.contains("suppressed = suppressTextWatcher"))
        assertTrue(watcher.contains("view = state.view"))
        assertTrue(watcher.contains("hasActiveSearch = searchJob?.isActive == true"))
        assertTrue(watcher.contains("resetSearchStateToIdle()"))
        assertTrue(watcher.contains("onEnteredIdleState()"))
        assertTrue(watcher.contains("if (suppressTextWatcher) return"))
    }

    @Test
    fun `reset helper cancels job increments generation and clears to idle`() {
        val helper = source.substringAfter("private fun resetSearchStateToIdle() {")
            .substringBefore("\n    }\n")

        assertTrue(helper.isNotEmpty())
        assertTrue(helper.contains("searchJob?.cancel()"))
        assertTrue(helper.contains("searchJob = null"))
        assertTrue(helper.contains("activeGeneration++"))
        assertTrue(helper.contains("VodSearchEvent.Clear"))
        assertTrue(helper.contains("copy(generation = activeGeneration)"))
    }

    @Test
    fun `submit supports history dedupe and suggestion gate stays in idle`() {
        val submit = source.substringAfter("private fun submitSearch(rawQuery: String, recordHistory: Boolean = true) {")
            .substringBefore("private fun setSearchInputSilently")

        assertTrue(submit.contains("if (recordHistory) {"))
        assertTrue(submit.contains("history = historyStore.record(normalized)"))
        assertTrue(submit.contains("setSearchInputSilently(normalized)"))

        val refresh = source.substringAfter("private fun refreshSuggestions(text: String) {")
            .substringBefore("private fun updateHotTabStyles()")
        assertTrue(refresh.contains("VodSearchLocalSuggestPolicy.shouldSuggest(state.view, historyUi.editing, text)"))
    }
}
