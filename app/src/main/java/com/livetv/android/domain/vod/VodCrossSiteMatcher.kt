package com.livetv.android.domain.vod

import java.text.Normalizer
import java.util.Locale

/** 跨站身份比对使用的媒体类型；未知时不做互斥推断。 */
enum class VodCrossSiteMediaType {
    UNKNOWN,
    MOVIE,
    SERIES,
}

/**
 * 跨站自动池的身份请求。
 *
 * `year` 必须是调用方已确认的可信年份；`season`/`episode` 用于剧集请求的显式对齐。
 * 版本与季数标记会从 `title`/`subtitle` 中提取并与候选逐项比较。
 */
data class VodCrossSiteRequest(
    val title: String,
    val subtitle: String? = null,
    val year: Int? = null,
    val mediaType: VodCrossSiteMediaType = VodCrossSiteMediaType.UNKNOWN,
    val season: Int? = null,
    val episode: Int? = null,
    val area: String? = null,
    val genres: List<String> = emptyList(),
    val seriesYear: Int? = null,
    val verifiedAliases: List<String> = emptyList(),
    val seasonTitle: String? = null,
)

/**
 * 跨站候选。`payload` 只由调用方解释；匹配结果的歧义候选列表只暴露
 * [VodMatchCandidate]，不会携带 `payload`、`VodEpisodeRef` 或播放地址。
 */
data class VodCrossSiteCandidate<T>(
    val siteKey: String,
    val workId: String,
    val providerId: String = "",
    val title: String,
    val subtitle: String? = null,
    val year: Int? = null,
    val mediaType: VodCrossSiteMediaType = VodCrossSiteMediaType.UNKNOWN,
    val season: Int? = null,
    val episode: Int? = null,
    val area: String? = null,
    val genres: List<String> = emptyList(),
    val posterUrl: String? = null,
    val payload: T,
) {
    /** 只包含展示与消歧元数据；不包含来源定位、播放页或媒体地址。 */
    fun display(): VodMatchCandidate = VodMatchCandidate(
        title = title,
        year = year,
        area = area,
        genres = genres,
        posterUrl = posterUrl,
    )
}

/**
 * 跨站匹配结果。
 *
 * `EXACT_MATCH` 时 [selectedSources] 是全部严格通过的自动池候选；只有唯一来源时
 * [selected] 才非空，存在多个站点或来源时保持为空，调用方不得静默取首条。
 */
data class VodCrossSiteMatchResult<T>(
    val status: VodMatchStatus,
    val selected: VodCrossSiteCandidate<T>? = null,
    val selectedSources: List<VodCrossSiteCandidate<T>> = emptyList(),
    val candidates: List<VodMatchCandidate> = emptyList(),
    val rejectReason: String? = null,
)

/**
 * VOD 跨站身份匹配器（纯 Kotlin，零网络、零 Android 依赖）。
 *
 * 自动匹配的硬条件是规范化片名与可信年份；在这些条件通过后继续检查媒体类型、
 * 季/集与版本/剪辑标记。`area`/`genres` 只在存在时辅助消歧，海报不参与匹配。
 * 版本、剪辑或季数标记任一侧缺失或不一致时拒绝进入 `EXACT_MATCH`。
 */
object VodCrossSiteMatcher {

    fun <T> match(
        request: VodCrossSiteRequest,
        candidates: List<VodCrossSiteCandidate<T>>,
    ): VodCrossSiteMatchResult<T> {
        if (request.year == null || request.year <= 0) {
            return insufficientMetadata()
        }
        val targetFacts = titleFacts(request.title, request.subtitle)
        if (targetFacts.baseTitle.isEmpty()) {
            return insufficientMetadata()
        }
        val allowedBaseTitles = buildSet {
            add(targetFacts.baseTitle)
            request.verifiedAliases.forEach { alias ->
                val aliasBase = titleFacts(alias, null).baseTitle
                if (aliasBase.isNotEmpty()) add(aliasBase)
            }
        }

        val targetSeason = request.season ?: targetFacts.season
        val seasonSubtitle = if (targetSeason != null) {
            distinctSeasonSubtitle(allowedBaseTitles, request.seasonTitle)
        } else {
            null
        }
        val allowedSubtitleTitles = if (seasonSubtitle != null) {
            buildAllowedSubtitleTitles(allowedBaseTitles, seasonSubtitle)
        } else {
            emptySet()
        }
        val evaluated = candidates.mapNotNull { candidate ->
            val facts = titleFacts(candidate.title, candidate.subtitle)
            val candidateSeason = candidate.season ?: facts.season
            val matchedByBase = facts.baseTitle.isNotEmpty() &&
                facts.baseTitle in allowedBaseTitles &&
                yearCompatible(request.year, request.seriesYear, targetSeason, candidate.year, candidateSeason) &&
                seasonCompatible(targetSeason, candidateSeason)
            val matchedBySubtitle = allowedSubtitleTitles.isNotEmpty() &&
                facts.baseTitle in allowedSubtitleTitles &&
                candidate.year == request.year &&
                (candidateSeason == null || candidateSeason == targetSeason)
            if ((!matchedByBase && !matchedBySubtitle) ||
                !mediaTypeCompatible(request.mediaType, candidate.mediaType) ||
                !markersCompatible(targetFacts, facts) ||
                !episodeCompatible(request.episode, candidate.episode)
            ) {
                null
            } else {
                Evaluated(
                    candidate = candidate,
                    facts = facts,
                    season = request.season ?: candidateSeason,
                    episode = request.episode ?: candidate.episode,
                )
            }
        }
        if (evaluated.isEmpty()) {
            return notFound(
                classifyRejectReason(
                    request = request,
                    targetFacts = targetFacts,
                    allowedBaseTitles = allowedBaseTitles,
                    allowedSubtitleTitles = allowedSubtitleTitles,
                    targetSeason = targetSeason,
                    candidates = candidates,
                ),
            )
        }

        var narrowed = evaluated
        if (request.mediaType != VodCrossSiteMediaType.UNKNOWN) {
            val exactMediaType = narrowed.filter { it.candidate.mediaType == request.mediaType }
            if (exactMediaType.isNotEmpty()) narrowed = exactMediaType
        }
        if (targetSeason == 1) {
            val explicitFirstSeason = narrowed.filter { (it.candidate.season ?: it.facts.season) == 1 }
            if (explicitFirstSeason.isNotEmpty()) narrowed = explicitFirstSeason
        }
        if (targetSeason != null && targetSeason >= 2 && request.seriesYear != null) {
            val exactSeasonYear = narrowed.filter { it.candidate.year == request.year }
            if (exactSeasonYear.isNotEmpty()) narrowed = exactSeasonYear
        }
        val targetArea = normalizeArea(request.area)
        if (targetArea.isNotEmpty()) {
            val byArea = narrowed.filter { normalizeArea(it.candidate.area) == targetArea }
            if (byArea.isNotEmpty()) narrowed = byArea
        }
        val targetGenres = normalizeGenres(request.genres)
        if (targetGenres.isNotEmpty()) {
            val byGenre = narrowed.filter { item ->
                item.candidate.genres.any { normalizeGenre(it) in targetGenres }
            }
            if (byGenre.isNotEmpty()) narrowed = byGenre
        }

        // 若除 area 外完全一致且至多只有一种非空 area，单侧空 area 归并入同一作品组，避免误判 AMBIGUOUS；
        // 若存在两个不同非空 area（如“中国大陆” vs “美国”），仍严格按不同 WorkKey 判 AMBIGUOUS。
        val distinctNonBlankAreas = narrowed.map { normalizeArea(it.candidate.area) }
            .filter { it.isNotEmpty() }
            .toSet()
        val singleEffectiveArea = distinctNonBlankAreas.singleOrNull()
        val workGroups = narrowed.groupBy { item ->
            val rawArea = normalizeArea(item.candidate.area)
            val effectiveArea = if (rawArea.isEmpty() && singleEffectiveArea != null) {
                singleEffectiveArea
            } else {
                rawArea
            }
            WorkKey(
                title = item.facts.baseTitle,
                year = item.candidate.year,
                area = effectiveArea,
                mediaType = if (request.mediaType == VodCrossSiteMediaType.UNKNOWN) {
                    item.candidate.mediaType
                } else {
                    request.mediaType
                },
                season = item.season,
                episode = item.episode,
                markers = item.facts.markers,
            )
        }
        if (workGroups.size > 1) {
            val displays = workGroups.values.map { it.first().candidate.display() }
            return VodCrossSiteMatchResult(
                status = VodMatchStatus.AMBIGUOUS,
                candidates = displays.distinct(),
            )
        }

        // 同组内按信息完整度确定性排序（非空 area 优先）
        val sources = workGroups.values.single()
            .sortedByDescending { if (normalizeArea(it.candidate.area).isNotEmpty()) 1 else 0 }
            .map { it.candidate }
        return VodCrossSiteMatchResult(
            status = VodMatchStatus.EXACT_MATCH,
            selected = sources.singleOrNull(),
            selectedSources = sources,
            candidates = sources.map { it.display() }.distinct(),
        )
    }

    /**
     * 与 [VodKeys] 的 length-prefix 编码规则一致，防止 `|` 与字段拼接碰撞。
     * `VodKeys` 的单字段编码器是私有实现，因此这里在同一规则上增加匹配器命名空间。
     */
    fun cacheKey(
        siteKey: String,
        workId: String,
        policyStamp: String,
    ): String = listOf(
        "cross-site-match",
        lengthPrefix(siteKey),
        lengthPrefix(workId),
        lengthPrefix(policyStamp),
    ).joinToString("|")

    /**
     * 规范化片名：NFKC 统一全半角，忽略大小写，移除空白与标点，保留推荐字母和数字。
     * 不映射未经验证的别名。
     */
    fun normalizeTitle(title: String): String {
        val normalized = Normalizer.normalize(title, Normalizer.Form.NFKC)
        return normalized.lowercase(Locale.ROOT)
            .filter { it.isLetterOrDigit() }
    }

    private data class TitleFacts(
        val baseTitle: String,
        val markers: Set<String>,
        val season: Int?,
    )

    private data class Evaluated<T>(
        val candidate: VodCrossSiteCandidate<T>,
        val facts: TitleFacts,
        val season: Int? = null,
        val episode: Int? = null,
    )

    private data class WorkKey(
        val title: String,
        val year: Int?,
        val area: String,
        val mediaType: VodCrossSiteMediaType,
        val season: Int?,
        val episode: Int?,
        val markers: Set<String>,
    )

    private fun titleFacts(title: String, subtitle: String?): TitleFacts {
        val combined = listOfNotNull(title, subtitle).joinToString(" ")
        val markers = specialMarkers(combined)
        val season = seasonMarkers(combined).singleOrNull()
        return TitleFacts(
            baseTitle = normalizeTitle(stripSpecialAndSeasonMarkers(title)),
            markers = markers,
            season = season,
        )
    }

    private fun specialMarkers(value: String): Set<String> {
        val normalized = Normalizer.normalize(value, Normalizer.Form.NFKC)
        return buildSet {
            if ("导演剪辑版" in normalized) add("DIRECTOR_CUT")
            if ("加长版" in normalized) add("EXTENDED")
            if ("未删减" in normalized) add("UNCUT")
            if ("抢先版" in normalized) add("PREVIEW")
            if (TC_PATTERN.containsMatchIn(normalized)) add("TC")
            if ("特别篇" in normalized) add("SPECIAL")
            if ("总集篇" in normalized) add("RECAP")
            if ("剧场版" in normalized) add("THEATRICAL")
            if (OVA_PATTERN.containsMatchIn(normalized)) add("OVA")
            if (SP_PATTERN.containsMatchIn(normalized)) add("SP")
        }
    }

    private fun seasonMarkers(value: String): List<Int> {
        val normalized = Normalizer.normalize(value, Normalizer.Form.NFKC)
        return SEASON_PATTERN.findAll(normalized)
            .mapNotNull { match ->
                val raw = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: return@mapNotNull null
                raw.toIntOrNull() ?: parseChineseNumber(raw)
            }
            .distinct()
            .toList()
    }

    private fun stripSpecialAndSeasonMarkers(value: String): String {
        var result = Normalizer.normalize(value, Normalizer.Form.NFKC)
        SPECIAL_MARKER_PATTERNS.forEach { pattern ->
            result = pattern.replace(result, " ")
        }
        return SEASON_PATTERN.replace(result, " ")
    }

    private fun mediaTypeCompatible(
        target: VodCrossSiteMediaType,
        candidate: VodCrossSiteMediaType,
    ): Boolean = target == VodCrossSiteMediaType.UNKNOWN ||
        candidate == VodCrossSiteMediaType.UNKNOWN ||
        target == candidate

    private fun markersCompatible(target: TitleFacts, candidate: TitleFacts): Boolean =
        target.markers == candidate.markers

    private fun yearCompatible(
        requestYear: Int?,
        seriesYear: Int?,
        targetSeason: Int?,
        candidateYear: Int?,
        candidateSeason: Int?,
    ): Boolean {
        if (candidateYear == null || requestYear == null) return false
        if (candidateYear == requestYear) return true
        return targetSeason != null &&
            targetSeason >= 2 &&
            candidateSeason == targetSeason &&
            seriesYear != null &&
            candidateYear == seriesYear
    }

    private fun seasonCompatible(target: Int?, candidate: Int?): Boolean = when {
        target == null -> candidate == null
        target == 1 -> candidate == 1 || candidate == null
        else -> candidate == target
    }

    private fun episodeCompatible(target: Int?, candidate: Int?): Boolean =
        if (target == null && candidate == null) {
            true
        } else {
            target != null && candidate != null && target == candidate
        }

    private fun normalizeArea(area: String?): String =
        Normalizer.normalize(area?.trim().orEmpty(), Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .filter { it.isLetterOrDigit() }

    private fun normalizeGenres(genres: List<String>): Set<String> =
        genres.map { normalizeGenre(it) }
            .filter { it.isNotEmpty() }
            .toSet()

    private fun normalizeGenre(genre: String): String =
        Normalizer.normalize(genre.trim(), Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .filter { it.isLetterOrDigit() }

    private fun parseChineseNumber(raw: String): Int? {
        if (raw.isEmpty()) return null
        if (raw.all { it.isDigit() }) return raw.toIntOrNull()
        val digits = mapOf(
            '零' to 0,
            '一' to 1,
            '二' to 2,
            '两' to 2,
            '三' to 3,
            '四' to 4,
            '五' to 5,
            '六' to 6,
            '七' to 7,
            '八' to 8,
            '九' to 9,
        )
        val tenIndex = raw.indexOf('十')
        if (tenIndex >= 0) {
            val tens = if (tenIndex == 0) {
                1
            } else {
                digits[raw[tenIndex - 1]] ?: return null
            }
            val ones = if (tenIndex == raw.lastIndex) {
                0
            } else {
                digits[raw[tenIndex + 1]] ?: return null
            }
            return tens * 10 + ones
        }
        return if (raw.length == 1) digits[raw[0]] else null
    }

    private fun lengthPrefix(value: String): String = "${value.length}:$value"

    /**
     * 提取有效的非泛化季副标题（如“黄金之风”、“石之海”）。
     *
     * 剥离 `第N季`/`Season N`/`S\d+` 前缀后，若为空、与主剧名/别名相同、或含 `特别篇`/`SP`/`OVA`/`总集篇`/`剧场版` 标记，
     * 一律返回 `null`，避免泛化季名放宽 `seasonCompatible` 边界。
     */
    fun distinctSeasonSubtitle(mainNormalizedTitles: Set<String>, rawSeasonTitle: String?): String? {
        val raw = rawSeasonTitle?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (specialMarkers(raw).isNotEmpty()) return null
        val stripped = GENERIC_SEASON_PREFIX_PATTERN.replace(
            SEASON_PATTERN.replace(Normalizer.normalize(raw, Normalizer.Form.NFKC), " "),
            " ",
        ).trim().trim(':', '：', '-', '—', '·', ' ')
        val normalized = normalizeTitle(stripped)
        if (normalized.isEmpty() || normalized in mainNormalizedTitles) return null
        return stripped
    }

    private fun buildAllowedSubtitleTitles(
        allowedBaseTitles: Set<String>,
        seasonSubtitle: String,
    ): Set<String> {
        val normalizedSub = normalizeTitle(seasonSubtitle)
        if (normalizedSub.isEmpty()) return emptySet()
        return buildSet {
            for (base in allowedBaseTitles) {
                add(normalizeTitle("$base $seasonSubtitle"))
                if (normalizedSub.startsWith(base) && normalizedSub.length > base.length) {
                    add(normalizedSub)
                }
            }
        }
    }

    /**
     * 严格预筛：仅当候选 `year == null` 且片名/别名、媒体类型、版本标记、季数与集数
     * 全部满足与 `EXACT_MATCH` 同等严格要求时返回 true，供调用方决定是否查详情页补全年份。
     */
    fun <T> isExactCandidateExceptMissingYear(
        request: VodCrossSiteRequest,
        candidate: VodCrossSiteCandidate<T>,
    ): Boolean {
        if (request.year == null || request.year <= 0 || candidate.year != null) return false
        val targetFacts = titleFacts(request.title, request.subtitle)
        if (targetFacts.baseTitle.isEmpty()) return false
        val allowedBaseTitles = buildSet {
            add(targetFacts.baseTitle)
            request.verifiedAliases.forEach { alias ->
                val aliasBase = titleFacts(alias, null).baseTitle
                if (aliasBase.isNotEmpty()) add(aliasBase)
            }
        }
        val targetSeason = request.season ?: targetFacts.season
        val seasonSubtitle = if (targetSeason != null) {
            distinctSeasonSubtitle(allowedBaseTitles, request.seasonTitle)
        } else {
            null
        }
        val allowedSubtitleTitles = if (seasonSubtitle != null) {
            buildAllowedSubtitleTitles(allowedBaseTitles, seasonSubtitle)
        } else {
            emptySet()
        }
        val facts = titleFacts(candidate.title, candidate.subtitle)
        val candidateSeason = candidate.season ?: facts.season
        val titleAndSeasonOk = (facts.baseTitle.isNotEmpty() &&
            facts.baseTitle in allowedBaseTitles &&
            seasonCompatible(targetSeason, candidateSeason)) ||
            (allowedSubtitleTitles.isNotEmpty() &&
                facts.baseTitle in allowedSubtitleTitles &&
                (candidateSeason == null || candidateSeason == targetSeason))
        return titleAndSeasonOk &&
            mediaTypeCompatible(request.mediaType, candidate.mediaType) &&
            markersCompatible(targetFacts, facts) &&
            episodeCompatible(request.episode, candidate.episode)
    }

    private fun <T> classifyRejectReason(
        request: VodCrossSiteRequest,
        targetFacts: TitleFacts,
        allowedBaseTitles: Set<String>,
        allowedSubtitleTitles: Set<String>,
        targetSeason: Int?,
        candidates: List<VodCrossSiteCandidate<T>>,
    ): String {
        var sawYearMissing = false
        var sawYearMismatch = false
        var sawSeasonMismatch = false
        var sawEpisodeMismatch = false
        var sawTypeMismatch = false
        for (candidate in candidates) {
            val facts = titleFacts(candidate.title, candidate.subtitle)
            val isBaseMatch = facts.baseTitle.isNotEmpty() && facts.baseTitle in allowedBaseTitles
            val isSubtitleMatch = allowedSubtitleTitles.isNotEmpty() && facts.baseTitle in allowedSubtitleTitles
            if ((!isBaseMatch && !isSubtitleMatch) || !markersCompatible(targetFacts, facts)) continue
            val candidateSeason = candidate.season ?: facts.season
            if (!mediaTypeCompatible(request.mediaType, candidate.mediaType)) {
                sawTypeMismatch = true
                continue
            }
            val seasonOk = if (isSubtitleMatch) {
                candidateSeason == null || candidateSeason == targetSeason
            } else {
                seasonCompatible(targetSeason, candidateSeason)
            }
            if (!seasonOk) {
                sawSeasonMismatch = true
                continue
            }
            if (!episodeCompatible(request.episode, candidate.episode)) {
                sawEpisodeMismatch = true
                continue
            }
            if (candidate.year == null) {
                sawYearMissing = true
            } else if (isSubtitleMatch) {
                if (candidate.year != request.year) sawYearMismatch = true
            } else if (!yearCompatible(request.year, request.seriesYear, targetSeason, candidate.year, candidateSeason)) {
                sawYearMismatch = true
            }
        }
        return when {
            sawYearMismatch -> "year_mismatch"
            sawSeasonMismatch -> "season_mismatch"
            sawEpisodeMismatch -> "episode_mismatch"
            sawTypeMismatch -> "type_mismatch"
            sawYearMissing -> "year_missing"
            else -> "title_mismatch"
        }
    }

    private fun <T> insufficientMetadata(): VodCrossSiteMatchResult<T> =
        VodCrossSiteMatchResult(status = VodMatchStatus.INSUFFICIENT_METADATA)

    private fun <T> notFound(reason: String? = null): VodCrossSiteMatchResult<T> =
        VodCrossSiteMatchResult(status = VodMatchStatus.NOT_FOUND, rejectReason = reason)

    private val TC_PATTERN = Regex("(?<![A-Za-z])TC(?![A-Za-z])", RegexOption.IGNORE_CASE)
    private val OVA_PATTERN = Regex("(?<![A-Za-z])OVA(?![A-Za-z])", RegexOption.IGNORE_CASE)
    private val SP_PATTERN = Regex("(?<![A-Za-z])SP(?![A-Za-z])", RegexOption.IGNORE_CASE)
    private val SEASON_PATTERN = Regex(
        "(?i)(?<![A-Za-z])S\\s*(\\d{1,2})(?!\\d)|第\\s*([0-9零一二两三四五六七八九十百]+)\\s*季|" +
            "(?<![A-Za-z])Season\\s*(\\d{1,2})(?!\\d)",
    )
    private val GENERIC_SEASON_PREFIX_PATTERN = Regex(
        "(?i)第\\s*[0-9零一二两三四五六七八九十百]+\\s*部|" +
            "(?<![A-Za-z])(?:Part|Act)\\s*\\d{1,2}(?!\\d)",
    )
    private val SPECIAL_MARKER_PATTERNS: List<Regex> = listOf(
        Regex("导演剪辑版"),
        Regex("加长版"),
        Regex("未删减"),
        Regex("抢先版"),
        TC_PATTERN,
        Regex("特别篇"),
        Regex("总集篇"),
        Regex("剧场版"),
        OVA_PATTERN,
        SP_PATTERN,
    )
}
