package com.livetv.android.domain.vod.ui

/**
 * 搜索历史区的纯 UI 状态：管理态（编辑态）、展开态、溢出态与是否有历史。
 *
 * 该状态与 [VodSearchUiReducer] 的搜索六态归约相互独立：归约器只描述搜索请求/结果，
 * 这里只描述历史区域如何呈现，便于 JVM 单测覆盖全部状态转换。
 */
data class VodSearchHistoryUiState(
    val editing: Boolean = false,
    val expanded: Boolean = false,
    val hasOverflow: Boolean = false,
    val hasHistory: Boolean = false,
)

/**
 * 搜索历史区的零 Android 依赖状态策略。
 *
 * - 默认态隐藏删除 ×，点击胶囊直接重搜；
 * - 管理态由「管理」进入，「完成」/提交搜索/返回/删除最后一条自动退出；
 * - 流式布局默认最多 [COLLAPSED_MAX_LINES] 行，超出时由独立的「展开全部 / 收起」控件切换；
 * - 历史为空时管理态与展开态自动收敛，避免残留不可见状态。
 */
object VodSearchHistoryUiPolicy {

    /** 默认态最多展示的流式行数。 */
    const val COLLAPSED_MAX_LINES: Int = 2

    fun initial(hasHistory: Boolean = false): VodSearchHistoryUiState =
        VodSearchHistoryUiState(hasHistory = hasHistory)

    /** 进入管理态；历史为空时不允许进入，直接返回原状态。 */
    fun enterEdit(state: VodSearchHistoryUiState): VodSearchHistoryUiState =
        if (state.hasHistory) state.copy(editing = true) else state.copy(editing = false)

    /** 退出管理态（保留展开态）。 */
    fun exitEdit(state: VodSearchHistoryUiState): VodSearchHistoryUiState =
        state.copy(editing = false)

    /**
     * 历史列表变化后的同步：
     * - 记录是否仍有历史；
     * - 删除/清空到最后一条时自动退出管理态并收起展开态；
     * - 没有历史时溢出态无意义，一并清零。
     */
    fun onHistoryChanged(state: VodSearchHistoryUiState, hasHistory: Boolean): VodSearchHistoryUiState =
        if (hasHistory) {
            state.copy(hasHistory = true)
        } else {
            state.copy(
                editing = false,
                expanded = false,
                hasOverflow = false,
                hasHistory = false,
            )
        }

    /** 提交新的搜索后自动退出管理态。 */
    fun onSearchSubmitted(state: VodSearchHistoryUiState): VodSearchHistoryUiState =
        state.copy(editing = false)

    /** 流式容器回报溢出状态变化；不再溢出时展开态自动收起。 */
    fun onOverflowChanged(state: VodSearchHistoryUiState, hasOverflow: Boolean): VodSearchHistoryUiState =
        if (hasOverflow) {
            state.copy(hasOverflow = true)
        } else {
            state.copy(hasOverflow = false, expanded = false)
        }

    /** 切换展开/收起；无溢出或无历史时保持收起。 */
    fun toggleExpanded(state: VodSearchHistoryUiState): VodSearchHistoryUiState {
        if (!state.hasHistory || !state.hasOverflow) return state.copy(expanded = false)
        return state.copy(expanded = !state.expanded)
    }

    /** 流式容器允许展示的最大行数；展开后不限行。 */
    fun maxLines(state: VodSearchHistoryUiState): Int =
        if (state.expanded) Int.MAX_VALUE else COLLAPSED_MAX_LINES

    /** 是否展示独立的「展开全部 / 收起」控件。 */
    fun showsExpandToggle(state: VodSearchHistoryUiState): Boolean =
        state.hasHistory && state.hasOverflow

    /** 展开控件文案。 */
    fun expandToggleLabel(state: VodSearchHistoryUiState): String =
        if (state.expanded) "收起" else "展开全部"

    /** 头部「完成」是否可见（与管理态一致）。 */
    fun showsDoneAction(state: VodSearchHistoryUiState): Boolean = state.editing

    /** 头部「清空」是否可见（仅管理态且仍有历史）。 */
    fun showsClearAction(state: VodSearchHistoryUiState): Boolean =
        state.editing && state.hasHistory

    /** 头部「管理」是否可见（非管理态且仍有历史）。 */
    fun showsManageAction(state: VodSearchHistoryUiState): Boolean =
        !state.editing && state.hasHistory
}
