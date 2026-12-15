package com.livetv.android.data.cctv

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * CCTV EPG 接口访问用的最小 HTTP 客户端（JDK `HttpURLConnection`，纯 JVM 可测）。
 *
 * 与 [CctvDnHttpClient] 同量级基线，但按契约把超时与超限独立成态：
 * - 生产只走 `https`；本地回环 `http` 仅供离线单测注入，不放行其它明文域；
 * - 连接超时 5s、读取超时 8s、响应体上限 512KB；
 * - UTF-8 解码，禁止自动跟随重定向，避免把请求头泄漏给第三方域；
 * - 超时归类 [Result.Timeout]，超限归类 [Result.ResponseTooLarge]，其余网络异常归类
 *   [Result.NetworkError]，让上层能区分「超时隐藏」与「响应异常」。
 */
class CctvEpgHttpClient(
    private val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = READ_TIMEOUT_MS,
    private val maxResponseBytes: Int = MAX_RESPONSE_BYTES,
) {

    sealed interface Result {
        data class Success(val statusCode: Int, val body: String) : Result
        data class HttpError(val statusCode: Int, val body: String = "") : Result
        data class NetworkError(val message: String) : Result
        data object Timeout : Result
        data object ResponseTooLarge : Result
    }

    fun get(url: String, headers: Map<String, String> = emptyMap()): Result {
        val parsed = runCatching { URL(url) }.getOrNull()
            ?: return Result.NetworkError("invalid url")
        val protocol = parsed.protocol?.lowercase()
        val host = parsed.host.orEmpty()
        val isLoopback = host == "127.0.0.1" || host == "localhost"
        when {
            protocol == "https" -> Unit
            protocol == "http" && isLoopback -> Unit
            else -> return Result.NetworkError("unsupported protocol: ${parsed.protocol}")
        }
        if (host.isBlank()) return Result.NetworkError("missing host")

        var connection: HttpURLConnection? = null
        return try {
            connection = (parsed.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                headers.forEach { (key, value) -> setRequestProperty(key, value) }
            }
            val status = connection.responseCode
            val stream: InputStream? = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = if (stream == null) "" else stream.use { readCapped(it) }
            when {
                body == null -> Result.ResponseTooLarge
                status in 200..299 -> Result.Success(status, body)
                else -> Result.HttpError(status, body)
            }
        } catch (e: SocketTimeoutException) {
            Result.Timeout
        } catch (e: Exception) {
            Result.NetworkError(e.message ?: e.javaClass.simpleName)
        } finally {
            connection?.disconnect()
        }
    }

    private fun readCapped(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1024)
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
        /** 对齐 `CctvDnHttpClient` 的同量级基线。 */
        const val CONNECT_TIMEOUT_MS = 5_000
        const val READ_TIMEOUT_MS = 8_000
        const val MAX_RESPONSE_BYTES = 512 * 1024
    }
}
