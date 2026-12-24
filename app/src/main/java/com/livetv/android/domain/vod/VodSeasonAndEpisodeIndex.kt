package com.livetv.android.domain.vod

/**
 * 标准化集键（纯 Kotlin）：以 `(季号, 集号)` 唯一定位一集，避免不同来源集数差异导致下标错位。
 *
 * `seasonNumber == 0` 表示特别篇（Specials），正片季从 `1` 起；`episodeNumber` 从 `1` 起。
 */
data class VodEpisodeKey(
    val seasonNumber: Int,
    val episodeNumber: Int,
) : Comparable<VodEpisodeKey> {
    init {
        require(seasonNumber >= 0) { "seasonNumber must be >= 0" }
        require(episodeNumber >= 1) { "episodeNumber must be >= 1" }
    }

    override fun compareTo(other: VodEpisodeKey): Int =
        compareValuesBy(this, other, { it.seasonNumber }, { it.episodeNumber })
}

/** 分季实体（纯 Kotlin）：承载单季基础元数据与有序剧集列表。 */
data class VodSeason(
    val seasonNumber: Int,
    val title: String,
    val posterUrl: String = "",
    val isSpecial: Boolean = seasonNumber == 0,
    val episodes: List<VodEpisode> = emptyList(),
    val airYear: Int? = null,
) {
    init {
        require(seasonNumber >= 0) { "seasonNumber must be >= 0" }
        require(title.isNotBlank()) { "season title must not be blank" }
    }
}

/** 单个可播候选条目（纯 Kotlin，不含流地址与签名 URL）。 */
data class VodPlayCandidate(
    val siteKey: String,
    val providerId: String,
    val sourceId: String,
    val episodeRef: VodEpisodeRef,
    val displayName: String = "",
    val priority: Int = 0,
) {
    init {
        require(siteKey.isNotBlank()) { "siteKey must not be blank" }
        require(providerId.isNotBlank()) { "providerId must not be blank" }
        require(sourceId.isNotBlank()) { "sourceId must not be blank" }
    }
}

/**
 * 按集可播候选索引（纯 Kotlin）。
 *
 * 不同来源集数不一致时（如来源 A 有 40 集、来源 B 有 38 集），按 [VodEpisodeKey] 精确隔离：
 * 第 39/40 集仅返回来源 A，绝不补造占位候选，也不因缺少某集屏蔽其他可用集。
 */
class VodEpisodePlayableIndex private constructor(
    private val index: Map<VodEpisodeKey, List<VodPlayCandidate>>,
) {
    fun candidatesFor(key: VodEpisodeKey): List<VodPlayCandidate> = index[key].orEmpty()

    fun candidatesFor(seasonNumber: Int, episodeNumber: Int): List<VodPlayCandidate> =
        candidatesFor(VodEpisodeKey(seasonNumber, episodeNumber))

    fun hasEpisode(seasonNumber: Int, episodeNumber: Int): Boolean =
        VodEpisodeKey(seasonNumber, episodeNumber) in index

    fun availableKeys(): Set<VodEpisodeKey> = index.keys

    fun asMap(): Map<VodEpisodeKey, List<VodPlayCandidate>> = index

    companion object {
        fun build(
            entries: List<Pair<VodEpisodeKey, VodPlayCandidate>>,
            sitePriority: List<String> = emptyList(),
        ): VodEpisodePlayableIndex {
            val order = sitePriority.withIndex().associate { it.value to it.index }
            val grouped = LinkedHashMap<VodEpisodeKey, MutableList<VodPlayCandidate>>()
            val seen = HashSet<String>()
            for ((key, candidate) in entries) {
                val dedupeKey = "${key.seasonNumber}:${key.episodeNumber}|${candidate.siteKey}|${candidate.providerId}|${candidate.sourceId}|${candidate.episodeRef.episodeId}"
                if (!seen.add(dedupeKey)) continue
                grouped.getOrPut(key) { mutableListOf() }.add(candidate)
            }
            val sortedMap = LinkedHashMap<VodEpisodeKey, List<VodPlayCandidate>>(grouped.size)
            grouped.keys.sorted().forEach { key ->
                val list = grouped.getValue(key).sortedWith(
                    compareBy<VodPlayCandidate> { order[it.siteKey] ?: Int.MAX_VALUE }
                        .thenByDescending { it.priority },
                )
                sortedMap[key] = list
            }
            return VodEpisodePlayableIndex(sortedMap)
        }
    }
}
