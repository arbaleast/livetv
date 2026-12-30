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
    val titleLogoUrl: String? = null,
    /** 豆瓣评分人数；TMDB 来源保持 null。 */
    val ratingCount: Int? = null,
    /** 豆瓣条目 ID；TMDB 来源保持 null。 */
    val doubanId: String? = null,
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
    val titleLogoUrl: String? = null,
)

/**
 * L2 详情双源槽位（纯 Kotlin）。
 *
 * 每个槽位独立保存单一来源的原始字段；展示模型始终由
 * [VodMetadataMerger.merge] 从全部槽位全量重算，禁止在回调里做局部字段 patch。
 */
data class DetailSourceSlots(
    val workId: String,
    val seed: VodWorkSummary? = null,
    val tmdb: VodMetadataSource? = null,
    val douban: VodMetadataSource? = null,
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
            titleLogoUrl = firstNonBlank(tmdb?.titleLogoUrl, douban?.titleLogoUrl),
        )
    }

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() }?.trim()
}

/** TMDB `images.logos` 单条候选（纯 Kotlin，便于单测）。 */
data class TmdbLogoCandidate(
    val filePath: String,
    val iso6391: String?,
    val aspectRatio: Double = 0.0,
    val voteAverage: Double = 0.0,
    val voteCount: Int = 0,
)

/**
 * TMDB 中文艺术字（Logo）优选纯函数：
 * - 仅匹配中文 `iso_639_1`（zh / zh-CN / zh-TW / zh-SG / zh-HK），无中文则返回 null 回退纯文本；
 * - 优先横排（aspectRatio >= 1.2）、高评分与高投票条目；
 * - `.svg` 自动转为 `w500` `.png`（零新增 SVG 解码依赖）。
 */
object TmdbLogoSelector {

    private val CHINESE_LANG_TAGS = setOf("zh", "zh-cn", "zh-tw", "zh-sg", "zh-hk")

    fun selectChineseLogoUrl(
        candidates: List<TmdbLogoCandidate>,
        imageBase: String = "https://image.tmdb.org/t/p",
    ): String? {
        val selected = candidates
            .asSequence()
            .filter { it.filePath.trim().startsWith("/") }
            .filter { isChineseLanguage(it.iso6391) }
            .sortedWith(
                compareByDescending<TmdbLogoCandidate> { it.aspectRatio >= 1.2 }
                    .thenByDescending { it.voteAverage }
                    .thenByDescending { it.voteCount }
                    .thenByDescending { it.aspectRatio },
            )
            .firstOrNull()
            ?: return null

        val rawPath = selected.filePath.trim()
        val normalizedPath = if (rawPath.endsWith(".svg", ignoreCase = true)) {
            rawPath.dropLast(4) + ".png"
        } else {
            rawPath
        }
        return "${imageBase.trimEnd('/')}/w500$normalizedPath"
    }

    private fun isChineseLanguage(raw: String?): Boolean {
        val normalized = raw?.trim()?.replace('_', '-')?.lowercase() ?: return false
        return normalized in CHINESE_LANG_TAGS
    }
}
