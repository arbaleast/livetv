package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodCrossSiteCandidate
import com.livetv.android.domain.vod.VodCrossSiteMatcher
import com.livetv.android.domain.vod.VodCrossSiteRequest
import com.livetv.android.domain.vod.VodMatchCandidate
import com.livetv.android.domain.vod.VodMatchDecision
import com.livetv.android.domain.vod.VodMatchStatus
import java.util.Locale

/**
 * 聚合搜索候选项。
 *
 * `display` 是唯一可交给界面的对象；`sourceName`/`sourceRecordId` 仅用于在用户明确选择
 * 后执行 `auto_detail`，不得写入歧义候选列表。候选不携带 `VodEpisodeRef` 或媒体地址。
 */
data class PomoAggregateCandidate(
    val sourceName: String,
    val sourceRecordId: String,
    val providerId: String,
    val display: VodMatchCandidate,
)

/**
 * 聚合匹配结论。
 *
 * `AMBIGUOUS` 只返回去重后的展示候选，永不携带首条选中项；`EXACT_MATCH` 且仅单一来源时
 * `selected` 非空，多来源自动池只通过 `selectedSources` 提供，不静默取首条。
 * `candidates` 中绝不出现 `VodEpisodeRef`、播放页或媒体 URL。
 */
data class PomoMatchResult(
    val status: VodMatchStatus,
    val selected: PomoAggregateCandidate? = null,
    val selectedSources: List<PomoAggregateCandidate> = emptyList(),
    val candidates: List<VodMatchCandidate> = emptyList(),
) {
    val selectedCandidate: VodMatchCandidate?
        get() = selected?.display?.takeIf { status == VodMatchStatus.EXACT_MATCH }

    fun toDecision(): VodMatchDecision = VodMatchDecision(
        status = status,
        selected = selectedCandidate,
        candidates = candidates,
    )

    companion object {
        fun insufficientMetadata(): PomoMatchResult =
            PomoMatchResult(status = VodMatchStatus.INSUFFICIENT_METADATA)

        fun notFound(): PomoMatchResult =
            PomoMatchResult(status = VodMatchStatus.NOT_FOUND)
    }
}

/**
 * pomo 聚合匹配封装。
 *
 * 身份比对、严格匹配、版本/季集检查与缓存键编码委托给公共
 * [VodCrossSiteMatcher](com.livetv.android.domain.vod.VodCrossSiteMatcher)；本对象只负责
 * 把 `auto_search` 候选映射为跨站候选并还原 [PomoAggregateCandidate] 定位信息。
 */
object PomoMatcher {

    fun match(
        target: VodMatchCandidate,
        candidates: List<PomoAggregateCandidate>,
    ): PomoMatchResult {
        val request = VodCrossSiteRequest(
            title = target.title,
            year = target.year,
            area = target.area,
            genres = target.genres,
        )
        val mapped = candidates.map { candidate ->
            VodCrossSiteCandidate(
                siteKey = PomoSiteProfile.SITE_KEY,
                workId = candidate.sourceRecordId,
                providerId = candidate.providerId,
                title = candidate.display.title,
                year = candidate.display.year,
                area = candidate.display.area,
                genres = candidate.display.genres,
                posterUrl = candidate.display.posterUrl,
                payload = candidate,
            )
        }
        val result = VodCrossSiteMatcher.match(request, mapped)
        return PomoMatchResult(
            status = result.status,
            selected = result.selected?.payload,
            selectedSources = result.selectedSources.map { it.payload },
            candidates = result.candidates,
        )
    }

    /**
     * 仅返回四态，避免调用方误取来源；需要进入 `auto_detail` 时使用带结果的重载。
     */
    fun decide(
        target: VodMatchCandidate,
        candidates: List<PomoAggregateCandidate>,
    ): VodMatchDecision = match(target, candidates).toDecision()

    /**
     * 匹配缓存键同时带站点、作品与策略版本戳，并对片名/年份/地区/类型做长度前缀编码，
     * 防止同工作元数据变化继续复用旧结果，也避免分隔符注入导致跨站碰撞。
     */
    fun cacheKey(
        siteKey: String,
        workId: String,
        policyStamp: String,
    ): String = VodCrossSiteMatcher.cacheKey(siteKey, workId, policyStamp)

    fun cacheKey(
        siteKey: String,
        workId: String,
        policyStamp: String,
        target: VodMatchCandidate,
    ): String = buildString {
        append(cacheKey(siteKey, workId, policyStamp))
        append('|')
        append(lengthPrefix(normalizeTitle(target.title)))
        append('|')
        append(target.year?.toString() ?: "N")
        append('|')
        append(lengthPrefix(normalizeArea(target.area)))
        append('|')
        append(lengthPrefix(normalizeGenres(target.genres).joinToString(",")))
    }

    fun normalizeTitle(title: String): String = VodCrossSiteMatcher.normalizeTitle(title)

    private fun normalizeArea(area: String?): String =
        area?.trim()?.lowercase(Locale.US).orEmpty()

    private fun normalizeGenres(genres: List<String>): List<String> = genres
        .map { normalizeGenre(it) }
        .filter { it.isNotEmpty() }
        .distinct()
        .sorted()

    private fun normalizeGenre(genre: String): String = genre.trim().lowercase(Locale.US)

    private fun lengthPrefix(value: String): String = "${value.length}:$value"
}
