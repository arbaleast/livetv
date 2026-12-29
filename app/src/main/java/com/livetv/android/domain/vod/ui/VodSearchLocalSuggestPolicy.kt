package com.livetv.android.domain.vod.ui

import java.util.Locale

enum class VodSearchSuggestSource(val label: String) {
    HISTORY("历史"),
    FAVORITE("收藏"),
    WATCH_HISTORY("观看"),
    CATALOG("片库"),
}

/** 本地词条：片名与类型（movie / tv / anime；历史为空）。 */
data class VodSearchSuggestEntry(
    val title: String,
    val mediaType: String = "",
)

data class VodSearchSuggestItem(
    val title: String,
    val sourceLabel: String,
    val typeLabel: String,
) {
    val label: String
        get() = listOf(sourceLabel, typeLabel)
            .filter { it.isNotBlank() }
            .joinToString(" · ")
}

/**
 * 搜索页纯本地输入联想策略：零网络、零归约器副作用。
 *
 * 排序规则：来源优先级（历史 > 收藏 > 观看历史 > 片库）为主；
 * 同一来源内前缀匹配优先于子串匹配；规范化片名忽略大小写去重，最多 8 条。
 */
object VodSearchLocalSuggestPolicy {
    const val MAX_SUGGESTIONS = 8

    /** 仅未提交的 IDLE 输入态展示本地联想；加载中/结果态与历史管理态不展示。 */
    fun shouldSuggest(
        view: VodSearchViewState,
        historyEditing: Boolean,
        text: String,
    ): Boolean = view == VodSearchViewState.IDLE && !historyEditing && text.isNotBlank()

    fun suggest(
        query: String,
        history: List<String>,
        favorites: List<VodSearchSuggestEntry>,
        watchHistory: List<VodSearchSuggestEntry>,
        catalog: List<VodSearchSuggestEntry>,
    ): List<VodSearchSuggestItem> {
        val queryKey = normalize(query)
        if (queryKey.isEmpty()) return emptyList()

        val groups: List<Pair<VodSearchSuggestSource, List<VodSearchSuggestEntry>>> = listOf(
            VodSearchSuggestSource.HISTORY to history.map { VodSearchSuggestEntry(it) },
            VodSearchSuggestSource.FAVORITE to favorites,
            VodSearchSuggestSource.WATCH_HISTORY to watchHistory,
            VodSearchSuggestSource.CATALOG to catalog,
        )
        val seen = HashSet<String>()
        val out = ArrayList<VodSearchSuggestItem>(MAX_SUGGESTIONS)
        for ((source, entries) in groups) {
            val matches = entries.mapNotNull { entry ->
                val title = cleanTitle(entry.title) ?: return@mapNotNull null
                val key = title.lowercase(Locale.ROOT)
                if (!key.startsWith(queryKey) && !key.contains(queryKey)) return@mapNotNull null
                title to entry.mediaType
            }
            val ordered = matches.filter { normalize(it.first).startsWith(queryKey) } +
                matches.filterNot { normalize(it.first).startsWith(queryKey) }
            for ((title, mediaType) in ordered) {
                val key = title.lowercase(Locale.ROOT)
                if (!seen.add(key)) continue
                val typeLabel = if (source == VodSearchSuggestSource.HISTORY) {
                    ""
                } else {
                    VodSearchHotDiscoveryPolicy.typeLabel(mediaType)
                }
                out += VodSearchSuggestItem(
                    title = title,
                    sourceLabel = source.label,
                    typeLabel = typeLabel,
                )
                if (out.size >= MAX_SUGGESTIONS) return out
            }
        }
        return out
    }

    private fun cleanTitle(raw: String): String? =
        raw.trim().replace(WHITESPACE, " ").takeIf { it.isNotEmpty() }

    private fun normalize(raw: String): String =
        raw.trim().replace(WHITESPACE, " ").lowercase(Locale.ROOT)

    private val WHITESPACE = Regex("\\s+")
}
