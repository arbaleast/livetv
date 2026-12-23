package com.livetv.android.domain.vod

/** 单个元数据提供方（TMDB 或豆瓣）产出的脱敏原始字段快照（纯 Kotlin）。 */
data class VodMetadataSource(
    val titleZh: String? = null,
    val originalTitle: String? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val releaseDate: String? = null,
    val region: String? = null,
    val castAndCrew: List<String> = emptyList(),
    val synopsis: String? = null,
    val rating: Double? = null,
)

/**
 * 归并后的规范化作品元数据（纯 Kotlin）。
 *
 * [tmdbRating] 与 [doubanRating] 严格独立保存，绝不混算或求平均。
 */
data class VodMetadata(
    val titleZh: String,
    val originalTitle: String?,
    val posterUrl: String?,
    val backdropUrl: String?,
    val releaseDate: String?,
    val region: String?,
    val castAndCrew: List<String>,
    val synopsis: String?,
    val tmdbRating: Double?,
    val doubanRating: Double?,
)

/**
 * 字段级元数据归并纯函数。
 *
 * 优先级契约：
 * - 中文标题：豆瓣优先 / TMDB 兜底；
 * - 原名、海报、背景图：TMDB 优先 / 豆瓣兜底；
 * - 上映时间、地区、演职员：TMDB 主 / 豆瓣补；
 * - 评分：TMDB 与豆瓣严格独立保存，不混算；
 * - 任意一方缺失或失败（传入 null）时，另一方独立降级。
 */
object VodMetadataMerger {

    fun merge(
        tmdb: VodMetadataSource?,
        douban: VodMetadataSource?,
    ): VodMetadata? {
        if (tmdb == null && douban == null) return null

        val titleZh = firstNonBlank(
            douban?.titleZh,
            tmdb?.titleZh,
            tmdb?.originalTitle,
            douban?.originalTitle,
        ) ?: return null

        val originalTitle = firstNonBlank(tmdb?.originalTitle, douban?.originalTitle)
        val posterUrl = firstNonBlank(tmdb?.posterUrl, douban?.posterUrl)
        val backdropUrl = firstNonBlank(tmdb?.backdropUrl, douban?.backdropUrl)
        val releaseDate = firstNonBlank(tmdb?.releaseDate, douban?.releaseDate)
        val region = firstNonBlank(tmdb?.region, douban?.region)
        val synopsis = firstNonBlank(douban?.synopsis, tmdb?.synopsis)

        val castAndCrew = buildList {
            val seen = HashSet<String>()
            (tmdb?.castAndCrew.orEmpty() + douban?.castAndCrew.orEmpty()).forEach { member ->
                val cleaned = member.trim()
                if (cleaned.isNotEmpty() && seen.add(cleaned)) add(cleaned)
            }
        }

        return VodMetadata(
            titleZh = titleZh,
            originalTitle = originalTitle,
            posterUrl = posterUrl,
            backdropUrl = backdropUrl,
            releaseDate = releaseDate,
            region = region,
            castAndCrew = castAndCrew,
            synopsis = synopsis,
            tmdbRating = tmdb?.rating?.takeIf { it.isFinite() && it > 0.0 },
            doubanRating = douban?.rating?.takeIf { it.isFinite() && it > 0.0 },
        )
    }

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() }?.trim()
}
