package com.livetv.android.data.vod

/** 豆瓣媒体类型；`UNKNOWN` 不参与自动匹配。 */
enum class DoubanMediaType {
    MOVIE,
    TV,
    UNKNOWN;

    fun apiValue(): String? = when (this) {
        MOVIE -> "movie"
        TV -> "tv"
        UNKNOWN -> null
    }

    companion object {
        fun fromWire(raw: String?): DoubanMediaType = when (raw?.trim()?.lowercase()) {
            "movie" -> MOVIE
            "tv" -> TV
            else -> UNKNOWN
        }
    }
}

/** 搜索候选（只含匹配所需字段，不携带图片 URL）。 */
data class DoubanSearchCandidate(
    val doubanId: String,
    val mediaType: DoubanMediaType,
    val title: String,
    val originalTitle: String? = null,
    val aka: List<String> = emptyList(),
    val year: Int? = null,
    val seasonNumber: Int? = null,
    val directors: List<String> = emptyList(),
    val actors: List<String> = emptyList(),
    val imdbId: String? = null,
    val rating: Double? = null,
    val ratingCount: Int? = null,
)

/** 豆瓣详情原始字段（脱敏后仅保留文本与数值，不保留图片 URL）。 */
data class DoubanRawSubject(
    val doubanId: String,
    val mediaType: DoubanMediaType,
    val title: String,
    val originalTitle: String? = null,
    val aka: List<String> = emptyList(),
    val year: Int? = null,
    val seasonNumber: Int? = null,
    val episodeCount: Int? = null,
    val genres: List<String> = emptyList(),
    val countries: List<String> = emptyList(),
    val directors: List<String> = emptyList(),
    val actors: List<String> = emptyList(),
    val writers: List<String> = emptyList(),
    val summary: String? = null,
    val releaseDate: String? = null,
    val imdbId: String? = null,
    val rating: Double? = null,
    val ratingCount: Int? = null,
    val fetchedAt: Long? = null,
)

enum class DoubanProxyErrorCode(val wire: String?) {
    PROXY_AUTH_FAILED("PROXY_AUTH_FAILED"),
    SUBJECT_NOT_FOUND("SUBJECT_NOT_FOUND"),
    NOT_FOUND("NOT_FOUND"),
    INVALID_PARAM("INVALID_PARAM"),
    BAD_REQUEST("BAD_REQUEST"),
    UPSTREAM_RATE_LIMITED("UPSTREAM_RATE_LIMITED"),
    PROXY_RATE_LIMITED("PROXY_RATE_LIMITED"),
    RATE_LIMITED("RATE_LIMITED"),
    UPSTREAM_BLOCKED("UPSTREAM_BLOCKED"),
    UPSTREAM_PARSE_ERROR("UPSTREAM_PARSE_ERROR"),
    UPSTREAM_TIMEOUT("UPSTREAM_TIMEOUT"),
    UPSTREAM_UNAVAILABLE("UPSTREAM_UNAVAILABLE"),
    UPSTREAM_ERROR("UPSTREAM_ERROR"),
    UNKNOWN(null);

    companion object {
        fun fromWire(raw: String?): DoubanProxyErrorCode {
            val normalized = raw?.trim()?.uppercase() ?: return UNKNOWN
            return entries.firstOrNull { it.wire == normalized } ?: UNKNOWN
        }
    }
}

/** 豆瓣传输层结果；失败态只表达传输/业务分类，不携带原始响应正文或凭据。 */
sealed interface DoubanTransportResult {
    data class SearchSuccess(
        val items: List<DoubanSearchCandidate>,
        val maxAgeSeconds: Long? = null,
    ) : DoubanTransportResult

    data class SubjectSuccess(
        val subject: DoubanRawSubject,
        val maxAgeSeconds: Long? = null,
    ) : DoubanTransportResult

    data class AuthError(
        val code: DoubanProxyErrorCode = DoubanProxyErrorCode.PROXY_AUTH_FAILED,
    ) : DoubanTransportResult

    data object NotFound : DoubanTransportResult

    data object InvalidRequest : DoubanTransportResult

    data class RateLimited(
        val retryAfterSec: Long? = null,
        val code: DoubanProxyErrorCode = DoubanProxyErrorCode.RATE_LIMITED,
    ) : DoubanTransportResult

    data class Blocked(
        val code: DoubanProxyErrorCode = DoubanProxyErrorCode.UPSTREAM_BLOCKED,
    ) : DoubanTransportResult

    data object ParseError : DoubanTransportResult

    data class TransientError(
        val code: DoubanProxyErrorCode = DoubanProxyErrorCode.UPSTREAM_ERROR,
        val retryAfterSec: Long? = null,
    ) : DoubanTransportResult
}

/** 同步豆瓣代理传输抽象；实现不得在日志或异常中暴露 token。 */
interface DoubanTransport {
    fun search(
        query: String,
        mediaType: DoubanMediaType,
        year: Int? = null,
        limit: Int = DEFAULT_SEARCH_LIMIT,
    ): DoubanTransportResult

    fun subject(
        doubanId: String,
        mediaType: DoubanMediaType = DoubanMediaType.UNKNOWN,
    ): DoubanTransportResult

    /**
     * 详情获取的可选 IMDb 校验路径（冷路径 P1 补查 Top 2 专用）。
     *
     * 默认实现忽略 [requireImdbId] 并回落至两参版本，保持既有代理传输与测试实现兼容；
     * 直连实现可覆盖本方法，在 [requireImdbId] 为 true 时改走能返回 IMDb ID 的详情端点。
     */
    fun subject(
        doubanId: String,
        mediaType: DoubanMediaType,
        requireImdbId: Boolean = false,
    ): DoubanTransportResult = subject(doubanId, mediaType)

    /** 是否支持以 IMDb ID 直接发起搜索；仅直连模式开启，代理与旧实现默认关闭。 */
    val supportsImdbQuerySearch: Boolean get() = false

    /**
     * 冷路径是否应避免默认使用桌面 HTML 补查 IMDb（优先本地 P2/P3 + Rexxar）。
     * 仅直连模式开启，代理与旧实现默认关闭。
     */
    val prefersDetailWithoutHtmlImdb: Boolean get() = false

    companion object {
        const val DEFAULT_SEARCH_LIMIT: Int = 8
    }
}
