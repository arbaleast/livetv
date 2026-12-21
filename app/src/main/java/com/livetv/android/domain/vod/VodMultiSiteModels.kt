package com.livetv.android.domain.vod

import java.util.Locale

/**
 * 多站播放来源可用性。
 *
 * 不可用的来源组仍保留在详情模型里用于展示降级说明，但不会进入可立即播放判定。
 */
enum class VodSourceAvailability {
    AVAILABLE,
    DEGRADED,
    UNAVAILABLE,
    UNVERIFIED,
}

/**
 * 同一作品在某个聚合来源下的单个源/线路组。
 *
 * `providerId` 是播放提供方标识，与 `sourceId`（源站页面内的线路编号）及站点 `siteKey` 分离。
 */
data class VodSourceGroup(
    val sourceId: String,
    val providerId: String,
    val displayName: String,
    val availability: VodSourceAvailability,
    val episodes: List<VodEpisode>,
)

/**
 * 聚合搜索候选。仅允许展示与消歧元数据，禁止携带播放引用或播放地址。
 */
data class VodMatchCandidate(
    val title: String,
    val year: Int? = null,
    val area: String? = null,
    val genres: List<String> = emptyList(),
    val posterUrl: String? = null,
)

/**
 * 异步来源加载状态。
 *
 * `Loaded` 只有在至少包含一个 `AVAILABLE` 或 `DEGRADED` 来源组时才允许立即播放；
 * 其余状态（包括 `Ambiguous` 与 `Failed`）都必须继续走人工选择、重试或错误展示。
 */
sealed interface VodAsyncSourcesState {
    val canPlayImmediately: Boolean
        get() = this is Loaded &&
            groups.any {
                it.availability == VodSourceAvailability.AVAILABLE ||
                    it.availability == VodSourceAvailability.DEGRADED
            }

    data object Idle : VodAsyncSourcesState

    data object Loading : VodAsyncSourcesState

    data class Loaded(val groups: List<VodSourceGroup>) : VodAsyncSourcesState

    data class Ambiguous(val candidates: List<VodMatchCandidate>) : VodAsyncSourcesState

    data object NoMatch : VodAsyncSourcesState

    data class Failed(val error: VodSiteError) : VodAsyncSourcesState
}

/** 聚合匹配四态。 */
enum class VodMatchStatus {
    EXACT_MATCH,
    AMBIGUOUS,
    NOT_FOUND,
    INSUFFICIENT_METADATA,
}

/** 匹配结论；只有 `EXACT_MATCH` 才携带唯一选中候选。 */
data class VodMatchDecision(
    val status: VodMatchStatus,
    val selected: VodMatchCandidate? = null,
    val candidates: List<VodMatchCandidate> = emptyList(),
)

/**
 * 最小匹配器骨架。
 *
 * 片名与年份是必需匹配元数据，缺任一项直接判定 `INSUFFICIENT_METADATA`；
 * 地区与类型只在标题、年份已匹配且存在多个候选时辅助消歧，不会在缺少年份时被当作替代条件。
 */
object VodMatchPolicy {
    fun match(target: VodMatchCandidate, candidates: List<VodMatchCandidate>): VodMatchDecision {
        if (target.title.isBlank() || target.year == null) {
            return VodMatchDecision(VodMatchStatus.INSUFFICIENT_METADATA)
        }
        val normalizedTitle = normalizeTitle(target.title)
        if (normalizedTitle.isEmpty()) {
            return VodMatchDecision(VodMatchStatus.INSUFFICIENT_METADATA)
        }

        val base = candidates.filter { candidate ->
            candidate.year == target.year && normalizeTitle(candidate.title) == normalizedTitle
        }
        if (base.isEmpty()) return VodMatchDecision(VodMatchStatus.NOT_FOUND)

        var narrowed = base
        val area = target.area?.trim()?.takeIf { it.isNotEmpty() }
        if (area != null) {
            val byArea = narrowed.filter { candidate ->
                candidate.area?.trim()?.equals(area, ignoreCase = true) == true
            }
            if (byArea.isNotEmpty()) narrowed = byArea
        }

        if (target.genres.isNotEmpty()) {
            val targetGenres = target.genres
                .map { it.trim().lowercase(Locale.US) }
                .filter { it.isNotEmpty() }
                .toSet()
            if (targetGenres.isNotEmpty()) {
                val byGenres = narrowed.filter { candidate ->
                    candidate.genres.any { it.trim().lowercase(Locale.US) in targetGenres }
                }
                if (byGenres.isNotEmpty()) narrowed = byGenres
            }
        }

        return if (narrowed.size == 1) {
            VodMatchDecision(
                status = VodMatchStatus.EXACT_MATCH,
                selected = narrowed.single(),
                candidates = narrowed,
            )
        } else {
            VodMatchDecision(
                status = VodMatchStatus.AMBIGUOUS,
                candidates = narrowed,
            )
        }
    }

    fun status(target: VodMatchCandidate, candidates: List<VodMatchCandidate>): VodMatchStatus =
        match(target, candidates).status

    private fun normalizeTitle(title: String): String =
        title.trim().lowercase(Locale.US).replace(Regex("\\s+"), " ")
}

/** 游标分页请求预留模型；A0-1 只固定契约，不接任何真实站点。 */
data class VodCursorPageRequest(
    val categoryId: String,
    val pageCursor: String? = null,
    val filterParams: Map<String, String> = emptyMap(),
)

/** 游标分页结果预留模型。 */
data class VodCursorPageResult<T>(
    val items: List<T>,
    val nextCursor: String? = null,
    val hasMore: Boolean = false,
)

/**
 * 结构化媒体解析结果预留模型。
 *
 * `playbackMediaHeaders` 默认必须为空；新站播放期媒体头不得与站点请求头或海报头混用。
 * 该字段只是后续适配器/请求策略的数据槽位，A0-1 不发起任何真实请求。
 */
data class VodResolvedMedia(
    val url: String,
    val format: String? = null,
    val mimeType: String? = null,
    val ttlMillis: Long? = null,
    val playbackMediaHeaders: Map<String, String> = emptyMap(),
)
