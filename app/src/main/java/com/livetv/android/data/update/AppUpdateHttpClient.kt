package com.livetv.android.data.update

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

sealed interface ManifestFetchResult {
    data class Success(val body: String) : ManifestFetchResult
    data class Failed(val reason: String) : ManifestFetchResult
}

sealed interface ApkDownloadResult {
    data object Success : ApkDownloadResult
    data object Cancelled : ApkDownloadResult
    data class Failed(val reason: String) : ApkDownloadResult
}

/**
 * 应用内更新 HTTP 客户端接口（纯 Kotlin）。
 */
interface AppUpdateHttpClient {
    fun fetchManifest(url: String): ManifestFetchResult

    fun downloadApk(
        url: String,
        destTmpFile: File,
        expectedSizeBytes: Long,
        expectedSha256: String,
        cancelSignal: AtomicBoolean,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): ApkDownloadResult

    /** 取消当前 APK 下载连接；无活动连接时为空操作。 */
    fun cancelActiveDownload() {}
}

/**
 * 基于 JDK [HttpURLConnection] 的清单拉取与 APK 流式下载实现：
 * - 清单：连接 3s / 读取 3s / 上限 64KB；
 * - APK：连接 5s / 读取 15s / 硬上限 256MB（并受 `expectedSizeBytes` 约束）；
 * - 最多 3 跳 `301/302/307/308` GET 重定向，严禁 `https -> http` 协议降级；
 * - 每一跳 `finally` 均调用 `disconnect()`，支持协作取消与边下边算 SHA-256。
 */
class HttpUrlConnectionAppUpdateClient(
    private val manifestConnectTimeoutMs: Int = MANIFEST_CONNECT_TIMEOUT_MS,
    private val manifestReadTimeoutMs: Int = MANIFEST_READ_TIMEOUT_MS,
    private val apkConnectTimeoutMs: Int = APK_CONNECT_TIMEOUT_MS,
    private val apkReadTimeoutMs: Int = APK_READ_TIMEOUT_MS,
    private val maxRedirects: Int = MAX_REDIRECTS,
) : AppUpdateHttpClient {

    private val activeApkConnection = AtomicReference<HttpURLConnection?>(null)

    override fun fetchManifest(url: String): ManifestFetchResult {
        return executeWithRedirects(
            initialUrl = url,
            connectTimeoutMs = manifestConnectTimeoutMs,
            readTimeoutMs = manifestReadTimeoutMs,
            cancelSignal = null,
            onFailure = { ManifestFetchResult.Failed(it) },
            onCancelled = { ManifestFetchResult.Failed("cancelled") },
        ) { connection ->
            if (ReleaseResponsePolicy.isHtmlContentType(connection.contentType)) {
                return@executeWithRedirects ManifestFetchResult.Failed("html manifest response")
            }
            val len = connection.contentLengthLong
            if (len > MAX_MANIFEST_BYTES) {
                return@executeWithRedirects ManifestFetchResult.Failed("manifest exceeds 64KB")
            }
            val body = connection.inputStream?.use { readCappedString(it, MAX_MANIFEST_BYTES) }
                ?: return@executeWithRedirects ManifestFetchResult.Failed("manifest exceeds 64KB")
            if (ReleaseResponsePolicy.looksLikeHtmlBody(body.take(HTML_BODY_PREFIX_CHARS))) {
                return@executeWithRedirects ManifestFetchResult.Failed("html manifest response")
            }
            ManifestFetchResult.Success(body)
        }
    }

    override fun downloadApk(
        url: String,
        destTmpFile: File,
        expectedSizeBytes: Long,
        expectedSha256: String,
        cancelSignal: AtomicBoolean,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): ApkDownloadResult {
        if (expectedSizeBytes <= 0L || expectedSizeBytes > AppUpdateManifestParser.MAX_APK_BYTES) {
            return ApkDownloadResult.Failed("invalid expected size")
        }
        val parent = destTmpFile.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return ApkDownloadResult.Failed("cannot create updates dir")
        }
        runCatching { destTmpFile.delete() }

        val result = executeWithRedirects(
            initialUrl = url,
            connectTimeoutMs = apkConnectTimeoutMs,
            readTimeoutMs = apkReadTimeoutMs,
            cancelSignal = cancelSignal,
            onFailure = { ApkDownloadResult.Failed(it) },
            onCancelled = { ApkDownloadResult.Cancelled },
            activeConnection = activeApkConnection,
        ) { connection ->
            if (ReleaseResponsePolicy.isHtmlContentType(connection.contentType)) {
                return@executeWithRedirects ApkDownloadResult.Failed("html apk response")
            }
            val contentLength = connection.contentLengthLong
            if (contentLength > 0L && (contentLength > AppUpdateManifestParser.MAX_APK_BYTES || contentLength != expectedSizeBytes)) {
                return@executeWithRedirects ApkDownloadResult.Failed("unexpected content-length: $contentLength")
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var totalRead = 0L
            val buffer = ByteArray(16 * 1024)
            var lastReportedPercent = -1
            var apkMagicChecked = false
            var lastReportAtMs = System.nanoTime() / 1_000_000L

            connection.inputStream.use { input ->
                FileOutputStream(destTmpFile).use { fos ->
                    while (true) {
                        if (cancelSignal.get()) {
                            return@executeWithRedirects ApkDownloadResult.Cancelled
                        }
                        val read = input.read(buffer)
                        if (read <= 0) break
                        if (!apkMagicChecked) {
                            if (!ReleaseResponsePolicy.isValidApkMagic(buffer, read)) {
                                return@executeWithRedirects ApkDownloadResult.Failed("invalid apk magic")
                            }
                            apkMagicChecked = true
                        }
                        totalRead += read
                        if (totalRead > AppUpdateManifestParser.MAX_APK_BYTES || totalRead > expectedSizeBytes) {
                            return@executeWithRedirects ApkDownloadResult.Failed("downloaded bytes exceed expected size")
                        }
                        digest.update(buffer, 0, read)
                        fos.write(buffer, 0, read)

                        val percent = ((totalRead * 100L) / expectedSizeBytes).toInt().coerceIn(0, 100)
                        val nowMs = System.nanoTime() / 1_000_000L
                        if (percent != lastReportedPercent ||
                            nowMs - lastReportAtMs >= PROGRESS_REPORT_INTERVAL_MS ||
                            totalRead == expectedSizeBytes
                        ) {
                            lastReportedPercent = percent
                            lastReportAtMs = nowMs
                            onProgress(totalRead, expectedSizeBytes)
                        }
                    }
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
            }

            if (cancelSignal.get()) {
                return@executeWithRedirects ApkDownloadResult.Cancelled
            }
            if (totalRead != expectedSizeBytes) {
                return@executeWithRedirects ApkDownloadResult.Failed("incomplete download: $totalRead/$expectedSizeBytes")
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
                return@executeWithRedirects ApkDownloadResult.Failed("sha256 mismatch")
            }
            ApkDownloadResult.Success
        }

        if (result !is ApkDownloadResult.Success) {
            runCatching { destTmpFile.delete() }
        }
        return result
    }

    override fun cancelActiveDownload() {
        val connection = activeApkConnection.getAndSet(null) ?: return
        runCatching { connection.disconnect() }
    }

    private inline fun <T> executeWithRedirects(
        initialUrl: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        cancelSignal: AtomicBoolean?,
        onFailure: (String) -> T,
        onCancelled: () -> T,
        activeConnection: AtomicReference<HttpURLConnection?>? = null,
        onSuccessResponse: (HttpURLConnection) -> T,
    ): T {
        var currentUrl = parseAllowedUrl(initialUrl, previousProtocol = null)
            ?: return onFailure("invalid or disallowed url")

        var redirects = 0
        while (true) {
            if (cancelSignal?.get() == true) {
                return onCancelled()
            }
            var connection: HttpURLConnection? = null
            try {
                connection = (currentUrl.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    instanceFollowRedirects = false
                }
                activeConnection?.set(connection)
                val status = connection.responseCode
                if (status in REDIRECT_CODES) {
                    if (redirects >= maxRedirects) {
                        return onFailure("too many redirects")
                    }
                    val location = connection.getHeaderField("Location")?.trim()
                        ?: return onFailure("missing redirect location")
                    val resolved = runCatching { URL(currentUrl, location) }.getOrNull()
                        ?: return onFailure("invalid redirect url")
                    val nextUrl = parseAllowedUrl(resolved.toString(), previousProtocol = currentUrl.protocol)
                        ?: return onFailure("disallowed redirect or protocol downgrade")
                    currentUrl = nextUrl
                    redirects += 1
                    continue
                }
                if (status !in 200..299) {
                    return onFailure("http $status")
                }
                return onSuccessResponse(connection)
            } catch (e: Exception) {
                if (cancelSignal?.get() == true) {
                    return onCancelled()
                }
                return onFailure(e.message ?: e.javaClass.simpleName)
            } finally {
                val currentConnection = connection
                activeConnection?.compareAndSet(currentConnection, null)
                runCatching { currentConnection?.disconnect() }
            }
        }
    }

    internal fun parseAllowedUrl(rawUrl: String, previousProtocol: String?): URL? {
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

    private fun readCappedString(input: InputStream, maxBytes: Int): String? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    companion object {
        const val MANIFEST_CONNECT_TIMEOUT_MS = 3_000
        const val MANIFEST_READ_TIMEOUT_MS = 3_000
        const val APK_CONNECT_TIMEOUT_MS = 5_000
        const val APK_READ_TIMEOUT_MS = 15_000
        const val MAX_MANIFEST_BYTES = 64 * 1024
        const val MAX_REDIRECTS = 3
        const val PROGRESS_REPORT_INTERVAL_MS = 500L
        private const val HTML_BODY_PREFIX_CHARS = 256

        private val REDIRECT_CODES = setOf(301, 302, 307, 308)
    }
}
