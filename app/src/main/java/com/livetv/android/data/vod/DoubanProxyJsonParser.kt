package com.livetv.android.data.vod

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** 豆瓣代理 JSON 契约解析器（`schema_version: 1`，零第三方依赖）。 */
object DoubanProxyJsonParser {

    const val SCHEMA_VERSION: Int = 1
    const val MIN_YEAR: Int = 1888
    const val MAX_YEAR: Int = 2100

    private val DOUBAN_ID_RE = Regex("^\\d{4,12}$")
    private val IMDB_ID_RE = Regex("^tt\\d{5,10}$")
    private val MAX_AGE_RE = Regex("(?i)\\bmax-age\\s*=\\s*(\\d+)")
    private val NO_STORE_RE = Regex("(?i)\\bno-store\\b")
    private val RETRY_AFTER_NUM_RE = Regex("^\\s*(\\d+)\\s*$")

    fun parseSearchResponse(
        body: String,
        cacheControlHeader: String? = null,
    ): DoubanTransportResult {
        val root = runCatching { JSONObject(body) }.getOrNull()
            ?: return DoubanTransportResult.ParseError
        if (!root.has("schema_version") || root.isNull("schema_version")) {
            return DoubanTransportResult.ParseError
        }
        if (root.optInt("schema_version", -1) != SCHEMA_VERSION) {
            return DoubanTransportResult.ParseError
        }
        val items = root.optJSONArray("items") ?: return DoubanTransportResult.ParseError
        val parsed = ArrayList<DoubanSearchCandidate>(items.length())
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            parseSearchCandidate(item)?.let { parsed += it }
        }
        return DoubanTransportResult.SearchSuccess(
            items = parsed,
            maxAgeSeconds = parseMaxAgeSeconds(cacheControlHeader),
        )
    }

    fun parseSubjectResponse(
        body: String,
        cacheControlHeader: String? = null,
    ): DoubanTransportResult {
        val root = runCatching { JSONObject(body) }.getOrNull()
            ?: return DoubanTransportResult.ParseError
        if (!root.has("schema_version") || root.isNull("schema_version")) {
            return DoubanTransportResult.ParseError
        }
        if (root.optInt("schema_version", -1) != SCHEMA_VERSION) {
            return DoubanTransportResult.ParseError
        }
        val subject = parseSubject(root) ?: return DoubanTransportResult.ParseError
        return DoubanTransportResult.SubjectSuccess(
            subject = subject,
            maxAgeSeconds = parseMaxAgeSeconds(cacheControlHeader),
        )
    }

    fun parseErrorResponse(
        httpCode: Int,
        body: String?,
        retryAfterHeader: String? = null,
    ): DoubanTransportResult {
        val root = body?.takeIf { it.isNotBlank() }
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
        val errorObject = root?.optJSONObject("error")
        val rawCode = errorObject?.optCleanString("code")
            ?: root?.optCleanString("code")
        val code = DoubanProxyErrorCode.fromWire(rawCode)
        val retryFromHeader = parseRetryAfterSeconds(retryAfterHeader)
        val retryFromJson = errorObject?.optNullableLong("retry_after_sec")
            ?: root?.optNullableLong("retry_after_sec")
            ?: root?.optNullableLong("retry_after")
        val retryAfter = retryFromHeader ?: retryFromJson

        return when {
            code == DoubanProxyErrorCode.PROXY_AUTH_FAILED || httpCode == 401 ->
                DoubanTransportResult.AuthError(
                    code = code.takeIf { it != DoubanProxyErrorCode.UNKNOWN }
                        ?: DoubanProxyErrorCode.PROXY_AUTH_FAILED,
                )

            code == DoubanProxyErrorCode.SUBJECT_NOT_FOUND ||
                code == DoubanProxyErrorCode.NOT_FOUND ||
                httpCode == 404 -> DoubanTransportResult.NotFound

            code == DoubanProxyErrorCode.INVALID_PARAM ||
                code == DoubanProxyErrorCode.BAD_REQUEST ||
                httpCode == 400 -> DoubanTransportResult.InvalidRequest

            code == DoubanProxyErrorCode.UPSTREAM_RATE_LIMITED ||
                code == DoubanProxyErrorCode.PROXY_RATE_LIMITED ||
                code == DoubanProxyErrorCode.RATE_LIMITED ||
                httpCode == 429 -> DoubanTransportResult.RateLimited(
                retryAfterSec = retryAfter,
                code = code.takeIf {
                    it == DoubanProxyErrorCode.UPSTREAM_RATE_LIMITED ||
                        it == DoubanProxyErrorCode.PROXY_RATE_LIMITED ||
                        it == DoubanProxyErrorCode.RATE_LIMITED
                } ?: DoubanProxyErrorCode.RATE_LIMITED,
            )

            code == DoubanProxyErrorCode.UPSTREAM_BLOCKED ->
                DoubanTransportResult.Blocked(DoubanProxyErrorCode.UPSTREAM_BLOCKED)

            httpCode == 403 || httpCode == 451 ->
                DoubanTransportResult.Blocked(DoubanProxyErrorCode.UPSTREAM_BLOCKED)

            code == DoubanProxyErrorCode.UPSTREAM_PARSE_ERROR ||
                (httpCode == 502 && code == DoubanProxyErrorCode.UPSTREAM_PARSE_ERROR) ->
                DoubanTransportResult.ParseError

            code == DoubanProxyErrorCode.UPSTREAM_TIMEOUT || httpCode == 504 ->
                DoubanTransportResult.TransientError(
                    code = DoubanProxyErrorCode.UPSTREAM_TIMEOUT,
                    retryAfterSec = retryAfter,
                )

            httpCode in 500..599 -> DoubanTransportResult.TransientError(
                code = code.takeIf { it != DoubanProxyErrorCode.UNKNOWN }
                    ?: DoubanProxyErrorCode.UPSTREAM_ERROR,
                retryAfterSec = retryAfter,
            )

            else -> DoubanTransportResult.TransientError(
                code = code.takeIf { it != DoubanProxyErrorCode.UNKNOWN }
                    ?: DoubanProxyErrorCode.UPSTREAM_ERROR,
                retryAfterSec = retryAfter,
            )
        }
    }

    fun parseMaxAgeSeconds(cacheControlHeader: String?): Long? {
        val header = cacheControlHeader?.trim().orEmpty()
        if (header.isEmpty() || NO_STORE_RE.containsMatchIn(header)) return null
        return MAX_AGE_RE.find(header)?.groupValues?.getOrNull(1)?.toLongOrNull()
    }

    fun parseRetryAfterSeconds(
        retryAfterHeader: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): Long? {
        val header = retryAfterHeader?.trim().orEmpty()
        if (header.isEmpty()) return null
        RETRY_AFTER_NUM_RE.matchEntire(header)?.let { match ->
            return match.groupValues[1].toLongOrNull()?.coerceAtLeast(0L)
        }
        val targetMs = runCatching {
            ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant()
                .toEpochMilli()
        }.getOrNull() ?: return null
        return ((targetMs - nowMs) / 1_000L).coerceAtLeast(0L)
    }

    private fun parseSearchCandidate(obj: JSONObject): DoubanSearchCandidate? {
        val doubanId = obj.optCleanString("douban_id")?.takeIf { DOUBAN_ID_RE.matches(it) }
            ?: return null
        val title = obj.optCleanString("title") ?: return null
        return DoubanSearchCandidate(
            doubanId = doubanId,
            mediaType = DoubanMediaType.fromWire(obj.optCleanString("media_type")),
            title = title,
            originalTitle = obj.optCleanString("original_title"),
            aka = obj.optStringList("aka"),
            year = obj.optYear("year"),
            seasonNumber = obj.optPositiveInt("season_number"),
            directors = obj.optStringList("directors"),
            actors = obj.optStringList("actors"),
            imdbId = obj.optImdbId("imdb_id"),
            rating = obj.optRating("rating"),
            ratingCount = obj.optPositiveInt("rating_count"),
        )
    }

    private fun parseSubject(obj: JSONObject): DoubanRawSubject? {
        val doubanId = obj.optCleanString("douban_id")?.takeIf { DOUBAN_ID_RE.matches(it) }
            ?: return null
        val title = obj.optCleanString("title") ?: return null
        return DoubanRawSubject(
            doubanId = doubanId,
            mediaType = DoubanMediaType.fromWire(obj.optCleanString("media_type")),
            title = title,
            originalTitle = obj.optCleanString("original_title"),
            aka = obj.optStringList("aka"),
            year = obj.optYear("year"),
            seasonNumber = obj.optPositiveInt("season_number"),
            episodeCount = obj.optPositiveInt("episode_count"),
            genres = obj.optStringList("genres"),
            countries = obj.optStringList("countries"),
            directors = obj.optStringList("directors"),
            actors = obj.optStringList("actors"),
            writers = obj.optStringList("writers"),
            summary = obj.optCleanString("summary"),
            releaseDate = obj.optCleanString("release_date"),
            imdbId = obj.optImdbId("imdb_id"),
            rating = obj.optRating("rating"),
            ratingCount = obj.optPositiveInt("rating_count"),
            fetchedAt = obj.optPositiveLong("fetched_at"),
        )
    }

    private fun JSONObject.optCleanString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val value = optString(key, "").trim()
        return value.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    private fun JSONObject.optStringList(key: String): List<String> {
        if (!has(key) || isNull(key)) return emptyList()
        val array: JSONArray = optJSONArray(key) ?: return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                if (array.isNull(i)) continue
                val value = array.optString(i, "").trim()
                if (value.isNotEmpty() && !value.equals("null", ignoreCase = true)) add(value)
            }
        }
    }

    private fun JSONObject.optNullableLong(key: String): Long? {
        if (!has(key) || isNull(key)) return null
        return when (val value = opt(key)) {
            is Number -> value.toLong()
            is String -> value.trim().toLongOrNull()
            else -> null
        }
    }

    private fun JSONObject.optNullableInt(key: String): Int? {
        val value = optNullableLong(key) ?: return null
        if (value < Int.MIN_VALUE || value > Int.MAX_VALUE) return null
        return value.toInt()
    }

    private fun JSONObject.optPositiveInt(key: String): Int? =
        optNullableInt(key)?.takeIf { it > 0 }

    private fun JSONObject.optPositiveLong(key: String): Long? =
        optNullableLong(key)?.takeIf { it > 0L }

    private fun JSONObject.optYear(key: String): Int? =
        optNullableInt(key)?.takeIf { it in MIN_YEAR..MAX_YEAR }

    private fun JSONObject.optImdbId(key: String): String? {
        val value = optCleanString(key)?.lowercase(Locale.US) ?: return null
        return value.takeIf { IMDB_ID_RE.matches(it) }
    }

    private fun JSONObject.optRating(key: String): Double? {
        if (!has(key) || isNull(key)) return null
        val value = when (val raw = opt(key)) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull()
            else -> null
        } ?: return null
        if (value.isNaN() || value.isInfinite()) return null
        return value.takeIf { it > 0.0 && it <= 10.0 }
    }
}
