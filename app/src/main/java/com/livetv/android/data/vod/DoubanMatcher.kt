package com.livetv.android.data.vod

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

sealed interface DoubanMatchResult {
    data class Matched(
        val candidate: DoubanSearchCandidate,
        val subject: DoubanRawSubject? = null,
        val matchLevel: String,
        val cacheMaxAgeSec: Long? = null,
    ) : DoubanMatchResult

    data class Ambiguous(
        val candidateCount: Int = 0,
        val reason: String? = null,
    ) : DoubanMatchResult

    data object NotFound : DoubanMatchResult

    data class Failed(val result: DoubanTransportResult) : DoubanMatchResult
}

/**
 * 无状态豆瓣 P1–P4 严格匹配器。
 *
 * 硬隔离：媒体类型不跨类；剧集作品级匹配淘汰非首季候选；短词原名必须存在导演或主演交集；
 * P4 绝不默认选择第一条候选。
 */
object DoubanMatcher {

    private val NON_FIRST_SEASON_RE = Regex(
        "第[2-9二三四五六七八九十]+季|Season\\s*[2-9]|S0?[2-9]|Part\\s*[2-9]",
        RegexOption.IGNORE_CASE,
    )
    private val IMDB_ID_RE = Regex("^tt\\d{5,10}$")

    fun match(
        anchor: DoubanMatchAnchor,
        candidates: List<DoubanSearchCandidate>,
        detailLookup: (String) -> DoubanTransportResult = { DoubanTransportResult.NotFound },
    ): DoubanMatchResult {
        val expectedMedia = expectedMediaType(anchor) ?: return DoubanMatchResult.NotFound
        val filtered = candidates.filter { candidate ->
            candidate.mediaType == expectedMedia &&
                !(expectedMedia == DoubanMediaType.TV && isNonFirstSeasonCandidate(candidate))
        }
        if (filtered.isEmpty()) return DoubanMatchResult.NotFound

        val anchorImdb = normalizeImdb(anchor.imdbId)
        if (anchorImdb != null) {
            val direct = filtered.firstOrNull { normalizeImdb(it.imdbId) == anchorImdb }
            if (direct != null) {
                return DoubanMatchResult.Matched(direct, null, "P1")
            }
            val noCandidateHasImdb = filtered.none { normalizeImdb(it.imdbId) != null }
            if (noCandidateHasImdb) {
                for (candidate in filtered.take(2)) {
                    when (val detail = detailLookup(candidate.doubanId)) {
                        is DoubanTransportResult.SubjectSuccess -> {
                            if (normalizeImdb(detail.subject.imdbId) == anchorImdb) {
                                return DoubanMatchResult.Matched(
                                    candidate = candidate,
                                    subject = detail.subject,
                                    matchLevel = "P1",
                                    cacheMaxAgeSec = detail.maxAgeSeconds,
                                )
                            }
                        }
                        DoubanTransportResult.NotFound,
                        DoubanTransportResult.InvalidRequest -> Unit
                        else -> return DoubanMatchResult.Failed(detail)
                    }
                }
            }
        }

        val zhTitles = (anchor.zhTitles + listOfNotNull(anchor.titleZh))
            .map(::normalizeTitle)
            .filter { it.isNotEmpty() }
            .toSet()
        var directorVetoRejected = false
        val p2Matches = if (zhTitles.isEmpty()) {
            emptyList()
        } else {
            filtered.filter { candidate ->
                val names = (listOfNotNull(candidate.title) + candidate.aka)
                    .map(::normalizeTitle)
                    .filter { it.isNotEmpty() }
                val nameMatches = names.any { it in zhTitles }
                if (!nameMatches || !yearWithinOne(anchor.year, candidate.year)) {
                    false
                } else if (directorOriginalVeto(anchor, candidate)) {
                    directorVetoRejected = true
                    false
                } else {
                    true
                }
            }
        }
        when {
            p2Matches.size == 1 -> return DoubanMatchResult.Matched(
                candidate = p2Matches.single(),
                subject = null,
                matchLevel = "P2",
            )
            p2Matches.size > 1 -> return DoubanMatchResult.Ambiguous(
                candidateCount = p2Matches.size,
                reason = "p2_multiple",
            )
        }

        val anchorOriginal = normalizeTitle(anchor.originalTitle)
        val p3Matches = if (anchorOriginal.isEmpty()) {
            emptyList()
        } else {
            filtered.filter { candidate ->
                val names = (listOfNotNull(candidate.originalTitle) + candidate.aka)
                    .map(::normalizeTitle)
                    .filter { it.isNotEmpty() }
                names.any { it == anchorOriginal } && yearWithinOne(anchor.year, candidate.year)
            }
        }
        when {
            p3Matches.size == 1 -> {
                val candidate = p3Matches.single()
                val shortWord = isShortOrNumeric(anchorOriginal) ||
                    candidate.originalTitle?.let { isShortOrNumeric(normalizeTitle(it)) } == true
                if (shortWord && !hasDirectorOrActorIntersection(anchor, candidate)) {
                    return DoubanMatchResult.Ambiguous(
                        candidateCount = 1,
                        reason = "short_word_without_intersection",
                    )
                }
                return DoubanMatchResult.Matched(
                    candidate = candidate,
                    subject = null,
                    matchLevel = "P3",
                )
            }
            p3Matches.size > 1 -> return DoubanMatchResult.Ambiguous(
                candidateCount = p3Matches.size,
                reason = "p3_multiple",
            )
        }

        if (directorVetoRejected) {
            return DoubanMatchResult.Ambiguous(
                candidateCount = filtered.size,
                reason = "director_original_veto",
            )
        }
        return DoubanMatchResult.NotFound
    }

    fun normalizeTitle(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val normalized = Normalizer.normalize(raw, Normalizer.Form.NFKC)
            .trim()
            .lowercase(Locale.ROOT)
        return buildString(normalized.length) {
            normalized.forEach { ch ->
                if (ch.isLetterOrDigit()) append(ch)
            }
        }
    }

    fun normalizeImdb(raw: String?): String? {
        val value = raw?.trim()?.lowercase(Locale.US) ?: return null
        return value.takeIf { IMDB_ID_RE.matches(it) }
    }

    fun isNonFirstSeasonTitle(raw: String?): Boolean =
        !raw.isNullOrBlank() && NON_FIRST_SEASON_RE.containsMatchIn(raw)

    fun detailCheckCandidateIds(
        anchor: DoubanMatchAnchor,
        candidates: List<DoubanSearchCandidate>,
    ): List<String> {
        val expectedMedia = expectedMediaType(anchor) ?: return emptyList()
        val filtered = candidates.filter { candidate ->
            candidate.mediaType == expectedMedia &&
                !(expectedMedia == DoubanMediaType.TV && isNonFirstSeasonCandidate(candidate))
        }
        if (normalizeImdb(anchor.imdbId) == null) return emptyList()
        if (filtered.any { normalizeImdb(it.imdbId) != null }) return emptyList()
        return filtered.take(2).map { it.doubanId }
    }

    private fun expectedMediaType(anchor: DoubanMatchAnchor): DoubanMediaType? =
        when (anchor.mediaType.trim().lowercase(Locale.ROOT)) {
            "movie" -> DoubanMediaType.MOVIE
            "tv" -> DoubanMediaType.TV
            else -> null
        }

    private fun isNonFirstSeasonCandidate(candidate: DoubanSearchCandidate): Boolean {
        val names = listOfNotNull(candidate.title, candidate.originalTitle) + candidate.aka
        return names.any(::isNonFirstSeasonTitle)
    }

    private fun yearWithinOne(tmdbYear: Int?, doubanYear: Int?): Boolean {
        if (tmdbYear == null || doubanYear == null) return true
        return abs(tmdbYear - doubanYear) <= 1
    }

    private fun directorOriginalVeto(
        anchor: DoubanMatchAnchor,
        candidate: DoubanSearchCandidate,
    ): Boolean {
        val anchorDirectors = anchor.directors.map(::normalizeTitle).filter { it.isNotEmpty() }.toSet()
        val candidateDirectors = candidate.directors.map(::normalizeTitle).filter { it.isNotEmpty() }.toSet()
        val noDirectorIntersection = anchorDirectors.isNotEmpty() &&
            candidateDirectors.isNotEmpty() &&
            anchorDirectors.intersect(candidateDirectors).isEmpty()
        if (!noDirectorIntersection) return false
        val anchorOriginal = normalizeTitle(anchor.originalTitle)
        val candidateOriginal = normalizeTitle(candidate.originalTitle)
        return anchorOriginal.isNotEmpty() &&
            candidateOriginal.isNotEmpty() &&
            anchorOriginal != candidateOriginal
    }

    private fun isShortOrNumeric(normalized: String): Boolean =
        normalized.length < 4 || normalized.all { it.isDigit() }

    private fun hasDirectorOrActorIntersection(
        anchor: DoubanMatchAnchor,
        candidate: DoubanSearchCandidate,
    ): Boolean {
        val anchorPeople = (anchor.directors + anchor.casts + anchor.actors)
            .map(::normalizeTitle)
            .filter { it.isNotEmpty() }
            .toSet()
        if (anchorPeople.isEmpty()) return false
        val candidatePeople = (candidate.directors + candidate.actors)
            .map(::normalizeTitle)
            .filter { it.isNotEmpty() }
        return candidatePeople.any { it in anchorPeople }
    }
}
