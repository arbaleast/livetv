package com.livetv.android.domain.vod.ui

import java.util.Locale

/** 搜索页 IDLE 态热门发现的四个懒加载 Tab。 */
enum class VodSearchHotTab(val label: String) {
    ZH_HOT("华语热播"),
    TRENDING("全球趋势"),
    MOVIE("热门电影"),
    ANIME("热门动漫");

    /** 网络不可用或请求失败时，按 Tab 映射到本地目录快照的 categoryId。 */
    val snapshotCategories: List<String>
        get() = when (this) {
            ZH_HOT -> listOf("tv")
            TRENDING -> listOf("movie", "tv")
            MOVIE -> listOf("movie")
            ANIME -> listOf("anime")
        }

    companion object {
        val ordered: List<VodSearchHotTab> = listOf(ZH_HOT, TRENDING, MOVIE, ANIME)
    }
}

/** 热门列表纯文本条目；不携带海报与站源信息。 */
data class VodSearchHotItem(
    val title: String,
    val year: Int? = null,
    val mediaType: String = "",
) {
    val subtitle: String
        get() = listOfNotNull(
            year?.takeIf { it in 1900..2100 }?.toString(),
            VodSearchHotDiscoveryPolicy.typeLabel(mediaType).takeIf { it.isNotEmpty() },
        ).joinToString(" · ")
}

/** 带全局序号的批次条目，rank 从 1 开始。 */
data class VodSearchHotEntry<T>(
    val rank: Int,
    val value: T,
)

/**
 * 搜索页热门影视的纯 Kotlin 策略：
 * - 每 6 条一批本地循环切片，换一换零额外请求；
 * - 不超过 6 条时隐藏换一换；
 * - 快照兜底按 Tab 映射 categoryId，并做空标题过滤与规范化片名去重。
 */
object VodSearchHotDiscoveryPolicy {
    const val BATCH_SIZE = 6

    fun batchCount(total: Int): Int =
        if (total <= 0) 0 else (total + BATCH_SIZE - 1) / BATCH_SIZE

    fun nextBatch(currentBatch: Int, total: Int): Int {
        val count = batchCount(total)
        if (count <= 1) return 0
        val safeCurrent = ((currentBatch % count) + count) % count
        return (safeCurrent + 1) % count
    }

    fun showsChange(total: Int): Boolean = total > BATCH_SIZE

    fun isVisible(items: List<*>): Boolean = items.isNotEmpty()

    fun <T> batch(items: List<T>, batchIndex: Int): List<VodSearchHotEntry<T>> {
        if (items.isEmpty()) return emptyList()
        val count = batchCount(items.size)
        val safeBatch = ((batchIndex % count) + count) % count
        val start = safeBatch * BATCH_SIZE
        val end = minOf(start + BATCH_SIZE, items.size)
        return items.subList(start, end).mapIndexed { offset, value ->
            VodSearchHotEntry(rank = start + offset + 1, value = value)
        }
    }

    fun typeLabel(mediaType: String): String = when (mediaType.trim().lowercase(Locale.ROOT)) {
        "movie" -> "电影"
        "tv" -> "剧集"
        "anime" -> "动漫"
        else -> "影视"
    }

    fun fromDiscovery(tab: VodSearchHotTab, items: List<VodSearchHotItem>): List<VodSearchHotItem> {
        val normalized = items.map { item ->
            when {
                tab == VodSearchHotTab.ZH_HOT && item.mediaType.isBlank() -> item.copy(mediaType = "tv")
                tab == VodSearchHotTab.ANIME -> item.copy(mediaType = "anime")
                else -> item
            }
        }
        return sanitize(normalized)
    }

    fun fromSnapshots(
        tab: VodSearchHotTab,
        snapshots: Map<String, List<VodSearchHotItem>>,
    ): List<VodSearchHotItem> {
        val out = ArrayList<VodSearchHotItem>()
        tab.snapshotCategories.forEach { categoryId ->
            val mediaType = when (categoryId) {
                "movie" -> "movie"
                "tv" -> "tv"
                "anime" -> "anime"
                else -> ""
            }
            snapshots[categoryId].orEmpty().forEach { item ->
                out += item.copy(mediaType = mediaType)
            }
        }
        return sanitize(out)
    }

    fun sanitize(items: List<VodSearchHotItem>): List<VodSearchHotItem> {
        val seen = HashSet<String>()
        val out = ArrayList<VodSearchHotItem>(items.size)
        items.forEach { item ->
            val title = cleanTitle(item.title) ?: return@forEach
            val key = title.lowercase(Locale.ROOT)
            if (!seen.add(key)) return@forEach
            out += item.copy(title = title)
        }
        return out
    }

    private fun cleanTitle(raw: String): String? =
        raw.trim().replace(WHITESPACE, " ").takeIf { it.isNotEmpty() }

    private val WHITESPACE = Regex("\\s+")
}
