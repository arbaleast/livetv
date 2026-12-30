package com.livetv.android.data.vod

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.GZIPInputStream
import org.json.JSONObject

enum class DoubanOfflineMapFailureReason {
    INVALID_URL,
    INVALID_MANIFEST,
    DOWNLOAD_FAILED,
    TOO_LARGE,
    SIZE_MISMATCH,
    CHECKSUM_MISMATCH,
    INVALID_MAP,
    IO_ERROR,
}

/** 离线映射手动更新结果；失败时本地既有映射文件保持不变。 */
sealed interface DoubanOfflineMapUpdateResult {
    data class Success(val metadata: OfflineMapMetadata) : DoubanOfflineMapUpdateResult
    data class AlreadyUpToDate(val metadata: OfflineMapMetadata) : DoubanOfflineMapUpdateResult
    data class Failure(val reason: DoubanOfflineMapFailureReason) : DoubanOfflineMapUpdateResult
}

/** 单次 HTTP 响应（禁止自动重定向，由更新器逐跳校验 HTTPS）。 */
class DoubanOfflineMapHttpResult(
    val status: Int,
    private val headers: Map<String, String>,
    val body: InputStream?,
    private val closeAction: () -> Unit = {},
) : Closeable {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    override fun close() {
        runCatching { body?.close() }
        runCatching { closeAction() }
    }
}

fun interface DoubanOfflineMapHttpRequester {
    fun request(
        url: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): DoubanOfflineMapHttpResult?
}

/**
 * 默认 `HttpURLConnection` 拉取器：仅 HTTPS、禁止自动重定向、返回未消费流。
 * 重定向策略由 [DoubanOfflineMapUpdater] 逐跳校验并执行。
 */
class UrlConnectionDoubanOfflineMapHttpRequester : DoubanOfflineMapHttpRequester {
    override fun request(
        url: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): DoubanOfflineMapHttpResult? {
        val parsed = runCatching { URL(url) }.getOrNull() ?: return null
        if (!parsed.protocol.equals("https", ignoreCase = true)) return null
        if (parsed.host.isNullOrBlank()) return null
        var connection: HttpURLConnection? = null
        return try {
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                this.connectTimeout = connectTimeoutMs
                this.readTimeout = readTimeoutMs
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "*/*")
            }
            connection = conn
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val headers = conn.headerFields.entries
                .filter { it.key != null }
                .associate { it.key!! to it.value.joinToString(", ") }
            DoubanOfflineMapHttpResult(
                status = status,
                headers = headers,
                body = stream,
                closeAction = { conn.disconnect() },
            )
        } catch (_: Exception) {
            connection?.disconnect()
            null
        }
    }

    companion object {
        private const val USER_AGENT = "livetv-offline-map-updater/1.0"
    }
}

/**
 * 豆瓣离线映射手动更新器：HTTPS manifest → 流式下载 `.bin.gz` → 双 SHA-256 → 流式解压 →
 * `DoubanOfflineIdMap.replaceAtomically()`。
 *
 * 全部临时文件在失败时清理，绝不删除或覆盖本地既有有效 `.bin`；只能在用户手动触发时调用，
 * 不在应用启动或后台自动运行。
 */
class DoubanOfflineMapUpdater(
    private val offlineIdMap: DoubanOfflineIdMap,
    private val tempDir: File,
    private val manifestUrl: String = DEFAULT_MANIFEST_URL,
    private val httpRequester: DoubanOfflineMapHttpRequester =
        UrlConnectionDoubanOfflineMapHttpRequester(),
) {

    private data class Manifest(
        val recordCount: Long,
        val builtAtSec: Long,
        val rawSizeBytes: Long,
        val gzipSizeBytes: Long,
        val rawSha256: String,
        val gzipSha256: String,
        val downloadUrl: String,
    )

    private class UpdateAbort(val reason: DoubanOfflineMapFailureReason) : Exception()

    fun update(): DoubanOfflineMapUpdateResult = try {
        doUpdate()
    } catch (abort: UpdateAbort) {
        DoubanOfflineMapUpdateResult.Failure(abort.reason)
    } catch (_: Exception) {
        DoubanOfflineMapUpdateResult.Failure(DoubanOfflineMapFailureReason.IO_ERROR)
    }

    private fun doUpdate(): DoubanOfflineMapUpdateResult {
        val safeManifestUrl = sanitizeHttpsUrl(manifestUrl)
            ?: abort(DoubanOfflineMapFailureReason.INVALID_URL)
        val manifest = downloadManifest(safeManifestUrl)
        val local = offlineIdMap.metadata()
        if (local != null &&
            manifest.builtAtSec <= local.builtAtSec &&
            manifest.recordCount == local.recordCount
        ) {
            return DoubanOfflineMapUpdateResult.AlreadyUpToDate(local)
        }

        if (!tempDir.isDirectory && !tempDir.mkdirs()) {
            abort(DoubanOfflineMapFailureReason.IO_ERROR)
        }
        val gzTmp = File(tempDir, "douban_tmdb_map_${System.nanoTime()}.bin.gz.tmp")
        val rawTmp = File(tempDir, "douban_tmdb_map_${System.nanoTime()}.bin.tmp")
        var installed = false
        try {
            downloadGzip(
                url = manifest.downloadUrl,
                target = gzTmp,
                expectedSize = manifest.gzipSizeBytes,
                expectedSha256 = manifest.gzipSha256,
            )
            decompressRaw(
                gzipFile = gzTmp,
                target = rawTmp,
                expectedSize = manifest.rawSizeBytes,
                expectedSha256 = manifest.rawSha256,
                manifest = manifest,
            )
            validateLvdmHeader(rawTmp, manifest)
            if (!offlineIdMap.replaceAtomically(rawTmp)) {
                abort(DoubanOfflineMapFailureReason.INVALID_MAP)
            }
            installed = true
            val metadata = offlineIdMap.metadata()
                ?: abort(DoubanOfflineMapFailureReason.INVALID_MAP)
            return DoubanOfflineMapUpdateResult.Success(metadata)
        } finally {
            if (!installed) {
                runCatching { rawTmp.delete() }
            }
            runCatching { gzTmp.delete() }
        }
    }

    private fun downloadManifest(manifestUrl: String): Manifest {
        val response = openFollowingRedirects(manifestUrl)
        response.use { resolved ->
            if (resolved.status !in 200..299) {
                abort(DoubanOfflineMapFailureReason.DOWNLOAD_FAILED)
            }
            val stream = resolved.body
                ?: abort(DoubanOfflineMapFailureReason.DOWNLOAD_FAILED)
            val bytes = readBounded(stream, MAX_MANIFEST_BYTES)
                ?: abort(DoubanOfflineMapFailureReason.INVALID_MANIFEST)
            val json = runCatching {
                JSONObject(String(bytes, Charsets.UTF_8))
            }.getOrNull() ?: abort(DoubanOfflineMapFailureReason.INVALID_MANIFEST)
            return parseManifest(json, manifestUrl)
        }
    }

    private fun parseManifest(json: JSONObject, manifestUrl: String): Manifest {
        val schemaVersion = jsonNumber(json, "schema_version")
        if (schemaVersion != 1L) abort(DoubanOfflineMapFailureReason.INVALID_MANIFEST)
        if ((json.opt("format") as? String) != "LVDM") {
            abort(DoubanOfflineMapFailureReason.INVALID_MANIFEST)
        }
        val recordCount = jsonPositiveLong(json, "record_count")
            ?: abort(DoubanOfflineMapFailureReason.INVALID_MANIFEST)
        val builtAtSec = jsonPositiveLong(json, "built_at_sec")
            ?: abort(DoubanOfflineMapFailureReason.INVALID_MANIFEST)
        val rawSizeBytes = jsonPositiveLong(json, "raw_size_bytes")
            ?: abort(DoubanOfflineMapFailureReason.INVALID_MANIFEST)
        val gzipSizeBytes = jsonPositiveLong(json, "gzip_size_bytes")
            ?: abort(DoubanOfflineMapFailureReason.INVALID_MANIFEST)
        if (gzipSizeBytes > MAX_GZIP_BYTES) {
            abort(DoubanOfflineMapFailureReason.TOO_LARGE)
        }
        if (rawSizeBytes > MAX_RAW_BYTES) {
            abort(DoubanOfflineMapFailureReason.TOO_LARGE)
        }
        if (rawSizeBytes != 16L + recordCount * 8L) {
            abort(DoubanOfflineMapFailureReason.INVALID_MANIFEST)
        }
        val rawSha256 = jsonHex64(json, "raw_sha256")
            ?: abort(DoubanOfflineMapFailureReason.INVALID_MANIFEST)
        val gzipSha256 = jsonHex64(json, "gzip_sha256")
            ?: abort(DoubanOfflineMapFailureReason.INVALID_MANIFEST)
        val rawDownload = json.opt("download_url")
        val downloadUrl = when (rawDownload) {
            null, JSONObject.NULL -> {
                val resolved = runCatching {
                    URI(manifestUrl).resolve("douban_tmdb_map.bin.gz").toString()
                }.getOrNull()
                sanitizeHttpsUrl(resolved)
                    ?: abort(DoubanOfflineMapFailureReason.INVALID_URL)
            }
            is String -> sanitizeHttpsUrl(rawDownload)
                ?: abort(DoubanOfflineMapFailureReason.INVALID_URL)
            else -> abort(DoubanOfflineMapFailureReason.INVALID_MANIFEST)
        }
        return Manifest(
            recordCount = recordCount,
            builtAtSec = builtAtSec,
            rawSizeBytes = rawSizeBytes,
            gzipSizeBytes = gzipSizeBytes,
            rawSha256 = rawSha256,
            gzipSha256 = gzipSha256,
            downloadUrl = downloadUrl,
        )
    }

    private fun downloadGzip(
        url: String,
        target: File,
        expectedSize: Long,
        expectedSha256: String,
    ) {
        val response = openFollowingRedirects(url)
        response.use { resolved ->
            if (resolved.status !in 200..299) {
                abort(DoubanOfflineMapFailureReason.DOWNLOAD_FAILED)
            }
            val stream = resolved.body
                ?: abort(DoubanOfflineMapFailureReason.DOWNLOAD_FAILED)
            val digest = sha256()
            var total = 0L
            FileOutputStream(target).use { out ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_GZIP_BYTES) {
                        abort(DoubanOfflineMapFailureReason.TOO_LARGE)
                    }
                    digest.update(buffer, 0, read)
                    out.write(buffer, 0, read)
                }
            }
            if (total != expectedSize) {
                abort(DoubanOfflineMapFailureReason.SIZE_MISMATCH)
            }
            if (!hex(digest.digest()).equals(expectedSha256, ignoreCase = true)) {
                abort(DoubanOfflineMapFailureReason.CHECKSUM_MISMATCH)
            }
        }
    }

    private fun decompressRaw(
        gzipFile: File,
        target: File,
        expectedSize: Long,
        expectedSha256: String,
        manifest: Manifest,
    ) {
        val digest = sha256()
        var total = 0L
        try {
            GZIPInputStream(gzipFile.inputStream()).use { input ->
                FileOutputStream(target).use { out ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_RAW_BYTES) {
                            abort(DoubanOfflineMapFailureReason.TOO_LARGE)
                        }
                        digest.update(buffer, 0, read)
                        out.write(buffer, 0, read)
                    }
                }
            }
        } catch (abort: UpdateAbort) {
            throw abort
        } catch (_: Exception) {
            abort(DoubanOfflineMapFailureReason.INVALID_MAP)
        }
        if (total != expectedSize) {
            abort(DoubanOfflineMapFailureReason.SIZE_MISMATCH)
        }
        if (!hex(digest.digest()).equals(expectedSha256, ignoreCase = true)) {
            abort(DoubanOfflineMapFailureReason.CHECKSUM_MISMATCH)
        }
        // manifest 已校验过 raw_size_bytes 与 record_count 关系，这里再防重复声明。
        if (manifest.recordCount <= 0L) {
            abort(DoubanOfflineMapFailureReason.INVALID_MANIFEST)
        }
    }

    private fun validateLvdmHeader(rawFile: File, manifest: Manifest) {
        if (rawFile.length() < DoubanOfflineIdMap.HEADER_BYTES) {
            abort(DoubanOfflineMapFailureReason.INVALID_MAP)
        }
        if (rawFile.length() != manifest.rawSizeBytes) {
            abort(DoubanOfflineMapFailureReason.INVALID_MAP)
        }
        val header = ByteArray(DoubanOfflineIdMap.HEADER_BYTES)
        runCatching {
            rawFile.inputStream().use { input ->
                var offset = 0
                while (offset < header.size) {
                    val read = input.read(header, offset, header.size - offset)
                    if (read < 0) break
                    offset += read
                }
                if (offset != header.size) abort(DoubanOfflineMapFailureReason.INVALID_MAP)
            }
        }.getOrElse { error ->
            if (error is UpdateAbort) throw error
            abort(DoubanOfflineMapFailureReason.INVALID_MAP)
        }
        val buffer = ByteBuffer.wrap(header)
        val magic = buffer.int
        val version = buffer.short.toInt() and 0xFFFF
        buffer.short
        val recordCount = buffer.int.toLong() and 0xFFFF_FFFFL
        val builtAtSec = buffer.int.toLong() and 0xFFFF_FFFFL
        if (magic != DoubanOfflineIdMap.MAGIC ||
            version != DoubanOfflineIdMap.VERSION ||
            recordCount != manifest.recordCount ||
            builtAtSec != manifest.builtAtSec ||
            DoubanOfflineIdMap.HEADER_BYTES + recordCount * DoubanOfflineIdMap.RECORD_BYTES != rawFile.length()
        ) {
            abort(DoubanOfflineMapFailureReason.INVALID_MAP)
        }
    }

    /** 逐跳校验重定向：只允许 https → https，最多 [MAX_REDIRECTS] 跳。 */
    private fun openFollowingRedirects(initialUrl: String): DoubanOfflineMapHttpResult {
        var current = sanitizeHttpsUrl(initialUrl)
            ?: abort(DoubanOfflineMapFailureReason.INVALID_URL)
        var redirects = 0
        while (true) {
            val response = httpRequester.request(current, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)
                ?: abort(DoubanOfflineMapFailureReason.DOWNLOAD_FAILED)
            if (response.status in REDIRECT_STATUSES) {
                val location = response.header("Location")?.trim()?.takeIf { it.isNotEmpty() }
                response.close()
                if (location == null || redirects >= MAX_REDIRECTS) {
                    abort(DoubanOfflineMapFailureReason.DOWNLOAD_FAILED)
                }
                val resolved = runCatching {
                    URI(current).resolve(location).toString()
                }.getOrNull()
                current = sanitizeHttpsUrl(resolved)
                    ?: abort(DoubanOfflineMapFailureReason.INVALID_URL)
                redirects += 1
                continue
            }
            return response
        }
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun sha256(): MessageDigest = MessageDigest.getInstance("SHA-256")

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private fun jsonNumber(json: JSONObject, key: String): Long? =
        (json.opt(key) as? Number)?.toLong()

    private fun jsonPositiveLong(json: JSONObject, key: String): Long? =
        jsonNumber(json, key)?.takeIf { it > 0L }

    private fun jsonHex64(json: JSONObject, key: String): String? {
        val value = (json.opt(key) as? String)?.trim()?.lowercase(Locale.US) ?: return null
        return value.takeIf { HEX64_RE.matches(it) }
    }

    private fun abort(reason: DoubanOfflineMapFailureReason): Nothing = throw UpdateAbort(reason)

    companion object {
        const val DEFAULT_MANIFEST_URL: String =
            "https://github.com/arbaleast/livetv/releases/download/douban-offline-map/manifest.json"
        const val MAX_GZIP_BYTES: Long = 5L * 1024L * 1024L
        const val MAX_RAW_BYTES: Long = 16L * 1024L * 1024L
        const val MAX_MANIFEST_BYTES: Int = 256 * 1024
        const val MAX_REDIRECTS: Int = 3
        const val CONNECT_TIMEOUT_MS: Int = 5_000
        const val READ_TIMEOUT_MS: Int = 15_000
        private const val COPY_BUFFER_BYTES: Int = 16 * 1024

        private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
        private val HEX64_RE = Regex("^[0-9a-f]{64}$")

        /** 严格 HTTPS 校验：拒绝 http、userinfo、缺 host 与非法 scheme。 */
        fun sanitizeHttpsUrl(raw: String?): String? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            if (uri.scheme?.lowercase(Locale.US) != "https") return null
            if (uri.rawUserInfo != null) return null
            if (uri.host.isNullOrBlank()) return null
            return trimmed
        }
    }
}
