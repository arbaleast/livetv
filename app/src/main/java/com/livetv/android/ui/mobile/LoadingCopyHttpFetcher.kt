package com.livetv.android.ui.mobile

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * 远程加载文案 HTTP 拉取结果（纯 Kotlin）。
 */
sealed interface LoadingCopyFetchResult {
    data class Success(val body: String, val etag: String?) : LoadingCopyFetchResult
    data class NotModified(val etag: String?) : LoadingCopyFetchResult
    data class Failed(val reason: String) : LoadingCopyFetchResult
}

/**
 * 远程加载文案 HTTP 拉取接口（纯 Kotlin，便于 JVM 单测注入）。
 */
fun interface LoadingCopyHttpFetcher {
    fun fetch(url: String, ifNoneMatch: String?): LoadingCopyFetchResult
}

/**
 * 基于 JDK [HttpURLConnection] 的轻量只读拉取实现：
 * - 连接/读取超时各 3000ms；
 * - 响应体硬上限 64KB；
 * - 支持 `If-None-Match` 与 `304 Not Modified`；
 * - 支持最多 3 跳 `301/302/307/308` GET 重定向，严禁 `https -> http` 协议降级
 *   （明文 `http` 仅允许 `127.0.0.1` / `localhost` 测试场景）。
 */
class HttpUrlConnectionLoadingCopyFetcher(
    private val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = READ_TIMEOUT_MS,
    private val maxResponseBytes: Int = MAX_RESPONSE_BYTES,
    private val maxRedirects: Int = MAX_REDIRECTS,
) : LoadingCopyHttpFetcher {

    override fun fetch(url: String, ifNoneMatch: String?): LoadingCopyFetchResult {
        var currentUrl = parseAllowedUrl(url, previousProtocol = null)
            ?: return LoadingCopyFetchResult.Failed("invalid or disallowed url")

        var redirects = 0
        while (true) {
            var connection: HttpURLConnection? = null
            try {
                connection = (currentUrl.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    instanceFollowRedirects = false
                    setRequestProperty("Accept", "application/json")
                    if (!ifNoneMatch.isNullOrBlank()) {
                        setRequestProperty("If-None-Match", ifNoneMatch)
                    }
                }

                val status = connection.responseCode
                val responseEtag = connection.getHeaderField("ETag")?.trim()?.takeIf { it.isNotEmpty() }

                if (status == HttpURLConnection.HTTP_NOT_MODIFIED) {
                    return LoadingCopyFetchResult.NotModified(responseEtag ?: ifNoneMatch)
                }

                if (status in REDIRECT_CODES) {
                    if (redirects >= maxRedirects) {
                        return LoadingCopyFetchResult.Failed("too many redirects")
                    }
                    val location = connection.getHeaderField("Location")?.trim()
                        ?: return LoadingCopyFetchResult.Failed("missing redirect location")
                    val resolved = runCatching { URL(currentUrl, location) }.getOrNull()
                        ?: return LoadingCopyFetchResult.Failed("invalid redirect url")
                    val checked = parseAllowedUrl(resolved.toString(), previousProtocol = currentUrl.protocol)
                        ?: return LoadingCopyFetchResult.Failed("disallowed redirect or protocol downgrade")
                    currentUrl = checked
                    redirects += 1
                    continue
                }

                if (status !in 200..299) {
                    return LoadingCopyFetchResult.Failed("http $status")
                }

                val contentLength = connection.contentLength
                if (contentLength > maxResponseBytes) {
                    return LoadingCopyFetchResult.Failed("response exceeds limit")
                }

                val body = connection.inputStream?.use { readCapped(it) }
                    ?: return LoadingCopyFetchResult.Failed("response exceeds limit")
                return LoadingCopyFetchResult.Success(body = body, etag = responseEtag)
            } catch (e: Exception) {
                return LoadingCopyFetchResult.Failed(e.message ?: e.javaClass.simpleName)
            } finally {
                runCatching { connection?.disconnect() }
            }
        }
    }

    private fun parseAllowedUrl(rawUrl: String, previousProtocol: String?): URL? {
        val parsed = runCatching { URL(rawUrl.trim()) }.getOrNull() ?: return null
        val protocol = parsed.protocol?.lowercase() ?: return null
        val host = parsed.host?.lowercase().orEmpty()
        if (host.isEmpty()) return null

        if (previousProtocol.equals("https", ignoreCase = true) && protocol == "http") {
            return null
        }
        return when (protocol) {
            "https" -> parsed
            "http" -> if (host == "127.0.0.1" || host == "localhost") parsed else null
            else -> null
        }
    }

    private fun readCapped(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(4096)
        var total = 0
        while (true) {
            val read = input.read(chunk)
            if (read <= 0) break
            total += read
            if (total > maxResponseBytes) return null
            buffer.write(chunk, 0, read)
        }
        return String(buffer.toByteArray(), StandardCharsets.UTF_8)
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 3_000
        const val READ_TIMEOUT_MS = 3_000
        const val MAX_RESPONSE_BYTES = 64 * 1024
        const val MAX_REDIRECTS = 3

        private val REDIRECT_CODES = setOf(301, 302, 307, 308)
    }
}
