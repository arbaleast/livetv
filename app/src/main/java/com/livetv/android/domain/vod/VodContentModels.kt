package com.livetv.android.domain.vod

/**
 * VOD 第一版最小内容模型（P2 冻结稿，纯 Kotlin）。
 *
 * 五个实体放 domain/vod，零 Android 与 Media3 依赖。播放源与播放线路不建实体，
 * 直接复用 P1 的 [VodResolvedSession] 与 [VodLineCandidate] 瞬态对象。
 * 影视内容不扩展直播 Channel / ChannelCategory。
 */

/** 版本化站点配置：随包只读，启动做 schema 校验，未知版本或策略 ID 拒绝加载。 */
data class VodSiteProfile(
    val schemaVersion: Int,
    val siteKey: String,
    val normalizedHost: String,
    val parserVersion: String,
    val categories: List<VodCategory>,
    val pagingStrategyId: String,
    val mediaUrlPolicyId: String,
    val headerPolicyId: String,
    val imageUrlPolicyId: String,
)

/** 分类：列表入口与分页归属，与直播分类分离。 */
data class VodCategory(
    val siteKey: String,
    val categoryId: String,
    val name: String,
)

/** 列表卡片视图。`detailPageUrl` 显式定位详情页，不靠 workId 拼路径。 */
data class VodWorkSummary(
    val siteKey: String,
    val workId: String,
    val categoryId: String,
    val title: String,
    val posterUrl: String,
    val detailPageUrl: String,
    val badgeText: String = "",
    val subtitle: String = "",
    val year: Int? = null,
    val area: String? = null,
    val genres: List<String> = emptyList(),
    val tmdbRating: Double? = null,
    val doubanRating: Double? = null,
    val titleLogoUrl: String? = null,
    val backdropUrl: String? = null,
) {
    /** 卡片单一主评分：TMDB 优先，缺失回退豆瓣，均缺失返回 null（隐藏占位）。 */
    fun primaryRatingText(): String? {
        val value = tmdbRating?.takeIf { it > 0.0 } ?: doubanRating?.takeIf { it > 0.0 } ?: return null
        return "%.1f".format(value)
    }
}

/**
 * 详情容器视图。以 [seasons]（分季与统一剧集）与 [sourcesState] 为事实源，
 * 独立保存 [tmdbRating] 与 [doubanRating]（不混算）。
 */
data class VodWorkDetail(
    val siteKey: String,
    val workId: String,
    val title: String,
    val posterUrl: String,
    val synopsis: String,
    val seasons: List<VodSeason> = emptyList(),
    val metaTags: List<String> = emptyList(),
    val year: Int? = null,
    val area: String? = null,
    val genres: List<String> = emptyList(),
    val tmdbRating: Double? = null,
    val doubanRating: Double? = null,
    val titleLogoUrl: String? = null,
    val backdropUrl: String? = null,
    val verifiedAliases: List<String> = emptyList(),
    val sourcesState: VodAsyncSourcesState = VodAsyncSourcesState.Idle,
)

/** 剧集：只留标题与引用，站点/作品/源/集/播放页定位统一由 [ref] 承载。 */
data class VodEpisode(
    val title: String,
    val ref: VodEpisodeRef,
)

/** 解析层瞬态条目，Adapter 产出，不持久化，不进界面。 */
data class VodEpisodeDraft(
    val title: String,
    val ref: VodEpisodeRef,
    val sortKey: Int?,
)

/**
 * 剧集统一排序（P2 冻结签名）。
 *
 * 全部条目都有 sortKey 时按其升序稳定排列，同键保持输入顺序；
 * 只要有任一条目 sortKey 为空，整批保留 Adapter 输入的源站顺序。
 * 产出 [VodEpisode] 时只取 title 与 ref，sortKey 不进入实体。
 */
object VodEpisodeOrdering {
    fun sorted(drafts: List<VodEpisodeDraft>): List<VodEpisode> {
        val ordered = if (drafts.all { it.sortKey != null }) {
            drafts.sortedWith(compareBy<VodEpisodeDraft> { it.sortKey ?: Int.MIN_VALUE })
        } else {
            drafts
        }
        return ordered.map { VodEpisode(it.title, it.ref) }
    }
}
