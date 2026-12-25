package com.livetv.android.domain.vod.ui

/**
 * 搜索页返回键的优先级动作，对应交互契约的四级返回状态机。
 */
enum class VodSearchBackAction {
    /** L1：仅退出历史管理态，不退出页面。 */
    EXIT_HISTORY_EDIT,

    /** L2：取消在途搜索、递增世代并重置回 IDLE 历史区。 */
    RESET_RESULTS_TO_IDLE,

    /** L3：清空 IDLE 下未提交的输入文本。 */
    CLEAR_IDLE_INPUT,

    /** L4：干净 IDLE，放行系统默认 finish()。 */
    FINISH_ACTIVITY,
}

/**
 * 搜索页返回决策的零 Android 依赖策略。
 *
 * 优先级：L1 管理态 > L2 已提交态（view != IDLE）> L3 IDLE 未提交非空文本 > L4 干净 IDLE。
 */
object VodSearchBackPolicy {

    fun decide(
        historyEditing: Boolean,
        submitted: Boolean,
        inputText: String,
    ): VodSearchBackAction = when {
        historyEditing -> VodSearchBackAction.EXIT_HISTORY_EDIT
        submitted -> VodSearchBackAction.RESET_RESULTS_TO_IDLE
        inputText.isNotBlank() -> VodSearchBackAction.CLEAR_IDLE_INPUT
        else -> VodSearchBackAction.FINISH_ACTIVITY
    }

    /** 便捷重载：直接从归约器的视图状态推导「已提交态」。 */
    fun decide(
        historyEditing: Boolean,
        view: VodSearchViewState,
        inputText: String,
    ): VodSearchBackAction = decide(
        historyEditing = historyEditing,
        submitted = view != VodSearchViewState.IDLE,
        inputText = inputText,
    )
}
