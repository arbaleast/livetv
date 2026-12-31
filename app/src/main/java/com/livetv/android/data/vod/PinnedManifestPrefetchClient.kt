package com.livetv.android.data.vod

import com.livetv.android.domain.vod.DnsPinnedSocketConnector
import com.livetv.android.domain.vod.VodControlCancellation
import com.livetv.android.domain.vod.VodEndpointCooldownStore
import com.livetv.android.domain.vod.VodPinnedConnectResult
import com.livetv.android.domain.vod.VodPreparationToken
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.GZIPInputStream

/**
 * 极薄纯 Kotlin 媒体清单预读客户端（零 Android 依赖，不放宽控制面 `PinnedHttp1ControlClient` 校验）。
 *
 * 严格满足 5 条安全与资源硬约束：
 * 1. 强制 HTTPS + [VodUrlSafetyPolicy]（拒绝私网/回环/非法地址）；
 * 2. 通过 [DnsPinnedSocketConnector] 完成 DNS pinning（防 DNS rebinding）；
 * 3. 重定向受限（最多 [maxRedirects] 跳，逐跳校验安全策略，跨 `allowedHeaderHosts` 剥离敏感请求头）；
 * 4. 严格执行连接/读取超时与最大字节上限（默认 512KB，边读边校验）；
 * 5. 响应 [VodControlCancellation.Scope] 与 [VodPreparationToken]，取消时主动关闭底层连接。
 */
class PinnedManifestPrefetchClient(
    private val opener: PinnedControlConnectionOpener,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val maxManifestBytes: Int = DEFAULT_MAX_MANIFEST_BYTES,
    private val maxRedirects: Int = DEFAULT_MAX_REDIRECTS,
) {

    /** 生产默认构造：客户端生命周期内复用一个连接器，恢复同 host 并发 DNS 单飞。 */
    constructor(
        connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
        maxManifestBytes: Int = DEFAULT_MAX_MANIFEST_BYTES,
        maxRedirects: Int = DEFAULT_MAX_REDIRECTS,
    ) : this(
        opener = openerForConnector(
            DnsPinnedSocketConnector(cooldownStore = VodEndpointCooldownStore.DEFAULT),
        ),
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = readTimeoutMs,
        maxManifestBytes = maxManifestBytes,
        maxRedirects = maxRedirects,
    )

    /** 测试/特殊调用方复用注入连接器（每次建连共享其 DNS 单飞表与冷却表）。 */
    constructor(
        connector: DnsPinnedSocketConnector,
        connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
        maxManifestBytes: Int = DEFAULT_MAX_MANIFEST_BYTES,
        maxRedirects: Int = DEFAULT_MAX_REDIRECTS,
    ) : this(
        opener = openerForConnector(connector),
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = readTimeoutMs,
        maxManifestBytes = maxManifestBytes,
        maxRedirects = maxRedirects,
    )

    fun prefetch(
        url: String,
        token: VodPreparationToken,
        headers: Map<String, String> = emptyMap(),
        allowedHeaderHosts: Set<String> = emptySet(),
    ): Pair<String, String>? {
        val normalizedAllowedHosts = allowedHeaderHosts.map { it.trim().lowercase(Locale.US) }.toSet()
        val scope = VodControlCancellation.Scope(
            token = token,
            trace = VodControlCancellation.currentTrace(),
        )
        return VodControlCancellation.withScope(scope) {
            prefetchInternal(url, token, headers, normalizedAllowedHosts)
        }
    }

    private fun prefetchInternal(
        initialUrl: String,
        token: VodPreparationToken,
        headers: Map<String, String>,
        allowedHeaderHosts: Set<String>,
    ): Pair<String, String>? {
        var currentUrl = initialUrl
        var redirects = 0

        while (true) {
            if (token.isCancelled || Thread.currentThread().isInterrupted) return null
            if (!VodUrlSafetyPolicy.isAllowed(currentUrl)) return null
            val uri = runCatching { URI(currentUrl) }.getOrNull() ?: return null
            if (!uri.scheme.equals("https", ignoreCase = true)) return null
            val rawHost = uri.host?.takeIf { it.isNotBlank() } ?: return null
            val bareHost = rawHost.removePrefix("[").removeSuffix("]")
            val port = if (uri.port > 0) uri.port else 443

            val openResult = try {
                opener.open(bareHost, port, connectTimeoutMs)
            } catch (_: Exception) {
                return null
            }
            val connection = when (openResult) {
                is PinnedControlConnectResult.Opened -> openResult.connection
                is PinnedControlConnectResult.Rejected -> return null
            }

            if (token.isCancelled) {
                runCatching { connection.close() }
                return null
            }

            val closeHandler: () -> Unit = { runCatching { connection.close() } }
            token.registerClose(closeHandler)
            try {
                connection.setReadTimeout(readTimeoutMs)

                val sendHeaders = if (bareHost.lowercase(Locale.US) in allowedHeaderHosts) {
                    headers
                } else {
                    emptyMap()
                }
                connection.output.write(buildGetRequest(uri, rawHost, port, sendHeaders))
                connection.output.flush()

                val input = BufferedInputStream(connection.input)
                val statusLine = readHeaderLine(input) ?: return null
                val statusCode = parseStatusCode(statusLine) ?: return null
                val responseHeaders = readResponseHeaders(input) ?: return null

                if (statusCode in REDIRECT_CODES) {
                    if (redirects >= maxRedirects) return null
                    val location = responseHeaders["location"]?.trim().orEmpty()
                    if (location.isEmpty()) return null
                    val resolved = runCatching { uri.resolve(location).toString() }.getOrNull() ?: return null
                    if (!VodUrlSafetyPolicy.isAllowed(resolved)) return null
                    currentUrl = resolved
                    redirects += 1
                    continue
                }

                if (statusCode !in 200..299 || token.isCancelled) return null

                val contentLength = responseHeaders["content-length"]?.trim()?.toLongOrNull()
                if (contentLength != null && contentLength > maxManifestBytes.toLong()) return null

                val rawBytes = if (responseHeaders["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
                    readChunkedBody(input, maxManifestBytes, token)
                } else {
                    readFixedOrEofBody(input, contentLength, maxManifestBytes, token)
                } ?: return null

                if (token.isCancelled) return null
                val finalBytes = if (responseHeaders["content-encoding"]?.contains("gzip", ignoreCase = true) == true) {
                    gunzipBounded(rawBytes, maxManifestBytes, token) ?: return null
                } else {
                    rawBytes
                }
                if (token.isCancelled) return null
                return String(finalBytes, StandardCharsets.UTF_8) to currentUrl
            } catch (_: Exception) {
                return null
            } finally {
                token.unregisterClose(closeHandler)
                runCatching { connection.close() }
            }
        }
    }

    private fun buildGetRequest(
        uri: URI,
        rawHost: String,
        port: Int,
        headers: Map<String, String>,
    ): ByteArray {
        val path = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        val target = if (uri.rawQuery.isNullOrEmpty()) path else "$path?${uri.rawQuery}"
        val hostHeader = if (port == 443) rawHost else "$rawHost:$port"
        val sb = StringBuilder()
        sb.append("GET ").append(target).append(" HTTP/1.1\r\n")
        sb.append("Host: ").append(hostHeader).append("\r\n")
        sb.append("Connection: close\r\n")
        sb.append("Accept-Encoding: gzip\r\n")
        for ((k, v) in headers) {
            if (k.equals("host", true) || k.equals("connection", true) || k.equals("accept-encoding", true)) continue
            if (k.any { it == '\r' || it == '\n' } || v.any { it == '\r' || it == '\n' }) continue
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        return sb.toString().toByteArray(StandardCharsets.ISO_8859_1)
    }

    private fun readHeaderLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var prev = -1
        while (buf.size() < MAX_HEADER_LINE_BYTES) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString(StandardCharsets.ISO_8859_1.name())
            if (b == '\n'.code) {
                val bytes = buf.toByteArray()
                val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, StandardCharsets.ISO_8859_1)
            }
            buf.write(b)
            prev = b
        }
        return null
    }

    private fun parseStatusCode(statusLine: String): Int? {
        val parts = statusLine.trim().split(' ')
        return if (parts.size >= 2 && parts[0].startsWith("HTTP/1.")) parts[1].toIntOrNull() else null
    }

    private fun readResponseHeaders(input: InputStream): Map<String, String>? {
        val map = LinkedHashMap<String, String>()
        var count = 0
        while (count < MAX_HEADER_COUNT) {
            val line = readHeaderLine(input) ?: return null
            if (line.isEmpty()) return map
            val idx = line.indexOf(':')
            if (idx > 0) {
                val name = line.substring(0, idx).trim().lowercase(Locale.US)
                val value = line.substring(idx + 1).trim()
                map[name] = value
            }
            count += 1
        }
        return null
    }

    private fun readFixedOrEofBody(
        input: InputStream,
        contentLength: Long?,
        maxBytes: Int,
        token: VodPreparationToken,
    ): ByteArray? {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            if (token.isCancelled) return null
            val toRead = if (contentLength != null) {
                val rem = contentLength - total
                if (rem <= 0L) break
                minOf(chunk.size.toLong(), rem).toInt()
            } else {
                chunk.size
            }
            val n = input.read(chunk, 0, toRead)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(chunk, 0, n)
        }
        return out.toByteArray()
    }

    private fun readChunkedBody(
        input: InputStream,
        maxBytes: Int,
        token: VodPreparationToken,
    ): ByteArray? {
        val out = ByteArrayOutputStream()
        var total = 0
        val buf = ByteArray(8 * 1024)
        while (true) {
            if (token.isCancelled) return null
            val sizeLine = readHeaderLine(input) ?: return null
            val sizeHex = sizeLine.substringBefore(';').trim()
            val chunkSize = sizeHex.toIntOrNull(16) ?: return null
            if (chunkSize < 0) return null
            if (chunkSize == 0) break
            if (total + chunkSize > maxBytes) return null
            var remaining = chunkSize
            while (remaining > 0) {
                if (token.isCancelled) return null
                val n = input.read(buf, 0, minOf(buf.size, remaining))
                if (n < 0) return null
                out.write(buf, 0, n)
                total += n
                remaining -= n
            }
            readHeaderLine(input) // trailing CRLF
        }
        return out.toByteArray()
    }

    private fun gunzipBounded(
        compressed: ByteArray,
        maxBytes: Int,
        token: VodPreparationToken,
    ): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0
        GZIPInputStream(compressed.inputStream()).use { gz ->
            while (true) {
                if (token.isCancelled) return null
                val n = gz.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS: Int = 2_000
        const val DEFAULT_READ_TIMEOUT_MS: Int = 2_000
        const val DEFAULT_MAX_MANIFEST_BYTES: Int = 512 * 1024
        const val DEFAULT_MAX_REDIRECTS: Int = 3
        private const val MAX_HEADER_LINE_BYTES: Int = 8 * 1024
        private const val MAX_HEADER_COUNT: Int = 64
        private val REDIRECT_CODES: Set<Int> = setOf(301, 302, 303, 307, 308)

        private val DEFAULT_CONNECTOR: DnsPinnedSocketConnector by lazy {
            DnsPinnedSocketConnector(cooldownStore = VodEndpointCooldownStore.DEFAULT)
        }

        fun defaultOpener(): PinnedControlConnectionOpener = openerForConnector(DEFAULT_CONNECTOR)

        private fun openerForConnector(
            connector: DnsPinnedSocketConnector,
        ): PinnedControlConnectionOpener = PinnedControlConnectionOpener { host, port, timeoutMs ->
            when (val res = connector.connect(host, port, timeoutMs, 0)) {
                is VodPinnedConnectResult.Connected -> PinnedControlConnectResult.Opened(
                    PinnedControlConnection(
                        input = res.connection.socket.inputStream,
                        output = res.connection.socket.outputStream,
                        close = { runCatching { res.connection.close() } },
                        setReadTimeout = { ms -> runCatching { res.connection.socket.soTimeout = ms } },
                    ),
                )
                is VodPinnedConnectResult.Rejected -> PinnedControlConnectResult.Rejected(res.error)
            }
        }
    }
}
