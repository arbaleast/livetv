package com.livetv.android.data.vod

import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * 豆瓣桌面详情页零依赖解析器：`JSON-LD` + `#info` 轻量正则 + 反爬拦截识别。
 *
 * 不引入任何 HTML 解析库，仅使用 `Regex` 与 `org.json`。不解析、不缓存、不返回图片 URL。
 */
object DoubanHtmlSubjectParser {

    const val MIN_YEAR: Int = 1888
    const val MAX_YEAR: Int = 2100

    private val ID_RE = Regex("^\\d{4,12}$")
    private val IMDB_ID_RE = Regex("^tt\\d{5,10}$")
    private val JSON_LD_RE = Regex(
        "<script[^>]*type\\s*=\\s*[\"']application/ld\\+json[\"'][^>]*>([\\s\\S]*?)</script>",
        RegexOption.IGNORE_CASE,
    )
    private val CONTROL_CHAR_RE = Regex("[\\u0000-\\u001F]")
    private val IMDB_RE = Regex("IMDb:\\s*(?:</span>)?\\s*(tt\\d{5,10})", RegexOption.IGNORE_CASE)
    private val AKA_RE = Regex("又名:\\s*(?:</span>)?\\s*([^<\\n]+)")
    private val EPISODE_RE = Regex("集数:\\s*(?:</span>)?\\s*(\\d+)")
    private val YEAR_RE = Regex("\\d{4}")
    private val WHITESPACE_RE = Regex("\\s+")
    private val COPYRIGHT_SUFFIX_RE = Regex("\\s*©\\s*豆瓣\\s*$")

    private val BLOCK_LOCATION_MARKERS = listOf(
        "sec.douban.com",
        "accounts.douban.com",
        "misc/sorry",
    )
    private val BLOCK_BODY_MARKERS = listOf(
        "sec.douban.com",
        "<title>禁止访问",
        "检测到有异常请求",
        "登录豆瓣",
    )

    /** 仅解析 200 HTML 正文的便捷入口（单测夹具与内部复用）。 */
    fun parse(doubanId: String, body: String): DoubanTransportResult =
        parse(doubanId, DoubanHttpResponse(status = 200, body = body))

    /** 解析桌面详情页响应；先判反爬状态/重定向，再解析 `JSON-LD` 与 `#info`。 */
    fun parse(doubanId: String, response: DoubanHttpResponse): DoubanTransportResult {
        if (!ID_RE.matches(doubanId)) return DoubanTransportResult.InvalidRequest
        val retryAfter = DoubanProxyJsonParser.parseRetryAfterSeconds(response.header("Retry-After"))

        when (response.status) {
            301, 302, 303, 307, 308 -> {
                val location = response.location()
                return if (isBlockedLocation(location)) {
                    DoubanTransportResult.Blocked()
                } else {
                    DoubanTransportResult.ParseError
                }
            }
            403, 418 -> return DoubanTransportResult.Blocked()
            429 -> return DoubanTransportResult.RateLimited(retryAfterSec = retryAfter)
            404 -> return DoubanTransportResult.NotFound
        }

        response.failure?.let { failure ->
            return when (failure) {
                DoubanHttpFailure.TIMEOUT -> DoubanTransportResult.TransientError(
                    DoubanProxyErrorCode.UPSTREAM_TIMEOUT,
                )
                DoubanHttpFailure.IO -> DoubanTransportResult.TransientError(
                    DoubanProxyErrorCode.UPSTREAM_UNAVAILABLE,
                )
                DoubanHttpFailure.TOO_LARGE -> DoubanTransportResult.ParseError
            }
        }
        if (response.status !in 200..299) {
            return when (response.status) {
                400 -> DoubanTransportResult.InvalidRequest
                in 500..599 -> DoubanTransportResult.TransientError(
                    code = DoubanProxyErrorCode.UPSTREAM_ERROR,
                    retryAfterSec = retryAfter,
                )
                else -> DoubanTransportResult.ParseError
            }
        }

        val html = response.body
        if (html.isBlank()) return DoubanTransportResult.ParseError
        if (containsBlockMarker(html)) return DoubanTransportResult.Blocked()

        val jsonLd = extractJsonLd(html) ?: return DoubanTransportResult.ParseError
        val title = jsonLd.optCleanString("name") ?: return DoubanTransportResult.ParseError
        val ldType = jsonLd.optCleanString("@type")
        val ldMediaType = when (ldType?.lowercase(Locale.US)) {
            "movie" -> DoubanMediaType.MOVIE
            "tvseries" -> DoubanMediaType.TV
            else -> DoubanMediaType.UNKNOWN
        }

        val (rating, ratingCount) = parseRating(jsonLd.optJSONObject("aggregateRating"))
        val infoHtml = decodeHtmlEntities(html)
        val imdbId = IMDB_RE.find(infoHtml)
            ?.groupValues?.getOrNull(1)
            ?.lowercase(Locale.US)
            ?.takeIf { IMDB_ID_RE.matches(it) }
        val aka = AKA_RE.find(infoHtml)
            ?.groupValues?.getOrNull(1)
            ?.split('/')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()
        val episodeCount = EPISODE_RE.find(infoHtml)
            ?.groupValues?.getOrNull(1)
            ?.toIntOrNull()
            ?.takeIf { it > 0 }

        val datePublished = jsonLd.optCleanString("datePublished")
        val year = datePublished?.let(::extractValidYear)
        val mediaType = if (ldMediaType == DoubanMediaType.UNKNOWN && episodeCount != null) {
            DoubanMediaType.TV
        } else {
            ldMediaType
        }

        val subject = DoubanRawSubject(
            doubanId = doubanId,
            mediaType = mediaType,
            title = title,
            originalTitle = null,
            aka = aka,
            year = year,
            seasonNumber = null,
            episodeCount = episodeCount,
            genres = extractNames(jsonLd.opt("genre")),
            countries = emptyList(),
            directors = extractNames(jsonLd.opt("director")),
            actors = extractNames(jsonLd.opt("actor")),
            writers = emptyList(),
            summary = cleanSummary(jsonLd.optCleanString("description")),
            releaseDate = datePublished?.takeIf { year != null },
            imdbId = imdbId,
            rating = rating,
            ratingCount = ratingCount,
            fetchedAt = null,
        )
        return DoubanTransportResult.SubjectSuccess(subject)
    }

    private fun extractJsonLd(html: String): JSONObject? {
        val matches = JSON_LD_RE.findAll(html).map { it.groupValues[1] }
        for (raw in matches) {
            // 豆瓣简介里可能内嵌裸换行/制表符等控制字符，org.json 会直接抛错；
            // 解析前统一替换为空格。
            val cleaned = CONTROL_CHAR_RE.replace(raw, " ")
            val parsed = runCatching { JSONObject(cleaned) }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    private fun parseRating(aggregateRating: JSONObject?): Pair<Double?, Int?> {
        if (aggregateRating == null) return null to null
        val rating = when (val raw = aggregateRating.opt("ratingValue")) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull()
            else -> null
        }?.takeIf { !it.isNaN() && !it.isInfinite() && it > 0.0 && it <= 10.0 }
        val count = when (val raw = aggregateRating.opt("ratingCount")) {
            is Number -> raw.toLong()
            is String -> raw.trim().toLongOrNull()
            else -> null
        }?.takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt()
        return rating to count
    }

    private fun extractNames(value: Any?): List<String> = when (value) {
        is JSONObject -> listOfNotNull(value.optCleanString("name"))
        is JSONArray -> buildList {
            for (i in 0 until value.length()) {
                when (val item = value.opt(i)) {
                    is JSONObject -> item.optCleanString("name")?.let(::add)
                    is String -> cleanScalar(item)?.let(::add)
                    is Number -> cleanScalar(item.toString())?.let(::add)
                }
            }
        }
        is String -> listOfNotNull(cleanScalar(value))
        else -> emptyList()
    }

    private fun cleanScalar(raw: String): String? {
        val value = decodeHtmlEntities(raw).trim()
        return value.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    private fun cleanSummary(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
            ?: return null
        val withoutSuffix = COPYRIGHT_SUFFIX_RE.replace(value, "").trim()
        val collapsed = WHITESPACE_RE.replace(withoutSuffix, " ").trim()
        return collapsed.takeIf { it.isNotEmpty() }
    }

    private fun extractValidYear(date: String): Int? {
        val year = YEAR_RE.find(date)?.value?.toIntOrNull() ?: return null
        return year.takeIf { it in MIN_YEAR..MAX_YEAR }
    }

    private fun isBlockedLocation(location: String?): Boolean {
        val value = location?.lowercase(Locale.US) ?: return false
        return BLOCK_LOCATION_MARKERS.any { value.contains(it) }
    }

    private fun containsBlockMarker(html: String): Boolean {
        val value = html.lowercase(Locale.US)
        return BLOCK_BODY_MARKERS.any { value.contains(it) }
    }

    private fun JSONObject.optCleanString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val text = when (val raw = opt(key)) {
            is String -> raw
            is Number -> raw.toString()
            else -> return null
        }.let(::decodeHtmlEntities).trim()
        return text.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    private fun decodeHtmlEntities(raw: String): String = raw
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
}
