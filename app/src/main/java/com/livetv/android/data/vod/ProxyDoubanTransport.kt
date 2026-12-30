package com.livetv.android.data.vod

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** 可注入的同步 HTTP 执行结果；错误态不包含响应正文或请求头。 */
enum class DoubanHttpFailure {
    TIMEOUT,
    IO,
    TOO_LARGE,
}

data class DoubanHttpRequest(
    val url: String,
    val headers: Map<String, String>,
    val timeoutMs: Int,
    /** 本次调用的响应体读取上限；null 时沿用执行器默认上限。 */
    val maxResponseBytes: Int? = null,
)

data class DoubanHttpResponse(
    val status: Int = 0,
    val headers: Map<String, String> = emptyMap(),
    val body: String = "",
    val failure: DoubanHttpFailure? = null,
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    /** 重定向响应头；直连传输据此识别 `sec.douban.com` 等反爬跳转。 */
    fun location(): String? = header("Location")
}

fun interface DoubanHttpExecutor {
    fun execute(request: DoubanHttpRequest): DoubanHttpResponse
}

/** `/healthz` 连通性结果；与熔断器、缓存、索引完全解耦。 */
sealed interface DoubanHealthCheckResult {
    data class Healthy(val elapsedMs: Long) : DoubanHealthCheckResult
    data class AuthFailed(val httpCode: Int, val elapsedMs: Long) : DoubanHealthCheckResult
    data class Unreachable(
        val httpCode: Int? = null,
        val elapsedMs: Long? = null,
    ) : DoubanHealthCheckResult

    data object InvalidUrl : DoubanHealthCheckResult
}

/**
 * 豆瓣代理同步传输实现。
 *
 * 搜索单次 2 秒、详情单次 3 秒；默认执行器使用项目同量级的 JDK `HttpURLConnection`
 * 同步基线（参考 `MgtvHttpClient` / `CctvEpgHttpClient`），保留非 2xx 响应正文与响应头，
 * 以便按契约解析 `UPSTREAM_BLOCKED` 与 `Retry-After`。支持注入执行器做纯 JVM 测试。
 */
class ProxyDoubanTransport(
    private val baseUrlProvider: () -> String?,
    private val tokenProvider: () -> String? = { null },
    private val executor: DoubanHttpExecutor = UrlConnectionDoubanHttpExecutor(),
    private val diagnosticLogger: (String) -> Unit = {},
    private val requestLogger: (String) -> Unit = {},
    private val nowMs: () -> Long = System::currentTimeMillis,
) : DoubanTransport {

    constructor(
        baseUrl: String,
        token: String? = null,
        executor: DoubanHttpExecutor = UrlConnectionDoubanHttpExecutor(),
        diagnosticLogger: (String) -> Unit = {},
        requestLogger: (String) -> Unit = {},
    ) : this(
        baseUrlProvider = { baseUrl },
        tokenProvider = { token },
        executor = executor,
        diagnosticLogger = diagnosticLogger,
        requestLogger = requestLogger,
    )

    override fun search(
        query: String,
        mediaType: DoubanMediaType,
        year: Int?,
        limit: Int,
    ): DoubanTransportResult {
        val base = normalizeBaseUrl(baseUrlProvider()) ?: return DoubanTransportResult.InvalidRequest
        val media = mediaType.apiValue() ?: return DoubanTransportResult.InvalidRequest
        val cleanedQuery = query.trim()
        if (cleanedQuery.isEmpty()) return DoubanTransportResult.InvalidRequest
        val encodedQuery = URLEncoder.encode(cleanedQuery, StandardCharsets.UTF_8.name())
            .replace("+", "%20")
        val queryParts = buildList {
            add("q=$encodedQuery")
            add("type=$media")
            year?.let { add("year=$it") }
            add("limit=${limit.coerceIn(1, 32)}")
        }
        val url = "$base/v1/search?${queryParts.joinToString("&")}"
        return execute(url, isSearch = true, timeoutMs = SEARCH_TIMEOUT_MS)
    }

    override fun subject(
        doubanId: String,
        mediaType: DoubanMediaType,
    ): DoubanTransportResult {
        val base = normalizeBaseUrl(baseUrlProvider()) ?: return DoubanTransportResult.InvalidRequest
        if (!DOUBAN_ID_RE.matches(doubanId)) return DoubanTransportResult.InvalidRequest
        val type = mediaType.apiValue()
        val url = if (type == null) {
            "$base/v1/subject/$doubanId"
        } else {
            "$base/v1/subject/$doubanId?type=$type"
        }
        return execute(url, isSearch = false, timeoutMs = SUBJECT_TIMEOUT_MS)
    }

    /** 代理模式忽略 [requireImdbId]，保持既有行为不变。 */
    override fun subject(
        doubanId: String,
        mediaType: DoubanMediaType,
        requireImdbId: Boolean,
    ): DoubanTransportResult = subject(doubanId, mediaType)

    /** 手工 `/healthz` 连通性探测：独立超时 3 秒，不进入熔断器，不写缓存。 */
    fun checkHealthz(baseUrl: String?, token: String?): DoubanHealthCheckResult {
        val normalized = normalizeBaseUrl(baseUrl) ?: return DoubanHealthCheckResult.InvalidUrl
        val started = nowMs()
        requestLogger("douban.proxy request=healthz")
        val headers = LinkedHashMap<String, String>()
        headers["Accept"] = "application/json"
        val trimmedToken = token?.trim().orEmpty()
        if (trimmedToken.isNotEmpty()) {
            headers["Authorization"] = "Bearer $trimmedToken"
        }
        val response = try {
            executor.execute(
                DoubanHttpRequest(
                    url = "$normalized/healthz",
                    headers = headers,
                    timeoutMs = HEALTHZ_TIMEOUT_MS,
                ),
            )
        } catch (_: SocketTimeoutException) {
            return DoubanHealthCheckResult.Unreachable(
                elapsedMs = (nowMs() - started).coerceAtLeast(0L),
            )
        } catch (_: IOException) {
            return DoubanHealthCheckResult.Unreachable(
                elapsedMs = (nowMs() - started).coerceAtLeast(0L),
            )
        } catch (_: Exception) {
            return DoubanHealthCheckResult.Unreachable(
                elapsedMs = (nowMs() - started).coerceAtLeast(0L),
            )
        }
        logDiagnostics(response)
        val elapsed = (nowMs() - started).coerceAtLeast(0L)
        if (response.failure != null) {
            return DoubanHealthCheckResult.Unreachable(elapsedMs = elapsed)
        }
        return when (response.status) {
            in 200..299 -> DoubanHealthCheckResult.Healthy(elapsed)
            401, 403 -> DoubanHealthCheckResult.AuthFailed(response.status, elapsed)
            else -> DoubanHealthCheckResult.Unreachable(
                httpCode = response.status,
                elapsedMs = elapsed,
            )
        }
    }

    private fun execute(
        url: String,
        isSearch: Boolean,
        timeoutMs: Int,
    ): DoubanTransportResult {
        val headers = LinkedHashMap<String, String>()
        headers["Accept"] = "application/json"
        val token = tokenProvider()?.trim().orEmpty()
        if (token.isNotEmpty()) {
            headers["Authorization"] = "Bearer $token"
        }
        requestLogger("douban.proxy request=${if (isSearch) "search" else "subject"}")
        val response = try {
            executor.execute(
                DoubanHttpRequest(
                    url = url,
                    headers = headers,
                    timeoutMs = timeoutMs,
                ),
            )
        } catch (_: SocketTimeoutException) {
            return DoubanTransportResult.TransientError(
                code = DoubanProxyErrorCode.UPSTREAM_TIMEOUT,
            )
        } catch (_: IOException) {
            return DoubanTransportResult.TransientError(
                code = DoubanProxyErrorCode.UPSTREAM_UNAVAILABLE,
            )
        } catch (_: Exception) {
            return DoubanTransportResult.TransientError(
                code = DoubanProxyErrorCode.UPSTREAM_UNAVAILABLE,
            )
        }
        logDiagnostics(response)
        response.failure?.let { failure ->
            return when (failure) {
                DoubanHttpFailure.TIMEOUT -> DoubanTransportResult.TransientError(
                    code = DoubanProxyErrorCode.UPSTREAM_TIMEOUT,
                )
                DoubanHttpFailure.IO -> DoubanTransportResult.TransientError(
                    code = DoubanProxyErrorCode.UPSTREAM_UNAVAILABLE,
                )
                DoubanHttpFailure.TOO_LARGE -> DoubanTransportResult.ParseError
            }
        }
        if (response.status in 200..299) {
            val cacheControl = response.header("Cache-Control")
            return if (isSearch) {
                DoubanProxyJsonParser.parseSearchResponse(response.body, cacheControl)
            } else {
                DoubanProxyJsonParser.parseSubjectResponse(response.body, cacheControl)
            }
        }
        return DoubanProxyJsonParser.parseErrorResponse(
            httpCode = response.status,
            body = response.body,
            retryAfterHeader = response.header("Retry-After"),
        )
    }

    private fun logDiagnostics(response: DoubanHttpResponse) {
        val cache = sanitizeHeaderValue(response.header("X-Proxy-Cache"))
        val source = sanitizeHeaderValue(response.header("X-Upstream-Source"))
        val requestId = sanitizeHeaderValue(response.header("X-Request-Id"))
        if (cache == null && source == null && requestId == null) return
        runCatching {
            diagnosticLogger(
                "douban.proxy cache=${cache ?: "-"} source=${source ?: "-"} request=${requestId ?: "-"}",
            )
        }
    }

    private fun sanitizeHeaderValue(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return value.filter { it.isLetterOrDigit() || it in "-_.:".toSet() }.take(64)
    }

    companion object {
        const val SEARCH_TIMEOUT_MS: Int = 2_000
        const val SUBJECT_TIMEOUT_MS: Int = 3_000
        const val HEALTHZ_TIMEOUT_MS: Int = 3_000
        const val MAX_RESPONSE_BYTES: Int = 512 * 1024

        private val DOUBAN_ID_RE = Regex("^\\d{4,12}$")

        /** 允许 http / https；去掉首尾空白与末尾 `/`，拒绝 userinfo、query、fragment。 */
        fun normalizeBaseUrl(raw: String?): String? {
            val trimmed = raw?.trim()?.trimEnd('/') ?: return null
            if (trimmed.isEmpty()) return null
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
            if (uri.host.isNullOrBlank()) return null
            return trimmed
        }
    }
}

/**
 * 默认同步 HTTP 执行器：沿用项目 `HttpURLConnection` 最小客户端基线，
 * 按请求设置连接/读取超时、禁止自动重定向并限制响应体大小。
 */
class UrlConnectionDoubanHttpExecutor(
    private val maxResponseBytes: Int = ProxyDoubanTransport.MAX_RESPONSE_BYTES,
) : DoubanHttpExecutor {

    override fun execute(request: DoubanHttpRequest): DoubanHttpResponse {
        val parsed = runCatching { URL(request.url) }.getOrNull()
            ?: return DoubanHttpResponse(failure = DoubanHttpFailure.IO)
        val protocol = parsed.protocol?.lowercase()
        if (protocol != "http" && protocol != "https") {
            return DoubanHttpResponse(failure = DoubanHttpFailure.IO)
        }
        if (parsed.host.isNullOrBlank()) {
            return DoubanHttpResponse(failure = DoubanHttpFailure.IO)
        }
        var connection: HttpURLConnection? = null
        return try {
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = request.timeoutMs
                readTimeout = request.timeoutMs
                instanceFollowRedirects = false
                request.headers.forEach { (name, value) ->
                    setRequestProperty(name, value)
                }
            }
            connection = conn
            val status = conn.responseCode
            val stream: InputStream? = if (status in 200..299) {
                conn.inputStream
            } else {
                conn.errorStream
            }
            val effectiveCap = request.maxResponseBytes
                ?.takeIf { it > 0 }
                ?: maxResponseBytes
            val body = stream?.use { readCapped(it, effectiveCap) }
            if (body == null) {
                // 保留状态码与响应头（含 Location），供直连模式识别反爬重定向；
                // 代理模式的既有映射仍按 failure 优先处理，行为不变。
                DoubanHttpResponse(
                    status = status,
                    headers = conn.headerFields.entries
                        .filter { it.key != null }
                        .associate { it.key!! to it.value.joinToString(", ") },
                    failure = DoubanHttpFailure.TOO_LARGE,
                )
            } else {
                DoubanHttpResponse(
                    status = status,
                    headers = conn.headerFields.entries
                        .filter { it.key != null }
                        .associate { it.key!! to it.value.joinToString(", ") },
                    body = body,
                )
            }
        } catch (_: SocketTimeoutException) {
            DoubanHttpResponse(failure = DoubanHttpFailure.TIMEOUT)
        } catch (_: IOException) {
            DoubanHttpResponse(failure = DoubanHttpFailure.IO)
        } catch (_: Exception) {
            DoubanHttpResponse(failure = DoubanHttpFailure.IO)
        } finally {
            connection?.disconnect()
        }
    }

    private fun readCapped(
        input: InputStream,
        cap: Int = maxResponseBytes,
    ): String? {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = input.read(chunk)
            if (read <= 0) break
            total += read
            if (total > cap) return null
            buffer.write(chunk, 0, read)
        }
        return String(buffer.toByteArray(), StandardCharsets.UTF_8)
    }
}
