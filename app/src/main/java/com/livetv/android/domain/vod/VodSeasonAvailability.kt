package com.livetv.android.domain.vod

/** L2 剧集播放源检查四态语义（纯 Kotlin 领域模型）。 */
enum class VodEpisodeSourceStatus {
    /** 正在后台按季检查。 */
    CHECKING,

    /** 至少一个适用来源存在精确匹配入口（不等同于首帧可播）。 */
    AVAILABLE,

    /** 全部适用来源检查完成且无精确匹配。 */
    NO_MATCH,

    /** 网络失败、超时、映射不确定或未完整检查。 */
    UNKNOWN,
}

/** 整季播放源存在性检查结果（纯 Kotlin 领域模型）。 */
data class VodSeasonAvailabilityResult(
    val seasonNumber: Int,
    val episodeStatuses: Map<Int, VodEpisodeSourceStatus>,
    val completedSites: Set<String>,
    val failedSites: Set<String>,
    val isComplete: Boolean,
)

/**
 * 规范化集号解析与匹配器（纯 Kotlin）。
 *
 * 优先级：
 * 1. 排除特别篇、预告、合集、多集区间等非正片单集条目（返回 `null`，禁止按数组下标强行归位）；
 * 2. 解析明确季号与集号（如 `S01E03`、`第03集`、`E03`、`EP3`、纯数字集号）；
 * 3. 无明确集号时，按受控规范化标题唯一匹配目标集号；
 * 4. 无法确认时返回 `null`，由调用方保持 `UNKNOWN`。
 */
object VodEpisodeNumberMatcher {

    private val SPECIAL_OR_RANGE_RE = Regex(
        """(特别篇|番外|预告|花絮|合集|总集篇|彩蛋|抢先|先导|精编|纯享|加更|\b(?:sp|ova|oad|pv|cm|ncop|nced|trailer|teaser)\b|\d+\s*[-~～至到]\s*\d+)""",
        RegexOption.IGNORE_CASE,
    )

    private val SEASON_EPISODE_RE = Regex(
        """\bS(\d{1,2})\s*[-_.]?\s*E(\d{1,4})\b""",
        RegexOption.IGNORE_CASE,
    )

    private val ZH_EPISODE_RE = Regex("""第\s*(\d{1,4})\s*[集话期回]""")
    private val EN_EPISODE_RE = Regex("""(?:^|[^a-zA-Z0-9])(?:EP?\.?\s*)(\d{1,4})(?:$|[^a-zA-Z0-9])""", RegexOption.IGNORE_CASE)
    private val PURE_NUMBER_RE = Regex("""^\s*0*(\d{1,4})\s*$""")
    private val NON_ALNUM_ZH_RE = Regex("""[^\p{IsHan}a-zA-Z0-9]+""")

    fun resolveEpisodeNumber(
        rawTitle: String,
        expectedSeasonNumber: Int,
        expectedTitleByNumber: Map<Int, String> = emptyMap(),
    ): Int? {
        val trimmed = rawTitle.trim()
        if (trimmed.isEmpty()) return null
        if (SPECIAL_OR_RANGE_RE.containsMatchIn(trimmed)) return null

        SEASON_EPISODE_RE.find(trimmed)?.let { match ->
            val season = match.groupValues[1].toIntOrNull()
            val ep = match.groupValues[2].toIntOrNull()
            if (season != null && season != expectedSeasonNumber) return null
            if (ep != null && ep > 0) return ep
        }

        ZH_EPISODE_RE.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }?.let {
            return it
        }

        EN_EPISODE_RE.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }?.let {
            return it
        }

        PURE_NUMBER_RE.matchEntire(trimmed)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }?.let {
            return it
        }

        if (expectedTitleByNumber.isNotEmpty()) {
            val normalizedCandidate = normalizeTitle(trimmed)
            if (normalizedCandidate.length >= 2) {
                val matched = expectedTitleByNumber.entries.filter { (_, title) ->
                    val normalizedTarget = normalizeTitle(title)
                    normalizedTarget.isNotEmpty() && normalizedTarget == normalizedCandidate
                }
                if (matched.size == 1) {
                    return matched.first().key
                }
            }
        }

        return null
    }

    private fun normalizeTitle(title: String): String =
        NON_ALNUM_ZH_RE.replace(title.trim().lowercase(), "")
}
