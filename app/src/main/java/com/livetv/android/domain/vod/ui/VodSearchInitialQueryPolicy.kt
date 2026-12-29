package com.livetv.android.domain.vod.ui

/**
 * 搜索页初始关键词的来源。
 *
 * 恢复态严格只读取保存的查询词；首次新建才按显式入参、最近搜索顺序回退。
 */
enum class VodSearchInitialQuerySource {
    RESTORED,
    EXPLICIT,
    RECENT_HISTORY,
    NONE,
}

/**
 * 搜索页初始化的纯 Kotlin 决策结果。
 *
 * 非空词统一静默回填到输入框末尾并直接提交；“最近历史”与恢复态不重复写历史。
 */
data class VodSearchInitialQuery(
    val query: String,
    val source: VodSearchInitialQuerySource,
) {
    val shouldSubmit: Boolean
        get() = query.isNotEmpty()

    val silentFill: Boolean
        get() = shouldSubmit

    val cursorPosition: Int
        get() = query.length

    val shouldRecordHistory: Boolean
        get() = shouldSubmit && source == VodSearchInitialQuerySource.EXPLICIT
}

/**
 * 计算搜索页初始关键词，不依赖 Android Bundle / Intent。
 *
 * - [restored] 为 true 时严格截断为保存的查询词，即使为空或键缺失也不回退；
 * - 仅首次新建依次使用显式入参、最近搜索中的首个非空白词；
 * - 均无可用词返回空查询并保持 IDLE。
 */
object VodSearchInitialQueryPolicy {
    fun decide(
        restored: Boolean,
        restoredQuery: String?,
        explicitQuery: String?,
        recentHistory: List<String>,
    ): VodSearchInitialQuery {
        if (restored) {
            return VodSearchInitialQuery(
                query = normalize(restoredQuery),
                source = VodSearchInitialQuerySource.RESTORED,
            )
        }

        val explicit = normalize(explicitQuery)
        if (explicit.isNotEmpty()) {
            return VodSearchInitialQuery(explicit, VodSearchInitialQuerySource.EXPLICIT)
        }

        val recent = recentHistory.asSequence()
            .map(::normalize)
            .firstOrNull { it.isNotEmpty() }
        if (recent != null) {
            return VodSearchInitialQuery(recent, VodSearchInitialQuerySource.RECENT_HISTORY)
        }

        return VodSearchInitialQuery("", VodSearchInitialQuerySource.NONE)
    }

    private fun normalize(raw: String?): String =
        VodSearchHistoryPolicy.normalize(raw.orEmpty())
}
