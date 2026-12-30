package com.livetv.android.data.vod

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * 豆瓣直连传输实现（纯客户端、零私有签名、零图片抓取）。
 *
 * - 搜索：`GET https://movie.douban.com/j/subject_suggest?q=...`
 * - 详情热路径：移动端 Rexxar JSON（`m.douban.com/rexxar/api/v2/{movie|tv}/{id}`）
 * - 详情 IMDb 校验路径：桌面详情页 HTML（`movie.douban.com/subject/{id}/`），由
 *   [DoubanHtmlSubjectParser] 解析 `JSON-LD` 与 `#info`
 *
 * 所有请求都经过全局 [DirectRequestPacer] 节流；遇到反爬/风控立即返回失败态，
 * 绝不做二次降级抓取。Cookie 仅来自可选个人提供器，不进入任何日志或异常信息。
 */
class DirectDoubanTransport(
    private val cookieProvider: () -> String? = { null },
    private val httpExecutor: DoubanHttpExecutor = UrlConnectionDoubanHttpExecutor(),
    private val pacer: DirectRequestPacer = DirectRequestPacer(),
    private val logSink: ((String) -> Unit)? = null,
) : DoubanTransport {

    /**
     * subject_suggest 的解析结果不携带 imdbId，且该端点不接受 tt 查询；
     * 直连冷路径直接走标题/原名搜索，避免一轮必空的 IMDb 搜索与其节流等待。
     */
    override val supportsImdbQuerySearch: Boolean = false

    override val prefersDetailWithoutHtmlImdb: Boolean = true

    override fun search(
        query: String,
        mediaType: DoubanMediaType,
        year: Int?,
        limit: Int,
    ): DoubanTransportResult {
        val cleanedQuery = query.trim()
        if (cleanedQuery.isEmpty()) return DoubanTransportResult.InvalidRequest
        val encoded = URLEncoder.encode(cleanedQuery, StandardCharsets.UTF_8.name())
            .replace("+", "%20")
        val url = "$SEARCH_ENDPOINT?q=$encoded"
        val waitStartNs = System.nanoTime()
        pacer.acquire()
        val waitMs = elapsedMs(waitStartNs)
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = DESKTOP_USER_AGENT
        headers["Accept"] = "application/json"
        headers["Referer"] = "https://movie.douban.com/"
        cookieHeaderOrNull()?.let { headers["Cookie"] = it }
        val requestStartNs = System.nanoTime()
        val response = execute(
            DoubanHttpRequest(
                url = url,
                headers = headers,
                timeoutMs = SEARCH_TIMEOUT_MS,
            ),
        )
        val result = run {
            mapStatusOrFailure(response)?.let { return@run it }
            val body = response.body
            if (body.isBlank()) return@run DoubanTransportResult.SearchSuccess(emptyList())
            if (containsBlockMarker(body)) return@run DoubanTransportResult.Blocked()
            val items = runCatching { JSONArray(body) }.getOrNull()
                ?: return@run DoubanTransportResult.ParseError
            val candidates = ArrayList<DoubanSearchCandidate>(items.length())
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                parseSearchItem(item)?.let { candidates += it }
            }
            DoubanTransportResult.SearchSuccess(candidates)
        }
        logRequest(
            op = "suggest",
            idLabel = "qlen:${cleanedQuery.length}",
            waitMs = waitMs,
            requestStartNs = requestStartNs,
            response = response,
            result = result,
            isHtml = false,
        )
        return result
    }

    override fun subject(
        doubanId: String,
        mediaType: DoubanMediaType,
    ): DoubanTransportResult = subject(doubanId, mediaType, requireImdbId = false)

    override fun subject(
        doubanId: String,
        mediaType: DoubanMediaType,
        requireImdbId: Boolean,
    ): DoubanTransportResult {
        if (!DOUBAN_ID_RE.matches(doubanId)) return DoubanTransportResult.InvalidRequest
        return if (requireImdbId) {
            fetchHtmlSubject(doubanId)
        } else {
            fetchRexxarSubject(doubanId, mediaType)
        }
    }

    /** P1 校验专用：只打一次桌面详情页，返回可含 IMDb ID 的详情。 */
    private fun fetchHtmlSubject(doubanId: String): DoubanTransportResult {
        val waitStartNs = System.nanoTime()
        pacer.acquire()
        val waitMs = elapsedMs(waitStartNs)
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = DESKTOP_USER_AGENT
        headers["Accept"] = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        headers["Accept-Language"] = "zh-CN,zh;q=0.9,en;q=0.8"
        headers["Referer"] = "https://movie.douban.com/"
        cookieHeaderOrNull()?.let { headers["Cookie"] = it }
        val requestStartNs = System.nanoTime()
        val response = execute(
            DoubanHttpRequest(
                url = "$SUBJECT_HTML_BASE$doubanId/",
                headers = headers,
                timeoutMs = SUBJECT_HTML_TIMEOUT_MS,
                maxResponseBytes = HTML_MAX_RESPONSE_BYTES,
            ),
        )
        val result = DoubanHtmlSubjectParser.parse(doubanId, response)
        logRequest(
            op = "html",
            idLabel = doubanId,
            waitMs = waitMs,
            requestStartNs = requestStartNs,
            response = response,
            result = result,
            isHtml = true,
        )
        return result
    }

    /** Rexxar 详情热路径；任何风控/限流/瞬时错误都立即返回，绝不降级抓 HTML。 */
    private fun fetchRexxarSubject(
        doubanId: String,
        mediaType: DoubanMediaType,
    ): DoubanTransportResult = when (mediaType) {
        DoubanMediaType.MOVIE -> requestRexxar(doubanId, "movie")
        DoubanMediaType.TV -> requestRexxar(doubanId, "tv")
        DoubanMediaType.UNKNOWN -> {
            val movieResult = requestRexxar(doubanId, "movie")
            if (movieResult == DoubanTransportResult.NotFound) {
                requestRexxar(doubanId, "tv")
            } else {
                movieResult
            }
        }
    }

    private fun requestRexxar(
        doubanId: String,
        kind: String,
    ): DoubanTransportResult {
        val waitStartNs = System.nanoTime()
        pacer.acquire()
        val waitMs = elapsedMs(waitStartNs)
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = MOBILE_USER_AGENT
        headers["Referer"] = "https://m.douban.com/movie/subject/$doubanId/"
        headers["Origin"] = "https://m.douban.com"
        headers["Accept"] = "application/json, text/plain, */*"
        cookieHeaderOrNull()?.let { headers["Cookie"] = it }
        val requestStartNs = System.nanoTime()
        val response = execute(
            DoubanHttpRequest(
                url = "$REXXAR_BASE/$kind/$doubanId?ck=&for_mobile=1",
                headers = headers,
                timeoutMs = SUBJECT_REXXAR_TIMEOUT_MS,
            ),
        )
        val result = run {
            mapStatusOrFailure(response)?.let { return@run it }
            if (containsBlockMarker(response.body)) return@run DoubanTransportResult.Blocked()
            val root = runCatching { JSONObject(response.body) }.getOrNull()
                ?: return@run DoubanTransportResult.ParseError
            parseRexxarSubject(doubanId, kind, root)
        }
        logRequest(
            op = "rexxar_$kind",
            idLabel = doubanId,
            waitMs = waitMs,
            requestStartNs = requestStartNs,
            response = response,
            result = result,
            isHtml = false,
        )
        return result
    }

    private fun parseRexxarSubject(
        requestedId: String,
        requestedKind: String,
        root: JSONObject,
    ): DoubanTransportResult {
        val title = root.optCleanString("title") ?: return DoubanTransportResult.ParseError
        val doubanId = root.optCleanString("id")
            ?.takeIf { DOUBAN_ID_RE.matches(it) }
            ?: requestedId
        val wireType = DoubanMediaType.fromWire(root.optCleanString("type")).let { parsed ->
            if (parsed == DoubanMediaType.UNKNOWN) DoubanMediaType.fromWire(requestedKind) else parsed
        }
        val episodeCount = root.optPositiveInt("episodes_count")
        val mediaType = when {
            wireType != DoubanMediaType.UNKNOWN -> wireType
            episodeCount != null -> DoubanMediaType.TV
            else -> DoubanMediaType.UNKNOWN
        }
        val ratingObject = root.optJSONObject("rating")
        val rating = ratingValueOf(ratingObject)
        val ratingCount = ratingCountOf(ratingObject)

        val subject = DoubanRawSubject(
            doubanId = doubanId,
            mediaType = mediaType,
            title = title,
            originalTitle = root.optCleanString("original_title"),
            aka = root.optNamesList("aka"),
            year = root.optYear("year"),
            seasonNumber = null,
            episodeCount = episodeCount,
            genres = root.optNamesList("genres"),
            countries = root.optNamesList("countries"),
            directors = root.optNamesList("directors"),
            actors = root.optNamesList("actors"),
            writers = emptyList(),
            summary = cleanSummary(root.optCleanString("intro")),
            releaseDate = null,
            imdbId = null,
            rating = rating,
            ratingCount = ratingCount,
            fetchedAt = null,
        )
        return DoubanTransportResult.SubjectSuccess(subject)
    }

    private fun parseSearchItem(obj: JSONObject): DoubanSearchCandidate? {
        val id = obj.optCleanString("id")
            ?.takeIf { DOUBAN_ID_RE.matches(it) }
            ?: return null
        val title = obj.optCleanString("title") ?: return null
        val wireType = obj.optCleanString("type")?.lowercase(Locale.US)
        val originalTitle = obj.optCleanString("sub_title")
        val year = obj.optYear("year")
        // episode 为正整数字符串（或数字）时，subject_suggest 常把剧集误标为 movie。
        val episode = obj.optPositiveInt("episode")
        val mediaType = when {
            episode != null -> DoubanMediaType.TV
            wireType == "tv" -> DoubanMediaType.TV
            SEASON_TITLE_RE.containsMatchIn(title) -> DoubanMediaType.TV
            wireType == "movie" -> DoubanMediaType.MOVIE
            else -> DoubanMediaType.UNKNOWN
        }
        return DoubanSearchCandidate(
            doubanId = id,
            mediaType = mediaType,
            title = title,
            originalTitle = originalTitle,
            aka = emptyList(),
            year = year,
            seasonNumber = null,
            directors = emptyList(),
            actors = emptyList(),
            imdbId = null,
            rating = null,
            ratingCount = null,
        )
    }

    private fun execute(request: DoubanHttpRequest): DoubanHttpResponse = try {
        httpExecutor.execute(request)
    } catch (_: SocketTimeoutException) {
        DoubanHttpResponse(failure = DoubanHttpFailure.TIMEOUT)
    } catch (_: IOException) {
        DoubanHttpResponse(failure = DoubanHttpFailure.IO)
    } catch (_: Exception) {
        DoubanHttpResponse(failure = DoubanHttpFailure.IO)
    }

    /**
     * 状态码/重定向/瞬时失败统一映射。
     *
     * 顺序刻意先判状态（含 3xx 的 Location 反爬跳转），再判 `failure`，
     * 这样执行器在空响应体（如 302）时保留的状态码与响应头仍能生效。
     */
    private fun mapStatusOrFailure(response: DoubanHttpResponse): DoubanTransportResult? {
        val retryAfter = DoubanProxyJsonParser.parseRetryAfterSeconds(response.header("Retry-After"))
        when (response.status) {
            301, 302, 303, 307, 308 -> {
                val location = response.location()?.lowercase(Locale.US).orEmpty()
                return if (BLOCK_LOCATION_MARKERS.any { location.contains(it) }) {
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
        return null
    }

    private fun containsBlockMarker(body: String): Boolean {
        val value = body.lowercase(Locale.US)
        return BLOCK_BODY_MARKERS.any { value.contains(it) }
    }

    private fun logRequest(
        op: String,
        idLabel: String,
        waitMs: Long,
        requestStartNs: Long,
        response: DoubanHttpResponse,
        result: DoubanTransportResult,
        isHtml: Boolean,
    ) {
        val sink = logSink ?: return
        val durMs = elapsedMs(requestStartNs)
        val http = if (response.status > 0) {
            response.status.toString()
        } else {
            response.failure?.name?.lowercase(Locale.US) ?: "unknown"
        }
        val bodyBytes = runCatching {
            response.body.toByteArray(Charsets.UTF_8).size
        }.getOrDefault(0)
        val line = "douban.direct op=$op id=$idLabel waitMs=$waitMs http=$http " +
            "durMs=$durMs loc=${locationLabel(response.location())} " +
            "outcome=${outcomeTag(result)} reason=${reasonTag(response, result, isHtml)} " +
            "bodyBytes=$bodyBytes"
        runCatching { sink(line) }
    }

    private fun elapsedMs(startNs: Long): Long =
        ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)

    private fun outcomeTag(result: DoubanTransportResult): String = when (result) {
        is DoubanTransportResult.SearchSuccess ->
            if (result.items.isEmpty()) "empty" else "ok"
        is DoubanTransportResult.SubjectSuccess -> "ok"
        DoubanTransportResult.NotFound -> "not_found"
        is DoubanTransportResult.Blocked -> "blocked"
        is DoubanTransportResult.RateLimited -> "rate_limited"
        DoubanTransportResult.ParseError,
        DoubanTransportResult.InvalidRequest -> "parse_err"
        is DoubanTransportResult.TransientError,
        is DoubanTransportResult.AuthError -> "transient"
    }

    private fun reasonTag(
        response: DoubanHttpResponse,
        result: DoubanTransportResult,
        isHtml: Boolean,
    ): String {
        val status = response.status
        if (status in 300..399) {
            val location = response.location()?.lowercase(Locale.US).orEmpty()
            val marker = when {
                location.contains("sec.douban.com") -> "sec"
                location.contains("accounts.douban.com") -> "accounts"
                location.contains("misc/sorry") -> "sorry"
                else -> "other"
            }
            return "redirect_$marker"
        }
        response.failure?.let { return "failure_${it.name.lowercase(Locale.US)}" }
        if (status == 403 || status == 418) return "http_$status"
        if (status == 429) return "http_429"
        if (status == 404) return "http_404"
        if (status == 400) return "http_400"
        if (status in 500..599) return "http_$status"
        if (status !in 200..299) return "http_$status"
        if (result is DoubanTransportResult.Blocked) {
            val body = response.body.lowercase(Locale.US)
            return when {
                body.contains("sec.douban.com") -> "body_marker_sec"
                body.contains("<title>禁止访问") -> "body_marker_title"
                body.contains("检测到有异常请求") -> "body_marker_abnormal"
                body.contains("登录豆瓣") -> "body_marker_login"
                else -> "blocked"
            }
        }
        return when (result) {
            is DoubanTransportResult.SearchSuccess ->
                if (result.items.isEmpty()) "empty_response" else "ok"
            is DoubanTransportResult.SubjectSuccess -> "ok"
            DoubanTransportResult.NotFound -> "not_found"
            is DoubanTransportResult.RateLimited -> "rate_limited"
            DoubanTransportResult.ParseError ->
                if (isHtml) "html_parse_error" else "json_parse_error"
            DoubanTransportResult.InvalidRequest -> "invalid_request"
            is DoubanTransportResult.TransientError -> "transient"
            is DoubanTransportResult.AuthError -> "auth"
            is DoubanTransportResult.Blocked -> "blocked"
        }
    }

    /** 仅输出 host + path，剥离 scheme、userinfo、query 与 fragment。 */
    private fun locationLabel(raw: String?): String {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return "none"
        val uri = runCatching { URI(value) }.getOrNull()
        val host = uri?.host?.takeIf { it.isNotBlank() }
        if (uri != null && host != null) {
            val path = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
            return (host + path).take(120)
        }
        if (value.startsWith("/")) {
            return value.substringBefore('?').substringBefore('#').take(120)
        }
        return "other"
    }

    /** 可选个人 Cookie：清洗控制字符、去空白；空串不发 Cookie 头。 */
    private fun cookieHeaderOrNull(): String? {
        val raw = runCatching { cookieProvider() }.getOrNull() ?: return null
        val cleaned = raw.filterNot { it.isISOControl() }.trim()
        return cleaned.takeIf { it.isNotEmpty() }
    }

    private fun ratingValueOf(ratingObject: JSONObject?): Double? {
        if (ratingObject == null) return null
        val value = when (val raw = ratingObject.opt("value")) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull()
            else -> null
        } ?: return null
        if (value.isNaN() || value.isInfinite()) return null
        return value.takeIf { it > 0.0 && it <= 10.0 }
    }

    private fun ratingCountOf(ratingObject: JSONObject?): Int? {
        if (ratingObject == null) return null
        val count = when (val raw = ratingObject.opt("count")) {
            is Number -> raw.toLong()
            is String -> raw.trim().toLongOrNull()
            else -> null
        } ?: return null
        return count.takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt()
    }

    private fun cleanSummary(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
            ?: return null
        val withoutSuffix = COPYRIGHT_SUFFIX_RE.replace(value, "").trim()
        val collapsed = WHITESPACE_RE.replace(withoutSuffix, " ").trim()
        return collapsed.takeIf { it.isNotEmpty() }
    }

    private fun cleanScalar(raw: String): String? {
        val value = raw.trim()
        return value.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    private fun JSONObject.optCleanString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val text = when (val raw = opt(key)) {
            is String -> raw
            is Number -> raw.toString()
            else -> return null
        }.trim()
        return text.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    private fun JSONObject.optNamesList(key: String): List<String> {
        if (!has(key) || isNull(key)) return emptyList()
        val array = optJSONArray(key) ?: return when (val raw = opt(key)) {
            is String -> listOfNotNull(cleanScalar(raw))
            else -> emptyList()
        }
        return buildList {
            for (i in 0 until array.length()) {
                when (val item = array.opt(i)) {
                    is JSONObject -> item.optCleanString("name")?.let(::add)
                    is String -> cleanScalar(item)?.let(::add)
                    is Number -> cleanScalar(item.toString())?.let(::add)
                }
            }
        }
    }

    private fun JSONObject.optPositiveInt(key: String): Int? {
        if (!has(key) || isNull(key)) return null
        val value = when (val raw = opt(key)) {
            is Number -> raw.toLong()
            is String -> raw.trim().toLongOrNull()
            else -> null
        } ?: return null
        return value.takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt()
    }

    private fun JSONObject.optYear(key: String): Int? {
        if (!has(key) || isNull(key)) return null
        val value = when (val raw = opt(key)) {
            is Number -> raw.toDouble().takeIf { it.isFinite() }?.toInt()
            is String -> raw.trim().toIntOrNull()
            else -> null
        } ?: return null
        return value.takeIf { it in MIN_YEAR..MAX_YEAR }
    }

    companion object {
        const val SEARCH_ENDPOINT: String = "https://movie.douban.com/j/subject_suggest"
        const val SUBJECT_HTML_BASE: String = "https://movie.douban.com/subject/"
        const val REXXAR_BASE: String = "https://m.douban.com/rexxar/api/v2"
        const val SEARCH_TIMEOUT_MS: Int = 3_000
        const val SUBJECT_REXXAR_TIMEOUT_MS: Int = 3_000
        const val SUBJECT_HTML_TIMEOUT_MS: Int = 4_000
        const val HTML_MAX_RESPONSE_BYTES: Int = 512 * 1024
        const val MIN_YEAR: Int = 1888
        const val MAX_YEAR: Int = 2100

        const val DESKTOP_USER_AGENT: String =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        const val MOBILE_USER_AGENT: String =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 16_6 like Mac OS X) AppleWebKit/605.1.15 " +
                "(KHTML, like Gecko) Version/16.6 Mobile/15E148 Safari/604.1"

        private val DOUBAN_ID_RE = Regex("^\\d{4,12}$")
        private val SEASON_TITLE_RE = Regex(
            "第[0-9一二三四五六七八九十]+季|Season\\s*\\d+",
            RegexOption.IGNORE_CASE,
        )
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
    }
}
